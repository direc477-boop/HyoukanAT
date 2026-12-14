package eu.kanade.translation.processing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import eu.kanade.translation.engines.vision.ocr.PageRecognitionEngine
import eu.kanade.translation.model.PageTranslation
import eu.kanade.translation.model.StageFingerprints
import eu.kanade.translation.model.TextRecognizerLanguage
import eu.kanade.translation.model.TextTranslatorLanguage
import eu.kanade.translation.persistence.ArtifactStage
import eu.kanade.translation.processing.memory.MemoryGovernance
import eu.kanade.translation.processing.memory.TranslationMemoryBudget
import eu.kanade.translation.processing.memory.TranslationMemoryBudget.DecodeDecision
import eu.kanade.translation.processing.memory.TranslationMemoryBudget.DecodeDecisionKind
import eu.kanade.translation.processing.planning.BatchExpectedFingerprints
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.translation.OcrModel
import java.io.InputStream
import java.security.MessageDigest

/**
 * Decodes source pages and computes their fingerprints. Memory reclaim and
 * decode logging use [MemoryGovernance]; the recognition engine is supplied
 * by [eu.kanade.translation.processing.TranslationProcessor] when needed.
 */
internal object PageDecode {

    fun decodePageBitmapAtSize(fileName: String, sampleSize: Int, streams: List<Pair<String, () -> InputStream>>): Bitmap? {
        return try {
            val entry = streams.find { it.first == fileName } ?: return null
            val bytes = entry.second().use { it.readBytes() }
            decodeBitmapWithFallback(bytes, sampleSize = sampleSize)
        } catch (_: Exception) {
            null
        }
    }

    internal fun decodeBoundsWithFallback(bytes: ByteArray): Pair<Int, Int>? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth > 0 && bounds.outHeight > 0) {
            return bounds.outWidth to bounds.outHeight
        }
        return runCatching {
            val decoder = ca.mpreg.imagedecoder.ImageDecoder.open(java.io.ByteArrayInputStream(bytes))
                ?: return@runCatching null
            try {
                if (decoder.width > 0 && decoder.height > 0) decoder.width to decoder.height else null
            } finally {
                runCatching { decoder.close() }
            }
        }.getOrNull()
    }

    internal fun decodeBitmapWithFallback(
        bytes: ByteArray,
        sampleSize: Int = 1,
        mutable: Boolean = false,
    ): Bitmap? {
        val safeSample = sampleSize.coerceAtLeast(1)
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inSampleSize = safeSample
            inMutable = mutable
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.let { return it }

        val full = runCatching {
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
        }.getOrNull() ?: return null

        if (safeSample <= 1) return full
        val targetW = (full.width / safeSample).coerceAtLeast(1)
        val targetH = (full.height / safeSample).coerceAtLeast(1)
        return try {
            Bitmap.createScaledBitmap(full, targetW, targetH, true)
        } finally {
            full.recycle()
        }
    }

    suspend fun decodePageBitmapForTranslation(
        context: Context,
        recognitionEngine: () -> PageRecognitionEngine,
        fileName: String,
        streamFn: () -> InputStream,
        onSourceBounds: (width: Int, height: Int) -> Unit = { _, _ -> },
    ): DecodedPage? = withContext(Dispatchers.IO) {
        val buffered: ByteArray = try {
            streamFn().use { it.readBytes() }
        } catch (oom: OutOfMemoryError) {
            MemoryGovernance.reclaimTranslationMemory(context, recognitionEngine, "decode bounds $fileName", trimImageCache = true)
            logcat(LogPriority.ERROR, oom) { "Out of memory reading page bytes for $fileName" }
            return@withContext null
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Failed reading page bytes for $fileName" }
            return@withContext null
        }
        val sourceFingerprint = MessageDigest.getInstance("SHA-256")
            .digest(buffered)
            .joinToString("") { byte -> "%02x".format(byte) }

        val (srcWidth, srcHeight) = try {
            decodeBoundsWithFallback(buffered)
        } catch (oom: OutOfMemoryError) {
            MemoryGovernance.reclaimTranslationMemory(context, recognitionEngine, "decode bounds $fileName", trimImageCache = true)
            logcat(LogPriority.ERROR, oom) { "Out of memory reading page bounds for $fileName" }
            return@withContext null
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Failed reading page bounds for $fileName" }
            return@withContext null
        } ?: return@withContext null
        onSourceBounds(srcWidth, srcHeight)

        var decision = TranslationMemoryBudget.chooseDecodeDecision(srcWidth, srcHeight, buffered.size.toLong())
        if (decision.kind == DecodeDecisionKind.HEAP_CONSTRAINED) {
            val before = decision
            MemoryGovernance.reclaimTranslationMemory(context, recognitionEngine, "decode preflight $fileName", trimImageCache = true)
            decision = TranslationMemoryBudget.chooseDecodeDecision(srcWidth, srcHeight, buffered.size.toLong())
            MemoryGovernance.logDecodeDecision(fileName, srcWidth, srcHeight, before, decision)
        } else {
            MemoryGovernance.logDecodeDecision(fileName, srcWidth, srcHeight, null, decision)
        }

        if (decision.kind == DecodeDecisionKind.HEAP_CONSTRAINED) {
            throw LowMemoryDecodeDeferredException(fileName, srcWidth, srcHeight, decision)
        }

        val bitmap = try {
            decodeBitmapWithFallback(buffered, sampleSize = decision.sampleSize)
        } catch (oom: OutOfMemoryError) {
            MemoryGovernance.reclaimTranslationMemory(context, recognitionEngine, "decode bitmap $fileName", trimImageCache = true)
            logcat(LogPriority.ERROR, oom) {
                "Out of memory decoding accepted bitmap for $fileName " +
                    "sample=${decision.sampleSize} reason=${decision.kind}"
            }
            throw LowMemoryDecodeDeferredException(fileName, srcWidth, srcHeight, decision)
        } ?: return@withContext null

        DecodedPage(
            bitmap = bitmap,
            sampleSize = decision.sampleSize,
            originalWidth = srcWidth,
            originalHeight = srcHeight,
            decodeDecision = decision,
            sourceBytesSize = buffered.size.toLong(),
            sourceFingerprint = sourceFingerprint,
        )
    }

    suspend fun computeSourceFingerprint(streamFn: () -> InputStream): String? = withContext(Dispatchers.IO) {
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            streamFn().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read > 0) digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { byte -> "%02x".format(byte) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Failed hashing translation source bytes" }
            null
        }
    }

    fun batchExpectedFingerprints(
        currentTranslatorSignature: Any,
        currentOcrModel: OcrModel,
        currentReadingOrder: tachiyomi.domain.translation.TranslationReadingOrder,
        currentInpaintingMode: eu.kanade.translation.engines.inpainting.InpaintingMode,
        fromLang: TextRecognizerLanguage,
        toLang: TextTranslatorLanguage,
    ): BatchExpectedFingerprints {
        val translationInput = currentTranslatorSignature.toString()
        return BatchExpectedFingerprints(
            detection = StageFingerprints.configuration(
                ArtifactStage.DETECTION,
                currentOcrModel.name,
                currentReadingOrder.name,
            ),
            ocr = StageFingerprints.configuration(
                ArtifactStage.OCR,
                currentOcrModel.name,
                fromLang.name,
            ),
            // Configuration identity only: degradation/recovery is handled by the
            // inpaintingModeUsed stamp predicate (see InpaintStampDecision), not here.
            // Folding the degraded suffix in would re-inpaint degraded pages every run.
            inpaint = StageFingerprints.configuration(
                ArtifactStage.INPAINT,
                currentInpaintingMode.name,
                PageTranslation.CURRENT_INPAINT_REVISION,
            ),
            translation = StageFingerprints.configuration(
                ArtifactStage.TRANSLATION,
                translationInput,
                fromLang.name,
                toLang.name,
            ),
            layout = StageFingerprints.configuration(
                ArtifactStage.LAYOUT,
                currentReadingOrder.name,
            ),
        )
    }
}

internal data class DecodedPage(
    val bitmap: Bitmap,
    val sampleSize: Int,
    val originalWidth: Int,
    val originalHeight: Int,
    val decodeDecision: DecodeDecision,
    val sourceBytesSize: Long,
    val sourceFingerprint: String? = null,
)

internal class LowMemoryDecodeDeferredException(
    fileName: String,
    val width: Int,
    val height: Int,
    val decision: DecodeDecision,
) : RuntimeException(
    "Low memory translating $fileName: released caches, but full-quality decode is still unsafe " +
        "(page=${width}x$height raw=${decision.rawBitmapBytes / (1024L * 1024L)}MiB " +
        "available=${decision.snapshot.availableHeapBytes / (1024L * 1024L)}MiB). Retry when memory recovers.",
)

internal class LowMemoryRecognitionDeferredException(
    val fileName: String,
    val width: Int,
    val height: Int,
    val reason: String,
) : RuntimeException(
    "Low memory translating $fileName: $reason (page=${width}x$height). Retry when memory recovers.",
)
