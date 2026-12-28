package eu.kanade.translation.engines.coloring

import io.kotest.matchers.floats.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.translation.ColorizationQualityPreset
import kotlin.math.abs

class MangaColorizationUltraRefinerTest {

    @Test
    fun `shouldUseUltraRefinement triggers only for ULTRA preset on sufficiently large pages`() {
        MangaColorizationUltraRefiner.shouldUseUltraRefinement(1280, 1820, ColorizationQualityPreset.QUALITY) shouldBe false
        MangaColorizationUltraRefiner.shouldUseUltraRefinement(1280, 1820, ColorizationQualityPreset.FAST) shouldBe false
        MangaColorizationUltraRefiner.shouldUseUltraRefinement(500, 720, ColorizationQualityPreset.ULTRA) shouldBe false
        MangaColorizationUltraRefiner.shouldUseUltraRefinement(732, 1200, ColorizationQualityPreset.ULTRA) shouldBe true
        MangaColorizationUltraRefiner.shouldUseUltraRefinement(1280, 1820, ColorizationQualityPreset.ULTRA) shouldBe true
    }

    @Test
    fun `detectGutterSplits snaps to horizontal and vertical white panel gutters`() {
        val w = 200
        val h = 300
        val gray = ByteArray(w * h) { 150.toByte() }
        for (y in 132..136) {
            for (x in 0 until w) {
                gray[y * w + x] = 252.toByte()
            }
        }
        for (y in 0 until h) {
            for (x in 114..118) {
                gray[y * w + x] = 252.toByte()
            }
        }

        val (splitX, splitY) = MangaColorizationUltraRefiner.detectGutterSplits(gray, w, h)
        abs(splitX - 0.58f) shouldBeLessThan 0.02f
        abs(splitY - 0.448f) shouldBeLessThan 0.02f
    }

    @Test
    fun `computeQuadrantLayout covers full canvas and stitchQuadrantsRgb01 preserves partition of unity`() {
        val layout = MangaColorizationUltraRefiner.computeQuadrantLayout(
            stitchedWidth = 880,
            stitchedHeight = 1260,
            splitXNorm = 0.46f,
            splitYNorm = 0.53f,
        )
        layout.tiles.size shouldBe 4
        (layout.xLeftEnd - layout.xRightStart) shouldBeGreaterThan 60
        (layout.yTopEnd - layout.yBottomStart) shouldBeGreaterThan 80

        val tw = IntArray(4) { 220 }
        val th = IntArray(4) { 320 }
        val tileRgbs = Array(4) {
            FloatArray(220 * 320 * 3).also { buf ->
                for (p in 0 until 220 * 320) {
                    buf[p * 3] = 0.31f
                    buf[p * 3 + 1] = 0.62f
                    buf[p * 3 + 2] = 0.84f
                }
            }
        }

        val stitched = MangaColorizationUltraRefiner.stitchQuadrantsRgb01(layout, tileRgbs, tw, th)
        stitched.size shouldBe 880 * 1260 * 3
        val probePoints = listOf(
            0 to 0,
            879 to 1259,
            (layout.xRightStart + layout.xLeftEnd) / 2 to 20,
            20 to (layout.yBottomStart + layout.yTopEnd) / 2,
            (layout.xRightStart + layout.xLeftEnd) / 2 to (layout.yBottomStart + layout.yTopEnd) / 2,
        )
        for ((px, py) in probePoints) {
            val off = (py * 880 + px) * 3
            abs(stitched[off] - 0.31f) shouldBeLessThan 1e-4f
            abs(stitched[off + 1] - 0.62f) shouldBeLessThan 1e-4f
            abs(stitched[off + 2] - 0.84f) shouldBeLessThan 1e-4f
        }
    }

    @Test
    fun `packTileNhwcWithInteriorHints masks eroded flat plateaus and leaves 3px unmasked collar around ink lines`() {
        val w = 60
        val h = 80
        val tileGray = FloatArray(w * h)
        val globalRgb = FloatArray(w * h * 3)

        // Top half (y < 40): flat gray cloak (0.55) colored vivid orange (0.90, 0.45, 0.20)
        // Row y == 40: sharp black ink line (0.04)
        // Bottom half (y > 40): pure white gutter (0.99) with faint accidental pink tint (0.97, 0.93, 0.94)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val idx = y * w + x
                val off = idx * 3
                when {
                    y < 40 -> {
                        tileGray[idx] = 0.55f
                        globalRgb[off] = 0.90f
                        globalRgb[off + 1] = 0.45f
                        globalRgb[off + 2] = 0.20f
                    }
                    y == 40 -> {
                        tileGray[idx] = 0.04f
                        globalRgb[off] = 0.20f
                        globalRgb[off + 1] = 0.15f
                        globalRgb[off + 2] = 0.10f
                    }
                    else -> {
                        tileGray[idx] = 0.99f
                        globalRgb[off] = 0.97f
                        globalRgb[off + 1] = 0.93f
                        globalRgb[off + 2] = 0.94f
                    }
                }
            }
        }

        val hintMap = MangaColorizationUltraRefiner.buildGlobalHintMap(globalRgb, w, h)
        val letterbox = MangaColorizationLetterbox(width = w, height = h, left = 0, top = 0)
        val fullTile = MangaColorizationUltraRefiner.QuadrantTile(
            index = 0,
            isRight = false,
            isBottom = false,
            normLeft = 0f,
            normTop = 0f,
            normRight = 1f,
            normBottom = 1f,
            pxLeft = 0,
            pxTop = 0,
            pxRight = w,
            pxBottom = h,
        )
        val (nhwc, maskedCount) = MangaColorizationUltraRefiner.packTileNhwcWithInteriorHints(
            tileGray = tileGray,
            content = letterbox,
            targetWidth = w,
            targetHeight = h,
            tile = fullTile,
            hintMap = hintMap,
        )
        assertTrue(maskedCount > 500, "Expected interior plateaus to be densely masked ($maskedCount)")

        // Deep interior cloak pixel (x=30, y=20) must carry signed [-1, 1] orange hint and mask=1
        val cloakBase = (20 * w + 30) * 5
        nhwc[cloakBase + 4] shouldBe 1f
        abs(nhwc[cloakBase + 1] - 0.80f) shouldBeLessThan 0.02f // 0.90 * 2 - 1 = +0.80
        abs(nhwc[cloakBase + 3] - (-0.60f)) shouldBeLessThan 0.02f // 0.20 * 2 - 1 = -0.60

        // Collar pixel 2px from the ink line (x=30, y=38) must remain unmasked (mask=0) so Stage 2 sharpens border
        val collarBase = (38 * w + 30) * 5
        nhwc[collarBase + 4] shouldBe 0f

        // Deep white gutter pixel (x=30, y=60) must be anchored to pure neutral white (+1, +1, +1)
        val gutterBase = (60 * w + 30) * 5
        nhwc[gutterBase + 4] shouldBe 1f
        nhwc[gutterBase + 1] shouldBe 1f
        nhwc[gutterBase + 2] shouldBe 1f
        nhwc[gutterBase + 3] shouldBe 1f
    }

    @Test
    fun `fuseGlobalPaletteWithTiledDetail restores global object color without bleeding across ink contour`() {
        val w = 48
        val h = 48
        val gray = FloatArray(w * h)
        val globalRgb = FloatArray(w * h * 3)
        val tiledRgb = FloatArray(w * h * 3)

        // Left half (x < 24): backpack (gray = 0.60). Global = vivid orange (0.90, 0.45, 0.20), Tiled = drifted purple (0.55, 0.44, 0.55)
        // Column x == 24: black ink contour (gray = 0.05)
        // Right half (x > 24): white shirt (gray = 0.94). Both Global & Tiled = clean white (0.94, 0.94, 0.94),
        // EXCEPT Global had low-res orange blur at x=25,26 whereas Tiled is crisp white at x=25!
        for (y in 0 until h) {
            for (x in 0 until w) {
                val p = y * w + x
                val off = p * 3
                when {
                    x < 24 -> {
                        gray[p] = 0.60f
                        globalRgb[off] = 0.90f
                        globalRgb[off + 1] = 0.45f
                        globalRgb[off + 2] = 0.20f
                        tiledRgb[off] = 0.55f
                        tiledRgb[off + 1] = 0.44f
                        tiledRgb[off + 2] = 0.55f
                    }
                    x == 24 -> {
                        gray[p] = 0.05f
                        globalRgb[off] = 0.20f
                        globalRgb[off + 1] = 0.15f
                        globalRgb[off + 2] = 0.12f
                        tiledRgb[off] = 0.10f
                        tiledRgb[off + 1] = 0.10f
                        tiledRgb[off + 2] = 0.10f
                    }
                    else -> {
                        gray[p] = 0.94f
                        tiledRgb[off] = 0.94f
                        tiledRgb[off + 1] = 0.94f
                        tiledRgb[off + 2] = 0.94f
                        if (x in 25..26) {
                            globalRgb[off] = 0.92f
                            globalRgb[off + 1] = 0.70f
                            globalRgb[off + 2] = 0.56f
                        } else {
                            globalRgb[off] = 0.94f
                            globalRgb[off + 1] = 0.94f
                            globalRgb[off + 2] = 0.94f
                        }
                    }
                }
            }
        }

        val fused = MangaColorizationUltraRefiner.fuseGlobalPaletteWithTiledDetail(
            globalRgb01 = globalRgb,
            globalW = w,
            globalH = h,
            tiledRgb01 = tiledRgb,
            stitchedGray = gray,
            stitchedW = w,
            stitchedH = h,
        )

        // Backpack interior (x=12, y=24) must recover Stage-1 vivid orange (R >> B) instead of Tiled purple
        val bpOff = (24 * w + 12) * 3
        assertTrue(
            fused[bpOff] - fused[bpOff + 2] > 0.55f,
            "Backpack must recover Stage-1 vivid orange (${fused[bpOff]}, ${fused[bpOff + 1]}, ${fused[bpOff + 2]})",
        )

        // Shirt pixel 1px right of ink line (x=25, y=24) must keep Stage-2 crisp white rather than Stage-1 orange blur
        val shirtEdgeOff = (24 * w + 25) * 3
        val shirtBleed = abs(fused[shirtEdgeOff] - fused[shirtEdgeOff + 2])
        val globalEdgeBleed = abs(globalRgb[shirtEdgeOff] - globalRgb[shirtEdgeOff + 2])
        assertTrue(
            shirtBleed < globalEdgeBleed * 0.25f,
            "Ink-guided transfer must preserve Stage-2 sharp shirt border (fusedBleed=$shirtBleed vs global=$globalEdgeBleed)",
        )
    }
}
