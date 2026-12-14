package eu.kanade.tachiyomi.ui.reader.loader

import android.app.Application
import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.database.models.toDomainChapter
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.translation.TranslationManager
import eu.kanade.translation.model.PageTranslationView
import eu.kanade.translation.model.displayImageName
import eu.kanade.translation.model.toDraft
import kotlinx.coroutines.CancellationException
import logcat.LogPriority
import mihon.app.di.globalAppGraph
import mihon.core.archive.archiveReader
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.translation.TranslationPreferences
import tachiyomi.i18n.kmk.KMR

/**
 * Loader used to load a chapter from the downloaded chapters.
 */
internal class DownloadPageLoader(
    private val chapter: ReaderChapter,
    private val manga: Manga,
    private val source: Source,
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
    private val translationManager: TranslationManager = globalAppGraph.translationManager,
    private val translationPreferences: TranslationPreferences = globalAppGraph.translationPreferences,
) : PageLoader() {

    private val context: Application by lazy { globalAppGraph.context as Application }

    private var archivePageLoader: ArchivePageLoader? = null

    override var isLocal: Boolean = true

    override suspend fun getPages(): List<ReaderPage> {
        val dbChapter = chapter.chapter
        val chapterPath = downloadProvider.findChapterDir(
            dbChapter.name,
            dbChapter.scanlator,
            dbChapter.url,
            // SY -->
            manga.ogTitle,
            // SY <--
            source,
        )
        val translations = dbChapter.id?.let {
            translationManager.getChapterTranslationForReader(
                it,
                chapter.chapter.name,
                chapter.chapter.scanlator,
                manga.title,
                source,
            )
        } ?: translationManager.getChapterTranslation(
            chapter.chapter.name,
            chapter.chapter.scanlator,
            manga.title,
            source,
        )
        return if (chapterPath?.isFile == true) {
            getPagesFromArchive(chapterPath, translations)
        } else {
            getPagesFromDirectory(translations)
        }
    }

    override fun recycle() {
        super.recycle()
        archivePageLoader?.recycle()
    }

    private suspend fun getPagesFromArchive(
        file: UniFile,
        translations: Map<String, PageTranslationView>,
    ): List<ReaderPage> {
        val loader = try {
            ArchivePageLoader(
                file.archiveReader(context),
                translations,
                ::resolveTranslatedStream,
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logcat(LogPriority.ERROR, e) { "Downloaded chapter archive failed to open: ${file.filePath ?: file.uri}" }
            throw Exception(
                context.stringResource(KMR.strings.download_archive_unreadable_error, e.message ?: "unreadable archive"),
                e,
            )
        }
        archivePageLoader = loader
        return loader.getPages()
    }

    private fun getPagesFromDirectory(
        translations: Map<String, PageTranslationView>,
    ): List<ReaderPage> {
        val pages = downloadManager.buildPageList(source, manga, chapter.chapter.toDomainChapter()!!)
        return pages.map { page ->
            val fileName = page.uri?.lastPathSegment?.substringAfterLast('/')
            val pageTranslation = fileName?.let { translations[it] }
            val translated = pageTranslation?.let(::resolveTranslatedStream)
            ReaderPage(
                index = page.index,
                url = page.url,
                imageUrl = page.imageUrl,
                stream = {
                    context.contentResolver.openInputStream(page.uri ?: Uri.EMPTY)
                        ?: throw java.io.IOException("Cannot open file for downloaded page: $fileName")
                },
            ).apply {
                sourceFileName = fileName
                translation = pageTranslation?.toDraft()
                if (translated != null) {
                    translatedStream = translated
                    showTranslatedImage = true
                }
                status = Page.State.Ready
            }
        }
    }

    fun resolveTranslatedStream(pageTranslation: PageTranslationView): (() -> java.io.InputStream)? {
        val displayImageName = pageTranslation.displayImageName(
            translationPreferences.translationColorizationEnabled().get(),
        )
        if (displayImageName != null) {
            return translationManager.getCleanedImageStream(
                manga.title,
                source,
                chapter.chapter.name,
                chapter.chapter.scanlator,
                displayImageName,
                pageKey = pageTranslation.sourceFileName,
                mangaId = manga.id,
                chapterId = chapter.chapter.id,
            )
        }
        return null
    }

    override suspend fun loadPage(page: ReaderPage) {
        archivePageLoader?.loadPage(page)
    }
}
