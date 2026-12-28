package eu.kanade.presentation.reader.sheet

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.components.SearchableConfigSelectorBox
import eu.kanade.presentation.components.designsystem.DesignTokens
import eu.kanade.presentation.components.designsystem.SectionHeading
import eu.kanade.presentation.components.designsystem.SelectionTile
import eu.kanade.presentation.components.designsystem.SwitchCard
import eu.kanade.presentation.translation.colorizationModelOptions
import eu.kanade.presentation.translation.neuralInpaintOptions
import eu.kanade.presentation.translation.ocrModelOptions
import eu.kanade.presentation.translation.upscalingModelOptions
import eu.kanade.tachiyomi.ui.reader.TranslationSettingsState
import tachiyomi.domain.translation.ColorizationModel
import tachiyomi.domain.translation.ColorizationQualityPreset
import tachiyomi.domain.translation.NeuralInpaintModel
import tachiyomi.domain.translation.UpscalingModel
import kotlin.math.roundToInt
import tachiyomi.domain.translation.OcrModel
import tachiyomi.i18n.at.ATMR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun TranslationOcrInpaintSection(
    state: TranslationSettingsState,
    onOcrModelChange: (OcrModel) -> Unit,
    onTranslationInpaintingModeChange: (String) -> Unit,
    onTranslationInpaintingNeuralModelChange: (NeuralInpaintModel) -> Unit,
) {
    SectionHeading(title = stringResource(ATMR.strings.reader_translation_section_vision))

    val ocrOptions = ocrModelOptions()

    Column(
        modifier = Modifier
            .padding(horizontal = 20.dp)
            .fillMaxWidth()
            .clip(DesignTokens.ShapeCard)
            .background(DesignTokens.CardFill)
            .border(1.dp, DesignTokens.CardBorder, DesignTokens.ShapeCard)
            .padding(14.dp),
    ) {
        SearchableConfigSelectorBox(
            selectedLabel = ocrOptions.firstOrNull { it.value == state.ocrModel }?.label
                ?: state.ocrModel.name,
            options = ocrOptions,
            onSelect = onOcrModelChange,
            placeholder = stringResource(ATMR.strings.pref_ocr_model),
        )
    }

    SectionHeading(title = stringResource(ATMR.strings.reader_translation_section_inpainting))

    val currentInpaint = state.inpaintingMode.ifEmpty { "QUALITY" }
    Column(
        modifier = Modifier
            .padding(horizontal = 20.dp)
            .fillMaxWidth()
            .clip(DesignTokens.ShapeCard)
            .background(DesignTokens.CardFill)
            .border(1.dp, DesignTokens.CardBorder, DesignTokens.ShapeCard)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SelectionTile(
                selected = currentInpaint.equals("FAST", ignoreCase = true),
                onClick = { onTranslationInpaintingModeChange("FAST") },
                title = "FAST",
                modifier = Modifier.weight(1f),
            )
            SelectionTile(
                selected = currentInpaint.equals("BALANCE", ignoreCase = true),
                onClick = { onTranslationInpaintingModeChange("BALANCE") },
                title = "BALANCE",
                modifier = Modifier.weight(1f),
            )
            SelectionTile(
                selected = currentInpaint.equals("QUALITY", ignoreCase = true),
                onClick = { onTranslationInpaintingModeChange("QUALITY") },
                title = "QUALITY",
                modifier = Modifier.weight(1f),
            )
        }

        AnimatedVisibility(
            visible = !currentInpaint.equals("FAST", ignoreCase = true),
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            val neuralOptions = neuralInpaintOptions()
            SearchableConfigSelectorBox(
                selectedLabel = neuralOptions.firstOrNull { it.value == state.inpaintingNeuralModel }?.label
                    ?: state.inpaintingNeuralModel.name,
                options = neuralOptions,
                onSelect = onTranslationInpaintingNeuralModelChange,
                placeholder = "Select Neural Model",
            )
        }
    }
}

@Composable
internal fun TranslationColorizationSection(
    state: TranslationSettingsState,
    onColorizationEnabledChange: (Boolean) -> Unit,
    onColorizationModelChange: (ColorizationModel) -> Unit,
    onColorizationQualityPresetChange: (ColorizationQualityPreset) -> Unit = {},
    onColorizationSaturationChange: (Float) -> Unit = {},
    onColorizationWarmthChange: (Float) -> Unit = {},
    onColorizationSkipAlreadyColoredChange: (Boolean) -> Unit = {},
    onColorizationProtectPaperMarginsChange: (Boolean) -> Unit = {},
    onPreferFfdnetDenoisingChange: (Boolean) -> Unit = {},
    onUpscalingEnabledChange: (Boolean) -> Unit,
    onUpscalingModelChange: (UpscalingModel) -> Unit = {},
    onColorizeChapterClick: () -> Unit,
    onColorizePageClick: () -> Unit,
) {
    SectionHeading(title = stringResource(ATMR.strings.pref_colorization_title))

    Column(
        modifier = Modifier
            .padding(horizontal = 20.dp)
            .fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SwitchCard(
            icon = Icons.Outlined.Palette,
            title = stringResource(ATMR.strings.pref_colorization_enabled),
            subtitle = stringResource(ATMR.strings.pref_colorization_enabled_summary),
            checked = state.colorizationEnabled,
            onCheckedChange = onColorizationEnabledChange,
        )

        AnimatedVisibility(
            visible = state.colorizationEnabled,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            val colorizationOptions = colorizationModelOptions()
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SearchableConfigSelectorBox(
                    selectedLabel = colorizationOptions.firstOrNull { it.value == state.colorizationModel }?.label
                        ?: state.colorizationModel.name,
                    options = colorizationOptions,
                    onSelect = onColorizationModelChange,
                    placeholder = stringResource(ATMR.strings.pref_colorization_model),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SelectionTile(
                        selected = state.colorizationQualityPreset == ColorizationQualityPreset.FAST,
                        onClick = { onColorizationQualityPresetChange(ColorizationQualityPreset.FAST) },
                        title = "Rápido",
                        modifier = Modifier.weight(1f),
                    )
                    SelectionTile(
                        selected = state.colorizationQualityPreset == ColorizationQualityPreset.QUALITY ||
                            state.colorizationQualityPreset == ColorizationQualityPreset.BALANCED,
                        onClick = { onColorizationQualityPresetChange(ColorizationQualityPreset.QUALITY) },
                        title = "Estándar (512)",
                        modifier = Modifier.weight(1f),
                    )
                    SelectionTile(
                        selected = state.colorizationQualityPreset == ColorizationQualityPreset.ULTRA,
                        onClick = { onColorizationQualityPresetChange(ColorizationQualityPreset.ULTRA) },
                        title = "Ultra HD",
                        modifier = Modifier.weight(1f),
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(DesignTokens.ShapeCard)
                        .background(DesignTokens.CardFill)
                        .border(1.dp, DesignTokens.CardBorder, DesignTokens.ShapeCard)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    val satPct = (state.colorizationSaturation * 100f).roundToInt()
                    Text(
                        text = "Saturación: $satPct%",
                        style = MaterialTheme.typography.bodyMedium,
                        color = DesignTokens.TextPrimary,
                    )
                    Slider(
                        value = state.colorizationSaturation.coerceIn(0.5f, 1.5f),
                        onValueChange = onColorizationSaturationChange,
                        valueRange = 0.5f..1.5f,
                    )
                    val warmthVal = (state.colorizationWarmth * 100f).roundToInt()
                    val warmthSign = if (warmthVal > 0) "+$warmthVal" else "$warmthVal"
                    Text(
                        text = "Calidez (cálido/frío): $warmthSign",
                        style = MaterialTheme.typography.bodyMedium,
                        color = DesignTokens.TextPrimary,
                    )
                    Slider(
                        value = state.colorizationWarmth.coerceIn(-0.5f, 0.5f),
                        onValueChange = onColorizationWarmthChange,
                        valueRange = -0.5f..0.5f,
                    )
                }

                SwitchCard(
                    icon = Icons.Outlined.Palette,
                    title = "Omitir páginas ya a color",
                    subtitle = "Detecta color real por varianza de matiz (respeta sepia y B&N)",
                    checked = state.colorizationSkipAlreadyColored,
                    onCheckedChange = onColorizationSkipAlreadyColoredChange,
                )

                SwitchCard(
                    icon = Icons.Outlined.Palette,
                    title = "Proteger globos y márgenes blancos",
                    subtitle = "Evita tintes azules/rosados en márgenes y globos de diálogo",
                    checked = state.colorizationProtectPaperMargins,
                    onCheckedChange = onColorizationProtectPaperMarginsChange,
                )

                SwitchCard(
                    icon = Icons.Outlined.AutoAwesome,
                    title = "FFDNet pre-denoising (tramas)",
                    subtitle = "Limpia tramas Moiré antes de colorear (NPU / GPU / CPU)",
                    checked = state.preferFfdnetDenoising,
                    onCheckedChange = onPreferFfdnetDenoisingChange,
                )
            }
        }

        TranslationActionRow(
            icon = Icons.Outlined.Palette,
            title = stringResource(ATMR.strings.reader_colorize_page),
            subtitle = stringResource(ATMR.strings.reader_colorize_page_summary),
            onClick = onColorizePageClick,
            actionLabel = stringResource(ATMR.strings.action_colorize),
        )
        TranslationActionRow(
            icon = Icons.Outlined.Palette,
            title = stringResource(ATMR.strings.reader_colorize_chapter),
            subtitle = stringResource(ATMR.strings.reader_colorize_summary),
            onClick = onColorizeChapterClick,
            actionLabel = stringResource(ATMR.strings.action_colorize),
        )
    }

    SectionHeading(title = stringResource(ATMR.strings.pref_upscaling_title))

    Column(
        modifier = Modifier
            .padding(horizontal = 20.dp)
            .fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SwitchCard(
            icon = Icons.Outlined.AutoAwesome,
            title = stringResource(ATMR.strings.pref_upscaling_enabled),
            subtitle = stringResource(ATMR.strings.pref_upscaling_enabled_summary),
            checked = state.upscalingEnabled,
            onCheckedChange = onUpscalingEnabledChange,
        )

        AnimatedVisibility(
            visible = state.upscalingEnabled,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            val upscalingOptions = upscalingModelOptions()
            SearchableConfigSelectorBox(
                selectedLabel = upscalingOptions.firstOrNull { it.value == state.upscalingModel }?.label
                    ?: state.upscalingModel.name,
                options = upscalingOptions,
                onSelect = onUpscalingModelChange,
                placeholder = stringResource(ATMR.strings.pref_upscaling_model),
            )
        }
    }
}

/**
 * Vision and inpainting sections of the reader translation sheet.
 */
@Composable
internal fun TranslationVisionSection(
    state: TranslationSettingsState,
    onOcrModelChange: (OcrModel) -> Unit,
    onTranslationInpaintingModeChange: (String) -> Unit,
    onTranslationInpaintingNeuralModelChange: (NeuralInpaintModel) -> Unit,
    onColorizationEnabledChange: (Boolean) -> Unit,
    onAutoColorizeChange: (Boolean) -> Unit = {},
    onColorizationModelChange: (ColorizationModel) -> Unit,
    onColorizationQualityPresetChange: (ColorizationQualityPreset) -> Unit = {},
    onColorizationSaturationChange: (Float) -> Unit = {},
    onColorizationWarmthChange: (Float) -> Unit = {},
    onColorizationSkipAlreadyColoredChange: (Boolean) -> Unit = {},
    onColorizationProtectPaperMarginsChange: (Boolean) -> Unit = {},
    onPreferFfdnetDenoisingChange: (Boolean) -> Unit = {},
    onUpscalingEnabledChange: (Boolean) -> Unit,
    onUpscalingModelChange: (UpscalingModel) -> Unit = {},
    onColorizeChapterClick: () -> Unit,
    onColorizePageClick: () -> Unit,
) {
    TranslationOcrInpaintSection(
        state = state,
        onOcrModelChange = onOcrModelChange,
        onTranslationInpaintingModeChange = onTranslationInpaintingModeChange,
        onTranslationInpaintingNeuralModelChange = onTranslationInpaintingNeuralModelChange,
    )
    TranslationColorizationSection(
        state = state,
        onColorizationEnabledChange = onColorizationEnabledChange,
        onColorizationModelChange = onColorizationModelChange,
        onColorizationQualityPresetChange = onColorizationQualityPresetChange,
        onColorizationSaturationChange = onColorizationSaturationChange,
        onColorizationWarmthChange = onColorizationWarmthChange,
        onColorizationSkipAlreadyColoredChange = onColorizationSkipAlreadyColoredChange,
        onColorizationProtectPaperMarginsChange = onColorizationProtectPaperMarginsChange,
        onPreferFfdnetDenoisingChange = onPreferFfdnetDenoisingChange,
        onUpscalingEnabledChange = onUpscalingEnabledChange,
        onUpscalingModelChange = onUpscalingModelChange,
        onColorizeChapterClick = onColorizeChapterClick,
        onColorizePageClick = onColorizePageClick,
    )
}
