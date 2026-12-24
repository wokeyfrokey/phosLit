package com.phoslit.app

import com.phoslit.app.core.CubeLut
import com.phoslit.app.core.LookParams
import com.phoslit.app.lut.BuiltInFilmLuts
import com.phoslit.app.lut.CubeLutParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max

/**
 * 3rd-pass color-science release gates:
 *  1. RAW Clean (all-neutral look, identity LUT) is a true 1e-4 passthrough of
 *     the full 256-step gray ramp and a 12-patch ColorChecker set.
 *  2. No slider combination - individually at either extreme or stacked into
 *     kitchen-sink looks - ever produces NaN/Inf or out-of-[0,1] pixels.
 *  3. Every built-in 33^3 LUT table is finite/in-range and maps both a neutral
 *     and a sky-blue ramp with no hard if-branch seams (maxStep <= 0.025).
 *  4. The 8-band HSL mixer stays seam-free at full push on any band.
 */
class ColorMathReleaseTest {

    private val uvCenter = floatArrayOf(0.5f, 0.5f)
    private val seedTime = 11.7f

    /** Exactly what the app means by "RAW Clean": LookParams() minus its
     *  artistic defaults (the viewfinder ships a light grain/halation/vignette
     *  wash, which is a look choice, not a passthrough). */
    private val rawClean = LookParams(grain = 0f, halation = 0f, vignette = 0f)

    private val patches = arrayOf(
        floatArrayOf(0.05f, 0.05f, 0.05f), floatArrayOf(0.12f, 0.10f, 0.09f),
        floatArrayOf(0.25f, 0.25f, 0.25f), floatArrayOf(0.40f, 0.40f, 0.40f),
        floatArrayOf(0.55f, 0.55f, 0.55f), floatArrayOf(0.70f, 0.70f, 0.70f),
        floatArrayOf(0.85f, 0.85f, 0.85f), floatArrayOf(0.95f, 0.95f, 0.95f),
        floatArrayOf(0.75f, 0.25f, 0.20f), floatArrayOf(0.25f, 0.50f, 0.75f),
        floatArrayOf(0.35f, 0.60f, 0.30f), floatArrayOf(0.65f, 0.40f, 0.70f)
    )

    private fun render(px: FloatArray, look: LookParams = rawClean, lut: CubeLut? = null) =
        FilmMath.render(px, look, lut, uvCenter, seedTime)

    // ---------------------------------------------------------------- 1

    @Test
    fun exposureKnobIsTrueStopsScale() {
        // GLSL: baseColor *= exp2(effExposureEv) -> +1 EV doubles the light.
        // Measured on a dim patch, safely below the filmic shoulder.
        val dim = floatArrayOf(0.10f, 0.10f, 0.10f)
        val at0 = render(dim.copyOf())
        val atPlus = render(dim.copyOf(), rawClean.copy(exposureEv = 1f))
        val atMinus = render(dim.copyOf(), rawClean.copy(exposureEv = -1f))
        val upRatio = atPlus[0] / at0[0]
        val downRatio = atMinus[0] / at0[0]
        assertTrue("+1 EV must approximate doubling (ratio $upRatio)", upRatio in 1.75f..2.25f)
        assertTrue("-1 EV must approximate halving (ratio $downRatio)", downRatio in 0.44f..0.57f)
        // Contrast must pivot exactly at mid gray and expand both flanks.
        val strong = rawClean.copy(contrast = 1.5f)
        assertEquals("contrast pivot must sit at 0.5",
            0.5f, render(floatArrayOf(0.5f, 0.5f, 0.5f), strong)[0], 1e-3f)
        assertTrue("contrast must raise 0.8", render(floatArrayOf(0.8f, 0.8f, 0.8f), strong)[0] > 0.8f)
        assertTrue("contrast must lower 0.2", render(floatArrayOf(0.2f, 0.2f, 0.2f), strong)[0] < 0.2f)
    }

    @Test
    fun rawCleanIsExactPassthrough() {
        for (s in 0..255) {
            val v = s / 255f
            val out = render(floatArrayOf(v, v, v))
            for (ch in 0..2) {
                assertEquals("RAW Clean moved gray $v ch$ch -> ${out[ch]}", v, out[ch], 1e-4f)
            }
        }
        for (p in patches) {
            val out = render(p.copyOf())
            for (ch in 0..2) {
                assertEquals("RAW Clean moved patch ${p.toList()} ch$ch", p[ch], out[ch], 1e-4f)
            }
        }
        // The identity must also hold with an identity 33^3 table uploaded.
        val identity33 = CubeLutParser.createIdentity(33)
        for (s in 0..255 step 7) {
            val v = s / 255f
            val out = render(floatArrayOf(v, v, v), rawClean, identity33)
            for (ch in 0..2) assertEquals("identity-33 LUT drifted at $v", v, out[ch], 2e-3f)
        }
    }

    // ---------------------------------------------------------------- 2

    private val samples = listOf(
        floatArrayOf(0f, 0f, 0f),
        floatArrayOf(0.5f, 0.5f, 0.5f),
        floatArrayOf(1f, 1f, 1f),
        floatArrayOf(0.95f, 0.20f, 0.10f),
        floatArrayOf(0.10f, 0.90f, 0.95f),
        floatArrayOf(0.30f, 0.05f, 0.60f)
    )

    private fun assertSane(look: LookParams, label: String) {
        for (uv in listOf(uvCenter, floatArrayOf(0.02f, 0.98f), floatArrayOf(0.98f, 0.02f))) {
            for (px in samples) {
                val out = FilmMath.render(px, look.clamped(), null, uv, seedTime)
                for (ch in 0..2) {
                    val v = out[ch]
                    assertTrue("$label: NaN/Inf at px=${px.toList()} uv=$uv ch$ch",
                        !v.isNaN() && !v.isInfinite())
                    assertTrue("$label: out of range ($v) at px=${px.toList()} uv=$uv ch$ch",
                        v >= -1e-3f && v <= 1f + 1e-3f)
                }
            }
        }
    }

    @Test
    fun singleKnobExtremesStayInRange() {
        // Each scalar at BOTH ends of its clamped() range, alone against RAW Clean.
        val extremes: Map<String, (LookParams, Float) -> LookParams> = mapOf(
            "exposureEv" to { l, v -> l.copy(exposureEv = v) },
            "brightness" to { l, v -> l.copy(brightness = v) },
            "contrast" to { l, v -> l.copy(contrast = v) },
            "highlights" to { l, v -> l.copy(highlights = v) },
            "shadows" to { l, v -> l.copy(shadows = v) },
            "whites" to { l, v -> l.copy(whites = v) },
            "blacks" to { l, v -> l.copy(blacks = v) },
            "warmth" to { l, v -> l.copy(warmth = v) },
            "tint" to { l, v -> l.copy(tint = v) },
            "vibrance" to { l, v -> l.copy(vibrance = v) },
            "saturation" to { l, v -> l.copy(saturation = v) },
            "clarity" to { l, v -> l.copy(clarity = v) },
            "dehaze" to { l, v -> l.copy(dehaze = v) },
            "bloom" to { l, v -> l.copy(bloom = v) },
            "halation" to { l, v -> l.copy(halation = v) },
            "halationContrast" to { l, v -> l.copy(halationContrast = v) },
            "chromaAberration" to { l, v -> l.copy(chromaAberration = v) },
            "grain" to { l, v -> l.copy(grain = v) },
            "grainSize" to { l, v -> l.copy(grainSize = v) },
            "grainClump" to { l, v -> l.copy(grainClump = v) },
            "colorGrain" to { l, v -> l.copy(colorGrain = v) },
            "fade" to { l, v -> l.copy(fade = v) },
            "vignette" to { l, v -> l.copy(vignette = v) },
            "cornerSoftness" to { l, v -> l.copy(cornerSoftness = v) },
            "lensSoftness" to { l, v -> l.copy(lensSoftness = v) },
            "highlightRolloff" to { l, v -> l.copy(highlightRolloff = v) },
            "lightLeak" to { l, v -> l.copy(lightLeak = v) },
            "blackFloor" to { l, v -> l.copy(blackFloor = v) },
            "paperDmaxTint" to { l, v -> l.copy(paperDmaxTint = v) },
            "pushPull" to { l, v -> l.copy(pushPull = v) },
            "splitShadowSat" to { l, v -> l.copy(splitShadowSat = v, splitShadowHue = 30f) },
            "splitHighlightSat" to { l, v -> l.copy(splitHighlightSat = v, splitHighlightHue = 210f) },
            "splitBalance" to { l, v -> l.copy(splitBalance = v) }
        )
        for ((name, set) in extremes) {
            // Ranges mirror LookParams.clamped(); probe both bounds.
            val bounds = when (name) {
                "contrast" -> 0.5f to 1.5f
                "grainSize" -> 0.5f to 2.5f
                "grain" -> 0f to 0.4f
                "saturation" -> 0f to 2f
                "pushPull" -> -2f to 2f
                "splitBalance" -> -1f to 1f
                else -> -1f to 1f
            }
            assertSane(set(rawClean, bounds.first), "$name=min(${bounds.first})")
            assertSane(set(rawClean, bounds.second), "$name=max(${bounds.second})")
        }
    }

    @Test
    fun kitchenSinkStacksStayInRange() {
        val everythingMax = rawClean.copy(
            exposureEv = 2f, brightness = 0.5f, contrast = 1.5f, highlights = 1f,
            shadows = 1f, whites = 1f, blacks = 1f, warmth = 1f, tint = 1f,
            vibrance = 1f, saturation = 2f, clarity = 1f, dehaze = 1f,
            splitShadowHue = 0f, splitShadowSat = 1f, splitHighlightHue = 180f,
            splitHighlightSat = 1f, splitBalance = 1f, bloom = 1f, halation = 1f,
            halationContrast = 1f, chromaAberration = 1f, grain = 0.4f, grainSize = 2.5f,
            grainClump = 1f, colorGrain = 1f, fade = 1f, vignette = 1f,
            cornerSoftness = 1f, lensSoftness = 1f, highlightRolloff = 1f,
            lightLeak = 1f, blackFloor = 1f, paperDmaxTint = 1f, pushPull = 2f,
            hslHue = FloatArray(8, { 1f }), hslSat = FloatArray(8, { 1f }),
            hslLum = FloatArray(8, { 1f })
        )
        assertSane(everythingMax, "everything-max")

        val everythingOpposite = everythingMax.copy(
            exposureEv = -2f, brightness = -0.5f, contrast = 0.5f, highlights = -1f,
            shadows = -1f, whites = -1f, blacks = -1f, warmth = -1f, tint = -1f,
            vibrance = -1f, saturation = 0f, clarity = -1f, dehaze = -1f,
            splitBalance = -1f, grainSize = 0.5f, pushPull = -2f,
            hslHue = FloatArray(8, { -1f }), hslSat = FloatArray(8, { -1f }),
            hslLum = FloatArray(8, { -1f })
        )
        assertSane(everythingOpposite, "everything-min")

        // Pre-LUT clipping trap: max everything then clamp back through the
        // inverse stack - the mid pipeline must still land inside the print.
        assertSane(everythingMax.copy(intensity = 0f), "everything-max intensity 0")
        assertSane(
            rawClean.copy(fade = 1f, blackFloor = 1f, paperDmaxTint = 1f,
                whites = 1f, blacks = -1f, exposureEv = 2f, pushPull = -2f),
            "washout pile-up"
        )
        assertSane(
            rawClean.copy(dehaze = 1f, blacks = 1f, contrast = 1.5f, clarity = -1f,
                highlightRolloff = 1f),
            "crush pile-up"
        )
    }

    // ---------------------------------------------------------------- 3

    private val builtinKeys = listOf(
        "jade_transit", "neon_fluor", "cobalt_98", "overpass_bleach",
        "rust_coast", "seaside_air", "matinee_35", "shoebox_94"
    )

    private fun maxStep(direction: FloatArray, look: LookParams, lut: CubeLut?): Float {
        var prev: FloatArray? = null
        var jump = 0f
        for (s in 0..255) {
            val k = s / 255f
            val out = render(FloatArray(3) { direction[it] * k }, look, lut)
            prev?.let { p -> for (ch in 0..2) jump = max(jump, abs(out[ch] - p[ch])) }
            prev = out
        }
        return jump
    }

    @Test
    fun everyBuiltinLutIsFiniteAndSeamless() {
        for (key in builtinKeys) {
            val lut = runBlocking { BuiltInFilmLuts.get(key) }
            assertTrue("built-in LUT missing: $key", lut != null)
            lut!!
            assertEquals("$key is not a 33^3 table", 33, lut.size)
            val data = lut.data.duplicate()
            data.position(0)
            while (data.hasRemaining()) {
                val v = data.get()
                assertTrue("$key table NaN/Inf", !v.isNaN() && !v.isInfinite())
                assertTrue("$key table out of [0,1]: $v", v >= -1e-3f && v <= 1f + 1e-3f)
            }
            // Seam check through a NEUTRAL look isolates LUT branch seams from
            // tone-curve interactions (the preset stacks are covered by
            // PresetAuditTest's jump gate).
            val neutral = rawClean.copy(grain = 0f)
            val jn = maxStep(floatArrayOf(1f, 1f, 1f), neutral, lut)
            val js = maxStep(floatArrayOf(0.40f, 0.55f, 0.80f), neutral, lut)
            val jw = maxStep(floatArrayOf(0.85f, 0.55f, 0.30f), neutral, lut)
            assertTrue("$key neutral ramp seam $jn > 0.025", jn <= 0.025f)
            assertTrue("$key sky ramp seam $js > 0.025", js <= 0.025f)
            assertTrue("$key skin ramp seam $jw > 0.025", jw <= 0.025f)
        }
    }

    // ---------------------------------------------------------------- 4

    @Test
    fun hslMixerStaysSeamlessAtFullPush() {
        val sky = floatArrayOf(0.40f, 0.55f, 0.80f)
        for (band in 0 until 8) {
            for (axis in listOf("hslHue", "hslSat", "hslLum")) {
                val push = { arr: FloatArray -> FloatArray(8) { if (it == band) 1f else arr[it] } }
                val look = when (axis) {
                    "hslHue" -> rawClean.copy(hslHue = push(rawClean.hslHue))
                    "hslSat" -> rawClean.copy(hslSat = push(rawClean.hslSat))
                    else -> rawClean.copy(hslLum = push(rawClean.hslLum))
                }
                val jump = maxStep(sky, look, null)
                assertTrue("band $band $axis=1 seam $jump > 0.025", jump <= 0.025f)
            }
        }
        // All bands slammed on every axis at once.
        val all = rawClean.copy(
            hslHue = FloatArray(8, { 1f }), hslSat = FloatArray(8, { 1f }),
            hslLum = FloatArray(8, { -1f })
        )
        val jump = maxStep(sky, all, null)
        assertTrue("all-band HSL pile-up seam $jump > 0.025", jump <= 0.025f)
        assertSane(all, "all-band HSL pile-up")
    }
}
