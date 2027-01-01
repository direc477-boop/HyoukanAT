package eu.kanade.translation

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Typeface
import android.os.Debug
import android.os.Environment
import android.util.Log
import androidx.core.content.res.ResourcesCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.ui.reader.viewer.TranslationOverlayView
import eu.kanade.translation.engines.inpainting.InpaintingMode
import eu.kanade.translation.engines.rendering.ProductionTextMeasurer
import eu.kanade.translation.engines.rendering.TextLayoutPlanner
import eu.kanade.translation.engines.runtime.onnx.HardwareDiscoveryEngine
import eu.kanade.translation.engines.runtime.onnx.OnnxModelStore
import eu.kanade.translation.engines.translator.providers.GoogleTranslator
import eu.kanade.translation.engines.translator.providers.MLKitTranslator
import eu.kanade.translation.engines.vision.ocr.RoiPageRecognitionEngine
import eu.kanade.translation.engines.vision.segmentation.OnnxBubbleSegmenter
import eu.kanade.translation.model.PageTranslation
import eu.kanade.translation.model.TextRecognizerLanguage
import eu.kanade.translation.model.TextTranslatorLanguage
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.domain.translation.NeuralInpaintModel
import tachiyomi.domain.translation.OcrModel
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile

/**
 * Full on-device matrix benchmark across ALL downloaded titles in /sdcard/Prueba/downloads
 * (2 representative pages per title) on the minified preview APK (app.houri.beta):
 *
 *  - OCR (2 engines): PaddleOCR v6 small vs ML Kit
 *  - Translators (2 engines): ML Kit (On Device) vs Google Translate (EN -> ES)
 *  - Inpainting (3 neural models, InpaintingMode.BALANCE):
 *      Hayai Inpaint Nano vs Manga LaMa FP16 vs AOT-GAN 512 FP16
 *
 * Runs in sequential single-engine phases with explicit close() + GC between phases
 * so GPU/RAM footprint stays realistic and apples-to-apples across all 3 inpainters.
 */
@RunWith(AndroidJUnit4::class)
class FullMatrixAuditTest {

    private data class PageJob(
        val index: Int,
        val titleSlug: String,
        val titleName: String,
        val sourceGroup: String,
        val language: TextRecognizerLanguage,
        val cbzFile: File,
        val entryName: String,
        val pageNumber: Int,
        val totalPagesInCbz: Int,
        val tag: String,
    )

    private data class PageMetrics(
        val job: PageJob,
        var width: Int = 0,
        var height: Int = 0,
        var paddlePage: PageTranslation? = null,
        var paddleAnalyzeMs: Long = 0L,
        var paddleDetectMs: Double = 0.0,
        var paddleSegmentMs: Double = 0.0,
        var paddleOcrMs: Double = 0.0,
        var paddleProvider: String = "",
        var paddlePssMb: Double = 0.0,
        var paddleError: String? = null,
        var mangaOcrAnalyzeMs: Long = 0L,
        var mangaOcrMs: Double = 0.0,
        var mangaOcrBlockCount: Int = 0,
        var mangaOcrEmptyCount: Int = 0,
        var mangaOcrProvider: String = "",
        var mangaOcrPssMb: Double = 0.0,
        var mangaOcrTexts: List<String> = emptyList(),
        var mangaOcrError: String? = null,
        var ocr48pxAnalyzeMs: Long = 0L,
        var ocr48pxMs: Double = 0.0,
        var ocr48pxBlockCount: Int = 0,
        var ocr48pxEmptyCount: Int = 0,
        var ocr48pxProvider: String = "",
        var ocr48pxPssMb: Double = 0.0,
        var ocr48pxTexts: List<String> = emptyList(),
        var ocr48pxError: String? = null,
        var mlkitAnalyzeMs: Long = 0L,
        var mlkitOcrMs: Double = 0.0,
        var mlkitBlockCount: Int = 0,
        var mlkitEmptyCount: Int = 0,
        var mlkitProvider: String = "",
        var mlkitPssMb: Double = 0.0,
        var mlkitOcrTexts: List<String> = emptyList(),
        var mlkitError: String? = null,
        var mlkitTranslateMs: Long = 0L,
        var mlkitTranslateError: String? = null,
        var mlkitTranslations: List<String> = emptyList(),
        var googleTranslateMs: Long = 0L,
        var googleTranslateError: String? = null,
        var googleTranslations: List<String> = emptyList(),
        var hayaiInpaintMs: Long = 0L,
        var hayaiStatus: String = "",
        var hayaiModeUsed: String = "",
        var hayaiPssMb: Double = 0.0,
        var hayaiError: String? = null,
        var lamaInpaintMs: Long = 0L,
        var lamaStatus: String = "",
        var lamaModeUsed: String = "",
        var lamaPssMb: Double = 0.0,
        var lamaError: String? = null,
        var aotInpaintMs: Long = 0L,
        var aotStatus: String = "",
        var aotModeUsed: String = "",
        var aotPssMb: Double = 0.0,
        var aotError: String? = null,
        var renderMs: Long = 0L,
    )

    @Test
    fun runFullMatrixOnAllDownloadedTitles(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val outDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "houri_matrix_audit",
        ).apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }

        val downloadsRoot = File("/sdcard/Prueba/downloads")
        val args = InstrumentationRegistry.getArguments()
        val pagesPerTitleArg = args.getString("pagesPerTitle")?.trim()?.lowercase()
        val pagesPerTitle = when {
            pagesPerTitleArg == null -> 2
            pagesPerTitleArg == "all" -> 0
            else -> pagesPerTitleArg.toIntOrNull() ?: 2
        }
        val tagFileArg = args.getString("tagFile")?.trim()
        val exactTagSet = if (!tagFileArg.isNullOrBlank()) {
            val f = File(tagFileArg)
            if (f.exists()) {
                f.readLines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            } else {
                emptySet()
            }
        } else {
            emptySet()
        }
        val tagFilters = args.getString("tags")
            ?.split(",")
            ?.map { it.trim().lowercase() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        val allDiscoveredJobs = discoverAllTitlePages(downloadsRoot, pagesPerTitle = pagesPerTitle)
        val jobs = when {
            exactTagSet.isNotEmpty() -> allDiscoveredJobs.filter { it.tag in exactTagSet }
            tagFilters.isNotEmpty() -> allDiscoveredJobs.filter { job ->
                tagFilters.any { f ->
                    val fSpace = f.replace('_', ' ')
                    job.tag.lowercase().contains(f) ||
                        job.titleName.lowercase().contains(f) ||
                        job.titleName.lowercase().contains(fSpace) ||
                        job.cbzFile.name.lowercase().contains(f) ||
                        job.cbzFile.name.lowercase().contains(fSpace)
                }
            }
            else -> allDiscoveredJobs
        }
        val sampleTags = selectSampleTags(jobs)
        val saveAllJpegs = args.getString("saveAllJpegs")?.equals("true", ignoreCase = true) == true || jobs.size <= 40
        val skipHayai = args.getString("skipHayai")?.equals("true", ignoreCase = true) == true
        val runMangaOcr = args.getString("runMangaOcr")?.equals("true", ignoreCase = true) == true ||
            jobs.any { it.language == TextRecognizerLanguage.JAPANESE }
        val runOcr48px = args.getString("runOcr48px")?.equals("false", ignoreCase = true) != true
        Log.i(TAG, "Discovered ${jobs.size} page jobs across downloaded titles (pagesPerTitle=$pagesPerTitle, exactTagSet=${exactTagSet.size}, saveAllJpegs=$saveAllJpegs, skipHayai=$skipHayai, runMangaOcr=$runMangaOcr, runOcr48px=$runOcr48px, langs=${jobs.groupingBy { it.language.name }.eachCount()}, sampleTags=${sampleTags.size})")
        val metrics = jobs.map { PageMetrics(it) }
        val metricsByLang = metrics.groupBy { it.job.language }
        val runStart = System.currentTimeMillis()
        var phase1Ms = 0L
        var phase1bMangaOcrMs = 0L
        var phase1cOcr48pxMs = 0L
        var phase2Ms = 0L
        var phase3aMs = 0L
        var phase3bMs = 0L
        var phase4Ms = 0L
        var phase5Ms = 0L

        // =========================================================================
        // PHASE 1: PaddleOCR v6 small (+ optional Hayai Inpaint Nano in BALANCE)
        // =========================================================================
        Log.i(TAG, "=== PHASE 1: PaddleOCR v6 small ${if (skipHayai) "(Hayai skipped)" else "+ Hayai Inpaint Nano (BALANCE)"} ===")
        val phase1Start = System.currentTimeMillis()
        var p1Done = 0
        for ((lang, langMetrics) in metricsByLang) {
            Log.i(TAG, "--- PHASE 1 [$lang]: ${langMetrics.size} pages ---")
            val paddleHayaiEngine = RoiPageRecognitionEngine(
                context = context,
                language = lang,
                ocrModel = OcrModel.PADDLEOCR_V6_SMALL,
                inpaintingMode = if (skipHayai) InpaintingMode.FAST else InpaintingMode.BALANCE,
                neuralInpaintModel = NeuralInpaintModel.AOT_GAN,
            )
            try {
                for (m in langMetrics) {
                    val shouldSaveImg = saveAllJpegs || m.job.tag in sampleTags
                    val working = decodeJobBitmap(m.job) ?: continue
                    m.width = working.width
                    m.height = working.height
                    if (shouldSaveImg) {
                        saveJpeg(working, File(outDir, "${m.job.tag}_orig.jpg"), quality = 88)
                    }
                    try {
                        val t0 = System.currentTimeMillis()
                        val page = paddleHayaiEngine.analyze(working)
                        m.paddleAnalyzeMs = System.currentTimeMillis() - t0
                        m.paddleDetectMs = paddleHayaiEngine.lastDetectMs
                        m.paddleSegmentMs = paddleHayaiEngine.lastSegmentMs
                        m.paddleOcrMs = paddleHayaiEngine.lastOcrMs
                        m.paddleProvider = paddleHayaiEngine.lastProvider
                        m.paddlePssMb = currentPssMb()
                        m.paddlePage = page

                        if (!skipHayai) {
                            val inpaintInput = working.copy(Bitmap.Config.ARGB_8888, true)
                            val tInp0 = System.currentTimeMillis()
                            var cleaned: Bitmap? = null
                            try {
                                val pageCopy = clonePageForInpaint(page)
                                cleaned = paddleHayaiEngine.inpaint(inpaintInput, pageCopy)
                                m.hayaiInpaintMs = System.currentTimeMillis() - tInp0
                                m.hayaiStatus = pageCopy.inpaintStatus.toString()
                                m.hayaiModeUsed = pageCopy.inpaintingModeUsed ?: "null"
                                m.hayaiPssMb = currentPssMb()
                                if (shouldSaveImg) {
                                    saveJpeg(cleaned ?: inpaintInput, File(outDir, "${m.job.tag}_cleaned_hayai.jpg"), quality = 88)
                                }
                            } catch (t: Throwable) {
                                m.hayaiInpaintMs = System.currentTimeMillis() - tInp0
                                m.hayaiError = "${t::class.java.simpleName}: ${t.message}"
                                Log.e(TAG, "Hayai failed on ${m.job.tag}", t)
                            } finally {
                                if (cleaned != null && cleaned !== inpaintInput) cleaned.recycle()
                                inpaintInput.recycle()
                            }
                        } else {
                            m.hayaiStatus = "SKIPPED"
                            m.hayaiModeUsed = "SKIPPED"
                        }
                    } catch (t: Throwable) {
                        m.paddleError = "${t::class.java.simpleName}: ${t.message}"
                        Log.e(TAG, "Paddle analyze failed on ${m.job.tag}", t)
                    } finally {
                        working.recycle()
                    }
                    p1Done++
                    Log.i(TAG, "[P1 $p1Done/${metrics.size}] [$lang] ${m.job.tag} (${m.width}x${m.height}) seg=${m.paddleSegmentMs.toInt()}ms ocr=${m.paddleOcrMs.toInt()}ms hayai=${if (skipHayai) "SKIP" else "${m.hayaiInpaintMs}ms"} blocks=${m.paddlePage?.blocks?.size ?: 0}")
                    if (p1Done % 25 == 0) {
                        writeReport(outDir, jobs, metrics, runStart, System.currentTimeMillis() - phase1Start, phase1bMangaOcrMs, phase1cOcr48pxMs, phase2Ms, phase3aMs, phase3bMs, phase4Ms, phase5Ms, skipHayai)
                    }
                }
            } finally {
                paddleHayaiEngine.close()
            }
            releaseBetweenPhases()
        }
        phase1Ms = System.currentTimeMillis() - phase1Start
        writeReport(outDir, jobs, metrics, runStart, phase1Ms, phase1bMangaOcrMs, phase1cOcr48pxMs, phase2Ms, phase3aMs, phase3bMs, phase4Ms, phase5Ms, skipHayai)

        // =========================================================================
        // PHASE 1B: MangaOCR (Japanese pages only, InpaintingMode.FAST)
        // =========================================================================
        val jaMetrics = metricsByLang[TextRecognizerLanguage.JAPANESE].orEmpty()
        if (runMangaOcr && jaMetrics.isNotEmpty()) {
            Log.i(TAG, "=== PHASE 1B: MangaOCR (JAPANESE, ${jaMetrics.size} pages) ===")
            val phase1bStart = System.currentTimeMillis()
            val mangaOcrEngine = RoiPageRecognitionEngine(
                context = context,
                language = TextRecognizerLanguage.JAPANESE,
                ocrModel = OcrModel.MANGA_OCR_CHARSPOT_V2_SMALL,
                inpaintingMode = InpaintingMode.FAST,
                neuralInpaintModel = NeuralInpaintModel.AOT_GAN,
            )
            try {
                for ((idx, m) in jaMetrics.withIndex()) {
                    val working = decodeJobBitmap(m.job) ?: continue
                    try {
                        val t0 = System.currentTimeMillis()
                        val page = mangaOcrEngine.analyze(working)
                        m.mangaOcrAnalyzeMs = System.currentTimeMillis() - t0
                        m.mangaOcrMs = mangaOcrEngine.lastOcrMs
                        m.mangaOcrBlockCount = page.blocks.size
                        m.mangaOcrEmptyCount = page.blocks.count { it.text.isBlank() }
                        m.mangaOcrProvider = mangaOcrEngine.lastProvider
                        m.mangaOcrPssMb = currentPssMb()
                        m.mangaOcrTexts = page.blocks.map { it.text }
                    } catch (t: Throwable) {
                        m.mangaOcrError = "${t::class.java.simpleName}: ${t.message}"
                        Log.e(TAG, "MangaOCR failed on ${m.job.tag}", t)
                    } finally {
                        working.recycle()
                    }
                    Log.i(TAG, "[P1B ${idx + 1}/${jaMetrics.size}] ${m.job.tag} mangaOcr=${m.mangaOcrMs.toInt()}ms blocks=${m.mangaOcrBlockCount} empty=${m.mangaOcrEmptyCount}")
                    if ((idx + 1) % 25 == 0) {
                        writeReport(outDir, jobs, metrics, runStart, phase1Ms, System.currentTimeMillis() - phase1bStart, phase1cOcr48pxMs, phase2Ms, phase3aMs, phase3bMs, phase4Ms, phase5Ms, skipHayai)
                    }
                }
            } finally {
                mangaOcrEngine.close()
            }
            phase1bMangaOcrMs = System.currentTimeMillis() - phase1bStart
            writeReport(outDir, jobs, metrics, runStart, phase1Ms, phase1bMangaOcrMs, phase1cOcr48pxMs, phase2Ms, phase3aMs, phase3bMs, phase4Ms, phase5Ms, skipHayai)
            releaseBetweenPhases()
        }

        // =========================================================================
        // PHASE 1C: OCR 48px CTC INT8 (per-title language, InpaintingMode.FAST)
        // =========================================================================
        if (runOcr48px && metrics.isNotEmpty()) {
            Log.i(TAG, "=== PHASE 1C: OCR 48px CTC INT8 (${metrics.size} pages) ===")
            val phase1cStart = System.currentTimeMillis()
            var p1cDone = 0
            for ((lang, langMetrics) in metricsByLang) {
                Log.i(TAG, "--- PHASE 1C [$lang]: ${langMetrics.size} pages ---")
                val ctcEngine = RoiPageRecognitionEngine(
                    context = context,
                    language = lang,
                    ocrModel = OcrModel.OCR_48PX_CTC,
                    inpaintingMode = InpaintingMode.FAST,
                    neuralInpaintModel = NeuralInpaintModel.AOT_GAN,
                )
                try {
                    for (m in langMetrics) {
                        val working = decodeJobBitmap(m.job) ?: continue
                        try {
                            val t0 = System.currentTimeMillis()
                            val page = ctcEngine.analyze(working)
                            m.ocr48pxAnalyzeMs = System.currentTimeMillis() - t0
                            m.ocr48pxMs = ctcEngine.lastOcrMs
                            m.ocr48pxBlockCount = page.blocks.size
                            m.ocr48pxEmptyCount = page.blocks.count { it.text.isBlank() }
                            m.ocr48pxProvider = ctcEngine.lastProvider
                            m.ocr48pxPssMb = currentPssMb()
                            m.ocr48pxTexts = page.blocks.map { it.text }
                        } catch (t: Throwable) {
                            m.ocr48pxError = "${t::class.java.simpleName}: ${t.message}"
                            Log.e(TAG, "OCR 48px CTC failed on ${m.job.tag}", t)
                        } finally {
                            working.recycle()
                        }
                        p1cDone++
                        Log.i(TAG, "[P1C $p1cDone/${metrics.size}] [$lang] ${m.job.tag} ocr48px=${m.ocr48pxMs.toInt()}ms blocks=${m.ocr48pxBlockCount} empty=${m.ocr48pxEmptyCount}")
                        if (p1cDone % 25 == 0) {
                            writeReport(outDir, jobs, metrics, runStart, phase1Ms, phase1bMangaOcrMs, System.currentTimeMillis() - phase1cStart, phase2Ms, phase3aMs, phase3bMs, phase4Ms, phase5Ms, skipHayai)
                        }
                    }
                } finally {
                    ctcEngine.close()
                }
                releaseBetweenPhases()
            }
            phase1cOcr48pxMs = System.currentTimeMillis() - phase1cStart
            writeReport(outDir, jobs, metrics, runStart, phase1Ms, phase1bMangaOcrMs, phase1cOcr48pxMs, phase2Ms, phase3aMs, phase3bMs, phase4Ms, phase5Ms, skipHayai)
        }

        // =========================================================================
        // PHASE 2: ML Kit OCR (per-title language, InpaintingMode.FAST)
        // =========================================================================
        Log.i(TAG, "=== PHASE 2: ML Kit OCR ===")
        val phase2Start = System.currentTimeMillis()
        var p2Done = 0
        for ((lang, langMetrics) in metricsByLang) {
            Log.i(TAG, "--- PHASE 2 [$lang]: ${langMetrics.size} pages ---")
            val mlkitOcrEngine = RoiPageRecognitionEngine(
                context = context,
                language = lang,
                ocrModel = OcrModel.MLKIT,
                inpaintingMode = InpaintingMode.FAST,
                neuralInpaintModel = NeuralInpaintModel.AOT_GAN,
            )
            try {
                for (m in langMetrics) {
                    val working = decodeJobBitmap(m.job) ?: continue
                    try {
                        val t0 = System.currentTimeMillis()
                        val page = mlkitOcrEngine.analyze(working)
                        m.mlkitAnalyzeMs = System.currentTimeMillis() - t0
                        m.mlkitOcrMs = mlkitOcrEngine.lastOcrMs
                        m.mlkitBlockCount = page.blocks.size
                        m.mlkitEmptyCount = page.blocks.count { it.text.isBlank() }
                        m.mlkitProvider = mlkitOcrEngine.lastProvider
                        m.mlkitPssMb = currentPssMb()
                        m.mlkitOcrTexts = page.blocks.map { it.text }
                    } catch (t: Throwable) {
                        m.mlkitError = "${t::class.java.simpleName}: ${t.message}"
                        Log.e(TAG, "ML Kit OCR failed on ${m.job.tag}", t)
                    } finally {
                        working.recycle()
                    }
                    p2Done++
                    Log.i(TAG, "[P2 $p2Done/${metrics.size}] [$lang] ${m.job.tag} mlkitOcr=${m.mlkitOcrMs.toInt()}ms blocks=${m.mlkitBlockCount} empty=${m.mlkitEmptyCount}")
                    if (p2Done % 25 == 0) {
                        writeReport(outDir, jobs, metrics, runStart, phase1Ms, phase1bMangaOcrMs, phase1cOcr48pxMs, System.currentTimeMillis() - phase2Start, phase3aMs, phase3bMs, phase4Ms, phase5Ms, skipHayai)
                    }
                }
            } finally {
                mlkitOcrEngine.close()
            }
            releaseBetweenPhases()
        }
        phase2Ms = System.currentTimeMillis() - phase2Start
        writeReport(outDir, jobs, metrics, runStart, phase1Ms, phase1bMangaOcrMs, phase1cOcr48pxMs, phase2Ms, phase3aMs, phase3bMs, phase4Ms, phase5Ms, skipHayai)

        // =========================================================================
        // PHASE 3: Translators (MLKitTranslator vs GoogleTranslator, per-title -> ES)
        // =========================================================================
        Log.i(TAG, "=== PHASE 3A: MLKitTranslator (-> ES) ===")
        val phase3aStart = System.currentTimeMillis()
        for ((lang, langMetrics) in metricsByLang) {
            val mlkitTranslator = MLKitTranslator(
                fromLang = lang,
                toLang = TextTranslatorLanguage.SPANISH_CASTILIAN,
            )
            try {
                for (m in langMetrics) {
                    val basePage = m.paddlePage ?: continue
                    val pageCopy = clonePageForTranslation(basePage)
                    val t0 = System.currentTimeMillis()
                    try {
                        mlkitTranslator.translatePage(m.job.entryName, pageCopy)
                        m.mlkitTranslateMs = System.currentTimeMillis() - t0
                        m.mlkitTranslations = pageCopy.blocks.map { it.translation }
                    } catch (t: Throwable) {
                        m.mlkitTranslateMs = System.currentTimeMillis() - t0
                        m.mlkitTranslateError = "${t::class.java.simpleName}: ${t.message}"
                        Log.e(TAG, "MLKit translate failed on ${m.job.tag}", t)
                    }
                }
            } finally {
                mlkitTranslator.close()
            }
        }
        phase3aMs = System.currentTimeMillis() - phase3aStart

        Log.i(TAG, "=== PHASE 3B: GoogleTranslator (-> ES) ===")
        val phase3bStart = System.currentTimeMillis()
        val googleDelayMs = when {
            metrics.size > 200 -> 500L
            metrics.size > 40 -> 350L
            else -> 250L
        }
        var p3bDone = 0
        for ((lang, langMetrics) in metricsByLang) {
            val googleTranslator = GoogleTranslator(
                fromLang = lang,
                toLang = TextTranslatorLanguage.SPANISH_CASTILIAN,
            )
            try {
                for (m in langMetrics) {
                    val basePage = m.paddlePage ?: continue
                    p3bDone++
                    if (basePage.blocks.isEmpty()) continue
                    val pageCopy = clonePageForTranslation(basePage)
                    val t0 = System.currentTimeMillis()
                    try {
                        googleTranslator.translatePage(m.job.entryName, pageCopy)
                        m.googleTranslateMs = System.currentTimeMillis() - t0
                        m.googleTranslations = pageCopy.blocks.map { it.translation }
                    } catch (t: Throwable) {
                        m.googleTranslateMs = System.currentTimeMillis() - t0
                        m.googleTranslateError = "${t::class.java.simpleName}: ${t.message}"
                        Log.e(TAG, "Google translate failed on ${m.job.tag}", t)
                    }
                    if (p3bDone < metrics.size) {
                        delay(googleDelayMs)
                    }
                    if (p3bDone % 25 == 0) {
                        writeReport(outDir, jobs, metrics, runStart, phase1Ms, phase1bMangaOcrMs, phase1cOcr48pxMs, phase2Ms, phase3aMs, System.currentTimeMillis() - phase3bStart, phase4Ms, phase5Ms, skipHayai)
                    }
                }
            } finally {
                googleTranslator.close()
            }
        }
        phase3bMs = System.currentTimeMillis() - phase3bStart
        writeReport(outDir, jobs, metrics, runStart, phase1Ms, phase1bMangaOcrMs, phase1cOcr48pxMs, phase2Ms, phase3aMs, phase3bMs, phase4Ms, phase5Ms, skipHayai)

        // =========================================================================
        // PHASE 4: Manga LaMa FP16 (BALANCE, apples-to-apples on Phase 1 PageTranslation)
        // =========================================================================
        Log.i(TAG, "=== PHASE 4: Manga LaMa FP16 (BALANCE) ===")
        val phase4Start = System.currentTimeMillis()
        val lamaEngine = RoiPageRecognitionEngine(
            context = context,
            language = TextRecognizerLanguage.ENGLISH,
            ocrModel = OcrModel.MLKIT,
            inpaintingMode = InpaintingMode.BALANCE,
            neuralInpaintModel = NeuralInpaintModel.LAMA_LITERT_GPU,
        )
        try {
            for ((idx, m) in metrics.withIndex()) {
                val basePage = m.paddlePage ?: continue
                val working = decodeJobBitmap(m.job) ?: continue
                val pageCopy = clonePageForInpaint(basePage)
                val shouldSaveImg = saveAllJpegs || m.job.tag in sampleTags
                val t0 = System.currentTimeMillis()
                var cleaned: Bitmap? = null
                try {
                    cleaned = lamaEngine.inpaint(working, pageCopy)
                    m.lamaInpaintMs = System.currentTimeMillis() - t0
                    m.lamaStatus = pageCopy.inpaintStatus.toString()
                    m.lamaModeUsed = pageCopy.inpaintingModeUsed ?: "null"
                    m.lamaPssMb = currentPssMb()
                    if (shouldSaveImg) {
                        saveJpeg(cleaned ?: working, File(outDir, "${m.job.tag}_cleaned_lama.jpg"), quality = 88)
                    }
                } catch (t: Throwable) {
                    m.lamaInpaintMs = System.currentTimeMillis() - t0
                    m.lamaError = "${t::class.java.simpleName}: ${t.message}"
                    Log.e(TAG, "LaMa failed on ${m.job.tag}", t)
                } finally {
                    if (cleaned != null && cleaned !== working) cleaned.recycle()
                    working.recycle()
                }
                Log.i(TAG, "[P4 ${idx + 1}/${metrics.size}] ${m.job.tag} lama=${m.lamaInpaintMs}ms mode=${m.lamaModeUsed} pss=${m.lamaPssMb.toInt()}MB")
                if ((idx + 1) % 25 == 0) {
                    writeReport(outDir, jobs, metrics, runStart, phase1Ms, phase1bMangaOcrMs, phase1cOcr48pxMs, phase2Ms, phase3aMs, phase3bMs, System.currentTimeMillis() - phase4Start, phase5Ms, skipHayai)
                }
            }
        } finally {
            lamaEngine.close()
        }
        phase4Ms = System.currentTimeMillis() - phase4Start
        writeReport(outDir, jobs, metrics, runStart, phase1Ms, phase1bMangaOcrMs, phase1cOcr48pxMs, phase2Ms, phase3aMs, phase3bMs, phase4Ms, phase5Ms, skipHayai)
        releaseBetweenPhases()

        // =========================================================================
        // PHASE 5: AOT-GAN 512 FP16 (BALANCE, apples-to-apples on Phase 1 PageTranslation)
        // =========================================================================
        Log.i(TAG, "=== PHASE 5: AOT-GAN 512 FP16 (BALANCE) ===")
        val phase5Start = System.currentTimeMillis()
        val aotEngine = RoiPageRecognitionEngine(
            context = context,
            language = TextRecognizerLanguage.ENGLISH,
            ocrModel = OcrModel.MLKIT,
            inpaintingMode = InpaintingMode.BALANCE,
            neuralInpaintModel = NeuralInpaintModel.AOT_GAN,
        )
        try {
            for ((idx, m) in metrics.withIndex()) {
                val basePage = m.paddlePage ?: continue
                val working = decodeJobBitmap(m.job) ?: continue
                val pageCopy = clonePageForInpaint(basePage)
                val shouldSaveImg = saveAllJpegs || m.job.tag in sampleTags
                val t0 = System.currentTimeMillis()
                var cleaned: Bitmap? = null
                try {
                    cleaned = aotEngine.inpaint(working, pageCopy)
                    m.aotInpaintMs = System.currentTimeMillis() - t0
                    m.aotStatus = pageCopy.inpaintStatus.toString()
                    m.aotModeUsed = pageCopy.inpaintingModeUsed ?: "null"
                    m.aotPssMb = currentPssMb()
                    if (shouldSaveImg) {
                        saveJpeg(cleaned ?: working, File(outDir, "${m.job.tag}_cleaned_aot.jpg"), quality = 88)
                    }
                } catch (t: Throwable) {
                    m.aotInpaintMs = System.currentTimeMillis() - t0
                    m.aotError = "${t::class.java.simpleName}: ${t.message}"
                    Log.e(TAG, "AOT failed on ${m.job.tag}", t)
                } finally {
                    if (cleaned != null && cleaned !== working) cleaned.recycle()
                    working.recycle()
                }
                Log.i(TAG, "[P5 ${idx + 1}/${metrics.size}] ${m.job.tag} aot=${m.aotInpaintMs}ms mode=${m.aotModeUsed} pss=${m.aotPssMb.toInt()}MB")
                if ((idx + 1) % 25 == 0) {
                    writeReport(outDir, jobs, metrics, runStart, phase1Ms, phase1bMangaOcrMs, phase1cOcr48pxMs, phase2Ms, phase3aMs, phase3bMs, phase4Ms, System.currentTimeMillis() - phase5Start, skipHayai)
                }
            }
        } finally {
            aotEngine.close()
        }
        phase5Ms = System.currentTimeMillis() - phase5Start
        writeReport(outDir, jobs, metrics, runStart, phase1Ms, phase1bMangaOcrMs, phase1cOcr48pxMs, phase2Ms, phase3aMs, phase3bMs, phase4Ms, phase5Ms, skipHayai)

        // =========================================================================
        // PHASE 6: Render final translated overlays (Hayai+Google/MLKit, LaMa, AOT)
        // =========================================================================
        Log.i(TAG, "=== PHASE 6: Rendering final overlays ===")
        val typeface = ResourcesCompat.getFont(context, R.font.comic_neue_bold)?.let {
            Typeface.create(it, Typeface.BOLD)
        } ?: Typeface.DEFAULT_BOLD
        val measurer = ProductionTextMeasurer.create(typeface)

        for (m in metrics) {
            val basePage = m.paddlePage ?: continue
            val preferredTranslations = when {
                m.googleTranslations.size == basePage.blocks.size && m.googleTranslateError == null -> m.googleTranslations
                m.mlkitTranslations.size == basePage.blocks.size -> m.mlkitTranslations
                else -> basePage.blocks.map { it.text }
            }
            val blocksForRender = basePage.blocks.mapIndexed { idx, b ->
                b.copy(translation = preferredTranslations.getOrElse(idx) { b.text })
            }
            val tRender0 = System.currentTimeMillis()
            val layouts = TextLayoutPlanner.plan(
                blocksForRender,
                m.width.toFloat(),
                m.height.toFloat(),
                1,
                false,
                measurer,
            )
            val overlay = TranslationOverlayView(context)
            overlay.bindLayoutsForTest(layouts, m.width, m.height)
            for (suffix in listOfNotNull("hayai".takeIf { !skipHayai }, "lama", "aot")) {
                val cleanedFile = File(outDir, "${m.job.tag}_cleaned_$suffix.jpg")
                if (!cleanedFile.exists()) continue
                val bmp = BitmapFactory.decodeFile(cleanedFile.absolutePath) ?: continue
                val mutable = bmp.copy(Bitmap.Config.ARGB_8888, true)
                bmp.recycle()
                try {
                    val canvas = Canvas(mutable)
                    overlay.drawLayoutsForTest(canvas)
                    saveJpeg(mutable, File(outDir, "${m.job.tag}_final_$suffix.jpg"), quality = 88)
                } finally {
                    mutable.recycle()
                }
            }
            m.renderMs = System.currentTimeMillis() - tRender0
        }

        // =========================================================================
        // WRITE FINAL JSON REPORT
        // =========================================================================
        writeReport(outDir, jobs, metrics, runStart, phase1Ms, phase1bMangaOcrMs, phase1cOcr48pxMs, phase2Ms, phase3aMs, phase3bMs, phase4Ms, phase5Ms, skipHayai)
        Log.i(TAG, "FullMatrixAuditTest finished in ${(System.currentTimeMillis() - runStart) / 1000.0}s")
        Unit
    }

    private fun writeReport(
        outDir: File,
        jobs: List<PageJob>,
        metrics: List<PageMetrics>,
        runStart: Long,
        phase1Ms: Long,
        phase1bMangaOcrMs: Long,
        phase1cOcr48pxMs: Long,
        phase2Ms: Long,
        phase3aMs: Long,
        phase3bMs: Long,
        phase4Ms: Long,
        phase5Ms: Long,
        skipHayai: Boolean = false,
    ) {
        val pagesArr = JSONArray()
        for (m in metrics) {
            val basePage = m.paddlePage
            val paddleBlocksArr = JSONArray()
            if (basePage != null) {
                basePage.blocks.forEachIndexed { idx, b ->
                    paddleBlocksArr.put(
                        JSONObject()
                            .put("label", b.label)
                            .put("box", JSONArray(listOf(b.x.toInt(), b.y.toInt(), (b.x + b.width).toInt(), (b.y + b.height).toInt())))
                            .put("paddleOcr", b.text)
                            .put("mlkitTranslation", m.mlkitTranslations.getOrElse(idx) { "" })
                            .put("googleTranslation", m.googleTranslations.getOrElse(idx) { "" }),
                    )
                }
            }
            val mlkitTextsArr = JSONArray()
            m.mlkitOcrTexts.forEach { mlkitTextsArr.put(it) }
            val mangaOcrTextsArr = JSONArray()
            m.mangaOcrTexts.forEach { mangaOcrTextsArr.put(it) }
            val ocr48pxTextsArr = JSONArray()
            m.ocr48pxTexts.forEach { ocr48pxTextsArr.put(it) }

            pagesArr.put(
                JSONObject()
                    .put("tag", m.job.tag)
                    .put("titleSlug", m.job.titleSlug)
                    .put("titleName", m.job.titleName)
                    .put("sourceGroup", m.job.sourceGroup)
                    .put("language", m.job.language.name)
                    .put("cbz", m.job.cbzFile.name)
                    .put("entry", m.job.entryName)
                    .put("pageNumber", m.job.pageNumber)
                    .put("totalPagesInCbz", m.job.totalPagesInCbz)
                    .put("width", m.width)
                    .put("height", m.height)
                    .put(
                        "paddle",
                        JSONObject()
                            .put("analyzeMs", m.paddleAnalyzeMs)
                            .put("detectMs", m.paddleDetectMs)
                            .put("segmentMs", m.paddleSegmentMs)
                            .put("ocrMs", m.paddleOcrMs)
                            .put("blockCount", basePage?.blocks?.size ?: 0)
                            .put("emptyOcrCount", basePage?.blocks?.count { it.text.isBlank() } ?: 0)
                            .put("provider", m.paddleProvider)
                            .put("pssMb", m.paddlePssMb)
                            .put("error", m.paddleError ?: JSONObject.NULL),
                    )
                    .put(
                        "mangaOcr",
                        JSONObject()
                            .put("analyzeMs", m.mangaOcrAnalyzeMs)
                            .put("ocrMs", m.mangaOcrMs)
                            .put("blockCount", m.mangaOcrBlockCount)
                            .put("emptyOcrCount", m.mangaOcrEmptyCount)
                            .put("provider", m.mangaOcrProvider)
                            .put("pssMb", m.mangaOcrPssMb)
                            .put("error", m.mangaOcrError ?: JSONObject.NULL)
                            .put("texts", mangaOcrTextsArr),
                    )
                    .put(
                        "ocr48px",
                        JSONObject()
                            .put("analyzeMs", m.ocr48pxAnalyzeMs)
                            .put("ocrMs", m.ocr48pxMs)
                            .put("blockCount", m.ocr48pxBlockCount)
                            .put("emptyOcrCount", m.ocr48pxEmptyCount)
                            .put("provider", m.ocr48pxProvider)
                            .put("pssMb", m.ocr48pxPssMb)
                            .put("error", m.ocr48pxError ?: JSONObject.NULL)
                            .put("texts", ocr48pxTextsArr),
                    )
                    .put(
                        "mlkitOcr",
                        JSONObject()
                            .put("analyzeMs", m.mlkitAnalyzeMs)
                            .put("ocrMs", m.mlkitOcrMs)
                            .put("blockCount", m.mlkitBlockCount)
                            .put("emptyOcrCount", m.mlkitEmptyCount)
                            .put("provider", m.mlkitProvider)
                            .put("pssMb", m.mlkitPssMb)
                            .put("error", m.mlkitError ?: JSONObject.NULL)
                            .put("texts", mlkitTextsArr),
                    )
                    .put(
                        "translators",
                        JSONObject()
                            .put("mlkitMs", m.mlkitTranslateMs)
                            .put("mlkitError", m.mlkitTranslateError ?: JSONObject.NULL)
                            .put("googleMs", m.googleTranslateMs)
                            .put("googleError", m.googleTranslateError ?: JSONObject.NULL),
                    )
                    .put(
                        "inpainting",
                        JSONObject()
                            .put(
                                "hayai",
                                JSONObject()
                                    .put("ms", m.hayaiInpaintMs)
                                    .put("status", m.hayaiStatus)
                                    .put("modeUsed", m.hayaiModeUsed)
                                    .put("pssMb", m.hayaiPssMb)
                                    .put("error", m.hayaiError ?: JSONObject.NULL),
                            )
                            .put(
                                "lama",
                                JSONObject()
                                    .put("ms", m.lamaInpaintMs)
                                    .put("status", m.lamaStatus)
                                    .put("modeUsed", m.lamaModeUsed)
                                    .put("pssMb", m.lamaPssMb)
                                    .put("error", m.lamaError ?: JSONObject.NULL),
                            )
                            .put(
                                "aot",
                                JSONObject()
                                    .put("ms", m.aotInpaintMs)
                                    .put("status", m.aotStatus)
                                    .put("modeUsed", m.aotModeUsed)
                                    .put("pssMb", m.aotPssMb)
                                    .put("error", m.aotError ?: JSONObject.NULL),
                            ),
                    )
                    .put("renderMs", m.renderMs)
                    .put("blocks", paddleBlocksArr),
            )
        }

        val report = JSONObject()
            .put("device", "${android.os.Build.MODEL} (${android.os.Build.SOC_MODEL})")
            .put("androidVersion", android.os.Build.VERSION.RELEASE)
            .put("inpaintingMode", InpaintingMode.BALANCE.name)
            .put("skipHayai", skipHayai)
            .put("titleCount", jobs.map { it.titleSlug }.distinct().size)
            .put("pageCount", jobs.size)
            .put("totalRunMs", System.currentTimeMillis() - runStart)
            .put(
                "phaseMs",
                JSONObject()
                    .put("phase1_paddle_hayai", phase1Ms)
                    .put("phase1b_manga_ocr", phase1bMangaOcrMs)
                    .put("phase1c_ocr48px_ctc", phase1cOcr48pxMs)
                    .put("phase2_mlkit_ocr", phase2Ms)
                    .put("phase3a_mlkit_translate", phase3aMs)
                    .put("phase3b_google_translate", phase3bMs)
                    .put("phase4_lama", phase4Ms)
                    .put("phase5_aot", phase5Ms),
            )
            .put("pages", pagesArr)

        File(outDir, "matrix_report.json").writeText(report.toString(2))
    }

    /**
     * Quick Win 1.4 benchmark: measures manga109_bubble_int8.onnx across QNN GPU,
     * CPU, and QNN HTP on 3 real manga pages to pick the fastest backend on-device.
     */
    @Test
    fun benchmarkSegmenterProviders(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val outDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "houri_matrix_audit",
        ).apply { mkdirs() }
        val downloadsRoot = File("/sdcard/Prueba/downloads")
        val sampleJobs = discoverAllTitlePages(downloadsRoot, pagesPerTitle = 1).take(4)
        val bitmaps = sampleJobs.mapNotNull { job -> decodeJobBitmap(job)?.let { job to it } }
        val modelFile = OnnxModelStore(context).ensureModels().bubbleSegmenterModel
            ?: error("Bubble segmenter model not found")

        val routes = listOf(
            "QUALCOMM_QNN_GPU" to HardwareDiscoveryEngine.HardwareRoute.QUALCOMM_QNN_GPU,
            "CPU_XNNPACK" to HardwareDiscoveryEngine.HardwareRoute.CPU_XNNPACK,
            "QUALCOMM_QNN_HTP" to HardwareDiscoveryEngine.HardwareRoute.QUALCOMM_QNN_HTP,
        )
        val resultsArr = JSONArray()
        try {
            for ((label, route) in routes) {
                val seg = OnnxBubbleSegmenter()
                val obj = JSONObject().put("requestedRoute", label)
                try {
                    val tInit0 = System.currentTimeMillis()
                    seg.initialize(modelFile, requestedHardwareRoute = route)
                    val initMs = System.currentTimeMillis() - tInit0
                    obj.put("initMs", initMs)
                    obj.put("actualProvider", seg.executionProviderLabel)
                    val pageTimes = JSONArray()
                    var warmSum = 0.0
                    var warmCount = 0
                    for ((idx, pair) in bitmaps.withIndex()) {
                        val (job, bmp) = pair
                        val t0 = System.nanoTime()
                        val masks = seg.segment(bmp)
                        val ms = (System.nanoTime() - t0) / 1_000_000.0
                        if (idx > 0) {
                            warmSum += ms
                            warmCount++
                        }
                        pageTimes.put(
                            JSONObject()
                                .put("tag", job.tag)
                                .put("ms", ms)
                                .put("masks", masks.size),
                        )
                        Log.i(TAG, "[SEG_BENCH] route=$label actual=${seg.executionProviderLabel} ${job.tag} ms=${"%.1f".format(ms)} masks=${masks.size}")
                    }
                    obj.put("warmAvgMs", if (warmCount > 0) warmSum / warmCount else 0.0)
                    obj.put("pages", pageTimes)
                } catch (t: Throwable) {
                    obj.put("error", "${t::class.java.simpleName}: ${t.message}")
                    Log.w(TAG, "[SEG_BENCH] route=$label failed: ${t.message}")
                } finally {
                    seg.close()
                }
                resultsArr.put(obj)
                releaseBetweenPhases()
            }
        } finally {
            bitmaps.forEach { it.second.recycle() }
        }
        val report = JSONObject()
            .put("device", "${android.os.Build.MODEL} (${android.os.Build.SOC_MODEL})")
            .put("results", resultsArr)
        File(outDir, "segmenter_benchmark.json").writeText(report.toString(2))
        Log.i(TAG, "benchmarkSegmenterProviders finished")
        Unit
    }

    @Test
    fun benchmarkDetectorNpuVsOriginal(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val outDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "houri_matrix_audit",
        ).apply { mkdirs() }
        val downloadsRoot = File("/sdcard/Prueba/downloads")
        val tagSet = File("/sdcard/Download/cjk6_verify_tags.txt")
            .takeIf { it.exists() }
            ?.readLines()
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()
        val sampleJobs = discoverAllTitlePages(downloadsRoot, pagesPerTitle = 0)
            .let { all -> if (tagSet.isNotEmpty()) all.filter { it.tag in tagSet } else all.take(6) }
        val bitmaps = sampleJobs.mapNotNull { job -> decodeJobBitmap(job)?.let { job to it } }
        val paths = OnnxModelStore(context).ensureModels()
        val visionRoute = HardwareDiscoveryEngine.resolveVisionGpuRoute()
        val configs = listOfNotNull(
            Triple("original_detector_v4_int8", paths.detectorModel, visionRoute),
            paths.detectorHtpQdqModel?.let {
                Triple("detector_htp_qdq_npu", it, HardwareDiscoveryEngine.HardwareRoute.QUALCOMM_QNN_HTP)
            },
        )
        val resultsArr = JSONArray()
        try {
            for ((label, modelFile, route) in configs) {
                val det = eu.kanade.translation.engines.vision.detection.OnnxPageTextDetector()
                val obj = JSONObject().put("label", label).put("requestedRoute", route.name)
                try {
                    val tInit0 = System.currentTimeMillis()
                    det.initialize(modelFile, requestedHardwareRoute = route)
                    val initMs = System.currentTimeMillis() - tInit0
                    obj.put("initMs", initMs).put("actualProvider", det.executionProviderLabel)
                    val pageTimes = JSONArray()
                    var warmSum = 0.0
                    var warmCount = 0
                    for ((idx, pair) in bitmaps.withIndex()) {
                        val (job, bmp) = pair
                        val t0 = System.nanoTime()
                        val dets = det.detect(bmp)
                        val ms = (System.nanoTime() - t0) / 1_000_000.0
                        if (idx > 0) {
                            warmSum += ms
                            warmCount++
                        }
                        pageTimes.put(
                            JSONObject()
                                .put("tag", job.tag)
                                .put("ms", ms)
                                .put("detections", dets.size),
                        )
                        Log.i(TAG, "[DET_BENCH] $label provider=${det.executionProviderLabel} ${job.tag} ms=${"%.1f".format(ms)} dets=${dets.size}")
                    }
                    obj.put("warmAvgMs", if (warmCount > 0) warmSum / warmCount else 0.0)
                    obj.put("pages", pageTimes)
                } catch (t: Throwable) {
                    obj.put("error", "${t::class.java.simpleName}: ${t.message}")
                    Log.w(TAG, "[DET_BENCH] $label failed: ${t.message}")
                } finally {
                    det.close()
                }
                resultsArr.put(obj)
                releaseBetweenPhases()
            }
        } finally {
            bitmaps.forEach { it.second.recycle() }
        }
        val report = JSONObject()
            .put("device", "${android.os.Build.MODEL} (${android.os.Build.SOC_MODEL})")
            .put("results", resultsArr)
        File(outDir, "detector_npu_benchmark.json").writeText(report.toString(2))
        Log.i(TAG, "benchmarkDetectorNpuVsOriginal finished")
        Unit
    }

    private fun discoverAllTitlePages(downloadsRoot: File, pagesPerTitle: Int): List<PageJob> {
        val cbzFiles = downloadsRoot.walkTopDown()
            .filter { it.isFile && (it.name.endsWith(".cbz", ignoreCase = true) || it.name.endsWith(".zip", ignoreCase = true)) }
            .sortedBy { it.absolutePath }
            .toList()

        // Group by parent title folder; pick the first sorted CBZ per title folder so all 14 titles are covered.
        val byTitleDir = cbzFiles.groupBy { it.parentFile!! }.toSortedMap(compareBy { it.absolutePath })
        val jobs = ArrayList<PageJob>()
        var titleOrdinal = 0
        for ((titleDir, files) in byTitleDir) {
            val sourceGroup = titleDir.parentFile?.name ?: "unknown"
            val titleName = titleDir.name
            val inferredLang = inferTitleLanguage(titleName, sourceGroup)
            titleOrdinal++
            val rawSlug = titleName.lowercase()
                .replace(Regex("[^a-z0-9]+"), "_")
                .trim('_')
                .take(26)
                .ifBlank { "cjk_title" }
            val slug = "%02d_%s".format(titleOrdinal, rawSlug)
            val selectedFiles = if (pagesPerTitle <= 0) files else listOf(files.first())
            for ((cbzIdx, cbz) in selectedFiles.withIndex()) {
                val cbzSuffix = if (selectedFiles.size > 1) "_c${cbzIdx + 1}" else ""
                ZipFile(cbz).use { zip ->
                    val entries = zip.entries().asSequence()
                        .filter { !it.isDirectory }
                        .filter { e ->
                            val lower = e.name.lowercase()
                            lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
                                lower.endsWith(".png") || lower.endsWith(".webp")
                        }
                        .sortedBy { it.name }
                        .toList()
                    if (entries.isEmpty()) return@use
                    val indices: Collection<Int> = if (pagesPerTitle <= 0 || pagesPerTitle >= entries.size) {
                        entries.indices.toList()
                    } else if (pagesPerTitle >= 3) {
                        val picked = linkedSetOf<Int>()
                        val count = pagesPerTitle.coerceAtMost(entries.size)
                        for (k in 0 until count) {
                            val pos = if (count == 1) 0 else ((k.toLong() * (entries.size - 1)) / (count - 1)).toInt()
                            picked.add(pos.coerceIn(0, entries.lastIndex))
                        }
                        picked
                    } else {
                        val picked = linkedSetOf<Int>()
                        val firstIdx = if (entries.size > 12) 1 else 0
                        picked.add(firstIdx)
                        if (pagesPerTitle >= 2 && entries.size >= 2) {
                            val secondIdx = ((entries.size * 2) / 5).coerceIn(0, entries.lastIndex)
                            if (secondIdx != firstIdx) {
                                picked.add(secondIdx)
                            } else {
                                picked.add((firstIdx + 1).coerceAtMost(entries.lastIndex))
                            }
                        }
                        picked
                    }
                    for (idx in indices) {
                        jobs.add(
                            PageJob(
                                index = jobs.size,
                                titleSlug = slug,
                                titleName = titleName,
                                sourceGroup = sourceGroup,
                                language = inferredLang,
                                cbzFile = cbz,
                                entryName = entries[idx].name,
                                pageNumber = idx + 1,
                                totalPagesInCbz = entries.size,
                                tag = "${slug}${cbzSuffix}_p${idx + 1}",
                            ),
                        )
                    }
                }
            }
        }
        return jobs
    }

    private fun inferTitleLanguage(titleName: String, sourceGroup: String): TextRecognizerLanguage {
        val lowerTitle = titleName.lowercase()
        val lowerGroup = sourceGroup.lowercase()
        if ("[chinese]" in lowerTitle || "(zh)" in lowerGroup || "设定" in titleName || "补全" in titleName || "汉化" in titleName) {
            return TextRecognizerLanguage.CHINESE
        }
        if ("(ja)" in lowerGroup || "(jpn)" in lowerTitle || "[japanese]" in lowerTitle) {
            return TextRecognizerLanguage.JAPANESE
        }
        val hasKana = titleName.any { ch -> ch in '\u3040'..'\u30FF' }
        if (hasKana) return TextRecognizerLanguage.JAPANESE
        val hasCjk = titleName.any { ch -> ch in '\u4E00'..'\u9FFF' }
        if (hasCjk) return TextRecognizerLanguage.CHINESE
        return TextRecognizerLanguage.ENGLISH
    }

    private fun selectSampleTags(jobs: List<PageJob>): Set<String> {
        val result = linkedSetOf(
            "02_tsunakama_girl_s_art_museu_p2",
            "03_tsunakama_prosthetic_arm_a_p1",
            "23_tsunakama_girls_exhibition_p2",
            "08_himawari_no_tane_taneno_na_p4",
            "04_h_r_1_5_p2",
            "01_fanbox_tsunakama_2022_10_2_p262",
        )
        for ((_, group) in jobs.groupBy { it.titleSlug }) {
            if (group.isEmpty()) continue
            val firstIdx = if (group.size > 12) 1 else 0
            result += group[firstIdx].tag
            if (group.size >= 2) {
                val secondIdx = ((group.size * 2) / 5).coerceIn(0, group.lastIndex)
                result += group[secondIdx].tag
            }
        }
        return result
    }

    private fun decodeJobBitmap(job: PageJob): Bitmap? {
        return ZipFile(job.cbzFile).use { zip ->
            val entry = zip.getEntry(job.entryName) ?: return null
            val decoded = zip.getInputStream(entry).use { BitmapFactory.decodeStream(it) } ?: return null
            if (decoded.config != Bitmap.Config.ARGB_8888 || !decoded.isMutable) {
                decoded.copy(Bitmap.Config.ARGB_8888, true).also { decoded.recycle() }
            } else {
                decoded
            }
        }
    }

    private fun clonePageForTranslation(source: PageTranslation): PageTranslation =
        source.copy(blocks = source.blocks.map { it.copy(translation = "") }.toMutableList())

    private fun clonePageForInpaint(source: PageTranslation): PageTranslation =
        source.copy(
            blocks = source.blocks.map { it.copy() }.toMutableList(),
            inpaintMaskBoxes = source.inpaintMaskBoxes.toList(),
            inpaintingModeUsed = null,
        ).also { cloned ->
            cloned.allTextDetections = source.allTextDetections.toList()
        }

    private suspend fun releaseBetweenPhases() {
        System.gc()
        delay(500L)
    }

    private fun currentPssMb(): Double {
        val memInfo = Debug.MemoryInfo()
        Debug.getMemoryInfo(memInfo)
        return memInfo.totalPss / 1024.0
    }

    private fun saveJpeg(bitmap: Bitmap, file: File, quality: Int = 88) {
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        }
    }

    companion object {
        private const val TAG = "FullMatrixAuditTest"
    }
}
