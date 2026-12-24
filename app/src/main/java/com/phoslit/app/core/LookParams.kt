package com.phoslit.app.core

import java.nio.FloatBuffer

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
    val blackFloor: Float = 0.0f
) {
    /** Hard clamp of every field to its documented safe range before it reaches the GPU or disk. */
    fun clamped(): LookParams = copy(
        intensity = intensity.coerceIn(0f, 1f),
        grain = grain.coerceIn(0f, 0.4f),
        halation = halation.coerceIn(0f, 1f),
        vignette = vignette.coerceIn(0f, 1f),
        exposureEv = exposureEv.coerceIn(-2f, 2f),
        brightness = brightness.coerceIn(-0.5f, 0.5f),
        contrast = contrast.coerceIn(0.5f, 1.5f),
        highlights = highlights.coerceIn(-1f, 1f),
        shadows = shadows.coerceIn(-1f, 1f),
        warmth = warmth.coerceIn(-1f, 1f),
        bloom = bloom.coerceIn(0f, 1f),
        chromaAberration = chromaAberration.coerceIn(0f, 1f),
        grainSize = grainSize.coerceIn(0.5f, 2.5f),
        fade = fade.coerceIn(0f, 1f),
        lensSoftness = lensSoftness.coerceIn(0f, 1f),
        highlightRolloff = highlightRolloff.coerceIn(0f, 1f),
        colorGrain = colorGrain.coerceIn(0f, 1f),
        lightLeak = lightLeak.coerceIn(0f, 1f),
        blackFloor = blackFloor.coerceIn(0f, 1f)
    )

    companion object {
        /** True when no tone adjustment deviates from neutral (shader fast path). */
        fun isNeutralTone(params: LookParams): Boolean =
            kotlin.math.abs(params.exposureEv) < 0.002f &&
                kotlin.math.abs(params.brightness) < 0.002f &&
                kotlin.math.abs(params.contrast - 1.0f) < 0.002f &&
                kotlin.math.abs(params.highlights) < 0.002f &&
                kotlin.math.abs(params.shadows) < 0.002f &&
                kotlin.math.abs(params.warmth) < 0.002f
    }
}

data class CubeLut(
    val title: String,
    val size: Int,
    val data: FloatBuffer
)
