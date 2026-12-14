package eu.kanade.translation.engines.translator.providers

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class NmtTextPreprocessorTest {

    @Test
    fun `converts ALL-CAPS comic English into clean sentence case while keeping I honorifics and acronyms`() {
        NmtTextPreprocessor.prepareForNmt(
            "IF YOU EVER FEEL ANYTHING WEIRD, PLEASE LET ME KNOW.",
            "en",
        ) shouldBe "If you ever feel anything weird, please let me know."

        NmtTextPreprocessor.prepareForNmt(
            "MISS FREYA TOLD ME TO SUPPORT YOU TO THE BEST OF MY ABILITY.",
            "en",
        ) shouldBe "Miss Freya told me to support you to the best of my ability."

        NmtTextPreprocessor.prepareForNmt(
            "IT IS KIND OF YOU TO BUY THIS OLD LADY A DRINK, BUT… I COME TO THIS PLACE TO DRINK ALONE, ALRIGHT?",
            "en",
        ) shouldBe "It is kind of you to buy this old lady a drink, but… I come to this place to drink alone, alright?"

        NmtTextPreprocessor.prepareForNmt(
            "I'M OK! MRS. RACHEL WATCHED TV WITH ME.",
            "en",
        ) shouldBe "I'm OK! Mrs. Rachel watched TV with me."

        // Verb "miss" followed by pronoun must not be mis-capitalized as an honorific.
        NmtTextPreprocessor.prepareForNmt(
            "I REALLY MISS YOU SO MUCH!",
            "en",
        ) shouldBe "I really miss you so much!"
    }

    @Test
    fun `joins wrapped multi-line bubble prose while preserving paragraphs and stutter hyphens`() {
        NmtTextPreprocessor.prepareForNmt(
            "W-woah! Are\nyou kidding me?\nWhat kind of\njob do you do?",
            "en",
        ) shouldBe "W-woah! Are you kidding me? What kind of job do you do?"

        NmtTextPreprocessor.prepareForNmt(
            "This is some-\nthing great.\n\nSecond paragraph.",
            "en",
        ) shouldBe "This is something great.\n\nSecond paragraph."
    }

    @Test
    fun `leaves short SFX mixed-case prose and normal CJK text untouched while splitting fused JA screams`() {
        NmtTextPreprocessor.prepareForNmt("SLAM!", "en") shouldBe "SLAM!"
        NmtTextPreprocessor.prepareForNmt("Doug Maston (25), my brother", "en") shouldBe "Doug Maston (25), my brother"
        NmtTextPreprocessor.prepareForNmt("初めての体験です。\n二行目。", "ja") shouldBe "初めての体験です。\n二行目。"
        NmtTextPreprocessor.prepareForNmt(
            "別の日に。「ぐっ……うう…!!うぐうう…!!数日前からは卵巣とクリトリスを改造されている。",
            "ja",
        ) shouldBe "別の日に。「ぐっ…うう…!!\nうぐうう…!!\n数日前からは卵巣とクリトリスを改造されている。"
    }
}
