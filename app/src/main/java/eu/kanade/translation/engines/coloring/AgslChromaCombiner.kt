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

    private val combineLock = Any()
    private val combineThread: HandlerThread by lazy {
        HandlerThread("mcv2-agsl-combine").apply {
            isDaemon = true
            start()
        }
    }
    private val combineHandler: Handler by lazy { Handler(combineThread.looper) }

    /** Renders at [mergeWidth]x[mergeHeight]; throws on GPU failure so the caller falls back to CPU. */
    fun combine(
        source: Bitmap,
        coloredWork: Bitmap,
        mergeWidth: Int,
        mergeHeight: Int,
        postParams: ColorizationPostParams = ColorizationPostParams(),
    ): Bitmap = synchronized(combineLock) {
        var renderer: HardwareRenderer? = null
        var reader: ImageReader? = null
        try {
            renderer = HardwareRenderer()
            reader = ImageReader.newInstance(
                mergeWidth,
                mergeHeight,
                PixelFormat.RGBA_8888,
                1,
                HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE,
            )
            val frameShown = CountDownLatch(1)
            reader.setOnImageAvailableListener({ frameShown.countDown() }, combineHandler)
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
            val image = checkNotNull(reader.acquireLatestImage()) { "chroma combine image is null" }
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
            float jpegBubbleResidualWhite = smoothstep(89.5, 92.5, colLab.x) * (1.0 - smoothstep(13.0, 16.5, colChroma));
            float interiorBubbleMask = max(
                smoothstep(0.985, 0.996, gray) * modelResidualWhite,
                smoothstep(0.968, 0.985, gray) * jpegBubbleResidualWhite
            );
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
float inkClearanceAt(float2 oc, float brightCenter, float2 step1, float2 step2) {
    float gR1 = origGrayAt(oc + float2(step1.x, 0.0));
    float gL1 = origGrayAt(oc - float2(step1.x, 0.0));
    float gD1 = origGrayAt(oc + float2(0.0, step1.y));
    float gU1 = origGrayAt(oc - float2(0.0, step1.y));
    float min1 = min(min(gR1, gL1), min(gD1, gU1));
    float c1 = mix(1.0, smoothstep(0.18, 0.42, min1), brightCenter);

    float gR2 = origGrayAt(oc + float2(step2.x, 0.0));
    float gL2 = origGrayAt(oc - float2(step2.x, 0.0));
    float gD2 = origGrayAt(oc + float2(0.0, step2.y));
    float gU2 = origGrayAt(oc - float2(0.0, step2.y));
    float min2 = min(min(gR2, gL2), min(gD2, gU2));
    float c2 = mix(1.0, smoothstep(0.18, 0.42, min2), brightCenter);

    float gx = gR1 - gL1;
    float gy = gD1 - gU1;
    float gradFlat = exp(-(gx * gx + gy * gy) * 18.0);
    return c1 * (0.35 + 0.65 * c2) * gradFlat;
}
float4 traceGeodesicRay(
    float2 dirNorm,
    float2 coord,
    float centerGray,
    float brightCenter,
    float2 workCoord,
    float2 workToOrig,
    float2 step1,
    float2 step2,
    float2 minWork,
    float2 maxWork
) {
    float3 sumCol = float3(0.0);
    float sumW = 0.0;
    float rayAlive = 1.0;
    float2 prevOrig = coord;
    for (int s = 1; s <= 3; s++) {
        float distWork = float(s) * 0.95;
        float2 wc = clamp(workCoord + dirNorm * distWork, minWork, maxWork);
        float2 curOrig = wc * workToOrig;
        float midGray = origGrayAt(0.5 * (prevOrig + curOrig));
        float tapGray = origGrayAt(curOrig);
        float segMinGray = min(midGray, tapGray);
        float inkPass = mix(1.0, smoothstep(0.18, 0.42, segMinGray), brightCenter);
        float maxStepDiff = max(abs(midGray - centerGray), abs(tapGray - centerGray));
        float stepRange = exp(-maxStepDiff * maxStepDiff * 34.0);
        rayAlive *= inkPass * stepRange;

        float tapClear = inkClearanceAt(curOrig, brightCenter, step1, step2);
        float wSpatial = (s == 1) ? 0.72 : ((s == 2) ? 0.56 : 0.40);
        float w = rayAlive * (0.04 + 0.96 * tapClear) * wSpatial;
        sumCol += uColor.eval(wc).rgb * w;
        sumW += w;
        prevOrig = curOrig;
    }
    return float4(sumCol, sumW);
}
float3 guidedSampleColor(float2 coord, float centerGray) {
    float2 workToOrig = uOrigSize / max(uWorkSize, float2(1.0));
    float2 workCoord = coord * (uWorkSize / max(uOrigSize, float2(1.0)));
    float2 minWork = float2(0.5);
    float2 maxWork = max(uWorkSize - float2(0.5), float2(0.5));
    float2 wc0 = clamp(workCoord, minWork, maxWork);
    float3 centerCol = uColor.eval(wc0).rgb;

    // 2D omnidirectional ink-wall clearance suppresses contaminated CNN halo strips running
    // parallel to black outlines so open-side interior samples dominate right up to 1 px of ink.
    float brightCenter = smoothstep(0.26, 0.46, centerGray);
    float2 step1 = max(workToOrig * 0.75, float2(1.0));
    float2 step2 = max(workToOrig * 1.45, float2(2.0));
    float centerClear = inkClearanceAt(coord, brightCenter, step1, step2);
    float centerW = 0.04 + 0.96 * centerClear;

    float4 acc = float4(centerCol * centerW, centerW);
    const float DIAG = 0.70710678;
    acc += traceGeodesicRay(float2( 1.0,  0.0), coord, centerGray, brightCenter, workCoord, workToOrig, step1, step2, minWork, maxWork);
    acc += traceGeodesicRay(float2(-1.0,  0.0), coord, centerGray, brightCenter, workCoord, workToOrig, step1, step2, minWork, maxWork);
    acc += traceGeodesicRay(float2( 0.0,  1.0), coord, centerGray, brightCenter, workCoord, workToOrig, step1, step2, minWork, maxWork);
    acc += traceGeodesicRay(float2( 0.0, -1.0), coord, centerGray, brightCenter, workCoord, workToOrig, step1, step2, minWork, maxWork);
    acc += traceGeodesicRay(float2( DIAG,  DIAG), coord, centerGray, brightCenter, workCoord, workToOrig, step1, step2, minWork, maxWork);
    acc += traceGeodesicRay(float2(-DIAG,  DIAG), coord, centerGray, brightCenter, workCoord, workToOrig, step1, step2, minWork, maxWork);
    acc += traceGeodesicRay(float2( DIAG, -DIAG), coord, centerGray, brightCenter, workCoord, workToOrig, step1, step2, minWork, maxWork);
    acc += traceGeodesicRay(float2(-DIAG, -DIAG), coord, centerGray, brightCenter, workCoord, workToOrig, step1, step2, minWork, maxWork);
    return acc.rgb / max(acc.a, 1e-4);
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
