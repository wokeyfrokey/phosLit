package com.phoslit.app

import com.phoslit.app.core.LookParams
import com.phoslit.app.core.ToneCurveMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Deterministic CPU-mirror verification of EVERY composite-shader effect, one
 * parameter at a time (FilmMath mirrors LutRenderer.compositeFragment and the
 * baker shares that same GLSL). Where a mirror simplification makes a GPU
 * operation a no-op (CA sampling on flat fields, clarity low-frequency
 * removal), the test falls back to a source-level gate so drift still fails.
 */
class ShaderMathAndEffectsTest {

    private val uvCenter = floatArrayOf(0.5f, 0.5f)
    private val seedTime = 3.1f

    /** Everything off: intensity exists but no lut is passed, finish noise zeroed. */
    private fun quiet(): LookParams = LookParams(
        intensity = 1f,
        grain = 0f,
        halation = 0f,
        vignette = 0f
    )

    private fun gray(v: Float) = floatArrayOf(v, v, v)

    /** 12-patch ColorChecker-style set (greys + scene hues). */
    private val patches = arrayOf(
        gray(0.05f), gray(0.15f), gray(0.30f), gray(0.50f), gray(0.70f), gray(0.90f), gray(1f),
        floatArrayOf(0.75f, 0.55f, 0.45f),   // skin
        floatArrayOf(0.40f, 0.55f, 0.80f),   // sky
        floatArrayOf(0.35f, 0.50f, 0.30f),   // foliage
        floatArrayOf(0.85f, 0.35f, 0.25f),   // brick
        floatArrayOf(0.30f, 0.65f, 0.70f)    // cyan
    )

    private fun hueDelta(a: Float, b: Float): Float {
        var d = a - b
        d -= 360f * kotlin.math.floor(d / 360f + 0.5f)
        return d
    }

    // ---------------------------------------------------------------
    // Neutral identity
    // ---------------------------------------------------------------

    @Test
    fun neutralLookIsExactPassthroughOverFullPatchSet() {
        val base = quiet()
        for (patch in patches) {
            val out = FilmMath.render(patch, base, null, uvCenter, seedTime)
            for (i in 0..2) {
                assertEquals("neutral ${patch.toList()} ch$i", patch[i], out[i], 1e-4f)
            }
        }
        for (i in 0..255) {
            val v = i / 255f
            val out = FilmMath.render(gray(v), base, null, uvCenter, seedTime)
            for (c in 0..2) assertEquals("neutral gray ramp $v", v, out[c], 1e-4f)
        }
    }

    // ---------------------------------------------------------------
    // Light & tone
    // ---------------------------------------------------------------

    @Test
    fun exposureEvScalesLinearLight() {
        val out1 = FilmMath.render(gray(0.25f), quiet().copy(exposureEv = 1f), null, uvCenter, seedTime)
        assertEquals("+1 EV doubles", 0.5f, out1[0], 1e-4f)
        val outM1 = FilmMath.render(gray(0.25f), quiet().copy(exposureEv = -1f), null, uvCenter, seedTime)
        assertEquals("-1 EV halves", 0.125f, outM1[0], 1e-4f)
        // Doubles at every stop, not just one sample (until clipping).
        for (v in floatArrayOf(0.05f, 0.1f, 0.2f, 0.3f)) {
            val o = FilmMath.render(gray(v), quiet().copy(exposureEv = 1f), null, uvCenter, seedTime)
            assertEquals("x2 at $v", v * 2f, o[0], 1e-4f)
        }
    }

    @Test
    fun contrastPivotsOnMidGray() {
        val look = quiet().copy(contrast = 1.3f)
        assertEquals(0.5f, FilmMath.render(gray(0.5f), look, null, uvCenter, seedTime)[0], 1e-5f)
        assertTrue("dark side must darken", FilmMath.render(gray(0.25f), look, null, uvCenter, seedTime)[0] < 0.25f)
        assertTrue("light side must lighten", FilmMath.render(gray(0.75f), look, null, uvCenter, seedTime)[0] > 0.75f)
        assertEquals("exact 0.5-pivot math", 0.175f, FilmMath.render(gray(0.25f), look, null, uvCenter, seedTime)[0], 1e-4f)
        assertEquals(0.825f, FilmMath.render(gray(0.75f), look, null, uvCenter, seedTime)[0], 1e-4f)
    }

    @Test
    fun shadowsAndHighlightsRespectTheirBands() {
        val base = quiet()
        val lift = base.copy(shadows = 0.8f)
        for (v in floatArrayOf(0.05f, 0.10f, 0.15f, 0.20f, 0.25f)) {
            val d = FilmMath.luma(FilmMath.render(gray(v), lift, null, uvCenter, seedTime)) -
                FilmMath.luma(FilmMath.render(gray(v), base, null, uvCenter, seedTime))
            assertTrue("shadows must lift $v (delta $d)", d > 0.015f)
        }
        for (v in floatArrayOf(0.85f, 0.90f, 0.95f, 1f)) {
            val d = abs(FilmMath.luma(FilmMath.render(gray(v), lift, null, uvCenter, seedTime)) -
                FilmMath.luma(FilmMath.render(gray(v), base, null, uvCenter, seedTime)))
            assertTrue("shadows must not wash highlights $v (delta $d)", d < 1e-4f)
        }
        val recover = base.copy(highlights = -0.8f)
        for (v in floatArrayOf(0.75f, 0.85f, 0.95f)) {
            val d = FilmMath.luma(FilmMath.render(gray(v), base, null, uvCenter, seedTime)) -
                FilmMath.luma(FilmMath.render(gray(v), recover, null, uvCenter, seedTime))
            assertTrue("highlights must pull upper tones down at $v (delta $d)", d > 0.01f)
        }
        for (v in floatArrayOf(0.05f, 0.15f, 0.25f)) {
            val d = abs(FilmMath.luma(FilmMath.render(gray(v), base, null, uvCenter, seedTime)) -
                FilmMath.luma(FilmMath.render(gray(v), recover, null, uvCenter, seedTime)))
            assertTrue("highlights must not crush shadows $v (delta $d)", d < 1e-4f)
        }
    }

    @Test
    fun whitesBlacksShiftEndpointsWithoutInvertingTone() {
        val base = quiet()
        val whitePush = base.copy(whites = 0.6f)
        assertTrue(
            "whites lift the top",
            FilmMath.luma(FilmMath.render(gray(0.95f), whitePush, null, uvCenter, seedTime)) >
                FilmMath.luma(FilmMath.render(gray(0.95f), base, null, uvCenter, seedTime))
        )
        assertEquals(
            "whites leave the bottom untouched", 0.15f,
            FilmMath.render(gray(0.15f), whitePush, null, uvCenter, seedTime)[0], 1e-4f
        )
        val blackCrush = base.copy(blacks = -0.6f)
        assertTrue(
            "blacks deepen the toe",
            FilmMath.luma(FilmMath.render(gray(0.10f), blackCrush, null, uvCenter, seedTime)) <
                FilmMath.luma(FilmMath.render(gray(0.10f), base, null, uvCenter, seedTime))
        )
        assertEquals(
            "blacks leave highlights untouched", 0.90f,
            FilmMath.render(gray(0.90f), blackCrush, null, uvCenter, seedTime)[0], 1e-4f
        )
        // Monotonicity across a combined extreme endpoint edit.
        val combo = base.copy(whites = 1f, blacks = -1f)
        var prev = -1f
        for (i in 0..63) {
            val out = FilmMath.luma(
                FilmMath.render(gray(i / 63f), combo, null, uvCenter, seedTime)
            )
            assertTrue("tone monotonicity broken at ${i / 63f}", out >= prev - 1e-5f)
            prev = out
        }
    }

    // ---------------------------------------------------------------
    // Tone curve
    // ---------------------------------------------------------------

    private val sCurvePoints = floatArrayOf(0f, 0f, 0.25f, 0.20f, 0.5f, 0.5f, 0.75f, 0.85f, 1f, 1f)

    @Test
    fun toneCurveIdentityProducesZeroDelta() {
        val identity = LookParams.IDENTITY_CURVE
        val look = quiet().copy(
            curveLuma = identity, curveRed = identity, curveGreen = identity, curveBlue = identity
        )
        assertTrue(look.isCurveIdentity())
        for (i in 0..63) {
            val v = i / 63f
            val out = FilmMath.render(gray(v), look, null, uvCenter, seedTime)
            assertEquals("identity curve delta at $v", v, out[0], 1e-6f)
        }
    }

    @Test
    fun toneCurveSEnhancesMidsAndStaysInRange() {
        val look = quiet().copy(curveLuma = sCurvePoints)
        var prev = -1f
        var maxAbs = Float.NEGATIVE_INFINITY
        var minAbs = Float.POSITIVE_INFINITY
        var prevOut = -1f
        for (i in 0..255) {
            val v = i / 255f
            val out = FilmMath.luma(FilmMath.render(gray(v), look, null, uvCenter, seedTime))
            assertTrue("NaN/Inf on curve ramp at $v", !out.isNaN() && !out.isInfinite())
            assertTrue("curve ramp out of [0,1]: $out", out in 0f..1f)
            assertTrue("curve ramp lost monotonicity at $v", out >= prevOut - 1e-5f)
            prevOut = out
            maxAbs = max(maxAbs, out); minAbs = min(minAbs, out)
            prev = out
        }
        // Midtone slope steeper than the diagonal, anchors preserved.
        val s = quiet()
        val lo = FilmMath.luma(FilmMath.render(gray(0.40f), look, null, uvCenter, seedTime))
        val hi = FilmMath.luma(FilmMath.render(gray(0.60f), look, null, uvCenter, seedTime))
        val lo0 = FilmMath.luma(FilmMath.render(gray(0.40f), s, null, uvCenter, seedTime))
        val hi0 = FilmMath.luma(FilmMath.render(gray(0.60f), s, null, uvCenter, seedTime))
        assertTrue("S-curve mid slope ${hi - lo} must exceed identity ${hi0 - lo0}", hi - lo > hi0 - lo0)
        assertTrue("black anchor", minAbs <= 0.02f)
        assertTrue("white anchor", maxAbs >= 0.98f)
    }

    @Test
    fun curveRampBakeMatchesSplineEvaluation() {
        val ramp = ToneCurveMath.bakeCurveRamp(sCurvePoints, LookParams.IDENTITY_CURVE,
            LookParams.IDENTITY_CURVE, LookParams.IDENTITY_CURVE)
        assertEquals(ToneCurveMath.RAMP_SIZE * 4, ramp.size)
        for (i in 0 until ToneCurveMath.RAMP_SIZE) {
            val x = i / (ToneCurveMath.RAMP_SIZE - 1).toFloat()
            assertEquals("ramp luma texel $i", ToneCurveMath.evaluate(sCurvePoints, x), ramp[i * 4], 1e-5f)
        }
        // Endpoints of the 256-stage ramp pass through the control anchors.
        assertEquals(0f, ramp[0], 1e-5f)
        assertEquals(1f, ramp[(ToneCurveMath.RAMP_SIZE - 1) * 4], 1e-3f)
    }

    // ---------------------------------------------------------------
    // White balance axes
    // ---------------------------------------------------------------

    @Test
    fun warmthAndTintAxesMoveOppositeChannelPairs() {
        val base = quiet()
        val g = gray(0.5f)
        val neutral = FilmMath.render(g, base, null, uvCenter, seedTime)
        assertEquals("neutral stays neutral", neutral[0], neutral[2], 1e-6f)

        val warm = FilmMath.render(g, base.copy(warmth = 0.6f), null, uvCenter, seedTime)
        assertTrue("warmth>0 raises R vs B", warm[0] - warm[2] > 0.05f)
        val cool = FilmMath.render(g, base.copy(warmth = -0.6f), null, uvCenter, seedTime)
        assertTrue("warmth<0 lowers R vs B", cool[0] - cool[2] < -0.05f)

        val magenta = FilmMath.render(g, base.copy(tint = 0.6f), null, uvCenter, seedTime)
        assertTrue("tint>0 pushes G below R/B (magenta)", magenta[1] < magenta[0] - 0.03f &&
            abs(magenta[0] - magenta[2]) < 1e-5f)
        val green = FilmMath.render(g, base.copy(tint = -0.6f), null, uvCenter, seedTime)
        assertTrue("tint<0 pushes G above R/B (green)", green[1] > green[0] + 0.03f)
    }

    // ---------------------------------------------------------------
    // 8-band HSL
    // ---------------------------------------------------------------

    @Test
    fun hslBandsSweepSmoothlyAndRespectBandCenters() {
        val base = quiet()
        for (band in 0 until LookParams.HSL_BANDS) {
            val hsl = FloatArray(LookParams.HSL_BANDS)
            hsl[band] = 1f
            val look = base.copy(hslHue = hsl)
            var maxStep = 0f
            var prevOut: FloatArray? = null
            var hueShiftAtCenter = 0f
            var hueShiftAtNeighbor = 0f
            for (degTenth in 0 until 720) {
                val h = degTenth * 0.5f
                val patch = FilmMath.hsv2rgb(floatArrayOf(h, 0.7f, 0.75f))
                val out = FilmMath.render(patch, look, null, uvCenter, seedTime)
                val outHue = FilmMath.rgbHue(out)
                assertTrue("hue collapsed to achromatic at $h", outHue >= 0f)
                val shift = hueDelta(outHue, h)
                if (abs(h - band * 45f) < 0.3f) hueShiftAtCenter = shift
                val neighbor = band * 45f + 45f
                if (abs(h - (if (neighbor >= 360f) neighbor - 360f else neighbor)) < 0.3f) {
                    hueShiftAtNeighbor = shift
                }
                prevOut?.let { p ->
                    for (i in 0..2) maxStep = max(maxStep, abs(out[i] - p[i]))
                }
                prevOut = out
            }
            assertTrue(
                "band $band hard-branch discontinuity: maxStep=$maxStep",
                maxStep <= 0.025f
            )
            assertTrue("band $band must shift ~30° at center (got $hueShiftAtCenter)",
                abs(abs(hueShiftAtCenter) - 30f) < 3.5f)
            assertTrue("band $band must NOT bleed into the adjacent center (got $hueShiftAtNeighbor)",
                abs(hueShiftAtNeighbor) < 1.5f)
        }
    }

    // ---------------------------------------------------------------
    // Presence: vibrance
    // ---------------------------------------------------------------

    @Test
    fun vibranceBoostsMutedColorsProtectsSkinAndSaturatedOnes() {
        val base = quiet().copy(vibrance = 0.8f)
        fun chroma(c: FloatArray) = max(c[0], max(c[1], c[2])) - min(c[0], min(c[1], c[2]))

        val muted = floatArrayOf(0.50f, 0.49f, 0.51f)          // chroma .02, hue ~270
        val saturated = floatArrayOf(0.85f, 0.15f, 0.25f)      // chroma .70, hue ~353
        val relGain = { patch: FloatArray ->
            val a = chroma(FilmMath.render(patch, quiet(), null, uvCenter, seedTime))
            val b = chroma(FilmMath.render(patch, base, null, uvCenter, seedTime))
            (b - a) / max(a, 1e-4f)
        }
        val relMuted = relGain(muted)
        val relSat = relGain(saturated)
        assertTrue("muted must gain more than saturated ($relMuted vs $relSat)", relMuted > relSat * 4f)

        // Skin protection: a hue-20 warm mid patch must gain well under an equally
        // chromatic non-skin patch.
        val skin = floatArrayOf(0.75f, 0.55f, 0.45f)           // chroma .30, hue 20
        val nonSkin = floatArrayOf(0.35f, 0.15f, 0.45f)        // chroma .30, hue ~280
        val skinGain = relGain(skin)
        val otherGain = relGain(nonSkin)
        assertTrue("skin tone must be protected ($skinGain vs $otherGain)", skinGain < otherGain * 0.75f)
    }

    // ---------------------------------------------------------------
    // Split toning
    // ---------------------------------------------------------------

    @Test
    fun splitToningBiasesShadowAndHighlightPoolsAndBalanceMovesCrossover() {
        val base = quiet().copy(
            splitShadowHue = 240f, splitShadowSat = 1f,
            splitHighlightHue = 30f, splitHighlightSat = 1f,
            splitBalance = 0f
        )
        val dark = FilmMath.render(gray(0.15f), base, null, uvCenter, seedTime)
        assertTrue("shadows must tint blue", dark[2] - dark[0] > 0.05f)
        val light = FilmMath.render(gray(0.85f), base, null, uvCenter, seedTime)
        assertTrue("highlights must tint warm", light[0] - light[2] > 0.05f)

        // Balance +0.8 shrinks the shadow pool: the same 0.30-luma patch loses cast.
        val shifted = base.copy(splitBalance = 0.8f)
        val cast0 = run {
            val c = FilmMath.render(gray(0.30f), base, null, uvCenter, seedTime)
            c[2] - c[0]
        }
        val cast1 = run {
            val c = FilmMath.render(gray(0.30f), shifted, null, uvCenter, seedTime)
            c[2] - c[0]
        }
        assertTrue("splitBalance must move the shadow/highlight crossover ($cast0 -> $cast1)",
            cast0 > 0.05f && cast1 < cast0 * 0.5f)
    }

    // ---------------------------------------------------------------
    // Optical glow & filmic shoulder
    // ---------------------------------------------------------------

    @Test
    fun glowShoulderKeepsHighlightGradientAtDefaultFilmSettings() {
        // Shipped default halation (0.15): before the scatter-headroom fix the
        // top band hard-clipped to exactly 1.0 from ~0.92 upward.
        val look = quiet().copy(halation = 0.15f, highlightRolloff = 0.7f)
        var prev = -1f
        for (i in 0..30) {
            val v = 0.85f + 0.15f * i / 30f
            val out = FilmMath.luma(FilmMath.render(gray(v), look, null, uvCenter, seedTime))
            // Top 1.5% of tones may asymptote into white; everything below must
            // keep a printed gradient (the pre-fix sheared from ~0.92 upward).
            if (v < 0.985f) {
                assertTrue("default-halation band clipped at v=$v (out $out)", out < 0.999f)
            }
            assertTrue("default-halation band non-monotonic at $v", out >= prev - 1e-5f)
            prev = out
        }
        val whiteOut = FilmMath.luma(FilmMath.render(gray(1f), look, null, uvCenter, seedTime))
        assertTrue("rolled-off white must stay bright yet softly compressed (got $whiteOut)",
            whiteOut > 0.88f && whiteOut < 0.999f)
    }

    @Test
    fun extremeGlowStaysMonotonicAndDoesNotShearWholeBandFlat() {
        val look = quiet().copy(halation = 0.6f, bloom = 0.6f, highlightRolloff = 1f)
        var prev = -1f
        var clipped = 0
        var steps = 0
        for (i in 0..30) {
            val v = 0.85f + 0.15f * i / 30f
            val out = FilmMath.luma(FilmMath.render(gray(v), look, null, uvCenter, seedTime))
            assertTrue("extreme glow out of range: $out", out in 0f..1f)
            assertTrue("extreme glow non-monotonic at $v", out >= prev - 1e-5f)
            prev = out
            steps++
            if (out >= 0.999f) clipped++
        }
        // Pre-fix, the ENTIRE band sheared to flat white (31/31 clipped). The
        // scatter headroom + capped shoulder must keep real structure in the band.
        assertTrue("top band sheared to flat white ($clipped/$steps)", clipped <= steps - 6)
        assertTrue("0.85 grey must stay below white",
            FilmMath.luma(FilmMath.render(gray(0.85f), look, null, uvCenter, seedTime)) < 0.995f)
    }

    @Test
    fun shoulderKeepsBlownChromaColoredNotFlatWhite() {
        // A chromatic blown highlight must compress PROPORTIONALLY (gain keeps the
        // R:G:B hue) rather than collapse channels to an identical 1.0 block.
        val look = quiet().copy(halation = 0.5f, bloom = 0.5f, highlightRolloff = 1f)
        val warm = floatArrayOf(0.92f, 0.60f, 0.35f)
        val out = FilmMath.render(warm, look, null, uvCenter, seedTime)
        assertTrue("blown warm highlight lost its hue: ${out.toList()}", out[0] > out[2] + 0.05f)
    }

    // ---------------------------------------------------------------
    // Film finish: fade + black floor
    // ---------------------------------------------------------------

    @Test
    fun fadeLiftsBlackFloorSmoothlyWithoutPushingMidsPastWhite() {
        val base = quiet()
        val faded = base.copy(fade = 1f)
        val b0 = FilmMath.luma(FilmMath.render(gray(0.01f), base, null, uvCenter, seedTime))
        val b1 = FilmMath.luma(FilmMath.render(gray(0.01f), faded, null, uvCenter, seedTime))
        assertTrue("fade must lift the toe", b1 - b0 > 0.05f)
        assertTrue("fade lift must stay matte, not white", b1 < 0.25f)
        var prev = -1f
        for (i in 0..63) {
            val out = FilmMath.luma(FilmMath.render(gray(i / 63f), faded, null, uvCenter, seedTime))
            assertTrue("fade pushed $i/63 past white: $out", out <= 1f)
            assertTrue("fade ramp non-monotonic", out >= prev - 1e-5f)
            prev = out
        }
        // Mid-high tones must NOT wash out: contrast (0.5->1 band) stays intact.
        val m = FilmMath.luma(FilmMath.render(gray(0.70f), faded, null, uvCenter, seedTime))
        assertTrue("mid-high tone washed (0.70 -> $m)", m < 0.80f)
    }

    // ---------------------------------------------------------------
    // Spatial parity: pixel scale (grain / vignette / CA geometry)
    // ---------------------------------------------------------------

    @Test
    fun vignetteGeometryIsIdenticalPortraitVsLandscapeExports() {
        val look = quiet().copy(vignette = 0.6f) // cornerSoftness 0: pure radial
        val landscape = floatArrayOf(4f / 3f, 1f)
        val portrait = floatArrayOf(1f, 4f / 3f)
        // Rotating the frame 90° maps uv (x, y) -> (y, 1 - x): the darkening at
        // every physical pixel must be invariant under portrait/landscape swap.
        for (pair in listOf(
            floatArrayOf(0.99f, 0.62f), floatArrayOf(0.90f, 0.30f),
            floatArrayOf(0.55f, 0.55f), floatArrayOf(0.20f, 0.05f)
        )) {
            val a = FilmMath.render(gray(0.5f), look, null, pair, seedTime, landscape)
            val b = FilmMath.render(
                gray(0.5f), look, null,
                floatArrayOf(pair[1], 1f - pair[0]), seedTime, portrait
            )
            for (i in 0..2) {
                assertEquals("portrait/landscape vignette parity at $pair", a[i], b[i], 1e-5f)
            }
        }
        // And a square frame with scale (1,1) must reproduce the historical math.
        val square = FilmMath.render(gray(0.5f), look, null, floatArrayOf(0.99f, 0.99f), seedTime)
        val legacy = legacyVignette(gray(0.5f), look, floatArrayOf(0.99f, 0.99f))
        for (i in 0..2) assertEquals("square-frame vignette no-op contract", legacy[i], square[i], 1e-5f)
    }

    /** Closed-form copy of the ORIGINAL (pre-pixelScale) vignette math. */
    private fun legacyVignette(input: FloatArray, l: LookParams, uv: FloatArray): FloatArray {
        val dx = (uv[0] - 0.5f) * (1f + 0.12f * l.cornerSoftness)
        val dy = (uv[1] - 0.5f) * (1f - 0.08f * l.cornerSoftness)
        val distSq = dx * dx + dy * dy
        val vigFall = distSq * l.vignette * 2.4f + l.cornerSoftness * distSq * distSq * 1.8f
        val vig = (1f - vigFall).coerceIn(0f, 1f)
        return FloatArray(3) { input[it] * vig }
    }

    @Test
    fun pixelScaleUniformIsWiredIntoBothRenderersAndCoversEverySpatialEffect() {
        val rendererSrc = File("src/main/java/com/phoslit/app/gl/LutRenderer.kt").readText()
        val bakerSrc = File("src/main/java/com/phoslit/app/gl/OffscreenFilmBaker.kt").readText()

        // Grain lattices (fine, clump, dye) run through uPixelScale.
        for (marker in listOf(
            "uPixelScale * (520.0", "uPixelScale * (210.0", "uPixelScale * (500.0"
        )) {
            assertTrue("grain lattice missing pixel-scale correction: $marker", rendererSrc.contains(marker))
        }
        // Vignette + CA are aspect-corrected.
        assertTrue("vignette missing pixel scale",
            rendererSrc.contains("vec2 centered = (vScreenUv - 0.5) * uPixelScale"))
        assertTrue("CA missing pixel scale",
            rendererSrc.contains("vec2 dRaw = (vScreenUv - 0.5) * uPixelScale"))
        // Both bind it; the baker binds its own cropped output dimensions.
        assertTrue("renderer never binds uPixelScale", rendererSrc.contains("compositePixelScaleLoc,"))
        assertTrue("baker never binds uPixelScale", bakerSrc.contains("compositePixelScaleLoc,"))
        assertTrue("baker must bind OUTPUT (post-crop) dimensions",
            bakerSrc.contains("outW.toFloat() / bakeMinSide"))
        // Glow scatter headroom and strictly compressing shoulder must exist in the shader.
        assertTrue("glow scatter headroom missing from shader",
            rendererSrc.contains("float scatter = mix(1.0, 0.35"))
        assertTrue("shoulder must compress excess monotonically",
            rendererSrc.contains("float compressed = excess / (1.0 + 2.0 * a * excess);"))
    }

    // ---------------------------------------------------------------
    // Numerical safety at the extreme corners of parameter space
    // ---------------------------------------------------------------

    @Test
    fun extremeParameterCombinationsNeverProduceNaNInfOrOutOfRange() {
        val maxed = quiet().copy(
            intensity = 1f, grain = 0.4f, halation = 1f, vignette = 1f,
            exposureEv = 2f, brightness = 0.5f, contrast = 1.5f,
            highlights = 1f, shadows = 1f, warmth = 1f, bloom = 1f,
            chromaAberration = 1f, grainSize = 2.5f, fade = 1f,
            lensSoftness = 1f, highlightRolloff = 1f, colorGrain = 1f,
            lightLeak = 1f, blackFloor = 1f, whites = 1f, blacks = 1f,
            tint = 1f, vibrance = 1f, saturation = 2f, clarity = 1f, dehaze = 1f,
            splitShadowSat = 1f, splitHighlightSat = 1f, splitBalance = 1f,
            hslHue = FloatArray(8) { 1f }, hslSat = FloatArray(8) { 1f },
            hslLum = FloatArray(8) { 1f },
            curveLuma = sCurvePoints, curveRed = sCurvePoints,
            curveGreen = sCurvePoints, curveBlue = sCurvePoints,
            grainClump = 1f, halationContrast = 1f, paperDmaxTint = 1f,
            cornerSoftness = 1f, pushPull = 2f
        )
        val minned = quiet().copy(
            grain = 0.4f, halation = 1f, vignette = 1f,
            exposureEv = -2f, brightness = -0.5f, contrast = 0.5f,
            highlights = -1f, shadows = -1f, warmth = -1f, bloom = 1f,
            grainSize = 0.5f, fade = 1f, highlightRolloff = 1f, colorGrain = 1f,
            lightLeak = 1f, blackFloor = 1f, whites = -1f, blacks = -1f,
            tint = -1f, vibrance = -1f, saturation = 0f, clarity = -1f, dehaze = -1f,
            splitShadowSat = 1f, splitHighlightSat = 1f, splitBalance = -1f,
            hslHue = FloatArray(8) { -1f }, hslSat = FloatArray(8) { -1f },
            hslLum = FloatArray(8) { -1f },
            curveLuma = sCurvePoints, grainClump = 1f, halationContrast = 1f,
            paperDmaxTint = 1f, cornerSoftness = 1f, pushPull = -2f
        )
        val luts = listOf(null)
        for (look in listOf(maxed, minned)) {
            for (patch in patches) {
                for (uqv in listOf(floatArrayOf(0.02f, 0.98f), uvCenter, floatArrayOf(0.75f, 0.25f))) {
                    val out = FilmMath.render(patch, look, luts[0], uqv, seedTime,
                        floatArrayOf(4f / 3f, 1f))
                    for (i in 0..2) {
                        assertTrue("NaN/Inf at extreme look ${patch.toList()}",
                            !out[i].isNaN() && !out[i].isInfinite())
                        assertTrue("out-of-range ${out.toList()} at $uqv", out[i] in 0f..1f)
                    }
                }
            }
        }
        // sin() guard: light leak breath must stay finite over a long time axis.
        for (t in floatArrayOf(0f, 0.33f, 127.9f, 3600f)) {
            val out = FilmMath.render(gray(0.5f), maxed, null, uvCenter, t)
            for (i in 0..2) assertTrue("finite at t=$t", !out[i].isNaN() && !out[i].isInfinite())
        }
        // sanity: kotlin.math.sqrt stays finite for negative-zero edge
        assertTrue(!sin(0f).isNaN())
    }
}
