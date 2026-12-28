package eu.kanade.translation

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Debug
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import eu.kanade.translation.engines.coloring.ColorizationPostParams
import eu.kanade.translation.engines.coloring.LiteRtMangaColorizationEngine
import eu.kanade.translation.engines.coloring.MangaColorizationImageProcessing
import eu.kanade.translation.engines.coloring.MangaColorizationLetterbox
import eu.kanade.translation.engines.coloring.MangaColorizationPreprocessor
import eu.kanade.translation.engines.coloring.NpuMangaColorizationEngine
import eu.kanade.translation.engines.coloring.PageColorDetector
import eu.kanade.translation.engines.runtime.onnx.DeviceCapability
import eu.kanade.translation.engines.runtime.onnx.OnnxModelStore
import eu.kanade.translation.engines.vision.detection.OnnxPanelDetector
import eu.kanade.translation.engines.vision.ocr.PaddleOcrV6DetEngine
import eu.kanade.translation.engines.vision.segmentation.OnnxBubbleSegmenter
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Full on-device colorization benchmark across all pages of
 * `[Incase] Week at the Library [English]`.
 */
@RunWith(AndroidJUnit4::class)
class ColorizationAuditTest {

    @Test
    fun benchmarkColorizationWeekAtLibrary() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cbzFile = File(CBZ_PATH)
        assertTrue("CBZ not found at $CBZ_PATH", cbzFile.isFile)

        val outDir = File(OUTPUT_DIR)
        if (outDir.exists()) outDir.deleteRecursively()
        assertTrue("Failed to create $OUTPUT_DIR", outDir.mkdirs())

        // 1. Probe alternative backends
        val backendsJson = JSONObject()
        val npuEngine = NpuMangaColorizationEngine(context)
        try {
            val t0 = System.nanoTime()
            val avail = npuEngine.isAvailable()
            val ms = (System.nanoTime() - t0) / 1_000_000.0
            backendsJson.put(
                "npuW8A8",
                JSONObject()
                    .put("available", avail)
                    .put("initMs", round1(ms))
                    .put("stamp", npuEngine.currentStamp() ?: JSONObject.NULL)
                    .put("error", npuEngine.initializationError() ?: JSONObject.NULL),
            )
        } finally {
            runCatching { npuEngine.close() }
        }

        // 2. Initialize LiteRT GPU FP16 engine (replaces removed ONNX CPU INT8)
        val onnxEngine = LiteRtMangaColorizationEngine(context, mode = LiteRtMangaColorizationEngine.Mode.GPU_FP16)
        val initStarted = System.nanoTime()
        val onnxAvailable = onnxEngine.isAvailable()
        val initMs = (System.nanoTime() - initStarted) / 1_000_000.0
        val onnxStamp = onnxEngine.currentStamp()
        backendsJson.put(
            "onnxCpuInt8",
            JSONObject()
                .put("available", onnxAvailable)
                .put("initMs", round1(initMs))
                .put("stamp", onnxStamp ?: JSONObject.NULL),
        )
        assertTrue("OnnxMangaColorizationEngine is not available", onnxAvailable)

        val pagesJson = JSONArray()
        val colorizeTimes = mutableListOf<Double>()
        var okCount = 0
        var errorCount = 0
        var alreadyColoredCount = 0
        var peakPssMb = 0.0
        var extraColoredSaves = 0

        try {
            ZipFile(cbzFile).use { zip ->
                val imageEntries = zip.entries().asSequence()
                    .filter { !it.isDirectory && isImageEntry(it.name) }
                    .sortedWith(naturalEntryComparator)
                    .toList()
                assertTrue("No image entries found in $CBZ_PATH", imageEntries.isNotEmpty())

                imageEntries.forEachIndexed { idx, entry ->
                    val pageNum = idx + 1
                    val pageObj = JSONObject()
                        .put("page", pageNum)
                        .put("entryName", entry.name)
                        .put("compressedBytes", entry.compressedSize)
                        .put("uncompressedBytes", entry.size)

                    var source: Bitmap? = null
                    var colored: Bitmap? = null
                    try {
                        val tDecode0 = System.nanoTime()
                        val opts = BitmapFactory.Options().apply {
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                            inScaled = false
                        }
                        source = zip.getInputStream(entry).use { stream ->
                            BitmapFactory.decodeStream(stream, null, opts)
                        } ?: throw IllegalStateException("BitmapFactory returned null for ${entry.name}")
                        val decodeMs = (System.nanoTime() - tDecode0) / 1_000_000.0

                        val srcStats = measureChromaStats(source)
                        val isAlreadyColored = srcStats.colorfulPct >= 15.0
                        if (isAlreadyColored) alreadyColoredCount++

                        val tColor0 = System.nanoTime()
                        colored = onnxEngine.colorize(source, pageNum.toLong())
                        val colorizeMs = (System.nanoTime() - tColor0) / 1_000_000.0

                        val pssMb = currentPssMb()
                        if (pssMb > peakPssMb) peakPssMb = pssMb

                        val outStats = measureChromaStats(colored)

                        colorizeTimes.add(colorizeMs)
                        okCount++

                        pageObj
                            .put("width", source.width)
                            .put("height", source.height)
                            .put("decodeMs", round1(decodeMs))
                            .put("colorizeMs", round1(colorizeMs))
                            .put("pssMb", round1(pssMb))
                            .put("srcMeanChroma", round2(srcStats.meanChroma))
                            .put("srcColorfulPct", round2(srcStats.colorfulPct))
                            .put("alreadyColored", isAlreadyColored)
                            .put("outMeanChroma", round2(outStats.meanChroma))
                            .put("outColorfulPct", round2(outStats.colorfulPct))
                            .put("stamp", onnxEngine.currentStamp() ?: JSONObject.NULL)
                            .put("error", JSONObject.NULL)

                        val shouldSaveRep = pageNum in REPRESENTATIVE_PAGES
                        val shouldSaveExtraColored = !shouldSaveRep && isAlreadyColored && extraColoredSaves < 5
                        if (shouldSaveRep || shouldSaveExtraColored) {
                            if (shouldSaveExtraColored) extraColoredSaves++
                            val prefix = "p%02d".format(pageNum)
                            saveJpeg(source, File(outDir, "${prefix}_orig.jpg"))
                            saveJpeg(colored, File(outDir, "${prefix}_colorized.jpg"))
                            pageObj.put("savedImages", true)
                        } else {
                            pageObj.put("savedImages", false)
                        }
                    } catch (t: Throwable) {
                        errorCount++
                        pageObj.put("error", "${t.javaClass.simpleName}: ${t.message}")
                        Log.e(TAG, "[COLOR_AUDIT] page=$pageNum (${entry.name}) failed", t)
                    } finally {
                        colored?.recycle()
                        source?.recycle()
                    }
                    pagesJson.put(pageObj)
                }
            }
        } finally {
            onnxEngine.close()
        }

        val sortedTimes = colorizeTimes.sorted()
        val totalColorizeMs = sortedTimes.sum()
        val avgMs = if (sortedTimes.isNotEmpty()) totalColorizeMs / sortedTimes.size else 0.0
        val medianMs = percentile(sortedTimes, 0.50)
        val p90Ms = percentile(sortedTimes, 0.90)
        val minMs = sortedTimes.firstOrNull() ?: 0.0
        val maxMs = sortedTimes.lastOrNull() ?: 0.0

        val summary = JSONObject()
            .put("title", "[Incase] Week at the Library [English]")
            .put("pageCount", pagesJson.length())
            .put("okCount", okCount)
            .put("errorCount", errorCount)
            .put("initMs", round1(initMs))
            .put("totalColorizeMs", round1(totalColorizeMs))
            .put("avgMs", round1(avgMs))
            .put("medianMs", round1(medianMs))
            .put("p90Ms", round1(p90Ms))
            .put("minMs", round1(minMs))
            .put("maxMs", round1(maxMs))
            .put("peakPssMb", round1(peakPssMb))
            .put("alreadyColoredCount", alreadyColoredCount)

        val deviceJson = JSONObject()
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .put("device", Build.DEVICE)
            .put("soc", if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else "unknown")
            .put("androidRelease", Build.VERSION.RELEASE)
            .put("sdkInt", Build.VERSION.SDK_INT)

        val report = JSONObject()
            .put("device", deviceJson)
            .put("backends", backendsJson)
            .put("summary", summary)
            .put("pages", pagesJson)

        val reportFile = File(outDir, "colorization_report.json")
        reportFile.writeText(report.toString(2))

        Log.i(
            TAG,
            "[COLOR_AUDIT] DONE pages=${pagesJson.length()} ok=$okCount err=$errorCount " +
                "initMs=${round1(initMs)} avgMs=${round1(avgMs)} medMs=${round1(medianMs)} " +
                "p90Ms=${round1(p90Ms)} maxMs=${round1(maxMs)} peakPssMb=${round1(peakPssMb)} " +
                "alreadyColored=$alreadyColoredCount report=${reportFile.absolutePath}",
        )
        assertTrue("Expected all pages to succeed, got $errorCount errors", errorCount == 0)
    }

    @Test
    fun benchmarkColorizationBackends10Pages() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cbzFile = File(CBZ_PATH)
        assertTrue("CBZ not found at $CBZ_PATH", cbzFile.isFile)

        val outDir = File(BACKENDS_OUTPUT_DIR)
        if (outDir.exists()) outDir.deleteRecursively()
        assertTrue("Failed to create $BACKENDS_OUTPUT_DIR", outDir.mkdirs())

        val targetPages = listOf(1, 5, 10, 14, 18, 22, 26, 30, 34, 39)
        val savePages = setOf(1, 10, 39)

        val decodedPages = mutableListOf<Pair<Int, Bitmap>>()
        ZipFile(cbzFile).use { zip ->
            val imageEntries = zip.entries().asSequence()
                .filter { !it.isDirectory && isImageEntry(it.name) }
                .sortedWith(naturalEntryComparator)
                .toList()
            for (pageNum in targetPages) {
                val entry = imageEntries[pageNum - 1]
                val opts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inScaled = false
                }
                val bmp = zip.getInputStream(entry).use { stream ->
                    BitmapFactory.decodeStream(stream, null, opts)
                } ?: throw IllegalStateException("Failed to decode page $pageNum")
                if (pageNum in savePages) {
                    saveJpeg(bmp, File(outDir, "p%02d_orig.jpg".format(pageNum)))
                }
                decodedPages.add(pageNum to bmp)
            }
        }

        val cpuRefPixels = mutableMapOf<Int, IntArray>()
        val resultsJson = JSONObject()

        try {
            // Backend A: ONNX CPU INT8 baseline
            val cpuResult = JSONObject()
            val cpuPages = JSONArray()
            val cpuTimes = mutableListOf<Double>()
            var cpuPeakPss = 0.0
            val onnxEngine = LiteRtMangaColorizationEngine(context, mode = LiteRtMangaColorizationEngine.Mode.CPU_W8_DYNAMIC)
            try {
                val tInit0 = System.nanoTime()
                val avail = onnxEngine.isAvailable()
                val initMs = (System.nanoTime() - tInit0) / 1_000_000.0
                cpuResult.put("available", avail)
                    .put("initMs", round1(initMs))
                    .put("stamp", onnxEngine.currentStamp() ?: JSONObject.NULL)

                for ((pageNum, src) in decodedPages) {
                    val t0 = System.nanoTime()
                    val colored = onnxEngine.colorize(src, pageNum.toLong())
                    val totalMs = (System.nanoTime() - t0) / 1_000_000.0
                    val pss = currentPssMb()
                    if (pss > cpuPeakPss) cpuPeakPss = pss
                    cpuTimes.add(totalMs)
                    if (pageNum in savePages) {
                        saveJpeg(colored, File(outDir, "p%02d_cpu.jpg".format(pageNum)))
                        val px = IntArray(colored.width * colored.height)
                        colored.getPixels(px, 0, colored.width, 0, 0, colored.width, colored.height)
                        cpuRefPixels[pageNum] = px
                    }
                    colored.recycle()
                    cpuPages.put(
                        JSONObject()
                            .put("page", pageNum)
                            .put("totalMs", round1(totalMs))
                            .put("pssMb", round1(pss)),
                    )
                }
            } finally {
                onnxEngine.close()
            }
            val cpuSorted = cpuTimes.sorted()
            cpuResult
                .put("avgMs", round1(cpuTimes.average()))
                .put("medianMs", round1(percentile(cpuSorted, 0.50)))
                .put("p90Ms", round1(percentile(cpuSorted, 0.90)))
                .put("minMs", round1(cpuSorted.firstOrNull() ?: 0.0))
                .put("maxMs", round1(cpuSorted.lastOrNull() ?: 0.0))
                .put("peakPssMb", round1(cpuPeakPss))
                .put("pages", cpuPages)
            resultsJson.put("onnxCpuInt8", cpuResult)

            // Backend B: LiteRT GPU FP16
            resultsJson.put(
                "litertGpuFp16",
                runLiteRtBackend(
                    label = "gpu",
                    modelPath = PROTO_FP16_MODEL,
                    accelerator = Accelerator.GPU,
                    env = Environment.create(context.applicationContext),
                    decodedPages = decodedPages,
                    savePages = savePages,
                    outDir = outDir,
                    cpuRefPixels = cpuRefPixels,
                ),
            )

            // Backend C: LiteRT NPU (try INT8 first, then FP16)
            val nativeLibDir = context.applicationInfo.nativeLibraryDir
            val npuEnv = Environment.create(
                context.applicationContext,
                mapOf(
                    Environment.Option.DispatchLibraryDir to nativeLibDir,
                    Environment.Option.CompilerPluginLibraryDir to nativeLibDir,
                ),
            )
            val npuInt8 = runLiteRtBackend(
                label = "npu",
                modelPath = PROTO_INT8_MODEL,
                accelerator = Accelerator.NPU,
                env = npuEnv,
                decodedPages = decodedPages,
                savePages = savePages,
                outDir = outDir,
                cpuRefPixels = cpuRefPixels,
                closeEnv = false,
            )
            resultsJson.put("litertNpuInt8", npuInt8)
            if (!npuInt8.optBoolean("available", false)) {
                val npuFp16 = runLiteRtBackend(
                    label = "npu_fp16",
                    modelPath = PROTO_FP16_MODEL,
                    accelerator = Accelerator.NPU,
                    env = npuEnv,
                    decodedPages = decodedPages,
                    savePages = savePages,
                    outDir = outDir,
                    cpuRefPixels = cpuRefPixels,
                    closeEnv = true,
                )
                resultsJson.put("litertNpuFp16", npuFp16)
            } else {
                runCatching { npuEnv.close() }
            }
        } finally {
            decodedPages.forEach { (_, bmp) -> bmp.recycle() }
        }

        val deviceJson = JSONObject()
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .put("device", Build.DEVICE)
            .put("soc", if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else "unknown")
            .put("androidRelease", Build.VERSION.RELEASE)
            .put("sdkInt", Build.VERSION.SDK_INT)

        val report = JSONObject()
            .put("device", deviceJson)
            .put("pages", JSONArray(targetPages))
            .put("backends", resultsJson)

        val reportFile = File(outDir, "backend_benchmark_10p.json")
        reportFile.writeText(report.toString(2))
        Log.i(TAG, "[COLOR_BACKENDS] DONE report=${reportFile.absolutePath}")
        assertTrue(
            "Expected LiteRT GPU FP16 to succeed",
            resultsJson.optJSONObject("litertGpuFp16")?.optBoolean("available", false) == true,
        )
    }

    @Test
    fun verifyColorizationImprovements10Pages() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cbzFile = File(CBZ_PATH)
        assertTrue("CBZ not found at $CBZ_PATH", cbzFile.isFile)

        val outDir = File("/sdcard/Download/houri_colorization_verify")
        if (outDir.exists()) outDir.deleteRecursively()
        assertTrue("Failed to create ${outDir.absolutePath}", outDir.mkdirs())

        val targetPages = listOf(1, 5, 10, 14, 18, 22, 26, 30, 34, 39)
        val savePages = setOf(1, 10, 39)

        val decodedPages = mutableListOf<Pair<Int, Bitmap>>()
        ZipFile(cbzFile).use { zip ->
            val imageEntries = zip.entries().asSequence()
                .filter { !it.isDirectory && isImageEntry(it.name) }
                .sortedWith(naturalEntryComparator)
                .toList()
            for (pageNum in targetPages) {
                val entry = imageEntries[pageNum - 1]
                val opts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inScaled = false
                }
                val bmp = zip.getInputStream(entry).use { stream ->
                    BitmapFactory.decodeStream(stream, null, opts)
                } ?: throw IllegalStateException("Failed to decode page $pageNum")
                decodedPages.add(pageNum to bmp)
            }
        }

        // 1. Verify PageColorDetector on synthetic full-color + all 10 sepia pages
        val synth = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888)
        val synthPx = IntArray(80 * 80) { i ->
            when (i / (80 * 20)) {
                0 -> (0xFF shl 24) or (220 shl 16) or (60 shl 8) or 60
                1 -> (0xFF shl 24) or (60 shl 16) or (200 shl 8) or 80
                2 -> (0xFF shl 24) or (60 shl 16) or (120 shl 8) or 230
                else -> (0xFF shl 24) or (230 shl 16) or (190 shl 8) or 50
            }
        }
        synth.setPixels(synthPx, 0, 80, 0, 0, 80, 80)
        val synthCheck = PageColorDetector.analyze(synth, stride = 1)
        synth.recycle()
        assertTrue("Synthetic full-color bitmap must be detected: $synthCheck", synthCheck.isAlreadyColored)

        val engine = LiteRtMangaColorizationEngine(context)
        val pagesJson = JSONArray()
        val times = mutableListOf<Double>()
        var peakPss = 0.0
        try {
            val tInit0 = System.nanoTime()
            val avail = engine.isAvailable()
            val initMs = (System.nanoTime() - tInit0) / 1_000_000.0
            assertTrue("LiteRtMangaColorizationEngine unavailable: ${engine.initializationError()}", avail)

            for ((pageNum, src) in decodedPages) {
                val detector = PageColorDetector.analyze(src)
                assertTrue(
                    "Sepia page $pageNum should not be skipped as full-color: $detector",
                    !detector.isAlreadyColored,
                )

                val t0 = System.nanoTime()
                val colored = engine.colorize(src, pageNum.toLong())
                val totalMs = (System.nanoTime() - t0) / 1_000_000.0
                val pss = currentPssMb()
                if (pss > peakPss) peakPss = pss
                times.add(totalMs)

                if (pageNum in savePages) {
                    saveJpeg(src, File(outDir, "p%02d_orig.jpg".format(pageNum)))
                    saveJpeg(colored, File(outDir, "p%02d_litert.jpg".format(pageNum)))
                    if (pageNum == 10) {
                        val warm = MangaColorizationImageProcessing.combineColoredWithSource(
                            src,
                            colored,
                            ColorizationPostParams(saturation = 1.0f, warmth = 0.22f, protectPaperMargins = true),
                        )
                        saveJpeg(warm, File(outDir, "p10_litert_warm.jpg"))
                        warm.recycle()
                    }
                }
                colored.recycle()

                pagesJson.put(
                    JSONObject()
                        .put("page", pageNum)
                        .put("totalMs", round1(totalMs))
                        .put("pssMb", round1(pss))
                        .put("detectorRatio", round2(detector.colorfulRatio.toDouble()))
                        .put("detectorBins", detector.occupiedHueBins)
                        .put("detectorHueStd", round1(detector.circularHueStdDeg.toDouble())),
                )
            }

            val sorted = times.sorted()
            val report = JSONObject()
                .put("stamp", engine.currentStamp())
                .put("initMs", round1(initMs))
                .put("avgMs", round1(times.average()))
                .put("medianMs", round1(percentile(sorted, 0.50)))
                .put("p90Ms", round1(percentile(sorted, 0.90)))
                .put("minMs", round1(sorted.firstOrNull() ?: 0.0))
                .put("maxMs", round1(sorted.lastOrNull() ?: 0.0))
                .put("peakPssMb", round1(peakPss))
                .put("pages", pagesJson)

            val outFile = File(outDir, "verify_10p.json")
            outFile.writeText(report.toString(2))
            Log.i(
                TAG,
                "[COLOR_VERIFY] DONE initMs=${round1(initMs)} medMs=${round1(percentile(sorted, 0.50))} " +
                    "avgMs=${round1(times.average())} peakPssMb=${round1(peakPss)}",
            )
        } finally {
            engine.close()
            decodedPages.forEach { (_, bmp) -> bmp.recycle() }
        }
    }

    @Test
    fun benchmarkColorizationSpanish60Pages() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val rootDir = File(ES_ROOT_DIR)
        assertTrue("Spanish titles root not found at $ES_ROOT_DIR", rootDir.isDirectory)

        val titleDirs = rootDir.listFiles { file -> file.isDirectory }
            ?.sortedBy { it.name.lowercase() }
            ?: emptyList()
        assertTrue("Expected Spanish title directories in $ES_ROOT_DIR", titleDirs.isNotEmpty())

        val outDir = File(ES_OUTPUT_DIR)
        if (outDir.exists()) outDir.deleteRecursively()
        assertTrue("Failed to create $ES_OUTPUT_DIR", outDir.mkdirs())

        val engine = LiteRtMangaColorizationEngine(context)
        val tInit0 = System.nanoTime()
        val available = engine.isAvailable()
        val initMs = (System.nanoTime() - tInit0) / 1_000_000.0
        assertTrue("LiteRtMangaColorizationEngine unavailable: ${engine.initializationError()}", available)

        val titlesJson = JSONArray()
        val globalTimes = mutableListOf<Double>()
        var globalTotalPages = 0
        var globalColorized = 0
        var globalSkipped = 0
        var globalErrors = 0
        var globalPeakPss = 0.0

        try {
            titleDirs.forEachIndexed { titleIdx, titleDir ->
                val titleNum = titleIdx + 1
                val cbzFile = titleDir.listFiles { f -> f.isFile && f.name.lowercase().endsWith(".cbz") }
                    ?.sortedBy { it.name.lowercase() }
                    ?.firstOrNull()
                    ?: throw IllegalStateException("No CBZ found in ${titleDir.absolutePath}")

                val titleTimes = mutableListOf<Double>()
                val pagesJson = JSONArray()
                var totalEntriesInCbz = 0
                var titleColorized = 0
                var titleSkipped = 0
                var titleErrors = 0
                var titlePeakPss = 0.0
                var savedPairs = 0
                var savedSkipped = 0

                ZipFile(cbzFile).use { zip ->
                    val imageEntries = zip.entries().asSequence()
                        .filter { !it.isDirectory && isImageEntry(it.name) }
                        .sortedWith(naturalEntryComparator)
                        .toList()
                    totalEntriesInCbz = imageEntries.size
                    assertTrue("No images in ${cbzFile.absolutePath}", totalEntriesInCbz > 0)

                    val selectedIndices = if (totalEntriesInCbz <= 10) {
                        (0 until totalEntriesInCbz).toList()
                    } else {
                        (0 until 10).map { i -> (i * (totalEntriesInCbz - 1)) / 9 }.distinct()
                    }

                    selectedIndices.forEachIndexed { sampleIdx, entryIdx ->
                        val entry = imageEntries[entryIdx]
                        val pageNum = entryIdx + 1
                        globalTotalPages++

                        val pageObj = JSONObject()
                            .put("sampleIndex", sampleIdx + 1)
                            .put("page", pageNum)
                            .put("entryName", entry.name)

                        var source: Bitmap? = null
                        var colored: Bitmap? = null
                        try {
                            val tDec0 = System.nanoTime()
                            val opts = BitmapFactory.Options().apply {
                                inPreferredConfig = Bitmap.Config.ARGB_8888
                                inScaled = false
                            }
                            source = zip.getInputStream(entry).use { stream ->
                                BitmapFactory.decodeStream(stream, null, opts)
                            } ?: throw IllegalStateException("Failed to decode ${entry.name}")
                            val decodeMs = (System.nanoTime() - tDec0) / 1_000_000.0

                            val detector = PageColorDetector.analyze(source)
                            pageObj
                                .put("width", source.width)
                                .put("height", source.height)
                                .put("decodeMs", round1(decodeMs))
                                .put("detectorRatio", round2(detector.colorfulRatio.toDouble()))
                                .put("detectorBins", detector.occupiedHueBins)
                                .put("detectorHueStd", round1(detector.circularHueStdDeg.toDouble()))

                            if (detector.isAlreadyColored) {
                                titleSkipped++
                                globalSkipped++
                                val pss = currentPssMb()
                                if (pss > titlePeakPss) titlePeakPss = pss
                                if (pss > globalPeakPss) globalPeakPss = pss
                                pageObj
                                    .put("skippedAlreadyColored", true)
                                    .put("colorizeMs", 0.0)
                                    .put("pssMb", round1(pss))
                                    .put("error", JSONObject.NULL)

                                if (savedSkipped < 2) {
                                    saveJpeg(source, File(outDir, "t%02d_p%02d_skipped_orig.jpg".format(titleNum, pageNum)))
                                    savedSkipped++
                                }
                            } else {
                                val tCol0 = System.nanoTime()
                                colored = engine.colorize(source, (titleNum * 1000L + pageNum))
                                val colorizeMs = (System.nanoTime() - tCol0) / 1_000_000.0
                                val pss = currentPssMb()
                                if (pss > titlePeakPss) titlePeakPss = pss
                                if (pss > globalPeakPss) globalPeakPss = pss

                                titleTimes.add(colorizeMs)
                                globalTimes.add(colorizeMs)
                                titleColorized++
                                globalColorized++

                                pageObj
                                    .put("skippedAlreadyColored", false)
                                    .put("colorizeMs", round1(colorizeMs))
                                    .put("pssMb", round1(pss))
                                    .put("error", JSONObject.NULL)

                                if ((savedPairs == 0) || (sampleIdx == 5 && savedPairs < 2)) {
                                    saveJpeg(source, File(outDir, "t%02d_p%02d_orig.jpg".format(titleNum, pageNum)))
                                    saveJpeg(colored, File(outDir, "t%02d_p%02d_colorized.jpg".format(titleNum, pageNum)))
                                    savedPairs++
                                }
                            }
                        } catch (t: Throwable) {
                            titleErrors++
                            globalErrors++
                            pageObj.put("error", "${t.javaClass.simpleName}: ${t.message}")
                            Log.e(TAG, "[COLOR_ES60] title=$titleNum page=$pageNum failed", t)
                        } finally {
                            colored?.recycle()
                            source?.recycle()
                        }
                        pagesJson.put(pageObj)
                    }
                }

                val sortedTitle = titleTimes.sorted()
                titlesJson.put(
                    JSONObject()
                        .put("titleIndex", titleNum)
                        .put("title", titleDir.name)
                        .put("totalPagesInCbz", totalEntriesInCbz)
                        .put("sampledCount", pagesJson.length())
                        .put("colorizedCount", titleColorized)
                        .put("skippedAlreadyColoredCount", titleSkipped)
                        .put("errorCount", titleErrors)
                        .put("avgMs", if (titleTimes.isNotEmpty()) round1(titleTimes.average()) else 0.0)
                        .put("medianMs", round1(percentile(sortedTitle, 0.50)))
                        .put("p90Ms", round1(percentile(sortedTitle, 0.90)))
                        .put("peakPssMb", round1(titlePeakPss))
                        .put("pages", pagesJson),
                )
                Log.i(
                    TAG,
                    "[COLOR_ES60] T$titleNum '${titleDir.name}': sampled=${pagesJson.length()} " +
                        "colorized=$titleColorized skipped=$titleSkipped err=$titleErrors " +
                        "medMs=${round1(percentile(sortedTitle, 0.50))}",
                )
            }
        } finally {
            engine.close()
        }

        val sortedGlobal = globalTimes.sorted()
        val summary = JSONObject()
            .put("stamp", engine.currentStamp() ?: LiteRtMangaColorizationEngine.STAMP)
            .put("titleCount", titlesJson.length())
            .put("totalPagesSampled", globalTotalPages)
            .put("colorizedCount", globalColorized)
            .put("skippedAlreadyColoredCount", globalSkipped)
            .put("errorCount", globalErrors)
            .put("initMs", round1(initMs))
            .put("totalColorizeMs", round1(globalTimes.sum()))
            .put("avgMs", if (globalTimes.isNotEmpty()) round1(globalTimes.average()) else 0.0)
            .put("medianMs", round1(percentile(sortedGlobal, 0.50)))
            .put("p90Ms", round1(percentile(sortedGlobal, 0.90)))
            .put("minMs", round1(sortedGlobal.firstOrNull() ?: 0.0))
            .put("maxMs", round1(sortedGlobal.lastOrNull() ?: 0.0))
            .put("peakPssMb", round1(globalPeakPss))

        val deviceJson = JSONObject()
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .put("device", Build.DEVICE)
            .put("soc", if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else "unknown")
            .put("androidRelease", Build.VERSION.RELEASE)
            .put("sdkInt", Build.VERSION.SDK_INT)

        val report = JSONObject()
            .put("device", deviceJson)
            .put("summary", summary)
            .put("titles", titlesJson)

        val reportFile = File(outDir, "colorization_es60_report.json")
        reportFile.writeText(report.toString(2))
        Log.i(
            TAG,
            "[COLOR_ES60] DONE sampled=$globalTotalPages colorized=$globalColorized skipped=$globalSkipped " +
                "err=$globalErrors medMs=${round1(percentile(sortedGlobal, 0.50))} " +
                "avgMs=${if (globalTimes.isNotEmpty()) round1(globalTimes.average()) else 0.0} " +
                "peakPssMb=${round1(globalPeakPss)}",
        )
        assertTrue("Expected 0 errors in 60-page Spanish colorization audit, got $globalErrors", globalErrors == 0)
    }

    @Test
    fun verifySpanish6TitlesHqFix() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val rootDir = File(ES_ROOT_DIR)
        assertTrue("Spanish titles root not found at $ES_ROOT_DIR", rootDir.isDirectory)

        val titleDirs = rootDir.listFiles { file -> file.isDirectory }
            ?.sortedBy { it.name.lowercase() }
            ?: emptyList()
        assertTrue("Expected Spanish title directories in $ES_ROOT_DIR", titleDirs.isNotEmpty())

        val outDir = File("/sdcard/Download/houri_colorization_hq_fix")
        if (outDir.exists()) outDir.deleteRecursively()
        assertTrue("Failed to create ${outDir.absolutePath}", outDir.mkdirs())

        val engine = LiteRtMangaColorizationEngine(context)
        val tInit0 = System.nanoTime()
        val available = engine.isAvailable()
        val initMs = (System.nanoTime() - tInit0) / 1_000_000.0
        assertTrue("LiteRtMangaColorizationEngine unavailable: ${engine.initializationError()}", available)

        val pagesJson = JSONArray()
        val times = mutableListOf<Double>()
        var peakPss = 0.0

        try {
            titleDirs.forEachIndexed { idx, titleDir ->
                val titleNum = idx + 1
                val cbzFile = titleDir.listFiles { f -> f.isFile && f.name.lowercase().endsWith(".cbz") }
                    ?.sortedBy { it.name.lowercase() }
                    ?.firstOrNull()
                    ?: throw IllegalStateException("No CBZ found in ${titleDir.absolutePath}")

                ZipFile(cbzFile).use { zip ->
                    val firstEntry = zip.entries().asSequence()
                        .filter { !it.isDirectory && isImageEntry(it.name) }
                        .sortedWith(naturalEntryComparator)
                        .first()

                    val opts = BitmapFactory.Options().apply {
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                        inScaled = false
                    }
                    val source = zip.getInputStream(firstEntry).use { stream ->
                        BitmapFactory.decodeStream(stream, null, opts)
                    } ?: throw IllegalStateException("Failed to decode ${firstEntry.name}")

                    var colored: Bitmap? = null
                    try {
                        val t0 = System.nanoTime()
                        colored = engine.colorize(source, titleNum * 1000L + 1L)
                        val colorizeMs = (System.nanoTime() - t0) / 1_000_000.0
                        val pss = currentPssMb()
                        if (pss > peakPss) peakPss = pss
                        times.add(colorizeMs)

                        saveJpeg(colored, File(outDir, "t%02d_p01_hq.jpg".format(titleNum)))
                        pagesJson.put(
                            JSONObject()
                                .put("titleIndex", titleNum)
                                .put("title", titleDir.name)
                                .put("width", source.width)
                                .put("height", source.height)
                                .put("colorizeMs", round1(colorizeMs))
                                .put("pssMb", round1(pss)),
                        )
                    } finally {
                        colored?.recycle()
                        source.recycle()
                    }
                }
            }
        } finally {
            engine.close()
        }

        val sorted = times.sorted()
        val report = JSONObject()
            .put("stamp", engine.currentStamp() ?: LiteRtMangaColorizationEngine.STAMP)
            .put("initMs", round1(initMs))
            .put("avgMs", round1(times.average()))
            .put("medianMs", round1(percentile(sorted, 0.50)))
            .put("p90Ms", round1(percentile(sorted, 0.90)))
            .put("peakPssMb", round1(peakPss))
            .put("pages", pagesJson)

        File(outDir, "hq_fix_report.json").writeText(report.toString(2))
        Log.i(TAG, "[COLOR_HQ_FIX] DONE initMs=${round1(initMs)} medMs=${round1(percentile(sorted, 0.50))} peakPssMb=${round1(peakPss)}")
    }

    private fun runLiteRtBackend(
        label: String,
        modelPath: String,
        accelerator: Accelerator,
        env: Environment,
        decodedPages: List<Pair<Int, Bitmap>>,
        savePages: Set<Int>,
        outDir: File,
        cpuRefPixels: Map<Int, IntArray>,
        closeEnv: Boolean = true,
    ): JSONObject {
        val result = JSONObject().put("modelPath", modelPath).put("accelerator", accelerator.name)
        var model: CompiledModel? = null
        try {
            val tInit0 = System.nanoTime()
            model = CompiledModel.create(modelPath, CompiledModel.Options(accelerator), env)
            val inputBuffers = model.createInputBuffers()
            val outputBuffers = model.createOutputBuffers()
            val initMs = (System.nanoTime() - tInit0) / 1_000_000.0
            result.put("available", true).put("initMs", round1(initMs))

            val pagesJson = JSONArray()
            val totalTimes = mutableListOf<Double>()
            val inferTimes = mutableListOf<Double>()
            val psnrValues = mutableListOf<Double>()
            var peakPss = 0.0

            try {
                for ((pageNum, source) in decodedPages) {
                    val t0 = System.nanoTime()
                    val preprocessed = MangaColorizationPreprocessor.grayPlane(source, PROTO_WIDTH, PROTO_HEIGHT)
                    val input = FloatArray(5 * PROTO_WIDTH * PROTO_HEIGHT)
                    System.arraycopy(preprocessed.plane, 0, input, 0, preprocessed.plane.size)
                    val tPre = System.nanoTime()

                    inputBuffers[0].writeFloat(input)
                    model.run(inputBuffers, outputBuffers)
                    val rawOut = outputBuffers[0].readFloat()
                    val tInfer = System.nanoTime()

                    val coloredWork = MangaColorizationImageProcessing.interleavedRgb01ToBitmap(
                        rawOut,
                        PROTO_WIDTH,
                        PROTO_HEIGHT,
                    )
                    val colored = try {
                        MangaColorizationImageProcessing.combineColoredWithSource(source, coloredWork)
                    } finally {
                        coloredWork.recycle()
                    }
                    val tEnd = System.nanoTime()

                    val preMs = (tPre - t0) / 1_000_000.0
                    val inferMs = (tInfer - tPre) / 1_000_000.0
                    val postMs = (tEnd - tInfer) / 1_000_000.0
                    val totalMs = (tEnd - t0) / 1_000_000.0
                    val pss = currentPssMb()
                    if (pss > peakPss) peakPss = pss
                    totalTimes.add(totalMs)
                    inferTimes.add(inferMs)

                    val pageObj = JSONObject()
                        .put("page", pageNum)
                        .put("preprocessMs", round1(preMs))
                        .put("inferMs", round1(inferMs))
                        .put("postprocessMs", round1(postMs))
                        .put("totalMs", round1(totalMs))
                        .put("pssMb", round1(pss))

                    if (pageNum in savePages) {
                        saveJpeg(colored, File(outDir, "p%02d_%s.jpg".format(pageNum, label)))
                        cpuRefPixels[pageNum]?.let { refPx ->
                            val psnr = computePsnr(refPx, colored)
                            psnrValues.add(psnr)
                            pageObj.put("psnrVsCpuDb", round2(psnr))
                        }
                    }
                    colored.recycle()
                    pagesJson.put(pageObj)
                }
            } finally {
                inputBuffers.forEach { runCatching { it.close() } }
                outputBuffers.forEach { runCatching { it.close() } }
            }

            val sortedTotals = totalTimes.sorted()
            val sortedInfers = inferTimes.sorted()
            result
                .put("avgMs", round1(totalTimes.average()))
                .put("medianMs", round1(percentile(sortedTotals, 0.50)))
                .put("p90Ms", round1(percentile(sortedTotals, 0.90)))
                .put("minMs", round1(sortedTotals.firstOrNull() ?: 0.0))
                .put("maxMs", round1(sortedTotals.lastOrNull() ?: 0.0))
                .put("avgInferMs", round1(inferTimes.average()))
                .put("medianInferMs", round1(percentile(sortedInfers, 0.50)))
                .put("peakPssMb", round1(peakPss))
                .put("meanPsnrVsCpuDb", if (psnrValues.isNotEmpty()) round2(psnrValues.average()) else JSONObject.NULL)
                .put("pages", pagesJson)
                .put("error", JSONObject.NULL)
        } catch (t: Throwable) {
            result
                .put("available", false)
                .put("error", "${t.javaClass.simpleName}: ${t.message} | cause=${t.cause?.message}")
            Log.w(TAG, "[COLOR_BACKENDS] $label failed", t)
        } finally {
            model?.let { runCatching { it.close() } }
            if (closeEnv) runCatching { env.close() }
        }
        return result
    }

    @Test
    fun benchmarkColorization20PagesRedmi() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val outDir = File("/sdcard/Download/houri_colorization_20p_redmi")
        if (outDir.exists()) outDir.deleteRecursively()
        val origDir = File(outDir, "orig").apply { mkdirs() }
        val litertDir = File(outDir, "litert").apply { mkdirs() }
        val onnxDir = File(outDir, "onnx").apply { mkdirs() }
        assertTrue("Failed to create output dirs", outDir.isDirectory && origDir.isDirectory && litertDir.isDirectory && onnxDir.isDirectory)

        val weekCbz = File(CBZ_PATH)
        assertTrue("Week at the Library CBZ not found at $CBZ_PATH", weekCbz.isFile)
        val poolDir = File(ES_ROOT_DIR, "Jugando con agua en la piscina")
        val poolCbz = poolDir.listFiles { f -> f.isFile && f.extension.equals("cbz", ignoreCase = true) }?.firstOrNull()
            ?: error("Jugando con agua CBZ not found in ${poolDir.absolutePath}")

        data class Spec(val id: String, val title: String, val cbz: File, val pages: List<Int>)
        val specs = listOf(
            Spec("week_library", "[Incase] Week at the Library [English]", weekCbz, listOf(1, 5, 9, 13, 17, 21, 25, 29, 34, 39)),
            Spec("jugando_agua", "Jugando con agua en la piscina", poolCbz, listOf(1, 4, 8, 11, 15, 19, 23, 27, 30, 34)),
        )

        data class Sample(
            val dataset: String,
            val title: String,
            val page: Int,
            val entry: String,
            val cbz: File,
        )
        val samples = mutableListOf<Sample>()
        for (spec in specs) {
            ZipFile(spec.cbz).use { zip ->
                val entries = zip.entries().asSequence()
                    .filter { !it.isDirectory && isImageEntry(it.name) }
                    .sortedWith(naturalEntryComparator)
                    .toList()
                for (p in spec.pages) {
                    val idx = (p - 1).coerceIn(0, entries.lastIndex)
                    samples.add(Sample(spec.id, spec.title, p, entries[idx].name, spec.cbz))
                }
            }
        }
        assertTrue("Expected 20 samples, got ${samples.size}", samples.size == 20)

        val litertTimes = mutableListOf<Double>()
        val onnxTimes = mutableListOf<Double>()
        var litertInitMs = 0.0
        var onnxInitMs = 0.0
        var litertPeakPss = 0.0
        var onnxPeakPss = 0.0
        val pageRecords = mutableMapOf<String, JSONObject>()

        // Pass 1: LiteRT HQ (512x768 W8A32)
        val litertEngine = LiteRtMangaColorizationEngine(context)
        try {
            val tInit = System.nanoTime()
            val avail = litertEngine.isAvailable()
            litertInitMs = (System.nanoTime() - tInit) / 1_000_000.0
            assertTrue("LiteRtMangaColorizationEngine unavailable: ${litertEngine.initializationError()}", avail)

            for ((i, s) in samples.withIndex()) {
                val key = "${s.dataset}_p%02d".format(s.page)
                val bytes = ZipFile(s.cbz).use { z -> z.getInputStream(z.getEntry(s.entry)).readBytes() }
                val orig = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    ?: error("Failed to decode $key (${s.entry})")
                try {
                    val srcW = orig.width
                    val srcH = orig.height
                    val px = IntArray(srcW * srcH)
                    orig.getPixels(px, 0, srcW, 0, 0, srcW, srcH)
                    val gray = MangaColorizationPreprocessor.grayLFromArgb(px)
                    val gp = MangaColorizationPreprocessor.planeFromGray(gray, srcW, srcH, 32, 32)
                    val scScore = gp.score
                    val smoothingApplied = gp.smoothingApplied
                    val colorDet = PageColorDetector.analyze(orig)
                    val lrScale = min(512.0 / srcW, 768.0 / srcH)
                    val lrW = (srcW * lrScale).roundToInt().coerceIn(1, 512)
                    val lrH = (srcH * lrScale).roundToInt().coerceIn(1, 768)

                    saveJpeg92(orig, File(origDir, "$key.jpg"))
                    val t0 = System.nanoTime()
                    val colored = litertEngine.colorize(orig, 0L)
                    val ms = (System.nanoTime() - t0) / 1_000_000.0
                    val pss = currentPssMb()
                    if (pss > litertPeakPss) litertPeakPss = pss
                    litertTimes.add(ms)
                    val lrChroma = measureChromaStats(colored)
                    saveJpeg92(colored, File(litertDir, "$key.jpg"))
                    colored.recycle()

                    val aspect = when {
                        srcW > srcH * 1.05 -> "landscape"
                        srcH > srcW * 1.05 -> "portrait"
                        else -> "square"
                    }
                    val shortSide = min(srcW, srcH).coerceAtLeast(1)
                    var scale = 512f / shortSide
                    val longSide = max(srcW, srcH)
                    if (longSide * scale > 1536f) scale = 1536f / longSide
                    val ow = (((srcW * scale).toInt() / 32) * 32).coerceAtLeast(32)
                    val oh = (((srcH * scale).toInt() / 32) * 32).coerceAtLeast(32)

                    val obj = JSONObject()
                        .put("index", i + 1)
                        .put("key", key)
                        .put("dataset", s.dataset)
                        .put("title", s.title)
                        .put("page", s.page)
                        .put("srcW", srcW)
                        .put("srcH", srcH)
                        .put("aspect", aspect)
                        .put("onnxWork", "${ow}x$oh")
                        .put("litertContent", "${lrW}x$lrH")
                        .put("litertVsOnnxPixelRatio", round2((lrW * lrH).toDouble() / (ow * oh)))
                        .put("alreadyColored", colorDet.isAlreadyColored)
                        .put("colorfulRatio", round2(colorDet.colorfulRatio.toDouble()))
                        .put("circularHueStdDeg", round1(colorDet.circularHueStdDeg.toDouble()))
                        .put("screentoneScore", round2(scScore.toDouble()))
                        .put("smoothingApplied", smoothingApplied)
                        .put("litertMs", round1(ms))
                        .put("litertPssMb", round1(pss))
                        .put("litertMeanChroma", round2(lrChroma.meanChroma))
                        .put("litertColorfulPct", round2(lrChroma.colorfulPct))
                    pageRecords[key] = obj
                    Log.i(TAG, "[20P_REDMI] LiteRT ${i + 1}/20 $key ${srcW}x$srcH -> ${round1(ms)}ms pss=${round1(pss)}MB")
                } finally {
                    orig.recycle()
                }
            }
        } finally {
            runCatching { litertEngine.close() }
        }
        System.gc()

        // Pass 2: LiteRT CPU W8 (replaces removed ONNX INT8)
        val onnxEngine = LiteRtMangaColorizationEngine(context, mode = LiteRtMangaColorizationEngine.Mode.CPU_W8_DYNAMIC)
        try {
            val tInit = System.nanoTime()
            val avail = onnxEngine.isAvailable()
            onnxInitMs = (System.nanoTime() - tInit) / 1_000_000.0
            assertTrue("OnnxMangaColorizationEngine unavailable", avail)

            for ((i, s) in samples.withIndex()) {
                val key = "${s.dataset}_p%02d".format(s.page)
                val bytes = ZipFile(s.cbz).use { z -> z.getInputStream(z.getEntry(s.entry)).readBytes() }
                val orig = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    ?: error("Failed to decode $key (${s.entry})")
                try {
                    val t0 = System.nanoTime()
                    val colored = onnxEngine.colorize(orig, 0L)
                    val ms = (System.nanoTime() - t0) / 1_000_000.0
                    val pss = currentPssMb()
                    if (pss > onnxPeakPss) onnxPeakPss = pss
                    onnxTimes.add(ms)
                    val onnxChroma = measureChromaStats(colored)
                    saveJpeg92(colored, File(onnxDir, "$key.jpg"))

                    val litertBmp = BitmapFactory.decodeFile(File(litertDir, "$key.jpg").absolutePath)
                    val (psnr, mae) = try {
                        computePsnrAndMae(colored, litertBmp)
                    } finally {
                        litertBmp?.recycle()
                        colored.recycle()
                    }

                    val obj = checkNotNull(pageRecords[key])
                    obj.put("onnxMs", round1(ms))
                        .put("onnxPssMb", round1(pss))
                        .put("onnxMeanChroma", round2(onnxChroma.meanChroma))
                        .put("onnxColorfulPct", round2(onnxChroma.colorfulPct))
                        .put("psnrLitertVsOnnxDb", round2(psnr))
                        .put("maeLitertVsOnnx", round2(mae))
                    Log.i(TAG, "[20P_REDMI] ONNX ${i + 1}/20 $key -> ${round1(ms)}ms pss=${round1(pss)}MB psnr=${round2(psnr)}dB")
                } finally {
                    orig.recycle()
                }
            }
        } finally {
            runCatching { onnxEngine.close() }
        }

        val sortedLr = litertTimes.sorted()
        val sortedOnnx = onnxTimes.sorted()
        val pagesArr = JSONArray()
        for (s in samples) {
            pagesArr.put(pageRecords["${s.dataset}_p%02d".format(s.page)])
        }

        val summary = JSONObject()
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL} (${Build.HARDWARE})")
            .put("totalPages", samples.size)
            .put(
                "litertHq",
                JSONObject()
                    .put("initMs", round1(litertInitMs))
                    .put("avgMs", round1(litertTimes.average()))
                    .put("medianMs", round1(percentile(sortedLr, 0.50)))
                    .put("p90Ms", round1(percentile(sortedLr, 0.90)))
                    .put("peakPssMb", round1(litertPeakPss)),
            )
            .put(
                "onnxInt8",
                JSONObject()
                    .put("initMs", round1(onnxInitMs))
                    .put("avgMs", round1(onnxTimes.average()))
                    .put("medianMs", round1(percentile(sortedOnnx, 0.50)))
                    .put("p90Ms", round1(percentile(sortedOnnx, 0.90)))
                    .put("peakPssMb", round1(onnxPeakPss)),
            )
            .put("pages", pagesArr)

        File(outDir, "report_20p_redmi.json").writeText(summary.toString(2))
        Log.i(TAG, "[20P_REDMI] COMPLETE litertAvg=${round1(litertTimes.average())}ms onnxAvg=${round1(onnxTimes.average())}ms")
    }

    @Test
    fun verifyQnn252NpuUnlock() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val outDir = File("/sdcard/Download/houri_qnn252_verify")
        if (outDir.exists()) outDir.deleteRecursively()
        assertTrue("Failed to create ${outDir.absolutePath}", outDir.mkdirs())

        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val libsJson = JSONObject()
        listOf(
            "libQnnSystem.so",
            "libQnnHtp.so",
            "libQnnHtpPrepare.so",
            "libQnnHtpV73Stub.so",
            "libQnnHtpV73Skel.so",
            "libLiteRtCompilerPlugin_Qualcomm.so",
            "libLiteRtDispatch_Qualcomm.so",
        ).forEach { name ->
            val f = File(nativeLibDir, name)
            libsJson.put(name, if (f.exists()) f.length() else -1L)
        }
        Log.i(TAG, "[QNN252] nativeLibs=$libsJson")

        val npuEnv = Environment.create(
            context.applicationContext,
            mapOf(
                Environment.Option.DispatchLibraryDir to nativeLibDir,
                Environment.Option.CompilerPluginLibraryDir to nativeLibDir,
            ),
        )
        val cpuEnv = Environment.create(context.applicationContext)

        fun probeModel(assetOrPath: String, isAsset: Boolean, accel: Accelerator, env: Environment, runs: Int = 5): JSONObject {
            val res = JSONObject().put("model", assetOrPath).put("accelerator", accel.name)
            var compiled: CompiledModel? = null
            try {
                val modelFile = if (isAsset) {
                    val dst = File(context.cacheDir, File(assetOrPath).name)
                    context.assets.open(assetOrPath).use { inp -> dst.outputStream().use { out -> inp.copyTo(out) } }
                    dst
                } else {
                    File(assetOrPath)
                }
                val t0 = System.nanoTime()
                compiled = CompiledModel.create(modelFile.absolutePath, CompiledModel.Options(accel), env)
                val inBufs = compiled.createInputBuffers()
                val outBufs = compiled.createOutputBuffers()
                val compileMs = (System.nanoTime() - t0) / 1_000_000.0
                try {
                    // Warm-up
                    compiled.run(inBufs, outBufs)
                    val times = mutableListOf<Double>()
                    repeat(runs) {
                        val tr = System.nanoTime()
                        compiled.run(inBufs, outBufs)
                        times.add((System.nanoTime() - tr) / 1_000_000.0)
                    }
                    val sorted = times.sorted()
                    res.put("available", true)
                        .put("compileMs", round1(compileMs))
                        .put("medianInferMs", round2(percentile(sorted, 0.50)))
                        .put("avgInferMs", round2(times.average()))
                        .put("pssMb", round1(currentPssMb()))
                    Log.i(TAG, "[QNN252] OK $assetOrPath (${accel.name}) compile=${round1(compileMs)}ms medInfer=${round2(percentile(sorted, 0.50))}ms")
                } finally {
                    inBufs.forEach { runCatching { it.close() } }
                    outBufs.forEach { runCatching { it.close() } }
                }
            } catch (t: Throwable) {
                res.put("available", false)
                    .put("error", "${t.javaClass.simpleName}: ${t.message} | cause=${t.cause?.message}")
                Log.w(TAG, "[QNN252] FAIL $assetOrPath (${accel.name})", t)
            } finally {
                compiled?.let { runCatching { it.close() } }
            }
            return res
        }

        val probes = JSONObject()
        try {
            // 1. PaddleOCR LiteRT FP16 (det + rec_320) on NPU vs CPU
            probes.put("paddleDet960_npu", probeModel("models/ocr/paddle-v6-small/litert/manga_det_960_fp16.tflite", true, Accelerator.NPU, npuEnv))
            probes.put("paddleDet960_cpu", probeModel("models/ocr/paddle-v6-small/litert/manga_det_960_fp16.tflite", true, Accelerator.CPU, cpuEnv))
            probes.put("paddleRec320_npu", probeModel("models/ocr/paddle-v6-small/litert/manga_rec_320_fp16.tflite", true, Accelerator.NPU, npuEnv))
            probes.put("paddleRec320_cpu", probeModel("models/ocr/paddle-v6-small/litert/manga_rec_320_fp16.tflite", true, Accelerator.CPU, cpuEnv))

            // 2. Bundled MCV2 512x768 W8A32 on NPU
            probes.put("mcv2_512x768_w8a32_npu", probeModel("models/coloring/manga_colorize_litert_w8a8.tflite", true, Accelerator.NPU, npuEnv, runs = 2))

            // 3. MCV2 512x832 W8A8 INT8 & FP16 on 3 real pages (NPU vs CPU)
            val cbzFile = File(CBZ_PATH)
            if (cbzFile.isFile && File(PROTO_INT8_MODEL).isFile) {
                val decoded = mutableListOf<Pair<Int, Bitmap>>()
                ZipFile(cbzFile).use { zip ->
                    val entries = zip.entries().asSequence()
                        .filter { !it.isDirectory && isImageEntry(it.name) }
                        .sortedWith(naturalEntryComparator)
                        .toList()
                    for (p in listOf(1, 5, 10)) {
                        val bmp = zip.getInputStream(entries[p - 1]).use { BitmapFactory.decodeStream(it) }
                        if (bmp != null) decoded.add(p to bmp)
                    }
                }
                try {
                    val saveSet = setOf(1, 5, 10)
                    val cpuInt8Res = runLiteRtBackend("cpu_int8", PROTO_INT8_MODEL, Accelerator.CPU, cpuEnv, decoded, saveSet, outDir, emptyMap(), closeEnv = false)
                    val cpuRefPx = mutableMapOf<Int, IntArray>()
                    for (p in saveSet) {
                        val f = File(outDir, "p%02d_cpu_int8.jpg".format(p))
                        if (f.isFile) {
                            BitmapFactory.decodeFile(f.absolutePath)?.let { b ->
                                val arr = IntArray(b.width * b.height)
                                b.getPixels(arr, 0, b.width, 0, 0, b.width, b.height)
                                cpuRefPx[p] = arr
                                b.recycle()
                            }
                        }
                    }
                    val npuInt8Res = runLiteRtBackend("npu_int8", PROTO_INT8_MODEL, Accelerator.NPU, npuEnv, decoded, saveSet, outDir, cpuRefPx, closeEnv = false)
                    probes.put("mcv2_512x832_int8_cpu", cpuInt8Res)
                    probes.put("mcv2_512x832_int8_npu", npuInt8Res)

                    if (File(PROTO_FP16_MODEL).isFile) {
                        val npuFp16Res = runLiteRtBackend("npu_fp16", PROTO_FP16_MODEL, Accelerator.NPU, npuEnv, decoded, saveSet, outDir, cpuRefPx, closeEnv = false)
                        probes.put("mcv2_512x832_fp16_npu", npuFp16Res)
                    }
                } finally {
                    decoded.forEach { (_, b) -> b.recycle() }
                }
            }
        } finally {
            runCatching { npuEnv.close() }
            runCatching { cpuEnv.close() }
        }

        // 4. ONNX Runtime CPU sanity check with qnn-runtime 2.52.0 in APK
        val onnxSanity = JSONObject()
        val onnxEngine = LiteRtMangaColorizationEngine(context, mode = LiteRtMangaColorizationEngine.Mode.CPU_W8_DYNAMIC)
        try {
            val t0 = System.nanoTime()
            val ok = onnxEngine.isAvailable()
            onnxSanity.put("available", ok)
                .put("initMs", round1((System.nanoTime() - t0) / 1_000_000.0))
                .put("stamp", onnxEngine.currentStamp() ?: JSONObject.NULL)
        } catch (t: Throwable) {
            onnxSanity.put("available", false).put("error", "${t.javaClass.simpleName}: ${t.message}")
        } finally {
            runCatching { onnxEngine.close() }
        }

        val report = JSONObject()
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL} (${Build.HARDWARE})")
            .put("qnnRuntime", "2.52.0")
            .put("nativeLibs", libsJson)
            .put("probes", probes)
            .put("onnxCpuSanity", onnxSanity)

        File(outDir, "qnn252_report.json").writeText(report.toString(2))
        Log.i(TAG, "[QNN252] COMPLETE report written")
    }

    @Test
    fun verifyIntegratedNpuStackAndApkSize() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val outDir = File("/sdcard/Download/houri_npu_stack_verify")
        if (outDir.exists()) outDir.deleteRecursively()
        assertTrue("Failed to create ${outDir.absolutePath}", outDir.mkdirs())

        val modelStore = OnnxModelStore(context)
        val fumetoBundled = runCatching { context.assets.list("models/fumeto")?.isNotEmpty() == true }.getOrDefault(false)
        assertTrue("Expected Fumeto assets NOT bundled in default APK", !fumetoBundled)

        // Decode 1 portrait manga page (Jugando con agua p01) + 1 landscape page (Week at Library p01)
        val poolDir = File(ES_ROOT_DIR, "Jugando con agua en la piscina")
        val poolCbz = poolDir.listFiles { f -> f.isFile && f.extension.equals("cbz", ignoreCase = true) }?.firstOrNull()
            ?: error("Jugando con agua CBZ missing")
        val poolBmp = ZipFile(poolCbz).use { zip ->
            val e = zip.entries().asSequence().filter { !it.isDirectory && isImageEntry(it.name) }.sortedWith(naturalEntryComparator).first()
            zip.getInputStream(e).use { BitmapFactory.decodeStream(it) }
        } ?: error("Failed to decode Jugando con agua p01")
        val weekBmp = ZipFile(File(CBZ_PATH)).use { zip ->
            val e = zip.entries().asSequence().filter { !it.isDirectory && isImageEntry(it.name) }.sortedWith(naturalEntryComparator).first()
            zip.getInputStream(e).use { BitmapFactory.decodeStream(it) }
        } ?: error("Failed to decode Week at Library p01")

        val report = JSONObject()
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL} (${Build.HARDWARE})")
            .put("isQualcommSnapdragon", DeviceCapability.isQualcommSnapdragon)
            .put("fumetoBundledInApk", fumetoBundled)

        try {
            // 1. NPU Colorizer: cold JIT init + warm cached init + 2 real pages
            val npuColor1 = NpuMangaColorizationEngine(context)
            val tCold0 = System.nanoTime()
            val npuColorOk = npuColor1.isAvailable()
            val colorColdMs = (System.nanoTime() - tCold0) / 1_000_000.0
            assertTrue("NpuMangaColorizationEngine failed: ${npuColor1.initializationError()}", npuColorOk)

            val tPool0 = System.nanoTime()
            val coloredPool = npuColor1.colorize(poolBmp, 0L)
            val colorPoolMs = (System.nanoTime() - tPool0) / 1_000_000.0
            saveJpeg92(coloredPool, File(outDir, "npu_color_jugando_p01.jpg"))
            coloredPool.recycle()

            val tWeek0 = System.nanoTime()
            val coloredWeek = npuColor1.colorize(weekBmp, 0L)
            val colorWeekMs = (System.nanoTime() - tWeek0) / 1_000_000.0
            saveJpeg92(coloredWeek, File(outDir, "npu_color_week_p01.jpg"))
            coloredWeek.recycle()
            val colorStamp = npuColor1.currentStamp()
            val colorPss = currentPssMb()
            npuColor1.close()

            val npuColor2 = NpuMangaColorizationEngine(context)
            val tWarm0 = System.nanoTime()
            val warmOk = npuColor2.isAvailable()
            val colorWarmMs = (System.nanoTime() - tWarm0) / 1_000_000.0
            npuColor2.close()
            assertTrue("Warm NpuMangaColorizationEngine failed", warmOk)

            report.put(
                "npuColorizer",
                JSONObject()
                    .put("available", true)
                    .put("stamp", colorStamp)
                    .put("coldInitMs", round1(colorColdMs))
                    .put("warmCachedInitMs", round1(colorWarmMs))
                    .put("jugandoP01Ms", round1(colorPoolMs))
                    .put("weekP01Ms", round1(colorWeekMs))
                    .put("pssMb", round1(colorPss)),
            )

            // 2. PaddleOCR Det 960 NPU (cold + cached) + original ONNX comparison
            val liteRtPaths = modelStore.ensurePaddleOcrV6LiteRt()
            val paddleDet = PaddleOcrV6DetEngine()
            val tPdet0 = System.nanoTime()
            paddleDet.initializeLiteRt(
                modelFile = liteRtPaths.detectorModel,
                preferGpu = true,
                allowXnnpackFallback = true,
                numThreads = 4,
                context = context,
                preferNpu = true,
            )
            val pdetColdMs = (System.nanoTime() - tPdet0) / 1_000_000.0
            val pdetProvider = paddleDet.executionProviderLabel
            val pdetLines = paddleDet.detectLines(poolBmp)
            val pdetInferMs = paddleDet.lastTiming?.neuralForwardMs ?: -1.0
            paddleDet.close()

            val paddleDet2 = PaddleOcrV6DetEngine()
            val tPdetWarm = System.nanoTime()
            paddleDet2.initializeLiteRt(
                modelFile = liteRtPaths.detectorModel,
                preferGpu = true,
                allowXnnpackFallback = true,
                numThreads = 4,
                context = context,
                preferNpu = true,
            )
            val pdetWarmMs = (System.nanoTime() - tPdetWarm) / 1_000_000.0
            paddleDet2.close()

            report.put(
                "paddleDet960Npu",
                JSONObject()
                    .put("provider", pdetProvider)
                    .put("coldInitMs", round1(pdetColdMs))
                    .put("warmCachedInitMs", round1(pdetWarmMs))
                    .put("neuralForwardMs", round2(pdetInferMs))
                    .put("linesDetected", pdetLines.size),
            )

            // 3. YOLO Panel Detector (NPU W8A8 vs ONNX Original)
            val liteRtVision = modelStore.ensureLiteRtVision()
            val onnxPaths = kotlinx.coroutines.runBlocking { modelStore.ensureModels() }
            val panelNpuFile = requireNotNull(liteRtVision.panelDetector) { "Missing LiteRT panelDetector" }
            val panelNpu = OnnxPanelDetector()
            val tPan0 = System.nanoTime()
            panelNpu.initializeLiteRt(panelNpuFile, preferGpu = true, context = context, preferNpu = true)
            val panColdMs = (System.nanoTime() - tPan0) / 1_000_000.0
            val panProvider = panelNpu.executionProviderLabel
            val tPanInf = System.nanoTime()
            val npuPanels = panelNpu.detect(poolBmp)
            val panInferMs = (System.nanoTime() - tPanInf) / 1_000_000.0
            panelNpu.close()

            val panelOnnx = OnnxPanelDetector()
            panelOnnx.initialize(requireNotNull(onnxPaths.panelDetectorModel))
            val tPanOnnx = System.nanoTime()
            val onnxPanels = panelOnnx.detect(poolBmp)
            val panOnnxMs = (System.nanoTime() - tPanOnnx) / 1_000_000.0
            panelOnnx.close()

            report.put(
                "yoloPanelDetector",
                JSONObject()
                    .put("npuProvider", panProvider)
                    .put("npuColdInitMs", round1(panColdMs))
                    .put("npuDetectMs", round2(panInferMs))
                    .put("npuPanels", npuPanels.size)
                    .put("onnxDetectMs", round2(panOnnxMs))
                    .put("onnxPanels", onnxPanels.size),
            )

            // 4. YOLO Bubble Segmenter (NPU W8A8 vs ONNX Original)
            val bubbleNpuFile = requireNotNull(liteRtVision.bubbleSegmenter) { "Missing LiteRT bubbleSegmenter" }
            val bubbleNpu = OnnxBubbleSegmenter()
            val tBub0 = System.nanoTime()
            bubbleNpu.initializeLiteRt(bubbleNpuFile, preferGpu = true, context = context, preferNpu = true)
            val bubColdMs = (System.nanoTime() - tBub0) / 1_000_000.0
            val bubProvider = bubbleNpu.executionProviderLabel
            val tBubInf = System.nanoTime()
            val npuBubbles = bubbleNpu.segment(poolBmp)
            val bubInferMs = (System.nanoTime() - tBubInf) / 1_000_000.0
            bubbleNpu.close()

            val bubbleOnnx = OnnxBubbleSegmenter()
            bubbleOnnx.initialize(requireNotNull(onnxPaths.bubbleSegmenterModel))
            val tBubOnnx = System.nanoTime()
            val onnxBubbles = bubbleOnnx.segment(poolBmp)
            val bubOnnxMs = (System.nanoTime() - tBubOnnx) / 1_000_000.0
            bubbleOnnx.close()

            report.put(
                "yoloBubbleSegmenter",
                JSONObject()
                    .put("npuProvider", bubProvider)
                    .put("npuColdInitMs", round1(bubColdMs))
                    .put("npuSegmentMs", round2(bubInferMs))
                    .put("npuBubbles", npuBubbles.size)
                    .put("onnxSegmentMs", round2(bubOnnxMs))
                    .put("onnxBubbles", onnxBubbles.size),
            )

            File(outDir, "npu_stack_report.json").writeText(report.toString(2))
            Log.i(TAG, "[NPU_STACK] DONE ${report}")
        } finally {
            poolBmp.recycle()
            weekBmp.recycle()
        }
    }

    @Test
    fun auditColorization30PagesThreeTitles() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val outDir = File("/sdcard/Download/houri_color_30p_3titles").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }

        val titles = listOf(
            "week" to "/sdcard/Prueba/downloads/IMHentai (ALL)/[Incase] Week at the Library [English]/Chapter.cbz",
            "radenkan" to "/sdcard/Prueba/downloads/IMHentai (ALL)/[SOUND MILK (Otochichi)] Radenkan/group, sound milk_Chapter.cbz",
            "office" to "/sdcard/Prueba/downloads/IMHentai (ALL)/[InCase] Office Girlfriend [complete]/Chapter.cbz",
        )

        val npuEngine = NpuMangaColorizationEngine(context)
        val hqEngine = LiteRtMangaColorizationEngine(context)
        val onnxEngine = LiteRtMangaColorizationEngine(context, mode = LiteRtMangaColorizationEngine.Mode.CPU_W8_DYNAMIC)
        assertTrue("NpuMangaColorizationEngine failed: ${npuEngine.initializationError()}", npuEngine.isAvailable())
        assertTrue("LiteRtMangaColorizationEngine failed: ${hqEngine.initializationError()}", hqEngine.isAvailable())
        assertTrue("OnnxMangaColorizationEngine failed: ${onnxEngine.initializationError()}", onnxEngine.isAvailable())

        val pagesArr = JSONArray()
        val sampleCompareArr = JSONArray()
        try {
            for ((slug, cbzPath) in titles) {
                val cbzFile = File(cbzPath)
                assertTrue("CBZ not found: $cbzPath", cbzFile.isFile)
                ZipFile(cbzFile).use { zip ->
                    val entries = zip.entries().asSequence()
                        .filter { !it.isDirectory && isImageEntry(it.name) }
                        .sortedWith(naturalEntryComparator)
                        .toList()
                    assertTrue("Expected >= 10 pages in $cbzPath, got ${entries.size}", entries.size >= 10)
                    val picked = (0 until 10).map { k ->
                        val idx = ((k.toLong() * (entries.size - 1)) / 9).toInt().coerceIn(0, entries.lastIndex)
                        idx to entries[idx]
                    }
                    for ((k, pair) in picked.withIndex()) {
                        val (idx, entry) = pair
                        val bmp = zip.getInputStream(entry).use { BitmapFactory.decodeStream(it) }
                            ?: error("Failed to decode $slug page ${idx + 1}")
                        try {
                            val colorRes = PageColorDetector.analyze(bmp)
                            val tNpu0 = System.nanoTime()
                            val npuBmp = npuEngine.colorize(bmp, 0L)
                            val npuMs = (System.nanoTime() - tNpu0) / 1_000_000.0
                            try {
                                if (k < 2) {
                                    saveJpeg92(bmp, File(outDir, "${slug}_p${idx + 1}_orig.jpg"))
                                    saveJpeg92(npuBmp, File(outDir, "${slug}_p${idx + 1}_npu.jpg"))
                                }
                                if (k == 0) {
                                    val tHq0 = System.nanoTime()
                                    val hqBmp = hqEngine.colorize(bmp, 0L)
                                    val hqMs = (System.nanoTime() - tHq0) / 1_000_000.0
                                    val tOnnx0 = System.nanoTime()
                                    val onnxBmp = onnxEngine.colorize(bmp, 0L)
                                    val onnxMs = (System.nanoTime() - tOnnx0) / 1_000_000.0
                                    try {
                                        val (npuPsnr, npuMae) = computePsnrAndMae(onnxBmp, npuBmp)
                                        val (hqPsnr, hqMae) = computePsnrAndMae(onnxBmp, hqBmp)
                                        saveJpeg92(hqBmp, File(outDir, "${slug}_p${idx + 1}_hq.jpg"))
                                        saveJpeg92(onnxBmp, File(outDir, "${slug}_p${idx + 1}_onnx.jpg"))
                                        sampleCompareArr.put(
                                            JSONObject()
                                                .put("title", slug)
                                                .put("page", idx + 1)
                                                .put("npuMs", round1(npuMs))
                                                .put("hqMs", round1(hqMs))
                                                .put("onnxMs", round1(onnxMs))
                                                .put("npuVsOnnxPsnrDb", round2(npuPsnr))
                                                .put("npuVsOnnxMae", round2(npuMae))
                                                .put("hqVsOnnxPsnrDb", round2(hqPsnr))
                                                .put("hqVsOnnxMae", round2(hqMae)),
                                        )
                                    } finally {
                                        hqBmp.recycle()
                                        onnxBmp.recycle()
                                    }
                                }
                            } finally {
                                npuBmp.recycle()
                            }
                            pagesArr.put(
                                JSONObject()
                                    .put("title", slug)
                                    .put("page", idx + 1)
                                    .put("width", bmp.width)
                                    .put("height", bmp.height)
                                    .put("isAlreadyColored", colorRes.isAlreadyColored)
                                    .put("colorfulRatio", round2(colorRes.colorfulRatio.toDouble()))
                                    .put("occupiedHueBins", colorRes.occupiedHueBins)
                                    .put("circularHueStdDeg", round1(colorRes.circularHueStdDeg.toDouble()))
                                    .put("npuMs", round1(npuMs))
                                    .put("pssMb", round1(currentPssMb())),
                            )
                        } finally {
                            bmp.recycle()
                        }
                    }
                }
            }
            val report = JSONObject()
                .put("device", "${Build.MANUFACTURER} ${Build.MODEL} (${Build.HARDWARE})")
                .put("pageCount", pagesArr.length())
                .put("npuStamp", npuEngine.currentStamp())
                .put("sample3EngineCompare", sampleCompareArr)
                .put("pages", pagesArr)
            File(outDir, "color_30p_report.json").writeText(report.toString(2))
            Log.i(TAG, "[COLOR_30P] DONE pages=${pagesArr.length()}")
        } finally {
            npuEngine.close()
            hqEngine.close()
            onnxEngine.close()
        }
    }

    private fun computePsnrAndMae(ref: Bitmap, candidate: Bitmap): Pair<Double, Double> {
        val w = ref.width
        val h = ref.height
        if (candidate.width != w || candidate.height != h) return 0.0 to 255.0
        val a = IntArray(w * h)
        val b = IntArray(w * h)
        ref.getPixels(a, 0, w, 0, 0, w, h)
        candidate.getPixels(b, 0, w, 0, 0, w, h)
        var sumSq = 0.0
        var sumAbs = 0.0
        for (i in a.indices) {
            val pa = a[i]
            val pb = b[i]
            val dr = kotlin.math.abs(((pa shr 16) and 0xFF) - ((pb shr 16) and 0xFF)).toDouble()
            val dg = kotlin.math.abs(((pa shr 8) and 0xFF) - ((pb shr 8) and 0xFF)).toDouble()
            val db = kotlin.math.abs((pa and 0xFF) - (pb and 0xFF)).toDouble()
            sumSq += dr * dr + dg * dg + db * db
            sumAbs += dr + dg + db
        }
        val n = a.size * 3.0
        val mse = sumSq / n
        return (10.0 * log10((255.0 * 255.0) / max(mse, 1e-12))) to (sumAbs / n)
    }

    private fun saveJpeg92(bitmap: Bitmap, file: File) {
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
        }
    }

    private fun computePsnr(refPixels: IntArray, candidate: Bitmap): Double {
        val px = IntArray(candidate.width * candidate.height)
        candidate.getPixels(px, 0, candidate.width, 0, 0, candidate.width, candidate.height)
        if (px.size != refPixels.size) return 0.0
        var sumSq = 0.0
        for (i in px.indices) {
            val a = refPixels[i]
            val b = px[i]
            val dr = (((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)).toDouble()
            val dg = (((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)).toDouble()
            val db = ((a and 0xFF) - (b and 0xFF)).toDouble()
            sumSq += dr * dr + dg * dg + db * db
        }
        val mse = sumSq / (px.size * 3.0)
        return 10.0 * log10((255.0 * 255.0) / max(mse, 1e-12))
    }

    private data class ChromaStats(val meanChroma: Double, val colorfulPct: Double)

    private fun measureChromaStats(bitmap: Bitmap): ChromaStats {
        val w = bitmap.width
        val h = bitmap.height
        val row = IntArray(w)
        var sumChroma = 0L
        var colorful = 0L
        var samples = 0L
        var y = 0
        while (y < h) {
            bitmap.getPixels(row, 0, w, 0, y, w, 1)
            var x = 0
            while (x < w) {
                val argb = row[x]
                val r = (argb shr 16) and 0xFF
                val g = (argb shr 8) and 0xFF
                val b = argb and 0xFF
                val c = max(r, max(g, b)) - min(r, min(g, b))
                sumChroma += c
                if (c >= 24) colorful++
                samples++
                x += 4
            }
            y += 4
        }
        if (samples == 0L) return ChromaStats(0.0, 0.0)
        return ChromaStats(
            meanChroma = sumChroma.toDouble() / samples,
            colorfulPct = (colorful * 100.0) / samples,
        )
    }

    private fun saveJpeg(bitmap: Bitmap, file: File) {
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)
        }
    }

    private fun currentPssMb(): Double {
        val info = Debug.MemoryInfo()
        Debug.getMemoryInfo(info)
        return info.totalPss / 1024.0
    }

    private fun percentile(sorted: List<Double>, p: Double): Double {
        if (sorted.isEmpty()) return 0.0
        val idx = ((sorted.size - 1) * p).roundToInt().coerceIn(0, sorted.size - 1)
        return sorted[idx]
    }

    private fun round1(v: Double): Double = (v * 10.0).roundToInt() / 10.0
    private fun round2(v: Double): Double = (v * 100.0).roundToInt() / 100.0

    private fun isImageEntry(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".jpg") ||
            lower.endsWith(".jpeg") ||
            lower.endsWith(".png") ||
            lower.endsWith(".webp")
    }

    private val naturalEntryComparator = Comparator<java.util.zip.ZipEntry> { a, b ->
        compareNatural(a.name, b.name)
    }

    private fun compareNatural(a: String, b: String): Int {
        var ia = 0
        var ib = 0
        while (ia < a.length && ib < b.length) {
            val ca = a[ia]
            val cb = b[ib]
            if (ca.isDigit() && cb.isDigit()) {
                var ea = ia
                while (ea < a.length && a[ea].isDigit()) ea++
                var eb = ib
                while (eb < b.length && b[eb].isDigit()) eb++
                val na = a.substring(ia, ea).trimStart('0')
                val nb = b.substring(ib, eb).trimStart('0')
                if (na.length != nb.length) return na.length.compareTo(nb.length)
                val cmp = na.compareTo(nb)
                if (cmp != 0) return cmp
                ia = ea
                ib = eb
            } else {
                val cmp = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (cmp != 0) return cmp
                ia++
                ib++
            }
        }
        return a.length.compareTo(b.length)
    }

    private companion object {
        const val TAG = "ColorizationAudit"
        const val CBZ_PATH = "/sdcard/Prueba/downloads/IMHentai (ALL)/[Incase] Week at the Library [English]/Chapter.cbz"
        const val OUTPUT_DIR = "/sdcard/Download/houri_colorization_audit"
        const val BACKENDS_OUTPUT_DIR = "/sdcard/Download/houri_colorization_backends"
        const val ES_ROOT_DIR = "/sdcard/Prueba/downloads/TMOHentai (unoriginal) (ES)"
        const val ES_OUTPUT_DIR = "/sdcard/Download/houri_colorization_es60"
        const val PROTO_FP16_MODEL = "/sdcard/Download/houri_mcv2_proto/mcv2_512x832_fp16.tflite"
        const val PROTO_INT8_MODEL = "/sdcard/Download/houri_mcv2_proto/mcv2_512x832_int8.tflite"
        const val PROTO_WIDTH = 832
        const val PROTO_HEIGHT = 512
        val REPRESENTATIVE_PAGES = setOf(1, 2, 5, 10, 15, 20, 25, 30, 35, 39)
    }
}
