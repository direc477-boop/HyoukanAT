package eu.kanade.translation.engines.coloring

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.ColorSpace
import android.graphics.HardwareRenderer
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Ink-aware AGSL combine: original L kept on ink (Rec.601 gray ≤0.12), L mixes toward the colorized
 *  lightness by [INK_SHADING_STRENGTH] elsewhere; work layer contributes a/b; API 33+ only. */
internal object AgslChromaCombiner {

    val supported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    /** Renders at [mergeWidth]x[mergeHeight]; throws on GPU failure so the caller falls back to CPU. */
    fun combine(
        source: Bitmap,
        coloredWork: Bitmap,
        mergeWidth: Int,
        mergeHeight: Int,
        postParams: ColorizationPostParams = ColorizationPostParams(),
    ): Bitmap {
        var thread: HandlerThread? = null
        var renderer: HardwareRenderer? = null
        var reader: ImageReader? = null
        try {
            thread = HandlerThread("mcv2-agsl-combine").apply { start() }
            val handler = Handler(thread.looper)
            renderer = HardwareRenderer()
            reader = ImageReader.newInstance(
                mergeWidth,
                mergeHeight,
                PixelFormat.RGBA_8888,
                1,
                HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE,
            )
            val frameShown = CountDownLatch(1)
            reader.setOnImageAvailableListener({ frameShown.countDown() }, handler)
            renderer.setSurface(reader.surface)
            // uOrigSize is the render-target size, so the full-resolution source must be
            // scaled into that space by its shader local matrix — BitmapShader alone would
            // sample raw source pixels and crop the top-left merge region of large pages.
            val origShader = BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                val local = android.graphics.Matrix()
                local.setScale(mergeWidth.toFloat() / source.width, mergeHeight.toFloat() / source.height)
                setLocalMatrix(local)
            }
            val shader = RuntimeShader(COMBINE_PROGRAM).apply {
                setInputShader("uColor", BitmapShader(coloredWork, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP))
                setInputShader("uOrig", origShader)
                setFloatUniform("uOrigSize", floatArrayOf(mergeWidth.toFloat(), mergeHeight.toFloat()))
                setFloatUniform("uWorkSize", floatArrayOf(coloredWork.width.toFloat(), coloredWork.height.toFloat()))
                setFloatUniform("uShadingStrength", floatArrayOf(postParams.shadingStrength))
                setFloatUniform("uSaturation", floatArrayOf(postParams.saturation))
                setFloatUniform("uWarmth", floatArrayOf(postParams.warmth))
                setFloatUniform("uProtectPaper", floatArrayOf(if (postParams.protectPaperMargins) 1f else 0f))
            }
            val node = RenderNode("mcv2-chroma-combine").apply { setPosition(0, 0, mergeWidth, mergeHeight) }
            node.beginRecording(mergeWidth, mergeHeight).drawPaint(Paint().also { it.shader = shader })
            node.endRecording()
            renderer.setContentRoot(node)
            renderer.createRenderRequest().syncAndDraw()
            check(frameShown.await(5, TimeUnit.SECONDS)) { "chroma combine frame never produced" }
            val image = reader.acquireLatestImage()
            try {
                val hardwareBuffer = checkNotNull(image.hardwareBuffer) { "chroma combine image has no buffer" }
                try {
                    val hardwareBitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, ColorSpace.get(ColorSpace.Named.SRGB))
                    checkNotNull(hardwareBitmap) { "chroma combine readback wrap failed" }
                    try {
                        val result = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                        checkNotNull(result) { "chroma combine readback copy failed" }
                        return result
                    } finally {
                        hardwareBitmap.recycle()
                    }
                } finally {
                    hardwareBuffer.close()
                }
            } finally {
                image.close()
            }
        } finally {
            runCatching { renderer?.setSurface(null) }
            runCatching { renderer?.destroy() }
            runCatching { reader?.close() }
            runCatching { thread?.quitSafely() }
        }
    }

    private val COMBINE_PROGRAM = """
        uniform float2 uOrigSize;
        uniform float2 uWorkSize;
        uniform float uShadingStrength;
        uniform float uSaturation;
        uniform float uWarmth;
        uniform float uProtectPaper;
        uniform shader uColor;
        uniform shader uOrig;
        $AGSL_HELPERS
        half4 main(float2 coord) {
            float3 orig = uOrig.eval(coord).rgb;
            float gray = dot(orig, float3(0.299, 0.587, 0.114));
            float3 col = guidedSampleColor(coord, gray);
            float3 origLab = rgbToLab(orig);
            float3 colLab = rgbToLab(col);
            float inkProtection = 1.0 - smoothstep(0.12, 0.38, gray);
            float shadingWeight = uShadingStrength * (1.0 - inkProtection);
            float2 uv = coord / max(uOrigSize, float2(1.0));
            float edgeDist = min(min(uv.x, 1.0 - uv.x), min(uv.y, 1.0 - uv.y));
            float borderMask = 1.0 - smoothstep(0.02, 0.045, edgeDist);
            float marginPaperMask = borderMask * smoothstep(0.84, 0.94, gray);
            float colChroma = length(colLab.yz);
            float modelResidualWhite = smoothstep(85.0, 89.0, colLab.x) * (1.0 - smoothstep(23.5, 28.0, colChroma));
            float interiorBubbleMask = smoothstep(0.985, 0.996, gray) * modelResidualWhite;
            float paperMask = uProtectPaper * max(marginPaperMask, interiorBubbleMask);
            float chromaKeep = 1.0 - paperMask;
            float finalL = mix(origLab.x, colLab.x, shadingWeight * chromaKeep);
            float finalA = (colLab.y * uSaturation + uWarmth * 12.0) * chromaKeep;
            float finalB = (colLab.z * uSaturation + uWarmth * 16.0) * chromaKeep;
            return half4(clamp(labToRgb(float3(finalL, finalA, finalB)), 0.0, 1.0), 1.0);
        }
    """.trimIndent()

    private const val AGSL_HELPERS = """
float origGrayAt(float2 oc) {
    float2 clamped = clamp(oc, float2(0.5), max(uOrigSize - float2(0.5), float2(0.5)));
    return dot(uOrig.eval(clamped).rgb, float3(0.299, 0.587, 0.114));
}
float3 guidedSampleColor(float2 coord, float centerGray) {
    float2 workToOrig = uOrigSize / max(uWorkSize, float2(1.0));
    float2 workCoord = coord * (uWorkSize / max(uOrigSize, float2(1.0)));
    float2 minWork = float2(0.5);
    float2 maxWork = max(uWorkSize - float2(0.5), float2(0.5));
    float2 wc0 = clamp(workCoord, minWork, maxWork);
    float3 centerCol = uColor.eval(wc0).rgb;

    // Downweight edge-straddling work texels so pixels 1-3 px from an ink stroke
    // pull clean uncontaminated chroma from flat interior neighbors.
    float stepOrigX = max(workToOrig.x * 0.5, 1.0);
    float stepOrigY = max(workToOrig.y * 0.5, 1.0);
    float gx0 = origGrayAt(coord + float2(stepOrigX, 0.0)) - origGrayAt(coord - float2(stepOrigX, 0.0));
    float gy0 = origGrayAt(coord + float2(0.0, stepOrigY)) - origGrayAt(coord - float2(0.0, stepOrigY));
    float centerGradSq = gx0 * gx0 + gy0 * gy0;
    float centerW = 0.12 + 0.88 * exp(-centerGradSq * 18.0);

    const float invTwoSigmaSq = 38.0;
    const float stepWork = 0.95;

    float3 sumCol = centerCol * centerW;
    float sumW = centerW;

    for (int dy = -1; dy <= 1; dy++) {
        for (int dx = -1; dx <= 1; dx++) {
            if (dx == 0 && dy == 0) continue;
            float2 offset = float2(float(dx), float(dy)) * stepWork;
            float2 wc = clamp(workCoord + offset, minWork, maxWork);
            float2 oc = wc * workToOrig;
            float tapGray = origGrayAt(oc);
            float diff = tapGray - centerGray;
            float wRange = exp(-diff * diff * invTwoSigmaSq);
            float tgx = origGrayAt(oc + float2(stepOrigX, 0.0)) - origGrayAt(oc - float2(stepOrigX, 0.0));
            float tgy = origGrayAt(oc + float2(0.0, stepOrigY)) - origGrayAt(oc - float2(0.0, stepOrigY));
            float wFlat = 0.15 + 0.85 * exp(-(tgx * tgx + tgy * tgy) * 18.0);
            float wSpatial = (dx == 0 || dy == 0) ? 0.68 : 0.46;
            float w = wSpatial * wRange * wFlat;
            sumCol += uColor.eval(wc).rgb * w;
            sumW += w;
        }
    }
    return sumCol / max(sumW, 1e-4);
}
float3x3 srgbToXyz() {
    return float3x3(0.412453, 0.357580, 0.180423,
                    0.212671, 0.715160, 0.072169,
                    0.019334, 0.119193, 0.950227);
}
float3x3 xyzToSrgb() {
    return float3x3( 3.2404542, -1.5371385, -0.4985314,
                    -0.9692660,  1.8760108,  0.0415560,
                     0.0556434, -0.2040259,  1.0572252);
}
float3 srgbToLinear(float3 c) {
    float3 hi = pow((c + 0.055) / 1.055, float3(2.4));
    float3 lo = c / 12.92;
    return mix(lo, hi, step(float3(0.04045), c));
}
float3 linearToSrgb(float3 c) {
    float3 hi = 1.055 * pow(clamp(c, 0.0, 1.0), float3(1.0 / 2.4)) - 0.055;
    float3 lo = 12.92 * c;
    return mix(lo, hi, step(float3(0.0031308), c));
}
float3 labF(float3 v) {
    float3 cube = v * v * v;
    return mix((903.3 * v + 16.0) / 116.0, pow(clamp(v, 0.0, 1.0), float3(1.0 / 3.0)), step(float3(0.008856), v));
}
float3 labFinv(float3 v) {
    float3 cube = v * v * v;
    return mix((v * 116.0 - 16.0) / 903.3, cube, step(float3(0.008856), cube));
}
float3 rgbToLab(float3 rgb) {
    // SkSL mat constructors fill column-major, so vec*mat applies the
    // row-major matrix intended here.
    float3 xyz = srgbToLinear(clamp(rgb, 0.0, 1.0)) * srgbToXyz();
    xyz /= float3(0.95047, 1.0, 1.08883);
    float3 f = labF(xyz);
    return float3(116.0 * f.y - 16.0, 500.0 * (f.x - f.y), 200.0 * (f.y - f.z));
}
float3 labToRgb(float3 lab) {
    float fy = (lab.x + 16.0) / 116.0;
    float3 f = float3(fy + lab.y / 500.0, fy, fy - lab.z / 200.0);
    float3 xyz = labFinv(f) * float3(0.95047, 1.0, 1.08883);
    return linearToSrgb(xyz * xyzToSrgb());
}
"""
}
