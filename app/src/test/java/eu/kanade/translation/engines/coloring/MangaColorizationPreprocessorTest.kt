package eu.kanade.translation.engines.coloring

import android.graphics.Bitmap
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Pins the Option C preprocessing stages against the Python numeric twin (empirical cv2/PIL vectors).
 *  Bilateral per-pixel tolerance is +-18 LSB: cv2 5.0.0's uint8 bilateral implementation deviates from the
 *  ideal float formula at strong edges (bounded 17 LSB, 3% of pixels). Metric-level parity is the real
 *  contract and was verified at 40.4 dB PSNR with <=3% relative deltas on screentone-suppression metrics. */
class MangaColorizationPreprocessorTest {

    @Test
    fun `gray conversion matches the PIL fixed-point luma exactly`() {
        val triples = listOf(
            intArrayOf(102, 220, 225) to 185,
            intArrayOf(95, 179, 61) to 140,
            intArrayOf(234, 203, 92) to 200,
            intArrayOf(3, 98, 243) to 86,
            intArrayOf(14, 149, 245) to 120,
            intArrayOf(46, 106, 244) to 104,
            intArrayOf(255, 255, 255) to 255,
            intArrayOf(0, 0, 0) to 0,
            intArrayOf(127, 128, 129) to 128,
            intArrayOf(1, 254, 7) to 150,
        )
        val argb = IntArray(triples.size) { i ->
            val rgb = triples[i].first
            (0xFF shl 24) or (rgb[0] shl 16) or (rgb[1] shl 8) or rgb[2]
        }
        val gray = MangaColorizationPreprocessor.grayLFromArgb(argb)
        triples.forEachIndexed { i, pair -> assertEquals(pair.second, gray[i].toInt() and 0xFF) }
    }

    @Test
    fun `area resample matches the pinned INTER_AREA vectors exactly`() {
        val page = syntheticPage()
        val thumb = AreaResampler.resample(page, 96, 64, 384, 256)
        val expectedThumbRow = intArrayOf(60, 60, 60, 60, 228, 228, 228, 228)
        expectedThumbRow.forEachIndexed { i, expected ->
            assertEquals(expected, thumb[i].toInt() and 0xFF)
        }
        val work = AreaResampler.resample(page, 96, 64, 48, 32)
        val expectedWorkRow0 = intArrayOf(
            187, 225, 181, 217, 213, 172, 205, 166, 197, 193, 116, 105, 112, 101, 99, 106, 95, 102,
            91, 89, 96, 85, 92, 81, 79, 86, 75, 82, 71, 69, 76, 65, 72, 61, 59, 66, 55, 62, 77, 73,
            67, 65, 61, 57, 53, 52, 45, 46,
        )
        expectedWorkRow0.forEachIndexed { i, expected ->
            assertEquals(expected, work[i].toInt() and 0xFF)
        }
        assertEquals(186928L, work.sumOf { (it.toInt() and 0xFF).toLong() })
    }

    @Test
    fun `selective bilateral matches the pinned vectors and the sub-threshold ink boundary`() {
        val work = AreaResampler.resample(syntheticPage(), 96, 64, 48, 32)
        val masked = SelectiveBilateral.apply(work, 48, 32)
        val expectedRow0 = intArrayOf(
            203, 220, 202, 213, 209, 192, 201, 186, 195, 190, 134, 119, 123, 114, 112, 118, 110, 115,
            107, 106, 110, 103, 106, 100, 99, 100, 95, 96, 91, 89, 88, 85, 83, 80, 77, 75, 74, 74,
            73, 71, 68, 64, 60, 57, 53, 50, 46, 45,
        )
        expectedRow0.forEachIndexed { i, expected ->
            val actual = masked[i].toInt() and 0xFF
            // +-18 LSB: cv2 5.0.0's uint8 bilateral deviates from the ideal float formula at strong
            // edges; metric-level parity (PSNR 40.4 dB, HP-RMS delta <=3%) was verified separately.
            assert(kotlin.math.abs(expected - actual) <= 18) { "column $i: expected $expected, got $actual" }
        }
        // Plane-sum drift bound: cv2 5.0's quantization averages ~1.5 LSB/pixel on this structured
        // plane (measured 2347/1536); metric-level parity (40.4 dB PSNR) is the real contract.
        assertEquals(187740.0, masked.sumOf { (it.toInt() and 0xFF).toLong() }.toDouble(), 2500.0)
        // This synthetic holds no sub-threshold pixels; the <35 boundary is pinned by the dedicated test below.
    }

    @Test
    fun `ink value 35 amid midtones is smoothed while 34 is restored`() {
        val width = 9
        val height = 5
        val plane = ByteArray(width * height) { 50.toByte() }
        plane[2 * width + 2] = 34.toByte()
        plane[2 * width + 4] = 35.toByte()
        val masked = SelectiveBilateral.apply(plane, width, height)
        assertEquals(34, masked[2 * width + 2].toInt() and 0xFF)
        val smoothed = masked[2 * width + 4].toInt() and 0xFF
        assert(smoothed in 47..51) { "35 should smooth toward the 50s, got $smoothed" }
    }

    @Test
    fun `clean bypass returns the plain downsample without smoothing`() {
        val result = MangaColorizationPreprocessor.planeFromGray(syntheticPage(), 96, 64, 48, 32)
        assertEquals(2.43229f, result.score, 0.02f)
        assertEquals(false, result.smoothingApplied)
        val expectedFirst12 = floatArrayOf(
            0.73333335f, 0.88235295f, 0.70980394f, 0.8509804f, 0.83529413f, 0.67450982f,
            0.80392158f, 0.65098041f, 0.77254903f, 0.75686276f, 0.45490196f, 0.41176471f,
        )
        expectedFirst12.forEachIndexed { i, expected ->
            assertEquals(expected, result.plane[i], 1e-6f)
        }
    }

    @Test
    fun `gray plane packs into the five channel NCHW input with paper-white padding`() {
        val content = MangaColorizationLetterbox(width = 2, height = 2, left = 1, top = 1)
        val gray = floatArrayOf(0f, 0.5f, 0.25f, 1f)
        val packed = MangaColorizationPreprocessor.grayNchwFromGrayPlane(gray, content, 4, 4)
        assertEquals(4 * 4 * 5, packed.size)
        assertEquals(1f, packed[0])
        assertEquals(0f, packed[1 * 4 + 1])
        assertEquals(0.5f, packed[1 * 4 + 2])
        assertEquals(0.25f, packed[2 * 4 + 1])
        assertEquals(1f, packed[2 * 4 + 2])
        assertEquals(0f, packed[16]) // channel 1 is the zero-filled hint plane
        assertEquals(0f, packed[16 + 12])
    }

    @Test
    fun `ffdnet gray plane resamples native denoise and blends with original luminance`() {
        val ffdnetEngine = mockk<FfdnetDenoiserEngine>()
        val mockBitmap = mockk<Bitmap>()
        every { mockBitmap.width } returns 4
        every { mockBitmap.height } returns 4
        every { mockBitmap.getPixels(any(), any(), any(), any(), any(), any(), any()) } answers {
            val out = firstArg<IntArray>()
            val grayArgb = (0xFF shl 24) or (200 shl 16) or (200 shl 8) or 200
            out.fill(grayArgb)
        }
        val nativeDenoised = ByteArray(16) { 128.toByte() }
        every { ffdnetEngine.denoise(mockBitmap) } returns nativeDenoised

        val result = MangaColorizationPreprocessor.ffdnetGrayPlane(
            source = mockBitmap,
            workWidth = 2,
            workHeight = 2,
            ffdnetEngine = ffdnetEngine,
        )

        assertEquals(0.0f, result.score)
        assertEquals(true, result.smoothingApplied)
        assertEquals(4, result.plane.size)
        val expected = 0.60f * (128f / 255f) + 0.40f * (200f / 255f)
        assertEquals(expected, result.plane[0], 1e-4f)
    }

    @Test
    fun `gray plane packs into native NHWC with paper-white pad and sparse 2x2 color hints`() {
        val content = MangaColorizationLetterbox(width = 3, height = 3, left = 1, top = 1)
        val gray = FloatArray(9) { idx -> (idx + 1) * 0.1f }
        val hints = listOf(
            ChapterColorPaletteHints.HintPatch(x = 0, y = 0, size = 2, r = 0.9f, g = 0.4f, b = 0.2f),
        )
        val packed = MangaColorizationPreprocessor.grayNhwcFromGrayPlane(
            gray = gray,
            content = content,
            targetWidth = 5,
            targetHeight = 5,
            hints = hints,
        )
        assertEquals(5 * 5 * 5, packed.size)
        // Top-left pad pixel (0, 0): ch0 = 1f (white), ch1..4 = 0f
        assertEquals(1f, packed[0], 1e-6f)
        assertEquals(0f, packed[1], 1e-6f)
        assertEquals(0f, packed[4], 1e-6f)

        // Content origin lands at target (1, 1): hinted 2x2 patch covers (1,1)..(2,2)
        val p11 = (1 * 5 + 1) * 5
        assertEquals(0.1f, packed[p11], 1e-6f)
        assertEquals(0.9f, packed[p11 + 1], 1e-6f)
        assertEquals(0.4f, packed[p11 + 2], 1e-6f)
        assertEquals(0.2f, packed[p11 + 3], 1e-6f)
        assertEquals(1.0f, packed[p11 + 4], 1e-6f)

        // Unhinted content pixel at content (2, 2) -> target (3, 3): ch0 = 0.9f, ch4 mask = 0f
        val p33 = (3 * 5 + 3) * 5
        assertEquals(0.9f, packed[p33], 1e-6f)
        assertEquals(0f, packed[p33 + 1], 1e-6f)
        assertEquals(0f, packed[p33 + 4], 1e-6f)
    }

    @Test
    fun `packDirectNchwWithHints populates planar hint channels without letterbox offset`() {
        val gray = FloatArray(16) { 0.6f }
        val hints = listOf(
            ChapterColorPaletteHints.HintPatch(x = 1, y = 1, size = 2, r = 0.25f, g = 0.5f, b = 0.85f),
        )
        val nchw = MangaColorizationPreprocessor.packDirectNchwWithHints(gray, 4, 4, hints)
        assertEquals(16 * 5, nchw.size)
        val idx = 1 * 4 + 1
        assertEquals(0.6f, nchw[idx], 1e-6f)
        assertEquals(0.25f, nchw[16 + idx], 1e-6f)
        assertEquals(0.5f, nchw[32 + idx], 1e-6f)
        assertEquals(0.85f, nchw[48 + idx], 1e-6f)
        assertEquals(1.0f, nchw[64 + idx], 1e-6f)
        assertEquals(0f, nchw[64 + 0], 1e-6f)
    }

    private fun syntheticPage(): ByteArray = ScreentoneGateTest().syntheticPage()
}
