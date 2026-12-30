package eu.kanade.presentation.more.settings.screen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.navigation3.runtime.NavKey
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.presentation.more.settings.widget.AiModelListState
import eu.kanade.presentation.more.settings.widget.AiModelPickerWidget
import eu.kanade.presentation.more.settings.widget.ApiKeyPreferenceWidget
import eu.kanade.presentation.more.settings.widget.EditTextPreferenceWidget
import eu.kanade.presentation.more.settings.widget.ListPreferenceWidget
import eu.kanade.presentation.more.settings.widget.SearchableListPreferenceWidget
import eu.kanade.presentation.translation.colorizationModelOptions
import eu.kanade.presentation.translation.upscalingModelOptions
import eu.kanade.translation.engines.translator.AiTranslatorKind
import eu.kanade.translation.engines.translator.StandardTranslatorKind
import eu.kanade.translation.engines.translator.providers.AiModelFetcher
import eu.kanade.translation.engines.upscaling.UpscalingModelCatalog
import eu.kanade.translation.engines.vision.ocr.OcrModelCatalog
import eu.kanade.translation.model.TextRecognizerLanguage
import eu.kanade.translation.model.TextTranslatorLanguage
import androidx.compose.ui.platform.LocalContext
import eu.kanade.translation.engines.runtime.HardwareAutoProfiler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import mihon.app.di.globalAppGraph
import tachiyomi.domain.translation.AiEngine
import tachiyomi.domain.translation.GeminiThinkingMode
import tachiyomi.domain.translation.NeuralInpaintModel
import tachiyomi.domain.translation.StandardEngine
import tachiyomi.domain.translation.TranslationEngineCategory
import tachiyomi.domain.translation.TranslationPreferences
import tachiyomi.domain.translation.TranslationReadingOrder
import tachiyomi.i18n.at.ATMR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

@Serializable
data object SettingsTranslationRoute : NavKey, SearchableRoute {
    @ReadOnlyComposable
    @Composable
    override fun getTitleRes() = ATMR.strings.pref_category_translations

    @Composable
    override fun getPreferences(): List<Preference> {
        val translationPreferences = remember { globalAppGraph.translationPreferences }
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        var profileStatus by remember { mutableStateOf<String?>(null) }
        var profiling by remember { mutableStateOf(false) }
        var fastPresetApplied by remember { mutableStateOf(false) }
        return listOf(
            Preference.PreferenceItem.TextPreference(
                title = "Recomendado para este dispositivo",
                subtitle = when {
                    profiling -> "Detectando NPU y memoria del dispositivo..."
                    profileStatus != null -> profileStatus
                    else -> "Detecta NPU W8A8 y aplica la configuración óptima de OCR, inpainting, colorización y upscaling"
                },
                enabled = !profiling,
                onClick = {
                    profiling = true
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            HardwareAutoProfiler.profileAndApply(context, translationPreferences)
                        }
                        profileStatus = result.summary
                        profiling = false
                    }
                },
            ),
            Preference.PreferenceItem.TextPreference(
                title = "Preset rápido: Upscale NPU + Colorización NPU (~3 s/pág)",
                subtitle = if (fastPresetApplied) {
                    "Activado: QuickSRNetLarge 4× W8A8 + Colorización NPU W8A8"
                } else {
                    "Activa QuickSRNetLarge 4× W8A8 (1.8 s) y Colorización NPU (1.3 s) en un toque"
                },
                onClick = {
                    HardwareAutoProfiler.applyFastNpuRestoreAndColorizePreset(translationPreferences)
                    fastPresetApplied = true
                },
            ),
            Preference.PreferenceItem.SwitchPreference(
                preference = translationPreferences.translationConfirmPretranslate(),
                title = stringResource(ATMR.strings.pref_confirm_pretranslate),
                subtitle = stringResource(ATMR.strings.pref_confirm_pretranslate_summary),
            ),
            Preference.PreferenceItem.SwitchPreference(
                preference = translationPreferences.translationBatchStagedLowRam(),
                title = stringResource(ATMR.strings.pref_batch_staged_low_ram),
                subtitle = stringResource(ATMR.strings.pref_batch_staged_low_ram_summary),
            ),
            getTranslationLangGroup(translationPreferences),
            getInpaintingModeGroup(translationPreferences),
            getColorizationGroup(translationPreferences),
            getUpscalingGroup(translationPreferences),
            getEngineGroup(translationPreferences),
        )
    }

    @Composable
    private fun getColorizationGroup(
        translationPreferences: TranslationPreferences,
    ): Preference.PreferenceGroup {
        val colorizationEnabled by translationPreferences.translationColorizationEnabled().collectAsState()
        val models = colorizationModelOptions().associate { it.value to it.label }
        return Preference.PreferenceGroup(
            title = stringResource(ATMR.strings.pref_colorization_title),
            preferenceItems = persistentListOf<Preference.PreferenceItem<out Any, out Any>>(
                Preference.PreferenceItem.SwitchPreference(
                    preference = translationPreferences.translationColorizationEnabled(),
                    title = stringResource(ATMR.strings.pref_colorization_enabled),
                    subtitle = stringResource(ATMR.strings.pref_colorization_enabled_summary),
                ),
                Preference.PreferenceItem.SwitchPreference(
                    preference = translationPreferences.autoColorize(),
                    title = stringResource(ATMR.strings.pref_auto_colorize),
                    subtitle = stringResource(ATMR.strings.pref_auto_colorize_summary),
                    enabled = colorizationEnabled,
                ),
                Preference.PreferenceItem.ListPreference(
                    preference = translationPreferences.translationColorizationModel(),
                    title = stringResource(ATMR.strings.pref_colorization_model),
                    entries = models.toImmutableMap(),
                    enabled = colorizationEnabled,
                ),
                Preference.PreferenceItem.SwitchPreference(
                    preference = translationPreferences.preferFfdnetDenoising(),
                    title = stringResource(ATMR.strings.pref_ffdnet_denoising),
                    subtitle = stringResource(ATMR.strings.pref_ffdnet_denoising_summary),
                    enabled = colorizationEnabled,
                ),
            ),
        )
    }

    @Composable
    private fun getUpscalingGroup(
        translationPreferences: TranslationPreferences,
    ): Preference.PreferenceGroup {
        val operational = UpscalingModelCatalog.operational
        val upscalingEnabled by translationPreferences.translationUpscalingEnabled().collectAsState()
        val upscalingModels = upscalingModelOptions()
            .associate { it.value to it.label }
            .toImmutableMap()
        return Preference.PreferenceGroup(
            title = stringResource(ATMR.strings.pref_upscaling_title),
            preferenceItems = persistentListOf<Preference.PreferenceItem<out Any, out Any>>(
                Preference.PreferenceItem.SwitchPreference(
                    preference = translationPreferences.translationUpscalingEnabled(),
                    title = stringResource(ATMR.strings.pref_upscaling_enabled),
                    subtitle = stringResource(
                        if (operational) {
                            ATMR.strings.pref_upscaling_enabled_summary
                        } else {
                            ATMR.strings.pref_upscaling_unsupported_summary
                        },
                    ),
                ),
                Preference.PreferenceItem.ListPreference(
                    preference = translationPreferences.translationUpscalingModel(),
                    entries = upscalingModels,
                    title = stringResource(ATMR.strings.pref_upscaling_model),
                    enabled = operational && upscalingEnabled,
                ),
            ),
        )
    }

    @Composable
    private fun getInpaintingModeGroup(
        translationPreferences: TranslationPreferences,
    ): Preference.PreferenceGroup {
        val inpaintMode by translationPreferences.translationInpaintingMode().collectAsState()
        val modes = mapOf(
            "FAST" to stringResource(ATMR.strings.pref_inpainting_mode_fast),
            "BALANCE" to stringResource(ATMR.strings.pref_inpainting_mode_balance),
            "QUALITY" to stringResource(ATMR.strings.pref_inpainting_mode_quality),
        )
        val neuralModels = mapOf(
            NeuralInpaintModel.AOT_GAN to stringResource(ATMR.strings.pref_inpainting_neural_model_aot_gan),
            NeuralInpaintModel.LAMA_LITERT_GPU to stringResource(ATMR.strings.pref_inpainting_mode_lama_gpu),
        )
        val preferenceItems = persistentListOf<Preference.PreferenceItem<out Any, out Any>>(
            Preference.PreferenceItem.ListPreference(
                preference = translationPreferences.translationInpaintingMode(),
                title = stringResource(ATMR.strings.pref_inpainting_mode),
                entries = modes.toImmutableMap(),
            ),
        ).let { items ->
            if (inpaintMode == "BALANCE" || inpaintMode == "QUALITY") {
                items.add(
                    Preference.PreferenceItem.ListPreference(
                        preference = translationPreferences.translationInpaintingNeuralModel(),
                        title = stringResource(ATMR.strings.pref_inpainting_neural_model),
                        entries = neuralModels.toImmutableMap(),
                    ),
                )
            } else {
                items
            }
        }
        return Preference.PreferenceGroup(
            title = stringResource(ATMR.strings.pref_inpainting_mode),
            preferenceItems = preferenceItems.add(
                Preference.PreferenceItem.SwitchPreference(
                    preference = translationPreferences.translationInpaintQualityFallback(),
                    title = "Neural → classical fallback",
                    subtitle = "Use classical inpainting when the neural model is unavailable (Balance/Quality)",
                    enabled = inpaintMode == "BALANCE" || inpaintMode == "QUALITY",
                ),
            ),
        )
    }

    @Composable
    private fun getTranslationLangGroup(
        translationPreferences: TranslationPreferences,
    ): Preference.PreferenceGroup {
        val fromLangs = TextRecognizerLanguage.entries.associate { it.name to it.label }
        val toLangs = TextTranslatorLanguage.entries.associate { it.name to it.label }
        return Preference.PreferenceGroup(
            title = stringResource(ATMR.strings.pref_group_setup),
            preferenceItems = persistentListOf(
                Preference.PreferenceItem.CustomPreference(
                    title = stringResource(ATMR.strings.pref_translate_from),
                ) {
                    val pref = translationPreferences.translateFromLanguage()
                    val value by pref.collectAsState()
                    val recentPref = translationPreferences.translationRecentLanguagesFrom()
                    val recentRaw by recentPref.collectAsState()
                    val recentLangs = remember(recentRaw) {
                        TranslationPreferences.decodeRecentLanguages(recentRaw)
                    }
                    SearchableListPreferenceWidget(
                        value = value,
                        title = stringResource(ATMR.strings.pref_translate_from),
                        subtitle = fromLangs[value],
                        icon = null,
                        entries = fromLangs,
                        recentItems = recentLangs,
                        onValueChange = { newValue ->
                            pref.set(newValue)
                            TextRecognizerLanguage.entries
                                .firstOrNull { it.name == newValue }
                                ?.let { OcrModelCatalog.selectedModel(translationPreferences, it) }
                            val updated = TranslationPreferences.encodeRecentLanguages(listOf(newValue) + recentLangs)
                            recentPref.set(updated)
                        },
                    )
                },
                Preference.PreferenceItem.CustomPreference(
                    title = stringResource(ATMR.strings.pref_ocr_model),
                ) {
                    val fromPref = translationPreferences.translateFromLanguage()
                    val fromValue by fromPref.collectAsState()
                    val language = remember(fromValue) {
                        TextRecognizerLanguage.entries.firstOrNull { it.name == fromValue }
                            ?: TextRecognizerLanguage.CHINESE
                    }
                    val ocrPref = remember(language) {
                        OcrModelCatalog.preferenceFor(translationPreferences, language)
                    }
                    val storedModel by ocrPref.collectAsState()
                    val selectedModel = remember(storedModel, language) {
                        OcrModelCatalog.coerce(storedModel, language)
                    }
                    LaunchedEffect(storedModel, selectedModel) {
                        if (storedModel != selectedModel) {
                            ocrPref.set(selectedModel)
                        }
                    }
                    val ocrEntries = remember(language) {
                        OcrModelCatalog.labelsFor(language)
                    }
                    ListPreferenceWidget(
                        value = selectedModel,
                        title = stringResource(ATMR.strings.pref_ocr_model),
                        subtitle = ocrEntries[selectedModel],
                        icon = null,
                        entries = ocrEntries,
                        onValueChange = { ocrPref.set(it) },
                    )
                },
                Preference.PreferenceItem.CustomPreference(
                    title = stringResource(ATMR.strings.pref_translate_to),
                ) {
                    val pref = translationPreferences.translateToLanguage()
                    val value by pref.collectAsState()
                    val recentPref = translationPreferences.translationRecentLanguagesTo()
                    val recentRaw by recentPref.collectAsState()
                    val recentLangs = remember(recentRaw) {
                        TranslationPreferences.decodeRecentLanguages(recentRaw)
                    }
                    SearchableListPreferenceWidget(
                        value = value,
                        title = stringResource(ATMR.strings.pref_translate_to),
                        subtitle = toLangs[value],
                        icon = null,
                        entries = toLangs,
                        recentItems = recentLangs,
                        onValueChange = { newValue ->
                            pref.set(newValue)
                            val updated = TranslationPreferences.encodeRecentLanguages(listOf(newValue) + recentLangs)
                            recentPref.set(updated)
                        },
                    )
                },
                Preference.PreferenceItem.ListPreference(
                    preference = translationPreferences.translationReadingOrder(),
                    title = "Panel Sorting (Translation Order)",
                    entries = mapOf(
                        TranslationReadingOrder.AUTO to "Auto (Based on language)",
                        TranslationReadingOrder.RTL_MANGA to "Right-to-Left (Manga)",
                        TranslationReadingOrder.LTR_COMIC to "Left-to-Right (Comic)",
                    ).toImmutableMap(),
                ),
                Preference.PreferenceItem.SwitchPreference(
                    preference = translationPreferences.translationIncludeSfx(),
                    title = "Incluir onomatopeyas (SFX)",
                    subtitle = "Desactiva para modo solo diálogos y proteger rostros e ilustraciones",
                ),
            ),
        )
    }

    @Composable
    private fun getEngineGroup(
        translationPreferences: TranslationPreferences,
    ): Preference.PreferenceGroup {
        val category by translationPreferences.translationEngineCategory().collectAsState()
        val typeEntries = TranslationEngineCategory.entries.associateWith { entry ->
            when (entry) {
                TranslationEngineCategory.STANDARD -> stringResource(ATMR.strings.pref_translation_type_standard)
                TranslationEngineCategory.AI_MODEL -> stringResource(ATMR.strings.pref_translation_type_ai)
            }
        }.toImmutableMap()

        val items = mutableListOf<Preference.PreferenceItem<out Any, out Any>>(
            Preference.PreferenceItem.ListPreference(
                preference = translationPreferences.translationEngineCategory(),
                title = stringResource(ATMR.strings.pref_translation_type),
                entries = typeEntries.toImmutableMap(),
            ),
        )

        when (category) {
            TranslationEngineCategory.STANDARD -> items.addAll(standardEngineItems(translationPreferences))
            TranslationEngineCategory.AI_MODEL -> items.addAll(aiEngineItems(translationPreferences))
        }

        return Preference.PreferenceGroup(
            title = stringResource(ATMR.strings.pref_group_engine),
            preferenceItems = persistentListOf(*items.toTypedArray()),
        )
    }

    @Composable
    private fun standardEngineItems(
        translationPreferences: TranslationPreferences,
    ): List<Preference.PreferenceItem<out Any, out Any>> {
        val engines = StandardTranslatorKind.entries
        val enginePref = translationPreferences.translationStandardEngine()
        val selectedEngine by enginePref.collectAsState()
        val apiKeyPref = translationPreferences.translationDeeplApiKey()
        val apiKey by apiKeyPref.collectAsState()
        val azureApiKeyPref = translationPreferences.translationAzureApiKey()
        val azureApiKey by azureApiKeyPref.collectAsState()
        val azureRegionPref = translationPreferences.translationAzureRegion()
        val deeplKeyTitle = stringResource(ATMR.strings.pref_deepl_api_key)
        val azureKeyTitle = stringResource(ATMR.strings.pref_azure_api_key)
        val keySetLabel = stringResource(ATMR.strings.pref_ai_key_set)
        val keyNotSetLabel = stringResource(ATMR.strings.pref_ai_key_not_set)

        return buildList {
            add(
                Preference.PreferenceItem.ListPreference(
                    preference = enginePref,
                    title = stringResource(ATMR.strings.pref_standard_engine),
                    entries = engines.associate { translator ->
                        StandardEngine.valueOf(translator.name) to translator.label
                    }.toImmutableMap(),
                ),
            )
            if (selectedEngine == StandardEngine.BING_EDGE) {
                add(
                    Preference.PreferenceItem.InfoPreference(
                        title = stringResource(ATMR.strings.pref_bing_edge_summary),
                    ),
                )
            }
            if (selectedEngine == StandardEngine.AZURE) {
                add(
                    Preference.PreferenceItem.CustomPreference(
                        title = azureKeyTitle,
                    ) {
                        ApiKeyPreferenceWidget(
                            title = azureKeyTitle,
                            apiKey = azureApiKey,
                            keySetLabel = keySetLabel,
                            keyNotSetLabel = keyNotSetLabel,
                            onApiKeyChange = { newKey -> azureApiKeyPref.set(newKey) },
                        )
                    },
                )
                add(
                    Preference.PreferenceItem.EditTextPreference(
                        preference = azureRegionPref,
                        title = stringResource(ATMR.strings.pref_azure_region),
                        subtitle = stringResource(ATMR.strings.pref_azure_region_summary),
                    ),
                )
            }
            if (selectedEngine == StandardEngine.DEEPL) {
                add(
                    Preference.PreferenceItem.CustomPreference(
                        title = deeplKeyTitle,
                    ) {
                        ApiKeyPreferenceWidget(
                            title = deeplKeyTitle,
                            apiKey = apiKey,
                            keySetLabel = keySetLabel,
                            keyNotSetLabel = keyNotSetLabel,
                            onApiKeyChange = { newKey -> apiKeyPref.set(newKey) },
                        )
                    },
                )
            }
            if (selectedEngine == StandardEngine.FUMETO) {
                add(
                    Preference.PreferenceItem.InfoPreference(
                        title = stringResource(ATMR.strings.reader_translation_engine_fumeto_summary),
                    ),
                )
            }
            val fromLang by translationPreferences.translateFromLanguage().collectAsState()
            if (selectedEngine == StandardEngine.MLKIT && fromLang.equals("CHINESE", ignoreCase = true)) {
                add(
                    Preference.PreferenceItem.InfoPreference(
                        title = "ML Kit puede generar bucles o traducciones incompletas en Chino Tradicional → Español. Recomendado: Google Translate o motor IA.",
                    ),
                )
            }
        }
    }

    @Composable
    private fun aiEngineItems(
        translationPreferences: TranslationPreferences,
    ): List<Preference.PreferenceItem<out Any, out Any>> {
        val scope = rememberCoroutineScope()
        val providers = AiTranslatorKind.entries

        val aiEngine by translationPreferences.translationAiEngine().collectAsState()
        val apiKeyPref = remember(aiEngine) { translationPreferences.translationAiApiKey(aiEngine) }
        val apiKey by apiKeyPref.collectAsState()
        val baseUrlPref = remember(aiEngine) { translationPreferences.translationAiBaseUrl(aiEngine) }
        val baseUrl by baseUrlPref?.collectAsState() ?: remember { mutableStateOf("") }
        val modelPref = remember(aiEngine) { translationPreferences.translationAiModel(aiEngine) }
        val currentModel by modelPref.collectAsState()
        val recentPref = remember(aiEngine) { translationPreferences.translationAiRecentModels(aiEngine) }
        val recentRaw by recentPref.collectAsState()
        val recentModels = remember(recentRaw) {
            TranslationPreferences.decodeRecentModels(recentRaw)
        }

        var fetchState by remember(aiEngine) { mutableStateOf<AiModelListState>(AiModelListState.Idle) }

        val apiKeyTitle = when (aiEngine) {
            AiEngine.GEMINI -> stringResource(ATMR.strings.pref_ai_api_key_gemini)
            AiEngine.OPENROUTER -> stringResource(ATMR.strings.pref_ai_api_key_openrouter)
            AiEngine.DEEPSEEK -> stringResource(ATMR.strings.pref_ai_api_key_deepseek)
            AiEngine.LMSTUDIO -> stringResource(ATMR.strings.pref_ai_base_url_lmstudio)
        }
        val lmStudioBaseUrlTitle = stringResource(ATMR.strings.pref_ai_base_url_lmstudio)
        val keySetLabel = stringResource(ATMR.strings.pref_ai_key_set)
        val keyNotSetLabel = stringResource(ATMR.strings.pref_ai_key_not_set)
        val pickerTitle = stringResource(ATMR.strings.pref_engine_model)
        val missingConnectionMessage = if (aiEngine == AiEngine.LMSTUDIO) {
            stringResource(ATMR.strings.pref_ai_no_base_url)
        } else {
            stringResource(ATMR.strings.pref_ai_no_key)
        }
        val hasConnection = if (aiEngine == AiEngine.LMSTUDIO) {
            baseUrl.isNotBlank()
        } else {
            apiKey.isNotBlank()
        }

        val onFetch: () -> Unit = {
            val key = apiKey
            val url = baseUrl
            fetchState = AiModelListState.Loading(if (aiEngine == AiEngine.LMSTUDIO) url else key)
            scope.launch {
                val result = AiModelFetcher.fetch(aiEngine, key, url)
                fetchState = when (result) {
                    is AiModelFetcher.Result.Success ->
                        AiModelListState.Loaded(result.models)
                    is AiModelFetcher.Result.InvalidKey ->
                        AiModelListState.Failed("Invalid or expired API key")
                    is AiModelFetcher.Result.NoModels ->
                        AiModelListState.Loaded(emptyList())
                    is AiModelFetcher.Result.Error ->
                        AiModelListState.Failed(result.message)
                }
            }
        }

        val onSelectModel: (String) -> Unit = { id ->
            modelPref.set(id)
            val updated = TranslationPreferences.encodeRecentModels(listOf(id) + recentModels)
            recentPref.set(updated)
        }

        val onManualModel: (String) -> Unit = { id ->
            modelPref.set(id)
            val updated = TranslationPreferences.encodeRecentModels(listOf(id) + recentModels)
            recentPref.set(updated)
        }

        return buildList {
            add(
                Preference.PreferenceItem.ListPreference(
                    preference = translationPreferences.translationAiEngine(),
                    title = stringResource(ATMR.strings.pref_ai_provider),
                    entries = providers.associate { it.engine to it.label }.toImmutableMap(),
                ),
            )

            if (aiEngine == AiEngine.LMSTUDIO && baseUrlPref != null) {
                add(
                    Preference.PreferenceItem.CustomPreference(
                        title = lmStudioBaseUrlTitle,
                    ) {
                        EditTextPreferenceWidget(
                            title = lmStudioBaseUrlTitle,
                            subtitle = "%s",
                            icon = null,
                            value = baseUrl,
                            validator = { true },
                            allowEmpty = true,
                            onConfirm = { newUrl ->
                                baseUrlPref.set(AiModelFetcher.normalizeBaseUrl(newUrl))
                                true
                            },
                        )
                    },
                )
            } else {
                add(
                    Preference.PreferenceItem.CustomPreference(
                        title = apiKeyTitle,
                    ) {
                        ApiKeyPreferenceWidget(
                            title = apiKeyTitle,
                            apiKey = apiKey,
                            keySetLabel = keySetLabel,
                            keyNotSetLabel = keyNotSetLabel,
                            onApiKeyChange = { newKey -> apiKeyPref.set(newKey) },
                        )
                    },
                )
            }

            add(
                Preference.PreferenceItem.CustomPreference(
                    title = pickerTitle,
                ) {
                    AiModelPickerWidget(
                        title = pickerTitle,
                        currentModel = currentModel,
                        recentModels = recentModels,
                        listState = fetchState,
                        hasApiKey = hasConnection,
                        missingConnectionMessage = missingConnectionMessage,
                        onFetchModels = onFetch,
                        onSelectModel = onSelectModel,
                        onManualModel = onManualModel,
                    )
                },
            )

            if (aiEngine == AiEngine.GEMINI) {
                add(
                    Preference.PreferenceItem.ListPreference(
                        preference = translationPreferences.translationGeminiThinkingMode(),
                        title = stringResource(ATMR.strings.pref_gemini_thinking_mode),
                        entries = mapOf(
                            GeminiThinkingMode.DISABLED to stringResource(
                                ATMR.strings.pref_gemini_thinking_disabled,
                            ),
                            GeminiThinkingMode.AUTO to stringResource(ATMR.strings.pref_gemini_thinking_auto),
                            GeminiThinkingMode.LOW to stringResource(ATMR.strings.pref_gemini_thinking_low),
                        ).toImmutableMap(),
                    ),
                )
            }
            add(
                Preference.PreferenceItem.EditTextPreference(
                    preference = translationPreferences.translationAiTemperature(),
                    title = stringResource(ATMR.strings.pref_engine_temperature),
                ),
            )
            add(
                Preference.PreferenceItem.EditTextPreference(
                    preference = translationPreferences.translationAiOutputTokens(),
                    title = stringResource(ATMR.strings.pref_engine_max_output),
                ),
            )
        }
    }
}
