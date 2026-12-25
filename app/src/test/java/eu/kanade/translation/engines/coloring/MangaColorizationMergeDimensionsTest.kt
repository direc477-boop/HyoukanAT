package eu.kanade.translation.engines.coloring

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Pure cap math shared by the AGSL and CPU combine paths (aspect preserved, 1.5 MP bound). */
class MangaColorizationMergeDimensionsTest {

    @Test
    fun `pages under the cap keep their size`() {
        MangaColorizationImageProcessing.mergeDimensions(512, 704) shouldBe (512 to 704)
        MangaColorizationImageProcessing.mergeDimensions(1400, 1069) shouldBe (1400 to 1069)
    }

    @Test
    fun `oversized pages shrink to the cap preserving aspect`() {
        MangaColorizationImageProcessing.mergeDimensions(2000, 3000) shouldBe (1000 to 1500)
        MangaColorizationImageProcessing.mergeDimensions(3000, 2000) shouldBe (1500 to 1000)
    }

    @Test
    fun `square pages stay square through the cap`() {
        val square = MangaColorizationImageProcessing.mergeDimensions(4096, 4096)
        square.first shouldBe square.second
    }

    @Test
    fun `non-positive dimensions are rejected`() {
        assertThrows<IllegalArgumentException> { MangaColorizationImageProcessing.mergeDimensions(0, 100) }
        assertThrows<IllegalArgumentException> { MangaColorizationImageProcessing.mergeDimensions(100, -1) }
    }

    @Test
    fun `agsl merge dimensions preserve native sharpness up to 8 MP and scale smoothly above`() {
        MangaColorizationImageProcessing.agslMergeDimensions(1600, 2400) shouldBe (1600 to 2400)
        MangaColorizationImageProcessing.agslMergeDimensions(3000, 1500) shouldBe (3000 to 1500)
        val capped = MangaColorizationImageProcessing.agslMergeDimensions(4000, 3000)
        (capped.first.toLong() * capped.second.toLong() <= MangaColorizationImageProcessing.MAX_AGSL_MERGE_PIXELS + 8_000L) shouldBe true
    }

    @Test
    fun `wide spread tiling predicate triggers only on genuine double-page spreads`() {
        MangaColorizationImageProcessing.shouldTileWideSpread(3000, 1500) shouldBe true
        MangaColorizationImageProcessing.shouldTileWideSpread(2770, 1500) shouldBe true
        MangaColorizationImageProcessing.shouldTileWideSpread(800, 558) shouldBe true
        MangaColorizationImageProcessing.shouldTileWideSpread(1125, 1500) shouldBe false
        MangaColorizationImageProcessing.shouldTileWideSpread(1125, 100) shouldBe false
    }

    @Test
    fun `wide spread tile layout keeps snapped final overlap within tileWidth buffer bounds`() {
        for ((w, h) in listOf(800 to 558, 800 to 502, 2770 to 1500, 3000 to 1500)) {
            val (tileWidth, tiles) = MangaColorizationImageProcessing.computeWideSpreadTiles(w, h)
            (tiles.size >= 2) shouldBe true
            tiles.first().first shouldBe 0
            val last = tiles.last()
            (last.first + last.second) shouldBe w
            var prevRight = 0
            tiles.forEachIndexed { idx, (left, actualW) ->
                (actualW <= tileWidth) shouldBe true
                if (idx > 0) {
                    val blendCols = (prevRight - left).coerceIn(0, actualW)
                    (blendCols > 0) shouldBe true
                    (blendCols <= tileWidth) shouldBe true
                }
                prevRight = left + actualW
            }
        }
    }
}
