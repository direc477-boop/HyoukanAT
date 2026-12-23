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
}
