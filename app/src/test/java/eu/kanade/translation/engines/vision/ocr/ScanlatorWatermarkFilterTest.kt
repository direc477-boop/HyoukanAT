package eu.kanade.translation.engines.vision.ocr

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ScanlatorWatermarkFilterTest {

    @Test
    fun `filters real scanlator URLs and credits when detected as free text`() {
        val watermarks = listOf(
            "PATREON.COM/INCASEART",
            "PATREON, COM/INCASEART",
            "LITTLEWHITEBUTTERFLIES.WORDPRESS.COM",
            "TRANSLATED BY DOUJINS.COM",
            "TRANSLATED BY TORWYN",
            "https://discord.gg/manga123",
            "Typeset & Cleaned by GroupX",
            "This one was proofread by: Namanigero X (In Space)",
            "Repost it, vandalize it, do whatever you want with it.",
            "Repost it, vandalize it, do whatever you want with it.\nYe Olde Cofeve Man\nJun Bug\nWORD OF DOG\nThis one was proofread by: Namanigero X (In Space)",
            "comicトピア",
            "XX汉化组",
            "嵌字：张三",
        )
        for (text in watermarks) {
            ScanlatorWatermarkFilter.isScanlatorWatermark(text, label = 2) shouldBe true
        }
        ScanlatorWatermarkFilter.isScanlatorWatermark("comicトピア", label = 1) shouldBe false
    }

    @Test
    fun `never filters speech bubbles even if dialogue mentions a URL or credit phrase`() {
        ScanlatorWatermarkFilter.isScanlatorWatermark("PATREON.COM/INCASEART", label = 1) shouldBe false
        ScanlatorWatermarkFilter.isScanlatorWatermark("TRANSLATED BY TORWYN", label = 1) shouldBe false
        ScanlatorWatermarkFilter.isScanlatorWatermark("Check out www.example.com!", label = 1) shouldBe false
    }

    @Test
    fun `preserves normal free-text narration signs and webtoon titles`() {
        val realFreeText = listOf(
            "THE BRAZEN BULL TAVERN IN THE CROWN CITY",
            "A Phone 14",
            "Welcome to the world.",
            "Golden Relief 2: Golden Opportunity",
            "初めてのセックスで、初めての生中出し…",
            "SLAM!",
        )
        for (text in realFreeText) {
            ScanlatorWatermarkFilter.isScanlatorWatermark(text, label = 2) shouldBe false
        }
    }
}
