// KMK -->
package eu.kanade.tachiyomi.ui.reader.viewer.webgpu

/**
 * ATVibe translation as a [WebGpuExtension].
 *
 * Runs post-decode so pages that already have a cached/persisted ATVibe translation
 * or colorization immediately composite and display the translated texture on the GPU.
 */
internal object TranslationExtension : WebGpuExtension {

    override val id: String = "houri.translation"

    override val order: Int = 100

    override fun onPageDecoded(viewer: WebGpuViewer, page: ViewerReaderPage, sourceBytes: ByteArray) {
        viewer.applyAtvibeTranslation(page, sourceBytes)
    }
}

/**
 * Installs the reader's built-in extensions.
 */
internal fun installBuiltinWebGpuExtensions() {
    WebGpuExtensions.install(TranslationExtension)
}
// KMK <--
