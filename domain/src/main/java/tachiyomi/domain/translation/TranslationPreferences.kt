package tachiyomi.domain.translation

import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.getEnum

/**
 * Top-level translation engine family. Standard translators do not use
 * dynamic LLM model selection; AI model translators require a provider
 * API key and a selectable model.
 */
enum class TranslationEngineCategory { STANDARD, AI_MODEL }

/**
 * Standard translators. These do not use dynamic LLM model selection. Most
 * require no credentials; DeepL is the exception (it needs an API key, stored
 * via [translationDeeplApiKey]), and FUMETO runs an on-device ONNX model
 * (Japanese→English only). Keeps the list scalable for future providers
 * such as Microsoft or Yandex.
 */
enum class StandardEngine { MLKIT, GOOGLE, BING_EDGE, AZURE, DEEPL, FUMETO }

/**
 * AI model translators. Each provider has its own API key and model
 * selection so switching providers does not overwrite credentials.
 */
enum class AiEngine { GEMINI, OPENROUTER, DEEPSEEK, LMSTUDIO }

enum class GeminiThinkingMode { DISABLED, AUTO, LOW }

/**
 * OCR backends used before translation. Stored separately from translator
 * engines because OCR reads the source page language, not the target language.
 */
enum class OcrModel {
    MLKIT,
    MANGA_OCR_CHARSPOT_V2_NANO,
    MANGA_OCR_CHARSPOT_V2_SMALL,
    PADDLEOCR_V6_SMALL,
    OCR_48PX_CTC,
}

/**
 * Wire-route names for the PaddleOCR v6 ONNX fallback path (used only when the
 * LiteRT runtime is unavailable). Auto-routing requests [QUALCOMM_QNN_GPU]
 * strictly; a failed probe falls back to a labelled CPU session. [QUALCOMM_QNN_HTP]
 * remains for internal benchmark machinery, not user selection.
 */
enum class PaddleOcrExecutionProvider { CPU, QUALCOMM_QNN_GPU, QUALCOMM_QNN_HTP }

/**
 * TachiyomiAT: source reading order for a manga/comic page. Determines how the
 * recognition engine orders detected blocks and which direction the inpainter
 * assumes for text flow.
 *
 * - [AUTO]: derive from the source language (CJK languages -> RTL manga flow,
 *   everything else -> LTR comic flow). The historical default.
 * - [RTL_MANGA]: force right-to-left manga ordering regardless of language.
 * - [LTR_COMIC]: force left-to-right western-comic ordering regardless of language.
 */
enum class TranslationReadingOrder { AUTO, RTL_MANGA, LTR_COMIC }

class TranslationPreferences(
    private val preferenceStore: PreferenceStore,
) {

    /**
     * Master gate for reader translation features (per-page translate
     * buttons, auto mode). Defaults to true in HyoukanAT so ATVibe's
     * translation controls are active out of the box.
     */
    fun translationEnabled() = preferenceStore.getBoolean("translation_enabled", true)

    /**
     * Show a read-only confirmation popup (current source/target language,
     * engine/model, OCR model, output tokens) before the manga-screen batch
     * "Translate chapter" action runs. The reader per-page/on-the-fly path is
     * unaffected. Defaults to true so users review their settings at least
     * once; the popup's "Don't show this again" checkbox and the Translation
     * settings sheet both toggle this off.
     */
    fun translationConfirmPretranslate() = preferenceStore.getBoolean("translation_confirm_pretranslate", true)

    /**
     * Staged low-RAM execution for chapter batch translation: runs each stage
     * (Detector+OCR → Translation → Inpainting → Colorization → Upscaling) across
     * the whole chapter and releases each model's native sessions before loading
     * the next stage. Does not affect live per-page reader translation.
     */
    fun translationBatchStagedLowRam() = preferenceStore.getBoolean("translation_batch_staged_low_ram", true)

    /**
     * Reader auto-translation: when enabled (and [translationEnabled] is on),
     * the reader proactively translates the current page and pre-processes
     * upcoming pages on each page change. Work is additive (never cancelled
     * on scroll) and clamped to the current chapter.
     */
    fun autoTranslate() = preferenceStore.getBoolean("auto_translate", false)

    /**
     * Reader auto-colorization: when enabled (and [translationColorizationEnabled] is on),
     * the reader proactively colorizes the current page N and next page N+1 on viewport changes.
     * Operates without requiring whole-chapter download, coexisting with autoTranslate.
     */
    fun autoColorize() = preferenceStore.getBoolean("auto_colorize", false)

    /**
     * TachiyomiAT: translate button presentation on reader pages.
     *
     * One lightweight boolean encodes the two spec modes:
     * - false (default) = ADAPTIVE: the button ghosts (dims) while reader
     *   controls are hidden, and becomes fully visible when controls show.
     * - true = WITH_CONTROLS: the button is hidden while reading and appears
     *   only together with reader controls. The cancel affordance during an
     *   active translation stays visible in both modes.
     */
    fun translateButtonWithControls() = preferenceStore.getBoolean("reader_translate_button_with_controls", false)

    fun translateFromLanguage() = preferenceStore.getString("translate_language_from", "CHINESE")
    fun translateToLanguage() = preferenceStore.getString("translate_language_to", "ENGLISH")

    fun translationRequireCharging() = preferenceStore.getBoolean("translation_require_charging", false)
    fun translationContinueInBackground() = preferenceStore.getBoolean("translation_continue_in_background", true)

    fun translationInpaintingMode() = preferenceStore.getString("translation_inpainting_mode", "FAST")

    fun translationInpaintingNeuralModel(): Preference<NeuralInpaintModel> =
        preferenceStore.getEnum("translation_inpainting_neural_model", NeuralInpaintModel.DEFAULT)

    /**
     * Opt-in fallback: when QUALITY inpainting is selected but the neural AOT
     * model is absent, fall back to FAST instead of failing. Default OFF — keeps
     * the strict QUALITY behaviour unless the user explicitly accepts the
     * quality trade-off.
     */
    fun translationInpaintQualityFallback() = preferenceStore.getBoolean("translation_inpaint_quality_fallback", false)

    /**
     * Master gate for on-device colorization: when on, every translated page
     * that produced a cleaned image is also colorized (post-inpaint stage).
     * Default OFF — colorization is a multi-second model pass.
     */
    fun translationColorizationEnabled() = preferenceStore.getBoolean("translation_colorization_enabled", false)

    /** Which colorization engine runs when colorization is enabled. */
    fun translationColorizationModel(): Preference<ColorizationModel> =
        preferenceStore.getEnum("translation_colorization_model", ColorizationModel.DEFAULT)

    /** Resolution preset for CPU/ONNX colorization work dimensions. */
    fun colorizationQualityPreset(): Preference<ColorizationQualityPreset> =
        preferenceStore.getEnum("colorization_quality_preset", ColorizationQualityPreset.DEFAULT)

    /** Color saturation multiplier applied during Lab chroma combine (0.5f..1.5f). */
    fun colorizationSaturation() = preferenceStore.getFloat("colorization_saturation", 1.0f)

    /** Warm/cool color balance shift applied during Lab chroma combine (-0.5f..0.5f). */
    fun colorizationWarmth() = preferenceStore.getFloat("colorization_warmth", 0.0f)

    /** Skip colorization automatically when Hue-variance detector classifies the page as already colored. */
    fun colorizationSkipAlreadyColored() = preferenceStore.getBoolean("colorization_skip_already_colored", true)

    /** Attenuate color bleed on bright white paper margins and speech bubbles. */
    fun colorizationProtectPaperMargins() = preferenceStore.getBoolean("colorization_protect_paper_margins", true)

    /**
     * FFDNet denoising preprocessing before colorization (`max(W, H) <= 1200`, `sigma=25`).
     * Enabled by default so screentone removal matches the upstream `qweasdd/manga-colorization-v2` recipe.
     */
    fun preferFfdnetDenoising() = preferenceStore.getBoolean("prefer_ffdnet_denoising", true)

    /**
     * Master gate for on-device page upscaling. Default OFF.
     */
    fun translationUpscalingEnabled() = preferenceStore.getBoolean("translation_upscaling_enabled", false)

    /** Which super-resolution model runs when upscaling is enabled. */
    fun translationUpscalingModel(): Preference<UpscalingModel> =
        preferenceStore.getEnum("translation_upscaling_model", UpscalingModel.DEFAULT)

    fun translationRecentLanguagesFrom() = preferenceStore.getString("translation_recent_languages_from", "")
    fun translationRecentLanguagesTo() = preferenceStore.getString("translation_recent_languages_to", "")

    fun translationOcrModel(languageName: String): Preference<OcrModel> {
        val normalized = languageName.lowercase()
        return preferenceStore.getEnum("translation_ocr_model_$normalized", defaultOcrModel(languageName))
    }

    //region Category and engine selection
    fun translationEngineCategory() = preferenceStore.getEnum(
        "translation_engine_category",
        TranslationEngineCategory.STANDARD,
    )
    fun translationStandardEngine() = preferenceStore.getEnum("translation_standard_engine", StandardEngine.MLKIT)
    fun translationAiEngine() = preferenceStore.getEnum("translation_ai_engine", AiEngine.GEMINI)

    /**
     * DeepL (Standard engine) API key. DeepL is the only Standard engine that
     * requires credentials. Stored private (excluded from backups / masked in
     * the UI) via the same __PRIVATE_ convention as the AI keys.
     */
    fun translationDeeplApiKey() =
        preferenceStore.getString("__PRIVATE_translation_deepl_api_key", "")

    /**
     * Microsoft Azure Translator (Standard engine) API key. Stored private
     * (Keystore-encrypted, excluded from default backups, masked in UI).
     */
    fun translationAzureApiKey() =
        preferenceStore.getString("__PRIVATE_translation_azure_api_key", "")

    /**
     * Optional Azure Translator resource region (e.g. `eastus`, `westeurope`).
     * Leave blank or `global` for global multi-service resources.
     */
    fun translationAzureRegion() =
        preferenceStore.getString("translation_azure_region", "")
    //endregion

    //region AI-only preferences

    // API keys are private: the __PRIVATE_ prefix excludes them from backups
    // and from any non-masked UI subtitle by convention.
    fun translationAiApiKeyGemini() =
        preferenceStore.getString("__PRIVATE_translation_ai_api_key_gemini", "")
    fun translationAiApiKeyOpenrouter() =
        preferenceStore.getString("__PRIVATE_translation_ai_api_key_openrouter", "")
    fun translationAiApiKeyDeepseek() =
        preferenceStore.getString("__PRIVATE_translation_ai_api_key_deepseek", "")

    fun translationAiApiKey(engine: AiEngine): Preference<String> = when (engine) {
        AiEngine.GEMINI -> translationAiApiKeyGemini()
        AiEngine.OPENROUTER -> translationAiApiKeyOpenrouter()
        AiEngine.DEEPSEEK -> translationAiApiKeyDeepseek()
        AiEngine.LMSTUDIO -> preferenceStore.getString("__PRIVATE_translation_ai_api_key_lmstudio", "")
    }

    fun translationAiBaseUrlLmStudio() =
        preferenceStore.getString("translation_ai_base_url_lmstudio", "")

    fun translationAiModelGemini() = preferenceStore.getString("translation_ai_model_gemini", "gemini-2.5-flash")
    fun translationAiModelOpenrouter() = preferenceStore.getString("translation_ai_model_openrouter", "")
    fun translationAiModelDeepseek() = preferenceStore.getString("translation_ai_model_deepseek", "deepseek-chat")
    fun translationAiModelLmStudio() = preferenceStore.getString("translation_ai_model_lmstudio", "")

    fun translationAiModel(engine: AiEngine): Preference<String> = when (engine) {
        AiEngine.GEMINI -> translationAiModelGemini()
        AiEngine.OPENROUTER -> translationAiModelOpenrouter()
        AiEngine.DEEPSEEK -> translationAiModelDeepseek()
        AiEngine.LMSTUDIO -> translationAiModelLmStudio()
    }

    // Recent models are kept private as well to avoid leaking usage hints
    // into backups. Stored as an ordered set (most-recent first within the
    // serialised string).
    fun translationAiRecentModelsGemini() =
        preferenceStore.getString("__PRIVATE_translation_ai_recent_models_gemini", "")
    fun translationAiRecentModelsOpenrouter() =
        preferenceStore.getString("__PRIVATE_translation_ai_recent_models_openrouter", "")
    fun translationAiRecentModelsDeepseek() =
        preferenceStore.getString("__PRIVATE_translation_ai_recent_models_deepseek", "")
    fun translationAiRecentModelsLmStudio() =
        preferenceStore.getString("__PRIVATE_translation_ai_recent_models_lmstudio", "")

    fun translationAiRecentModels(engine: AiEngine): Preference<String> = when (engine) {
        AiEngine.GEMINI -> translationAiRecentModelsGemini()
        AiEngine.OPENROUTER -> translationAiRecentModelsOpenrouter()
        AiEngine.DEEPSEEK -> translationAiRecentModelsDeepseek()
        AiEngine.LMSTUDIO -> translationAiRecentModelsLmStudio()
    }

    fun translationAiBaseUrl(engine: AiEngine): Preference<String>? = when (engine) {
        AiEngine.LMSTUDIO -> translationAiBaseUrlLmStudio()
        else -> null
    }

    fun translationAiTemperature() = preferenceStore.getString("translation_ai_temperature", "0.3")
    fun translationAiOutputTokens() = preferenceStore.getString("translation_ai_output_tokens", "8192")
    fun translationGeminiThinkingMode() = preferenceStore.getEnum(
        "translation_gemini_thinking_mode",
        GeminiThinkingMode.DISABLED,
    )

    /**
     * TachiyomiAT: opt-in verbose logging for the translation pipeline. When on,
     * the OCR/inpaint/translate/render stages emit per-stage and per-ROI INFO
     * logs to logcat, plus heap snapshots. When off (default), only ERROR-level
     * diagnostics are emitted, so the hot path isn't doing string interpolation
     * + log dispatch on every stage of every page. Useful for debugging a flaky
     * translation run without rebuilding.
     */
    fun translationDiagnostics() = preferenceStore.getBoolean("translation_diagnostics", false)

    /**
     * TachiyomiAT: source-page reading order (RTL manga / LTR comic / auto from
     * language). The recognition engine caches its resolved RTL/LTR decision
     * once per instance, so changing this at runtime forces a recognition
     * rebuild (see the engine-rebuild gate in TranslationPipeline).
     */
    fun translationReadingOrder() = preferenceStore.getEnum(
        "translation_reading_order",
        TranslationReadingOrder.AUTO,
    )

    /**
     * The batch progress sheet's Advanced view (pipeline stage
     * cards, page grid, failure groups, queue detail) behind the simplified
     * default. Persisted so the chosen depth survives sheet reopenings.
     */
    fun translationProgressSheetAdvancedView() =
        preferenceStore.getBoolean("translation_progress_sheet_advanced_view", false)

    /**
     * Skip free-text scanlator watermarks, credit lines, and URLs (e.g.
     * "PATREON.COM/...", "TRANSLATED BY ...") before inpainting and translation
     * so they neither consume neural inpainting patches nor render translated
     * credits over page margins. Speech bubbles are never filtered.
     */
    fun translationIgnoreScanlatorWatermarks() =
        preferenceStore.getBoolean("translation_ignore_scanlator_watermarks", true)

    /**
     * User-editable glossary lines (`source=target` per line) applied alongside
     * built-in high-precision manga/CJK terminology overrides.
     */
    fun translationGlossary() =
        preferenceStore.getString("translation_glossary", "")

    /**
     * Auto-detect CJK/Latin script mismatches per page/block and override the
     * source language during translation when enabled.
     */
    fun translationAutoDetectScript() =
        preferenceStore.getBoolean("translation_auto_detect_script", true)

    /**
     * Draw a soft translucent rounded backdrop behind free-text (`label == 2`)
     * translated overlays to improve legibility over textured illustrations.
     */
    fun translationFreeTextBackdrop() =
        preferenceStore.getBoolean("translation_free_text_backdrop", false)

    /**
     * Include free-text sound effects (SFX) outside speech bubbles for OCR,
     * inpainting, and translation. Disabling switches to dialogue-only mode,
     * preserving faces and background artwork from aggressive SFX erasing.
     */
    fun translationIncludeSfx() =
        preferenceStore.getBoolean("translation_include_sfx", true)

    //endregion

    companion object {
        /** Maximum number of entries kept in the per-provider recent models list. */
        const val RECENT_MODELS_LIMIT = 10
        const val RECENT_LANGUAGES_LIMIT = 3

        /**
         * Serialises a model id list to the stored string form. The first item
         * is the most recently selected model. Duplicate ids are collapsed
         * while preserving order.
         */
        fun encodeRecentModels(models: List<String>): String {
            val seen = LinkedHashSet<String>()
            models.forEach { id -> if (id.isNotBlank()) seen.add(id.trim()) }
            return seen.toList().take(RECENT_MODELS_LIMIT).joinToString("\n")
        }

        /** Deserialises the stored recent models string back into an ordered list. */
        fun decodeRecentModels(value: String): List<String> =
            value.split('\n').map { it.trim() }.filter { it.isNotBlank() }

        fun encodeRecentLanguages(languages: List<String>): String {
            val seen = LinkedHashSet<String>()
            languages.forEach { id -> if (id.isNotBlank()) seen.add(id.trim()) }
            return seen.toList().take(RECENT_LANGUAGES_LIMIT).joinToString("\n")
        }

        fun decodeRecentLanguages(value: String): List<String> =
            value.split('\n').map { it.trim() }.filter { it.isNotBlank() }

        fun defaultOcrModel(languageName: String): OcrModel {
            return when (languageName.uppercase()) {
                "JAPANESE" -> OcrModel.MANGA_OCR_CHARSPOT_V2_SMALL
                "CHINESE" -> OcrModel.PADDLEOCR_V6_SMALL
                else -> OcrModel.MLKIT
            }
        }
    }
}
