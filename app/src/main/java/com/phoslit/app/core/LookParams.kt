package com.phoslit.app.core

import java.nio.FloatBuffer
import kotlin.math.abs

/**
 * coerceIn lets NaN sail through untouched (every NaN comparison is false).
 * Hostile JSON ("NaN" strings, bare NaN tokens) or typed pill text must be
 * neutralized to the field's neutral value before range clamping.
 */
internal fun Float.nanOr(neutral: Float): Float = if (isNaN()) neutral else this

/**
 * Non-destructive "look" parameters applied live in the GLES composite shader
 * BEFORE the 3D LUT (Lightroom-style Basic panel feeding a creative profile).
 * These never touch the RAW sensor data in the .dng; they are serialized into
 * the JSON sidecar so every capture keeps its exact recipe.
 *
 * Tone ranges:
 *  exposureEv  -2.0..+2.0  (default 0, light multiplier = pow(2, ev))
 *  brightness  -0.5..+0.5  (default 0, subtle lift/offset)
 *  contrast     0.5..1.5   (default 1, pivot around 0.5)
 *  highlights  -1.0..+1.0  (default 0, luma-masked upper recovery/push)
 *  shadows     -1.0..+1.0  (default 0, luma-masked lower lift/crush)
 *  warmth      -1.0..+1.0  (default 0, R/B white-balance shift)
 *
 * Film ranges: intensity 0..1, grain 0..0.4, halation 0..1, vignette 0..1.
 *
 * Optical film-emulation ranges (neutral = pure .cube LUT path, branches skipped):
 *  bloom             0..1    (default 0, neutral Pro-Mist-style highlight diffusion)
 *  chromaAberration  0..1    (default 0, radial edge-only R/B fringing)
 *  grainSize         0.5..2.5(default 1, grain coarseness; fine 35mm -> chunky 8mm)
 *  fade              0..1    (default 0, matte black-point lift post-LUT)
 *
 * Vintage optical/photochemical physics layer (all default 0 = pure .cube path):
 *  lensSoftness      0..1    (pre-LUT sub-texel glass micro-blur, kills digital sharpening)
 *  highlightRolloff  0..1    (filmic soft-knee shoulder on upper luma, creamy highlights)
 *  colorGrain        0..1    (per-channel RGB dye-cloud speckle, C-41 scanned-negative feel)
 *  lightLeak         0..1    (asymmetric warm amber edge leak; breathes in preview,
 *                             seeded per-shot in the offscreen baker)
 *  blackFloor        0..1    (print black-point toe lift only below ~0.30 luma;
 *                             matte/photobook blacks WITHOUT greying mid-darks)
 *
 * Lightroom-style grading suite (LUT-tab sub-segments, all neutral = untouched):
 *  whites/blacks     -1..+1  (upper/lower masked gain, beyond Highlights/Shadows)
 *  tint              -1..+1  (green <-> magenta WB axis, complements warmth)
 *  vibrance          -1..+1  (skin-safe saturation lift on low-chroma pixels)
 *  saturation         0..2   (global luma-pivot saturation, default 1)
 *  clarity           -1..+1  (midtone local contrast from the 1/4-res low-frequency field)
 *  dehaze            -1..+1  (veil lift/crush on the low-luma band)
 *  split*            hue 0..360, sat 0..1, balance -1..+1 (shadow/highlight toning)
 *  hsl*              eight 45° bands, hue/sat/lum shifts each -1..+1 (±30° hue max)
 *  curve*            monotone control points as flat [x0,y0,x1,y1,...] pairs in 0..1,
 *                    identity [(0,0),(1,1)] = skipped; baked CPU-side into a 256x1 ramp.
 *
 * Advanced analog physics (all default 0 = mathematically identical to the prior build):
 *  grainClump        0..1    (photochemical clumping: coarse silver-halide clusters blended
 *                            into the fine crystal hash, weighted toward shadow density)
 *  halationContrast  0..1    (contrast-gated dual-radius halation: tight orange core gated
 *                            on local highlight-vs-base edge, wide crimson base-bounce ring)
 *  paperDmaxTint     0..1    (print-paper Dmax: channel-skewed cool/olive toe floor that
 *                            stays below 0.35 luma instead of greying like flat fade)
 *  cornerSoftness    0..1    (radially scales lensSoftness so the center stays crisp and
 *                            corners surrender micro-contrast; adds cat-eye vignette geometry)
 *  pushPull          -2..+2  (coupled chemistry macro: exposure/midtone slope, grain size
 *                            & amount, pushed shadow-toe olive drift, shoulder tightness)
 */
data class LookParams(
    val lutFileName: String? = null,
    val intensity: Float = 1.0f,
    val grain: Float = 0.08f,
    val halation: Float = 0.15f,
    val vignette: Float = 0.18f,
    val exposureEv: Float = 0.0f,
    val brightness: Float = 0.0f,
    val contrast: Float = 1.0f,
    val highlights: Float = 0.0f,
    val shadows: Float = 0.0f,
    val warmth: Float = 0.0f,
    val bloom: Float = 0.0f,
    val chromaAberration: Float = 0.0f,
    val grainSize: Float = 1.0f,
    val fade: Float = 0.0f,
    val lensSoftness: Float = 0.0f,
    val highlightRolloff: Float = 0.0f,
    val colorGrain: Float = 0.0f,
    val lightLeak: Float = 0.0f,
    val blackFloor: Float = 0.0f,
    val whites: Float = 0.0f,
    val blacks: Float = 0.0f,
    val tint: Float = 0.0f,
    val vibrance: Float = 0.0f,
    val saturation: Float = 1.0f,
    val clarity: Float = 0.0f,
    val dehaze: Float = 0.0f,
    val splitShadowHue: Float = 30.0f,
    val splitShadowSat: Float = 0.0f,
    val splitHighlightHue: Float = 210.0f,
    val splitHighlightSat: Float = 0.0f,
    val splitBalance: Float = 0.0f,
    val hslHue: FloatArray = FloatArray(HSL_BANDS),
    val hslSat: FloatArray = FloatArray(HSL_BANDS),
    val hslLum: FloatArray = FloatArray(HSL_BANDS),
    val curveLuma: FloatArray = IDENTITY_CURVE,
    val curveRed: FloatArray = IDENTITY_CURVE,
    val curveGreen: FloatArray = IDENTITY_CURVE,
    val curveBlue: FloatArray = IDENTITY_CURVE,
    val grainClump: Float = 0.0f,
    val halationContrast: Float = 0.0f,
    val paperDmaxTint: Float = 0.0f,
    val cornerSoftness: Float = 0.0f,
    val pushPull: Float = 0.0f
) {
    /** Hard clamp of every field to its documented safe range before it reaches the GPU or disk. */
    fun clamped(): LookParams = copy(
        intensity = intensity.nanOr(1f).coerceIn(0f, 1f),
        grain = grain.nanOr(0f).coerceIn(0f, 0.4f),
        halation = halation.nanOr(0f).coerceIn(0f, 1f),
        vignette = vignette.nanOr(0f).coerceIn(0f, 1f),
        exposureEv = exposureEv.nanOr(0f).coerceIn(-2f, 2f),
        brightness = brightness.nanOr(0f).coerceIn(-0.5f, 0.5f),
        contrast = contrast.nanOr(1f).coerceIn(0.5f, 1.5f),
        highlights = highlights.nanOr(0f).coerceIn(-1f, 1f),
        shadows = shadows.nanOr(0f).coerceIn(-1f, 1f),
        warmth = warmth.nanOr(0f).coerceIn(-1f, 1f),
        bloom = bloom.nanOr(0f).coerceIn(0f, 1f),
        chromaAberration = chromaAberration.nanOr(0f).coerceIn(0f, 1f),
        grainSize = grainSize.nanOr(1f).coerceIn(0.5f, 2.5f),
        fade = fade.nanOr(0f).coerceIn(0f, 1f),
        lensSoftness = lensSoftness.nanOr(0f).coerceIn(0f, 1f),
        highlightRolloff = highlightRolloff.nanOr(0f).coerceIn(0f, 1f),
        colorGrain = colorGrain.nanOr(0f).coerceIn(0f, 1f),
        lightLeak = lightLeak.nanOr(0f).coerceIn(0f, 1f),
        blackFloor = blackFloor.nanOr(0f).coerceIn(0f, 1f),
        whites = whites.nanOr(0f).coerceIn(-1f, 1f),
        blacks = blacks.nanOr(0f).coerceIn(-1f, 1f),
        tint = tint.nanOr(0f).coerceIn(-1f, 1f),
        vibrance = vibrance.nanOr(0f).coerceIn(-1f, 1f),
        saturation = saturation.nanOr(1f).coerceIn(0f, 2f),
        clarity = clarity.nanOr(0f).coerceIn(-1f, 1f),
        dehaze = dehaze.nanOr(0f).coerceIn(-1f, 1f),
        splitShadowHue = splitShadowHue.nanOr(30f).coerceIn(0f, 360f),
        splitShadowSat = splitShadowSat.nanOr(0f).coerceIn(0f, 1f),
        splitHighlightHue = splitHighlightHue.nanOr(210f).coerceIn(0f, 360f),
        splitHighlightSat = splitHighlightSat.nanOr(0f).coerceIn(0f, 1f),
        splitBalance = splitBalance.nanOr(0f).coerceIn(-1f, 1f),
        hslHue = clampBandArray(hslHue),
        hslSat = clampBandArray(hslSat),
        hslLum = clampBandArray(hslLum),
        curveLuma = ToneCurveMath.sanitize(curveLuma),
        curveRed = ToneCurveMath.sanitize(curveRed),
        curveGreen = ToneCurveMath.sanitize(curveGreen),
        curveBlue = ToneCurveMath.sanitize(curveBlue),
        grainClump = grainClump.nanOr(0f).coerceIn(0f, 1f),
        halationContrast = halationContrast.nanOr(0f).coerceIn(0f, 1f),
        paperDmaxTint = paperDmaxTint.nanOr(0f).coerceIn(0f, 1f),
        cornerSoftness = cornerSoftness.nanOr(0f).coerceIn(0f, 1f),
        pushPull = pushPull.nanOr(0f).coerceIn(-2f, 2f)
    )

    /** True while every channel curve is the straight diagonal (GL branch skipped). */
    fun isCurveIdentity(): Boolean =
        ToneCurveMath.isIdentity(curveLuma) && ToneCurveMath.isIdentity(curveRed) &&
            ToneCurveMath.isIdentity(curveGreen) && ToneCurveMath.isIdentity(curveBlue)

    /** True while all eight bands are completely untouched. */
    fun isHslNeutral(): Boolean =
        isAllZero(hslHue) && isAllZero(hslSat) && isAllZero(hslLum)

    /** True while both split-tone amounts are fully off. */
    fun isSplitNeutral(): Boolean =
        abs(splitShadowSat) < 0.002f && abs(splitHighlightSat) < 0.002f

    private fun clampBandArray(values: FloatArray): FloatArray {
        var dirty = false
        for (v in values) {
            if (v < -1f || v > 1f || v.isNaN()) {
                dirty = true
                break
            }
        }
        if (!dirty) return values
        return FloatArray(HSL_BANDS) { i -> values.getOrElse(i) { 0f }.coerceIn(-1f, 1f) }
    }

    companion object {
        const val HSL_BANDS = 8
        val IDENTITY_CURVE = floatArrayOf(0f, 0f, 1f, 1f)

        /** True when no tone adjustment deviates from neutral (shader fast path). */
        fun isNeutralTone(params: LookParams): Boolean =
            kotlin.math.abs(params.exposureEv) < 0.002f &&
                kotlin.math.abs(params.brightness) < 0.002f &&
                kotlin.math.abs(params.contrast - 1.0f) < 0.002f &&
                kotlin.math.abs(params.highlights) < 0.002f &&
                kotlin.math.abs(params.shadows) < 0.002f &&
                kotlin.math.abs(params.warmth) < 0.002f

        private fun isAllZero(values: FloatArray): Boolean {
            for (v in values) if (abs(v) >= 0.002f) return false
            return true
        }
    }
}

data class CubeLut(
    val title: String,
    val size: Int,
    val data: FloatBuffer
)
