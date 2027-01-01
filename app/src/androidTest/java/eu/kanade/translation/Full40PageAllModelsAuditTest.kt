package eu.kanade.translation

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Typeface
import android.os.Build
import android.os.Debug
import android.util.Log
import androidx.core.content.res.ResourcesCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.ui.reader.viewer.TranslationOverlayView
import eu.kanade.translation.engines.coloring.LiteRtMangaColorizationEngine
import eu.kanade.translation.engines.coloring.NpuMangaColorizationEngine
import eu.kanade.translation.engines.coloring.PageColorDetector
import eu.kanade.translation.engines.inpainting.InpaintingMode
import eu.kanade.translation.engines.rendering.ProductionTextMeasurer
import eu.kanade.translation.engines.rendering.TextLayoutPlanner
import eu.kanade.translation.engines.runtime.onnx.DeviceCapability
import eu.kanade.translation.engines.runtime.onnx.HardwareDiscoveryEngine
import eu.kanade.translation.engines.runtime.onnx.OnnxModelStore
import eu.kanade.translation.engines.translator.providers.GoogleTranslator
import eu.kanade.translation.engines.translator.providers.MLKitTranslator
import eu.kanade.translation.engines.vision.detection.OnnxPageTextDetector
import eu.kanade.translation.engines.vision.detection.OnnxPanelDetector
import eu.kanade.translation.engines.vision.ocr.PaddleOcrV6DetEngine
import eu.kanade.translation.engines.vision.ocr.PaddleOcrV6SmallEngine
import eu.kanade.translation.engines.vision.ocr.RoiPageRecognitionEngine
import eu.kanade.translation.engines.vision.segmentation.OnnxBubbleSegmenter
import eu.kanade.translation.model.PageTranslation
import eu.kanade.translation.model.TextRecognizerLanguage
import eu.kanade.translation.model.TextTranslatorLanguage
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.domain.translation.NeuralInpaintModel
import tachiyomi.domain.translation.OcrModel
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Comprehensive 40-page on-device benchmark & quality audit across 4 titles (10 most text-abundant
 * pages per title):
 *  - [InCase] Office Girlfriend [complete]
 *  - [Incase] Week at the Library [English]
 *  - [SOUND MILK (Otochichi)] Radenkan
 *  - Juujin ga _Nikubenki Pet_ Toshite Shiiku Sareru Sekai de Mezametara Nikubenki dattan dakedo
 *
 * Covers ALL detection, segmentation, OCR, translation, inpainting, and colorization engines
 * across LiteRT (NPU / GPU / CPU) and ONNX backends.
 */
@RunWith(AndroidJUnit4::class)
class Full40PageAllModelsAuditTest {

    private data class TitleSpec(
        val slug: String,
        val name: String,
        val cbzPath: String,
    )

    private data class PageJob(
        val index: Int,
        val titleSlug: String,
        val titleName: String,
        var language: TextRecognizerLanguage,
        val cbzFile: File,
        val entryName: String,
        val pageNumber: Int,
        val totalPagesInCbz: Int,
        val tag: String,
        val rtDetrCount: Int,
        val paddleDetCount: Int,
        val textScore: Int,
        val totalBoxArea: Long,
    )

    private data class EnginePageResult(
        var ms: Double = 0.0,
        var count: Int = 0,
        var pssMb: Double = 0.0,
        var error: String? = null,
    )

    private data class OcrPageResult(
        var analyzeMs: Long = 0L,
        var detectMs: Double = 0.0,
        var segmentMs: Double = 0.0,
        var ocrMs: Double = 0.0,
        var blockCount: Int = 0,
        var emptyCount: Int = 0,
        var provider: String = "",
        var pssMb: Double = 0.0,
        var texts: List<String> = emptyList(),
        var error: String? = null,
    )

    private data class TranslatePageResult(
        var ms: Long = 0L,
        var translatedCount: Int = 0,
        var unchangedCount: Int = 0,
        var emptyCount: Int = 0,
        var texts: List<String> = emptyList(),
        var error: String? = null,
    )

    private data class InpaintPageResult(
        var ms: Long = 0L,
        var status: String = "",
        var modeUsed: String = "",
        var pssMb: Double = 0.0,
        var error: String? = null,
    )

    private data class ColorPageResult(
        var ms: Double = 0.0,
        var stamp: String = "",
        var pssMb: Double = 0.0,
        var psnrVsOnnx: Double? = null,
        var maeVsOnnx: Double? = null,
        var error: String? = null,
    )

    private data class PageMetrics(
        val job: PageJob,
        var width: Int = 0,
        var height: Int = 0,
        var basePage: PageTranslation? = null,
        val detSeg: MutableMap<String, EnginePageResult> = linkedMapOf(),
        val ocr: MutableMap<String, OcrPageResult> = linkedMapOf(),
        val translations: MutableMap<String, TranslatePageResult> = linkedMapOf(),
        val inpainting: MutableMap<String, InpaintPageResult> = linkedMapOf(),
        var colorDetectorAlreadyColored: Boolean = false,
        var colorDetectorColorfulRatio: Double = 0.0,
        var colorDetectorOccupiedBins: Int = 0,
        var colorDetectorHueStdDeg: Double = 0.0,
        val colorization: MutableMap<String, ColorPageResult> = linkedMapOf(),
        var renderMs: Long = 0L,
    )

    @Test
    fun runFull40PageAllModelsAudit(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val outDir = File("/sdcard/Download/houri_40p_all_models").apply {
            if (exists()) deleteRecursively()
            assertTrue("Failed to create $absolutePath", mkdirs())
        }

        val args = InstrumentationRegistry.getArguments()
        val skipColorization = args.getString("skipColorization")?.equals("true", ignoreCase = true) == true
        val sampleOnly = args.getString("sampleOnly")?.equals("true", ignoreCase = true) == true
        val runStart = System.currentTimeMillis()
        val modelStore = OnnxModelStore(context)
        val onnxPaths = modelStore.ensureModels()
        val paddleOnnxPaths = modelStore.ensurePaddleOcrV6Small()
        val paddleDetOnnxPaths = modelStore.ensurePaddleOcrV6Det()
        val paddleLiteRtPaths = modelStore.ensurePaddleOcrV6LiteRt()
        val liteRtVisionPaths = modelStore.ensureLiteRtVision()
        val visionRoute = HardwareDiscoveryEngine.resolveVisionGpuRoute()
        val detectorRoute = HardwareDiscoveryEngine.HardwareRoute.CPU_XNNPACK

        val engineMeta = linkedMapOf<String, JSONObject>()
        val phaseMs = linkedMapOf<String, Long>()

        // =========================================================================
        // PHASE 0: Scan all 4 CBZs -> top 10 text-abundant pages/title + lang detect
        // =========================================================================
        val p0Start = System.currentTimeMillis()
        Log.i(TAG, "=== PHASE 0: Scanning 4 titles for top-10 text-abundant pages each ===")
        val scanDetector = OnnxPageTextDetector().apply {
            initialize(onnxPaths.detectorModel, requestedHardwareRoute = detectorRoute)
        }
        val scanPaddleDet = PaddleOcrV6DetEngine().apply {
            initializeLiteRt(
                modelFile = paddleLiteRtPaths.detectorModel,
                preferGpu = true,
                allowXnnpackFallback = true,
                numThreads = 4,
                context = context,
                preferNpu = DeviceCapability.supportsLiteRtNpu,
            )
        }
        val scanPaddleRec = PaddleOcrV6SmallEngine().apply {
            initializeLiteRt(
                modelFilesByWidth = paddleLiteRtPaths.recognitionModelsByWidth,
                dictionaryFile = paddleLiteRtPaths.dictionary,
                preferGpu = true,
                allowXnnpackFallback = true,
                numThreads = 4,
            )
        }

        val selectedJobs = ArrayList<PageJob>(40)
        val titleLanguageMap = linkedMapOf<String, String>()
        try {
            for (spec in TARGET_TITLES) {
                val cbzFile = File(spec.cbzPath)
                assertTrue("CBZ not found: ${spec.cbzPath}", cbzFile.isFile)
                ZipFile(cbzFile).use { zip ->
                    val entries = zip.entries().asSequence()
                        .filter { !it.isDirectory && isImageEntry(it.name) }
                        .sortedWith(naturalEntryComparator)
                        .toList()
                    assertTrue("Expected >= 10 pages in ${spec.cbzPath}, got ${entries.size}", entries.size >= 10)

                    data class Candidate(
                        val pageIdx: Int,
                        val entry: ZipEntry,
                        val rtCount: Int,
                        val detCount: Int,
                        val score: Int,
                        val area: Long,
                    )

                    val candidates = ArrayList<Candidate>(entries.size)
                    for ((idx, entry) in entries.withIndex()) {
                        val bmp = decodeZipBitmap(zip, entry)
                            ?: error("Failed to decode ${spec.slug} page ${idx + 1} (${entry.name})")
                        try {
                            val rtDets = scanDetector.detect(bmp)
                            val detLines = scanPaddleDet.detectLines(bmp)
                            val area = rtDets.sumOf { d ->
                                max(0, d.right - d.left).toLong() * max(0, d.bottom - d.top).toLong()
                            }
                            val score = rtDets.size * 2 + detLines.size
                            candidates.add(Candidate(idx, entry, rtDets.size, detLines.size, score, area))
                        } finally {
                            bmp.recycle()
                        }
                    }

                    val top10 = candidates
                        .sortedWith(
                            compareByDescending<Candidate> { it.score }
                                .thenByDescending { it.area }
                                .thenBy { it.pageIdx },
                        )
                        .take(10)

                    // Auto-detect language on top 2 most text-abundant pages
                    var kanaCount = 0
                    var cjkCount = 0
                    var latinCount = 0
                    for (cand in top10.take(2)) {
                        val bmp = decodeZipBitmap(zip, cand.entry) ?: continue
                        try {
                            val detBoxes = scanDetector.detect(bmp).map { it.bbox }
                            val cropBoxes = if (detBoxes.size >= 3) {
                                detBoxes.take(12)
                            } else {
                                scanPaddleDet.detectLines(bmp).take(12).map { it.bbox }
                            }
                            for (box in cropBoxes) {
                                val l = box[0].coerceIn(0, bmp.width - 1)
                                val t = box[1].coerceIn(0, bmp.height - 1)
                                val r = box[2].coerceIn(l + 1, bmp.width)
                                val b = box[3].coerceIn(t + 1, bmp.height)
                                val crop = Bitmap.createBitmap(bmp, l, t, r - l, b - t)
                                val oriented = rotateIfVertical(crop)
                                try {
                                    val txt = scanPaddleRec.recognize(oriented)
                                    for (ch in txt) {
                                        when {
                                            ch in '\u3040'..'\u30FF' -> kanaCount++
                                            ch in '\u4E00'..'\u9FFF' -> cjkCount++
                                            ch in 'A'..'Z' || ch in 'a'..'z' -> latinCount++
                                        }
                                    }
                                } finally {
                                    if (oriented !== crop) oriented.recycle()
                                    crop.recycle()
                                }
                            }
                        } finally {
                            bmp.recycle()
                        }
                    }
                    val totalAlpha = cjkCount + kanaCount + latinCount
                    val detectedLang = if (kanaCount >= 5 || (totalAlpha > 0 && (cjkCount + kanaCount).toDouble() / totalAlpha >= 0.25)) {
                        TextRecognizerLanguage.JAPANESE
                    } else {
                        TextRecognizerLanguage.ENGLISH
                    }
                    titleLanguageMap[spec.slug] = "${detectedLang.name} (kana=$kanaCount, cjk=$cjkCount, latin=$latinCount)"
                    Log.i(TAG, "[P0] ${spec.slug}: total=${entries.size}, lang=${titleLanguageMap[spec.slug]}, top10=${top10.sortedBy { it.pageIdx }.map { "p${it.pageIdx + 1}(s=${it.score})" }}")

                    for (cand in top10.sortedBy { it.pageIdx }) {
                        selectedJobs.add(
                            PageJob(
                                index = selectedJobs.size,
                                titleSlug = spec.slug,
                                titleName = spec.name,
                                language = detectedLang,
                                cbzFile = cbzFile,
                                entryName = cand.entry.name,
                                pageNumber = cand.pageIdx + 1,
                                totalPagesInCbz = entries.size,
                                tag = "${spec.slug}_p%03d".format(cand.pageIdx + 1),
                                rtDetrCount = cand.rtCount,
                                paddleDetCount = cand.detCount,
                                textScore = cand.score,
                                totalBoxArea = cand.area,
                            ),
                        )
                    }
                }
            }
        } finally {
            runCatching { scanDetector.close() }
            runCatching { scanPaddleDet.close() }
            runCatching { scanPaddleRec.close() }
        }
        assertEquals("Expected 40 selected pages", 40, selectedJobs.size)
        phaseMs["phase0_selection"] = System.currentTimeMillis() - p0Start
        releaseBetweenPhases()

        val sampleTags = selectedJobs.groupBy { it.titleSlug }.values
            .flatMap { it.take(2) }
            .map { it.tag }
            .toSet()
        val metrics = if (sampleOnly) {
            selectedJobs.filter { it.tag in sampleTags }.map { PageMetrics(it) }
        } else {
            selectedJobs.map { PageMetrics(it) }
        }

        // Save selected_40_pages.json
        File(outDir, "selected_40_pages.json").writeText(
            JSONObject()
                .put("titleLanguages", JSONObject(titleLanguageMap as Map<*, *>))
                .put("sampleTags", JSONArray(sampleTags.toList()))
                .put(
                    "pages",
                    JSONArray().apply {
                        selectedJobs.forEach { j ->
                            put(
                                JSONObject()
                                    .put("tag", j.tag)
                                    .put("titleSlug", j.titleSlug)
                                    .put("language", j.language.name)
                                    .put("entry", j.entryName)
                                    .put("pageNumber", j.pageNumber)
                                    .put("rtDetrCount", j.rtDetrCount)
                                    .put("paddleDetCount", j.paddleDetCount)
                                    .put("textScore", j.textScore),
                            )
                        }
                    },
                )
                .toString(2),
        )

        // =========================================================================
        // PHASE 1: Detection & Segmentation (LiteRT NPU/GPU vs ONNX)
        // =========================================================================
        val p1Start = System.currentTimeMillis()
        Log.i(TAG, "=== PHASE 1: Detection & Segmentation (7 engine configs x 40 pages) ===")

        runDetSegEngine("rtDetr_onnx", metrics, engineMeta) {
            val det = OnnxPageTextDetector()
            val tInit = System.nanoTime()
            det.initialize(onnxPaths.detectorModel, requestedHardwareRoute = detectorRoute)
            val initMs = (System.nanoTime() - tInit) / 1_000_000.0
            Triple(det.executionProviderLabel, initMs, { bmp: Bitmap -> det.detect(bmp).size }) to { det.close() }
        }
        runDetSegEngine("panel_litert_npu", metrics, engineMeta) {
            val panel = OnnxPanelDetector()
            val tInit = System.nanoTime()
            panel.initializeLiteRt(
                requireNotNull(liteRtVisionPaths.panelDetector),
                preferGpu = true,
                context = context,
                preferNpu = DeviceCapability.supportsLiteRtNpu,
            )
            val initMs = (System.nanoTime() - tInit) / 1_000_000.0
            Triple(panel.executionProviderLabel, initMs, { bmp: Bitmap -> panel.detect(bmp).size }) to { panel.close() }
        }
        runDetSegEngine("panel_onnx", metrics, engineMeta) {
            val panel = OnnxPanelDetector()
            val tInit = System.nanoTime()
            panel.initialize(requireNotNull(onnxPaths.panelDetectorModel), requestedHardwareRoute = visionRoute)
            val initMs = (System.nanoTime() - tInit) / 1_000_000.0
            Triple(panel.executionProviderLabel, initMs, { bmp: Bitmap -> panel.detect(bmp).size }) to { panel.close() }
        }
        runDetSegEngine("bubble_litert_npu", metrics, engineMeta) {
            val seg = OnnxBubbleSegmenter()
            val tInit = System.nanoTime()
            seg.initializeLiteRt(
                requireNotNull(liteRtVisionPaths.bubbleSegmenter),
                preferGpu = true,
                context = context,
                preferNpu = DeviceCapability.supportsLiteRtNpu,
            )
            val initMs = (System.nanoTime() - tInit) / 1_000_000.0
            Triple(seg.executionProviderLabel, initMs, { bmp: Bitmap -> seg.segment(bmp).size }) to { seg.close() }
        }
        runDetSegEngine("bubble_onnx", metrics, engineMeta) {
            val seg = OnnxBubbleSegmenter()
            val tInit = System.nanoTime()
            seg.initialize(requireNotNull(onnxPaths.bubbleSegmenterModel), requestedHardwareRoute = visionRoute)
            val initMs = (System.nanoTime() - tInit) / 1_000_000.0
            Triple(seg.executionProviderLabel, initMs, { bmp: Bitmap -> seg.segment(bmp).size }) to { seg.close() }
        }
        runDetSegEngine("paddleDet_litert_npu", metrics, engineMeta) {
            val det = PaddleOcrV6DetEngine()
            val tInit = System.nanoTime()
            det.initializeLiteRt(
                modelFile = paddleLiteRtPaths.detectorModel,
                preferGpu = true,
                allowXnnpackFallback = true,
                numThreads = 4,
                context = context,
                preferNpu = DeviceCapability.supportsLiteRtNpu,
            )
            val initMs = (System.nanoTime() - tInit) / 1_000_000.0
            Triple(det.executionProviderLabel, initMs, { bmp: Bitmap -> det.detectLines(bmp).size }) to { det.close() }
        }
        runDetSegEngine("paddleDet_onnx", metrics, engineMeta) {
            val det = PaddleOcrV6DetEngine()
            val tInit = System.nanoTime()
            det.initialize(paddleDetOnnxPaths.detectionModel)
            val initMs = (System.nanoTime() - tInit) / 1_000_000.0
            Triple(det.executionProviderLabel, initMs, { bmp: Bitmap -> det.detectLines(bmp).size }) to { det.close() }
        }

        phaseMs["phase1_det_seg"] = System.currentTimeMillis() - p1Start
        writeReport(outDir, metrics, titleLanguageMap, engineMeta, phaseMs, runStart)

        // =========================================================================
        // PHASE 2: OCR (Paddle LiteRT, Paddle ONNX, ML Kit, OCR 48px, MangaOCR)
        // =========================================================================
        val p2Start = System.currentTimeMillis()
        Log.i(TAG, "=== PHASE 2: OCR across all engines ===")
        val metricsByLang = metrics.groupBy { it.job.language }

        // 2A: PaddleOCR v6 small (LiteRT default pipeline -> also captures basePage)
        for ((lang, langMetrics) in metricsByLang) {
            val engine = RoiPageRecognitionEngine(
                context = context,
                language = lang,
                ocrModel = OcrModel.PADDLEOCR_V6_SMALL,
                inpaintingMode = InpaintingMode.FAST,
            )
            try {
                for (m in langMetrics) {
                    val bmp = decodeJobBitmap(m.job) ?: continue
                    m.width = bmp.width
                    m.height = bmp.height
                    if (m.job.tag in sampleTags) {
                        saveJpeg(bmp, File(outDir, "${m.job.tag}_orig.jpg"), quality = 88)
                    }
                    val res = OcrPageResult()
                    try {
                        val t0 = System.currentTimeMillis()
                        val page = engine.analyze(bmp)
                        res.analyzeMs = System.currentTimeMillis() - t0
                        res.detectMs = engine.lastDetectMs
                        res.segmentMs = engine.lastSegmentMs
                        res.ocrMs = engine.lastOcrMs
                        res.blockCount = page.blocks.size
                        res.emptyCount = page.blocks.count { it.text.isBlank() }
                        res.provider = engine.lastProvider
                        res.pssMb = currentPssMb()
                        res.texts = page.blocks.map { it.text }
                        m.basePage = page
                    } catch (t: Throwable) {
                        res.error = "${t::class.java.simpleName}: ${t.message}"
                        Log.e(TAG, "paddle_litert failed on ${m.job.tag}", t)
                    } finally {
                        bmp.recycle()
                    }
                    m.ocr["paddle_litert"] = res
                }
            } finally {
                engine.close()
            }
            releaseBetweenPhases()
        }

        // 2B: PaddleOCR v6 small (ONNX CPU/QNN direct on basePage crops)
        run {
            val paddleOnnx = PaddleOcrV6SmallEngine()
            try {
                val tInit = System.nanoTime()
                paddleOnnx.initialize(paddleOnnxPaths.recognitionModel, paddleOnnxPaths.dictionary)
                val initMs = (System.nanoTime() - tInit) / 1_000_000.0
                engineMeta["paddle_onnx"] = JSONObject()
                    .put("initMs", round1(initMs))
                    .put("provider", paddleOnnx.executionProviderLabel)
                for (m in metrics) {
                    val page = m.basePage ?: continue
                    val bmp = decodeJobBitmap(m.job) ?: continue
                    val res = OcrPageResult(provider = paddleOnnx.executionProviderLabel)
                    try {
                        val t0 = System.nanoTime()
                        val texts = ArrayList<String>(page.blocks.size)
                        for (b in page.blocks) {
                            val l = b.x.toInt().coerceIn(0, bmp.width - 1)
                            val t = b.y.toInt().coerceIn(0, bmp.height - 1)
                            val w = b.width.toInt().coerceIn(1, bmp.width - l)
                            val h = b.height.toInt().coerceIn(1, bmp.height - t)
                            val crop = Bitmap.createBitmap(bmp, l, t, w, h)
                            val oriented = rotateIfVertical(crop)
                            try {
                                texts.add(paddleOnnx.recognize(oriented))
                            } finally {
                                if (oriented !== crop) oriented.recycle()
                                crop.recycle()
                            }
                        }
                        res.ocrMs = (System.nanoTime() - t0) / 1_000_000.0
                        res.analyzeMs = res.ocrMs.roundToInt().toLong()
                        res.blockCount = texts.size
                        res.emptyCount = texts.count { it.isBlank() }
                        res.texts = texts
                        res.pssMb = currentPssMb()
                    } catch (t: Throwable) {
                        res.error = "${t::class.java.simpleName}: ${t.message}"
                        Log.e(TAG, "paddle_onnx failed on ${m.job.tag}", t)
                    } finally {
                        bmp.recycle()
                    }
                    m.ocr["paddle_onnx"] = res
                }
            } catch (t: Throwable) {
                engineMeta["paddle_onnx"] = JSONObject().put("error", "${t::class.java.simpleName}: ${t.message}")
            } finally {
                paddleOnnx.close()
            }
            releaseBetweenPhases()
        }

        // 2C: ML Kit OCR
        runRoiOcrPhase("mlkit_ocr", OcrModel.MLKIT, metricsByLang, context)
        // 2D: OCR 48px CTC ONNX
        runRoiOcrPhase("ocr48px_onnx", OcrModel.OCR_48PX_CTC, metricsByLang, context)
        // 2E: CharSpot v2 Small ONNX (Japanese pages)
        val jaMetrics = metricsByLang[TextRecognizerLanguage.JAPANESE].orEmpty()
        if (jaMetrics.isNotEmpty()) {
            runRoiOcrPhase(
                "charspot_v2_small_onnx",
                OcrModel.MANGA_OCR_CHARSPOT_V2_SMALL,
                mapOf(TextRecognizerLanguage.JAPANESE to jaMetrics),
                context,
            )
        }

        phaseMs["phase2_ocr"] = System.currentTimeMillis() - p2Start
        writeReport(outDir, metrics, titleLanguageMap, engineMeta, phaseMs, runStart)

        // =========================================================================
        // PHASE 3: Translation (MLKitTranslator vs GoogleTranslator -> ES)
        // =========================================================================
        val p3Start = System.currentTimeMillis()
        Log.i(TAG, "=== PHASE 3: Translators (MLKit vs Google -> ES) ===")
        for ((lang, langMetrics) in metricsByLang) {
            val mlkitTranslator = MLKitTranslator(lang, TextTranslatorLanguage.SPANISH_CASTILIAN)
            try {
                for (m in langMetrics) {
                    val base = m.basePage ?: continue
                    val copy = clonePageForTranslation(base)
                    val res = TranslatePageResult()
                    val t0 = System.currentTimeMillis()
                    try {
                        mlkitTranslator.translatePage(m.job.entryName, copy)
                        res.ms = System.currentTimeMillis() - t0
                        res.texts = copy.blocks.map { it.translation }
                        res.emptyCount = res.texts.count { it.isBlank() }
                        res.unchangedCount = base.blocks.indices.count { i ->
                            val src = base.blocks[i].text.trim()
                            val dst = res.texts.getOrElse(i) { "" }.trim()
                            src.isNotEmpty() && src.equals(dst, ignoreCase = true)
                        }
                        res.translatedCount = res.texts.size - res.emptyCount - res.unchangedCount
                    } catch (t: Throwable) {
                        res.ms = System.currentTimeMillis() - t0
                        res.error = "${t::class.java.simpleName}: ${t.message}"
                    }
                    m.translations["mlkit_translate"] = res
                }
            } finally {
                mlkitTranslator.close()
            }
        }
        releaseBetweenPhases()

        for ((lang, langMetrics) in metricsByLang) {
            val googleTranslator = GoogleTranslator(lang, TextTranslatorLanguage.SPANISH_CASTILIAN)
            try {
                for ((idx, m) in langMetrics.withIndex()) {
                    val base = m.basePage ?: continue
                    if (base.blocks.isEmpty()) continue
                    val copy = clonePageForTranslation(base)
                    val res = TranslatePageResult()
                    val t0 = System.currentTimeMillis()
                    try {
                        googleTranslator.translatePage(m.job.entryName, copy)
                        res.ms = System.currentTimeMillis() - t0
                        res.texts = copy.blocks.map { it.translation }
                        res.emptyCount = res.texts.count { it.isBlank() }
                        res.unchangedCount = base.blocks.indices.count { i ->
                            val src = base.blocks[i].text.trim()
                            val dst = res.texts.getOrElse(i) { "" }.trim()
                            src.isNotEmpty() && src.equals(dst, ignoreCase = true)
                        }
                        res.translatedCount = res.texts.size - res.emptyCount - res.unchangedCount
                    } catch (t: Throwable) {
                        res.ms = System.currentTimeMillis() - t0
                        res.error = "${t::class.java.simpleName}: ${t.message}"
                    }
                    m.translations["google_translate"] = res
                    if (idx < langMetrics.lastIndex) delay(250L)
                }
            } finally {
                googleTranslator.close()
            }
        }
        phaseMs["phase3_translation"] = System.currentTimeMillis() - p3Start
        writeReport(outDir, metrics, titleLanguageMap, engineMeta, phaseMs, runStart)
        releaseBetweenPhases()

        // =========================================================================
        // PHASE 4: Inpainting (FAST non-neural, AOT-GAN LiteRT, LaMa LiteRT)
        // =========================================================================
        val p4Start = System.currentTimeMillis()
        Log.i(TAG, "=== PHASE 4: Inpainting (FAST, AOT-GAN, LaMa) ===")
        runInpaintPhase("fast_non_neural", InpaintingMode.FAST, NeuralInpaintModel.AOT_GAN, metrics, outDir, sampleTags, context)
        runInpaintPhase("aot_litert", InpaintingMode.BALANCE, NeuralInpaintModel.AOT_GAN, metrics, outDir, sampleTags, context)
        runInpaintPhase("lama_litert", InpaintingMode.BALANCE, NeuralInpaintModel.LAMA_LITERT_GPU, metrics, outDir, sampleTags, context)

        // Render final translated overlays on the 8 sample pages
        val typeface = ResourcesCompat.getFont(context, R.font.comic_neue_bold)?.let {
            Typeface.create(it, Typeface.BOLD)
        } ?: Typeface.DEFAULT_BOLD
        val measurer = ProductionTextMeasurer.create(typeface)
        for (m in metrics) {
            if (m.job.tag !in sampleTags) continue
            val basePage = m.basePage ?: continue
            val gTrans = m.translations["google_translate"]
            val mTrans = m.translations["mlkit_translate"]
            val preferred = when {
                gTrans != null && gTrans.error == null && gTrans.texts.size == basePage.blocks.size -> gTrans.texts
                mTrans != null && mTrans.texts.size == basePage.blocks.size -> mTrans.texts
                else -> basePage.blocks.map { it.text }
            }
            val blocksForRender = basePage.blocks.mapIndexed { idx, b ->
                b.copy(translation = preferred.getOrElse(idx) { b.text })
            }
            val t0 = System.currentTimeMillis()
            val layouts = TextLayoutPlanner.plan(blocksForRender, m.width.toFloat(), m.height.toFloat(), 1, false, measurer)
            val overlay = TranslationOverlayView(context)
            overlay.bindLayoutsForTest(layouts, m.width, m.height)
            for (suffix in listOf("fast_non_neural", "aot_litert", "lama_litert")) {
                val cleanedFile = File(outDir, "${m.job.tag}_cleaned_$suffix.jpg")
                if (!cleanedFile.exists()) continue
                val bmp = BitmapFactory.decodeFile(cleanedFile.absolutePath) ?: continue
                val mutable = bmp.copy(Bitmap.Config.ARGB_8888, true)
                bmp.recycle()
                try {
                    overlay.drawLayoutsForTest(Canvas(mutable))
                    saveJpeg(mutable, File(outDir, "${m.job.tag}_final_$suffix.jpg"), quality = 88)
                } finally {
                    mutable.recycle()
                }
            }
            m.renderMs = System.currentTimeMillis() - t0
        }
        phaseMs["phase4_inpainting"] = System.currentTimeMillis() - p4Start
        writeReport(outDir, metrics, titleLanguageMap, engineMeta, phaseMs, runStart)

        // =========================================================================
        // PHASE 5: Colorization (PageColorDetector + ONNX INT8 + NPU W8A8 + LiteRT HQ)
        // =========================================================================
        if (!skipColorization) {
            val p5Start = System.currentTimeMillis()
            Log.i(TAG, "=== PHASE 5: Colorization (ONNX INT8, NPU W8A8, LiteRT HQ) ===")

            // 5A: PageColorDetector + ONNX INT8 (save lossless PNGs for 8 sample pages as PSNR ref)
            val tmpRefDir = File(outDir, "tmp_onnx_ref").apply { mkdirs() }
            run {
                val onnxColor = LiteRtMangaColorizationEngine(context, mode = LiteRtMangaColorizationEngine.Mode.GPU_FP16)
                val tInit = System.nanoTime()
                val avail = onnxColor.isAvailable()
                val initMs = (System.nanoTime() - tInit) / 1_000_000.0
                engineMeta["color_onnx_int8"] = JSONObject()
                    .put("available", avail)
                    .put("initMs", round1(initMs))
                    .put("stamp", onnxColor.currentStamp() ?: JSONObject.NULL)
                try {
                    for (m in metrics) {
                        val bmp = decodeJobBitmap(m.job) ?: continue
                        val res = ColorPageResult()
                        var outBmp: Bitmap? = null
                        try {
                            val det = PageColorDetector.analyze(bmp)
                            m.colorDetectorAlreadyColored = det.isAlreadyColored
                            m.colorDetectorColorfulRatio = det.colorfulRatio.toDouble()
                            m.colorDetectorOccupiedBins = det.occupiedHueBins
                            m.colorDetectorHueStdDeg = det.circularHueStdDeg.toDouble()
                            if (avail) {
                                val t0 = System.nanoTime()
                                outBmp = onnxColor.colorize(bmp, m.job.pageNumber.toLong())
                                res.ms = (System.nanoTime() - t0) / 1_000_000.0
                                res.stamp = onnxColor.currentStamp() ?: ""
                                res.pssMb = currentPssMb()
                                if (m.job.tag in sampleTags) {
                                    saveJpeg(outBmp, File(outDir, "${m.job.tag}_color_onnx.jpg"), quality = 90)
                                    FileOutputStream(File(tmpRefDir, "${m.job.tag}.png")).use { out ->
                                        outBmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                                    }
                                }
                            } else {
                                res.error = "Unavailable"
                            }
                        } catch (t: Throwable) {
                            res.error = "${t::class.java.simpleName}: ${t.message}"
                        } finally {
                            outBmp?.recycle()
                            bmp.recycle()
                        }
                        m.colorization["color_onnx_int8"] = res
                    }
                } finally {
                    onnxColor.close()
                }
                releaseBetweenPhases()
            }

            // 5B: NPU W8A8
            runColorEngine("color_npu_w8a8", metrics, sampleTags, outDir, tmpRefDir, engineMeta) {
                NpuMangaColorizationEngine(context).let { eng ->
                    val tInit = System.nanoTime()
                    val avail = eng.isAvailable()
                    val initMs = (System.nanoTime() - tInit) / 1_000_000.0
                    val err = eng.initializationError()
                    val stamp = eng.currentStamp()
                    Triple(avail, initMs, err) to Triple(
                        { bmp: Bitmap, seed: Long -> eng.colorize(bmp, seed) },
                        { eng.currentStamp() ?: stamp ?: "" },
                        { eng.close() },
                    )
                }
            }

            // 5C: LiteRT HQ
            runColorEngine("color_litert_hq", metrics, sampleTags, outDir, tmpRefDir, engineMeta) {
                LiteRtMangaColorizationEngine(context).let { eng ->
                    val tInit = System.nanoTime()
                    val avail = eng.isAvailable()
                    val initMs = (System.nanoTime() - tInit) / 1_000_000.0
                    val err = eng.initializationError()
                    val stamp = eng.currentStamp()
                    Triple(avail, initMs, err) to Triple(
                        { bmp: Bitmap, seed: Long -> eng.colorize(bmp, seed) },
                        { eng.currentStamp() ?: stamp ?: "" },
                        { eng.close() },
                    )
                }
            }

            tmpRefDir.deleteRecursively()
            phaseMs["phase5_colorization"] = System.currentTimeMillis() - p5Start
        } else {
            Log.i(TAG, "=== PHASE 5: Colorization SKIPPED (-e skipColorization true) ===")
        }
        writeReport(outDir, metrics, titleLanguageMap, engineMeta, phaseMs, runStart)
        Log.i(TAG, "Full40PageAllModelsAuditTest DONE in ${(System.currentTimeMillis() - runStart) / 1000.0}s")
    }

    private suspend fun runDetSegEngine(
        key: String,
        metrics: List<PageMetrics>,
        engineMeta: MutableMap<String, JSONObject>,
        builder: () -> Pair<Triple<String, Double, (Bitmap) -> Int>, () -> Unit>,
    ) {
        Log.i(TAG, "--- P1 [$key] ---")
        var closer: (() -> Unit)? = null
        try {
            val (triple, closeFn) = builder()
            closer = closeFn
            val (provider, initMs, runner) = triple
            engineMeta[key] = JSONObject()
                .put("initMs", round1(initMs))
                .put("provider", provider)
            for ((idx, m) in metrics.withIndex()) {
                val bmp = decodeJobBitmap(m.job) ?: continue
                val res = EnginePageResult()
                try {
                    val t0 = System.nanoTime()
                    res.count = runner(bmp)
                    res.ms = (System.nanoTime() - t0) / 1_000_000.0
                    res.pssMb = currentPssMb()
                } catch (t: Throwable) {
                    res.error = "${t::class.java.simpleName}: ${t.message}"
                    Log.e(TAG, "[$key] failed on ${m.job.tag}", t)
                } finally {
                    bmp.recycle()
                }
                m.detSeg[key] = res
                if ((idx + 1) % 10 == 0) {
                    Log.i(TAG, "[$key] ${idx + 1}/${metrics.size} last=${round1(res.ms)}ms count=${res.count}")
                }
            }
        } catch (t: Throwable) {
            engineMeta[key] = JSONObject().put("error", "${t::class.java.simpleName}: ${t.message}")
            Log.e(TAG, "[$key] init failed", t)
        } finally {
            runCatching { closer?.invoke() }
        }
        releaseBetweenPhases()
    }

    private suspend fun runRoiOcrPhase(
        key: String,
        ocrModel: OcrModel,
        metricsByLang: Map<TextRecognizerLanguage, List<PageMetrics>>,
        context: android.content.Context,
    ) {
        Log.i(TAG, "--- P2 [$key] ---")
        for ((lang, langMetrics) in metricsByLang) {
            val engine = RoiPageRecognitionEngine(
                context = context,
                language = lang,
                ocrModel = ocrModel,
                inpaintingMode = InpaintingMode.FAST,
            )
            try {
                for (m in langMetrics) {
                    val bmp = decodeJobBitmap(m.job) ?: continue
                    val res = OcrPageResult()
                    try {
                        val t0 = System.currentTimeMillis()
                        val page = engine.analyze(bmp)
                        res.analyzeMs = System.currentTimeMillis() - t0
                        res.detectMs = engine.lastDetectMs
                        res.segmentMs = engine.lastSegmentMs
                        res.ocrMs = engine.lastOcrMs
                        res.blockCount = page.blocks.size
                        res.emptyCount = page.blocks.count { it.text.isBlank() }
                        res.provider = engine.lastProvider
                        res.pssMb = currentPssMb()
                        res.texts = page.blocks.map { it.text }
                        if (ocrModel == OcrModel.MANGA_OCR_CHARSPOT_V2_SMALL) {
                            m.basePage = page
                        }
                    } catch (t: Throwable) {
                        res.error = "${t::class.java.simpleName}: ${t.message}"
                        Log.e(TAG, "[$key] failed on ${m.job.tag}", t)
                    } finally {
                        bmp.recycle()
                    }
                    m.ocr[key] = res
                }
            } finally {
                engine.close()
            }
            releaseBetweenPhases()
        }
    }

    private suspend fun runInpaintPhase(
        key: String,
        mode: InpaintingMode,
        neuralModel: NeuralInpaintModel,
        metrics: List<PageMetrics>,
        outDir: File,
        sampleTags: Set<String>,
        context: android.content.Context,
    ) {
        Log.i(TAG, "--- P4 [$key] ---")
        val engine = RoiPageRecognitionEngine(
            context = context,
            language = TextRecognizerLanguage.ENGLISH,
            ocrModel = OcrModel.MLKIT,
            inpaintingMode = mode,
            neuralInpaintModel = neuralModel,
        )
        try {
            for (m in metrics) {
                val basePage = m.basePage ?: continue
                val bmp = decodeJobBitmap(m.job) ?: continue
                val copy = clonePageForInpaint(basePage)
                val res = InpaintPageResult()
                val t0 = System.currentTimeMillis()
                var cleaned: Bitmap? = null
                try {
                    cleaned = engine.inpaint(bmp, copy)
                    res.ms = System.currentTimeMillis() - t0
                    res.status = copy.inpaintStatus.toString()
                    res.modeUsed = copy.inpaintingModeUsed ?: "null"
                    res.pssMb = currentPssMb()
                    if (m.job.tag in sampleTags) {
                        saveJpeg(cleaned ?: bmp, File(outDir, "${m.job.tag}_cleaned_$key.jpg"), quality = 88)
                    }
                } catch (t: Throwable) {
                    res.ms = System.currentTimeMillis() - t0
                    res.error = "${t::class.java.simpleName}: ${t.message}"
                    Log.e(TAG, "[$key] failed on ${m.job.tag}", t)
                } finally {
                    if (cleaned != null && cleaned !== bmp) cleaned.recycle()
                    bmp.recycle()
                }
                m.inpainting[key] = res
            }
        } finally {
            engine.close()
        }
        releaseBetweenPhases()
    }

    private suspend fun runColorEngine(
        key: String,
        metrics: List<PageMetrics>,
        sampleTags: Set<String>,
        outDir: File,
        tmpRefDir: File,
        engineMeta: MutableMap<String, JSONObject>,
        builder: () -> Pair<Triple<Boolean, Double, String?>, Triple<(Bitmap, Long) -> Bitmap, () -> String, () -> Unit>>,
    ) {
        Log.i(TAG, "--- P5 [$key] ---")
        var closer: (() -> Unit)? = null
        try {
            val (status, ops) = builder()
            val (avail, initMs, initErr) = status
            val (colorizeFn, stampFn, closeFn) = ops
            closer = closeFn
            engineMeta[key] = JSONObject()
                .put("available", avail)
                .put("initMs", round1(initMs))
                .put("stamp", stampFn())
                .put("error", initErr ?: JSONObject.NULL)
            for (m in metrics) {
                val res = ColorPageResult()
                if (!avail) {
                    res.error = initErr ?: "Unavailable"
                    m.colorization[key] = res
                    continue
                }
                val bmp = decodeJobBitmap(m.job) ?: continue
                var outBmp: Bitmap? = null
                try {
                    val t0 = System.nanoTime()
                    outBmp = colorizeFn(bmp, m.job.pageNumber.toLong())
                    res.ms = (System.nanoTime() - t0) / 1_000_000.0
                    res.stamp = stampFn()
                    res.pssMb = currentPssMb()
                    if (m.job.tag in sampleTags) {
                        val shortName = key.removePrefix("color_")
                        saveJpeg(outBmp, File(outDir, "${m.job.tag}_color_$shortName.jpg"), quality = 90)
                        val refFile = File(tmpRefDir, "${m.job.tag}.png")
                        if (refFile.isFile) {
                            BitmapFactory.decodeFile(refFile.absolutePath)?.let { refBmp ->
                                try {
                                    val (psnr, mae) = computePsnrAndMae(refBmp, outBmp)
                                    res.psnrVsOnnx = round2(psnr)
                                    res.maeVsOnnx = round2(mae)
                                } finally {
                                    refBmp.recycle()
                                }
                            }
                        }
                    }
                } catch (t: Throwable) {
                    res.error = "${t::class.java.simpleName}: ${t.message}"
                    Log.e(TAG, "[$key] failed on ${m.job.tag}", t)
                } finally {
                    outBmp?.recycle()
                    bmp.recycle()
                }
                m.colorization[key] = res
            }
        } catch (t: Throwable) {
            engineMeta[key] = JSONObject().put("available", false).put("error", "${t::class.java.simpleName}: ${t.message}")
        } finally {
            runCatching { closer?.invoke() }
        }
        releaseBetweenPhases()
    }

    private fun writeReport(
        outDir: File,
        metrics: List<PageMetrics>,
        titleLanguageMap: Map<String, String>,
        engineMeta: Map<String, JSONObject>,
        phaseMs: Map<String, Long>,
        runStart: Long,
    ) {
        val pagesArr = JSONArray()
        for (m in metrics) {
            val detSegObj = JSONObject()
            for ((k, v) in m.detSeg) {
                detSegObj.put(
                    k,
                    JSONObject()
                        .put("ms", round2(v.ms))
                        .put("count", v.count)
                        .put("pssMb", round1(v.pssMb))
                        .put("error", v.error ?: JSONObject.NULL),
                )
            }
            val ocrObj = JSONObject()
            for ((k, v) in m.ocr) {
                ocrObj.put(
                    k,
                    JSONObject()
                        .put("analyzeMs", v.analyzeMs)
                        .put("detectMs", round1(v.detectMs))
                        .put("segmentMs", round1(v.segmentMs))
                        .put("ocrMs", round1(v.ocrMs))
                        .put("blockCount", v.blockCount)
                        .put("emptyCount", v.emptyCount)
                        .put("provider", v.provider)
                        .put("pssMb", round1(v.pssMb))
                        .put("error", v.error ?: JSONObject.NULL)
                        .put("texts", JSONArray(v.texts)),
                )
            }
            val transObj = JSONObject()
            for ((k, v) in m.translations) {
                transObj.put(
                    k,
                    JSONObject()
                        .put("ms", v.ms)
                        .put("translatedCount", v.translatedCount)
                        .put("unchangedCount", v.unchangedCount)
                        .put("emptyCount", v.emptyCount)
                        .put("error", v.error ?: JSONObject.NULL)
                        .put("texts", JSONArray(v.texts)),
                )
            }
            val inpaintObj = JSONObject()
            for ((k, v) in m.inpainting) {
                inpaintObj.put(
                    k,
                    JSONObject()
                        .put("ms", v.ms)
                        .put("status", v.status)
                        .put("modeUsed", v.modeUsed)
                        .put("pssMb", round1(v.pssMb))
                        .put("error", v.error ?: JSONObject.NULL),
                )
            }
            val colorObj = JSONObject()
            for ((k, v) in m.colorization) {
                colorObj.put(
                    k,
                    JSONObject()
                        .put("ms", round1(v.ms))
                        .put("stamp", v.stamp)
                        .put("pssMb", round1(v.pssMb))
                        .put("psnrVsOnnx", v.psnrVsOnnx ?: JSONObject.NULL)
                        .put("maeVsOnnx", v.maeVsOnnx ?: JSONObject.NULL)
                        .put("error", v.error ?: JSONObject.NULL),
                )
            }

            pagesArr.put(
                JSONObject()
                    .put("tag", m.job.tag)
                    .put("titleSlug", m.job.titleSlug)
                    .put("titleName", m.job.titleName)
                    .put("language", m.job.language.name)
                    .put("entry", m.job.entryName)
                    .put("pageNumber", m.job.pageNumber)
                    .put("totalPagesInCbz", m.job.totalPagesInCbz)
                    .put("width", m.width)
                    .put("height", m.height)
                    .put("textScore", m.job.textScore)
                    .put("detSeg", detSegObj)
                    .put("ocr", ocrObj)
                    .put("translations", transObj)
                    .put("inpainting", inpaintObj)
                    .put(
                        "colorDetector",
                        JSONObject()
                            .put("alreadyColored", m.colorDetectorAlreadyColored)
                            .put("colorfulRatio", round2(m.colorDetectorColorfulRatio))
                            .put("occupiedBins", m.colorDetectorOccupiedBins)
                            .put("hueStdDeg", round1(m.colorDetectorHueStdDeg)),
                    )
                    .put("colorization", colorObj)
                    .put("renderMs", m.renderMs),
            )
        }

        val metaObj = JSONObject()
        for ((k, v) in engineMeta) metaObj.put(k, v)

        val phaseObj = JSONObject()
        for ((k, v) in phaseMs) phaseObj.put(k, v)

        val report = JSONObject()
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL} (${Build.SOC_MODEL})")
            .put("androidVersion", Build.VERSION.RELEASE)
            .put("sdkInt", Build.VERSION.SDK_INT)
            .put("pageCount", metrics.size)
            .put("totalRunMs", System.currentTimeMillis() - runStart)
            .put("titleLanguages", JSONObject(titleLanguageMap as Map<*, *>))
            .put("engineMeta", metaObj)
            .put("phaseMs", phaseObj)
            .put("pages", pagesArr)

        File(outDir, "full_40p_report.json").writeText(report.toString(2))
    }

    private fun rotateIfVertical(crop: Bitmap): Bitmap {
        if (crop.height <= crop.width * 1.3f) return crop
        val matrix = Matrix().apply { postRotate(90f) }
        return Bitmap.createBitmap(crop, 0, 0, crop.width, crop.height, matrix, false)
    }

    private fun decodeZipBitmap(zip: ZipFile, entry: ZipEntry): Bitmap? {
        val bytes = zip.getInputStream(entry).use { it.readBytes() }
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = false
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            ?: runCatching {
                val decoder = ca.mpreg.imagedecoder.ImageDecoder.open(java.io.ByteArrayInputStream(bytes))
                    ?: return@runCatching null
                try {
                    val frame = decoder.decode()
                    try {
                        val bmp = Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888)
                        frame.image.rewind()
                        bmp.copyPixelsFromBuffer(frame.image)
                        bmp
                    } finally {
                        runCatching { frame.close() }
                    }
                } finally {
                    runCatching { decoder.close() }
                }
            }.getOrNull()
            ?: return null
        return if (decoded.config != Bitmap.Config.ARGB_8888 || !decoded.isMutable) {
            decoded.copy(Bitmap.Config.ARGB_8888, true).also { decoded.recycle() }
        } else {
            decoded
        }
    }

    private fun decodeJobBitmap(job: PageJob): Bitmap? =
        ZipFile(job.cbzFile).use { zip ->
            val entry = zip.getEntry(job.entryName) ?: return null
            decodeZipBitmap(zip, entry)
        }

    private fun clonePageForTranslation(source: PageTranslation): PageTranslation =
        source.copy(blocks = source.blocks.map { it.copy(translation = "") }.toMutableList())

    private fun clonePageForInpaint(source: PageTranslation): PageTranslation =
        source.copy(
            blocks = source.blocks.map { it.copy() }.toMutableList(),
            inpaintMaskBoxes = source.inpaintMaskBoxes.toList(),
            inpaintingModeUsed = null,
        ).also { cloned ->
            cloned.allTextDetections = source.allTextDetections.toList()
        }

    private suspend fun releaseBetweenPhases() {
        System.gc()
        delay(500L)
    }

    private fun currentPssMb(): Double {
        val info = Debug.MemoryInfo()
        Debug.getMemoryInfo(info)
        return info.totalPss / 1024.0
    }

    private fun saveJpeg(bitmap: Bitmap, file: File, quality: Int = 88) {
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        }
    }

    private fun computePsnrAndMae(ref: Bitmap, candidate: Bitmap): Pair<Double, Double> {
        val w = ref.width
        val h = ref.height
        if (candidate.width != w || candidate.height != h) return 0.0 to 255.0
        val a = IntArray(w * h)
        val b = IntArray(w * h)
        ref.getPixels(a, 0, w, 0, 0, w, h)
        candidate.getPixels(b, 0, w, 0, 0, w, h)
        var sumSq = 0.0
        var sumAbs = 0.0
        for (i in a.indices) {
            val pa = a[i]
            val pb = b[i]
            val dr = abs(((pa shr 16) and 0xFF) - ((pb shr 16) and 0xFF)).toDouble()
            val dg = abs(((pa shr 8) and 0xFF) - ((pb shr 8) and 0xFF)).toDouble()
            val db = abs((pa and 0xFF) - (pb and 0xFF)).toDouble()
            sumSq += dr * dr + dg * dg + db * db
            sumAbs += dr + dg + db
        }
        val n = a.size * 3.0
        val mse = sumSq / n
        return (10.0 * log10((255.0 * 255.0) / max(mse, 1e-12))) to (sumAbs / n)
    }

    private fun isImageEntry(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".jpg") ||
            lower.endsWith(".jpeg") ||
            lower.endsWith(".png") ||
            lower.endsWith(".webp") ||
            lower.endsWith(".avif")
    }

    private val naturalEntryComparator = Comparator<ZipEntry> { a, b ->
        compareNatural(a.name, b.name)
    }

    private fun compareNatural(a: String, b: String): Int {
        var ia = 0
        var ib = 0
        while (ia < a.length && ib < b.length) {
            val ca = a[ia]
            val cb = b[ib]
            if (ca.isDigit() && cb.isDigit()) {
                var ea = ia
                while (ea < a.length && a[ea].isDigit()) ea++
                var eb = ib
                while (eb < b.length && b[eb].isDigit()) eb++
                val na = a.substring(ia, ea).trimStart('0')
                val nb = b.substring(ib, eb).trimStart('0')
                if (na.length != nb.length) return na.length.compareTo(nb.length)
                val cmp = na.compareTo(nb)
                if (cmp != 0) return cmp
                ia = ea
                ib = eb
            } else {
                val cmp = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (cmp != 0) return cmp
                ia++
                ib++
            }
        }
        return a.length.compareTo(b.length)
    }

    private fun round1(v: Double): Double = (v * 10.0).roundToInt() / 10.0
    private fun round2(v: Double): Double = (v * 100.0).roundToInt() / 100.0

    companion object {
        private const val TAG = "Full40PageAllModelsAudit"
        private val TARGET_TITLES = listOf(
            TitleSpec(
                slug = "office",
                name = "[InCase] Office Girlfriend [complete]",
                cbzPath = "/sdcard/Prueba/downloads/IMHentai (ALL)/[InCase] Office Girlfriend [complete]/Chapter.cbz",
            ),
            TitleSpec(
                slug = "week",
                name = "[Incase] Week at the Library [English]",
                cbzPath = "/sdcard/Prueba/downloads/IMHentai (ALL)/[Incase] Week at the Library [English]/Chapter.cbz",
            ),
            TitleSpec(
                slug = "radenkan",
                name = "[SOUND MILK (Otochichi)] Radenkan",
                cbzPath = "/sdcard/Prueba/downloads/IMHentai (ALL)/[SOUND MILK (Otochichi)] Radenkan/group, sound milk_Chapter.cbz",
            ),
            TitleSpec(
                slug = "juujin",
                name = "Juujin ga _Nikubenki Pet_ Toshite Shiiku Sareru Sekai de Mezametara Nikubenki dattan dakedo",
                cbzPath = "/sdcard/Prueba/downloads/Hitomi (ALL)/Juujin ga _Nikubenki Pet_ Toshite Shiiku Sareru Sekai de Mezametara Nikubenki dattan dakedo/doujinshi_Chapter.cbz",
            ),
        )
    }
}
