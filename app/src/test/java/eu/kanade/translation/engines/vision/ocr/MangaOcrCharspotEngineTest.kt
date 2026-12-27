package eu.kanade.translation.engines.vision.ocr

import eu.kanade.translation.model.TextRecognizerLanguage
import io.kotest.matchers.floats.shouldBeWithinPercentageOf
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.translation.OcrModel
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MangaOcrCharspotEngineTest {

    @Test
    fun `parseVocabJson pads to nCls and appends exclamation-question combos`() {
        val vocab = MangaOcrCharspotEngine.parseVocabJson(
            jsonText = """{"characters":["あ","い","う"]}""",
            nCls = 5,
        )
        vocab.size shouldBe 5 + 12
        vocab[0] shouldBe "あ"
        vocab[1] shouldBe "い"
        vocab[2] shouldBe "う"
        vocab[3] shouldBe ""
        vocab[4] shouldBe ""
        vocab[5] shouldBe "!!"
        vocab[6] shouldBe "!?"
        vocab[7] shouldBe "?!"
        vocab[8] shouldBe "??"
        vocab[16] shouldBe "???"
    }

    @Test
    fun `computePadGrid respects budget_cells and outputs multiples of 16`() {
        val cases = listOf(
            64 to 32,
            800 to 120,
            120 to 800,
            256 to 256,
            15 to 15,
        )
        for ((h, w) in cases) {
            val grid = MangaOcrCharspotEngine.computePadGrid(h, w, budget = 256)
            (grid.gridH * grid.gridW) shouldBeLessThanOrEqual 256
            (grid.outH % 16) shouldBe 0
            (grid.outW % 16) shouldBe 0
        }
    }

    @Test
    fun `computeBorderMedianRgb returns median of border pixels`() {
        val white = (0xFF shl 24) or (250 shl 16) or (240 shl 8) or 230
        val dark = (0xFF shl 24) or (10 shl 16) or (20 shl 8) or 30
        // 3x3 image: all border pixels white except top-left corner dark
        val pixels = IntArray(9) { white }
        pixels[0] = dark
        val (r, g, b) = MangaOcrCharspotEngine.computeBorderMedianRgb(pixels, rw = 3, rh = 3)
        r shouldBe 250
        g shouldBe 240
        b shouldBe 230
    }

    @Test
    fun `writePreprocessedNchw writes raw 0-255 RGB channels and border median pad`() {
        val c0 = (0xFF shl 24) or (100 shl 16) or (150 shl 8) or 200
        val pixels = intArrayOf(c0, c0, c0, c0) // 2x2 uniform
        val outW = 4
        val outH = 4
        val buf = ByteBuffer.allocateDirect(3 * outW * outH * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()

        MangaOcrCharspotEngine.writePreprocessedNchw(pixels, rw = 2, rh = 2, outW = outW, outH = outH, dst = buf)

        val plane = outW * outH
        buf.limit() shouldBe 3 * plane
        // Inside crop (0,0)
        buf.get(0) shouldBe 100f
        buf.get(plane + 0) shouldBe 150f
        buf.get(2 * plane + 0) shouldBe 200f
        // Padded region (3,3)
        val padIdx = 3 * outW + 3
        buf.get(padIdx) shouldBe 100f
        buf.get(plane + padIdx) shouldBe 150f
        buf.get(2 * plane + padIdx) shouldBe 200f
    }

    @Test
    fun `decodeOutputs applies reading order skips REJ and merges voicing marks with identical box`() {
        val vocab = listOf("あ", "い", "゛", "う")
        // Detected indices: 0='い', 1='あ', 2='゛' (same box as 'あ'), 3=REJ, 4='う'
        val ids = intArrayOf(1, 0, 2, MangaOcrCharspotEngine.REJ_ID, 3)
        val order = intArrayOf(1, 2, 0, 3, 4) // reading order: あ + ゛ + い + (REJ) + う
        val boxes = floatArrayOf(
            20f, 10f, 30f, 20f, // 0: い
            10f, 10f, 20f, 20f, // 1: あ
            10f, 10f, 20f, 20f, // 2: ゛ (same box as 1)
            40f, 10f, 50f, 20f, // 3: REJ
            30f, 10f, 40f, 20f, // 4: う
        )
        val scores = floatArrayOf(0.8f, 0.9f, 0.1f, 0.5f, 0.7f)

        val (text, conf) = MangaOcrCharspotEngine.decodeOutputs(
            order = order,
            ids = ids,
            boxes = boxes,
            scores = scores,
            vocab = vocab,
            markIds = setOf(2),
        )

        text shouldBe "あ゛いう"
        // Average of あ(0.9), い(0.8), う(0.7) = 0.8 (mark and REJ excluded from average)
        conf.shouldBeWithinPercentageOf(0.8f, 0.1)
    }

    @Test
    fun `decodeOutputs suppresses low-confidence short noise blocks`() {
        val vocab = listOf("♡", "8", "プ")
        val ids = intArrayOf(0, 1, 2)
        val order = intArrayOf(0, 1, 2)
        val boxes = floatArrayOf(
            0f, 0f, 10f, 10f,
            10f, 0f, 20f, 10f,
            20f, 0f, 30f, 10f,
        )
        val lowScores = floatArrayOf(0.20f, 0.24f, 0.22f)

        val (text, conf) = MangaOcrCharspotEngine.decodeOutputs(
            order = order,
            ids = ids,
            boxes = boxes,
            scores = lowScores,
            vocab = vocab,
        )

        text shouldBe ""
        conf shouldBe 0f
    }

    @Test
    fun `OcrModelCatalog restricts charspot v2 variants to Japanese only`() {
        OcrModelCatalog.isCompatible(OcrModel.MANGA_OCR_CHARSPOT_V2_NANO, TextRecognizerLanguage.JAPANESE) shouldBe true
        OcrModelCatalog.isCompatible(OcrModel.MANGA_OCR_CHARSPOT_V2_SMALL, TextRecognizerLanguage.JAPANESE) shouldBe true
        OcrModelCatalog.isCompatible(OcrModel.MANGA_OCR_CHARSPOT_V2_NANO, TextRecognizerLanguage.CHINESE) shouldBe false
        OcrModelCatalog.isCompatible(OcrModel.MANGA_OCR_CHARSPOT_V2_SMALL, TextRecognizerLanguage.ENGLISH) shouldBe false
        OcrModelCatalog.coerce(OcrModel.MANGA_OCR_CHARSPOT_V2_SMALL, TextRecognizerLanguage.KOREAN) shouldBe OcrModel.MLKIT
    }

    @Test
    fun `shouldSplitLargeHorizontalBlock only triggers on large dense horizontal blocks`() {
        MangaOcrCharspotEngine.shouldSplitLargeHorizontalBlock(563, 485) shouldBe true
        MangaOcrCharspotEngine.shouldSplitLargeHorizontalBlock(420, 320) shouldBe true
        // Normal speech bubbles and vertical strips stay single-pass.
        MangaOcrCharspotEngine.shouldSplitLargeHorizontalBlock(200, 400) shouldBe false
        MangaOcrCharspotEngine.shouldSplitLargeHorizontalBlock(500, 120) shouldBe false
        MangaOcrCharspotEngine.shouldSplitLargeHorizontalBlock(380, 350) shouldBe false
        MangaOcrCharspotEngine.shouldSplitLargeHorizontalBlock(410, 600) shouldBe false
    }

    @Test
    fun `planHorizontalBandsFromDetLines groups horizontal lines and ignores vertical columns`() {
        // 8 horizontal lines spanning 560x480
        val horizLines = (0 until 8).map { i ->
            val y1 = 10 + i * 58
            TextLine(intArrayOf(10, y1, 550, y1 + 36), meanScore = 0.9f)
        }
        val bands = MangaOcrCharspotEngine.planHorizontalBandsFromDetLines(horizLines, 560, 480)
        (bands.size >= 2) shouldBe true
        bands.first()[1] shouldBe 6
        bands.last()[3] shouldBe 456
        // Bands must be non-overlapping and sorted top-to-bottom.
        for (i in 1 until bands.size) {
            (bands[i][1] >= bands[i - 1][3]) shouldBe true
        }

        // Vertical columns should NOT be horizontally band-split.
        val vertLines = (0 until 5).map { i ->
            val x1 = 20 + i * 90
            TextLine(intArrayOf(x1, 10, x1 + 40, 460), meanScore = 0.9f)
        }
        MangaOcrCharspotEngine.planHorizontalBandsFromDetLines(vertLines, 500, 480) shouldBe emptyList()
    }

    @Test
    fun `planHorizontalBandsByInkProjection cuts along blank whitespace valleys`() {
        val w = 480
        val h = 420
        val white = (0xFF shl 24) or (255 shl 16) or (255 shl 8) or 255
        val black = (0xFF shl 24)
        val pixels = IntArray(w * h) { white }
        // Draw 3 horizontal text blocks with clean white gaps around y=140 and y=280.
        for (y in 20 until 120) {
            for (x in 20 until w - 20) pixels[y * w + x] = black
        }
        for (y in 160 until 260) {
            for (x in 20 until w - 20) pixels[y * w + x] = black
        }
        for (y in 300 until 400) {
            for (x in 20 until w - 20) pixels[y * w + x] = black
        }

        val bands = MangaOcrCharspotEngine.planHorizontalBandsByInkProjection(pixels, w, h, targetBandHeight = 140)
        bands.size shouldBe 3
        // Cuts must land in the blank gaps (120..160) and (260..300), never slicing black text.
        (bands[0][3] in 120..160) shouldBe true
        (bands[1][3] in 260..300) shouldBe true
    }

    @Test
    fun `normalizeJapaneseMangaText strips standalone non-standard dakuten and collapses heart runs`() {
        MangaOcrCharspotEngine.normalizeJapaneseMangaText("あ゛っ♡♡あ゛っ") shouldBe "あっ♡あっ"
        MangaOcrCharspotEngine.normalizeJapaneseMangaText("イ゛クッ♡♡♡") shouldBe "イクッ♡"
        MangaOcrCharspotEngine.normalizeJapaneseMangaText("え゛〜っ……") shouldBe "え〜っ…"
        MangaOcrCharspotEngine.normalizeJapaneseMangaText("う゛ぁ ウ゛ァ") shouldBe "ゔぁ ヴァ"
        // Standard dakuten kana must remain intact
        MangaOcrCharspotEngine.normalizeJapaneseMangaText("ぎゅうっがぎぐげご") shouldBe "ぎゅうっがぎぐげご"
    }

    @Test
    fun `isLikelyJapaneseNoiseHallucination filters background ASCII gibberish while preserving valid text`() {
        // Real background hallucinations from 40-page audit
        MangaOcrCharspotEngine.isLikelyJapaneseNoiseHallucination("EAEORPE", 0.50f, 104, 30) shouldBe true
        MangaOcrCharspotEngine.isLikelyJapaneseNoiseHallucination("RRRnYnAAe6a", 0.70f, 76, 49) shouldBe true
        MangaOcrCharspotEngine.isLikelyJapaneseNoiseHallucination("DIMNIMNI", 0.62f, 139, 48) shouldBe true
        MangaOcrCharspotEngine.isLikelyJapaneseNoiseHallucination("p婚u7y", 0.55f, 117, 37) shouldBe true
        MangaOcrCharspotEngine.isLikelyJapaneseNoiseHallucination("KnAnッRaaA", 0.52f, 76, 49) shouldBe true

        // Legitimate manga tokens and Japanese dialogue must be preserved
        MangaOcrCharspotEngine.isLikelyJapaneseNoiseHallucination("DQ", 0.80f, 45, 30) shouldBe false
        MangaOcrCharspotEngine.isLikelyJapaneseNoiseHallucination("OK", 0.85f, 50, 32) shouldBe false
        MangaOcrCharspotEngine.isLikelyJapaneseNoiseHallucination("ネットで買う前に直接見たいっていうか", 0.72f, 332, 94) shouldBe false
        MangaOcrCharspotEngine.isLikelyJapaneseNoiseHallucination("「secretdata」作画の-Po漫画", 0.70f, 124, 113) shouldBe false
    }
}
