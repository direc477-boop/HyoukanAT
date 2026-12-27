package eu.kanade.translation.engines.vision.ocr

import android.content.Context
import android.graphics.Bitmap
import eu.kanade.translation.diagnostics.DeviceStageNormalization
import eu.kanade.translation.diagnostics.TranslationPipelineDiagnostics
import eu.kanade.translation.diagnostics.TranslationStageSpan
import eu.kanade.translation.diagnostics.TranslationTrace
import eu.kanade.translation.diagnostics.TranslationTraceMode
import eu.kanade.translation.diagnostics.TranslationTraceModel
import eu.kanade.translation.diagnostics.TranslationTraceOutcome
import eu.kanade.translation.diagnostics.TranslationTraceStage
import eu.kanade.translation.engines.inpainting.InpaintingHardwareOverride
import eu.kanade.translation.engines.inpainting.InpaintingMode
import eu.kanade.translation.engines.inpainting.PageInpaintingEngine
import eu.kanade.translation.engines.inpainting.PageInpaintingPlanner
import eu.kanade.translation.engines.inpainting.aot.NeuralInpaintingCoordinator
import eu.kanade.translation.engines.inpainting.litert.LiteRTMangaInpaintingEngine
import eu.kanade.translation.engines.rendering.RenderColorEstimator
import eu.kanade.translation.engines.runtime.EngineMemoryBudget
import eu.kanade.translation.engines.runtime.onnx.HardwareDiscoveryEngine
import eu.kanade.translation.engines.runtime.onnx.OnnxModelStore
import eu.kanade.translation.engines.runtime.onnx.PaddleOcrProviderOverride
import eu.kanade.translation.engines.runtime.onnx.PaddleOcrSessionFactory
import eu.kanade.translation.engines.vision.detection.DetectionFusion
import eu.kanade.translation.engines.vision.detection.OnnxPageTextDetector
import eu.kanade.translation.engines.vision.detection.OnnxPanelDetector
import eu.kanade.translation.engines.vision.detection.PanelAssignment
import eu.kanade.translation.engines.vision.ocr.MangaOcrEngine
import eu.kanade.translation.engines.vision.ocr.MlKitRoiOcrEngine
import eu.kanade.translation.engines.vision.ocr.OcrTextFilter
import eu.kanade.translation.engines.vision.ocr.PaddleOcrV6DetEngine
import eu.kanade.translation.engines.vision.ocr.PaddleOcrV6SmallEngine
import eu.kanade.translation.engines.vision.ocr.RoiOcrEngine
import eu.kanade.translation.engines.vision.ocr.paddle.batch.PaddleOcrBatchActivationPolicy
import eu.kanade.translation.engines.vision.ocr.paddle.batch.PaddleOcrBatchLatencyNormalizer
import eu.kanade.translation.engines.vision.ocr.paddle.batch.PaddleOcrBatchSize
import eu.kanade.translation.engines.vision.ocr.paddle.batch.PaddleOcrDynamicPageBatchPolicy
import eu.kanade.translation.engines.vision.ocr.paddle.batch.PaddleOcrP95Action
import eu.kanade.translation.engines.vision.ocr.paddle.batch.PaddleOcrPageGeneration
import eu.kanade.translation.engines.vision.ocr.paddle.batch.PaddleOcrRollingP95HysteresisDowngradePolicy
import eu.kanade.translation.engines.vision.ocr.paddle.batch.PaddleOcrWidthBucket
import eu.kanade.translation.engines.vision.segmentation.OnnxBubbleSegmenter
import eu.kanade.translation.engines.vision.webtoon.WebtoonSlidingDetector
import eu.kanade.translation.model.BubbleMaskRle
import eu.kanade.translation.model.Detection
import eu.kanade.translation.model.PageTranslation
import eu.kanade.translation.model.StageStatus
import eu.kanade.translation.model.TextRecognizerLanguage
import eu.kanade.translation.model.TranslationBlock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.translation.NeuralInpaintModel
import tachiyomi.domain.translation.OcrModel
import tachiyomi.domain.translation.PaddleOcrExecutionProvider
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.atomic.AtomicLong

class RoiPageRecognitionEngine(
    private val context: Context,
    private val language: TextRecognizerLanguage,
    private val ocrModel: OcrModel,
    private val inpaintingMode: InpaintingMode = InpaintingMode.QUALITY,
    private val neuralInpaintModel: NeuralInpaintModel = NeuralInpaintModel.DEFAULT,
    private val inpaintingHardwareOverride: InpaintingHardwareOverride = InpaintingHardwareOverride.CPU,
) : PageRecognitionEngine {

    private val modelStore = OnnxModelStore(context)
    private var detector: OnnxPageTextDetector? = null

    /**
     * optional YOLO26-nano manga panel detector. Best-effort
     * init (mirrors paddleDet): when the asset is missing or fails to load,
     * this stays null and panel assignment is skipped — translation proceeds
     * panel-less exactly as before. Never blocks OCR/inpaint.
     */
    private var panelDetector: OnnxPanelDetector? = null

    /**
     * optional YOLO11-seg manga bubble segmenter.
     * Drives the precise Interior Median Solid Fill and Symmetrical Growth.
     */
    private var bubbleSegmenter: OnnxBubbleSegmenter? = null
    private var roiOcrEngine: RoiOcrEngine? = null
    private var paddlePageOcrCoordinator: PaddlePageOcrCoordinator? = null
    private var paddleBatchGovernor: PaddleOcrRollingP95HysteresisDowngradePolicy? = null
    private var paddleBatchGovernorReason = "not_paddle"
    private var paddleDynamicBatchPolicy: PaddleOcrDynamicPageBatchPolicy? = null

    /** Governor-aware dynamic chunk ceiling; null when fixed-tier batching is active. */
    private fun paddleDynamicCeiling(bucket: PaddleOcrWidthBucket): Int? {
        val dynamicPolicy = paddleDynamicBatchPolicy ?: return null
        val ceiling = dynamicPolicy.ceilingFor(bucket)
        val governorCap = paddleBatchGovernor?.activeBatchSize
            ?.takeIf { it != PaddleOcrBatchSize.B8 }
            ?.value
        return if (governorCap != null) minOf(ceiling, governorCap) else ceiling
    }
    private val paddlePageGenerationCounter = AtomicLong(0L)

    /**
     * PP-OCRv6 small **det** engine, used to split a vertical-text
     * ROI into individual text lines for the PaddleOCR rec path. Only built when
     * the selected OCR model is [OcrModel.PADDLEOCR_V6_SMALL] (the only
     * horizontal-line rec engine). Stays null otherwise; the rec path checks for
     * null and falls back to the ink-gap heuristic. See
     * `docs/superpowers/specs/2026-06-23-paddleocr-v6-det-onnx-integration-design.md`.
     */
    private var paddleDet: PaddleOcrV6DetEngine? = null
    private var hybridPaddleEngine: PaddleOcrV6SmallEngine? = null
    private var hybridPaddleDet: PaddleOcrV6DetEngine? = null
    private var hybridPaddleCoordinator: PaddlePageOcrCoordinator? = null
    private var hybridPaddleInitAttempted = false
    private var inpainting: NeuralInpaintingCoordinator? = null
    private var litertInpainting: LiteRTMangaInpaintingEngine? = null
    private var pageInpainter: PageInpaintingEngine? = null

    @Volatile
    var lastDetectMs: Double = 0.0
        internal set

    @Volatile
    var lastSegmentMs: Double = 0.0
        internal set

    @Volatile
    var lastOcrMs: Double = 0.0
        internal set

    @Volatile
    var lastInpaintMs: Double = 0.0
        internal set

    @Volatile
    var lastLeafCount: Int = 0
        internal set

    @Volatile
    var lastBoxCount: Int = 0
        internal set

    @Volatile
    var lastProvider: String = "cpu"
        internal set

    @Volatile
    private var initialized = false
    private var initFailed = false
    private val initMutex = Mutex()

    /**
     * serializes native ONNX inference (analyze/inpaint) against
     * close(). The batch path can call close() before acquiring the translator
     * permit, so this is the primary defense. analyze()/inpaint() hold it across
     * each native OrtSession.run(); close() tryLocks it before freeing sessions.
     * If held at close time, close() logs, skips native free, and leaves [closed]
     * as the backstop — degrades to leak-instead-of-SIGSEGV. close() is non-suspend
     * (main thread), so it uses tryLock rather than runBlocking.
     */
    private val nativeGuard = Mutex()

    // cooperative close flag. close() can race an in-flight
    // analyze()/inpaint() and free native ONNX sessions mid-call past a
    // suspension point (SIGSEGV, not catchable). analyze()/inpaint() poll this
    // before each ONNX call and bail cleanly; [nativeGuard] closes the window.
    @Volatile
    private var closed = false

    // cached translation_diagnostics pref. Resolved lazily (not at
    // construction) to avoid an Injekt cycle during init; cached after first read.
    @Volatile
    private var translationDiagnosticsEnabled: Boolean = false

    @Volatile
    private var diagnosticsResolved: Boolean = false
    private fun resolveDiagnostics(): Boolean {
        if (diagnosticsResolved) return translationDiagnosticsEnabled
        val prefs = try {
            Injekt.get<tachiyomi.domain.translation.TranslationPreferences>()
        } catch (_: Throwable) {
            null
        }
        translationDiagnosticsEnabled = prefs?.translationDiagnostics()?.get() ?: false
        diagnosticsResolved = true
        return translationDiagnosticsEnabled
    }

    @Volatile
    private var ignoreScanlatorWatermarks: Boolean = true

    @Volatile
    private var ignoreScanlatorWatermarksResolved: Boolean = false
    private fun resolveIgnoreScanlatorWatermarks(): Boolean {
        if (ignoreScanlatorWatermarksResolved) return ignoreScanlatorWatermarks
        val prefs = try {
            Injekt.get<tachiyomi.domain.translation.TranslationPreferences>()
        } catch (_: Throwable) {
            null
        }
        ignoreScanlatorWatermarks = prefs?.translationIgnoreScanlatorWatermarks()?.get() ?: true
        ignoreScanlatorWatermarksResolved = true
        return ignoreScanlatorWatermarks
    }

    @Volatile
    private var includeSfx: Boolean = true

    @Volatile
    private var includeSfxResolved: Boolean = false
    private fun resolveIncludeSfx(): Boolean {
        if (includeSfxResolved) return includeSfx
        val prefs = try {
            Injekt.get<tachiyomi.domain.translation.TranslationPreferences>()
        } catch (_: Throwable) {
            null
        }
        includeSfx = prefs?.translationIncludeSfx()?.get() ?: true
        includeSfxResolved = true
        return includeSfx
    }

    // cached reading-order pref (AUTO derives RTL from source
    // language). Resolved lazily to avoid an Injekt cycle during init.
    @Volatile
    private var readingOrderRtl: Boolean = true

    @Volatile
    private var readingOrderPref: tachiyomi.domain.translation.TranslationReadingOrder =
        tachiyomi.domain.translation.TranslationReadingOrder.AUTO

    @Volatile
    private var readingOrderResolved: Boolean = false
    private fun resolveReadingOrderRtl(): Boolean {
        if (readingOrderResolved) return readingOrderRtl
        val prefs = try {
            Injekt.get<tachiyomi.domain.translation.TranslationPreferences>()
        } catch (_: Throwable) {
            null
        }
        val pref = prefs?.translationReadingOrder()?.get()
            ?: tachiyomi.domain.translation.TranslationReadingOrder.AUTO
        readingOrderPref = pref
        readingOrderRtl = when (pref) {
            tachiyomi.domain.translation.TranslationReadingOrder.AUTO ->
                language == TextRecognizerLanguage.JAPANESE
            tachiyomi.domain.translation.TranslationReadingOrder.RTL_MANGA -> true
            tachiyomi.domain.translation.TranslationReadingOrder.LTR_COMIC -> false
        }
        readingOrderResolved = true
        return readingOrderRtl
    }

    val isAvailable: Boolean
        get() = !initFailed && (initialized || modelStore.modelsAvailable() || modelStore.assetsAvailable())

    /** True only after the selected model's neural session is built and usable. */
    fun neuralInpaintAvailable(): Boolean =
        litertInpainting?.isAvailable() == true

    /**
     * Warms up engine sessions outside the timed recognition region.
     */
    suspend fun warmUp() {
        if (isAvailable && !initialized) {
            initialize()
        }
    }

    private suspend fun initialize() {
        initMutex.withLock {
            if (initialized) return
            initFailed = false
            val startTime = System.nanoTime()
            try {
                val paths = modelStore.ensureModels()
                // Auto-routing: the paddle ONNX fallback requests QNN GPU
                // strictly; the factory probes it end-to-end and falls back to
                // a labelled CPU session (cached for the process lifetime).
                val paddleProvider = if (ocrModel == OcrModel.PADDLEOCR_V6_SMALL) {
                    PaddleOcrSessionFactory.resolve(PaddleOcrExecutionProvider.QUALCOMM_QNN_GPU)
                } else {
                    // The free-text mask-only detector used by non-Paddle OCR
                    // keeps its existing automatic/global route. The selector
                    // is scoped to the v6 recognizer + line detector.
                    null
                }
                val visionRoute = HardwareDiscoveryEngine.resolveVisionGpuRoute()
                // LiteRT fp32 vision flatbuffers are strictly optional: when
                // none are deployed, every vision engine stays on its ONNX path.
                val liteRtVision = if (modelStore.liteRtVisionAssetsAvailable()) {
                    try {
                        modelStore.ensureLiteRtVision()
                    } catch (e: Exception) {
                        logcat(LogPriority.WARN, e) {
                            "ONNX init: LiteRT vision deployment failed; ONNX remains authoritative"
                        }
                        null
                    }
                } else {
                    null
                }
                val detectorRoute = resolvePageTextDetectorRoute(visionRoute)
                logcat(LogPriority.INFO) { "ONNX init: starting detector initialization (visionRoute=$visionRoute, detectorRoute=$detectorRoute)" }
                var pageTextDetector = OnnxPageTextDetector()
                val liteRtPageText = liteRtVision?.pageTextDetector
                var detectorInitialized = false
                if (liteRtPageText != null) {
                    pageTextDetector.initializeLiteRt(liteRtPageText, preferGpu = true) {
                        pageTextDetector.initialize(paths.detectorModel, requestedHardwareRoute = detectorRoute)
                    }
                    detectorInitialized = true
                } else if (paths.detectorHtpQdqModel != null && eu.kanade.translation.engines.runtime.onnx.DeviceCapability.isQualcommSnapdragon) {
                    try {
                        pageTextDetector.initialize(
                            paths.detectorHtpQdqModel,
                            requestedHardwareRoute = HardwareDiscoveryEngine.HardwareRoute.QUALCOMM_QNN_HTP,
                        )
                        if (pageTextDetector.executionProviderLabel == "qnn_htp") {
                            detectorInitialized = true
                            logcat(LogPriority.INFO) { "ONNX init: detector_htp_qdq engaged on NPU (qnn_htp)" }
                        } else {
                            logcat(LogPriority.WARN) {
                                "ONNX init: detector_htp_qdq fell back to ${pageTextDetector.executionProviderLabel}; reverting to original detector-v4-s_int8.onnx"
                            }
                            pageTextDetector.close()
                            pageTextDetector = OnnxPageTextDetector()
                        }
                    } catch (e: Exception) {
                        logcat(LogPriority.WARN, e) {
                            "ONNX init: detector_htp_qdq failed; reverting to original detector-v4-s_int8.onnx"
                        }
                        runCatching { pageTextDetector.close() }
                        pageTextDetector = OnnxPageTextDetector()
                    }
                }
                if (!detectorInitialized) {
                    pageTextDetector.initialize(paths.detectorModel, requestedHardwareRoute = detectorRoute)
                }
                detector = pageTextDetector
                logcat(LogPriority.INFO) { "ONNX init: detector OK (provider=${pageTextDetector.executionProviderLabel}), starting OCR initialization (language=$language, model=$ocrModel)" }
                // panel detector is optional context; best-effort
                // init mirrors paddleDet (missing asset -> null, never blocks OCR).
                paths.panelDetectorModel?.let { panelModelFile ->
                    try {
                        val panel = OnnxPanelDetector()
                        val liteRtPanel = liteRtVision?.panelDetector
                        if (liteRtPanel != null) {
                            panel.initializeLiteRt(
                                liteRtPanel,
                                preferGpu = true,
                                context = context,
                                preferNpu = eu.kanade.translation.engines.runtime.onnx.DeviceCapability.supportsLiteRtNpu,
                            ) {
                                panel.initialize(panelModelFile, requestedHardwareRoute = visionRoute)
                            }
                        } else {
                            panel.initialize(panelModelFile, requestedHardwareRoute = visionRoute)
                        }
                        panelDetector = panel
                        logcat(LogPriority.INFO) { "ONNX init: panel detector OK (provider=${panel.executionProviderLabel})" }
                    } catch (e: Exception) {
                        logcat(LogPriority.WARN, e) {
                            "ONNX init: panel detector failed; panel-aware translation context disabled"
                        }
                    }
                }
                paths.bubbleSegmenterModel?.let { bubbleModelFile ->
                    try {
                        val segmenter = OnnxBubbleSegmenter()
                        val segmenterRoute = resolveBubbleSegmenterRoute(visionRoute)
                        val liteRtBubble = liteRtVision?.bubbleSegmenter
                        if (liteRtBubble != null) {
                            segmenter.initializeLiteRt(
                                liteRtBubble,
                                preferGpu = true,
                                context = context,
                                preferNpu = eu.kanade.translation.engines.runtime.onnx.DeviceCapability.supportsLiteRtNpu,
                            ) {
                                segmenter.initialize(bubbleModelFile, requestedHardwareRoute = segmenterRoute)
                            }
                        } else {
                            segmenter.initialize(bubbleModelFile, requestedHardwareRoute = segmenterRoute)
                        }
                        bubbleSegmenter = segmenter
                        logcat(LogPriority.INFO) { "ONNX init: bubble segmenter OK (provider=${segmenter.executionProviderLabel}, requested=$segmenterRoute)" }
                    } catch (e: Exception) {
                        logcat(LogPriority.WARN, e) {
                            "ONNX init: bubble segmenter failed; falling back to heuristic masking"
                        }
                    }
                }
                roiOcrEngine = when (ocrModel) {
                    OcrModel.MANGAOCR -> MangaOcrEngine().also { engine ->
                        val liteRtEncoder = liteRtVision?.ocrEncoder
                        val liteRtInit = liteRtVision?.ocrDecoderInit
                        val liteRtStep = liteRtVision?.ocrDecoderStep
                        if (liteRtEncoder != null && liteRtInit != null && liteRtStep != null) {
                            engine.initializeLiteRt(liteRtEncoder, liteRtInit, liteRtStep, paths.ocrVocab) {
                                engine.initialize(paths.ocrEncoder, paths.ocrDecoderInit, paths.ocrDecoderStep, paths.ocrVocab)
                            }
                        } else {
                            engine.initialize(paths.ocrEncoder, paths.ocrDecoderInit, paths.ocrDecoderStep, paths.ocrVocab)
                        }
                    }
                    OcrModel.PADDLEOCR_V6_SMALL -> PaddleOcrV6SmallEngine().also { engine ->
                        val paddlePaths = modelStore.ensurePaddleOcrV6Small()
                        val activation = PaddleOcrBatchActivationPolicy.currentPinnedB1(
                            requestedProvider = paddleProvider?.requested,
                        )
                        paddleBatchGovernor = PaddleOcrRollingP95HysteresisDowngradePolicy(
                            initialBatchSize = activation.activeBatchSize,
                            maximumBatchSize = activation.activeBatchSize,
                        )
                        paddleBatchGovernorReason = activation.reason
                        val providerConfiguration = if (activation.forceCpuB1EmergencyFallback) {
                            PaddleOcrProviderOverride.cpuB1EmergencyFallback()
                        } else {
                            null
                        }

                        var liteRtInitialized = false
                        if (modelStore.paddleOcrV6LiteRtAssetsAvailable()) {
                            var liteRtDetector: PaddleOcrV6DetEngine? = null
                            try {
                                val liteRtPaths = modelStore.ensurePaddleOcrV6LiteRt()
                                engine.initializeLiteRt(
                                    modelFilesByWidth = liteRtPaths.recognitionModelsByWidth,
                                    dictionaryFile = liteRtPaths.dictionary,
                                    preferGpu = true,
                                    allowXnnpackFallback = true,
                                    numThreads = 4,
                                    fallbackInitializer = {
                                        engine.initialize(
                                            paddlePaths.recognitionModel,
                                            paddlePaths.dictionary,
                                            providerResolution = paddleProvider,
                                            providerConfiguration = providerConfiguration,
                                        )
                                    },
                                )
                                liteRtDetector = PaddleOcrV6DetEngine().also {
                                    it.initializeLiteRt(
                                        modelFile = liteRtPaths.detectorModel,
                                        preferGpu = true,
                                        allowXnnpackFallback = true,
                                        numThreads = 4,
                                        context = context,
                                        preferNpu = eu.kanade.translation.engines.runtime.onnx.DeviceCapability.supportsLiteRtNpu,
                                    )
                                }
                                paddleDet = liteRtDetector
                                liteRtInitialized = true
                                logcat(LogPriority.INFO) {
                                    "LiteRT init: PaddleOCR v6 recognizer and detector configured " +
                                        "(device=gpu, CPU threads=4, CPU fallback enabled)"
                                }
                            } catch (e: Exception) {
                                liteRtDetector?.close()
                                paddleDet = null
                                engine.close()
                                logcat(LogPriority.WARN, e) {
                                    "LiteRT PaddleOCR initialization failed; initializing ONNX recognizer/detector"
                                }
                            }
                        }

                        if (!liteRtInitialized) {
                            engine.initialize(
                                paddlePaths.recognitionModel,
                                paddlePaths.dictionary,
                                providerResolution = paddleProvider,
                                providerConfiguration = providerConfiguration,
                            )
                            if (modelStore.paddleOcrV6DetAvailable() || modelStore.paddleOcrV6DetAssetsAvailable()) {
                                try {
                                    val detPaths = modelStore.ensurePaddleOcrV6Det()
                                    paddleDet = PaddleOcrV6DetEngine().also {
                                        it.initialize(
                                            detPaths.detectionModel,
                                            providerResolution = paddleProvider,
                                        )
                                    }
                                    logcat(LogPriority.INFO) { "ONNX init: PaddleOCR det OK (replaces ink-gap heuristic)" }
                                } catch (e: Exception) {
                                    logcat(LogPriority.WARN, e) {
                                        "ONNX init: PaddleOCR det failed; falling back to ink-gap heuristic"
                                    }
                                }
                            } else {
                                logcat(LogPriority.WARN) {
                                    "ONNX init: PaddleOCR det asset missing; using ink-gap heuristic"
                                }
                            }
                        }

                        paddleDynamicBatchPolicy = if (activation.dynamicPageBatch) {
                            val totalRamBytes = try {
                                val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                                android.app.ActivityManager.MemoryInfo().also { activityManager.getMemoryInfo(it) }.totalMem
                            } catch (_: Throwable) {
                                0L // unknown RAM -> most conservative tier
                            }
                            PaddleOcrDynamicPageBatchPolicy(
                                dictionarySize = engine.dictionarySize,
                                outputBudgetBytes = PaddleOcrDynamicPageBatchPolicy.defaultOutputBudgetBytesFor(totalRamBytes),
                            )
                        } else {
                            null
                        }

                        paddlePageOcrCoordinator = PaddlePageOcrCoordinator(
                            engine = engine,
                            validatedBatchSize = activation.activeBatchSize,
                            dynamicCeiling = ::paddleDynamicCeiling,
                        )
                        engine
                    }
                    OcrModel.MLKIT -> MlKitRoiOcrEngine(language)
                    OcrModel.OCR_48PX_CTC -> Ocr48pxCtcEngine().also { engine ->
                        var liteRtInitialized = false
                        if (modelStore.ocr48pxCtcLiteRtAssetsAvailable()) {
                            try {
                                val liteRtPaths = modelStore.ensureOcr48pxCtcLiteRt()
                                engine.initializeLiteRt(
                                    modelFilesByWidth = liteRtPaths.recognitionModelsByWidth,
                                    dictionaryFile = liteRtPaths.dictionary,
                                    context = context,
                                    // Use LiteRT FP16 CPU (XNNPACK): SM7435 benchmarks showed
                                    // GPU FP16 degrades CJK text and NPU FP16 is ~10x slower
                                    // without static quantization, while XNNPACK preserves ~99% FP32 parity.
                                    preferNpu = false,
                                    preferGpu = false,
                                    allowXnnpackFallback = true,
                                    numThreads = 4,
                                    fallbackInitializer = {
                                        val ctcPaths = modelStore.ensureOcr48pxCtc()
                                        engine.initialize(ctcPaths.recognitionModel, ctcPaths.dictionary)
                                    },
                                )
                                liteRtInitialized = true
                            } catch (e: Exception) {
                                logcat(LogPriority.WARN, e) {
                                    "LiteRT init: OCR 48px CTC failed; falling back to ONNX CPU"
                                }
                            }
                        }
                        if (!liteRtInitialized) {
                            val ctcPaths = modelStore.ensureOcr48pxCtc()
                            engine.initialize(ctcPaths.recognitionModel, ctcPaths.dictionary)
                        }
                    }
                    OcrModel.MANGA_OCR_CHARSPOT_V2_NANO -> MangaOcrCharspotEngine("v2-nano").also { engine ->
                        val csPaths = modelStore.ensureCharspotV2Nano()
                        engine.initialize(csPaths.recognitionModel, csPaths.vocab)
                    }
                    OcrModel.MANGA_OCR_CHARSPOT_V2_SMALL -> MangaOcrCharspotEngine("v2-small").also { engine ->
                        val csPaths = modelStore.ensureCharspotV2Small()
                        engine.initialize(csPaths.recognitionModel, csPaths.vocab)
                    }
                }
                // Load PaddleOCR-v6 det for the neural INPAINTER (free-text erase mask)
                // when neural inpainting is active (BALANCE/QUALITY), or whenever
                // OCR_48PX_CTC is selected so multi-line/vertical crops are split cleanly.
                val shouldLoadNpuDetForFusion = modelStore.paddleOcrV6LiteRtAssetsAvailable() &&
                    eu.kanade.translation.engines.runtime.onnx.DeviceCapability.supportsLiteRtNpu
                if ((shouldLoadPaddleDetForInpainting(ocrModel, inpaintingMode) || ocrModel == OcrModel.OCR_48PX_CTC || shouldLoadNpuDetForFusion) && paddleDet == null) {
                    if (modelStore.paddleOcrV6LiteRtAssetsAvailable()) {
                        try {
                            val liteRtPaths = modelStore.ensurePaddleOcrV6LiteRt()
                            paddleDet = PaddleOcrV6DetEngine().also {
                                it.initializeLiteRt(
                                    modelFile = liteRtPaths.detectorModel,
                                    preferGpu = true,
                                    allowXnnpackFallback = true,
                                    numThreads = 4,
                                    context = context,
                                    preferNpu = eu.kanade.translation.engines.runtime.onnx.DeviceCapability.supportsLiteRtNpu,
                                )
                            }
                            logcat(LogPriority.INFO) {
                                "LiteRT init: PaddleOCR det OK (free-text erase mask for $ocrModel)"
                            }
                        } catch (e: Exception) {
                            logcat(LogPriority.WARN, e) {
                                "LiteRT init: PaddleOCR det failed for inpainter; checking ONNX"
                            }
                        }
                    }
                    if (paddleDet == null && (modelStore.paddleOcrV6DetAvailable() || modelStore.paddleOcrV6DetAssetsAvailable())) {
                        try {
                            val detPaths = modelStore.ensurePaddleOcrV6Det()
                            paddleDet = PaddleOcrV6DetEngine().also {
                                it.initialize(detPaths.detectionModel)
                            }
                            logcat(LogPriority.INFO) {
                                "ONNX init: PaddleOCR det OK (free-text erase mask)"
                            }
                        } catch (e: Exception) {
                            logcat(LogPriority.WARN, e) {
                                "ONNX init: PaddleOCR det failed; free-text erase falls back to detector-v4 boxes"
                            }
                        }
                    } else if (paddleDet == null) {
                        logcat(LogPriority.WARN) {
                            "PaddleOCR det asset missing; free-text erase falls back to detector-v4 boxes"
                        }
                    }
                }
                logcat(LogPriority.INFO) {
                    "ONNX init: OCR OK (backend=${roiOcrEngine!!::class.simpleName}), " +
                        "preparing inpainting (mode=$inpaintingMode model=$neuralInpaintModel)"
                }
                val localInpainting = NeuralInpaintingCoordinator(
                    neuralModel = neuralInpaintModel,
                    hardwareOverride = inpaintingHardwareOverride,
                )
                localInpainting.paddleDetector = paddleDet
                var localLiteRT: LiteRTMangaInpaintingEngine? = null
                if (inpaintingMode.initializesNeuralSessions) {
                    // LiteRT GPU runtime serves Manga LaMa FP16 and AOT-512 FP16.
                    logcat(LogPriority.INFO) {
                        "LiteRT init: preparing $neuralInpaintModel via LiteRT GPU-first runtime"
                    }
                    localLiteRT = LiteRTMangaInpaintingEngine(context, neuralModel = neuralInpaintModel)
                } else {
                    logcat(LogPriority.INFO) { "Neural inpaint init: FAST mode; skipping neural session initialization" }
                }
                inpainting = localInpainting
                litertInpainting = localLiteRT
                pageInpainter = PageInpaintingEngine(
                    mode = inpaintingMode,
                    inpainter = localInpainting,
                    litertInpainter = localLiteRT,
                    neuralModel = neuralInpaintModel,
                )
                if (closed) {
                    freeNativeSessions()
                    return
                }
                initialized = true
                val elapsedMs = (System.nanoTime() - startTime) / 1_000_000
                logcat(LogPriority.INFO) { "RoiPageRecognitionEngine initialized in ${elapsedMs}ms" }
            } catch (e: Exception) {
                initFailed = true
                runCatching { freeNativeSessions() }
                android.util.Log.e("PaddleOCR", "RoiPageRecognitionEngine init failed", e)
                logcat(LogPriority.ERROR, e) { "RoiPageRecognitionEngine init failed, marking unavailable" }
                throw e
            }
        }
    }

    private fun recordPaddleBatchLatencies(
        engine: PaddleOcrV6SmallEngine,
        completedCoordinator: PaddlePageOcrCoordinator,
    ) {
        val governor = paddleBatchGovernor ?: return
        completedCoordinator.lastBatchTrace.forEach { trace ->
            val previous = governor.activeBatchSize
            val sampleMs = PaddleOcrBatchLatencyNormalizer.normalize(
                batchLatencyMs = trace.batchLatencyMs,
                leafCount = trace.leafIdentities.size,
                targetBatchSize = governor.maximumBatchSize,
            )
            val decision = governor.record(sampleMs)
            if (decision.action != PaddleOcrP95Action.HOLD) {
                paddleBatchGovernorReason = decision.reason
                logcat(LogPriority.INFO) {
                    "[paddle_batch_governor] action=${decision.action.name} " +
                        "from=${previous.value} to=${decision.activeBatchSize.value} " +
                        "p95Ms=${decision.rollingP95Ms ?: "n/a"} cap=${governor.maximumBatchSize.value} " +
                        "reason=${decision.reason}"
                }
            }
        }
        if (governor.activeBatchSize != completedCoordinator.validatedBatchSize) {
            paddlePageOcrCoordinator = PaddlePageOcrCoordinator(
                engine = engine,
                validatedBatchSize = governor.activeBatchSize,
                dynamicCeiling = ::paddleDynamicCeiling,
            )
        }
    }

    override suspend fun analyze(bitmap: Bitmap): PageTranslation {
        if (!initialized) initialize()
        // bail before any ONNX call if the engine was closed
        // cooperatively (stop()/language-change raced this call). See [closed].
        if (closed) throw IllegalStateException("ONNX recognition engine closed before analyze")
        // Capture engine refs into locals: close() can run concurrently (it does
        // NOT hold translatorPermit) and nulls these fields mid-analyze. Throwing
        // a catchable IllegalStateException surfaces a retryable failure instead
        // of an NPE crash.
        val localDetector = detector
            ?: throw IllegalStateException("ONNX detector closed mid-analyze")
        val localOcrEngine = roiOcrEngine
            ?: throw IllegalStateException("ONNX OCR engine closed mid-analyze")
        var localPaddlePageCoordinator = paddlePageOcrCoordinator
        val startTime = System.nanoTime()
        EngineMemoryBudget.logSnapshot("analyze_start", bitmap.width, bitmap.height)
        // hold nativeGuard across detect + the per-ROI OCR loop so
        // close() cannot free a native session out from under an in-flight
        // OrtSession.run(). Each native pass (detect + every recognize()) must
        // be inside this critical section.
        var detectMs = 0.0
        var segmentMs = 0.0
        var ocrMs = 0.0
        // Correlated engine stages. The run arrives through the
        // installed TranslationTrace element; outside a traced coroutine every
        // span is a fail-open NO_OP. openRecognitionSpan tracks whichever
        // engine stage is currently open so the outer catch below can settle
        // it with a typed failure (never leaks an unclosed stage_start).
        var openRecognitionSpan: TranslationStageSpan? = null
        var preDetectedPanels: List<FloatArray>? = null
        val analyzed = try {
            nativeGuard.withLock {
                localPaddlePageCoordinator = paddlePageOcrCoordinator
                val pagePaddlePageCoordinator = localPaddlePageCoordinator
                if (closed) throw IllegalStateException("ONNX recognition engine closed before detect")
                val sourcePixels = TranslationTrace.currentRun()?.sourcePixels
                    ?.takeIf { it > 0L }
                    ?: bitmap.width.toLong() * bitmap.height.toLong()
                val detectSpan = TranslationTrace.beginStage(
                    TranslationTraceStage.DETECT,
                    provider = TranslationPipelineDiagnostics.providerFromLabel(localDetector.executionProviderLabel),
                    model = TranslationTraceModel.PAGE_DETECTOR,
                    normalizationUnits = sourcePixels,
                )
                openRecognitionSpan = detectSpan
                val detectStart = System.nanoTime()
                val rawDetections = try {
                    WebtoonSlidingDetector.detectSliding(bitmap) { localDetector.detect(it) }
                } catch (t: Throwable) {
                    detectSpan.end(TranslationTraceOutcome.FAILURE, error = t)
                    openRecognitionSpan = null
                    throw t
                }
                val darkBoostedBitmap = createDarkBoostedBitmap(bitmap)
                val isDarkPage = darkBoostedBitmap != null
                val detections = try {
                    if (darkBoostedBitmap != null) {
                        boostDetectionsWithBitmap(darkBoostedBitmap, rawDetections, localDetector)
                    } else {
                        rawDetections
                    }
                } catch (_: Throwable) {
                    rawDetections
                }
                detectSpan.end(
                    TranslationTraceOutcome.SUCCESS,
                    items = detections.size,
                    registeredProvider = TranslationPipelineDiagnostics.providerFromLabel(localDetector.executionProviderLabel),
                )
                openRecognitionSpan = null
                detectMs = (System.nanoTime() - detectStart) / 1_000_000.0

                var bubbles = detections.filter { it.label == 0 }
                var textDetections = detections.filter { it.label == 1 || it.label == 2 }
                val segmentStart = System.nanoTime()
                val segmenter = bubbleSegmenter
                val isFastNpuSegmenter = segmenter?.executionProviderLabel?.startsWith("litert_npu") == true
                val needsBubbleSegmentation = shouldRunBubbleSegmenterForFusion(bubbles, textDetections, isFastNpuSegmenter)
                val bubbleMasks = if (segmenter != null && needsBubbleSegmentation) {
                    val segmentSpan = TranslationTrace.beginStage(
                        TranslationTraceStage.SEGMENT,
                        provider = TranslationPipelineDiagnostics.providerFromLabel(segmenter.executionProviderLabel),
                        model = TranslationTraceModel.BUBBLE_SEGMENTER,
                        normalizationUnits = sourcePixels,
                    )
                    openRecognitionSpan = segmentSpan
                    try {
                        val segmentTargetBoxes = buildList(bubbles.size + textDetections.size) {
                            bubbles.forEach { add(it.bbox) }
                            textDetections.forEach { if (it.label == 1) add(it.bbox) }
                        }
                        if (segmentTargetBoxes.isEmpty()) {
                            if (WebtoonSlidingDetector.isTallImage(bitmap.width, bitmap.height)) {
                                WebtoonSlidingDetector.segmentSliding(
                                    bitmap = bitmap,
                                    regionBoxes = listOf(intArrayOf(0, 0, bitmap.width, bitmap.height)),
                                ) { segmenter.segment(it) }
                            } else {
                                segmenter.segment(bitmap)
                            }
                        } else {
                            WebtoonSlidingDetector.segmentSliding(
                                bitmap = bitmap,
                                regionBoxes = segmentTargetBoxes,
                            ) { segmenter.segment(it) }
                        }
                    } catch (t: Throwable) {
                        segmentSpan.end(TranslationTraceOutcome.FAILURE, error = t)
                        openRecognitionSpan = null
                        throw t
                    }.also { masks ->
                        segmentSpan.end(
                            TranslationTraceOutcome.SUCCESS,
                            items = masks.size,
                            registeredProvider = TranslationPipelineDiagnostics.providerFromLabel(segmenter.executionProviderLabel),
                        )
                        openRecognitionSpan = null
                    }
                } else {
                    if (segmenter != null) {
                        logcat(LogPriority.INFO) {
                            "ONNX recognition: skipping bubble segmenter (bubbles=${bubbles.size} text=${textDetections.size})"
                        }
                    }
                    emptyList()
                }
                segmentMs = (System.nanoTime() - segmentStart) / 1_000_000.0
                val isTallStrip = WebtoonSlidingDetector.isTallImage(bitmap.width, bitmap.height)
                val effectiveRtlPreview = resolveReadingOrderRtl()
                val fusionPaddleLines = try {
                    paddleDet?.let { det ->
                        val baseLines = runCatching {
                            WebtoonSlidingDetector.detectTextLinesSliding(bitmap) { crop ->
                                det.detectLines(crop)
                            }
                        }.getOrDefault(emptyList())
                        if (darkBoostedBitmap != null) {
                            val boostedLines = runCatching {
                                WebtoonSlidingDetector.detectTextLinesSliding(darkBoostedBitmap) { crop ->
                                    det.detectLines(crop, thresh = 0.18f, boxThresh = 0.30f)
                                }
                            }.getOrDefault(emptyList())
                            mergePaddleTextLines(baseLines, boostedLines)
                        } else {
                            baseLines
                        }
                    }.orEmpty()
                } finally {
                    if (darkBoostedBitmap != null && !darkBoostedBitmap.isRecycled) {
                        darkBoostedBitmap.recycle()
                    }
                }
                val detectedPanels = if (isTallStrip) {
                    null
                } else {
                    panelDetector?.let { pd ->
                        runCatching { pd.detect(bitmap) }.getOrNull()
                    }
                }
                preDetectedPanels = detectedPanels
                val fusedDetections = DetectionFusion.fuse(
                    rtDetrDetections = detections,
                    bubbleMasks = bubbleMasks,
                    paddleLines = fusionPaddleLines,
                    imgWidth = bitmap.width,
                    imgHeight = bitmap.height,
                    panels = detectedPanels.orEmpty(),
                    isDarkPage = isDarkPage,
                )
                bubbles = fusedDetections.filter { it.label == 0 }
                textDetections = fusedDetections.filter { it.label == 1 || it.label == 2 }
                val lockedPageTranslation = PageTranslation(
                    imgWidth = bitmap.width.toFloat(),
                    imgHeight = bitmap.height.toFloat(),
                    recognitionEngine = "onnx",
                    detectionCount = fusedDetections.size,
                    ocrStatus = StageStatus.RUNNING,
                    updatedAt = System.currentTimeMillis(),
                )
                val geometricallyDeduped = dedupeTextDetections(textDetections, bubbles)
                val filteredDetections = suppressCrossLabelDuplicates(geometricallyDeduped, bubbles)
                // stash on the per-page translation so concurrent pages
                // can't overwrite each other's data before inpaint() reads it back.
                lockedPageTranslation.allTextDetections =
                    filteredDetections + (textDetections.filter { it !in filteredDetections && it !in geometricallyDeduped })
                logcat(LogPriority.INFO) {
                    "ONNX recognition detections: rtDetr=${detections.size} fusedAdded=${fusedDetections.size - detections.size} " +
                        "bubbles=${bubbles.size} text=${textDetections.size} " +
                        "geometricText=${geometricallyDeduped.size} filteredText=${filteredDetections.size}"
                }
                val lockedRecognizedBlocks = mutableListOf<RecognizedBlock>()
                val engine = localOcrEngine
                val isWebtoonMode = WebtoonSlidingDetector.isTallImage(bitmap.width, bitmap.height) ||
                    language == TextRecognizerLanguage.KOREAN ||
                    !resolveReadingOrderRtl()
                val isVerticalLanguage = (language == TextRecognizerLanguage.JAPANESE) &&
                    !isWebtoonMode

                val ocrStart = System.nanoTime()
                val ocrSpan = TranslationTrace.beginStage(
                    TranslationTraceStage.OCR,
                    provider = TranslationPipelineDiagnostics.providerFromLabel(localOcrEngine.executionProviderLabel),
                    normalizationUnits = filteredDetections.size.toLong(),
                    model = when (localOcrEngine) {
                        is MangaOcrEngine -> TranslationTraceModel.MANGA_OCR
                        is MangaOcrCharspotEngine -> TranslationTraceModel.CHARSPOT_OCR
                        is PaddleOcrV6SmallEngine -> TranslationTraceModel.PADDLE_OCR
                        else -> TranslationTraceModel.NONE
                    },
                )
                openRecognitionSpan = ocrSpan
                val paddleRegionResults = if (
                    engine is PaddleOcrV6SmallEngine && pagePaddlePageCoordinator != null
                ) {
                    val traceIdentity = TranslationTrace.currentRun()?.identity
                    val pageId = traceIdentity?.page?.takeUnless { it.isBlank() || it == "none" }
                        ?: "roi-page"
                    val pageGeneration = PaddleOcrPageGeneration(
                        pageId = pageId,
                        generation = paddlePageGenerationCounter.incrementAndGet(),
                    )
                    val mode = when (traceIdentity?.mode) {
                        TranslationTraceMode.AUTO -> PaddlePageOcrMode.AUTO
                        TranslationTraceMode.BATCH -> PaddlePageOcrMode.CHAPTER
                        TranslationTraceMode.MANUAL,
                        null,
                        -> PaddlePageOcrMode.MANUAL
                    }
                    pagePaddlePageCoordinator.recognizePage(
                        pageGeneration = pageGeneration,
                        bitmap = bitmap,
                        detections = filteredDetections,
                        paddleDet = paddleDet,
                        language = language,
                        isVerticalLanguage = isVerticalLanguage,
                        mode = mode,
                        isClosed = { closed },
                    ).also { results ->
                        val waitMs = pagePaddlePageCoordinator.lastBatchTrace.sumOf {
                            it.queueWaitMs + it.admissionWaitMs
                        }
                        logcat(LogPriority.INFO) {
                            "Paddle page generation=${pageGeneration.generation} mode=${mode.name.lowercase()} " +
                                "leaves=${pagePaddlePageCoordinator.lastResolvedLeafCount} " +
                                "batches=${pagePaddlePageCoordinator.lastBatchTrace.size} waitMs=$waitMs"
                        }
                        recordPaddleBatchLatencies(engine, pagePaddlePageCoordinator)
                    }
                } else {
                    null
                }
                if (!engine.prefersHorizontalText) {
                    if (closed) throw IllegalStateException("ONNX recognition engine closed before batch OCR")
                    val useMangaOcrHybrid = engine is MangaOcrEngine && language == TextRecognizerLanguage.JAPANESE
                    val fallbackCoordinator = if (useMangaOcrHybrid) ensureHybridPaddleFallback() else null
                    val preRoutedToPaddle = mutableListOf<Int>()
                    val primaryBatchIndices = mutableListOf<Int>()
                    for (i in filteredDetections.indices) {
                        val det = filteredDetections[i]
                        val boxW = (det.bbox[2] - det.bbox[0]).toFloat()
                        val boxH = (det.bbox[3] - det.bbox[1]).toFloat()
                        if (useMangaOcrHybrid &&
                            fallbackCoordinator != null &&
                            MangaOcrHallucinationDetector.shouldPreferPaddleForRegion(boxW, boxH, det.label)
                        ) {
                            preRoutedToPaddle.add(i)
                        } else {
                            primaryBatchIndices.add(i)
                        }
                    }

                    val rawTextsByIndex = MutableList(filteredDetections.size) { "" }
                    if (primaryBatchIndices.isNotEmpty()) {
                        val crops = primaryBatchIndices.map { idx ->
                            val detection = filteredDetections[idx]
                            cropBitmap(bitmap, detection.bbox[0], detection.bbox[1], detection.bbox[2], detection.bbox[3])
                        }
                        val batchResults = try {
                            if (engine is MangaOcrCharspotEngine) {
                                crops.map { crop ->
                                    if (MangaOcrCharspotEngine.shouldSplitLargeHorizontalBlock(crop.width, crop.height)) {
                                        engine.recognizeLargeHorizontalBlock(crop, paddleDet)
                                    } else {
                                        engine.recognizeWithConf(crop)
                                    }
                                }
                            } else {
                                engine.recognizeBatchWithConf(crops)
                            }
                        } catch (e: Exception) {
                            logcat(LogPriority.ERROR, e) { "Failed batch OCR recognition" }
                            emptyList()
                        } finally {
                            crops.forEach { it.recycle() }
                        }
                        primaryBatchIndices.forEachIndexed { batchIdx, origIdx ->
                            rawTextsByIndex[origIdx] = batchResults.getOrNull(batchIdx)?.first ?: ""
                        }
                    }

                    val hallucinatedIndices = if (useMangaOcrHybrid) {
                        primaryBatchIndices.filter { idx ->
                            MangaOcrHallucinationDetector.isLikelyHallucination(rawTextsByIndex[idx])
                        }
                    } else {
                        emptyList()
                    }
                    val fallbackIndices = preRoutedToPaddle + hallucinatedIndices
                    if (fallbackIndices.isNotEmpty()) {
                        if (fallbackCoordinator != null && !closed) {
                            val fallbackDetections = fallbackIndices.map { filteredDetections[it] }
                            val traceIdentity = TranslationTrace.currentRun()?.identity
                            val pageId = traceIdentity?.page?.takeUnless { it.isBlank() || it == "none" }
                                ?: "roi-hybrid-page"
                            val pageGeneration = PaddleOcrPageGeneration(
                                pageId = pageId,
                                generation = paddlePageGenerationCounter.incrementAndGet(),
                            )
                            val mode = when (traceIdentity?.mode) {
                                TranslationTraceMode.AUTO -> PaddlePageOcrMode.AUTO
                                TranslationTraceMode.BATCH -> PaddlePageOcrMode.CHAPTER
                                TranslationTraceMode.MANUAL,
                                null,
                                -> PaddlePageOcrMode.MANUAL
                            }
                            val fallbackResults = try {
                                fallbackCoordinator.recognizePage(
                                    pageGeneration = pageGeneration,
                                    bitmap = bitmap,
                                    detections = fallbackDetections,
                                    paddleDet = paddleDet ?: hybridPaddleDet,
                                    language = language,
                                    isVerticalLanguage = isVerticalLanguage,
                                    mode = mode,
                                    isClosed = { closed },
                                )
                            } catch (e: Exception) {
                                logcat(LogPriority.WARN, e) { "Hybrid MangaOCR->PaddleOCR fallback failed" }
                                emptyList()
                            }
                            fallbackIndices.forEachIndexed { localIdx, origIdx ->
                                val replacement = fallbackResults.getOrNull(localIdx)?.text.orEmpty()
                                if (replacement.isNotBlank()) {
                                    rawTextsByIndex[origIdx] = replacement
                                } else if (origIdx in preRoutedToPaddle && !closed) {
                                    // If Paddle returned blank for a pre-routed box, retry the primary engine.
                                    val det = filteredDetections[origIdx]
                                    val retryCrop = cropBitmap(bitmap, det.bbox[0], det.bbox[1], det.bbox[2], det.bbox[3])
                                    try {
                                        rawTextsByIndex[origIdx] = engine.recognizeWithConf(retryCrop).first
                                    } catch (_: Exception) {
                                        rawTextsByIndex[origIdx] = ""
                                    } finally {
                                        retryCrop.recycle()
                                    }
                                } else if (origIdx in hallucinatedIndices) {
                                    rawTextsByIndex[origIdx] = ""
                                }
                            }
                            logcat(LogPriority.INFO) {
                                "Hybrid MangaOCR->PaddleOCR fallback: preRouted=${preRoutedToPaddle.size} hallucinated=${hallucinatedIndices.size}"
                            }
                        } else {
                            for (idx in hallucinatedIndices) {
                                rawTextsByIndex[idx] = ""
                            }
                        }
                    }

                    val emptyMlKitIndices = if (engine is MlKitRoiOcrEngine) {
                        primaryBatchIndices.filter { idx -> rawTextsByIndex[idx].isBlank() }
                    } else {
                        emptyList()
                    }
                    val mlKitFallbackCoordinator = if (emptyMlKitIndices.isNotEmpty()) {
                        ensureHybridPaddleFallback()
                    } else {
                        null
                    }
                    if (emptyMlKitIndices.isNotEmpty() && mlKitFallbackCoordinator != null && !closed) {
                        val fallbackDetections = emptyMlKitIndices.map { filteredDetections[it] }
                        val pageGeneration = PaddleOcrPageGeneration(
                            pageId = "mlkit-multilingual-fallback",
                            generation = paddlePageGenerationCounter.incrementAndGet(),
                        )
                        val fallbackResults = runCatching {
                            mlKitFallbackCoordinator.recognizePage(
                                pageGeneration = pageGeneration,
                                bitmap = bitmap,
                                detections = fallbackDetections,
                                paddleDet = paddleDet ?: hybridPaddleDet,
                                language = TextRecognizerLanguage.JAPANESE,
                                isVerticalLanguage = true,
                                mode = PaddlePageOcrMode.MANUAL,
                                isClosed = { closed },
                            )
                        }.getOrDefault(emptyList())
                        var recovered = 0
                        emptyMlKitIndices.forEachIndexed { localIdx, origIdx ->
                            val candidate = fallbackResults.getOrNull(localIdx)?.text.orEmpty().trim()
                            if (candidate.isNotBlank() &&
                                (OcrTextFilter.isUsable(candidate, language) ||
                                    OcrTextFilter.isUsable(candidate, TextRecognizerLanguage.JAPANESE))
                            ) {
                                rawTextsByIndex[origIdx] = candidate
                                recovered++
                            }
                        }
                        if (recovered > 0) {
                            logcat(LogPriority.INFO) {
                                "ML Kit multilingual PaddleOCR fallback recovered $recovered/${emptyMlKitIndices.size} blank block(s)"
                            }
                        }
                    }

                    for (i in filteredDetections.indices) {
                        val detection = filteredDetections[i]
                        val bbox = detection.bbox
                        val rawText = rawTextsByIndex[i]
                        val normalizedText = OcrTextFilter.normalizeRecognizedText(rawText, language)
                        val text = when {
                            OcrTextFilter.isUsable(normalizedText, language) -> normalizedText
                            engine is MlKitRoiOcrEngine && i in emptyMlKitIndices &&
                                OcrTextFilter.isUsable(normalizedText, TextRecognizerLanguage.JAPANESE) -> normalizedText
                            else -> ""
                        }

                        if (resolveDiagnostics()) {
                            logcat(LogPriority.INFO) {
                                "[ocr_block] box=[${bbox[0].toInt()},${bbox[1].toInt()},${bbox[2].toInt()},${bbox[3].toInt()}] " +
                                    "size=${(bbox[2] - bbox[0]).toInt()}x${(bbox[3] - bbox[1]).toInt()} rotated=no " +
                                    "chars=${text.length}"
                            }
                        }
                        val boxWidth = (bbox[2] - bbox[0]).toFloat()
                        val boxHeight = (bbox[3] - bbox[1]).toFloat()
                        val centerX = (bbox[0] + bbox[2]) / 2.0
                        val centerY = (bbox[1] + bbox[3]) / 2.0
                        val rawParent = selectParentBubble(detection, bbox, bubbles, centerX, centerY)
                        val parentBbox = rawParent?.let { rp ->
                            val siblings = bubbles.filter { it !== rp }.map { it.bbox }
                            trimParentBbox(rp.bbox, bbox, siblings)
                        } ?: rawParent?.bbox
                        val renderColors = RenderColorEstimator.estimate(
                            bitmap,
                            bbox[0],
                            bbox[1],
                            bbox[2],
                            bbox[3],
                            parentBbox,
                        )
                        val direction = if (isVerticalLanguage && boxHeight > boxWidth * 1.2f) "TTB" else "LTR"
                        lockedRecognizedBlocks.add(
                            RecognizedBlock(
                                detection = detection,
                                block = TranslationBlock(
                                    text = text,
                                    width = boxWidth,
                                    height = boxHeight,
                                    x = bbox[0].toFloat(),
                                    y = bbox[1].toFloat(),
                                    symWidth = boxWidth * 0.1f,
                                    symHeight = boxHeight * 0.1f,
                                    angle = 0f,
                                    label = detection.label,
                                    score = detection.score,
                                    parentX = parentBbox?.get(0)?.toFloat() ?: 0f,
                                    parentY = parentBbox?.get(1)?.toFloat() ?: 0f,
                                    parentWidth = parentBbox?.let { (it[2] - it[0]).toFloat() } ?: 0f,
                                    parentHeight = parentBbox?.let { (it[3] - it[1]).toFloat() } ?: 0f,
                                    textColor = renderColors.first,
                                    strokeColor = renderColors.second,
                                    strokeWidth = renderColors.third,
                                    direction = direction,
                                    segmentationMask = selectBestBubbleMask(bbox, bubbleMasks),
                                ),
                            ),
                        )
                    }
                } else {
                    for ((detectionIndex, detection) in filteredDetections.withIndex()) {
                        // The Paddle adapter has already completed every final
                        // line/glyph leaf for this page. Other horizontal engines
                        // stay on the original sequential crop path below.
                        if (paddleRegionResults != null) {
                            if (closed) throw IllegalStateException("ONNX recognition engine closed during OCR mapping")
                            val result = paddleRegionResults.getOrNull(detectionIndex)
                                ?: error("Paddle page result missing for region=$detectionIndex")
                            val text = result.text
                            val rotatedForOcr = result.rotatedForOcr
                            if (resolveDiagnostics()) {
                                logcat(LogPriority.INFO) {
                                    "[ocr_block] box=[${detection.bbox[0].toInt()},${detection.bbox[1].toInt()},${detection.bbox[2].toInt()},${detection.bbox[3].toInt()}] " +
                                        "size=${(detection.bbox[2] - detection.bbox[0]).toInt()}x${(detection.bbox[3] - detection.bbox[1]).toInt()} " +
                                        "rotated=${if (rotatedForOcr) "90ccw" else "no"} chars=${text.length}"
                                }
                            }
                            appendRecognizedBlock(
                                bitmap = bitmap,
                                detection = detection,
                                text = text,
                                isVerticalLanguage = isVerticalLanguage,
                                bubbles = bubbles,
                                bubbleMasks = bubbleMasks,
                                lockedRecognizedBlocks = lockedRecognizedBlocks,
                            )
                            continue
                        }

                        // cooperative close — bail out of the per-ROI OCR
                        // loop if close() ran between iterations, before the native call.
                        if (closed) throw IllegalStateException("ONNX recognition engine closed during OCR loop")
                        // horizontal-line engines (PaddleOCR) need context
                        // padding to avoid edge-effect failures; native-vertical engines
                        // get tight unbounded crops.
                        val pad = 12
                        val unpaddedCrop = cropBitmap(bitmap, detection.bbox[0], detection.bbox[1], detection.bbox[2], detection.bbox[3])
                        val crop = cropBitmap(bitmap, detection.bbox[0] - pad, detection.bbox[1] - pad, detection.bbox[2] + pad, detection.bbox[3] + pad)
                        val bbox = detection.bbox
                        val boxWidthPre = (bbox[2] - bbox[0]).toFloat()
                        val boxHeightPre = (bbox[3] - bbox[1]).toFloat()
                        val tallVertical = isVerticalLanguage && boxHeightPre > boxWidthPre * 1.5f
                        val paddleMultiLine = paddleDet != null
                        val paddleVerticalHeuristic = isVerticalLanguage &&
                            paddleDet == null &&
                            boxHeightPre > boxWidthPre * 1.5f
                        var rotatedForOcr = false
                        val text = try {
                            when {
                                paddleMultiLine -> {
                                    rotatedForOcr = tallVertical
                                    var rawText = recognizeMultiLine(engine, crop, paddleDet, tallVertical)
                                    if (rawText.isEmpty() && isVerticalLanguage && boxHeightPre > boxWidthPre) {
                                        rotatedForOcr = true
                                        val fallbackText = recognizeMultiLine(engine, unpaddedCrop, null, verticalFallback = true)
                                        if (fallbackText.isNotEmpty()) rawText = fallbackText
                                    }
                                    rawText
                                }
                                paddleVerticalHeuristic -> {
                                    rotatedForOcr = true
                                    recognizeMultiLine(engine, unpaddedCrop, paddleDet, verticalFallback = true)
                                }
                                else -> {
                                    val rawText = engine.recognizeWithConf(crop).first
                                    if (OcrTextFilter.isUsable(rawText, language)) rawText else ""
                                }
                            }
                        } catch (e: Exception) {
                            logcat(LogPriority.ERROR, e) { "Failed to recognize text in box" }
                            ""
                        } finally {
                            if (crop !== unpaddedCrop) {
                                crop.recycle()
                            }
                            unpaddedCrop.recycle()
                        }
                        // per-block OCR diagnostics, gated by the opt-in
                        // translation_diagnostics pref so recognition quality is inspectable.
                        if (resolveDiagnostics()) {
                            logcat(LogPriority.INFO) {
                                "[ocr_block] box=[${bbox[0].toInt()},${bbox[1].toInt()},${bbox[2].toInt()},${bbox[3].toInt()}] " +
                                    "size=${(bbox[2] - bbox[0]).toInt()}x${(bbox[3] - bbox[1]).toInt()} " +
                                    "rotated=${if (rotatedForOcr) "90ccw" else "no"} chars=${text.length}"
                            }
                        }
                        appendRecognizedBlock(
                            bitmap = bitmap,
                            detection = detection,
                            text = text,
                            isVerticalLanguage = isVerticalLanguage,
                            bubbles = bubbles,
                            bubbleMasks = bubbleMasks,
                            lockedRecognizedBlocks = lockedRecognizedBlocks,
                        )
                    }
                }
                ocrMs = (System.nanoTime() - ocrStart) / 1_000_000.0
                ocrSpan.end(
                    TranslationTraceOutcome.SUCCESS,
                    items = lockedRecognizedBlocks.size,
                    registeredProvider = TranslationPipelineDiagnostics.providerFromLabel(localOcrEngine.executionProviderLabel),
                )
                openRecognitionSpan = null
                RecognizedAnalyzeResult(lockedPageTranslation, lockedRecognizedBlocks)
            }
        } catch (t: Throwable) {
            // Settle whichever engine stage was still open (detect/segment/ocr)
            // so a mid-recognition throw never leaves a stage_start unclosed.
            openRecognitionSpan?.end(TranslationTraceOutcome.FAILURE, error = t)
            openRecognitionSpan = null
            throw t
        } finally {
            if (closed && initialized) {
                if (nativeGuard.tryLock()) {
                    try {
                        freeNativeSessions()
                    } finally {
                        nativeGuard.unlock()
                    }
                }
            }
        }
        val pageTranslation = analyzed.pageTranslation
        val recognizedBlocks = analyzed.recognizedBlocks
        val finalRecognizedBlocks = removePostOcrDuplicateBlocks(recognizedBlocks)
        // second dedupe pass. removePostOcrDuplicateBlocks only
        // collapses identical-text overlaps; this collapses remaining geometric
        // overlaps (cross-label, differing-text) so two overlapping boxes never
        // reach the renderer.
        val dedupedBlocks = OcrBlockDeduper.dedupeGeometricOverlaps(
            finalRecognizedBlocks.map { it.block },
        )
        val droppedByGeoDedupe = finalRecognizedBlocks.size - dedupedBlocks.size
        if (droppedByGeoDedupe > 0) {
            logcat(LogPriority.INFO) {
                "Geometric block dedupe dropped $droppedByGeoDedupe overlapping block(s) after OCR"
            }
        }
        val filteredBlocks = if (resolveIgnoreScanlatorWatermarks()) {
            val (watermarks, kept) = dedupedBlocks.partition { block ->
                ScanlatorWatermarkFilter.isScanlatorWatermark(block.text, block.label)
            }
            if (watermarks.isNotEmpty()) {
                val droppedBoxes = watermarks.map { block ->
                    intArrayOf(
                        block.x.toInt(),
                        block.y.toInt(),
                        (block.x + block.width).toInt(),
                        (block.y + block.height).toInt(),
                    )
                }
                pageTranslation.allTextDetections = pageTranslation.allTextDetections.filterNot { det ->
                    det.label == 2 && droppedBoxes.any { box ->
                        BoxGeometry.iou(det.bbox, box) >= 0.85f
                    }
                }
                logcat(LogPriority.INFO) {
                    "ScanlatorWatermarkFilter skipped ${watermarks.size} free-text watermark/credit block(s)"
                }
            }
            kept
        } else {
            dedupedBlocks
        }
        val sfxFilteredBlocks = run {
            val allowSfx = resolveIncludeSfx()
            val isLatinSourceLang = language in LATIN_SOURCE_LANGUAGES
            val (droppedSfx, kept) = filteredBlocks.partition { block ->
                val isStandaloneFreeText = block.label == 2 &&
                    block.parentWidth <= 0f &&
                    block.parentHeight <= 0f &&
                    block.segmentationMask == null
                if (!isStandaloneFreeText) {
                    false
                } else if (!allowSfx) {
                    true
                } else if (isLatinSourceLang && isResidualCjkSfx(block.text)) {
                    // English/Latin scans often retain raw Japanese/CJK hand-drawn SFX over art;
                    // multilingual OCR reads them and translators emit garbled words.
                    true
                } else {
                    // Even with SFX enabled, skip tiny low-confidence 1-2 char SFX over art
                    // to protect character faces from unnecessary inpainting smudges.
                    block.score < 0.45f && block.text.trim().length <= 2
                }
            }
            if (droppedSfx.isNotEmpty()) {
                val droppedBoxes = droppedSfx.map { block ->
                    intArrayOf(
                        block.x.toInt(),
                        block.y.toInt(),
                        (block.x + block.width).toInt(),
                        (block.y + block.height).toInt(),
                    )
                }
                pageTranslation.allTextDetections = pageTranslation.allTextDetections.filterNot { det ->
                    det.label == 2 && droppedBoxes.any { box ->
                        BoxGeometry.iou(det.bbox, box) >= 0.85f
                    }
                }
                logcat(LogPriority.INFO) {
                    "SFX filter (includeSfx=$allowSfx) preserved ${droppedSfx.size} free-text/SFX region(s) untouched"
                }
            }
            kept
        }
        pageTranslation.blocks.addAll(sfxFilteredBlocks)
        pageTranslation.ocrBlockCount = pageTranslation.blocks.size
        pageTranslation.ocrStatus = StageStatus.READY
        pageTranslation.updatedAt = System.currentTimeMillis()
        // assign OCR blocks to panels now that the block list is
        // frozen. See assignPanels() for the conservative no-fallback policy.
        assignPanels(bitmap, pageTranslation, preDetectedPanels = preDetectedPanels)
        // capture the durable inpaint mask at OCR time, before
        // translation/watermark filtering removes blocks and before the page is
        // persisted (allTextDetections is @Transient). Persisting it means a
        // resumed batch still erases detector-only + watermark regions, not just
        // the surviving OCR blocks. See PageInpaintingPlanner + contract #14.
        pageTranslation.inpaintMaskBoxes = PageInpaintingPlanner.computeMask(pageTranslation)
        val rawAnalyzedBlocks = pageTranslation.blocks.size
        val emptyOcrCount = pageTranslation.blocks.count { it.text.isBlank() }
        if (emptyOcrCount > 0) {
            // Strip blank-text OCR blocks AFTER PageInpaintingPlanner.computeMask has
            // suppressed overlapping detector-only candidates so direct callers and
            // batch loops never run translation or inpainting on empty OCR regions.
            pageTranslation.blocks.removeAll { it.text.isBlank() }
            pageTranslation.ocrBlockCount = pageTranslation.blocks.size
        }
        val elapsedMs = (System.nanoTime() - startTime) / 1_000_000
        val paddleBatchSize = localPaddlePageCoordinator?.validatedBatchSize?.value ?: 1
        val paddleBatched = localPaddlePageCoordinator != null && paddleBatchSize > 1
        val paddleDynamic = localPaddlePageCoordinator != null && paddleDynamicBatchPolicy != null
        val paddleGovernorReason = if (localPaddlePageCoordinator != null) {
            paddleBatchGovernorReason
        } else {
            "not_paddle"
        }
        logcat(LogPriority.INFO) {
            // Per-engine provider labels report the providers actually used;
            // a device-wide route can differ from an individual engine's route.
            "[translation_perf] " +
                "providers(detector=${detector?.executionProviderLabel ?: "n/a"}, " +
                "segmenter=${bubbleSegmenter?.executionProviderLabel ?: "n/a"}, " +
                "panel=${panelDetector?.executionProviderLabel ?: "n/a"}, " +
                "ocr=${localOcrEngine.executionProviderLabel}) " +
                "stage=recognition total=${elapsedMs}ms detector=${detectMs}ms segmenter=${segmentMs}ms " +
                "ocr=${ocrMs}ms (blocks=${pageTranslation.blocks.size} batched=$paddleBatched " +
                "batchSize=$paddleBatchSize dynamic=$paddleDynamic governorReason=$paddleGovernorReason)"
        }
        logcat(LogPriority.INFO) {
            "RoiPageRecognitionEngine analyzed $rawAnalyzedBlocks blocks " +
                "kept=${pageTranslation.blocks.size} emptyOcr=$emptyOcrCount in ${elapsedMs}ms"
        }
        lastDetectMs = detectMs
        lastSegmentMs = segmentMs
        lastOcrMs = ocrMs
        lastLeafCount = localPaddlePageCoordinator?.lastResolvedLeafCount ?: pageTranslation.detectionCount
        lastBoxCount = pageTranslation.detectionCount
        lastProvider = localOcrEngine.executionProviderLabel
        return pageTranslation
    }

    override suspend fun inpaint(bitmap: Bitmap, pageTranslation: PageTranslation): Bitmap? {
        if (!initialized) initialize()
        if (closed) {
            pageTranslation.inpaintStatus = StageStatus.FAILED
            pageTranslation.errorMessage = "ONNX recognition engine closed before inpaint"
            pageTranslation.updatedAt = System.currentTimeMillis()
            return null
        }
        // Hold nativeGuard across inpaint so close() cannot free the AOT
        // inpainter's native session mid-run. Re-check [closed] inside the
        // lock. PageInpaintingEngine owns box and mask computation.
        // The correlated inpaint stage reports AOT provenance from the
        // inpainter's execution-proven route (lastAcceptedRoute) after
        // inference as `provenProvider`; this adapter has no registration
        // result to report.
        val inpaintSpan = TranslationTrace.beginStage(
            TranslationTraceStage.INPAINT,
            normalizationUnits = DeviceStageNormalization.regionArea(pageTranslation.blocks),
            model = if (inpaintingMode.initializesNeuralSessions &&
                (litertInpainting?.isAvailable() == true || inpainting?.isInitialized() == true)
            ) {
                TranslationTraceModel.AOT_GAN
            } else {
                TranslationTraceModel.NONE
            },
        )
        val inpaintStart = System.nanoTime()
        val result = try {
            nativeGuard.withLock {
                if (closed) {
                    pageTranslation.inpaintStatus = StageStatus.FAILED
                    pageTranslation.errorMessage = "ONNX recognition engine closed before inpaint"
                    pageTranslation.updatedAt = System.currentTimeMillis()
                    null
                } else {
                    val activePageInpainter = pageInpainter ?: PageInpaintingEngine(
                        mode = inpaintingMode,
                        inpainter = inpainting ?: NeuralInpaintingCoordinator(
                            neuralModel = neuralInpaintModel,
                            hardwareOverride = inpaintingHardwareOverride,
                        ),
                        litertInpainter = litertInpainting,
                        neuralModel = neuralInpaintModel,
                    )
                    activePageInpainter.inpaint(bitmap, pageTranslation)
                }
            }
        } catch (t: Throwable) {
            inpaintSpan.end(TranslationTraceOutcome.FAILURE, error = t)
            throw t
        } finally {
            if (closed && initialized) {
                if (nativeGuard.tryLock()) {
                    try {
                        freeNativeSessions()
                    } finally {
                        nativeGuard.unlock()
                    }
                }
            }
        }
        val inpaintMs = (System.nanoTime() - inpaintStart) / 1_000_000.0
        lastInpaintMs = inpaintMs
        inpaintSpan.end(
            if (result == null) TranslationTraceOutcome.FAILURE else TranslationTraceOutcome.SUCCESS,
            provenProvider = TranslationPipelineDiagnostics.providerFromLabel(inpainting?.lastAcceptedRoute),
        )
        logcat(LogPriority.INFO) {
            // inpaintRoute reports the provider that actually handled inference.
            "[translation_perf] " +
                "stage=inpainting total=${inpaintMs}ms mode=$inpaintingMode maskBoxes=${pageTranslation.inpaintMaskBoxes.size} " +
                "inpaintRoute=${inpainting?.lastAcceptedRoute ?: "n/a"}"
        }
        return result
    }

    private fun appendRecognizedBlock(
        bitmap: Bitmap,
        detection: Detection,
        text: String,
        isVerticalLanguage: Boolean,
        bubbles: List<Detection>,
        bubbleMasks: List<BubbleMaskRle>,
        lockedRecognizedBlocks: MutableList<RecognizedBlock>,
    ) {
        val bbox = detection.bbox
        val boxWidth = (bbox[2] - bbox[0]).toFloat()
        val boxHeight = (bbox[3] - bbox[1]).toFloat()
        val centerX = (bbox[0] + bbox[2]) / 2.0
        val centerY = (bbox[1] + bbox[3]) / 2.0
        val rawParent = selectParentBubble(detection, bbox, bubbles, centerX, centerY)
        val parentBbox = rawParent?.let { rp ->
            val siblings = bubbles.filter { it !== rp }.map { it.bbox }
            trimParentBbox(rp.bbox, bbox, siblings)
        } ?: rawParent?.bbox
        val renderColors = RenderColorEstimator.estimate(
            bitmap,
            bbox[0],
            bbox[1],
            bbox[2],
            bbox[3],
            parentBbox,
        )
        val direction = if (isVerticalLanguage && boxHeight > boxWidth * 1.2f) "TTB" else "LTR"
        lockedRecognizedBlocks.add(
            RecognizedBlock(
                detection = detection,
                block = TranslationBlock(
                    text = text,
                    width = boxWidth,
                    height = boxHeight,
                    x = bbox[0].toFloat(),
                    y = bbox[1].toFloat(),
                    symWidth = boxWidth * 0.1f,
                    symHeight = boxHeight * 0.1f,
                    angle = 0f,
                    label = detection.label,
                    score = detection.score,
                    parentX = parentBbox?.get(0)?.toFloat() ?: 0f,
                    parentY = parentBbox?.get(1)?.toFloat() ?: 0f,
                    parentWidth = parentBbox?.let { (it[2] - it[0]).toFloat() } ?: 0f,
                    parentHeight = parentBbox?.let { (it[3] - it[1]).toFloat() } ?: 0f,
                    textColor = renderColors.first,
                    strokeColor = renderColors.second,
                    strokeWidth = renderColors.third,
                    direction = direction,
                    segmentationMask = selectBestBubbleMask(bbox, bubbleMasks),
                ),
            ),
        )
    }

    private fun selectBestBubbleMask(
        bbox: IntArray,
        bubbleMasks: List<eu.kanade.translation.model.BubbleMaskRle>,
    ): eu.kanade.translation.model.BubbleMaskRle? {
        if (bubbleMasks.isEmpty() || bbox.size < 4) return null
        var best: eu.kanade.translation.model.BubbleMaskRle? = null
        var bestOverlap = 0
        for (rle in bubbleMasks) {
            val overlap = rle.overlapPixels(bbox[0], bbox[1], bbox[2], bbox[3])
            if (overlap > bestOverlap) {
                bestOverlap = overlap
                best = rle
            }
        }
        return best
    }

    /**
     * run panel detection on the page bitmap and assign each final
     * OCR block to a panel via [PanelAssignment]. Mutates the block list in
     * place: sets [TranslationBlock.panelIndex], [TranslationBlock.panelAssignment],
     * [TranslationBlock.panelContainment]. No-op when the panel detector is not
     * loaded (panel-less translation, the prior behaviour).
     *
     * Conservative policy enforced here, NOT silent fallback:
     *  - owned blocks get a real panelIndex (reading-order).
     *  - spanning / free_floating / orphan / invalid blocks keep panelIndex=null
     *    and are surfaced to the translator as page-level context. They are
     *    NEVER attached to the nearest panel — that would poison speaker and
     *    pronoun inference, the exact failure mode panel context exists to fix.
     *  - every non-OWNED block is logged so a flaky panel model is visible.
     *
     * Panel boxes are sorted into reading order (XY-cut, RTL-aware for manga)
     * BEFORE assignment so panelIndex is the reading-order index the translator
     * will see in the prompt, not the raw detector order.
     */
    private fun assignPanels(
        bitmap: Bitmap,
        pageTranslation: PageTranslation,
        preDetectedPanels: List<FloatArray>? = null,
    ) {
        val pd = panelDetector ?: return
        if (pageTranslation.blocks.isEmpty()) return
        // derive stable bubble indices from parent geometry BEFORE
        // panel assignment (see assignBubbleIndices). Must run first so the
        // bubbleIndex is present on each block before panel fields are set.
        assignBubbleIndices(pageTranslation)
        val configuredRtl = resolveReadingOrderRtl()
        val effectiveRtl = resolveEffectiveReadingOrderRtl(
            pref = readingOrderPref,
            configuredLanguage = language,
            recognizedTexts = pageTranslation.blocks.map { it.text },
        )
        if (effectiveRtl != configuredRtl) {
            logcat(LogPriority.INFO) {
                "Script auto-detect reading-order override: configured=$language (rtl=$configuredRtl) -> effectiveRtl=$effectiveRtl"
            }
        }
        val isWebtoonMode = WebtoonSlidingDetector.isTallImage(bitmap.width, bitmap.height) ||
            (language == TextRecognizerLanguage.KOREAN && !effectiveRtl) ||
            !effectiveRtl
        if (isWebtoonMode) {
            logcat(LogPriority.INFO) { "Panel detection bypassed for webtoon / LTR reading order" }
            return
        }
        val panels: List<FloatArray> = preDetectedPanels ?: try {
            pd.detect(bitmap)
        } catch (e: Exception) {
            // Detection threw (closed session, native error). Fail loudly but do
            // NOT crash OCR/translation — blocks keep panelAssignment="none" and
            // the prompt layer treats missing panel context as panel-less.
            logcat(LogPriority.ERROR, e) {
                "Panel detection failed; page will be translated without panel context"
            }
            return
        }
        if (panels.isEmpty()) {
            // Text present but 0 panels: the broken/full-bleed page case. Mark
            // every block ORPHAN so the translator sees explicit page-level context.
            pageTranslation.blocks.forEach { block ->
                val res = PanelAssignment.noPanels(boxValid = PanelAssignment.isValidBox(block.x, block.y, block.x + block.width, block.y + block.height))
                applyAssignment(pageTranslation, block, res)
            }
            logcat(LogPriority.INFO) {
                "Panel detection: 0 panels for page with ${pageTranslation.blocks.size} block(s) — marked orphan (broken/full-bleed page)"
            }
            return
        }

        val orderedPanels = ReadingOrderSorter.readingOrderPanels(panels, effectiveRtl)
        val counts = HashMap<String, Int>()
        for (block in pageTranslation.blocks) {
            val res = PanelAssignment.assign(
                block.x,
                block.y,
                block.x + block.width,
                block.y + block.height,
                orderedPanels,
            )
            applyAssignment(pageTranslation, block, res)
            counts.merge(res.category.asString(), 1) { a, b -> a + b }
        }
        // Surface non-owned categories so a degraded panel model is visible
        // without enabling full diagnostics.
        val owned = counts["owned"] ?: 0
        val nonOwned = pageTranslation.blocks.size - owned
        if (nonOwned > 0) {
            logcat(LogPriority.INFO) {
                "Panel assignment: ${pageTranslation.blocks.size} blocks, ${orderedPanels.size} panels — " +
                    "owned=$owned, non-owned=$nonOwned ($counts)"
            }
        }
    }

    /**
     * assign a stable per-page bubble index to each block based on
     * its parent-bubble geometry. Blocks inside the same speech bubble share the
     * same parentX/Y/Width/Height (set by the recognition path); they get the
     * same index so the translator can treat them as one utterance. Free-text
     * blocks (no parent bubble, parentWidth/Height == 0) keep index null.
     *
     * Indices are assigned in top-left reading order of the distinct bubbles so
     * they're stable across re-runs on the same page state. Mutates blocks in
     * place via copy()+replace (data class val fields).
     */
    private fun assignBubbleIndices(pageTranslation: PageTranslation) {
        // Collect distinct bubble geometries (rounded to int to treat near-
        // identical floats as the same bubble).
        data class BubbleKey(val x: Int, val y: Int, val w: Int, val h: Int)
        val distinctBubbles = LinkedHashMap<BubbleKey, Int>()
        for (block in pageTranslation.blocks) {
            if (block.parentWidth <= 0f || block.parentHeight <= 0f) continue
            val key = BubbleKey(
                block.parentX.toInt(),
                block.parentY.toInt(),
                block.parentWidth.toInt(),
                block.parentHeight.toInt(),
            )
            if (key !in distinctBubbles) distinctBubbles[key] = 0
        }
        if (distinctBubbles.isEmpty()) return
        // Sort by (y, x) for a stable grouping ID. RTL ordering is irrelevant —
        // the prompt layer never orders by bubbleIndex, only groups by it.
        val sortedKeys = distinctBubbles.keys.sortedWith(
            compareBy<BubbleKey>({ it.y }, { it.x }),
        )
        val keyToIndex = HashMap<BubbleKey, Int>(sortedKeys.size)
        sortedKeys.forEachIndexed { i, k -> keyToIndex[k] = i }

        // Apply: replace each block with a copy carrying its bubbleIndex.
        for (i in pageTranslation.blocks.indices) {
            val block = pageTranslation.blocks[i]
            if (block.parentWidth <= 0f || block.parentHeight <= 0f) continue
            val key = BubbleKey(
                block.parentX.toInt(),
                block.parentY.toInt(),
                block.parentWidth.toInt(),
                block.parentHeight.toInt(),
            )
            val bidx = keyToIndex[key]
            if (bidx != null && bidx != block.bubbleIndex) {
                pageTranslation.blocks[i] = block.copy(bubbleIndex = bidx)
            }
        }
    }

    private fun applyAssignment(
        pageTranslation: PageTranslation,
        block: TranslationBlock,
        res: PanelAssignment.Result,
    ) {
        // panelIndex is only set for OWNED; other categories keep null so the
        // translator renders page-level context instead of a confidently wrong panel.
        val idx = pageTranslation.blocks.indexOfFirst { it === block }
        if (idx < 0) {
            logcat(LogPriority.WARN) {
                "Panel assignment: could not locate block for category=${res.category.asString()}; assignment dropped"
            }
            return
        }
        pageTranslation.blocks[idx] = block.copy(
            panelIndex = res.panelIndex,
            panelAssignment = res.category.asString(),
            panelContainment = res.bestContainment,
            bubbleIndex = block.bubbleIndex,
        )
    }

    private fun freeNativeSessions() {
        try {
            detector?.close()
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Error closing detector" }
        } finally {
            detector = null
        }
        try {
            roiOcrEngine?.close()
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Error closing roiOcrEngine" }
        } finally {
            roiOcrEngine = null
            paddlePageOcrCoordinator = null
            paddleBatchGovernor = null
            paddleDynamicBatchPolicy = null
            paddleBatchGovernorReason = "not_paddle"
        }
        try {
            paddleDet?.close()
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Error closing paddleDet" }
        } finally {
            paddleDet = null
        }
        try {
            hybridPaddleEngine?.close()
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Error closing hybridPaddleEngine" }
        } finally {
            hybridPaddleEngine = null
        }
        try {
            hybridPaddleDet?.close()
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Error closing hybridPaddleDet" }
        } finally {
            hybridPaddleDet = null
        }
        hybridPaddleCoordinator = null
        hybridPaddleInitAttempted = false
        try {
            inpainting?.close()
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Error closing inpainting" }
        } finally {
            inpainting = null
        }
        try {
            litertInpainting?.close()
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Error closing litertInpainting" }
        } finally {
            litertInpainting = null
        }
        try {
            panelDetector?.close()
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Error closing panelDetector" }
        } finally {
            panelDetector = null
        }
        try {
            bubbleSegmenter?.close()
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Error closing bubbleSegmenter" }
        } finally {
            bubbleSegmenter = null
        }
        pageInpainter = null
        initialized = false
    }

    override fun close() {
        // set the cooperative close flag FIRST so an in-flight
        // analyze()/inpaint() polling [closed] between ONNX calls bails cleanly
        // before touching a session freed below (avoids a native crash).
        closed = true
        // tryLock (non-suspend, never blocks the main thread). Every
        // close() call site is guarded by the translator permit, so the lock
        // should be free; tryLock is defense-in-depth. If it fails, defer the
        // session free to the lock holder (leak-instead-of-SIGSEGV).
        val nativeDrained = nativeGuard.tryLock()
        if (!nativeDrained) {
            logcat(LogPriority.WARN) {
                "RoiPageRecognitionEngine.close: nativeGuard held (unexpected — permit guard " +
                    "should prevent an in-flight native run at close time); deferring native " +
                    "session free to the lock holder to avoid use-after-free or leak."
            }
            return
        }
        try {
            freeNativeSessions()
        } finally {
            nativeGuard.unlock()
        }
    }

    override fun reclaimPooledMemory() {
        // free off-heap pooled state held by sub-engines WITHOUT
        // tearing them down. Called by OOM recovery so native pressure from one
        // page doesn't carry into the next. Guarded so partial init is a no-op.
        try {
            detector?.reclaimPooledMemory()
        } catch (_: Exception) {}
        try {
            roiOcrEngine?.reclaimPooledMemory()
        } catch (_: Exception) {}
        try {
            paddleDet?.reclaimPooledMemory()
        } catch (_: Exception) {}
        try {
            hybridPaddleEngine?.reclaimPooledMemory()
        } catch (_: Exception) {}
        try {
            hybridPaddleDet?.reclaimPooledMemory()
        } catch (_: Exception) {}
        try {
            inpainting?.reclaimPooledMemory()
        } catch (_: Exception) {}
        try {
            panelDetector?.reclaimPooledMemory()
        } catch (_: Exception) {}
        try {
            bubbleSegmenter?.reclaimPooledMemory()
        } catch (_: Exception) {}
    }

    override fun forceReleaseNativeBuffers() {
        // Memory-pressure callbacks may race an in-flight native run. Never
        // drain child pools while the worker owns nativeGuard: skip this call
        // (leak-instead-of-SIGSEGV, mirroring close()). The worker's own
        // finally releases its pools after the guarded native call completes,
        // and the next memory-pressure callback will retry.
        //
        // The skip-vs-drain decision forwards to TranslationSafetyPrimitives so
        // the P0-1 invariant (no drain while the native lock is held) is
        // unit-testable without an ONNX engine — see drainChildBuffersGuarded.
        val lockAcquired = nativeGuard.tryLock()
        if (!lockAcquired) {
            logcat(LogPriority.WARN) {
                "RoiPageRecognitionEngine.forceReleaseNativeBuffers: nativeGuard held; " +
                    "skipping pooled-buffer release to avoid native use-after-free"
            }
            return
        }
        try {
            val engines = listOfNotNull(
                detector?.let { TranslationSafetyPrimitives.ForceReleasable { it.forceReleaseNativeBuffers() } },
                roiOcrEngine?.let { TranslationSafetyPrimitives.ForceReleasable { it.forceReleaseNativeBuffers() } },
                paddleDet?.let { TranslationSafetyPrimitives.ForceReleasable { it.forceReleaseNativeBuffers() } },
                hybridPaddleEngine?.let { TranslationSafetyPrimitives.ForceReleasable { it.forceReleaseNativeBuffers() } },
                hybridPaddleDet?.let { TranslationSafetyPrimitives.ForceReleasable { it.forceReleaseNativeBuffers() } },
                inpainting?.let { TranslationSafetyPrimitives.ForceReleasable { it.forceReleaseNativeBuffers() } },
                panelDetector?.let { TranslationSafetyPrimitives.ForceReleasable { it.forceReleaseNativeBuffers() } },
                bubbleSegmenter?.let { TranslationSafetyPrimitives.ForceReleasable { it.forceReleaseNativeBuffers() } },
            )
            TranslationSafetyPrimitives.drainChildBuffersGuarded(lockHeld = false, engines = engines)
        } finally {
            nativeGuard.unlock()
        }
    }

    private fun ensureHybridPaddleFallback(): PaddlePageOcrCoordinator? {
        hybridPaddleCoordinator?.let { return it }
        if (hybridPaddleInitAttempted || closed) return null
        hybridPaddleInitAttempted = true
        val engine = PaddleOcrV6SmallEngine()
        var detEngine: PaddleOcrV6DetEngine? = null
        return try {
            val paddlePaths = modelStore.ensurePaddleOcrV6Small()
            var liteRtInitialized = false
            if (modelStore.paddleOcrV6LiteRtAssetsAvailable()) {
                try {
                    val liteRtPaths = modelStore.ensurePaddleOcrV6LiteRt()
                    engine.initializeLiteRt(
                        modelFilesByWidth = liteRtPaths.recognitionModelsByWidth,
                        dictionaryFile = liteRtPaths.dictionary,
                        preferGpu = true,
                        allowXnnpackFallback = true,
                        numThreads = 4,
                        fallbackInitializer = {
                            engine.initialize(paddlePaths.recognitionModel, paddlePaths.dictionary)
                        },
                    )
                    if (paddleDet == null) {
                        detEngine = PaddleOcrV6DetEngine().also {
                            it.initializeLiteRt(
                                modelFile = liteRtPaths.detectorModel,
                                preferGpu = true,
                                allowXnnpackFallback = true,
                                numThreads = 4,
                            )
                        }
                    }
                    liteRtInitialized = true
                } catch (e: Exception) {
                    detEngine?.close()
                    detEngine = null
                    engine.close()
                    logcat(LogPriority.WARN, e) { "Hybrid PaddleOCR LiteRT init failed; trying ONNX" }
                }
            }
            if (!liteRtInitialized) {
                engine.initialize(paddlePaths.recognitionModel, paddlePaths.dictionary)
                if (paddleDet == null && (modelStore.paddleOcrV6DetAvailable() || modelStore.paddleOcrV6DetAssetsAvailable())) {
                    try {
                        val detPaths = modelStore.ensurePaddleOcrV6Det()
                        detEngine = PaddleOcrV6DetEngine().also {
                            it.initialize(detPaths.detectionModel)
                        }
                    } catch (e: Exception) {
                        logcat(LogPriority.WARN, e) { "Hybrid PaddleOCR det ONNX init failed" }
                    }
                }
            }
            hybridPaddleEngine = engine
            hybridPaddleDet = detEngine
            PaddlePageOcrCoordinator(
                engine = engine,
                validatedBatchSize = PaddleOcrBatchSize.B1,
                dynamicCeiling = null,
            ).also { hybridPaddleCoordinator = it }
        } catch (e: Exception) {
            detEngine?.close()
            engine.close()
            logcat(LogPriority.WARN, e) { "Hybrid MangaOCR->PaddleOCR fallback init failed" }
            null
        }
    }

    private fun suppressCrossLabelDuplicates(
        textDetections: List<Detection>,
        bubbles: List<Detection>,
    ): List<Detection> =
        OcrBlockDeduplication.suppressCrossLabelDuplicates(textDetections, bubbles)

    private fun dedupeTextDetections(
        textDetections: List<Detection>,
        bubbles: List<Detection>,
    ): List<Detection> =
        OcrBlockDeduplication.dedupeTextDetections(textDetections, bubbles)

    private fun removePostOcrDuplicateBlocks(blocks: List<RecognizedBlock>): List<RecognizedBlock> =
        OcrBlockDeduplication.removePostOcrDuplicateBlocks(blocks)

    private fun trimParentBbox(
        parent: IntArray,
        textBbox: IntArray,
        siblingBubbles: List<IntArray>,
    ): IntArray =
        OcrBlockDeduplication.trimParentBbox(parent, textBbox, siblingBubbles)

    private fun selectParentBubble(
        detection: Detection,
        textBbox: IntArray,
        bubbles: List<Detection>,
        centerX: Double,
        centerY: Double,
    ): Detection? =
        OcrBlockDeduplication.selectParentBubble(detection, textBbox, bubbles, centerX, centerY)

    private fun cropBitmap(source: Bitmap, x1: Int, y1: Int, x2: Int, y2: Int): Bitmap =
        VerticalLineOcr.cropBitmap(source, x1, y1, x2, y2)

    private suspend fun recognizeMultiLine(
        engine: RoiOcrEngine,
        crop: Bitmap,
        paddleDet: PaddleOcrV6DetEngine?,
        verticalFallback: Boolean,
    ): String =
        VerticalLineOcr.recognizeMultiLine(engine, crop, paddleDet, verticalFallback, language) { closed }

    internal companion object {
        /**
         * Bubble segmentation masks are only consumed for pages that actually contain
         * text detections and either a detected speech bubble (label 0) or bubble-text
         * (label 1). Art-only pages and pure free-text pages (label 2 only) skip the
         * ~1 s segmenter pass safely.
         */
        internal fun shouldRunBubbleSegmenter(
            bubbles: List<Detection>,
            textDetections: List<Detection>,
        ): Boolean = textDetections.isNotEmpty() &&
            (bubbles.isNotEmpty() || textDetections.any { it.label == 1 })

        /**
         * For non-Paddle OCR engines (ML Kit / MangaOCR), PaddleOCR-v6 det is only used
         * to refine free-text erase masks for neural inpainting (BALANCE/QUALITY). In
         * FAST mode, skipping it avoids ~3 s LiteRT GPU init overhead and memory usage.
         */
        internal fun shouldLoadPaddleDetForInpainting(
            ocrModel: OcrModel,
            inpaintingMode: InpaintingMode,
        ): Boolean = ocrModel != OcrModel.PADDLEOCR_V6_SMALL && inpaintingMode.initializesNeuralSessions

        /**
         * On-device benchmarks on Qualcomm Adreno (SM7435) showed that the INT8
         * YOLO11 bubble segmenter (manga109_bubble_int8.onnx) runs ~35% faster per
         * page and initializes ~9.5x faster on ORT CPU than on QNN GPU while freeing
         * GPU VRAM for LiteRT OCR and inpainting. Keep HTP/other routes intact for
         * flagship NPU SoCs.
         */
        internal fun resolveBubbleSegmenterRoute(
            visionRoute: HardwareDiscoveryEngine.HardwareRoute?,
        ): HardwareDiscoveryEngine.HardwareRoute? = when (visionRoute) {
            HardwareDiscoveryEngine.HardwareRoute.QUALCOMM_QNN_GPU ->
                HardwareDiscoveryEngine.HardwareRoute.CPU_XNNPACK
            else -> visionRoute
        }

        /**
         * RT-DETR (detector-v4-s_int8.onnx) suffers severe numerical degradation on
         * Qualcomm QNN GPU (0 detections on 18/40 pages and 16.3 s cold init).
         * Demote QNN GPU to CPU XNNPACK while preserving HTP and other routes.
         */
        internal fun resolvePageTextDetectorRoute(
            visionRoute: HardwareDiscoveryEngine.HardwareRoute?,
        ): HardwareDiscoveryEngine.HardwareRoute? = when (visionRoute) {
            HardwareDiscoveryEngine.HardwareRoute.QUALCOMM_QNN_GPU ->
                HardwareDiscoveryEngine.HardwareRoute.CPU_XNNPACK
            else -> visionRoute
        }

        internal fun shouldRunBubbleSegmenterForFusion(
            bubbles: List<Detection>,
            textDetections: List<Detection>,
            isFastNpuSegmenter: Boolean,
        ): Boolean = shouldRunBubbleSegmenter(bubbles, textDetections) ||
            (isFastNpuSegmenter && textDetections.size < 3)

        /**
         * Resolves effective RTL/LTR reading order when [pref] is AUTO by inspecting
         * recognized page scripts via [ScriptLanguageDetector], so untagged Japanese
         * titles (without `[Japanese]` in the folder name) still get RTL manga order.
         */
        internal fun resolveEffectiveReadingOrderRtl(
            pref: tachiyomi.domain.translation.TranslationReadingOrder,
            configuredLanguage: TextRecognizerLanguage,
            recognizedTexts: List<String>,
        ): Boolean = when (pref) {
            tachiyomi.domain.translation.TranslationReadingOrder.RTL_MANGA -> true
            tachiyomi.domain.translation.TranslationReadingOrder.LTR_COMIC -> false
            tachiyomi.domain.translation.TranslationReadingOrder.AUTO -> {
                val detected = eu.kanade.translation.engines.translator.providers.ScriptLanguageDetector
                    .detectLanguage(recognizedTexts)
                (detected ?: configuredLanguage) == TextRecognizerLanguage.JAPANESE
            }
        }

        private val LATIN_SOURCE_LANGUAGES: Set<TextRecognizerLanguage> = setOf(
            TextRecognizerLanguage.ENGLISH,
        )

        /**
         * Returns true when [text] is residual Japanese/CJK SFX (kana/han characters with
         * no real Latin word of length >= 2), e.g. `はあ`, `どぴゅ`, `ずん` left over in
         * English manga scans.
         */
        internal fun isResidualCjkSfx(text: String): Boolean {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return false
            var cjkCount = 0
            var letterCount = 0
            var latinRun = 0
            var maxLatinRun = 0
            for (ch in trimmed) {
                val code = ch.code
                val isCjkOrKana = (code in 0x3040..0x30FF) || // Hiragana & Katakana
                    (code in 0x4E00..0x9FFF) || // CJK Unified Ideographs
                    (code in 0xFF66..0xFF9F) // Half-width Katakana
                if (isCjkOrKana) {
                    cjkCount++
                    letterCount++
                    latinRun = 0
                } else if ((ch in 'A'..'Z') || (ch in 'a'..'z')) {
                    letterCount++
                    latinRun++
                    if (latinRun > maxLatinRun) maxLatinRun = latinRun
                } else {
                    latinRun = 0
                }
            }
            if (cjkCount == 0 || letterCount == 0) return false
            // Drop when there is no real Latin word (<= 2 consecutive Latin letters)
            // and at least 40% of letters are CJK/kana.
            return maxLatinRun <= 2 && (cjkCount.toFloat() / letterCount.toFloat() >= 0.40f)
        }

        // Shadow contrast stretch (12..155 -> 0..255 with gamma 0.42) so dim gray italic
        // paragraphs on dark pages (e.g. story-art captions on black) become crisp white-on-black.
        private val DARK_GAMMA_LUT: IntArray = IntArray(256) { v ->
            val stretched = ((v - 12.0) / (155.0 - 12.0)).coerceIn(0.0, 1.0)
            (Math.pow(stretched, 0.42) * 255.0 + 0.5).toInt().coerceIn(0, 255)
        }

        internal fun isDarkDominatedBitmap(bitmap: Bitmap): Boolean {
            val w = bitmap.width
            val h = bitmap.height
            if (w <= 0 || h <= 0) return false
            val stepX = maxOf(1, w / 64)
            val stepY = maxOf(1, h / 64)
            var total = 0
            var dark = 0
            var y = 0
            while (y < h) {
                var x = 0
                while (x < w) {
                    val p = bitmap.getPixel(x, y)
                    val luma = (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
                    total++
                    if (luma < 40) dark++
                    x += stepX
                }
                y += stepY
            }
            return total > 0 && dark.toFloat() / total.toFloat() >= 0.35f
        }

        internal fun createDarkBoostedBitmap(bitmap: Bitmap): Bitmap? {
            if (!isDarkDominatedBitmap(bitmap)) return null
            val w = bitmap.width
            val h = bitmap.height
            // Guard against huge multi-megapixel tall webtoons causing OOM during boost copy.
            if (w <= 0 || h <= 0 || w.toLong() * h.toLong() > 16_000_000L) return null
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            for (i in pixels.indices) {
                val p = pixels[i]
                val r = DARK_GAMMA_LUT[(p shr 16) and 0xFF]
                val g = DARK_GAMMA_LUT[(p shr 8) and 0xFF]
                val b = DARK_GAMMA_LUT[p and 0xFF]
                pixels[i] = (p and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
            }
            return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        }

        internal fun mergePaddleTextLines(
            baseLines: List<TextLine>,
            boostedLines: List<TextLine>,
        ): List<TextLine> {
            if (boostedLines.isEmpty()) return baseLines
            if (baseLines.isEmpty()) return boostedLines
            val combined = (baseLines + boostedLines).sortedByDescending { it.meanScore }
            val kept = ArrayList<TextLine>(combined.size)
            for (cand in combined) {
                val duplicate = kept.any { existing ->
                    val iou = BoxGeometry.iou(existing.bbox, cand.bbox)
                    val inter = BoxGeometry.intersectionArea(existing.bbox, cand.bbox)
                    val minArea = minOf(BoxGeometry.bboxArea(existing.bbox), BoxGeometry.bboxArea(cand.bbox))
                    val containment = if (minArea > 0) inter.toFloat() / minArea.toFloat() else 0f
                    iou >= 0.45f || containment >= 0.72f
                }
                if (!duplicate) kept.add(cand)
            }
            return kept
        }

        internal fun boostDetectionsWithBitmap(
            boosted: Bitmap,
            baseDetections: List<Detection>,
            detector: OnnxPageTextDetector,
        ): List<Detection> {
            val w = boosted.width
            val h = boosted.height
            val extra = try {
                if (WebtoonSlidingDetector.isTallImage(w, h)) {
                    WebtoonSlidingDetector.detectSliding(boosted) { detector.detect(it) }
                } else {
                    detector.detect(boosted)
                }
            } catch (_: Throwable) {
                emptyList()
            }
            if (extra.isEmpty()) return baseDetections
            val rescued = extra.filter { cand ->
                (cand.label == 1 || cand.label == 2) &&
                    cand.score >= 0.38f &&
                    baseDetections.none { existing ->
                        (existing.label == 1 || existing.label == 2) &&
                            BoxGeometry.iou(existing.bbox, cand.bbox) >= 0.25f
                    }
            }
            if (rescued.isEmpty()) return baseDetections
            logcat(LogPriority.INFO) {
                "Low-contrast dark-page boost rescued ${rescued.size} text detection(s)"
            }
            return baseDetections + rescued
        }

        internal fun maybeBoostDarkPageDetections(
            bitmap: Bitmap,
            baseDetections: List<Detection>,
            detector: OnnxPageTextDetector,
        ): List<Detection> {
            val boosted = createDarkBoostedBitmap(bitmap) ?: return baseDetections
            return try {
                boostDetectionsWithBitmap(boosted, baseDetections, detector)
            } finally {
                if (!boosted.isRecycled) boosted.recycle()
            }
        }
    }
}
