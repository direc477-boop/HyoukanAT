package eu.kanade.translation.engines.inpainting.litert

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.BuiltinNpuAcceleratorProvider
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import com.google.ai.edge.litert.TensorType
import eu.kanade.translation.engines.inpainting.InpaintBoxGeometry
import eu.kanade.translation.engines.inpainting.InpaintPadOps
import eu.kanade.translation.engines.inpainting.InpaintPixelOps
import eu.kanade.translation.engines.inpainting.InpaintingMode
import eu.kanade.translation.engines.inpainting.PushPullGradient
import eu.kanade.translation.engines.inpainting.bubble.BubbleMaskBuilder
import eu.kanade.translation.model.TranslationBlock
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.translation.NeuralInpaintModel
import tachiyomi.domain.translation.TranslationPreferences
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * Production Google AI Edge LiteRT inpainting engine executing BOTH selectable
 * neural models through ONE shared accelerator-first CompiledModel runtime:
 *  - [NeuralInpaintModel.LAMA_LITERT_GPU] — Manga LaMa fused FP16;
 *  - [NeuralInpaintModel.AOT_GAN] — optimized AOT 512 FP16 (aot-512-regen-gap).
 * Model-specific tensor math lives in [LiteRtTensorAdapter] implementations;
 * the GPU session, 1:1 pad/composite, and tight stroke masking are shared.
 * Init stays accelerator-first with no neural-CPU fallback for AOT: a GPU
 * that fails to compile leaves the engine unavailable. A live GPU/NPU runtime
 * that throws or returns a degenerate all-zero pass demotes ONCE to CPU and
 * reruns; CPU is then reported honestly as the backend.
 *
 * Employs tight stroke masking (fixed pill mask) and ring-median background
 * context padding to eliminate screentone phase distortion and moiré artifacts.
 */
class LiteRTMangaInpaintingEngine(
    private val context: Context,
    private val neuralModel: NeuralInpaintModel = NeuralInpaintModel.LAMA_LITERT_GPU,
    private val enableExperimentalNpu: Boolean = false,
) : AutoCloseable {

    private val adapter: LiteRtTensorAdapter = tensorAdapterFor(neuralModel)

    companion object {
        private const val MODEL_INPUT_SIZE = 512
        private const val FEATHER_RAMP_PX = 8
        private const val MASK_PAD = 2
        private const val MASK_DILATE = 2
        private const val CONTEXT_PADDING = 32
        private const val MAX_CLUSTER_BOX_SIZE = 448
        private const val MODEL_FP16_PATH = "models/inpainting/manga_lama_fused_fp16.tflite"
        private const val MODEL_INT8_PATH = "models/inpainting/manga_lama_fused_int8.tflite"
        private const val FALLBACK_FP16_GZ = "models/inpainting/manga_lama_fused_fp16.tflite.gz"
        private const val FALLBACK_INT8_GZ = "models/inpainting/manga_lama_fused_int8.tflite.gz"
        private const val FALLBACK_DYN_INT8 = "models/inpainting/manga_lama_fused_snapdragon_dyn_int8.tflite"
        private const val MODEL_CACHE_DIR = "models/inpainting"
        private const val MODEL_CACHE_PREFS = "litert_model_cache"
        private const val KEY_APP_UPDATE_TIME = "app_update_time_"
        private const val KEY_EXTRACTED_SIZE = "extracted_size_"

        /** Display names shared by preflight copy and stage stamps. */
        fun displayNameFor(neuralModel: NeuralInpaintModel): String = when (neuralModel) {
            NeuralInpaintModel.LAMA_LITERT_GPU -> "Manga LaMa (LiteRT GPU)"
            NeuralInpaintModel.AOT_GAN -> "AOT-GAN"
        }

        /**
         * Cheap presence-only probe of the model asset ladder: an extracted
         * cache hit or any bundled candidate counts. Never builds a LiteRT or
         * GPU session, so callers may preflight from the UI thread.
         */
        fun isModelAssetPresent(context: Context, neuralModel: NeuralInpaintModel): Boolean {
            val prefs = context.getSharedPreferences(MODEL_CACHE_PREFS, Context.MODE_PRIVATE)
            val appUpdateTime = try {
                context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
            } catch (_: Throwable) {
                0L
            }
            return assetCandidatesFor(neuralModel).any { assetPath ->
                val baseName = File(assetPath).name.removeSuffix(".gz")
                val extracted = File(context.filesDir, "$MODEL_CACHE_DIR/$baseName")
                isExtractedCacheValid(
                    extractedFileExists = extracted.exists(),
                    extractedLength = extracted.length(),
                    cachedTime = prefs.getLong(KEY_APP_UPDATE_TIME + baseName, -1L),
                    cachedSize = prefs.getLong(KEY_EXTRACTED_SIZE + baseName, -1L),
                    appUpdateTime = appUpdateTime,
                ) ||
                    (extracted.exists() && extracted.length() > 1_000_000L) ||
                    bundledAssetPresent(context, assetPath)
            }
        }

        /** BALANCE/QUALITY starts are blocked while the selected model's assets are absent; FAST never blocks. */
        fun isNeuralStartBlocked(prefs: TranslationPreferences, context: Context): Boolean {
            val mode = InpaintingMode.fromPref(prefs.translationInpaintingMode().get())
            if (mode == InpaintingMode.FAST) return false
            return !isModelAssetPresent(context, prefs.translationInpaintingNeuralModel().get())
        }

        private fun assetCandidatesFor(neuralModel: NeuralInpaintModel): List<String> = when (neuralModel) {
            NeuralInpaintModel.LAMA_LITERT_GPU -> listOf(MODEL_FP16_PATH, FALLBACK_FP16_GZ, FALLBACK_DYN_INT8)
            NeuralInpaintModel.AOT_GAN -> listOf(tensorAdapterFor(neuralModel).modelAssetPath)
        }

        private fun bundledAssetPresent(context: Context, assetPath: String): Boolean =
            listOf(assetPath, if (assetPath.endsWith(".gz")) assetPath.removeSuffix(".gz") else "$assetPath.gz")
                .distinct()
                .any { candidate ->
                    try {
                        context.assets.open(candidate).close()
                        true
                    } catch (_: Exception) {
                        false
                    }
                }

        /** Cache-hit rule shared by the extractor and the presence probe. */
        internal fun isExtractedCacheValid(
            extractedFileExists: Boolean,
            extractedLength: Long,
            cachedTime: Long,
            cachedSize: Long,
            appUpdateTime: Long,
        ): Boolean = extractedFileExists &&
            extractedLength > 1_000_000L &&
            cachedTime == appUpdateTime &&
            (cachedSize <= 0L || extractedLength == cachedSize)

        /** A silently no-op delegate leaves the output tensor untouched at zero. */
        internal fun isDegenerateOutput(output: FloatArray): Boolean {
            for (value in output) if (value != 0f) return false
            return true
        }
    }

    private var model: CompiledModel? = null
    private var environment: Environment? = null
    private var backendName: String = "UNINITIALIZED"
    private var runtimeModelFile: File? = null
    private var activeAccelerator: Accelerator? = null

    // Inputs bind BY SIGNATURE NAME, never by buffer index. The AOT flatbuffer
    // lists mask as subgraph input 0 and image as input 1, so index-ordered
    // buffers would silently invert the tensors; every candidate name is
    // validated against its exact float NHWC shape before use and the run()
    // call passes name-keyed buffer maps. Any resolution failure fails closed.
    private val signatureName: String = "serving_default"
    private var resolvedImageInputName: String? = null
    private var resolvedMaskInputName: String? = null
    private var resolvedOutputName: String? = null
    private var imageInputBuffer: TensorBuffer? = null
    private var maskInputBuffer: TensorBuffer? = null
    private var outputBuffer: TensorBuffer? = null

    // Reused input arrays feed the LiteRT TensorBuffers without allocating a
    // new pixel tensor for every patch (NHWC RGB + binary mask).
    private val imageInputValues = FloatArray(MODEL_INPUT_SIZE * MODEL_INPUT_SIZE * 3)
    private val maskInputValues = FloatArray(MODEL_INPUT_SIZE * MODEL_INPUT_SIZE)

    // Pooled scratch arrays for 1:1 padding
    private val paddedSourcePixels = IntArray(MODEL_INPUT_SIZE * MODEL_INPUT_SIZE)
    private val paddedMaskPixels = IntArray(MODEL_INPUT_SIZE * MODEL_INPUT_SIZE)
    private val paddedOutputPixels = IntArray(MODEL_INPUT_SIZE * MODEL_INPUT_SIZE)

    private val initLock = Any()
    private var isInitialized: Boolean = false

    fun isAvailable(): Boolean {
        synchronized(initLock) {
            ensureInitialized()
            return model != null
        }
    }

    fun getBackendName(): String = backendName

    private fun ensureInitialized() {
        synchronized(initLock) {
            if (isInitialized) return
            val startInit = System.currentTimeMillis()
            try {
                var modelFile = getOrExtractModelFile(context, adapter.modelAssetPath)
                if (modelFile == null && neuralModel == NeuralInpaintModel.LAMA_LITERT_GPU) {
                    // LaMa-only historical fallback ladder (gz / dynamic int8).
                    logcat(LogPriority.INFO) { "[LiteRTInpaint] Primary model ${adapter.modelAssetPath} missing; trying gz $FALLBACK_FP16_GZ" }
                    modelFile = getOrExtractModelFile(context, FALLBACK_FP16_GZ)
                    if (modelFile == null || !modelFile.exists() || modelFile.length() == 0L) {
                        logcat(LogPriority.INFO) { "[LiteRTInpaint] Plain FP16 model missing; trying dynamic INT8 $FALLBACK_DYN_INT8" }
                        modelFile = getOrExtractModelFile(context, FALLBACK_DYN_INT8)
                    }
                }

                if (modelFile == null || !modelFile.exists() || modelFile.length() == 0L) {
                    logcat(LogPriority.WARN) { "[LiteRTInpaint] No model file available; LiteRT inpainter unavailable" }
                    return
                }
                runtimeModelFile = modelFile

                val libDir = context.applicationInfo.nativeLibraryDir
                val envOptions = mapOf(
                    Environment.Option.CompilerPluginLibraryDir to libDir,
                    Environment.Option.DispatchLibraryDir to libDir,
                )
                val env = try {
                    Environment.create(
                        context,
                        BuiltinNpuAcceleratorProvider(context),
                        envOptions,
                    )
                } catch (t: Throwable) {
                    logcat(LogPriority.WARN, t) { "[LiteRTInpaint] Environment with NpuAcceleratorProvider failed; falling back to default Environment" }
                    Environment.create(context)
                }
                environment = env
                val availableAccelerators = try {
                    env.getAvailableAccelerators()
                } catch (e: Throwable) {
                    logcat(LogPriority.WARN, e) { "[LiteRTInpaint] Failed to query available accelerators" }
                    emptySet()
                }
                logcat(LogPriority.INFO) {
                    "[LiteRTInpaint] Accelerators registered in LiteRT runtime: $availableAccelerators"
                }

                var compiled = false

                // 1. GPU FIRST — always, for BOTH models, regardless of the
                // experimental NPU opt-in. The selected FP16 artifact runs on
                // the GPU delegate; nothing may displace this first attempt.
                logcat(LogPriority.INFO) {
                    "[LiteRTInpaint] GPU-first init: ${adapter.logLabel} (${adapter.modelAssetPath})"
                }
                if (Accelerator.GPU in availableAccelerators || availableAccelerators.isEmpty()) {
                    compiled = tryCreateCompiledModel(modelFile, Accelerator.GPU, env)
                } else {
                    logcat(LogPriority.WARN) { "[LiteRTInpaint] GPU accelerator not registered in LiteRT environment" }
                }

                // 2. Experimental Qualcomm NPU — separate opt-in, LaMa INT8
                // only, attempted ONLY after GPU failed. Never for AOT; never
                // displaces the GPU-first attempt above.
                val npuAttempted = !compiled &&
                    enableExperimentalNpu &&
                    neuralModel == NeuralInpaintModel.LAMA_LITERT_GPU &&
                    Accelerator.NPU in availableAccelerators
                if (npuAttempted) {
                    logcat(LogPriority.INFO) {
                        "[LiteRTInpaint] Experimental NPU opt-in after GPU failure; attempting NPU compilation with INT8 model"
                    }
                    val npuModelFile = getOrExtractModelFile(context, MODEL_INT8_PATH)
                        ?: getOrExtractModelFile(context, FALLBACK_INT8_GZ)
                    if (npuModelFile != null) {
                        compiled = tryCreateCompiledModel(npuModelFile, Accelerator.NPU, env)
                    } else {
                        logcat(LogPriority.WARN) {
                            "[LiteRTInpaint] INT8 model file not found for NPU; skipping NPU to avoid unaccelerated FP16 emulation"
                        }
                    }
                }

                // 3. If the experimental NPU attempt failed, give GPU one
                // final retry (the opt-in path may have perturbed state).
                if (!compiled && npuAttempted) {
                    if (Accelerator.GPU in availableAccelerators || availableAccelerators.isEmpty()) {
                        logcat(LogPriority.INFO) { "[LiteRTInpaint] Final GPU retry after failed experimental NPU attempt" }
                        compiled = tryCreateCompiledModel(modelFile, Accelerator.GPU, env)
                    }
                }

                // NO neural CPU fallback at init: an unsupported GPU leaves the engine
                // unavailable so callers take their honest unavailable/error or the
                // user-enabled CLASSICAL fallback. Runtime recovery lives in runRecoveredPass.

                if (model == null) {
                    env.close()
                    environment = null
                    logcat(LogPriority.WARN) { "[LiteRTInpaint] All LiteRT CompiledModel initialization paths failed" }
                    return
                }

                val elapsed = System.currentTimeMillis() - startInit
                logcat(LogPriority.INFO) {
                    "[LiteRTInpaint] Ready in ${elapsed}ms | Backend: $backendName | " +
                        "image='$resolvedImageInputName' mask='$resolvedMaskInputName' out='$resolvedOutputName'"
                }
            } catch (e: Throwable) {
                logcat(LogPriority.ERROR, e) { "[LiteRTInpaint] Initialization failed completely" }
                closeRuntime()
            } finally {
                isInitialized = true
            }
        }
    }

    /** Builds the official CompiledModel and its reusable named TensorBuffers. */
    private fun tryCreateCompiledModel(
        modelFile: File,
        accelerator: Accelerator,
        env: Environment,
    ): Boolean {
        var createdModel: CompiledModel? = null
        var createdImageBuffer: TensorBuffer? = null
        var createdMaskBuffer: TensorBuffer? = null
        var createdOutputBuffer: TensorBuffer? = null
        try {
            val options = CompiledModel.Options(accelerator)
            if (accelerator == Accelerator.NPU) {
                try {
                    val qcOptions = CompiledModel.QualcommOptions(
                        logLevel = CompiledModel.QualcommOptions.LogLevel.INFO,
                        htpPerformanceMode = CompiledModel.QualcommOptions.HtpPerformanceMode.BURST,
                        optimizationLevel = CompiledModel.QualcommOptions.OptimizationLevel.HTP_OPTIMIZE_FOR_INFERENCE,
                    )
                    options.qualcommOptions = qcOptions
                    logcat(LogPriority.INFO) { "[LiteRTInpaint] Configured QualcommOptions: HTP BURST / OPTIMIZE_FOR_INFERENCE" }
                } catch (t: Throwable) {
                    logcat(LogPriority.WARN, t) { "[LiteRTInpaint] Failed to set QualcommOptions" }
                }
            }

            createdModel = CompiledModel.create(
                modelFile.absolutePath,
                options,
                env,
            )

            // Bind EVERY tensor by its validated SIGNATURE name — never by
            // buffer index. The AOT flatbuffer lists mask as subgraph input 0
            // and image as input 1, so index-ordered buffers would silently
            // invert the tensors. Resolution validates float + exact NHWC
            // shape per candidate and FAILS CLOSED when nothing matches.
            val imageShape = listOf(1, MODEL_INPUT_SIZE, MODEL_INPUT_SIZE, 3)
            val maskShape = listOf(1, MODEL_INPUT_SIZE, MODEL_INPUT_SIZE, 1)
            val resolvedImage = LiteRtSignatureBinding.resolveName(
                adapter.imageInputNameCandidates,
                imageShape,
            ) { name -> lookupInputTensor(createdModel, name) }
                ?: throw IllegalStateException(
                    "[LiteRTInpaint] ${adapter.logLabel}: no image input candidate " +
                        "${adapter.imageInputNameCandidates} resolved as FLOAT $imageShape under signature '$signatureName'",
                )
            val resolvedMask = LiteRtSignatureBinding.resolveName(
                adapter.maskInputNameCandidates,
                maskShape,
            ) { name -> lookupInputTensor(createdModel, name) }
                ?: throw IllegalStateException(
                    "[LiteRTInpaint] ${adapter.logLabel}: no mask input candidate " +
                        "${adapter.maskInputNameCandidates} resolved as FLOAT $maskShape under signature '$signatureName'",
                )
            val resolvedOutput = LiteRtSignatureBinding.resolveName(
                adapter.outputNameCandidates,
                imageShape,
            ) { name -> lookupOutputTensor(createdModel, name) }
                ?: throw IllegalStateException(
                    "[LiteRTInpaint] ${adapter.logLabel}: no output candidate " +
                        "${adapter.outputNameCandidates} resolved as FLOAT $imageShape under signature '$signatureName'",
                )
            createdImageBuffer = createdModel.createInputBuffer(resolvedImage, signatureName)
            createdMaskBuffer = createdModel.createInputBuffer(resolvedMask, signatureName)
            createdOutputBuffer = createdModel.createOutputBuffer(resolvedOutput, signatureName)

            model = createdModel
            imageInputBuffer = createdImageBuffer
            maskInputBuffer = createdMaskBuffer
            outputBuffer = createdOutputBuffer
            resolvedImageInputName = resolvedImage
            resolvedMaskInputName = resolvedMask
            resolvedOutputName = resolvedOutput
            activeAccelerator = accelerator
            backendName = when (accelerator) {
                Accelerator.NPU -> "NPU (LiteRT CompiledModel)"
                Accelerator.GPU -> "GPU (LiteRT CompiledModel)"
                else -> "CPU (LiteRT CompiledModel)"
            }
            logcat(LogPriority.INFO) {
                "[LiteRTInpaint] $backendName initialized on ${modelFile.name}: " +
                    "image='$resolvedImage' mask='$resolvedMask' out='$resolvedOutput' (${adapter.logLabel})"
            }
            return true
        } catch (e: Throwable) {
            createdImageBuffer?.let { runCatching { it.close() } }
            createdMaskBuffer?.let { runCatching { it.close() } }
            createdOutputBuffer?.let { runCatching { it.close() } }
            runCatching { createdModel?.close() }
            val acceleratorName = when (accelerator) {
                Accelerator.NPU -> "NPU"
                Accelerator.GPU -> "GPU"
                else -> "CPU"
            }
            logcat(LogPriority.WARN, e) { "[LiteRTInpaint] $acceleratorName CompiledModel initialization failed on ${modelFile.name}" }
            return false
        }
    }

    /** Signature-level tensor metadata; null when the name is not resolvable. */
    private fun lookupInputTensor(model: CompiledModel, name: String): LiteRtTensorInfo? {
        return try {
            val tensorType = model.getInputTensorType(name, signatureName)
            LiteRtTensorInfo(
                isFloat = tensorType.elementType == TensorType.ElementType.FLOAT,
                dimensions = tensorType.layout?.dimensions,
            )
        } catch (t: Throwable) {
            logcat(LogPriority.INFO) { "[LiteRTInpaint] Input candidate '$name' not resolvable: ${t.message}" }
            null
        }
    }

    /** Signature-level output tensor metadata; null when the name is not resolvable. */
    private fun lookupOutputTensor(model: CompiledModel, name: String): LiteRtTensorInfo? {
        return try {
            val tensorType = model.getOutputTensorType(name, signatureName)
            LiteRtTensorInfo(
                isFloat = tensorType.elementType == TensorType.ElementType.FLOAT,
                dimensions = tensorType.layout?.dimensions,
            )
        } catch (t: Throwable) {
            logcat(LogPriority.INFO) { "[LiteRTInpaint] Output candidate '$name' not resolvable: ${t.message}" }
            null
        }
    }

    private fun getOrExtractModelFile(context: Context, assetPath: String): File? {
        val targetDir = File(context.filesDir, MODEL_CACHE_DIR)
        if (!targetDir.exists()) targetDir.mkdirs()
        val baseName = File(assetPath).name.removeSuffix(".gz")
        val targetFile = File(targetDir, baseName)
        val prefs = context.getSharedPreferences(MODEL_CACHE_PREFS, Context.MODE_PRIVATE)

        val appUpdateTime = try {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        } catch (_: Throwable) {
            0L
        }
        val cachedTime = prefs.getLong(KEY_APP_UPDATE_TIME + baseName, -1L)
        val cachedSize = prefs.getLong(KEY_EXTRACTED_SIZE + baseName, -1L)

        if (
            isExtractedCacheValid(
                extractedFileExists = targetFile.exists(),
                extractedLength = targetFile.length(),
                cachedTime = cachedTime,
                cachedSize = cachedSize,
                appUpdateTime = appUpdateTime,
            )
        ) {
            return targetFile
        }

        val candidates = listOf(
            assetPath,
            if (assetPath.endsWith(".gz")) assetPath.removeSuffix(".gz") else "$assetPath.gz",
        ).distinct()

        for (candidate in candidates) {
            val isGzip = candidate.endsWith(".gz")
            try {
                val tempFile = File(targetDir, "${targetFile.name}.tmp")
                context.assets.open(candidate).use { rawInput ->
                    val input = if (isGzip) java.util.zip.GZIPInputStream(rawInput) else rawInput
                    tempFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                if (!tempFile.renameTo(targetFile)) {
                    tempFile.copyTo(targetFile, overwrite = true)
                    tempFile.delete()
                }
                prefs.edit()
                    .putLong(KEY_APP_UPDATE_TIME + baseName, appUpdateTime)
                    .putLong(KEY_EXTRACTED_SIZE + baseName, targetFile.length())
                    .apply()
                logcat(LogPriority.INFO) {
                    "[LiteRTInpaint] Extracted asset $candidate to ${targetFile.absolutePath} (${targetFile.length()} bytes)"
                }
                return targetFile
            } catch (_: Exception) {
                // Try next candidate
            }
        }
        if (targetFile.exists() && targetFile.length() > 1_000_000L) {
            prefs.edit()
                .putLong(KEY_APP_UPDATE_TIME + baseName, appUpdateTime)
                .putLong(KEY_EXTRACTED_SIZE + baseName, targetFile.length())
                .apply()
            return targetFile
        }
        logcat(LogPriority.ERROR) { "[LiteRTInpaint] Failed to extract any asset candidate for $assetPath to storage" }
        return null
    }

    /**
     * Executes neural inpainting on the provided page bitmap across detected boxes and masks.
     * Uses 1:1 tight pill stroke masking and ring-median background padding to preserve original artwork sharpness.
     */
    fun inpaintRegions(
        image: Bitmap,
        boxes: List<IntArray>,
        labels: List<Int>? = null,
        blocks: List<TranslationBlock>? = null,
    ): Bitmap {
        if (boxes.isEmpty() && (blocks == null || blocks.none { it.segmentationMask != null })) {
            return image
        }

        synchronized(initLock) {
            ensureInitialized()
            if (model == null) {
                logcat(LogPriority.WARN) { "[LiteRTInpaint] CompiledModel not available; returning unmodified bitmap" }
                return image
            }

            val result = image.copy(Bitmap.Config.ARGB_8888, true)
            fillPatchesInPlace(result, boxes)
            return result
        }
    }

    /**
     * Neural fill for Paddle-refined free-text line boxes, mutating [image] in
     * place. Speech bubbles never route here — the dispatch keeps them on the
     * smooth diffusion path — so every box in [boxes] is free text.
     *
     * Returns the mutated [image], or null when the CompiledModel is unavailable
     * (the caller falls back to its classical free-text path).
     */
    fun inpaintFreeText(
        image: Bitmap,
        groupBoxes: List<IntArray>,
    ): Bitmap? {
        if (groupBoxes.isEmpty()) return image
        synchronized(initLock) {
            ensureInitialized()
            if (model == null) return null
            fillPatchesInPlace(image, groupBoxes)
            return image
        }
    }

    /**
     * Neural fill for ONE speech-bubble segmentation-mask tile, invoked by the
     * [eu.kanade.translation.engines.inpainting.aot.NeuralInpaintingCoordinator]
     * in QUALITY mode. [localMask] is the (contour-eroded) supplied bubble
     * segmentation crop — a non-rectangular balloon interior, never a bounding
     * box or pill — and it is preserved in shape through the 1:1 pad, model
     * inference, centered crop, and feathered compositing; pixels outside the
     * mask keep their original values ([eu.kanade.translation.engines.inpainting.InpaintPixelOps.compositeInto]
     * blends with alpha 0 there).
     *
     * Returns the filled side×side candidate pixels WITHOUT compositing (the
     * caller owns the feathered blend), or null when the CompiledModel is
     * unavailable or the geometry does not match (the caller falls back to the
     * ONNX ladder, then the solid median blend).
     */
    fun inpaintMaskedSquare(
        image: Bitmap,
        localMask: ByteArray,
        crop: IntArray,
        side: Int,
    ): IntArray? {
        if (side <= 0 || side > MODEL_INPUT_SIZE) return null
        if (localMask.size != side * side) return null
        if (crop.size < 4 || crop[2] - crop[0] != side || crop[3] - crop[1] != side) return null
        if (crop[0] < 0 || crop[1] < 0) return null
        synchronized(initLock) {
            ensureInitialized()
            if (model == null) return null
            val sourceSquare = IntArray(side * side)
            image.getPixels(sourceSquare, 0, side, crop[0], crop[1], side, side)

            // Flat speech-bubble bypass: solid white/cream/colored bubbles fill cleanly
            // in <1 ms with zero neural gray haze instead of running LaMa/AOT inference.
            val uniformBubbleColor = PushPullGradient.detectUniformRingFillColor(
                pixels = sourceSquare,
                width = side,
                height = side,
                mask = localMask,
                ring = PushPullGradient.DEFAULT_RING,
                maxChannelDelta = 12,
                minUniformFraction = 0.92f,
            )
            if (uniformBubbleColor != null) {
                return IntArray(side * side) { uniformBubbleColor }
            }

            val localMaskPixels = IntArray(side * side) { i ->
                if (localMask[i] != 0.toByte()) 0xFFFFFFFF.toInt() else 0
            }

            // 1:1 padding into the 512x512 tensor canvas. When side == 512 this is
            // a direct copy; the mask shape survives exactly (no resize, no warp).
            if (side == MODEL_INPUT_SIZE) {
                System.arraycopy(sourceSquare, 0, paddedSourcePixels, 0, side * side)
                System.arraycopy(localMaskPixels, 0, paddedMaskPixels, 0, side * side)
            } else {
                val background = PushPullGradient.localRingMedian(
                    sourceSquare,
                    side,
                    side,
                    localMask,
                    PushPullGradient.DEFAULT_RING,
                )
                InpaintPadOps.padSquareInto(sourceSquare, side, background, paddedSourcePixels)
                InpaintPadOps.padSquareInto(localMaskPixels, side, 0, paddedMaskPixels)
            }

            val outputValues = runPaddedModel() ?: return null
            return decodeOutputSquare(outputValues, side)
        }
    }

    /** Runs the model on the shared padded tensors; null when the model is closed. Caller holds [initLock]. */
    private fun runPaddedModel(): FloatArray? {
        val activeModel = model ?: return null
        val imageBuffer = imageInputBuffer ?: return null
        val maskBuffer = maskInputBuffer ?: return null
        val outBuffer = outputBuffer ?: return null
        val imageName = resolvedImageInputName ?: return null
        val maskName = resolvedMaskInputName ?: return null
        val outName = resolvedOutputName ?: return null

        // Name-keyed run: the runtime resolves each buffer through the
        // signature, so physical subgraph input order (mask-first for AOT)
        // cannot invert the tensors. The per-model tensor contract ([adapter])
        // owns the encode math.
        var imageIndex = 0
        for (i in 0 until MODEL_INPUT_SIZE * MODEL_INPUT_SIZE) {
            val isMask = if ((paddedMaskPixels[i] and 0xFF) > 127) 1.0f else 0.0f
            adapter.encodePixel(paddedSourcePixels[i], isMask, imageInputValues, imageIndex, maskInputValues, i)
            imageIndex += 3
        }
        val output = try {
            runNeuralPass(activeModel, imageBuffer, maskBuffer, outBuffer, imageName, maskName, outName)
        } catch (failure: Throwable) {
            runRecoveredPass(failure) ?: throw failure
        }
        if (!isDegenerateOutput(output)) return output
        // A dead GPU delegate can no-op run() and leave the output tensor at
        // zero; decoding that verbatim paints flat 0.5-gray over the masks.
        val degraded = IllegalStateException("[LiteRTInpaint] $backendName returned an all-zero output tensor")
        return runRecoveredPass(degraded) ?: throw degraded
    }

    private fun runNeuralPass(
        activeModel: CompiledModel,
        imageBuffer: TensorBuffer,
        maskBuffer: TensorBuffer,
        outBuffer: TensorBuffer,
        imageName: String,
        maskName: String,
        outName: String,
    ): FloatArray {
        imageBuffer.writeFloat(imageInputValues)
        maskBuffer.writeFloat(maskInputValues)
        activeModel.run(
            mapOf(imageName to imageBuffer, maskName to maskBuffer),
            mapOf(outName to outBuffer),
            signatureName,
        )
        return outBuffer.readFloat()
    }

    /**
     * Single failure recovery: rebuild the runtime on CPU and rerun the pass.
     * Null when already on CPU or the rebuild fails — the caller then surfaces
     * the original failure instead of retrying blind.
     */
    private fun runRecoveredPass(failure: Throwable): FloatArray? {
        if (activeAccelerator == Accelerator.CPU) return null
        val file = runtimeModelFile ?: return null
        val env = environment ?: return null
        logcat(LogPriority.WARN, failure) {
            "[LiteRTInpaint] $backendName pass failed or degenerate; demoting to CPU"
        }
        releaseCompiledModel()
        if (!tryCreateCompiledModel(file, Accelerator.CPU, env)) {
            isInitialized = false
            return null
        }
        val rebuiltModel = model ?: return null
        val imageBuffer = imageInputBuffer ?: return null
        val maskBuffer = maskInputBuffer ?: return null
        val outBuffer = outputBuffer ?: return null
        val imageName = resolvedImageInputName ?: return null
        val maskName = resolvedMaskInputName ?: return null
        val outName = resolvedOutputName ?: return null
        return runNeuralPass(rebuiltModel, imageBuffer, maskBuffer, outBuffer, imageName, maskName, outName)
    }

    /** Closes the CompiledModel and its buffers while keeping the Environment alive for a rebuild. */
    private fun releaseCompiledModel() {
        imageInputBuffer?.let { runCatching { it.close() } }
        maskInputBuffer?.let { runCatching { it.close() } }
        outputBuffer?.let { runCatching { it.close() } }
        imageInputBuffer = null
        maskInputBuffer = null
        outputBuffer = null
        resolvedImageInputName = null
        resolvedMaskInputName = null
        resolvedOutputName = null
        activeAccelerator = null
        runCatching { model?.close() }
        model = null
    }

    /**
     * Decodes the raw NHWC output into sourceSide×sourceSide pixels. The
     * monochrome projection uses the PADDED source, so the decision is stable
     * regardless of the crop side; the centered side×side area is extracted
     * 1:1 (zero scaling blur) and copied so later patches cannot alias it.
     */
    private fun decodeOutputSquare(outputValues: FloatArray, sourceSide: Int): IntArray {
        // Adapter decodes its native output range (LaMa [0,1], AOT [-1,1])
        // into 0..255 ARGB; the monochrome projection then runs on adapter
        // output so the decision stays stable regardless of the crop side.
        val adapterPixels = IntArray(MODEL_INPUT_SIZE * MODEL_INPUT_SIZE)
        for (i in 0 until MODEL_INPUT_SIZE * MODEL_INPUT_SIZE) {
            val outputIndex = i * 3
            adapterPixels[i] = adapter.decodePixel(
                outputValues[outputIndex],
                outputValues[outputIndex + 1],
                outputValues[outputIndex + 2],
            )
        }
        val isMonochrome = isMonochromeCrop(paddedSourcePixels, MODEL_INPUT_SIZE * MODEL_INPUT_SIZE)
        for (i in 0 until MODEL_INPUT_SIZE * MODEL_INPUT_SIZE) {
            val p = adapterPixels[i]
            if (isMonochrome) {
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val lum = ((r * 299 + g * 587 + b * 114 + 500) / 1000).coerceIn(0, 255)
                paddedOutputPixels[i] = (0xFF shl 24) or (lum shl 16) or (lum shl 8) or lum
            } else {
                paddedOutputPixels[i] = p
            }
        }
        return if (sourceSide == MODEL_INPUT_SIZE) {
            paddedOutputPixels.copyOf()
        } else {
            val decoded = IntArray(sourceSide * sourceSide)
            InpaintPadOps.cropSquareInto(paddedOutputPixels, sourceSide, decoded)
            decoded
        }
    }

    /** Page dims cached per fill for the benchmark log. Caller holds [initLock]. */
    private fun fillPatchesInPlace(
        image: Bitmap,
        boxes: List<IntArray>,
    ) {
        // close() uses the same monitor. Recheck after acquiring it so a caller
        // that passed its earlier availability check can safely bail out.
        if (model == null) {
            logcat(LogPriority.WARN) { "[LiteRTInpaint] Model closed before inference" }
            return
        }
        val pageStart = System.currentTimeMillis()
        var totalInferMs = 0L
        var patchCount = 0
        var uniformFastFillCount = 0

        val pageW = image.width
        val pageH = image.height

        // 1. Cluster boxes into contextual evaluation patches (at most MODEL_INPUT_SIZE)
        val patches = clusterIntoPatches(boxes, pageW, pageH, MODEL_INPUT_SIZE, CONTEXT_PADDING)
        logcat(LogPriority.INFO) {
            "[LiteRTInpaint] inputBoxes=${boxes.size} boxes=" + boxes.joinToString { "[${it[0]},${it[1]},${it[2]},${it[3]}]" } +
                " -> patches=${patches.size}: " + patches.joinToString { p -> "${p.cropRect} (contained=${p.containedBoxes.size})" }
        }

        for (patch in patches) {
            val cropRect = patch.cropRect
            val side = cropRect.width()
            if (side <= 0 || cropRect.height() != side) continue

            // Read sub-rectangle directly from image
            val sourceSquare = IntArray(side * side)
            image.getPixels(sourceSquare, 0, side, cropRect.left, cropRect.top, side, side)

            // Localize text boxes to cropRect coordinates
            val localBoxes = patch.containedBoxes.mapNotNull { box ->
                InpaintBoxGeometry.localizeBox(box, cropRect.left, cropRect.top, side, side)
            }
            if (localBoxes.isEmpty()) continue

            // Build tight fixed pill mask (stroke masking: pad = 2, dilate = 2)
            val localMaskBytes = BubbleMaskBuilder.buildFixedPillMask(
                boxes = localBoxes,
                width = side,
                height = side,
                pad = MASK_PAD,
                dilateRadius = MASK_DILATE,
            )
            if (localMaskBytes.none { it != 0.toByte() }) continue

            // Fast path for flat solid backgrounds (e.g. pure black/white narration margins
            // or flat cream borderless speech bubbles): avoids neural forward passes and gray haze.
            val uniformColor = PushPullGradient.detectUniformRingFillColor(
                pixels = sourceSquare,
                width = side,
                height = side,
                mask = localMaskBytes,
                ring = PushPullGradient.DEFAULT_RING,
                maxChannelDelta = 10,
                minUniformFraction = 0.93f,
            )
            val decodedSquare = if (uniformColor != null) {
                uniformFastFillCount++
                IntArray(side * side) { uniformColor }
            } else {
                val filledBorderRows = PushPullGradient.fillUniformBorderRows(
                    pixels = sourceSquare,
                    width = side,
                    height = side,
                    mask = localMaskBytes,
                )
                if (filledBorderRows > 0 && localMaskBytes.none { it != 0.toByte() }) {
                    uniformFastFillCount++
                    sourceSquare
                } else {
                    val localMaskPixels = IntArray(side * side) { i ->
                        if (localMaskBytes[i] != 0.toByte()) 0xFFFFFFFF.toInt() else 0
                    }

                    // Pad into 512x512 tensor canvas:
                    // When side == MODEL_INPUT_SIZE, padSquareInto is a direct copy.
                    // When side < MODEL_INPUT_SIZE, use local ring-median background padding
                    // so screentones are not distorted by border replicate streaks.
                    if (side == MODEL_INPUT_SIZE) {
                        System.arraycopy(sourceSquare, 0, paddedSourcePixels, 0, side * side)
                        System.arraycopy(localMaskPixels, 0, paddedMaskPixels, 0, side * side)
                    } else {
                        val background = PushPullGradient.localRingMedian(
                            sourceSquare,
                            side,
                            side,
                            localMaskBytes,
                            PushPullGradient.DEFAULT_RING,
                        )
                        InpaintPadOps.padSquareInto(sourceSquare, side, background, paddedSourcePixels)
                        InpaintPadOps.padSquareInto(localMaskPixels, side, 0, paddedMaskPixels)
                    }

                    // 2. LiteRT CompiledModel inference into its preallocated TensorBuffers.
                    val inferStart = System.currentTimeMillis()
                    val outputValues = runPaddedModel()
                    if (outputValues == null) {
                        logcat(LogPriority.WARN) { "[LiteRTInpaint] Model closed before inference completed" }
                        break
                    }
                    totalInferMs += System.currentTimeMillis() - inferStart
                    patchCount++

                    // 3. Decode the centered side x side area back (1:1 pixel scale, zero scaling blur!)
                    decodeOutputSquare(outputValues, side)
                }
            }

            // 4. Feathered alpha compositing with smoothstep falloff preserving original artwork outside mask
            val alphaField = BubbleMaskBuilder.featherAlphaField(
                localMaskBytes,
                side,
                side,
                FEATHER_RAMP_PX,
            )
            val blendedSquare = IntArray(side * side)
            InpaintPixelOps.compositeInto(sourceSquare, decodedSquare, alphaField, blendedSquare)

            // 5. Write back to image bitmap
            image.setPixels(blendedSquare, 0, side, cropRect.left, cropRect.top, side, side)
        }

        val totalPageElapsed = System.currentTimeMillis() - pageStart
        logcat(LogPriority.INFO) {
            "[InpaintBenchmark] Mode=${adapter.logLabel} (LiteRT CompiledModel) | Backend=$backendName | " +
                "Patches=$patchCount | UniformFastFill=$uniformFastFillCount | PureInferMs=${totalInferMs}ms | TotalPageMs=${totalPageElapsed}ms | " +
                "PageSize=${pageW}x$pageH"
        }
    }

    private data class InpaintPatch(
        val cropRect: Rect,
        val containedBoxes: List<IntArray>,
    )

    private fun clusterIntoPatches(
        boxes: List<IntArray>,
        pageW: Int,
        pageH: Int,
        patchSize: Int,
        pad: Int,
    ): List<InpaintPatch> {
        if (boxes.isEmpty()) return emptyList()

        val side = min(patchSize, min(pageW, pageH))
        val maxClusterSpan = (side - (2 * pad)).coerceAtLeast(64)
        val effectiveMaxBoxSize = min(MAX_CLUSTER_BOX_SIZE, maxClusterSpan)

        // Decompose any tall or wide boxes exceeding effectiveMaxBoxSize into overlapping tiles
        val inputBoxes = mutableListOf<IntArray>()
        for (box in boxes) {
            val bw = box[2] - box[0]
            val bh = box[3] - box[1]
            if (bw > MAX_CLUSTER_BOX_SIZE && bh > MAX_CLUSTER_BOX_SIZE) {
                // A box that is BOTH wider and taller than MAX_CLUSTER_BOX_SIZE is not a text line;
                // tiling it into 2D grid of 448x448 tiles would mask out and erase massive artwork regions.
                logcat(LogPriority.WARN) {
                    "[LiteRTInpaint] Skipping 2D oversized non-text box [${box[0]},${box[1]},${box[2]},${box[3]}] (${bw}x$bh)"
                }
                continue
            }
            if (bw > effectiveMaxBoxSize || bh > effectiveMaxBoxSize) {
                inputBoxes.addAll(
                    InpaintBoxGeometry.tileBounds(
                        box[0],
                        box[1],
                        box[2],
                        box[3],
                        tile = effectiveMaxBoxSize,
                        overlap = min(32, effectiveMaxBoxSize / 2),
                    ),
                )
            } else {
                inputBoxes.add(box)
            }
        }

        val patches = mutableListOf<InpaintPatch>()
        // Spatial ordering packs neighboring boxes into fewer 512x512 patches.
        val unassigned = inputBoxes.sortedWith(compareBy<IntArray>({ it[1] / 256 }, { it[0] })).toMutableList()

        while (unassigned.isNotEmpty()) {
            val seed = unassigned.removeAt(0)
            val patchBoxes = mutableListOf(seed)

            var minX = seed[0]
            var minY = seed[1]
            var maxX = seed[2]
            var maxY = seed[3]

            // Iteratively absorb all nearby boxes that fit within maxClusterSpan so they run in one pass
            var mergedAny = true
            while (mergedAny) {
                mergedAny = false
                val iter = unassigned.iterator()
                while (iter.hasNext()) {
                    val candidate = iter.next()
                    val nMinX = min(minX, candidate[0])
                    val nMinY = min(minY, candidate[1])
                    val nMaxX = max(maxX, candidate[2])
                    val nMaxY = max(maxY, candidate[3])

                    if ((nMaxX - nMinX) <= maxClusterSpan && (nMaxY - nMinY) <= maxClusterSpan) {
                        minX = nMinX
                        minY = nMinY
                        maxX = nMaxX
                        maxY = nMaxY
                        patchBoxes.add(candidate)
                        iter.remove()
                        mergedAny = true
                    }
                }
            }

            val cx = (minX + maxX) / 2
            val cy = (minY + maxY) / 2

            val left = (cx - side / 2).coerceIn(0, max(0, pageW - side))
            val top = (cy - side / 2).coerceIn(0, max(0, pageH - side))
            val right = min(pageW, left + side)
            val bottom = min(pageH, top + side)

            patches.add(InpaintPatch(Rect(left, top, right, bottom), patchBoxes))
        }

        return patches
    }

    private fun isMonochromeCrop(pixels: IntArray, count: Int): Boolean {
        if (count <= 0) return false
        val stride = max(1, count / 512)
        var totalDiff = 0L
        var samples = 0
        var i = 0
        while (i < count) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val diff = max(kotlin.math.abs(r - g), kotlin.math.abs(r - b))
            totalDiff += diff
            samples++
            i += stride
        }
        return if (samples > 0) (totalDiff.toDouble() / samples) < 3.0 else true
    }

    private fun closeRuntime() {
        releaseCompiledModel()
        runCatching { environment?.close() }
        environment = null
    }

    override fun close() {
        synchronized(initLock) {
            closeRuntime()
            isInitialized = false
        }
    }
}
