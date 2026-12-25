package eu.kanade.translation.engines.upscaling

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.translation.UpscalingModel

class MultiModelUpscalingEngineTest {

    private fun fakeEngine(model: UpscalingModel): MultiModelUpscalingEngine {
        val deps = MultiModelUpscalingEngine.Dependencies(
            openSession = {
                object : MultiModelUpscalingEngine.Dependencies.TileSession {
                    override val isNchw: Boolean = true
                    override val backendLabel: String = "fake_onnx"
                    override fun runTile(input: FloatArray): FloatArray {
                        val outSide = MultiModelUpscalingEngine.TILE_SIDE * model.scale
                        return FloatArray(outSide * outSide * 3)
                    }
                    override fun close() = Unit
                }
            },
        )
        return MultiModelUpscalingEngine(model, deps)
    }

    @Test
    fun `all six upscaling models are registered with valid scales and paths`() {
        UpscalingModel.entries.size shouldBe 6
        UpscalingModel.ANIMEJANAI_HD_V3_COMPACT_2X.scale shouldBe 2
        UpscalingModel.MODERN_SPANIMATION_V1_2X.scale shouldBe 2
        UpscalingModel.ANI4K_V2_COMPACT_2X.scale shouldBe 2
        UpscalingModel.REALESRGAN_ANIMEVIDEO_V2_2X.scale shouldBe 2
        UpscalingModel.REALESRGAN_ANIMEVIDEO_V3_4X.scale shouldBe 4
        UpscalingModel.QUICKSRNET_LARGE_4X.scale shouldBe 4

        for (model in UpscalingModel.entries) {
            model.onnxAssetPath.startsWith("models/upscaling/") shouldBe true
            model.onnxAssetPath.endsWith(".onnx") shouldBe true
            model.tfliteAssetPath.startsWith("models/upscaling/") shouldBe true
            model.tfliteAssetPath.endsWith(".tflite") shouldBe true
            UpscalingModel.fromPrefOrNull(model.prefValue) shouldBe model
        }
    }

    @Test
    fun `computeSlices partitions arbitrary dimensions contiguously for 2x and 4x`() {
        val testDims = listOf(1, 64, 128, 129, 256, 720, 1200)
        for (model in listOf(UpscalingModel.ANIMEJANAI_HD_V3_COMPACT_2X, UpscalingModel.REALESRGAN_ANIMEVIDEO_V3_4X)) {
            val engine = fakeEngine(model)
            for (dim in testDims) {
                val slices = engine.computeSlices(dim)
                slices.first().dstStart shouldBe 0
                slices.last().dstEnd shouldBe dim * model.scale
                for (i in 1 until slices.size) {
                    slices[i].dstStart shouldBe slices[i - 1].dstEnd
                }
                for (slice in slices) {
                    (slice.cropEnd - slice.cropStart) * model.scale shouldBe (slice.dstEnd - slice.dstStart)
                }
            }
        }
    }

    @Test
    fun `packTileInputNchw and extractCroppedArgbNchw preserve RGB values`() {
        val engine = fakeEngine(UpscalingModel.ANIMEJANAI_HD_V3_COMPACT_2X)
        val pixels = intArrayOf(0xFF_FF_80_00.toInt(), 0xFF_00_FF_40.toInt(), 0xFF_20_40_80.toInt(), 0xFF_FF_FF_FF.toInt())
        val nchw = FloatArray(MultiModelUpscalingEngine.TILE_SIDE * MultiModelUpscalingEngine.TILE_SIDE * 3)
        engine.packTileInputNchw(pixels, 2, 2, nchw)

        val plane = MultiModelUpscalingEngine.TILE_SIDE * MultiModelUpscalingEngine.TILE_SIDE
        nchw[0] shouldBe 1f
        nchw[plane] shouldBe (0x80 / 255f)
        nchw[2 * plane] shouldBe 0f

        val outSide = MultiModelUpscalingEngine.TILE_SIDE * 2
        val outPlane = outSide * outSide
        val fakeOut = FloatArray(outPlane * 3)
        fakeOut[0] = 1f
        fakeOut[outPlane] = 0.5f
        fakeOut[2 * outPlane] = 0f

        val argb = IntArray(4)
        engine.extractCroppedArgbNchw(fakeOut, outSide, 0, 0, 2, 2, argb)
        ((argb[0] shr 16) and 0xFF) shouldBe 255
        ((argb[0] shr 8) and 0xFF) shouldBe 127
        (argb[0] and 0xFF) shouldBe 0
    }

    @Test
    fun `packTileInputNhwcBytes and extractCroppedArgbNhwcBytes preserve RGB bytes for W8A8`() {
        val engine = fakeEngine(UpscalingModel.QUICKSRNET_LARGE_4X)
        UpscalingModel.QUICKSRNET_LARGE_4X.tfliteAssetPath shouldBe "models/upscaling/4x_quicksrnetlarge_w8a8.tflite"
        val pixels = intArrayOf(0xFF_FE_80_01.toInt(), 0xFF_00_FF_40.toInt(), 0xFF_20_40_80.toInt(), 0xFF_FF_FF_FF.toInt())
        val nhwcBytes = ByteArray(MultiModelUpscalingEngine.TILE_SIDE * MultiModelUpscalingEngine.TILE_SIDE * 3)
        engine.packTileInputNhwcBytes(pixels, 2, 2, nhwcBytes)

        (nhwcBytes[0].toInt() and 0xFF) shouldBe 0xFE
        (nhwcBytes[1].toInt() and 0xFF) shouldBe 0x80
        (nhwcBytes[2].toInt() and 0xFF) shouldBe 0x01

        val outSide = MultiModelUpscalingEngine.TILE_SIDE * 4
        val fakeOutBytes = ByteArray(outSide * outSide * 3)
        fakeOutBytes[0] = 0xFE.toByte()
        fakeOutBytes[1] = 0x80.toByte()
        fakeOutBytes[2] = 0x01.toByte()

        val argb = IntArray(4)
        engine.extractCroppedArgbNhwcBytes(fakeOutBytes, outSide, 0, 0, 2, 2, argb)
        ((argb[0] shr 16) and 0xFF) shouldBe 0xFE
        ((argb[0] shr 8) and 0xFF) shouldBe 0x80
        (argb[0] and 0xFF) shouldBe 0x01
    }

    @Test
    fun `extractCroppedArgbNhwcBytes snaps neutral near-white margins without altering pastels`() {
        val engine = fakeEngine(UpscalingModel.QUICKSRNET_LARGE_4X)
        val outSide = MultiModelUpscalingEngine.TILE_SIDE * 4
        val fakeOutBytes = ByteArray(outSide * outSide * 3)
        // Pixel 0: neutral near-white cream tint (251, 251, 250) -> snaps to (255, 255, 255)
        fakeOutBytes[0] = 251.toByte()
        fakeOutBytes[1] = 251.toByte()
        fakeOutBytes[2] = 250.toByte()
        // Pixel 1: pastel pink (254, 240, 245) -> untouched
        fakeOutBytes[3] = 254.toByte()
        fakeOutBytes[4] = 240.toByte()
        fakeOutBytes[5] = 245.toByte()

        val argb = IntArray(4)
        engine.extractCroppedArgbNhwcBytes(fakeOutBytes, outSide, 0, 0, 2, 2, argb)
        argb[0] shouldBe 0xFFFFFFFF.toInt()
        ((argb[1] shr 16) and 0xFF) shouldBe 254
        ((argb[1] shr 8) and 0xFF) shouldBe 240
        (argb[1] and 0xFF) shouldBe 245
    }

    @Test
    fun `computeWorkingInputSize keeps standard pages intact and pre-scales wide double spreads for 4x`() {
        MultiModelUpscalingEngine.computeWorkingInputSize(1125, 1500, scale = 4) shouldBe (1125 to 1500)
        MultiModelUpscalingEngine.computeWorkingInputSize(3000, 1500, scale = 2) shouldBe (3000 to 1500)

        val (w3000, h3000) = MultiModelUpscalingEngine.computeWorkingInputSize(3000, 1500, scale = 4)
        w3000 shouldBe 2048
        h3000 shouldBe 1024

        val (w2770, h2770) = MultiModelUpscalingEngine.computeWorkingInputSize(2770, 1500, scale = 4)
        w2770 shouldBe 2048
        h2770 shouldBe 1109
    }
}
