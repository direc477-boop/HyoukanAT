package eu.kanade.translation.engines.coloring

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.translation.ColorizationModel

class ColorizationModelTest {

    @Test
    fun `every model round-trips through its pref value`() {
        ColorizationModel.entries.forEach { model ->
            ColorizationModel.fromPrefOrNull(model.prefValue) shouldBe model
            ColorizationModel.fromPrefOrNull(model.prefValue.lowercase()) shouldBe model
        }
    }

    @Test
    fun `removed and unknown values resolve to null`() {
        ColorizationModel.fromPrefOrNull("MANGA_LIGHT_SAM_NPU_GPU") shouldBe null
        ColorizationModel.fromPrefOrNull("MANGA_COLORIZATION_V2_ONNX_CPU") shouldBe
            ColorizationModel.MANGA_COLORIZATION_V2_ONNX_CPU
        ColorizationModel.fromPrefOrNull("MANGA_COLORIZATION_V2_LITERT_INT8") shouldBe
            ColorizationModel.MANGA_COLORIZATION_V2_LITERT_INT8
        ColorizationModel.fromPrefOrNull("MANGA_COLORIZATION_V2_LITERT_GPU_FP16") shouldBe
            ColorizationModel.MANGA_COLORIZATION_V2_LITERT_GPU_FP16
        ColorizationModel.fromPrefOrNull("MANGA_COLORIZATION_V2_NPU_W8A8") shouldBe
            ColorizationModel.MANGA_COLORIZATION_V2_NPU_W8A8
        ColorizationModel.fromPrefOrNull("NONSENSE") shouldBe null
        ColorizationModel.DEFAULT shouldBe ColorizationModel.MANGA_COLORIZATION_V2_ONNX_CPU
    }
}
