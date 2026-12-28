package eu.kanade.translation.engines.runtime

import android.app.ActivityManager
import android.content.Context
import eu.kanade.translation.engines.coloring.NpuMangaColorizationEngine
import eu.kanade.translation.engines.runtime.onnx.DeviceCapability
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.translation.ColorizationModel
import tachiyomi.domain.translation.ColorizationQualityPreset
import tachiyomi.domain.translation.NeuralInpaintModel
import tachiyomi.domain.translation.OcrModel
import tachiyomi.domain.translation.TranslationPreferences
import tachiyomi.domain.translation.UpscalingModel
import java.io.File

/**
 * Lightweight on-device hardware auto-profiler ("Recomendado para este dispositivo").
 * Probes LiteRT NPU dispatch availability (Qualcomm Hexagon / MediaTek APU) and device RAM
 * to configure the optimal OCR, Inpainting, Colorization, and Upscaling preset.
 */
object HardwareAutoProfiler {

    enum class HardwareTier(val label: String) {
        NPU_W8A8("NPU W8A8 (Qualcomm/MediaTek)"),
        MID_GPU_CPU("GPU / CPU estándar"),
        LOW_RAM_CPU("CPU ahorro de memoria"),
    }

    data class ProfileResult(
        val tier: HardwareTier,
        val npuVerified: Boolean,
        val totalRamGb: Float,
        val summary: String,
    )

    fun detectTier(
        npuSupported: Boolean,
        npuLibrariesReady: Boolean,
        totalRamBytes: Long,
    ): HardwareTier {
        val ramGb = totalRamBytes / (1024.0 * 1024.0 * 1024.0)
        return when {
            npuSupported && npuLibrariesReady -> HardwareTier.NPU_W8A8
            ramGb >= 5.5 -> HardwareTier.MID_GPU_CPU
            else -> HardwareTier.LOW_RAM_CPU
        }
    }

    fun profileAndApply(
        context: Context,
        preferences: TranslationPreferences,
    ): ProfileResult {
        val appContext = context.applicationContext
        val nativeLibDir = File(appContext.applicationInfo.nativeLibraryDir)
        val npuSupported = DeviceCapability.supportsLiteRtNpu
        val precheckError = if (npuSupported) {
            NpuMangaColorizationEngine.Dependencies.dispatchPrecheck(nativeLibDir)
        } else {
            "SoC without LiteRT NPU support"
        }
        val npuLibrariesReady = npuSupported && precheckError == null

        val totalRamBytes = runCatching {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.totalMem
        }.getOrDefault(6L * 1024L * 1024L * 1024L)
        val totalRamGb = (totalRamBytes / (1024.0 * 1024.0 * 1024.0)).toFloat()

        val tier = detectTier(npuSupported, npuLibrariesReady, totalRamBytes)
        applyTierPreset(tier, preferences)

        val summary = when (tier) {
            HardwareTier.NPU_W8A8 ->
                "NPU W8A8 detectada (${String.format("%.1f", totalRamGb)} GB RAM): " +
                    "Balance AOT, Colorización LiteRT GPU FP16 (~1.9 s/pág), QuickSR 4× W8A8 (~1.8 s/pág), OCR óptimo por idioma."
            HardwareTier.MID_GPU_CPU ->
                "Modo GPU/CPU (${String.format("%.1f", totalRamGb)} GB RAM): " +
                    "Balance AOT, Colorización LiteRT GPU FP16, AnimeJaNai 2×, OCR óptimo por idioma."
            HardwareTier.LOW_RAM_CPU ->
                "Modo ahorro RAM (${String.format("%.1f", totalRamGb)} GB RAM): " +
                    "Inpainting Rápido, Colorización LiteRT INT8 (384 px), QuickSR 4×."
        }
        logcat(LogPriority.INFO) { "[HardwareAutoProfiler] Applied $tier: $summary" }
        return ProfileResult(
            tier = tier,
            npuVerified = npuLibrariesReady,
            totalRamGb = totalRamGb,
            summary = summary,
        )
    }

    fun applyTierPreset(tier: HardwareTier, preferences: TranslationPreferences) {
        preferences.translationOcrModel("JAPANESE").set(OcrModel.MANGA_OCR_CHARSPOT_V2_SMALL)
        preferences.translationOcrModel("CHINESE").set(OcrModel.PADDLEOCR_V6_SMALL)
        preferences.translationOcrModel("ENGLISH").set(OcrModel.MLKIT)
        preferences.translationOcrModel("KOREAN").set(OcrModel.MLKIT)

        when (tier) {
            HardwareTier.NPU_W8A8 -> {
                preferences.translationInpaintingMode().set("BALANCE")
                preferences.translationInpaintingNeuralModel().set(NeuralInpaintModel.AOT_GAN)
                // Prefer LiteRT GPU FP16 over NPU W8A16: identical ~1.9 s/page speed, higher fidelity (>50 dB),
                // lower RAM, and 5 s init vs ~121 s JIT compilation on mid-range Snapdragon Hexagon NPU.
                preferences.translationColorizationModel().set(ColorizationModel.MANGA_COLORIZATION_V2_LITERT_GPU_FP16)
                preferences.colorizationQualityPreset().set(ColorizationQualityPreset.QUALITY)
                preferences.preferFfdnetDenoising().set(false)
                preferences.translationUpscalingModel().set(UpscalingModel.QUICKSRNET_LARGE_4X)
            }
            HardwareTier.MID_GPU_CPU -> {
                preferences.translationInpaintingMode().set("BALANCE")
                preferences.translationInpaintingNeuralModel().set(NeuralInpaintModel.AOT_GAN)
                preferences.translationColorizationModel().set(ColorizationModel.MANGA_COLORIZATION_V2_LITERT_GPU_FP16)
                preferences.colorizationQualityPreset().set(ColorizationQualityPreset.QUALITY)
                preferences.preferFfdnetDenoising().set(false)
                preferences.translationUpscalingModel().set(UpscalingModel.ANIMEJANAI_HD_V3_COMPACT_2X)
            }
            HardwareTier.LOW_RAM_CPU -> {
                preferences.translationInpaintingMode().set("FAST")
                preferences.translationColorizationModel().set(ColorizationModel.MANGA_COLORIZATION_V2_LITERT_INT8)
                preferences.colorizationQualityPreset().set(ColorizationQualityPreset.FAST)
                preferences.preferFfdnetDenoising().set(false)
                preferences.translationUpscalingModel().set(UpscalingModel.QUICKSRNET_LARGE_4X)
            }
        }
    }

    /**
     * Combined fast NPU pipeline preset: enables QuickSRNetLarge 4× W8A8 (~1.8 s)
     * + MCV2 Colorización NPU (~1.3 s) for ~3 s/page restoration & colorization.
     */
    fun applyFastNpuRestoreAndColorizePreset(preferences: TranslationPreferences) {
        preferences.translationUpscalingEnabled().set(true)
        preferences.translationUpscalingModel().set(UpscalingModel.QUICKSRNET_LARGE_4X)
        preferences.translationColorizationEnabled().set(true)
        preferences.translationColorizationModel().set(ColorizationModel.MANGA_COLORIZATION_V2_NPU_W8A8)
        preferences.colorizationSkipAlreadyColored().set(true)
        preferences.colorizationProtectPaperMargins().set(true)
    }
}
