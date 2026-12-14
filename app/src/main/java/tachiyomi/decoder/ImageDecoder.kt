package tachiyomi.decoder

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import java.io.InputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Compatibility bridge between `com.github.tachiyomiorg:subsampling-scale-image-view`
 * (whose internal `Decoder` invokes `tachiyomi.decoder.ImageDecoder`) and `ca.mpreg:imagedecoder`.
 *
 * `hyoukan-master` excludes `com.github.tachiyomiorg:image-decoder` because both AARs ship
 * `libimagedecoder.so`. Providing this Kotlin shim restores tiled decoding for the legacy
 * Pager and Webtoon viewers (JPEG, PNG, WebP, AVIF, JXL, HEIF) with zero native library conflict.
 */
class ImageDecoder private constructor(
    private val delegate: ca.mpreg.imagedecoder.ImageDecoder,
    private val cropRect: Rect?,
) {
    val width: Int = cropRect?.width() ?: delegate.width
    val height: Int = cropRect?.height() ?: delegate.height

    @Volatile
    var isRecycled: Boolean = false
        private set

    fun decode(region: Rect = Rect(0, 0, width, height), sampleSize: Int = 1): Bitmap? {
        if (isRecycled) return null
        val srcRegion = if (cropRect != null) {
            Rect(
                (region.left + cropRect.left).coerceIn(0, delegate.width),
                (region.top + cropRect.top).coerceIn(0, delegate.height),
                (region.right + cropRect.left).coerceIn(0, delegate.width),
                (region.bottom + cropRect.top).coerceIn(0, delegate.height),
            )
        } else {
            Rect(
                region.left.coerceIn(0, delegate.width),
                region.top.coerceIn(0, delegate.height),
                region.right.coerceIn(0, delegate.width),
                region.bottom.coerceIn(0, delegate.height),
            )
        }
        if (srcRegion.width() <= 0 || srcRegion.height() <= 0) return null
        return runCatching {
            delegate.decodeToBitmap(srcRegion, sampleSize.coerceAtLeast(1))
        }.getOrNull()
    }

    fun recycle() {
        if (isRecycled) return
        isRecycled = true
        runCatching { delegate.close() }
    }

    companion object {
        @Suppress("UNUSED_PARAMETER")
        fun newInstance(
            stream: InputStream,
            cropBorders: Boolean = false,
            displayProfile: ByteArray? = null,
        ): ImageDecoder? {
            val delegate = runCatching {
                ca.mpreg.imagedecoder.ImageDecoder.open(stream)
            }.getOrNull() ?: return null
            if (delegate.width <= 0 || delegate.height <= 0) {
                runCatching { delegate.close() }
                return null
            }
            val cropRect = if (cropBorders) computeCropRect(delegate) else null
            return ImageDecoder(delegate, cropRect)
        }

        private fun computeCropRect(delegate: ca.mpreg.imagedecoder.ImageDecoder): Rect? {
            val w = delegate.width
            val h = delegate.height
            val maxDim = max(w, h)
            var sample = 1
            while (maxDim / (sample * 2) >= 256) {
                sample *= 2
            }
            val thumb = runCatching {
                delegate.decodeToBitmap(null, sample)
            }.getOrNull() ?: return null

            return try {
                val tw = thumb.width
                val th = thumb.height
                if (tw < 4 || th < 4) return null

                val lineBuf = IntArray(max(tw, th))
                thumb.getPixels(lineBuf, 0, tw, 0, 0, tw, 1)
                val ref = lineBuf[0]
                val refR = Color.red(ref)
                val refG = Color.green(ref)
                val refB = Color.blue(ref)
                val tolerance = 12

                fun differs(p: Int): Boolean {
                    return abs(Color.red(p) - refR) +
                        abs(Color.green(p) - refG) +
                        abs(Color.blue(p) - refB) > tolerance
                }

                fun rowHasContent(y: Int): Boolean {
                    thumb.getPixels(lineBuf, 0, tw, 0, y, tw, 1)
                    for (x in 0 until tw) {
                        if (differs(lineBuf[x])) return true
                    }
                    return false
                }

                fun colHasContent(x: Int, topRow: Int, bottomRow: Int): Boolean {
                    val count = bottomRow - topRow + 1
                    thumb.getPixels(lineBuf, 0, 1, x, topRow, 1, count)
                    for (i in 0 until count) {
                        if (differs(lineBuf[i])) return true
                    }
                    return false
                }

                var top = 0
                while (top < th && !rowHasContent(top)) top++
                var bottom = th - 1
                while (bottom > top && !rowHasContent(bottom)) bottom--
                var left = 0
                while (left < tw && !colHasContent(left, top, bottom)) left++
                var right = tw - 1
                while (right > left && !colHasContent(right, top, bottom)) right--

                if (left == 0 && top == 0 && right == tw - 1 && bottom == th - 1) return null

                val scaleX = w.toFloat() / tw
                val scaleY = h.toFloat() / th
                val rect = Rect(
                    (left * scaleX).toInt().coerceIn(0, w - 1),
                    (top * scaleY).toInt().coerceIn(0, h - 1),
                    min(w, ((right + 1) * scaleX).toInt()),
                    min(h, ((bottom + 1) * scaleY).toInt()),
                )
                if (rect.width() < w / 4 || rect.height() < h / 4) null else rect
            } finally {
                if (!thumb.isRecycled) thumb.recycle()
            }
        }
    }
}
