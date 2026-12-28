package eu.kanade.translation.engines.coloring

import android.graphics.Bitmap
import androidx.annotation.Keep
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

/** User-specified fast preprocessing seam (FFDNet replacement): full-resolution source plus target work
 *  dims in, normalized float gray plane (generator channel 0) out. Gate -> area downsample -> selective
 *  bilateral on screentone pages. Recoverable smoothing failures degrade to the plain downsample; fatal
 *  (OOM-family) errors always rethrow. */
@Keep
internal object MangaColorizationPreprocessor {

    const val STAMP_SUFFIX = "+BILATERAL_SMOOTH"
    const val STAMP_FFDNET_SUFFIX = "+FFDNET_SMOOTH"

    @Keep
    class GrayPlane(val plane: FloatArray, val score: Float, val smoothingApplied: Boolean)

    /** Full-resolution [source] aspect-true content dims [workWidth]x[workHeight] -> gray plane (FFDNet or gated bilateral). */
    fun preprocessWorkGray(
        source: Bitmap,
        workWidth: Int,
        workHeight: Int,
        useFfdnet: Boolean,
        ffdnetEngine: FfdnetDenoiserEngine?,
        logPrefix: String,
        ffdnetMaxLongSide: Int = FfdnetDenoiserEngine.MAX_DENOISE_LONG_SIDE,
    ): GrayPlane {
        if (useFfdnet) {
            return runCatching {
                val engine = checkNotNull(ffdnetEngine) {
                    "FFDNet denoising enabled but FfdnetDenoiserEngine is null"
                }
                check(engine.isAvailable()) {
                    "FFDNet denoising unavailable: ${engine.initializationError() ?: "unknown"}"
                }
                val res = ffdnetGrayPlane(source, workWidth, workHeight, engine, ffdnetMaxLongSide)
                logcat(LogPriority.INFO) {
                    "$logPrefix FFDNetSmooth native=${source.width}x${source.height} work=${workWidth}x$workHeight"
                }
                res
            }.getOrElse { failure ->
                if (failure.isFatal()) throw failure
                logcat(LogPriority.WARN, failure) {
                    "$logPrefix FFDNet stage failed; degrading to gated bilateral downsample"
                }
                grayPlane(source, workWidth, workHeight)
            }
        }
        val res = grayPlane(source, workWidth, workHeight)
        logcat(LogPriority.INFO) {
            "$logPrefix ScreentoneSmooth score=${res.score} smoothed=${res.smoothingApplied}"
        }
        return res
    }

    /** Full-resolution [source] aspect-true content dims [workWidth]x[workHeight] -> gray plane. */
    fun grayPlane(source: Bitmap, workWidth: Int, workHeight: Int): GrayPlane {
        require(workWidth > 0 && workHeight > 0) { "invalid work dimensions" }
        val pixels = IntArray(source.width * source.height)
        source.getPixels(pixels, 0, source.width, 0, 0, source.width, source.height)
        return planeFromGray(grayLFromArgb(pixels), source.width, source.height, workWidth, workHeight)
    }

    /**
     * Upstream-faithful FFDNet denoising (`max(W, H) <= ffdnetMaxLongSide` via `INTER_AREA`) followed by
     * area-resampling directly into MCV2 work dimensions (`100%` denoised plane, zero raw screentone leak).
     */
    fun ffdnetGrayPlane(
        source: Bitmap,
        workWidth: Int,
        workHeight: Int,
        ffdnetEngine: FfdnetDenoiserEngine,
        ffdnetMaxLongSide: Int = FfdnetDenoiserEngine.MAX_DENOISE_LONG_SIDE,
    ): GrayPlane {
        require(workWidth > 0 && workHeight > 0) { "invalid work dimensions" }
        val denoised = ffdnetEngine.denoiseToPlane(source, maxLongSide = ffdnetMaxLongSide)
        val denoisedWork = if (denoised.width == workWidth && denoised.height == workHeight) {
            denoised.gray
        } else {
            AreaResampler.resample(denoised.gray, denoised.width, denoised.height, workWidth, workHeight)
        }
        val plane = FloatArray(denoisedWork.size)
        for (i in denoisedWork.indices) {
            plane[i] = ((denoisedWork[i].toInt() and 0xFF) / 255f).coerceIn(0f, 1f)
        }
        return GrayPlane(plane, score = 0f, smoothingApplied = true)
    }

    /** Pure composition over an unsigned uint8 gray plane (JVM-testable numeric twin target). */
    fun planeFromGray(gray: ByteArray, width: Int, height: Int, workWidth: Int, workHeight: Int): GrayPlane {
        val score = ScreentoneGate.score(gray, width, height)
        var work = AreaResampler.resample(gray, width, height, workWidth, workHeight)
        var applied = false
        if (score >= ScreentoneGate.THRESHOLD) {
            applied = true
            work = try {
                SelectiveBilateral.apply(work, workWidth, workHeight)
            } catch (failure: Throwable) {
                if (failure.isFatal()) throw failure
                logcat(LogPriority.ERROR, failure) { "ScreentoneSmooth: bilateral failed; degraded to plain downsample" }
                applied = false
                AreaResampler.resample(gray, width, height, workWidth, workHeight)
            }
        }
        val plane = FloatArray(work.size)
        for (i in work.indices) plane[i] = (work[i].toInt() and 0xFF) / 255f
        return GrayPlane(plane, score, applied)
    }

    /** PIL convert("L") fixed point: (19595*R + 38470*G + 7471*B + 32768) >> 16, empirically exact. */
    fun grayLFromArgb(argb: IntArray): ByteArray {
        val gray = ByteArray(argb.size)
        for (i in argb.indices) {
            val pixel = argb[i]
            val red = (pixel shr 16) and 0xFF
            val green = (pixel shr 8) and 0xFF
            val blue = pixel and 0xFF
            gray[i] = ((19595 * red + 38470 * green + 7471 * blue + 32768) shr 16).toByte()
        }
        return gray
    }

    /** Packs the content gray plane into the 5-ch NCHW input: ch0 luma over paper-white pad, ch1-4 hints/zero. */
    fun grayNchwFromGrayPlane(
        gray: FloatArray,
        content: MangaColorizationLetterbox,
        targetWidth: Int,
        targetHeight: Int,
    ): FloatArray = grayNchwFromGrayPlane(gray, content, targetWidth, targetHeight, emptyList())

    fun grayNchwFromGrayPlane(
        gray: FloatArray,
        content: MangaColorizationLetterbox,
        targetWidth: Int,
        targetHeight: Int,
        hints: List<ChapterColorPaletteHints.HintPatch>,
    ): FloatArray {
        require(gray.size == content.width * content.height) { "gray plane does not match content rect" }
        val packed = FloatArray(targetWidth * targetHeight) { 1f }
        for (y in 0 until content.height) {
            val outputRow = (y + content.top) * targetWidth + content.left
            System.arraycopy(gray, y * content.width, packed, outputRow, content.width)
        }
        val planeSize = targetWidth * targetHeight
        val out = FloatArray(MCV2_CHANNELS * planeSize).also {
            System.arraycopy(packed, 0, it, 0, planeSize)
        }
        if (hints.isNotEmpty()) {
            applyHintsNchw(out, planeSize, targetWidth, targetHeight, content.left, content.top, hints)
        }
        return out
    }

    /** Packs un-letterboxed dynamic ONNX [workWidth]x[workHeight] gray plane + optional hints into [1, 5, H, W] NCHW. */
    fun packDirectNchwWithHints(
        gray: FloatArray,
        workWidth: Int,
        workHeight: Int,
        hints: List<ChapterColorPaletteHints.HintPatch> = emptyList(),
    ): FloatArray {
        val planeSize = workWidth * workHeight
        require(gray.size == planeSize) { "gray plane size mismatch" }
        val out = FloatArray(MCV2_CHANNELS * planeSize)
        System.arraycopy(gray, 0, out, 0, planeSize)
        if (hints.isNotEmpty()) {
            applyHintsNchw(out, planeSize, workWidth, workHeight, 0, 0, hints)
        }
        return out
    }

    /**
     * Packs the content gray plane + optional sparse color hints directly into native NHWC
     * `[1, targetHeight, targetWidth, 5]` (`ch0` luma over paper-white `1f` pad, `ch1..3` hint RGB, `ch4` mask).
     * Eliminates the input `TRANSPOSE` node on LiteRT NPU, GPU Delegate, and XNNPACK CPU.
     */
    fun grayNhwcFromGrayPlane(
        gray: FloatArray,
        content: MangaColorizationLetterbox,
        targetWidth: Int,
        targetHeight: Int,
        hints: List<ChapterColorPaletteHints.HintPatch> = emptyList(),
    ): FloatArray {
        require(gray.size == content.width * content.height) { "gray plane does not match content rect" }
        val totalPixels = targetWidth * targetHeight
        val out = FloatArray(totalPixels * MCV2_CHANNELS)
        for (p in 0 until totalPixels) {
            out[p * MCV2_CHANNELS] = 1f
        }
        for (y in 0 until content.height) {
            val srcRow = y * content.width
            val dstRow = (y + content.top) * targetWidth + content.left
            for (x in 0 until content.width) {
                out[(dstRow + x) * MCV2_CHANNELS] = gray[srcRow + x]
            }
        }
        for (hint in hints) {
            val r = hintChannelFromRgb01(hint.r)
            val g = hintChannelFromRgb01(hint.g)
            val b = hintChannelFromRgb01(hint.b)
            for (dy in 0 until hint.size) {
                val ty = content.top + hint.y + dy
                if (ty !in 0 until targetHeight) continue
                for (dx in 0 until hint.size) {
                    val tx = content.left + hint.x + dx
                    if (tx !in 0 until targetWidth) continue
                    val base = (ty * targetWidth + tx) * MCV2_CHANNELS
                    out[base + 1] = r
                    out[base + 2] = g
                    out[base + 3] = b
                    out[base + 4] = 1f
                }
            }
        }
        return out
    }

    private fun applyHintsNchw(
        out: FloatArray,
        planeSize: Int,
        targetWidth: Int,
        targetHeight: Int,
        offsetX: Int,
        offsetY: Int,
        hints: List<ChapterColorPaletteHints.HintPatch>,
    ) {
        val ch1 = planeSize
        val ch2 = planeSize * 2
        val ch3 = planeSize * 3
        val ch4 = planeSize * 4
        for (hint in hints) {
            val r = hintChannelFromRgb01(hint.r)
            val g = hintChannelFromRgb01(hint.g)
            val b = hintChannelFromRgb01(hint.b)
            for (dy in 0 until hint.size) {
                val ty = offsetY + hint.y + dy
                if (ty !in 0 until targetHeight) continue
                val row = ty * targetWidth
                for (dx in 0 until hint.size) {
                    val tx = offsetX + hint.x + dx
                    if (tx !in 0 until targetWidth) continue
                    val idx = row + tx
                    out[ch1 + idx] = r
                    out[ch2 + idx] = g
                    out[ch3 + idx] = b
                    out[ch4 + idx] = 1f
                }
            }
        }
    }

    /** Maps RGB `[0, 1]` hint color to MCV2's signed conditioning domain `[-1, 1]` (`(c - 0.5) / 0.5`). */
    internal fun hintChannelFromRgb01(channel: Float): Float =
        channel.coerceIn(0f, 1f) * 2f - 1f

    private const val MCV2_CHANNELS = 5
}
