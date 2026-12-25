package com.phoslit.app

import com.phoslit.app.core.LookParams
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/**
 * Closes the directional-proof gaps left by the per-knob "moves something"
 * sweeps: these tests assert the exact chroma/mask DIRECTION of warmth, tint
 * and splitBalance, plus a multi-UV extreme-stack boundary seal and the
 * typed-pill NaN/Infinity parse gate. Uses the FilmMath CPU oracle.
 */
class MathDirectionalGapTest {

    private val quiet = LookParams(grain = 0f, halation = 0f, vignette = 0f)
    private val uvCenter = floatArrayOf(0.5f, 0.5f)
    private val uvCorner = floatArrayOf(0.02f, 0.98f)
    private val uvEdge = floatArrayOf(0.85f, 0.30f)
    private val time = 7.3f

    private fun gray(v: Float) = floatArrayOf(v, v, v)

    private fun render(px: FloatArray, look: LookParams, uv: FloatArray = uvCenter): FloatArray =
        FilmMath.render(px, look, null, uv, time)

    private fun chromaDelta(before: FloatArray, after: FloatArray): Float =
        abs(after[0] - after[2]) - abs(before[0] - before[2])

    // -------------------------------------------------------------- warmth

    @Test
    fun warmthMovesRedAgainstBlue() {
        val base = render(gray(0.5f), quiet)
        val warm = render(gray(0.5f), quiet.copy(warmth = 1f))
        val cool = render(gray(0.5f), quiet.copy(warmth = -1f))
        val warmRB = warm[0] - warm[2]
        val baseRB = base[0] - base[2]
        val coolRB = cool[0] - cool[2]
        assertTrue("warmth +1 must raise R-B (got $warmRB vs $baseRB)", warmRB > baseRB + 0.05f)
        assertTrue("warmth -1 must lower R-B (got $coolRB vs $baseRB)", coolRB < baseRB - 0.05f)
        // Symmetry: equal pushes produce mirrored shifts.
        assertTrue("warmth response must be symmetric",
            abs((warmRB - baseRB) - (baseRB - coolRB)) < 0.02f)
    }

    // -------------------------------------------------------------- tint

    @Test
    fun tintMovesGreenAgainstMagenta() {
        fun gm(c: FloatArray) = c[1] - (c[0] + c[2]) / 2f
        val base = gm(render(gray(0.5f), quiet))
        val plus = gm(render(gray(0.5f), quiet.copy(tint = 1f)))
        val minus = gm(render(gray(0.5f), quiet.copy(tint = -1f)))
        assertTrue("tint +1 must pull G down vs R+B (got $plus vs $base)", plus < base - 0.02f)
        assertTrue("tint -1 must lift G vs R+B (got $minus vs $base)", minus > base + 0.02f)
    }

    // ------------------------------------------------------ splitBalance

    @Test
    fun splitBalanceSteersTintTerritory() {
        // The crossover slides with balance: negative bleeds both tints down
        // into the mids, positive confines them to the extremes (mid stays raw).
        val mid = gray(0.5f)
        val off = render(mid, quiet)

        val shadowOnly = quiet.copy(splitShadowSat = 1f, splitShadowHue = 220f)
        val shWash = { bal: Float ->
            val c = render(mid, shadowOnly.copy(splitBalance = bal))
            abs(c[1] - off[1]) + abs(c[2] - off[2])
        }
        val sMinus = shWash(-1f); val sZero = shWash(0f); val sPlus = shWash(1f)
        assertTrue("balance -1 must bleed shadow tint into mids ($sMinus vs $sZero)",
            sMinus > sZero + 0.01f)
        assertTrue("balance +1 must confine shadow tint to true shadows ($sZero vs $sPlus)",
            sZero > sPlus + 0.01f)

        val hiOnly = quiet.copy(splitHighlightSat = 1f, splitHighlightHue = 40f)
        val hiWash = { bal: Float ->
            val c = render(mid, hiOnly.copy(splitBalance = bal))
            abs(c[0] - off[0])
        }
        // Highlight mask = smooth(0.40+0.2*bal, 0.75+0.2*bal, luma): at mid
        // grey, negative balance slides the band down (full tint), positive
        // slides it up (no tint).
        assertTrue("highlight tint must follow the same balance gradient",
            hiWash(-1f) > hiWash(1f) + 0.01f)
    }

    // ------------------------------------------ multi-UV boundary seal

    @Test
    fun extremeStacksStayInBandAcrossAllSamplePoints() {
        val allMax = quiet.copy(
            exposureEv = 2f, brightness = 0.5f, contrast = 2f, highlights = 1f,
            shadows = 1f, whites = 1f, blacks = 1f, warmth = 1f, tint = 1f,
            vibrance = 1f, saturation = 2f, clarity = 1f, dehaze = 1f,
            splitShadowSat = 1f, splitHighlightSat = 1f, splitBalance = 1f,
            bloom = 1f, halation = 1f, halationContrast = 1f,
            chromaAberration = 1f, grain = 1f, grainSize = 3f, grainClump = 1f,
            colorGrain = 1f, fade = 1f, vignette = 1f, cornerSoftness = 1f,
            lensSoftness = 1f, highlightRolloff = 1f, lightLeak = 1f,
            blackFloor = 1f, paperDmaxTint = 1f, pushPull = 2f,
            hslHue = FloatArray(8, { 1f }), hslSat = FloatArray(8, { 1f }),
            hslLum = FloatArray(8, { 1f })
        )
        val allMin = allMax.copy(
            exposureEv = -2f, brightness = -0.5f, contrast = 0.5f,
            highlights = -1f, shadows = -1f, whites = -1f, blacks = -1f,
            warmth = -1f, tint = -1f, vibrance = -1f, saturation = 0f,
            clarity = -1f, dehaze = -1f, splitBalance = -1f, grainSize = 0.5f,
            pushPull = -2f,
            hslHue = FloatArray(8, { -1f }), hslSat = FloatArray(8, { -1f }),
            hslLum = FloatArray(8, { -1f })
        )
        val mixed = quiet.copy(
            exposureEv = 1f, contrast = 1.8f, warmth = -1f, tint = 1f,
            highlights = -1f, shadows = 1f, bloom = 1f, halation = 1f,
            grain = 1f, colorGrain = 1f, fade = 1f, vignette = 1f,
            blackFloor = 1f, pushPull = -2f, lightLeak = 1f
        )
        for ((label, look) in listOf("allMax" to allMax, "allMin" to allMin, "mixed" to mixed)) {
            for (patch in listOf(gray(0f), gray(0.5f), gray(1f),
                    floatArrayOf(0.9f, 0.1f, 0.2f), floatArrayOf(0.1f, 0.8f, 0.4f))) {
                for (uv in listOf(uvCenter, uvCorner, uvEdge)) {
                    val out = render(patch, look, uv)
                    for ((i, v) in out.withIndex()) {
                        assertTrue("$label NaN/Inf at ch$i", !v.isNaN() && !v.isInfinite())
                        assertTrue("$label out of [0,1]: $v", v >= -1e-3f && v <= 1f + 1e-3f)
                    }
                }
            }
        }
    }

    // ------------------------------------------------------ pill parse seal

    @Test
    fun typedPillParseGateRejectsNonFiniteText() {
        val mainSrc = File("../app/src/main/java/com/phoslit/app/MainActivity.kt")
            .readText().replace("\r\n", "\n")
        assertTrue("pill parse must funnel through toFloatOrNull",
            mainSrc.contains("toFloatOrNull()"))
        assertTrue("parsed pill value must be isFinite()-sealed before it can " +
            "reach LookParams (NaN/Infinity text guard)",
            Regex("""typed != null && typed\.isFinite\(\)""").containsMatchIn(mainSrc))
        // core.clamped()/nanOr seal survives at the JSON layer too.
        val qa = File("../app/src/test/java/com/phoslit/app/PhosLitQaSuiteTest.kt")
            .readText().replace("\r\n", "\n")
        assertTrue("archive NaN neutralization gate must still exist",
            qa.contains("nonFiniteArchiveValuesNeutralize"))
    }
}
