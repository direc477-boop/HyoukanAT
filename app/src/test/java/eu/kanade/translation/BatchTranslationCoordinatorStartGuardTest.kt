package eu.kanade.translation

import android.content.Context
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.translation.coordinator.BatchTranslationCoordinator
import eu.kanade.translation.coordinator.InMemorySharedPreferences
import eu.kanade.translation.coordinator.TranslationQueueStore
import eu.kanade.translation.coordinator.TranslationSessionCoordinator
import eu.kanade.translation.coordinator.TranslationSessionState
import eu.kanade.translation.model.TextRecognizerLanguage
import eu.kanade.translation.model.TextTranslatorLanguage
import eu.kanade.translation.model.Translation
import eu.kanade.translation.persistence.ChapterTranslationStore
import eu.kanade.translation.persistence.TranslationFileProvider
import eu.kanade.translation.processing.TranslationProcessor
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.Preference
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.translation.TranslationEngineCategory
import tachiyomi.domain.translation.TranslationPreferences
import java.lang.reflect.Field
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression guards for batch start admission:
 * - a generic queue start must not resurrect an ERROR-restored queue entry
 *   (restore work resumes only through an explicit per-chapter request);
 * - an admission for a chapter whose batch is still in flight must be a no-op
 *   for the running work â€” exactly ONE concurrent batch schedule (two live
 *   schedules for one chapter make each store generation advance cancel the
 *   prior run; observed on device as back-to-back `schedule_start` events for
 *   the same chapter with `outcome=cancelled`).
 */
class BatchTranslationCoordinatorStartGuardTest {

    private val chapterId = 21L
    private val chapter = mockk<Chapter>(relaxed = true) {
        every { id } returns chapterId
        every { name } returns "Chapter 21"
        every { scanlator } returns null
    }
    private val manga = mockk<Manga>(relaxed = true) {
        every { id } returns 2L
        every { title } returns "fixture"
        every { source } returns 1L
    }
    private val source = mockk<HttpSource>(relaxed = true)

    private val context = mockk<Context> {
        every { getSharedPreferences(any(), any()) } returns InMemorySharedPreferences()
    }
    private val provider = mockk<TranslationFileProvider>(relaxed = true)
    private val downloadProvider = mockk<DownloadProvider>(relaxed = true)
    private val sourceManager = mockk<SourceManager>(relaxed = true)
    private val preferences = mockk<TranslationPreferences>(relaxed = true)
    private val processor = mockk<TranslationProcessor>(relaxed = true)
    private var storeResolver: suspend (Translation) -> eu.kanade.translation.persistence.ChapterTranslationStore? = { null }

    private fun translatorWithQueue(
        queue: List<Translation>,
        sessionCoordinator: TranslationSessionCoordinator? = null,
    ): BatchTranslationCoordinator {
        val translator = BatchTranslationCoordinator(
            context,
            provider,
            downloadProvider,
            sourceManager,
            preferences,
            TranslationQueueStore(context),
            processor,
            pageOperation = mockk(relaxed = true),
            resolveStore = { storeResolver(it) },
            batchTrackerFactory = { _, _, _ -> null },
            sessionCoordinator = sessionCoordinator,
        )
        // queueState is bound to the constructor-time _queueState instance, so
        // the injected flow must replace BOTH fields to be visible to start().
        val flow = MutableStateFlow(queue)
        setField(translator, "_queueState", flow)
        setField(translator, "queueState", flow.asStateFlow())
        return translator
    }

    private fun translation(status: Translation.State) =
        Translation(source, manga, chapter).also { it.status = status }

    /**
     * Every batch "runs" by first entering the store resolver â€” the same
     * position the pipeline occupies before its generation is advanced. The
     * resolver holds its callback until released, so a cancelled-but-unwinding
     * batch stays in flight exactly like a mid-run uncancellable native call.
     */
    private fun stubInFlightResolver(
        concurrent: AtomicInteger,
        maxConcurrent: AtomicInteger,
        resolverEntered: CompletableDeferred<Unit>? = null,
        resolverRelease: CompletableDeferred<Unit>? = null,
    ) {
        storeResolver = {
            val now = concurrent.incrementAndGet()
            maxConcurrent.updateAndGet { previous -> maxOf(previous, now) }
            try {
                resolverEntered?.complete(Unit)
                resolverRelease?.let { release -> runBlocking { withTimeout(5_000) { release.await() } } }
            } finally {
                concurrent.decrementAndGet()
            }
            null
        }
        // Fast ERROR exit after the resolver: no artifact directory resolves,
        // and no chapter dir means the typed pre-pipeline failure exit.
        every { provider.findMangaDir(any(), any()) } returns null
        every { downloadProvider.findChapterDir(any(), any(), any(), any(), any()) } returns null
    }

    private fun translationJob(translator: BatchTranslationCoordinator): Job =
        readField(translator, "translationJob") as Job

    private fun awaitJobs(vararg jobs: Job) {
        runBlocking {
            withTimeout(5_000) {
                jobs.forEach { it.join() }
            }
        }
    }

    @Test
    fun `generic queue start does not resurrect an ERROR entry`() {
        val translation = translation(Translation.State.ERROR)
        val translator = translatorWithQueue(listOf(translation))

        translator.start() shouldBe false
        translator.isRunning shouldBe false
        translation.status shouldBe Translation.State.ERROR
    }

    @Test
    fun `generic queue start still admits a plain QUEUE entry`() {
        stubInFlightResolver(AtomicInteger(), AtomicInteger())
        val translation = translation(Translation.State.QUEUE)
        val translator = translatorWithQueue(listOf(translation))

        translator.start() shouldBe true
        awaitJobs(translationJob(translator))
        translator.isRunning shouldBe false
        translation.status shouldBe Translation.State.ERROR
    }

    @Test
    fun `re-clicking colorize chapter rearms a stopped entry for resume`() {
        // The reported recovery path: a colorize run that stopped leaves its
        // queue entry ERROR; tapping "Colorize chapter" again must re-arm that
        // same entry as a runnable COLORIZE-ONLY run.
        every { sourceManager.get(any()) } returns source
        val stopped = translation(Translation.State.ERROR)
        val translator = translatorWithQueue(listOf(stopped))

        translator.queueChapter(manga, chapter, colorizeOnly = true)

        val entry = translator.queuedTranslationOrNull(chapterId)!!
        entry.status shouldBe Translation.State.QUEUE
        entry.colorizeOnly shouldBe true
    }

    @Test
    fun `re-arming a stopped entry adopts the caller's latest run mode`() {
        every { sourceManager.get(any()) } returns source
        val stoppedColorize = translation(Translation.State.ERROR).also { it.colorizeOnly = true }
        val translator = translatorWithQueue(listOf(stoppedColorize))
        // A plain translation re-request resolves the language config; valid
        // entries keep queueChapter on its happy path (AI category skips the
        // MLKit language gate).
        every { preferences.translateFromLanguage() } returns preferenceOf(TextRecognizerLanguage.CHINESE.name)
        every { preferences.translateToLanguage() } returns preferenceOf(TextTranslatorLanguage.ENGLISH.name)
        every { preferences.translationEngineCategory() } returns preferenceOf(TranslationEngineCategory.AI_MODEL)

        translator.queueChapter(manga, chapter)

        val entry = translator.queuedTranslationOrNull(chapterId)!!
        entry.status shouldBe Translation.State.QUEUE
        entry.colorizeOnly shouldBe false
    }

    private inline fun <reified T> preferenceOf(value: T): Preference<T> = mockk {
        every { get() } returns value
    }

    @Test
    fun `stop releases batch ownership after the queue reaches terminal states`() {
        val sessions = TranslationSessionCoordinator()
        sessions.requestBatchSession(setOf(chapterId))
        val translator = translatorWithQueue(
            queue = listOf(translation(Translation.State.TRANSLATED)),
            sessionCoordinator = sessions,
        )

        translator.stop()

        sessions.state.value shouldBe TranslationSessionState.IDLE
    }

    @Test
    fun `overlapping admissions while a batch is in flight schedule exactly one concurrent batch`() {
        val concurrent = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val resolverEntered = CompletableDeferred<Unit>()
        val resolverRelease = CompletableDeferred<Unit>()
        stubInFlightResolver(concurrent, maxConcurrent, resolverEntered, resolverRelease)
        val translation = translation(Translation.State.QUEUE)
        val translator = translatorWithQueue(listOf(translation))

        translator.start() shouldBe true
        runBlocking {
            withTimeout(5_000) { resolverEntered.await() }
        }
        val firstJob = translationJob(translator)

        // Overlapping admission for the SAME chapter while batch #1 is still
        // in flight (the device idiom: pause cancels the translator job, the
        // next admission re-admits the queued entry while the previous batch
        // coroutine has not unwound yet).
        translator.pause()
        translator.start()
        val restartedJob = translationJob(translator)

        resolverRelease.complete(Unit)
        awaitJobs(firstJob, restartedJob)
        translator.isRunning shouldBe false
        concurrent.get() shouldBe 0
        maxConcurrent.get() shouldBe 1
        translation.status shouldBe Translation.State.ERROR
    }

    private fun setField(target: Any, fieldName: String, value: Any) {
        var cls: Class<*>? = target.javaClass
        while (cls != null) {
            try {
                val field: Field = cls.getDeclaredField(fieldName)
                field.isAccessible = true
                field.set(target, value)
                return
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            }
        }
        throw NoSuchFieldException("Field $fieldName not found on ${target.javaClass}")
    }

    private fun readField(target: Any, fieldName: String): Any {
        var cls: Class<*>? = target.javaClass
        while (cls != null) {
            try {
                val field: Field = cls.getDeclaredField(fieldName)
                field.isAccessible = true
                return field.get(target)
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            }
        }
        throw NoSuchFieldException("Field $fieldName not found on ${target.javaClass}")
    }
}
