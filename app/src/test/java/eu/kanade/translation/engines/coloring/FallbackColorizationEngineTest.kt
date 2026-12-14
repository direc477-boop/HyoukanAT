package eu.kanade.translation.engines.coloring

import android.graphics.Bitmap
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.mockk
import org.junit.jupiter.api.Test

class FallbackColorizationEngineTest {

    private class FakeEngine(
        private val available: Boolean,
        private val stamp: String?,
        private val initError: String? = null,
        private val onColorize: (Bitmap, Long) -> Bitmap = { src, _ -> src },
    ) : PageColorizationEngine {
        var closed = false
        var colorizeCalls = 0

        override fun isAvailable(): Boolean = available
        override fun currentStamp(): String? = stamp
        override fun initializationError(): String? = initError
        override fun colorize(source: Bitmap, seed: Long): Bitmap {
            colorizeCalls++
            return onColorize(source, seed)
        }
        override fun close() {
            closed = true
        }
    }

    @Test
    fun `falls back to ONNX when primary NPU engine is unavailable`() {
        val input = mockk<Bitmap>(relaxed = true)
        val expected = mockk<Bitmap>(relaxed = true)
        val primary = FakeEngine(
            available = false,
            stamp = null,
            initError = "Qualcomm QNN system library is the outdated 1.7.0 version; requires QNN >= 1.14",
        )
        val fallback = FakeEngine(
            available = true,
            stamp = "ONNX_MC_V2_CPU_INT8_R1+SCREENTONE_BILATERAL_V1",
            onColorize = { _, _ -> expected },
        )

        val engine = FallbackColorizationEngine("NPU", primary, "ONNX", fallback)
        engine.isAvailable() shouldBe true
        engine.initializationError() shouldBe null
        engine.currentStamp() shouldBe "ONNX_MC_V2_CPU_INT8_R1+SCREENTONE_BILATERAL_V1"
        engine.colorize(input, 42L) shouldBe expected
        primary.closed shouldBe true
        fallback.colorizeCalls shouldBe 1

        engine.close()
        fallback.closed shouldBe true
    }

    @Test
    fun `falls back when primary fails at runtime`() {
        val input = mockk<Bitmap>(relaxed = true)
        val expected = mockk<Bitmap>(relaxed = true)
        val primary = FakeEngine(
            available = true,
            stamp = "PRIMARY_STAMP",
            onColorize = { _, _ -> throw IllegalStateException("NPU compile error") },
        )
        val fallback = FakeEngine(
            available = true,
            stamp = "FALLBACK_STAMP",
            onColorize = { _, _ -> expected },
        )

        val engine = FallbackColorizationEngine("NPU", primary, "ONNX", fallback)
        engine.isAvailable() shouldBe true
        engine.colorize(input, 7L) shouldBe expected
        engine.currentStamp() shouldBe "FALLBACK_STAMP"
        primary.closed shouldBe true
        fallback.colorizeCalls shouldBe 1
    }

    @Test
    fun `surfaces combined error only when both primary and fallback are unavailable`() {
        val primary = FakeEngine(
            available = false,
            stamp = null,
            initError = "QNN outdated",
        )
        val fallback = FakeEngine(
            available = false,
            stamp = null,
            initError = "Missing ONNX model",
        )

        val engine = FallbackColorizationEngine("NPU", primary, "ONNX", fallback)
        engine.isAvailable() shouldBe false
        engine.initializationError()!! shouldContain "QNN outdated"
        engine.initializationError()!! shouldContain "Missing ONNX model"
    }
}
