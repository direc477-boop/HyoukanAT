package eu.kanade.translation.processing

import android.graphics.Bitmap
import eu.kanade.translation.engines.translator.TextTranslator
import eu.kanade.translation.engines.vision.ocr.PageRecognitionEngine
import eu.kanade.translation.model.PageTranslation
import eu.kanade.translation.model.StageStatus
import eu.kanade.translation.model.TranslationBlock
import eu.kanade.translation.model.toPublishedPage
import eu.kanade.translation.persistence.ChapterTranslationStore
import eu.kanade.translation.processing.DecodedPage
import eu.kanade.translation.processing.TranslationProcessor
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream

class BatchPageOperationTest {

    private val processor: TranslationProcessor = mockk(relaxed = true) {
        every { activeUpscalingEngine() } returns null
    }
    private val recognitionEngine: PageRecognitionEngine = mockk(relaxed = true)
    private val translator: TextTranslator = mockk(relaxed = true)

    private val coordinator = BatchPageOperation(
        processor = processor,
        recognitionEngineProvider = { recognitionEngine },
        translatorProvider = { translator },
    )

    @Test
    fun `textless page is colorized from its original during the full batch`() = runTest {
        val store: ChapterTranslationStore = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(emptyMap())
        }
        val decoded = DecodedPage(
            bitmap = mockk(relaxed = true),
            sampleSize = 1,
            originalWidth = 800,
            originalHeight = 1200,
            decodeDecision = mockk(relaxed = true),
            sourceBytesSize = 1000L,
            sourceFingerprint = "sha-textless",
        )
        coEvery { processor.decodeImage("p1.jpg", any(), any()) } returns decoded
        val textlessPage = PageTranslation(
            sourceFileName = "p1.jpg",
            blocks = mutableListOf(),
            ocrStatus = StageStatus.READY,
            sourceFingerprint = "sha-textless",
        )
        coEvery { processor.analyze("p1.jpg", any(), any()) } returns textlessPage
        every { processor.activeColorizationEngine() } returns mockk(relaxed = true)

        val progress = coordinator.execute(
            chapterKey = "ch1",
            orderedPageKeys = listOf("p1.jpg"),
            streamProvider = { ByteArrayInputStream(ByteArray(0)) },
            store = store,
            progress = MutableStateFlow(BatchPageOperation.Progress("ch1", 0, 1, "INITIALIZING")),
        )

        progress.isFinished shouldBe true
        // Detection found no text, yet the page still gets colored from its original.
        coVerify(exactly = 1) { processor.colorizeOriginalPage(eq("p1.jpg"), any(), any(), any(), any()) }
    }

    @Test
    fun `textless page with identity-verified colored result is not recolored`() = runTest {
        val prior = PageTranslation(
            sourceFileName = "p1.jpg",
            blocks = mutableListOf(),
            ocrStatus = StageStatus.SKIPPED,
            translationStatus = StageStatus.SKIPPED,
            inpaintStatus = StageStatus.SKIPPED,
            originalImageFallback = true,
            coloredFromOriginal = true,
            coloredImageName = "p1.color.jpg",
            coloringStatus = StageStatus.READY,
            sourceFingerprint = "sha-textless",
        )
        val store: ChapterTranslationStore = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(mapOf("p1.jpg" to prior))
        }
        val decoded = DecodedPage(
            bitmap = mockk(relaxed = true),
            sampleSize = 1,
            originalWidth = 800,
            originalHeight = 1200,
            decodeDecision = mockk(relaxed = true),
            sourceBytesSize = 1000L,
            sourceFingerprint = "sha-textless",
        )
        coEvery { processor.decodeImage("p1.jpg", any(), any()) } returns decoded
        val textlessPage = PageTranslation(
            sourceFileName = "p1.jpg",
            blocks = mutableListOf(),
            ocrStatus = StageStatus.READY,
            sourceFingerprint = "sha-textless",
        )
        coEvery { processor.analyze("p1.jpg", any(), any()) } returns textlessPage
        every { processor.activeColorizationEngine() } returns mockk(relaxed = true)

        val progress = coordinator.execute(
            chapterKey = "ch1",
            orderedPageKeys = listOf("p1.jpg"),
            streamProvider = { ByteArrayInputStream(ByteArray(0)) },
            store = store,
            progress = MutableStateFlow(BatchPageOperation.Progress("ch1", 0, 1, "INITIALIZING")),
        )

        progress.isFinished shouldBe true
        // Same source bytes + valid saved coloring: the engine must NOT rerun.
        coVerify(exactly = 0) { processor.colorizeOriginalPage(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `stale colored result for textless page is recolored`() = runTest {
        val prior = PageTranslation(
            sourceFileName = "p1.jpg",
            blocks = mutableListOf(),
            ocrStatus = StageStatus.SKIPPED,
            translationStatus = StageStatus.SKIPPED,
            inpaintStatus = StageStatus.SKIPPED,
            originalImageFallback = true,
            coloredFromOriginal = true,
            coloredImageName = "p1.color.jpg",
            coloringStatus = StageStatus.READY,
            sourceFingerprint = "sha-old",
        )
        val store: ChapterTranslationStore = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(mapOf("p1.jpg" to prior))
        }
        val decoded = DecodedPage(
            bitmap = mockk(relaxed = true),
            sampleSize = 1,
            originalWidth = 800,
            originalHeight = 1200,
            decodeDecision = mockk(relaxed = true),
            sourceBytesSize = 1000L,
            sourceFingerprint = "sha-new",
        )
        coEvery { processor.decodeImage("p1.jpg", any(), any()) } returns decoded
        val textlessPage = PageTranslation(
            sourceFileName = "p1.jpg",
            blocks = mutableListOf(),
            ocrStatus = StageStatus.READY,
            sourceFingerprint = "sha-new",
        )
        coEvery { processor.analyze("p1.jpg", any(), any()) } returns textlessPage
        every { processor.activeColorizationEngine() } returns mockk(relaxed = true)

        val progress = coordinator.execute(
            chapterKey = "ch1",
            orderedPageKeys = listOf("p1.jpg"),
            streamProvider = { ByteArrayInputStream(ByteArray(0)) },
            store = store,
            progress = MutableStateFlow(BatchPageOperation.Progress("ch1", 0, 1, "INITIALIZING")),
        )

        progress.isFinished shouldBe true
        // The page's bytes changed: the old colored result is stale and must be rerun.
        coVerify(exactly = 1) { processor.colorizeOriginalPage(eq("p1.jpg"), any(), any(), any(), any()) }
    }

    @Test
    fun `text-present page recolors exactly once from the cleaned base, never from the original`() = runTest {
        val store: ChapterTranslationStore = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(emptyMap())
        }
        val decoded = DecodedPage(
            bitmap = mockk(relaxed = true),
            sampleSize = 1,
            originalWidth = 800,
            originalHeight = 1200,
            decodeDecision = mockk(relaxed = true),
            sourceBytesSize = 1000L,
            sourceFingerprint = "sha-text",
        )
        coEvery { processor.decodeImage("p1.jpg", any(), any()) } returns decoded
        val textPage = PageTranslation(
            sourceFileName = "p1.jpg",
            blocks = mutableListOf(createBlock("Hello")),
            ocrStatus = StageStatus.READY,
            sourceFingerprint = "sha-text",
        )
        coEvery { processor.analyze("p1.jpg", any(), any()) } returns textPage
        // Inpaint produces the cleaned base the color stage consumes.
        val cleanedStub: Bitmap = mockk(relaxed = true)
        coEvery { processor.inpaint(any(), any(), any(), any(), any()) } answers {
            (args[2] as PageTranslation).apply {
                cleanedBitmap = cleanedStub
                inpaintStatus = StageStatus.READY
            }
            cleanedStub
        }
        every { processor.activeColorizationEngine() } returns mockk(relaxed = true)

        val progress = coordinator.execute(
            chapterKey = "ch1",
            orderedPageKeys = listOf("p1.jpg"),
            streamProvider = { ByteArrayInputStream(ByteArray(0)) },
            store = store,
            progress = MutableStateFlow(BatchPageOperation.Progress("ch1", 0, 1, "INITIALIZING")),
        )

        progress.isFinished shouldBe true
        // Current contract: the model reruns ONCE, on the CLEANED bitmap
        // (base == the inpainted bitmap, fromOriginal=false) — chroma
        // reuse would flip this contract observably.
        val baseSlot = slot<Bitmap>()
        coVerify(exactly = 1) {
            processor.colorize(eq("p1.jpg"), any(), any(), any(), capture(baseSlot), eq(false))
        }
        baseSlot.captured shouldBe cleanedStub
    }

    private fun createBlock(text: String) = TranslationBlock(
        text = text,
        translation = "",
        width = 100f,
        height = 50f,
        x = 10f,
        y = 10f,
        symHeight = 50f,
        symWidth = 100f,
        angle = 0f,
    )

    @Test
    fun `translateChapter skips translation-ready page without display readiness`() = runTest {
        val completedPage = PageTranslation(
            sourceFileName = "p1.jpg",
            ocrStatus = StageStatus.READY,
            translationStatus = StageStatus.READY,
            inpaintStatus = StageStatus.FAILED,
            blocks = mutableListOf(createBlock("Done").apply { translation = "Translated" }),
        )

        val stateMap = mapOf("p1.jpg" to completedPage.toPublishedPage())
        val store: ChapterTranslationStore = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(stateMap)
        }

        val progress = coordinator.execute(
            chapterKey = "ch1",
            orderedPageKeys = listOf("p1.jpg"),
            streamProvider = { ByteArrayInputStream(ByteArray(0)) },
            store = store,
            progress = MutableStateFlow(BatchPageOperation.Progress("ch1", 0, 1, "INITIALIZING")),
        )

        progress.isFinished shouldBe true
        progress.completedPages shouldBe 1
        progress.totalPages shouldBe 1
        // Since p1.jpg was already complete, analyze is never called!
        coVerify(exactly = 0) { processor.analyze(any(), any(), any()) }
    }

    @Test
    fun `translateChapter runs OCR barrier and translates uncompleted pages`() = runTest {
        val store: ChapterTranslationStore = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(emptyMap())
        }

        val mockBitmap: Bitmap = mockk(relaxed = true)
        val decoded = DecodedPage(
            bitmap = mockBitmap,
            sampleSize = 1,
            originalWidth = 800,
            originalHeight = 1200,
            decodeDecision = mockk(relaxed = true),
            sourceBytesSize = 1000L,
            sourceFingerprint = "sha123",
        )

        coEvery { processor.decodeImage("p1.jpg", any(), any()) } returns decoded
        every { processor.activeUpscalingEngine() } returns null

        val pageWithBlock = PageTranslation(
            sourceFileName = "p1.jpg",
            blocks = mutableListOf(createBlock("Hello")),
            ocrStatus = StageStatus.READY,
        )
        coEvery { processor.analyze("p1.jpg", mockBitmap, recognitionEngine) } returns pageWithBlock

        val progress = coordinator.execute(
            chapterKey = "ch1",
            orderedPageKeys = listOf("p1.jpg"),
            streamProvider = { ByteArrayInputStream(ByteArray(0)) },
            store = store,
            progress = MutableStateFlow(BatchPageOperation.Progress("ch1", 0, 1, "INITIALIZING")),
            inpaintingEnabled = false,
        )

        progress.isFinished shouldBe true
        progress.completedPages shouldBe 1
        progress.totalPages shouldBe 1
        coVerify(exactly = 1) { processor.analyze("p1.jpg", mockBitmap, recognitionEngine) }
        coVerify(exactly = 1) { processor.translateBatch(any(), translator) }
    }

    @Test
    fun `executeColorizeOnly runs upscaling when activeUpscalingEngine is present`() = runTest {
        val store: ChapterTranslationStore = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(emptyMap())
            coEvery { updatePageFromCurrentSnapshot(any(), any(), any()) } returns
                ChapterTranslationStore.PatchResult.Accepted(mockk(relaxed = true))
        }
        val mockBitmap: Bitmap = mockk(relaxed = true)
        val decoded = DecodedPage(
            bitmap = mockBitmap,
            sampleSize = 1,
            originalWidth = 800,
            originalHeight = 1200,
            decodeDecision = mockk(relaxed = true),
            sourceBytesSize = 1000L,
            sourceFingerprint = "sha-color",
        )
        coEvery { processor.decodeImage("p1.jpg", any(), any()) } returns decoded
        every { processor.activeColorizationEngine() } returns mockk(relaxed = true)
        val upscaler: eu.kanade.translation.engines.upscaling.PageUpscalingEngine = mockk(relaxed = true)
        every { processor.activeUpscalingEngine() } returns upscaler
        coEvery { processor.colorize("p1.jpg", any(), any(), any(), any(), true) } answers {
            val page = args[1] as PageTranslation
            page.coloringStatus = StageStatus.READY
            page.coloredBitmap = mockBitmap
            mockBitmap
        }

        val progress = coordinator.execute(
            chapterKey = "ch1",
            orderedPageKeys = listOf("p1.jpg"),
            streamProvider = { ByteArrayInputStream(ByteArray(0)) },
            store = store,
            progress = MutableStateFlow(BatchPageOperation.Progress("ch1", 0, 1, "INITIALIZING")),
            colorizeOnly = true,
        )

        progress.isFinished shouldBe true
        progress.completedPages shouldBe 1
        coVerify(exactly = 1) { processor.upscale("p1.jpg", any(), upscaler, any(), any()) }
        coVerify(exactly = 1) { processor.releasePageBitmaps(any()) }
    }

    @Test
    fun `colorize chapter isolates an upscaling failure and finishes the remaining pages`() = runTest {
        val store: ChapterTranslationStore = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(emptyMap())
            coEvery { updatePageFromCurrentSnapshot(any(), any(), any()) } returns
                ChapterTranslationStore.PatchResult.Accepted(mockk(relaxed = true))
        }
        val bitmap: Bitmap = mockk(relaxed = true)
        coEvery { processor.decodeImage("p1.jpg", any(), any()) } returns DecodedPage(
            bitmap = bitmap,
            sampleSize = 1,
            originalWidth = 800,
            originalHeight = 1200,
            decodeDecision = mockk(relaxed = true),
            sourceBytesSize = 1000L,
            sourceFingerprint = "sha-color",
        )
        coEvery { processor.decodeImage("p2.jpg", any(), any()) } returns DecodedPage(
            bitmap = bitmap,
            sampleSize = 1,
            originalWidth = 800,
            originalHeight = 1200,
            decodeDecision = mockk(relaxed = true),
            sourceBytesSize = 1000L,
            sourceFingerprint = "sha-color-2",
        )
        every { processor.activeColorizationEngine() } returns mockk(relaxed = true)
        val upscaler: eu.kanade.translation.engines.upscaling.PageUpscalingEngine = mockk(relaxed = true)
        every { processor.activeUpscalingEngine() } returns upscaler
        coEvery { processor.colorize("p1.jpg", any(), any(), any(), any(), true) } answers {
            (args[1] as PageTranslation).coloringStatus = StageStatus.READY
            bitmap
        }
        coEvery { processor.colorize("p2.jpg", any(), any(), any(), any(), true) } answers {
            // The engine marks the failure on the page instead of throwing.
            (args[1] as PageTranslation).apply {
                coloringStatus = StageStatus.FAILED
                coloringError = "Out of memory during colorization"
            }
            bitmap
        }
        coEvery { processor.upscale("p1.jpg", any(), upscaler, any(), any()) } throws IllegalStateException("upscaler failed")

        val result = coordinator.execute(
            chapterKey = "ch1",
            orderedPageKeys = listOf("p1.jpg", "p2.jpg"),
            streamProvider = { ByteArrayInputStream(ByteArray(0)) },
            store = store,
            progress = MutableStateFlow(BatchPageOperation.Progress("ch1", 0, 2, "INITIALIZING")),
            colorizeOnly = true,
        )

        // The upscaler failure on p1 no longer aborts the run: the page is
        // committed FAILED and p2 is still colored.
        result.currentStage shouldBe "COMPLETED"
        result.isFinished shouldBe true
        result.error shouldBe null
        coVerify(exactly = 1) { processor.colorize("p2.jpg", any(), any(), any(), any(), true) }
    }

    @Test
    fun `colorize chapter isolates a decode failure and colors the remaining pages`() = runTest {
        val store: ChapterTranslationStore = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(emptyMap())
            coEvery { updatePageFromCurrentSnapshot(any(), any(), any()) } returns
                ChapterTranslationStore.PatchResult.Accepted(mockk(relaxed = true))
        }
        val bitmap: Bitmap = mockk(relaxed = true)
        coEvery { processor.decodeImage("p1.jpg", any(), any()) } returns null
        coEvery { processor.decodeImage("p2.jpg", any(), any()) } returns DecodedPage(
            bitmap = bitmap,
            sampleSize = 1,
            originalWidth = 800,
            originalHeight = 1200,
            decodeDecision = mockk(relaxed = true),
            sourceBytesSize = 1000L,
            sourceFingerprint = "sha-color-2",
        )
        every { processor.activeColorizationEngine() } returns mockk(relaxed = true)
        every { processor.activeUpscalingEngine() } returns null
        coEvery { processor.colorize("p2.jpg", any(), any(), any(), any(), true) } answers {
            (args[1] as PageTranslation).coloringStatus = StageStatus.READY
            bitmap
        }

        val result = coordinator.execute(
            chapterKey = "ch1",
            orderedPageKeys = listOf("p1.jpg", "p2.jpg"),
            streamProvider = { ByteArrayInputStream(ByteArray(0)) },
            store = store,
            progress = MutableStateFlow(BatchPageOperation.Progress("ch1", 0, 2, "INITIALIZING")),
            colorizeOnly = true,
        )

        result.isFinished shouldBe true
        result.error shouldBe null
        // p1's durable state carries the decode failure for the red indicator.
        coVerify(exactly = 1) {
            store.updatePageFromCurrentSnapshot(eq("p1.jpg"), eq("batch:colorize-decode-failed"), any())
        }
        coVerify(exactly = 1) { processor.colorize("p2.jpg", any(), any(), any(), any(), true) }
    }

    @Test
    fun `colorize chapter still stops on a source fetch failure`() = runTest {
        // A streamed page that cannot be fetched is a RUN-LEVEL failure: every
        // remaining page would fail the same way, so the run stops as retryable.
        val store: ChapterTranslationStore = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(emptyMap())
            coEvery { updatePageFromCurrentSnapshot(any(), any(), any()) } returns
                ChapterTranslationStore.PatchResult.Accepted(mockk(relaxed = true))
        }
        every { processor.activeColorizationEngine() } returns mockk(relaxed = true)
        every { processor.activeUpscalingEngine() } returns null

        val result = coordinator.execute(
            chapterKey = "ch1",
            orderedPageKeys = listOf("p1.jpg"),
            streamProvider = { ByteArrayInputStream(ByteArray(0)) },
            store = store,
            progress = MutableStateFlow(BatchPageOperation.Progress("ch1", 0, 1, "INITIALIZING")),
            colorizeOnly = true,
            prepareStream = { throw java.io.IOException("source offline") },
        )

        result.currentStage shouldBe "FAILED"
        result.isFinished shouldBe true
        result.error shouldBe "Failed to fetch page image for p1.jpg during colorize pass: source offline"
    }

    @Test
    fun `staged low-RAM batch runs OCR, Translate, Inpaint, Colorize, and Upscale sequentially and releases each model after its pass`() = runTest {
        val events = mutableListOf<String>()
        val store: ChapterTranslationStore = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(emptyMap())
        }
        val colorizer: eu.kanade.translation.engines.coloring.PageColorizationEngine = mockk(relaxed = true) {
            every { close() } answers { events += "release:colorize" }
        }
        val upscaler: eu.kanade.translation.engines.upscaling.PageUpscalingEngine = mockk(relaxed = true) {
            every { close() } answers { events += "release:upscale" }
        }
        every { processor.activeColorizationEngine() } returns colorizer
        every { processor.activeUpscalingEngine() } returns upscaler
        every { recognitionEngine.releaseDetectionAndOcrSessions() } answers { events += "release:ocr" }
        every { recognitionEngine.releaseInpaintingSessions() } answers { events += "release:inpaint" }
        every { translator.releaseResources() } answers { events += "release:translator" }

        val bmp1: Bitmap = mockk(relaxed = true) {
            every { width } returns 800
            every { height } returns 1200
            every { isRecycled } returns false
        }
        val bmp2: Bitmap = mockk(relaxed = true) {
            every { width } returns 800
            every { height } returns 1200
            every { isRecycled } returns false
        }
        val cleanedBmp: Bitmap = mockk(relaxed = true) {
            every { isRecycled } returns false
        }
        val coloredBmp: Bitmap = mockk(relaxed = true) {
            every { isRecycled } returns false
        }

        coEvery { processor.decodeImage("p1.jpg", any(), any()) } returns DecodedPage(
            bitmap = bmp1,
            sampleSize = 1,
            originalWidth = 800,
            originalHeight = 1200,
            decodeDecision = mockk(relaxed = true),
            sourceBytesSize = 1000L,
            sourceFingerprint = "sha-p1",
        )
        coEvery { processor.decodeImage("p2.jpg", any(), any()) } returns DecodedPage(
            bitmap = bmp2,
            sampleSize = 1,
            originalWidth = 800,
            originalHeight = 1200,
            decodeDecision = mockk(relaxed = true),
            sourceBytesSize = 1000L,
            sourceFingerprint = "sha-p2",
        )

        coEvery { processor.analyze(any(), any(), any()) } answers {
            val key = firstArg<String>()
            events += "ocr:$key"
            PageTranslation(
                sourceFileName = key,
                imgWidth = 800f,
                imgHeight = 1200f,
                blocks = mutableListOf(
                    TranslationBlock(text = "hello $key", width = 100f, height = 40f, x = 10f, y = 10f, symHeight = 20f, symWidth = 20f, angle = 0f),
                ),
                ocrStatus = StageStatus.READY,
            )
        }
        coEvery { processor.translateBatch(any(), any()) } answers {
            val pages = firstArg<MutableMap<String, PageTranslation>>()
            events += "translate:${pages.keys.joinToString("+")}"
            pages.values.forEach { page ->
                page.blocks.forEach { it.translation = "hola ${page.sourceFileName}" }
                page.translationStatus = StageStatus.READY
            }
        }
        coEvery { processor.inpaint(any(), any(), any(), any(), any()) } answers {
            val key = firstArg<String>()
            val page = thirdArg<PageTranslation>()
            events += "inpaint:$key"
            page.cleanedBitmap = cleanedBmp
            page.inpaintStatus = StageStatus.READY
            cleanedBmp
        }
        coEvery { processor.colorize(any(), any(), any(), any(), any(), any()) } answers {
            val key = firstArg<String>()
            val page = secondArg<PageTranslation>()
            events += "colorize:$key"
            page.coloredBitmap = coloredBmp
            page.coloringStatus = StageStatus.READY
            coloredBmp
        }
        coEvery { processor.upscale(any(), any(), any(), any(), any()) } answers {
            val key = firstArg<String>()
            val page = secondArg<PageTranslation>()
            events += "upscale:$key"
            page.upscalingStatus = StageStatus.READY
            coloredBmp
        }

        val result = coordinator.execute(
            chapterKey = "ch-staged",
            orderedPageKeys = listOf("p1.jpg", "p2.jpg"),
            streamProvider = { ByteArrayInputStream(ByteArray(0)) },
            store = store,
            progress = MutableStateFlow(BatchPageOperation.Progress("ch-staged", 0, 2, "INITIALIZING")),
            stagedLowRam = true,
        )

        result.isFinished shouldBe true
        result.currentStage shouldBe "COMPLETED"
        result.completedPages shouldBe 2
        events shouldBe listOf(
            "ocr:p1.jpg",
            "ocr:p2.jpg",
            "release:ocr",
            "translate:p1.jpg+p2.jpg",
            "release:translator",
            "inpaint:p1.jpg",
            "inpaint:p2.jpg",
            "release:inpaint",
            "colorize:p1.jpg",
            "colorize:p2.jpg",
            "release:colorize",
            "upscale:p1.jpg",
            "upscale:p2.jpg",
            "release:upscale",
        )
    }

    @Test
    fun `staged low-RAM batch without colorizer or upscaler finishes after inpaint and releases stages`() = runTest {
        val events = mutableListOf<String>()
        val store: ChapterTranslationStore = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(emptyMap())
        }
        every { processor.activeColorizationEngine() } returns null
        every { processor.activeUpscalingEngine() } returns null
        every { recognitionEngine.releaseDetectionAndOcrSessions() } answers { events += "release:ocr" }
        every { recognitionEngine.releaseInpaintingSessions() } answers { events += "release:inpaint" }
        every { translator.releaseResources() } answers { events += "release:translator" }

        val bmp: Bitmap = mockk(relaxed = true) {
            every { width } returns 800
            every { height } returns 1200
            every { isRecycled } returns false
        }
        coEvery { processor.decodeImage(any(), any(), any()) } returns DecodedPage(
            bitmap = bmp,
            sampleSize = 1,
            originalWidth = 800,
            originalHeight = 1200,
            decodeDecision = mockk(relaxed = true),
            sourceBytesSize = 1000L,
            sourceFingerprint = "sha-p1",
        )
        coEvery { processor.analyze(any(), any(), any()) } answers {
            val key = firstArg<String>()
            events += "ocr:$key"
            PageTranslation(
                sourceFileName = key,
                imgWidth = 800f,
                imgHeight = 1200f,
                blocks = mutableListOf(
                    TranslationBlock(text = "hi", width = 50f, height = 30f, x = 5f, y = 5f, symHeight = 15f, symWidth = 15f, angle = 0f),
                ),
                ocrStatus = StageStatus.READY,
            )
        }
        coEvery { processor.translateBatch(any(), any()) } answers {
            events += "translate"
            firstArg<MutableMap<String, PageTranslation>>().values.forEach {
                it.blocks.forEach { b -> b.translation = "hola" }
                it.translationStatus = StageStatus.READY
            }
        }
        coEvery { processor.inpaint(any(), any(), any(), any(), any()) } answers {
            events += "inpaint:${firstArg<String>()}"
            thirdArg<PageTranslation>().inpaintStatus = StageStatus.READY
            null
        }

        val result = coordinator.execute(
            chapterKey = "ch-staged-basic",
            orderedPageKeys = listOf("p1.jpg", "p2.jpg"),
            streamProvider = { ByteArrayInputStream(ByteArray(0)) },
            store = store,
            progress = MutableStateFlow(BatchPageOperation.Progress("ch-staged-basic", 0, 2, "INITIALIZING")),
            stagedLowRam = true,
        )

        result.isFinished shouldBe true
        result.currentStage shouldBe "COMPLETED"
        events shouldBe listOf(
            "ocr:p1.jpg",
            "ocr:p2.jpg",
            "release:ocr",
            "translate",
            "release:translator",
            "inpaint:p1.jpg",
            "inpaint:p2.jpg",
            "release:inpaint",
        )
    }
}
