package eu.kanade.translation

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Typeface
import android.os.Debug
import android.os.Environment
import androidx.core.content.res.ResourcesCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.ui.reader.viewer.TranslationOverlayView
import eu.kanade.translation.engines.inpainting.InpaintingMode
import eu.kanade.translation.engines.rendering.ProductionTextMeasurer
import eu.kanade.translation.engines.rendering.TextLayoutPlanner
import eu.kanade.translation.engines.translator.TranslationEngineBuilder
import eu.kanade.translation.engines.vision.ocr.RoiPageRecognitionEngine
import eu.kanade.translation.model.TextRecognizerLanguage
import eu.kanade.translation.model.TextTranslatorLanguage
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
 * Live on-device Option 1 quality audit (colorization omitted):
 * Runs HyoukanAT's exact production recognition, translation, inpainting
 * (BALANCE + Hayai Inpaint Nano), and overlay rendering pipeline on real pages
 * from the 4 downloaded CBZs on the Redmi Note 13 Pro 5G.
 */
@RunWith(AndroidJUnit4::class)
class OnDeviceQualityAuditTest {

    private data class TargetCbz(
        val slug: String,
        val path: String,
    )

    @Test
    fun runQualityAuditOnFourMangas() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val outDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "houri_audit",
        ).apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }

        val targets = listOf(
            TargetCbz(
                "01_golden_relief_6",
                "/sdcard/Prueba/downloads/E-Hentai (ALL)/nimbletail The Golden Relief 6/4314042_v1_ nimbletail The Golden Relief 6.cbz",
            ),
            TargetCbz(
                "02_compet_regulations",
                "/sdcard/Prueba/downloads/E-Hentai (ALL)/nimbletail ComPet  Regulations/4275567_v1_ nimbletail ComPet Regulations.cbz",
            ),
            TargetCbz(
                "03_swap_nightriders_bw",
                "/sdcard/Prueba/downloads/IMHentai (ALL)/[NimbleTail] The Swap_ Nightriders/Chapter.cbz",
            ),
            TargetCbz(
                "04_golden_relief_2",
                "/sdcard/Prueba/downloads/E-Hentai (ALL)/[NimbleTail] The Golden Relief 2/4317513_v1_ [NimbleTail] The Golden Relief 2.cbz",
            ),
        )

        val recognitionEngine = RoiPageRecognitionEngine(
            context = context,
            language = TextRecognizerLanguage.ENGLISH,
            ocrModel = OcrModel.PADDLEOCR_V6_SMALL,
            inpaintingMode = InpaintingMode.BALANCE,
            neuralInpaintModel = NeuralInpaintModel.AOT_GAN,
        )
        val translator = TranslationEngineBuilder.build(
            fromLang = TextRecognizerLanguage.ENGLISH,
            toLang = TextTranslatorLanguage.SPANISH_CASTILIAN,
        )
        val typeface = ResourcesCompat.getFont(context, R.font.comic_neue_bold)?.let {
            Typeface.create(it, Typeface.BOLD)
        } ?: Typeface.DEFAULT_BOLD
        val measurer = ProductionTextMeasurer.create(typeface)

        val pagesJson = JSONArray()
        val runStart = System.currentTimeMillis()

        try {
            for (target in targets) {
                val cbzFile = File(target.path)
                if (!cbzFile.exists()) {
                    pagesJson.put(
                        JSONObject()
                            .put("slug", target.slug)
                            .put("error", "CBZ not found: ${target.path}"),
                    )
                    continue
                }

                ZipFile(cbzFile).use { zip ->
                    val imageEntries = zip.entries().asSequence()
                        .filter { !it.isDirectory }
                        .filter { e ->
                            val lower = e.name.lowercase()
                            lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
                                lower.endsWith(".png") || lower.endsWith(".webp")
                        }
                        .sortedBy { it.name }
                        .toList()

                    // Pick 2 representative pages per manga: page 1 (index 0) + interior page (~40% in)
                    val indices = linkedSetOf(0)
                    if (imageEntries.size >= 3) {
                        indices.add((imageEntries.size * 2) / 5)
                    } else if (imageEntries.size == 2) {
                        indices.add(1)
                    }

                    for (idx in indices) {
                        val entry = imageEntries[idx]
                        val origBitmap = zip.getInputStream(entry).use { stream ->
                            BitmapFactory.decodeStream(stream)
                        } ?: continue
                        val workingBitmap = if (origBitmap.config != Bitmap.Config.ARGB_8888 || !origBitmap.isMutable) {
                            origBitmap.copy(Bitmap.Config.ARGB_8888, true).also { origBitmap.recycle() }
                        } else {
                            origBitmap
                        }

                        val tag = "${target.slug}_p${idx + 1}"
                        saveJpeg(workingBitmap, File(outDir, "${tag}_orig.jpg"))

                        val tAnalyze0 = System.currentTimeMillis()
                        val pageTranslation = recognitionEngine.analyze(workingBitmap)
                        val analyzeMs = System.currentTimeMillis() - tAnalyze0

                        val tTrans0 = System.currentTimeMillis()
                        var translationError: String? = null
                        try {
                            translator.translatePage(entry.name, pageTranslation)
                        } catch (t: Throwable) {
                            translationError = "${t::class.java.simpleName}: ${t.message}"
                        }
                        val translateMs = System.currentTimeMillis() - tTrans0

                        val tInpaint0 = System.currentTimeMillis()
                        val inpaintInput = workingBitmap.copy(Bitmap.Config.ARGB_8888, true)
                        val cleaned = recognitionEngine.inpaint(inpaintInput, pageTranslation) ?: inpaintInput
                        val inpaintMs = System.currentTimeMillis() - tInpaint0
                        saveJpeg(cleaned, File(outDir, "${tag}_cleaned.jpg"))

                        val tRender0 = System.currentTimeMillis()
                        val finalBitmap = cleaned.copy(Bitmap.Config.ARGB_8888, true)
                        val layouts = TextLayoutPlanner.plan(
                            pageTranslation.blocks,
                            finalBitmap.width.toFloat(),
                            finalBitmap.height.toFloat(),
                            1,
                            false,
                            measurer,
                        )
                        val overlay = TranslationOverlayView(context)
                        overlay.bindLayoutsForTest(layouts, finalBitmap.width, finalBitmap.height)
                        val canvas = Canvas(finalBitmap)
                        overlay.drawLayoutsForTest(canvas)
                        val renderMs = System.currentTimeMillis() - tRender0
                        saveJpeg(finalBitmap, File(outDir, "${tag}_final.jpg"))

                        val memInfo = Debug.MemoryInfo()
                        Debug.getMemoryInfo(memInfo)
                        val pssMb = memInfo.totalPss / 1024.0

                        val blocksArr = JSONArray()
                        for (b in pageTranslation.blocks) {
                            blocksArr.put(
                                JSONObject()
                                    .put("label", b.label)
                                    .put("score", b.score.toDouble())
                                    .put("box", JSONArray(listOf(b.x.toInt(), b.y.toInt(), (b.x + b.width).toInt(), (b.y + b.height).toInt())))
                                    .put("hasMask", b.segmentationMask != null)
                                    .put("panelIndex", b.panelIndex ?: JSONObject.NULL)
                                    .put("ocr", b.text)
                                    .put("translation", b.translation),
                            )
                        }

                        pagesJson.put(
                            JSONObject()
                                .put("tag", tag)
                                .put("cbz", cbzFile.name)
                                .put("entry", entry.name)
                                .put("width", workingBitmap.width)
                                .put("height", workingBitmap.height)
                                .put("analyzeMs", analyzeMs)
                                .put("detectMs", recognitionEngine.lastDetectMs)
                                .put("segmentMs", recognitionEngine.lastSegmentMs)
                                .put("ocrMs", recognitionEngine.lastOcrMs)
                                .put("translateMs", translateMs)
                                .put("inpaintMs", inpaintMs)
                                .put("renderMs", renderMs)
                                .put("totalMs", analyzeMs + translateMs + inpaintMs + renderMs)
                                .put("pssMb", pssMb)
                                .put("ocrProvider", recognitionEngine.lastProvider)
                                .put("detectionCount", pageTranslation.detectionCount)
                                .put("blockCount", pageTranslation.blocks.size)
                                .put("emptyOcrCount", pageTranslation.blocks.count { it.text.isBlank() })
                                .put("maskBoxCount", pageTranslation.inpaintMaskBoxes.size)
                                .put("inpaintStatus", pageTranslation.inpaintStatus)
                                .put("inpaintingModeUsed", pageTranslation.inpaintingModeUsed ?: "null")
                                .put("translationError", translationError ?: JSONObject.NULL)
                                .put("blocks", blocksArr),
                        )

                        finalBitmap.recycle()
                        if (cleaned !== inpaintInput) cleaned.recycle()
                        inpaintInput.recycle()
                        workingBitmap.recycle()
                    }
                }
            }
        } finally {
            translator.close()
            recognitionEngine.close()
        }

        val report = JSONObject()
            .put("device", "${android.os.Build.MODEL} (${android.os.Build.SOC_MODEL})")
            .put("androidVersion", android.os.Build.VERSION.RELEASE)
            .put("totalRunMs", System.currentTimeMillis() - runStart)
            .put("pages", pagesJson)

        File(outDir, "audit_report.json").writeText(report.toString(2))
    }

    private fun saveJpeg(bitmap: Bitmap, file: File) {
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
        }
    }
}
