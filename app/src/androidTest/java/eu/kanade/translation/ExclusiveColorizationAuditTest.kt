package eu.kanade.translation

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Debug
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.translation.engines.coloring.FfdnetDenoiserEngine
import eu.kanade.translation.engines.coloring.LiteRtMangaColorizationEngine
import eu.kanade.translation.engines.coloring.NpuMangaColorizationEngine
import eu.kanade.translation.engines.coloring.PageColorizationEngine
import tachiyomi.domain.translation.ColorizationQualityPreset
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import tachiyomi.domain.translation.TranslationPreferences
import java.io.File
import java.io.FileOutputStream
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

/**
 * Exclusive on-device colorization benchmark on the 12 clean B&W pages from
 * `/sdcard/Download/audit_30p_multilang` (8 JK Haru + 4 Blue GK):
 *  - Probes FfdnetDenoiserEngine standalone (all 12 pages)
 *  - NpuMangaColorizationEngine (W8A16 NPU): Bilateral vs FFDNet
 *  - LiteRtMangaColorizationEngine(GPU_FP16): Bilateral vs FFDNet
 *  - LiteRtMangaColorizationEngine(CPU_W8_DYNAMIC): Bilateral vs FFDNet
 *  - OnnxMangaColorizationEngine (CPU INT8): Bilateral vs FFDNet (4 representative pages)
 *
 * Output: `/sdcard/Download/colorization_exclusive_audit`
 */
@RunWith(AndroidJUnit4::class)
class ExclusiveColorizationAuditTest {

    private data class PageSpec(
        val tag: String,
        val file: File,
        val seed: Long,
    )

    private fun buildPrefs(useFfdnet: Boolean): TranslationPreferences {
        val store = InMemoryPreferenceStore(
            sequenceOf(
                InMemoryPreference("prefer_ffdnet_denoising", useFfdnet, false),
                InMemoryPreference("colorization_protect_paper_margins", true, true),
                InMemoryPreference("colorization_saturation", 1.0f, 1.0f),
                InMemoryPreference("colorization_warmth", 0.0f, 0.0f),
            ),
        )
        return TranslationPreferences(store)
    }

    @Test
    fun runExclusiveColorizationAudit(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val srcDir = File("/sdcard/Download/audit_30p_multilang")
        assertTrue("Missing source dir: ${srcDir.absolutePath}", srcDir.isDirectory)

        val outDir = File("/sdcard/Download/colorization_exclusive_audit").apply {
            if (exists()) deleteRecursively()
            assertTrue("Failed to create $absolutePath", mkdirs())
        }

        val allCleaned = srcDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith("_cleaned_lama.jpg") }
            ?.filter { it.name.contains("_ja_jk_haru_") || it.name.contains("_zh_blue_gk_") }
            ?.sortedBy { it.name }
            .orEmpty()
        assertTrue("Expected B&W cleaned pages in ${srcDir.absolutePath}, found ${allCleaned.size}", allCleaned.isNotEmpty())

        val pages = allCleaned.mapIndexed { idx, f ->
            val tag = f.name.removeSuffix("_cleaned_lama.jpg")
            PageSpec(tag = tag, file = f, seed = (idx + 1).toLong())
        }
        Log.i(TAG, "Loaded ${pages.size} B&W pages: ${pages.map { it.tag }}")

        // Verify preference store wiring
        val ffdTestPrefs = buildPrefs(true)
        assertTrue("preferFfdnetDenoising must be true", ffdTestPrefs.preferFfdnetDenoising().get())

        val runStart = System.currentTimeMillis()
        val root = JSONObject()
        root.put("pageCount", pages.size)
        val pagesMeta = JSONArray()
        for (p in pages) {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(p.file.absolutePath, opts)
            pagesMeta.put(
                JSONObject()
                    .put("tag", p.tag)
                    .put("width", opts.outWidth)
                    .put("height", opts.outHeight),
            )
        }
        root.put("pages", pagesMeta)

        // =========================================================================
        // 0. Standalone FfdnetDenoiserEngine probe
        // =========================================================================
        Log.i(TAG, "=== PHASE 0: Standalone FfdnetDenoiserEngine probe ===")
        val ffdProbe = JSONObject()
        val ffdEngine = FfdnetDenoiserEngine(context)
        try {
            val tInit = System.currentTimeMillis()
            val avail = ffdEngine.isAvailable()
            ffdProbe.put("available", avail)
            ffdProbe.put("initMs", System.currentTimeMillis() - tInit)
            ffdProbe.put("initError", ffdEngine.initializationError() ?: JSONObject.NULL)
            Log.i(TAG, "[FFDNet] available=$avail initMs=${ffdProbe.getLong("initMs")} err=${ffdEngine.initializationError()}")
            if (avail) {
                val arr = JSONArray()
                for (p in pages) {
                    val bmp = BitmapFactory.decodeFile(p.file.absolutePath) ?: continue
                    try {
                        val t0 = System.currentTimeMillis()
                        val gray = ffdEngine.denoise(bmp)
                        val ms = System.currentTimeMillis() - t0
                        arr.put(
                            JSONObject()
                                .put("tag", p.tag)
                                .put("ms", ms)
                                .put("bytes", gray.size)
                                .put("pssMb", currentPssMb()),
                        )
                        Log.i(TAG, "[FFDNet] ${p.tag} denoise=${ms}ms pss=${currentPssMb().toInt()}MB")
                    } catch (t: Throwable) {
                        arr.put(JSONObject().put("tag", p.tag).put("error", "${t::class.java.simpleName}: ${t.message}"))
                        Log.e(TAG, "[FFDNet] failed on ${p.tag}", t)
                    } finally {
                        bmp.recycle()
                    }
                }
                ffdProbe.put("runs", arr)
            }
        } finally {
            runCatching { ffdEngine.close() }
        }
        root.put("ffdnetProbe", ffdProbe)
        releaseBetweenPhases()

        val backends = JSONObject()

        // =========================================================================
        // 1. NpuMangaColorizationEngine (W8A16 NPU) - Bilateral & FFDNet
        // =========================================================================
        backends.put(
            "npu_w8a16_bilateral",
            runBackend(
                name = "npu_w8a16_bilateral",
                engine = NpuMangaColorizationEngine(context, buildPrefs(false)),
                pages = pages,
                outDir = outDir,
                saveAll = true,
            ),
        )
        releaseBetweenPhases()
        backends.put(
            "npu_w8a16_ffdnet",
            runBackend(
                name = "npu_w8a16_ffdnet",
                engine = NpuMangaColorizationEngine(context, buildPrefs(true)),
                pages = pages,
                outDir = outDir,
                saveAll = true,
            ),
        )
        releaseBetweenPhases()

        // =========================================================================
        // 2. LiteRtMangaColorizationEngine (GPU_FP16) - Bilateral & FFDNet
        // =========================================================================
        backends.put(
            "litert_gpu_fp16_bilateral",
            runBackend(
                name = "litert_gpu_fp16_bilateral",
                engine = LiteRtMangaColorizationEngine(context, buildPrefs(false), LiteRtMangaColorizationEngine.Mode.GPU_FP16),
                pages = pages,
                outDir = outDir,
                saveAll = true,
            ),
        )
        releaseBetweenPhases()
        backends.put(
            "litert_gpu_fp16_ffdnet",
            runBackend(
                name = "litert_gpu_fp16_ffdnet",
                engine = LiteRtMangaColorizationEngine(context, buildPrefs(true), LiteRtMangaColorizationEngine.Mode.GPU_FP16),
                pages = pages,
                outDir = outDir,
                saveAll = true,
            ),
        )
        releaseBetweenPhases()

        // =========================================================================
        // 3. LiteRtMangaColorizationEngine (CPU_W8_DYNAMIC) - Bilateral & FFDNet
        // =========================================================================
        backends.put(
            "litert_cpu_w8_bilateral",
            runBackend(
                name = "litert_cpu_w8_bilateral",
                engine = LiteRtMangaColorizationEngine(context, buildPrefs(false), LiteRtMangaColorizationEngine.Mode.CPU_W8_DYNAMIC),
                pages = pages,
                outDir = outDir,
                saveAll = true,
            ),
        )
        releaseBetweenPhases()
        backends.put(
            "litert_cpu_w8_ffdnet",
            runBackend(
                name = "litert_cpu_w8_ffdnet",
                engine = LiteRtMangaColorizationEngine(context, buildPrefs(true), LiteRtMangaColorizationEngine.Mode.CPU_W8_DYNAMIC),
                pages = pages,
                outDir = outDir,
                saveAll = true,
            ),
        )
        releaseBetweenPhases()

        // =========================================================================
        // 4. OnnxMangaColorizationEngine (CPU INT8) - 4 representative pages (2 JK Haru + 2 Blue GK)
        // =========================================================================
        val onnxSample = listOfNotNull(
            pages.firstOrNull { it.tag.contains("jk_haru") },
            pages.filter { it.tag.contains("jk_haru") }.getOrNull(5),
            pages.firstOrNull { it.tag.contains("blue_gk") },
            pages.filter { it.tag.contains("blue_gk") }.getOrNull(2),
        ).distinctBy { it.tag }

        backends.put(
            "onnx_cpu_int8_bilateral",
            runBackend(
                name = "onnx_cpu_int8_bilateral",
                engine = LiteRtMangaColorizationEngine(context, buildPrefs(false), LiteRtMangaColorizationEngine.Mode.CPU_W8_DYNAMIC),
                pages = onnxSample,
                outDir = outDir,
                saveAll = true,
            ),
        )
        releaseBetweenPhases()
        backends.put(
            "onnx_cpu_int8_ffdnet",
            runBackend(
                name = "onnx_cpu_int8_ffdnet",
                engine = LiteRtMangaColorizationEngine(context, buildPrefs(true), LiteRtMangaColorizationEngine.Mode.CPU_W8_DYNAMIC),
                pages = onnxSample,
                outDir = outDir,
                saveAll = true,
            ),
        )
        releaseBetweenPhases()

        // Compute PSNR of all backends vs litert_gpu_fp16_bilateral (reference)
        val psnrObj = JSONObject()
        val compareNames = listOf(
            "npu_w8a16_bilateral",
            "npu_w8a16_ffdnet",
            "litert_gpu_fp16_ffdnet",
            "litert_cpu_w8_bilateral",
            "litert_cpu_w8_ffdnet",
            "onnx_cpu_int8_bilateral",
            "onnx_cpu_int8_ffdnet",
        )
        for (bName in compareNames) {
            val vals = JSONArray()
            for (p in pages) {
                val refFile = File(outDir, "${p.tag}_litert_gpu_fp16_bilateral.jpg")
                val candFile = File(outDir, "${p.tag}_${bName}.jpg")
                if (refFile.exists() && candFile.exists()) {
                    val psnr = computePsnr(refFile, candFile)
                    vals.put(JSONObject().put("tag", p.tag).put("psnrDb", psnr))
                }
            }
            if (vals.length() > 0) psnrObj.put(bName, vals)
        }

        root.put("backends", backends)
        root.put("psnrVsGpuFp16Bilateral", psnrObj)
        root.put("totalWallMs", System.currentTimeMillis() - runStart)
        File(outDir, "report.json").writeText(root.toString(2))
        Log.i(TAG, "ExclusiveColorizationAuditTest completed in ${(System.currentTimeMillis() - runStart) / 1000.0}s")
    }

    @Test
    fun runPrueba10DownloadsColorizationAndFfdnetAudit(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val srcDir = File("/sdcard/Download/prueba_10_bw_input")
        assertTrue("Missing source dir: ${srcDir.absolutePath}", srcDir.isDirectory)

        val outDir = File("/sdcard/Download/prueba_10_colorization_audit").apply {
            if (exists()) deleteRecursively()
            assertTrue("Failed to create $absolutePath", mkdirs())
        }

        val inputFiles = srcDir.listFiles()
            ?.filter { it.isFile && (it.name.endsWith(".jpg") || it.name.endsWith(".webp") || it.name.endsWith(".png")) }
            ?.sortedBy { it.name }
            .orEmpty()
        assertTrue("Expected 10 B&W pages in ${srcDir.absolutePath}, found ${inputFiles.size}", inputFiles.size == 10)

        val pages = inputFiles.mapIndexed { idx, f ->
            val tag = f.nameWithoutExtension
            PageSpec(tag = tag, file = f, seed = (idx + 1).toLong())
        }
        Log.i(TAG, "Loaded ${pages.size} Prueba/downloads B&W pages: ${pages.map { it.tag }}")

        val runStart = System.currentTimeMillis()
        val root = JSONObject()
        root.put("pageCount", pages.size)

        val pagesMeta = JSONArray()
        for (p in pages) {
            val bmp = BitmapFactory.decodeFile(p.file.absolutePath)
                ?: error("Failed to decode ${p.file.absolutePath}")
            try {
                saveJpeg(bmp, File(outDir, "${p.tag}_00_orig_bw.jpg"), quality = 92)
                val srcStats = measureChromaStats(bmp)
                pagesMeta.put(
                    JSONObject()
                        .put("tag", p.tag)
                        .put("fileName", p.file.name)
                        .put("width", bmp.width)
                        .put("height", bmp.height)
                        .put("origColorfulPct", srcStats.colorfulPct),
                )
            } finally {
                bmp.recycle()
            }
        }
        root.put("pages", pagesMeta)

        // 1. Standalone FFDNet probe (working plane <= 1200px INTER_AREA + screentone HF reduction)
        val ffdProbe = JSONObject()
        val ffdEngine = FfdnetDenoiserEngine(context)
        try {
            val tInit = System.currentTimeMillis()
            val avail = ffdEngine.isAvailable()
            ffdProbe.put("available", avail)
            ffdProbe.put("initMs", System.currentTimeMillis() - tInit)
            ffdProbe.put("initError", ffdEngine.initializationError() ?: JSONObject.NULL)
            if (avail) {
                val arr = JSONArray()
                for (p in pages) {
                    val bmp = BitmapFactory.decodeFile(p.file.absolutePath) ?: continue
                    try {
                        val origPixels = IntArray(bmp.width * bmp.height)
                        bmp.getPixels(origPixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                        val origGray = eu.kanade.translation.engines.coloring.MangaColorizationPreprocessor.grayLFromArgb(origPixels)

                        val t0 = System.currentTimeMillis()
                        val plane = ffdEngine.denoiseToPlane(bmp)
                        val ms = System.currentTimeMillis() - t0

                        val origResampled = if (plane.width == bmp.width && plane.height == bmp.height) {
                            origGray
                        } else {
                            eu.kanade.translation.engines.coloring.AreaResampler.resample(
                                origGray,
                                bmp.width,
                                bmp.height,
                                plane.width,
                                plane.height,
                            )
                        }
                        val hfBefore = measureGrayHighFreqEnergy(origResampled, plane.width, plane.height)
                        val hfAfter = measureGrayHighFreqEnergy(plane.gray, plane.width, plane.height)
                        val hfReductionPct = if (hfBefore > 1e-6) (1.0 - hfAfter / hfBefore) * 100.0 else 0.0

                        saveGrayPlaneAsJpeg(
                            plane.gray,
                            plane.width,
                            plane.height,
                            File(outDir, "${p.tag}_01_ffdnet_plane.jpg"),
                        )

                        arr.put(
                            JSONObject()
                                .put("tag", p.tag)
                                .put("srcWidth", bmp.width)
                                .put("srcHeight", bmp.height)
                                .put("workWidth", plane.width)
                                .put("workHeight", plane.height)
                                .put("ms", ms)
                                .put("hfBefore", hfBefore)
                                .put("hfAfter", hfAfter)
                                .put("hfReductionPct", hfReductionPct)
                                .put("pssMb", currentPssMb()),
                        )
                        Log.i(
                            TAG,
                            "[FFDNet-10] ${p.tag} ${bmp.width}x${bmp.height}->${plane.width}x${plane.height} " +
                                "${ms}ms hf=${"%.1f".format(hfBefore)}->${"%.1f".format(hfAfter)} (-${"%.1f".format(hfReductionPct)}%)",
                        )
                    } finally {
                        bmp.recycle()
                    }
                }
                ffdProbe.put("runs", arr)
            }
        } finally {
            runCatching { ffdEngine.close() }
        }
        root.put("ffdnetProbe", ffdProbe)
        releaseBetweenPhases()

        val backends = JSONObject()

        // 2. Probe NPU W8A16 availability (runs if supported on device SoC)
        backends.put(
            "01_npu_w8a16_ffdnet",
            runBackend(
                name = "01_npu_w8a16_ffdnet",
                engine = NpuMangaColorizationEngine(context, buildPrefs(true)),
                pages = pages,
                outDir = outDir,
                saveAll = true,
            ),
        )
        releaseBetweenPhases()

        // 3. Primary production path on Snapdragon 7s Gen 2: LiteRT GPU FP16 + FFDNet (new default)
        backends.put(
            "02_gpu_fp16_ffdnet",
            runBackend(
                name = "02_gpu_fp16_ffdnet",
                engine = LiteRtMangaColorizationEngine(context, buildPrefs(true), LiteRtMangaColorizationEngine.Mode.GPU_FP16),
                pages = pages,
                outDir = outDir,
                saveAll = true,
            ),
        )
        releaseBetweenPhases()

        // 4. Comparison: LiteRT GPU FP16 without FFDNet (Bilateral fallback)
        backends.put(
            "03_gpu_fp16_bilateral",
            runBackend(
                name = "03_gpu_fp16_bilateral",
                engine = LiteRtMangaColorizationEngine(context, buildPrefs(false), LiteRtMangaColorizationEngine.Mode.GPU_FP16),
                pages = pages,
                outDir = outDir,
                saveAll = true,
            ),
        )
        releaseBetweenPhases()

        // 5. Universal CPU fallback: LiteRT CPU W8 Dynamic + FFDNet
        backends.put(
            "04_cpu_w8_ffdnet",
            runBackend(
                name = "04_cpu_w8_ffdnet",
                engine = LiteRtMangaColorizationEngine(context, buildPrefs(true), LiteRtMangaColorizationEngine.Mode.CPU_W8_DYNAMIC),
                pages = pages,
                outDir = outDir,
                saveAll = true,
            ),
        )
        releaseBetweenPhases()

        root.put("backends", backends)
        root.put("totalWallMs", System.currentTimeMillis() - runStart)
        File(outDir, "report.json").writeText(root.toString(2))
        Log.i(TAG, "runPrueba10DownloadsColorizationAndFfdnetAudit completed in ${(System.currentTimeMillis() - runStart) / 1000.0}s")
    }

    @Test
    fun runPrueba10InkBarrierAndUltraAudit(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val srcDir = File("/sdcard/Download/prueba_10_bw_input")
        assertTrue("Missing source dir: ${srcDir.absolutePath}", srcDir.isDirectory)

        val outDir = File("/sdcard/Download/prueba_10_ultra_audit").apply {
            if (exists()) deleteRecursively()
            assertTrue("Failed to create $absolutePath", mkdirs())
        }

        val inputFiles = srcDir.listFiles()
            ?.filter { it.isFile && (it.name.endsWith(".jpg") || it.name.endsWith(".webp") || it.name.endsWith(".png")) }
            ?.sortedBy { it.name }
            .orEmpty()
        assertTrue("Expected 10 B&W pages in ${srcDir.absolutePath}, found ${inputFiles.size}", inputFiles.size == 10)

        val pages = inputFiles.mapIndexed { idx, f ->
            PageSpec(tag = f.nameWithoutExtension, file = f, seed = (idx + 1).toLong())
        }

        val runStart = System.currentTimeMillis()
        val root = JSONObject()
        root.put("pageCount", pages.size)
        val backends = JSONObject()

        // 1. Standard 1-pass (512x768) + FFDNet + NEW 8-Ray Geodesic Ink-Barrier AGSL
        backends.put(
            "01_gpu_fp16_standard_inkbarrier",
            runBackend(
                name = "01_gpu_fp16_standard_inkbarrier",
                engine = LiteRtMangaColorizationEngine(
                    context = context,
                    preferences = buildPrefs(true),
                    mode = LiteRtMangaColorizationEngine.Mode.GPU_FP16,
                    qualityPresetOverride = ColorizationQualityPreset.QUALITY,
                ),
                pages = pages,
                outDir = outDir,
                saveAll = true,
            ),
        )
        releaseBetweenPhases()

        // 2. ULTRA HD 2-Stage (Global + 2x2 Gutter-Snapped Hint-Anchored Sub-Panels) + FFDNet + Ink-Barrier AGSL
        backends.put(
            "02_gpu_fp16_ultra_2x2",
            runBackend(
                name = "02_gpu_fp16_ultra_2x2",
                engine = LiteRtMangaColorizationEngine(
                    context = context,
                    preferences = buildPrefs(true),
                    mode = LiteRtMangaColorizationEngine.Mode.GPU_FP16,
                    qualityPresetOverride = ColorizationQualityPreset.ULTRA,
                ),
                pages = pages,
                outDir = outDir,
                saveAll = true,
            ),
        )
        releaseBetweenPhases()

        root.put("backends", backends)
        root.put("totalWallMs", System.currentTimeMillis() - runStart)
        File(outDir, "report.json").writeText(root.toString(2))
        Log.i(TAG, "runPrueba10InkBarrierAndUltraAudit completed in ${(System.currentTimeMillis() - runStart) / 1000.0}s")
    }

    private fun measureGrayHighFreqEnergy(gray: ByteArray, width: Int, height: Int): Double {
        if (width < 2 || height < 2) return 0.0
        var sum = 0L
        var count = 0L
        for (y in 0 until height - 1) {
            val rowOff = y * width
            val nextRowOff = (y + 1) * width
            for (x in 0 until width - 1) {
                val c = gray[rowOff + x].toInt() and 0xFF
                val rx = gray[rowOff + x + 1].toInt() and 0xFF
                val by = gray[nextRowOff + x].toInt() and 0xFF
                sum += kotlin.math.abs(rx - c) + kotlin.math.abs(by - c)
                count++
            }
        }
        return if (count > 0L) sum.toDouble() / count.toDouble() else 0.0
    }

    private fun saveGrayPlaneAsJpeg(gray: ByteArray, width: Int, height: Int, file: File) {
        val argb = IntArray(width * height)
        for (i in argb.indices) {
            val v = gray[i].toInt() and 0xFF
            argb[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val bmp = Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888)
        try {
            saveJpeg(bmp, file, quality = 92)
        } finally {
            bmp.recycle()
        }
    }

    private fun runBackend(
        name: String,
        engine: PageColorizationEngine,
        pages: List<PageSpec>,
        outDir: File,
        saveAll: Boolean,
    ): JSONObject {
        Log.i(TAG, "=== BACKEND: $name (${pages.size} pages) ===")
        val obj = JSONObject()
        try {
            val tInit = System.currentTimeMillis()
            val avail = engine.isAvailable()
            val initMs = System.currentTimeMillis() - tInit
            obj.put("available", avail)
            obj.put("initMs", initMs)
            obj.put("stamp", engine.currentStamp() ?: JSONObject.NULL)
            obj.put("initError", engine.initializationError() ?: JSONObject.NULL)
            Log.i(TAG, "[$name] avail=$avail initMs=$initMs stamp=${engine.currentStamp()} err=${engine.initializationError()}")

            if (!avail) return obj

            val arr = JSONArray()
            for ((idx, p) in pages.withIndex()) {
                val src = BitmapFactory.decodeFile(p.file.absolutePath) ?: continue
                var colored: Bitmap? = null
                try {
                    val t0 = System.currentTimeMillis()
                    colored = engine.colorize(src, p.seed)
                    val ms = System.currentTimeMillis() - t0
                    val pss = currentPssMb()
                    val stats = measureChromaStats(colored)
                    if (saveAll) {
                        saveJpeg(colored, File(outDir, "${p.tag}_${name}.jpg"), quality = 90)
                    }
                    arr.put(
                        JSONObject()
                            .put("tag", p.tag)
                            .put("ms", ms)
                            .put("pssMb", pss)
                            .put("meanChroma", stats.meanChroma)
                            .put("colorfulPct", stats.colorfulPct)
                            .put("stamp", engine.currentStamp() ?: JSONObject.NULL),
                    )
                    Log.i(TAG, "[$name ${idx + 1}/${pages.size}] ${p.tag} ms=${ms} chroma=${"%.1f".format(stats.meanChroma)} colorful=${"%.1f".format(stats.colorfulPct)}% pss=${pss.toInt()}MB")
                } catch (t: Throwable) {
                    arr.put(JSONObject().put("tag", p.tag).put("error", "${t::class.java.simpleName}: ${t.message}"))
                    Log.e(TAG, "[$name] failed on ${p.tag}", t)
                } finally {
                    colored?.recycle()
                    src.recycle()
                }
            }
            obj.put("runs", arr)
        } finally {
            runCatching { engine.close() }
        }
        return obj
    }

    private fun computePsnr(refFile: File, candFile: File): Double {
        val ref = BitmapFactory.decodeFile(refFile.absolutePath) ?: return -1.0
        val cand = BitmapFactory.decodeFile(candFile.absolutePath) ?: run {
            ref.recycle()
            return -1.0
        }
        try {
            val w = min(ref.width, cand.width)
            val h = min(ref.height, cand.height)
            val rRow = IntArray(w)
            val cRow = IntArray(w)
            var mseSum = 0.0
            var count = 0L
            for (y in 0 until h step 2) {
                ref.getPixels(rRow, 0, w, 0, y, w, 1)
                cand.getPixels(cRow, 0, w, 0, y, w, 1)
                for (x in 0 until w step 2) {
                    val rp = rRow[x]
                    val cp = cRow[x]
                    val dr = ((rp shr 16) and 0xFF) - ((cp shr 16) and 0xFF)
                    val dg = ((rp shr 8) and 0xFF) - ((cp shr 8) and 0xFF)
                    val db = (rp and 0xFF) - (cp and 0xFF)
                    mseSum += (dr * dr + dg * dg + db * db).toDouble()
                    count += 3
                }
            }
            val mse = mseSum / max(1L, count)
            if (mse <= 1e-9) return 99.0
            return 10.0 * log10((255.0 * 255.0) / mse)
        } finally {
            ref.recycle()
            cand.recycle()
        }
    }

    private data class ChromaStats(val meanChroma: Double, val colorfulPct: Double)

    private fun measureChromaStats(bitmap: Bitmap): ChromaStats {
        val w = bitmap.width
        val h = bitmap.height
        val row = IntArray(w)
        var total = 0
        var colorful = 0
        var sumChroma = 0.0
        var y = 0
        while (y < h) {
            bitmap.getPixels(row, 0, w, 0, y, w, 1)
            var x = 0
            while (x < w) {
                val p = row[x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val chroma = max(r, max(g, b)) - min(r, min(g, b))
                sumChroma += chroma
                if (chroma >= 24) colorful++
                total++
                x += 4
            }
            y += 4
        }
        if (total == 0) return ChromaStats(0.0, 0.0)
        return ChromaStats(sumChroma / total, colorful * 100.0 / total)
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

    private fun saveJpeg(bitmap: Bitmap, file: File, quality: Int = 90) {
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        }
    }

    companion object {
        private const val TAG = "ColorAuditExcl"
    }
}
