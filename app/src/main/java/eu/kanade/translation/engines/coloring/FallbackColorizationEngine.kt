package eu.kanade.translation.engines.coloring

import android.graphics.Bitmap
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

/**
 * Wraps a hardware-specific primary colorizer (e.g. SM8650 NPU) with a universal
 * fallback (e.g. [LiteRtMangaColorizationEngine]). When the primary cannot initialize
 * on the current device or fails a non-fatal inference call, this engine transparently
 * routes to [fallback] instead of failing the chapter.
 */
internal class FallbackColorizationEngine(
    private val primaryName: String,
    private val primary: PageColorizationEngine,
    private val fallbackName: String,
    private val fallback: PageColorizationEngine,
) : PageColorizationEngine {

    private var active: PageColorizationEngine? = null
    private var primaryAttempted = false
    private var primaryAvailable = false
    private var fallbackAttempted = false
    private var fallbackAvailable = false
    private var lastError: String? = null

    @Synchronized
    override fun isAvailable(): Boolean = resolveEngine() != null

    @Synchronized
    override fun currentStamp(): String? = (active ?: resolveEngine())?.currentStamp()

    @Synchronized
    override fun initializationError(): String? {
        if (active != null) return null
        return lastError
    }

    @Synchronized
    override fun colorize(source: Bitmap, seed: Long): Bitmap {
        val engine = resolveEngine()
            ?: throw IllegalStateException(lastError ?: "No colorization backend is available")
        return try {
            engine.colorize(source, seed)
        } catch (failure: Throwable) {
            if (engine !== primary || failure.isFatal()) throw failure
            logcat(LogPriority.WARN, failure) {
                "Colorization primary '$primaryName' failed at runtime; falling back to '$fallbackName'"
            }
            active = null
            primaryAttempted = true
            primaryAvailable = false
            runCatching { primary.close() }
            val fallbackEngine = resolveFallback()
            if (fallbackEngine == null) {
                lastError = buildCombinedError(failure.message)
                throw failure
            }
            active = fallbackEngine
            fallbackEngine.colorize(source, seed)
        }
    }

    @Synchronized
    override fun resetChapterPalette() {
        primary.resetChapterPalette()
        fallback.resetChapterPalette()
    }

    @Synchronized
    override fun close() {
        runCatching { primary.close() }
        runCatching { fallback.close() }
        active = null
        primaryAttempted = false
        primaryAvailable = false
        fallbackAttempted = false
        fallbackAvailable = false
        lastError = null
    }

    private fun resolveEngine(): PageColorizationEngine? {
        active?.let { return it }

        if (!primaryAttempted) {
            primaryAttempted = true
            primaryAvailable = try {
                primary.isAvailable()
            } catch (failure: Throwable) {
                if (failure.isFatal()) throw failure
                logcat(LogPriority.WARN, failure) {
                    "Colorization primary '$primaryName' availability check threw; trying '$fallbackName'"
                }
                false
            }
            if (!primaryAvailable) {
                val primaryErr = primary.initializationError()
                logcat(LogPriority.INFO) {
                    "Colorization primary '$primaryName' unavailable (${primaryErr ?: "unsupported"}); " +
                        "falling back to '$fallbackName'"
                }
                runCatching { primary.close() }
            }
        }
        if (primaryAvailable) {
            active = primary
            lastError = null
            return primary
        }

        val fallbackEngine = resolveFallback()
        if (fallbackEngine != null) {
            active = fallbackEngine
            lastError = null
            return fallbackEngine
        }

        lastError = buildCombinedError(primary.initializationError())
        return null
    }

    private fun resolveFallback(): PageColorizationEngine? {
        if (!fallbackAttempted) {
            fallbackAttempted = true
            fallbackAvailable = try {
                fallback.isAvailable()
            } catch (failure: Throwable) {
                if (failure.isFatal()) throw failure
                logcat(LogPriority.ERROR, failure) {
                    "Colorization fallback '$fallbackName' availability check failed"
                }
                false
            }
            if (!fallbackAvailable) {
                runCatching { fallback.close() }
            }
        }
        return if (fallbackAvailable) fallback else null
    }

    private fun buildCombinedError(primaryReason: String?): String? {
        val fallbackReason = fallback.initializationError()
        return when {
            primaryReason != null && fallbackReason != null -> "$primaryReason; fallback ($fallbackName) failed: $fallbackReason"
            primaryReason != null -> "$primaryReason; fallback ($fallbackName) unavailable"
            fallbackReason != null -> fallbackReason
            else -> null
        }
    }
}
