package eu.kanade.translation.engines.coloring

import android.graphics.Bitmap
import androidx.annotation.Keep
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.translation.ColorizationQualityPreset
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Two-stage coarse-to-fine Ultra HD colorization refiner for fixed `512x768` LiteRT MCV2 engines:
 * 1. Runs **one** page-level FFDNet pass (`maxLongSide = 1320`) so coarse screentones dissolve cleanly
 *    without paying 4x redundant denoiser passes.
 * 2. Runs **Stage 1 (Global Semantic Pass)** over the full page (`512x768`) to establish a globally
 *    coherent character and background color palette.
 * 3. Splits the page into **`2x2` gutter-snapped portrait sub-panels** (`~3x` chroma pixel density),
 *    conditions each sub-panel with **eroded Stage-1 interior color hints (`ch1..ch3` in `[-1, 1]`, `ch4 = 1`)**,
 *    stitches the 4 refined work planes with an exact partition-of-unity 2D raised-cosine blend, and
 *    applies **ink-guided coarse-to-fine palette transfer** (`T + w_open * GuidedSmooth(G - T)`) so
 *    large regions keep 100% of Stage 1's global palette & clean gutters while fine edges, small faces,
 *    eyes, and mini-panels retain Stage 2's ~3x high-resolution precision.
 */
@Keep
internal object MangaColorizationUltraRefiner {

    const val STAMP_ULTRA_SUFFIX = "+ULTRA_2X2"
    const val MIN_ULTRA_SOURCE_DIM = 640
    const val ULTRA_DENOISE_MAX_LONG_SIDE = FfdnetDenoiserEngine.MAX_DENOISE_LONG_SIDE
    const val FAST_DENOISE_MAX_LONG_SIDE = 768
    private const val STITCH_SCALE_FACTOR = 1.75f
    private const val DEFAULT_OVERLAP_FRAC = 0.18f
    private const val GUTTER_SEARCH_MIN = 0.36f
    private const val GUTTER_SEARCH_MAX = 0.64f
    private const val GUTTER_WHITE_MIN = 240
    private const val GUTTER_DARK_MAX = 24
    private const val GUTTER_MIN_UNIFORM_RATIO = 0.92f
    private const val MAX_GLOBAL_RGB_SPREAD = 0.085f
    private const val GUIDED_FUSION_RADIUS = 12
    private const val HINT_BLOCK_SIZE = 6
    private const val MCV2_CHANNELS = 5

    internal data class QuadrantTile(
        val index: Int,
        val isRight: Boolean,
        val isBottom: Boolean,
        val normLeft: Float,
        val normTop: Float,
        val normRight: Float,
        val normBottom: Float,
        val pxLeft: Int,
        val pxTop: Int,
        val pxRight: Int,
        val pxBottom: Int,
    ) {
        val pxWidth: Int get() = pxRight - pxLeft
        val pxHeight: Int get() = pxBottom - pxTop
    }

    internal data class QuadrantLayout(
        val stitchedWidth: Int,
        val stitchedHeight: Int,
        val xRightStart: Int,
        val xLeftEnd: Int,
        val yBottomStart: Int,
        val yTopEnd: Int,
        val splitXNorm: Float,
        val splitYNorm: Float,
        val tiles: List<QuadrantTile>,
    )

    private class PreparedBaseGray(
        val gray: ByteArray,
        val width: Int,
        val height: Int,
        val needsBilateralPerCrop: Boolean,
    )

    internal class GlobalHintMap(
        val width: Int,
        val height: Int,
        val stable: BooleanArray,
        val meanRgb: FloatArray,
    )

    fun shouldUseUltraRefinement(
        sourceWidth: Int,
        sourceHeight: Int,
        preset: ColorizationQualityPreset,
    ): Boolean =
        preset == ColorizationQualityPreset.ULTRA &&
            sourceWidth >= MIN_ULTRA_SOURCE_DIM &&
            sourceHeight >= MIN_ULTRA_SOURCE_DIM

    /**
     * Executes the 2-stage Ultra HD pipeline and returns the stitched high-resolution `coloredWork` bitmap
     * ready for [MangaColorizationImageProcessing.combineColoredWithSource].
     */
    fun colorizeStitchedWorkBitmap(
        source: Bitmap,
        targetWidth: Int,
        targetHeight: Int,
        useFfdnet: Boolean,
        ffdnetEngine: FfdnetDenoiserEngine?,
        logPrefix: String,
        runModelNhwc: (FloatArray) -> FloatArray,
    ): Bitmap {
        val srcW = source.width
        val srcH = source.height
        val base = prepareBaseGray(source, useFfdnet, ffdnetEngine, logPrefix)

        // Stage 1: Global semantic full-page pass
        val globalLetterbox = MangaColorizationLetterbox.fit(srcW, srcH, targetWidth, targetHeight)
        val globalGray = extractSubPlaneFloat(
            baseGray = base.gray,
            baseW = base.width,
            baseH = base.height,
            applyBilateral = base.needsBilateralPerCrop,
            normLeft = 0f,
            normTop = 0f,
            normRight = 1f,
            normBottom = 1f,
            dstW = globalLetterbox.width,
            dstH = globalLetterbox.height,
        )
        val globalInput = MangaColorizationPreprocessor.grayNhwcFromGrayPlane(
            gray = globalGray,
            content = globalLetterbox,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
        )
        val globalRawOut = runModelNhwc(globalInput)
        check(globalRawOut.size == targetWidth * targetHeight * 3) {
            "$logPrefix Ultra Stage-1 output size ${globalRawOut.size} != ${targetWidth * targetHeight * 3}"
        }
        val globalRgb01 = MangaColorizationImageProcessing.cropRgb01Letterbox(
            globalRawOut,
            globalLetterbox,
            targetWidth,
            targetHeight,
        )
        // Stage 2: Gutter-snapped 2x2 portrait sub-panels + Domain-Transform Geodesic palette transfer
        val (splitXNorm, splitYNorm) = detectGutterSplits(base.gray, base.width, base.height)
        val stitchedW = min(srcW, (globalLetterbox.width * STITCH_SCALE_FACTOR).roundToInt())
            .coerceAtLeast(globalLetterbox.width)
        val stitchedH = min(srcH, (globalLetterbox.height * STITCH_SCALE_FACTOR).roundToInt())
            .coerceAtLeast(globalLetterbox.height)
        val layout = computeQuadrantLayout(stitchedW, stitchedH, splitXNorm, splitYNorm)

        val tileRgbs = Array(4) { FloatArray(0) }
        val tileWorkWidths = IntArray(4)
        val tileWorkHeights = IntArray(4)

        for (tile in layout.tiles) {
            val tileSrcW = ((tile.normRight - tile.normLeft) * srcW).roundToInt().coerceAtLeast(64)
            val tileSrcH = ((tile.normBottom - tile.normTop) * srcH).roundToInt().coerceAtLeast(64)
            val tileLetterbox = MangaColorizationLetterbox.fit(tileSrcW, tileSrcH, targetWidth, targetHeight)
            val tileGray = extractSubPlaneFloat(
                baseGray = base.gray,
                baseW = base.width,
                baseH = base.height,
                applyBilateral = base.needsBilateralPerCrop,
                normLeft = tile.normLeft,
                normTop = tile.normTop,
                normRight = tile.normRight,
                normBottom = tile.normBottom,
                dstW = tileLetterbox.width,
                dstH = tileLetterbox.height,
            )
            val tileInput = MangaColorizationPreprocessor.grayNhwcFromGrayPlane(
                gray = tileGray,
                content = tileLetterbox,
                targetWidth = targetWidth,
                targetHeight = targetHeight,
            )

            val tileRawOut = runModelNhwc(tileInput)
            check(tileRawOut.size == targetWidth * targetHeight * 3) {
                "$logPrefix Ultra Stage-2 tile ${tile.index} output size ${tileRawOut.size}"
            }
            tileRgbs[tile.index] = MangaColorizationImageProcessing.cropRgb01Letterbox(
                tileRawOut,
                tileLetterbox,
                targetWidth,
                targetHeight,
            )
            tileWorkWidths[tile.index] = tileLetterbox.width
            tileWorkHeights[tile.index] = tileLetterbox.height
        }

        val stitchedTiledRgb = stitchQuadrantsRgb01(layout, tileRgbs, tileWorkWidths, tileWorkHeights)
        val stitchedGray = extractSubPlaneFloat(
            baseGray = base.gray,
            baseW = base.width,
            baseH = base.height,
            applyBilateral = false,
            normLeft = 0f,
            normTop = 0f,
            normRight = 1f,
            normBottom = 1f,
            dstW = stitchedW,
            dstH = stitchedH,
        )
        val fusedRgb01 = fuseGlobalPaletteWithTiledDetail(
            globalRgb01 = globalRgb01,
            globalW = globalLetterbox.width,
            globalH = globalLetterbox.height,
            tiledRgb01 = stitchedTiledRgb,
            stitchedGray = stitchedGray,
            stitchedW = stitchedW,
            stitchedH = stitchedH,
        )
        logcat(LogPriority.INFO) {
            "$logPrefix Ultra2x2 stitched=${stitchedW}x$stitchedH " +
                "(global=${globalLetterbox.width}x${globalLetterbox.height} " +
                "splits=${"%.2f".format(splitXNorm)},${"%.2f".format(splitYNorm)})"
        }
        return MangaColorizationImageProcessing.interleavedRgb01ToBitmap(fusedRgb01, stitchedW, stitchedH)
    }

    private fun prepareBaseGray(
        source: Bitmap,
        useFfdnet: Boolean,
        ffdnetEngine: FfdnetDenoiserEngine?,
        logPrefix: String,
    ): PreparedBaseGray {
        if (useFfdnet) {
            val denoised = runCatching {
                val engine = checkNotNull(ffdnetEngine) { "FFDNet enabled but engine is null" }
                check(engine.isAvailable()) {
                    "FFDNet unavailable: ${engine.initializationError() ?: "unknown"}"
                }
                engine.denoiseToPlane(source, maxLongSide = ULTRA_DENOISE_MAX_LONG_SIDE)
            }.getOrElse { failure ->
                if (failure.isFatal()) throw failure
                logcat(LogPriority.WARN, failure) {
                    "$logPrefix Ultra FFDNet pass failed; falling back to gated bilateral crops"
                }
                null
            }
            if (denoised != null) {
                return PreparedBaseGray(
                    gray = denoised.gray,
                    width = denoised.width,
                    height = denoised.height,
                    needsBilateralPerCrop = false,
                )
            }
        }
        val pixels = IntArray(source.width * source.height)
        source.getPixels(pixels, 0, source.width, 0, 0, source.width, source.height)
        return PreparedBaseGray(
            gray = MangaColorizationPreprocessor.grayLFromArgb(pixels),
            width = source.width,
            height = source.height,
            needsBilateralPerCrop = true,
        )
    }

    /** Precomputes 5x5 Stage-1 RGB plateau stability and 3x3 mean RGB once per page. */
    internal fun buildGlobalHintMap(
        globalRgb01: FloatArray,
        globalW: Int,
        globalH: Int,
    ): GlobalHintMap {
        val count = globalW * globalH
        val stable = BooleanArray(count)
        val meanRgb = FloatArray(count * 3)
        if (globalW < 6 || globalH < 6 || globalRgb01.size != count * 3) {
            return GlobalHintMap(globalW, globalH, stable, meanRgb)
        }
        for (y in 2 until (globalH - 2)) {
            for (x in 2 until (globalW - 2)) {
                var minR = 1f
                var maxR = 0f
                var minG = 1f
                var maxG = 0f
                var minB = 1f
                var maxB = 0f
                var sumR = 0f
                var sumG = 0f
                var sumB = 0f
                for (dy in -2..2) {
                    val row = (y + dy) * globalW
                    for (dx in -2..2) {
                        val off = (row + x + dx) * 3
                        val r = globalRgb01[off]
                        val g = globalRgb01[off + 1]
                        val b = globalRgb01[off + 2]
                        if (r < minR) minR = r
                        if (r > maxR) maxR = r
                        if (g < minG) minG = g
                        if (g > maxG) maxG = g
                        if (b < minB) minB = b
                        if (b > maxB) maxB = b
                        if (dx in -1..1 && dy in -1..1) {
                            sumR += r
                            sumG += g
                            sumB += b
                        }
                    }
                }
                val spread = maxOf(maxR - minR, maxOf(maxG - minG, maxB - minB))
                val idx = y * globalW + x
                if (spread <= MAX_GLOBAL_RGB_SPREAD) {
                    stable[idx] = true
                    meanRgb[idx * 3] = (sumR / 9f).coerceIn(0f, 1f)
                    meanRgb[idx * 3 + 1] = (sumG / 9f).coerceIn(0f, 1f)
                    meanRgb[idx * 3 + 2] = (sumB / 9f).coerceIn(0f, 1f)
                }
            }
        }
        return GlobalHintMap(globalW, globalH, stable, meanRgb)
    }

    /**
     * Packs high-resolution [tileGray] into native NHWC `[1, targetHeight, targetWidth, 5]` along with
     * an eroded Stage-1 interior color hint mask (`ch1..3` in `[-1, 1]`, `ch4 = 1`) that leaves a
     * `>= 3 px` unmasked zone around every ink contour and small feature for crisp high-res boundary solving.
     */
    internal fun packTileNhwcWithInteriorHints(
        tileGray: FloatArray,
        content: MangaColorizationLetterbox,
        targetWidth: Int,
        targetHeight: Int,
        tile: QuadrantTile,
        hintMap: GlobalHintMap,
    ): Pair<FloatArray, Int> {
        val w = content.width
        val h = content.height
        require(tileGray.size == w * h) { "tileGray size mismatch" }
        val totalPixels = targetWidth * targetHeight
        val out = FloatArray(totalPixels * MCV2_CHANNELS)
        for (p in 0 until totalPixels) {
            out[p * MCV2_CHANNELS] = 1f
        }

        for (y in 0 until h) {
            val srcRow = y * w
            val dstRow = (y + content.top) * targetWidth + content.left
            for (x in 0 until w) {
                out[(dstRow + x) * MCV2_CHANNELS] = tileGray[srcRow + x]
            }
        }

        if (w < 12 || h < 12 || hintMap.width < 6 || hintMap.height < 6) return out to 0

        val tileNormW = (tile.normRight - tile.normLeft).coerceAtLeast(1e-4f)
        val tileNormH = (tile.normBottom - tile.normTop).coerceAtLeast(1e-4f)
        var maskedCount = 0

        // Fill clean 6x6 contiguous interior blocks so residual screentone micro-ripples never create
        // per-pixel 1/0 mask speckles, while keeping a >=4px unmasked collar around every ink outline.
        var by0 = 4
        while (by0 + HINT_BLOCK_SIZE <= h - 4) {
            val cy = by0 + HINT_BLOCK_SIZE / 2
            val pageNormY = tile.normTop + ((cy + 0.5f) / h.toFloat()) * tileNormH
            val gy = (pageNormY * hintMap.height).toInt().coerceIn(2, hintMap.height - 3)

            var bx0 = 4
            while (bx0 + HINT_BLOCK_SIZE <= w - 4) {
                val cx = bx0 + HINT_BLOCK_SIZE / 2
                val cg = tileGray[cy * w + cx]
                if (cg >= 0.18f) {
                    val pageNormX = tile.normLeft + ((cx + 0.5f) / w.toFloat()) * tileNormW
                    val gx = (pageNormX * hintMap.width).toInt().coerceIn(2, hintMap.width - 3)
                    val gIdx = gy * hintMap.width + gx
                    if (hintMap.stable[gIdx]) {
                        var minG = cg
                        var maxG = cg
                        for (sy in -4..4 step 4) {
                            val rOff = (cy + sy) * w
                            for (sx in -4..4 step 4) {
                                val v = tileGray[rOff + cx + sx]
                                if (v < minG) minG = v
                                if (v > maxG) maxG = v
                            }
                        }
                        val clearOfInk = !(cg >= 0.40f && minG < 0.28f) && (maxG - minG <= 0.15f)
                        if (clearOfInk) {
                            var r = hintMap.meanRgb[gIdx * 3]
                            var g = hintMap.meanRgb[gIdx * 3 + 1]
                            var b = hintMap.meanRgb[gIdx * 3 + 2]
                            val sat = maxOf(r, maxOf(g, b)) - minOf(r, minOf(g, b))
                            if (cg >= 0.970f && sat < 0.10f) {
                                r = 1f
                                g = 1f
                                b = 1f
                            }
                            val hr = MangaColorizationPreprocessor.hintChannelFromRgb01(r)
                            val hg = MangaColorizationPreprocessor.hintChannelFromRgb01(g)
                            val hb = MangaColorizationPreprocessor.hintChannelFromRgb01(b)
                            for (dy in 0 until HINT_BLOCK_SIZE) {
                                val dstRow = (by0 + dy + content.top) * targetWidth + content.left + bx0
                                for (dx in 0 until HINT_BLOCK_SIZE) {
                                    val base = (dstRow + dx) * MCV2_CHANNELS
                                    out[base + 1] = hr
                                    out[base + 2] = hg
                                    out[base + 3] = hb
                                    out[base + 4] = 1f
                                }
                            }
                            maskedCount += HINT_BLOCK_SIZE * HINT_BLOCK_SIZE
                        }
                    }
                }
                bx0 += HINT_BLOCK_SIZE
            }
            by0 += HINT_BLOCK_SIZE
        }
        return out to maskedCount
    }

    /**
     * Ink-guided coarse-to-fine palette transfer (`F = clamp(T + w_open * GuidedSmooth(G - T), 0, 1)`):
     * - Smooths the low-frequency residual `(G - T)` along geodesic horizontal/vertical passes that stop
     *   dead at dark ink contours and sharp tonal edges, preventing cross-contour halos or border dips.
     * - Attenuates `w_open` inside tiny enclosed `< 8x8` pockets (distant characters, eye irises, buttons)
     *   so Stage 2's high-resolution tiny-feature colors are never washed out by Stage 1's low-res blur.
     */
    internal fun fuseGlobalPaletteWithTiledDetail(
        globalRgb01: FloatArray,
        globalW: Int,
        globalH: Int,
        tiledRgb01: FloatArray,
        stitchedGray: FloatArray,
        stitchedW: Int,
        stitchedH: Int,
        radius: Int = GUIDED_FUSION_RADIUS,
    ): FloatArray {
        val count = stitchedW * stitchedH
        require(tiledRgb01.size == count * 3 && stitchedGray.size == count) { "stitched buffer size mismatch" }
        val globalUp = upsampleRgbBilinear(globalRgb01, globalW, globalH, stitchedW, stitchedH)

        // Residual delta = (G - T) weighted by 2px ink-wall clearance so Stage-1's 1-2px low-res
        // edge blur never seeds the residual; geodesic passes carry clean interior (G - T) outward to 1px of ink.
        val cur = FloatArray(count * 4)
        for (y in 0 until stitchedH) {
            val ym1 = (y - 1).coerceAtLeast(0)
            val yp1 = (y + 1).coerceAtMost(stitchedH - 1)
            val ym2 = (y - 2).coerceAtLeast(0)
            val yp2 = (y + 2).coerceAtMost(stitchedH - 1)
            for (x in 0 until stitchedW) {
                val p = y * stitchedW + x
                val g = stitchedGray[p]
                val nonInk = smoothstep(0.18f, 0.36f, g)
                val xm1 = (x - 1).coerceAtLeast(0)
                val xp1 = (x + 1).coerceAtMost(stitchedW - 1)
                val xm2 = (x - 2).coerceAtLeast(0)
                val xp2 = (x + 2).coerceAtMost(stitchedW - 1)
                val minNear = minOf(
                    minOf(
                        minOf(stitchedGray[y * stitchedW + xm1], stitchedGray[y * stitchedW + xp1]),
                        minOf(stitchedGray[ym1 * stitchedW + x], stitchedGray[yp1 * stitchedW + x]),
                    ),
                    minOf(
                        minOf(stitchedGray[y * stitchedW + xm2], stitchedGray[y * stitchedW + xp2]),
                        minOf(stitchedGray[ym2 * stitchedW + x], stitchedGray[yp2 * stitchedW + x]),
                    ),
                )
                val clear = 1f - nonInk + nonInk * smoothstep(0.18f, 0.40f, minNear)
                val srcW = nonInk * (0.03f + 0.97f * clear)
                val off3 = p * 3
                val off4 = p * 4
                cur[off4] = (globalUp[off3] - tiledRgb01[off3]) * srcW
                cur[off4 + 1] = (globalUp[off3 + 1] - tiledRgb01[off3 + 1]) * srcW
                cur[off4 + 2] = (globalUp[off3 + 2] - tiledRgb01[off3 + 2]) * srcW
                cur[off4 + 3] = srcW
            }
        }
        val spanH = FloatArray(count)
        val spanV = FloatArray(count)
        // O(1)-per-pixel Domain-Transform Recursive Geodesic filter (2 H+V iterations, <30 ms on mobile CPU)
        domainTransformGeodesicH(cur, stitchedGray, stitchedW, stitchedH, alphaBase = 0.87f, spanOut = spanH)
        domainTransformGeodesicV(cur, stitchedGray, stitchedW, stitchedH, alphaBase = 0.87f, spanOut = spanV)
        domainTransformGeodesicH(cur, stitchedGray, stitchedW, stitchedH, alphaBase = 0.78f, spanOut = null)
        domainTransformGeodesicV(cur, stitchedGray, stitchedW, stitchedH, alphaBase = 0.78f, spanOut = null)

        val out = FloatArray(count * 3)
        for (p in 0 until count) {
            val off3 = p * 3
            val off4 = p * 4
            val wDenom = cur[off4 + 3]
            // Effective 2D geodesic pocket diameter in work pixels: large objects >6 px, tiny <5x5 features <3.5 px
            val minSpanPx = minOf(spanH[p], spanV[p])
            val wOpen = smoothstep(3.0f, 6.5f, minSpanPx)
            val scale = if (wDenom > 1e-4f) wOpen / wDenom else 0f

            val g = stitchedGray[p]
            val gR = globalUp[off3]
            val gG = globalUp[off3 + 1]
            val gB = globalUp[off3 + 2]
            val gSat = maxOf(gR, maxOf(gG, gB)) - minOf(gR, minOf(gG, gB))
            if (g >= 0.975f && gSat < 0.08f) {
                out[off3] = gR.coerceIn(0f, 1f)
                out[off3 + 1] = gG.coerceIn(0f, 1f)
                out[off3 + 2] = gB.coerceIn(0f, 1f)
            } else {
                out[off3] = (tiledRgb01[off3] + cur[off4] * scale).coerceIn(0f, 1f)
                out[off3 + 1] = (tiledRgb01[off3 + 1] + cur[off4 + 1] * scale).coerceIn(0f, 1f)
                out[off3 + 2] = (tiledRgb01[off3 + 2] + cur[off4 + 2] * scale).coerceIn(0f, 1f)
            }
        }
        return out
    }

    private fun edgeCoupling(gPrev: Float, gCur: Float, alphaBase: Float): Float {
        val minG = minOf(gPrev, gCur)
        val maxG = maxOf(gPrev, gCur)
        val bright = smoothstep(0.24f, 0.44f, maxG)
        val inkPass = 1f - bright + bright * smoothstep(0.18f, 0.40f, minG)
        val diff = gCur - gPrev
        val d2 = diff * diff * 26f
        if (d2 >= 4f) return 0f
        val half = 1f + 0.5f * d2 + 0.125f * d2 * d2
        return alphaBase * inkPass / (half * half)
    }

    private fun domainTransformGeodesicH(
        buf: FloatArray,
        gray: FloatArray,
        width: Int,
        height: Int,
        alphaBase: Float,
        spanOut: FloatArray?,
    ) {
        val spanL = if (spanOut != null) FloatArray(width) else null
        for (y in 0 until height) {
            val row = y * width
            spanL?.set(0, 1f)
            for (x in 1 until width) {
                val p = row + x
                val a = edgeCoupling(gray[p - 1], gray[p], alphaBase)
                val invA = 1f - a
                val c = p * 4
                val prev = (p - 1) * 4
                buf[c] = buf[c] * invA + buf[prev] * a
                buf[c + 1] = buf[c + 1] * invA + buf[prev + 1] * a
                buf[c + 2] = buf[c + 2] * invA + buf[prev + 2] * a
                buf[c + 3] = buf[c + 3] * invA + buf[prev + 3] * a
                if (spanL != null) spanL[x] = 1f + a * spanL[x - 1]
            }
            var sR = 1f
            if (spanOut != null && spanL != null) {
                spanOut[row + width - 1] = spanL[width - 1]
            }
            for (x in (width - 2) downTo 0) {
                val p = row + x
                val a = edgeCoupling(gray[p + 1], gray[p], alphaBase)
                val invA = 1f - a
                val c = p * 4
                val next = (p + 1) * 4
                buf[c] = buf[c] * invA + buf[next] * a
                buf[c + 1] = buf[c + 1] * invA + buf[next + 1] * a
                buf[c + 2] = buf[c + 2] * invA + buf[next + 2] * a
                buf[c + 3] = buf[c + 3] * invA + buf[next + 3] * a
                if (spanOut != null && spanL != null) {
                    sR = 1f + a * sR
                    spanOut[p] = spanL[x] + sR - 1f
                }
            }
        }
    }

    private fun domainTransformGeodesicV(
        buf: FloatArray,
        gray: FloatArray,
        width: Int,
        height: Int,
        alphaBase: Float,
        spanOut: FloatArray?,
    ) {
        val spanU = if (spanOut != null) FloatArray(width * height) else null
        if (spanU != null) {
            for (x in 0 until width) spanU[x] = 1f
        }
        for (y in 1 until height) {
            val row = y * width
            val prevRow = (y - 1) * width
            for (x in 0 until width) {
                val p = row + x
                val pPrev = prevRow + x
                val a = edgeCoupling(gray[pPrev], gray[p], alphaBase)
                val invA = 1f - a
                val c = p * 4
                val prev = pPrev * 4
                buf[c] = buf[c] * invA + buf[prev] * a
                buf[c + 1] = buf[c + 1] * invA + buf[prev + 1] * a
                buf[c + 2] = buf[c + 2] * invA + buf[prev + 2] * a
                buf[c + 3] = buf[c + 3] * invA + buf[prev + 3] * a
                if (spanU != null) spanU[p] = 1f + a * spanU[pPrev]
            }
        }
        val spanD = if (spanOut != null) FloatArray(width) { 1f } else null
        if (spanOut != null && spanU != null) {
            val lastRow = (height - 1) * width
            for (x in 0 until width) spanOut[lastRow + x] = spanU[lastRow + x]
        }
        for (y in (height - 2) downTo 0) {
            val row = y * width
            val nextRow = (y + 1) * width
            for (x in 0 until width) {
                val p = row + x
                val pNext = nextRow + x
                val a = edgeCoupling(gray[pNext], gray[p], alphaBase)
                val invA = 1f - a
                val c = p * 4
                val next = pNext * 4
                buf[c] = buf[c] * invA + buf[next] * a
                buf[c + 1] = buf[c + 1] * invA + buf[next + 1] * a
                buf[c + 2] = buf[c + 2] * invA + buf[next + 2] * a
                buf[c + 3] = buf[c + 3] * invA + buf[next + 3] * a
                if (spanOut != null && spanU != null && spanD != null) {
                    val d = 1f + a * spanD[x]
                    spanD[x] = d
                    spanOut[p] = spanU[p] + d - 1f
                }
            }
        }
    }

    private fun upsampleRgbBilinear(
        srcRgb: FloatArray,
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
    ): FloatArray {
        if (srcW == dstW && srcH == dstH) return srcRgb.copyOf()
        val out = FloatArray(dstW * dstH * 3)
        for (dy in 0 until dstH) {
            val fy = (((dy + 0.5f) / dstH) * srcH - 0.5f).coerceIn(0f, (srcH - 1).toFloat())
            val y0 = fy.toInt().coerceIn(0, srcH - 1)
            val y1 = (y0 + 1).coerceAtMost(srcH - 1)
            val wy = fy - y0
            val dstRow = dy * dstW
            for (dx in 0 until dstW) {
                val fx = (((dx + 0.5f) / dstW) * srcW - 0.5f).coerceIn(0f, (srcW - 1).toFloat())
                val x0 = fx.toInt().coerceIn(0, srcW - 1)
                val x1 = (x0 + 1).coerceAtMost(srcW - 1)
                val wx = fx - x0
                val i00 = (y0 * srcW + x0) * 3
                val i10 = (y0 * srcW + x1) * 3
                val i01 = (y1 * srcW + x0) * 3
                val i11 = (y1 * srcW + x1) * 3
                val w00 = (1f - wx) * (1f - wy)
                val w10 = wx * (1f - wy)
                val w01 = (1f - wx) * wy
                val w11 = wx * wy
                val dOff = (dstRow + dx) * 3
                out[dOff] = srcRgb[i00] * w00 + srcRgb[i10] * w10 + srcRgb[i01] * w01 + srcRgb[i11] * w11
                out[dOff + 1] = srcRgb[i00 + 1] * w00 + srcRgb[i10 + 1] * w10 + srcRgb[i01 + 1] * w01 + srcRgb[i11 + 1] * w11
                out[dOff + 2] = srcRgb[i00 + 2] * w00 + srcRgb[i10 + 2] * w10 + srcRgb[i01 + 2] * w01 + srcRgb[i11 + 2] * w11
            }
        }
        return out
    }

    private fun smoothstep(edgeLow: Float, edgeHigh: Float, value: Float): Float {
        val t = ((value - edgeLow) / abs(edgeHigh - edgeLow)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Detects clean horizontal and vertical panel-gutter midlines in `[0.36, 0.64]`, or `(0.50f, 0.50f)`. */
    internal fun detectGutterSplits(gray: ByteArray, width: Int, height: Int): Pair<Float, Float> {
        if (width < 64 || height < 64 || gray.size != width * height) return 0.50f to 0.50f

        val xMargin = (width * 5) / 100
        val xSpan = (width - 2 * xMargin).coerceAtLeast(1)
        val yMin = ((height * GUTTER_SEARCH_MIN).toInt()).coerceIn(2, height - 3)
        val yMax = ((height * GUTTER_SEARCH_MAX).toInt()).coerceIn(yMin, height - 3)
        var bestY = -1
        var bestYScore = -1f
        val midY = height * 0.50f
        for (y in yMin..yMax) {
            var whiteCount = 0
            var darkCount = 0
            for (dy in -1..1) {
                val rowOff = (y + dy) * width
                for (x in xMargin until (width - xMargin)) {
                    val v = gray[rowOff + x].toInt() and 0xFF
                    if (v >= GUTTER_WHITE_MIN) whiteCount++
                    if (v <= GUTTER_DARK_MAX) darkCount++
                }
            }
            val total = (3 * xSpan).toFloat()
            val ratio = maxOf(whiteCount / total, darkCount / total)
            if (ratio >= GUTTER_MIN_UNIFORM_RATIO) {
                val centerProximity = 1f - abs(y - midY) / height.toFloat()
                val score = ratio + centerProximity * 0.05f
                if (score > bestYScore) {
                    bestYScore = score
                    bestY = y
                }
            }
        }

        val yMargin = (height * 5) / 100
        val ySpan = (height - 2 * yMargin).coerceAtLeast(1)
        val xMin = ((width * GUTTER_SEARCH_MIN).toInt()).coerceIn(2, width - 3)
        val xMax = ((width * GUTTER_SEARCH_MAX).toInt()).coerceIn(xMin, width - 3)
        var bestX = -1
        var bestXScore = -1f
        val midX = width * 0.50f
        for (x in xMin..xMax) {
            var whiteCount = 0
            var darkCount = 0
            for (y in yMargin until (height - yMargin)) {
                val rowOff = y * width
                for (dx in -1..1) {
                    val v = gray[rowOff + x + dx].toInt() and 0xFF
                    if (v >= GUTTER_WHITE_MIN) whiteCount++
                    if (v <= GUTTER_DARK_MAX) darkCount++
                }
            }
            val total = (3 * ySpan).toFloat()
            val ratio = maxOf(whiteCount / total, darkCount / total)
            if (ratio >= GUTTER_MIN_UNIFORM_RATIO) {
                val centerProximity = 1f - abs(x - midX) / width.toFloat()
                val score = ratio + centerProximity * 0.05f
                if (score > bestXScore) {
                    bestXScore = score
                    bestX = x
                }
            }
        }

        val splitX = if (bestX >= 0) ((bestX + 0.5f) / width).coerceIn(GUTTER_SEARCH_MIN, GUTTER_SEARCH_MAX) else 0.50f
        val splitY = if (bestY >= 0) ((bestY + 0.5f) / height).coerceIn(GUTTER_SEARCH_MIN, GUTTER_SEARCH_MAX) else 0.50f
        return splitX to splitY
    }

    /** Builds 4 overlapping portrait tiles covering `[0..stitchedWidth) x [0..stitchedHeight)`. */
    internal fun computeQuadrantLayout(
        stitchedWidth: Int,
        stitchedHeight: Int,
        splitXNorm: Float = 0.50f,
        splitYNorm: Float = 0.50f,
        overlapFrac: Float = DEFAULT_OVERLAP_FRAC,
    ): QuadrantLayout {
        require(stitchedWidth >= 16 && stitchedHeight >= 16) { "stitched dimensions too small" }
        val sx = splitXNorm.coerceIn(GUTTER_SEARCH_MIN, GUTTER_SEARCH_MAX)
        val sy = splitYNorm.coerceIn(GUTTER_SEARCH_MIN, GUTTER_SEARCH_MAX)
        val halfOv = (overlapFrac * 0.5f).coerceIn(0.05f, 0.16f)

        val xLeftEnd = ((sx + halfOv) * stitchedWidth).roundToInt().coerceIn(4, stitchedWidth - 2)
        val xRightStart = ((sx - halfOv) * stitchedWidth).roundToInt().coerceIn(2, xLeftEnd - 2)
        val yTopEnd = ((sy + halfOv) * stitchedHeight).roundToInt().coerceIn(4, stitchedHeight - 2)
        val yBottomStart = ((sy - halfOv) * stitchedHeight).roundToInt().coerceIn(2, yTopEnd - 2)

        val wF = stitchedWidth.toFloat()
        val hF = stitchedHeight.toFloat()
        val tiles = listOf(
            QuadrantTile(
                index = 0,
                isRight = false,
                isBottom = false,
                normLeft = 0f,
                normTop = 0f,
                normRight = xLeftEnd / wF,
                normBottom = yTopEnd / hF,
                pxLeft = 0,
                pxTop = 0,
                pxRight = xLeftEnd,
                pxBottom = yTopEnd,
            ),
            QuadrantTile(
                index = 1,
                isRight = true,
                isBottom = false,
                normLeft = xRightStart / wF,
                normTop = 0f,
                normRight = 1f,
                normBottom = yTopEnd / hF,
                pxLeft = xRightStart,
                pxTop = 0,
                pxRight = stitchedWidth,
                pxBottom = yTopEnd,
            ),
            QuadrantTile(
                index = 2,
                isRight = false,
                isBottom = true,
                normLeft = 0f,
                normTop = yBottomStart / hF,
                normRight = xLeftEnd / wF,
                normBottom = 1f,
                pxLeft = 0,
                pxTop = yBottomStart,
                pxRight = xLeftEnd,
                pxBottom = stitchedHeight,
            ),
            QuadrantTile(
                index = 3,
                isRight = true,
                isBottom = true,
                normLeft = xRightStart / wF,
                normTop = yBottomStart / hF,
                normRight = 1f,
                normBottom = 1f,
                pxLeft = xRightStart,
                pxTop = yBottomStart,
                pxRight = stitchedWidth,
                pxBottom = stitchedHeight,
            ),
        )
        return QuadrantLayout(
            stitchedWidth = stitchedWidth,
            stitchedHeight = stitchedHeight,
            xRightStart = xRightStart,
            xLeftEnd = xLeftEnd,
            yBottomStart = yBottomStart,
            yTopEnd = yTopEnd,
            splitXNorm = sx,
            splitYNorm = sy,
            tiles = tiles,
        )
    }

    internal fun extractSubPlaneFloat(
        baseGray: ByteArray,
        baseW: Int,
        baseH: Int,
        applyBilateral: Boolean,
        normLeft: Float,
        normTop: Float,
        normRight: Float,
        normBottom: Float,
        dstW: Int,
        dstH: Int,
    ): FloatArray {
        val sx0 = (normLeft * baseW).roundToInt().coerceIn(0, baseW - 2)
        val sy0 = (normTop * baseH).roundToInt().coerceIn(0, baseH - 2)
        val sx1 = (normRight * baseW).roundToInt().coerceIn(sx0 + 2, baseW)
        val sy1 = (normBottom * baseH).roundToInt().coerceIn(sy0 + 2, baseH)
        val cropW = sx1 - sx0
        val cropH = sy1 - sy0

        if (applyBilateral) {
            val crop = cropSubBytes(baseGray, baseW, sx0, sy0, cropW, cropH)
            return MangaColorizationPreprocessor.planeFromGray(crop, cropW, cropH, dstW, dstH).plane
        }

        if (cropW >= dstW && cropH >= dstH) {
            val crop = if (sx0 == 0 && sy0 == 0 && cropW == baseW && cropH == baseH) {
                baseGray
            } else {
                cropSubBytes(baseGray, baseW, sx0, sy0, cropW, cropH)
            }
            val resampled = if (cropW == dstW && cropH == dstH) {
                crop
            } else {
                AreaResampler.resample(crop, cropW, cropH, dstW, dstH)
            }
            return FloatArray(dstW * dstH) { i -> ((resampled[i].toInt() and 0xFF) / 255f).coerceIn(0f, 1f) }
        }

        val out = FloatArray(dstW * dstH)
        val spanX = (normRight - normLeft) * baseW
        val spanY = (normBottom - normTop) * baseH
        val baseX0 = normLeft * baseW
        val baseY0 = normTop * baseH
        for (dy in 0 until dstH) {
            val fy = (baseY0 + ((dy + 0.5f) / dstH) * spanY - 0.5f).coerceIn(0f, (baseH - 1).toFloat())
            val y0 = fy.toInt().coerceIn(0, baseH - 1)
            val y1 = (y0 + 1).coerceAtMost(baseH - 1)
            val wy = fy - y0
            val row0 = y0 * baseW
            val row1 = y1 * baseW
            val dstRow = dy * dstW
            for (dx in 0 until dstW) {
                val fx = (baseX0 + ((dx + 0.5f) / dstW) * spanX - 0.5f).coerceIn(0f, (baseW - 1).toFloat())
                val x0 = fx.toInt().coerceIn(0, baseW - 1)
                val x1 = (x0 + 1).coerceAtMost(baseW - 1)
                val wx = fx - x0
                val v00 = (baseGray[row0 + x0].toInt() and 0xFF) / 255f
                val v10 = (baseGray[row0 + x1].toInt() and 0xFF) / 255f
                val v01 = (baseGray[row1 + x0].toInt() and 0xFF) / 255f
                val v11 = (baseGray[row1 + x1].toInt() and 0xFF) / 255f
                val top = v00 * (1f - wx) + v10 * wx
                val bot = v01 * (1f - wx) + v11 * wx
                out[dstRow + dx] = (top * (1f - wy) + bot * wy).coerceIn(0f, 1f)
            }
        }
        return out
    }

    private fun cropSubBytes(
        src: ByteArray,
        srcW: Int,
        sx0: Int,
        sy0: Int,
        cropW: Int,
        cropH: Int,
    ): ByteArray {
        val out = ByteArray(cropW * cropH)
        for (y in 0 until cropH) {
            System.arraycopy(src, (sy0 + y) * srcW + sx0, out, y * cropW, cropW)
        }
        return out
    }

    /**
     * Exact partition-of-unity 2D raised-cosine (`(1 - alphaX) / alphaX` x `(1 - alphaY) / alphaY`)
     * bilinear stitch of the 4 Stage-2 quadrant RGB buffers into `stitchedWidth x stitchedHeight`.
     */
    internal fun stitchQuadrantsRgb01(
        layout: QuadrantLayout,
        tileRgbs: Array<FloatArray>,
        tileWidths: IntArray,
        tileHeights: IntArray,
    ): FloatArray {
        require(tileRgbs.size == 4 && tileWidths.size == 4 && tileHeights.size == 4) { "expected 4 quadrant tiles" }
        val w = layout.stitchedWidth
        val h = layout.stitchedHeight
        val out = FloatArray(w * h * 3)

        val overlapW = (layout.xLeftEnd - layout.xRightStart).coerceAtLeast(1)
        val alphaX = FloatArray(w) { sx ->
            when {
                sx < layout.xRightStart -> 0f
                sx >= layout.xLeftEnd -> 1f
                else -> {
                    val t = (sx - layout.xRightStart + 0.5f) / overlapW.toFloat()
                    (0.5 * (1.0 - cos(PI * t))).toFloat().coerceIn(0f, 1f)
                }
            }
        }
        val overlapH = (layout.yTopEnd - layout.yBottomStart).coerceAtLeast(1)
        val alphaY = FloatArray(h) { sy ->
            when {
                sy < layout.yBottomStart -> 0f
                sy >= layout.yTopEnd -> 1f
                else -> {
                    val t = (sy - layout.yBottomStart + 0.5f) / overlapH.toFloat()
                    (0.5 * (1.0 - cos(PI * t))).toFloat().coerceIn(0f, 1f)
                }
            }
        }

        val sampleBuf = FloatArray(3)
        for (sy in 0 until h) {
            val ay = alphaY[sy]
            val wyTop = 1f - ay
            val wyBot = ay
            val rowBase = sy * w
            for (sx in 0 until w) {
                val ax = alphaX[sx]
                val wxLeft = 1f - ax
                val wxRight = ax
                var r = 0f
                var g = 0f
                var b = 0f

                val w0 = wxLeft * wyTop
                if (w0 > 0f) {
                    sampleTileBilinear(layout.tiles[0], tileRgbs[0], tileWidths[0], tileHeights[0], sx, sy, sampleBuf)
                    r += sampleBuf[0] * w0
                    g += sampleBuf[1] * w0
                    b += sampleBuf[2] * w0
                }
                val w1 = wxRight * wyTop
                if (w1 > 0f) {
                    sampleTileBilinear(layout.tiles[1], tileRgbs[1], tileWidths[1], tileHeights[1], sx, sy, sampleBuf)
                    r += sampleBuf[0] * w1
                    g += sampleBuf[1] * w1
                    b += sampleBuf[2] * w1
                }
                val w2 = wxLeft * wyBot
                if (w2 > 0f) {
                    sampleTileBilinear(layout.tiles[2], tileRgbs[2], tileWidths[2], tileHeights[2], sx, sy, sampleBuf)
                    r += sampleBuf[0] * w2
                    g += sampleBuf[1] * w2
                    b += sampleBuf[2] * w2
                }
                val w3 = wxRight * wyBot
                if (w3 > 0f) {
                    sampleTileBilinear(layout.tiles[3], tileRgbs[3], tileWidths[3], tileHeights[3], sx, sy, sampleBuf)
                    r += sampleBuf[0] * w3
                    g += sampleBuf[1] * w3
                    b += sampleBuf[2] * w3
                }

                val dstOff = (rowBase + sx) * 3
                out[dstOff] = r.coerceIn(0f, 1f)
                out[dstOff + 1] = g.coerceIn(0f, 1f)
                out[dstOff + 2] = b.coerceIn(0f, 1f)
            }
        }
        return out
    }

    private fun sampleTileBilinear(
        tile: QuadrantTile,
        rgb: FloatArray,
        tw: Int,
        th: Int,
        sx: Int,
        sy: Int,
        dst: FloatArray,
    ) {
        val fx = (((sx + 0.5f - tile.pxLeft) / tile.pxWidth.toFloat()) * tw - 0.5f)
            .coerceIn(0f, (tw - 1).toFloat())
        val fy = (((sy + 0.5f - tile.pxTop) / tile.pxHeight.toFloat()) * th - 0.5f)
            .coerceIn(0f, (th - 1).toFloat())
        val x0 = fx.toInt().coerceIn(0, tw - 1)
        val y0 = fy.toInt().coerceIn(0, th - 1)
        val x1 = (x0 + 1).coerceAtMost(tw - 1)
        val y1 = (y0 + 1).coerceAtMost(th - 1)
        val wx = fx - x0
        val wy = fy - y0
        val i00 = (y0 * tw + x0) * 3
        val i10 = (y0 * tw + x1) * 3
        val i01 = (y1 * tw + x0) * 3
        val i11 = (y1 * tw + x1) * 3
        val w00 = (1f - wx) * (1f - wy)
        val w10 = wx * (1f - wy)
        val w01 = (1f - wx) * wy
        val w11 = wx * wy
        dst[0] = rgb[i00] * w00 + rgb[i10] * w10 + rgb[i01] * w01 + rgb[i11] * w11
        dst[1] = rgb[i00 + 1] * w00 + rgb[i10 + 1] * w10 + rgb[i01 + 1] * w01 + rgb[i11 + 1] * w11
        dst[2] = rgb[i00 + 2] * w00 + rgb[i10 + 2] * w10 + rgb[i01 + 2] * w01 + rgb[i11 + 2] * w11
    }
}
