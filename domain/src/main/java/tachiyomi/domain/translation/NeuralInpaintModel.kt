package tachiyomi.domain.translation

enum class NeuralInpaintModel(val prefValue: String) {
    LAMA_LITERT_GPU("LAMA_LITERT_GPU"),
    AOT_GAN("AOT_GAN"),
    ;

    companion object {
        val DEFAULT = AOT_GAN

        fun fromPrefOrNull(value: String?): NeuralInpaintModel? =
            entries.firstOrNull { it.prefValue.equals(value, ignoreCase = true) }
    }
}
