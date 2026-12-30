package eu.kanade.tachiyomi.ui.reader

import androidx.compose.runtime.Immutable
import eu.kanade.presentation.more.settings.widget.AiModelListState
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import tachiyomi.domain.translation.AiEngine
import tachiyomi.domain.translation.ColorizationModel
import tachiyomi.domain.translation.ColorizationQualityPreset
import tachiyomi.domain.translation.NeuralInpaintModel
import tachiyomi.domain.translation.OcrModel
import tachiyomi.domain.translation.StandardEngine
import tachiyomi.domain.translation.TranslationEngineCategory
import tachiyomi.domain.translation.UpscalingModel

@Immutable
data class TranslationSettingsState(
    val enabled: Boolean = false,
    val autoTranslate: Boolean = false,
    val autoColorize: Boolean = false,
    val translateFromLanguage: String = "",
    val translateButtonWithControls: Boolean = false,
    val floaterEnabled: Boolean = true,
    val floaterIdleFade: Boolean = true,
    val showTranslatedText: Boolean = true,
    val translateToLanguage: String = "",
    val translationRecentLanguagesFrom: ImmutableList<String> = persistentListOf(),
    val translationRecentLanguagesTo: ImmutableList<String> = persistentListOf(),
    val ocrModel: OcrModel = OcrModel.MLKIT,
    val ocrModelEntries: ImmutableMap<OcrModel, String> = persistentMapOf(),
    val inpaintingMode: String = "",
    val inpaintingNeuralModel: NeuralInpaintModel = NeuralInpaintModel.DEFAULT,
    val colorizationEnabled: Boolean = false,
    val colorizationModel: ColorizationModel = ColorizationModel.DEFAULT,
    val colorizationQualityPreset: ColorizationQualityPreset = ColorizationQualityPreset.DEFAULT,
    val colorizationSaturation: Float = 1.0f,
    val colorizationWarmth: Float = 0.0f,
    val colorizationSkipAlreadyColored: Boolean = true,
    val colorizationProtectPaperMargins: Boolean = true,
    val preferFfdnetDenoising: Boolean = true,
    val upscalingEnabled: Boolean = false,
    val upscalingModel: UpscalingModel = UpscalingModel.DEFAULT,
    val engineCategory: TranslationEngineCategory = TranslationEngineCategory.STANDARD,
    val standardEngine: StandardEngine = StandardEngine.GOOGLE,
    val deeplApiKey: String = "",
    val azureApiKey: String = "",
    val azureRegion: String = "",
    val aiEngine: AiEngine = AiEngine.GEMINI,
    val aiApiKey: String = "",
    val aiBaseUrl: String = "",
    val aiModel: String = "",
    val aiRecentModels: ImmutableList<String> = persistentListOf(),
    val aiModelFetchState: AiModelListState = AiModelListState.Idle,
)
