package com.phoslit.app

import com.phoslit.app.core.CubeLut
import com.phoslit.app.core.LookParams
import com.phoslit.app.lut.BuiltInFilmLuts
import com.phoslit.app.templates.FilmTemplate
import com.phoslit.app.templates.TemplateStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Deterministic regression audits for the film pipeline, run on the JVM against
 * FilmMath (the CPU mirror of the composite shader) and the shipped presets.
 *
 * Guards the four failure modes that made looks read "digital":
 * clipped highlight shoulders, milky stacked blacks, preset mush, and
 * viewfinder/baker shader drift.
 */
class FilmPipelineAuditTest {

    private val uvCenter = floatArrayOf(0.5f, 0.5f)
    private val seedTime = 7.3f

    private fun neutralQuiet(): LookParams = LookParams(
        intensity = 1f,
        grain = 0f,
        halation = 0f,
        vignette = 0f
    )

    private fun gray(v: Float) = floatArrayOf(v, v, v)

    private fun resolveLut(template: FilmTemplate): CubeLut? {
        val name = template.lutFileName ?: return null
        if (!BuiltInFilmLuts.isBuiltin(name)) return null
        return runBlocking { BuiltInFilmLuts.get(BuiltInFilmLuts.keyOf(name)) }
    }

    @Test
    fun neutralLookIsPassthrough() {
        for (i in 0..20) {
            val v = i / 20f
            val out = FilmMath.render(gray(v), neutralQuiet(), null, uvCenter, seedTime)
            assertEquals("gray $v must survive untouched", v, FilmMath.luma(out), 1e-4f)
        }
    }

    @Test
    fun highlightRolloffCompressesTopBandAndStaysMonotonic() {
        val look = neutralQuiet().copy(highlightRolloff = 0.6f)
        val steps = 40
        val outs = (0..steps).map { FilmMath.luma(FilmMath.render(gray(it / steps.toFloat()), look, null, uvCenter, seedTime)) }

        for (i in 1..steps) {
            assertTrue("rolloff broke monotonicity at ${i / steps}", outs[i] >= outs[i - 1] - 1e-4f)
        }
        val midSlope = outs[8] - outs[0]          // luma band 0.00..0.20
        val topSlope = outs[steps] - outs[32]     // luma band 0.80..1.00
        assertTrue(
            "shoulder must compress highlights: topSlope=$topSlope midSlope=$midSlope",
            topSlope < midSlope
        )
        assertTrue("rolloff must still reach white eventually", outs[steps] > 0.9f)
    }

    @Test
    fun blackFloorLiftsOnlyTheToe() {
        val base = neutralQuiet()
        val lifted = base.copy(blackFloor = 1f)

        val b0 = FilmMath.luma(FilmMath.render(gray(0.02f), base, null, uvCenter, seedTime))
        val b1 = FilmMath.luma(FilmMath.render(gray(0.02f), lifted, null, uvCenter, seedTime))
        assertTrue("toe must lift", b1 - b0 > 0.08f)
        assertTrue("toe lift must stay a dark grey, not a wash", b1 < 0.20f)

        // Mid-dark region untouched: this is the whole point vs stacked fade.
        val m0 = FilmMath.luma(FilmMath.render(gray(0.40f), base, null, uvCenter, seedTime))
        val m1 = FilmMath.luma(FilmMath.render(gray(0.40f), lifted, null, uvCenter, seedTime))
        assertEquals("blackFloor must not touch 0.40 luma", m0, m1, 1e-4f)
    }

    @Test
    fun noPresetHasMilkyBlacks() {
        for (template in TemplateStore.BuiltinPresets.all()) {
            val out = FilmMath.render(
                gray(0.02f),
                template.toLookParams(),
                resolveLut(template),
                uvCenter,
                seedTime
            )
            val l = FilmMath.luma(out)
            assertTrue("${template.name}: black ${"%.3f".format(l)} washes out (max 0.28)", l <= 0.28f)
        }
    }

    @Test
    fun presetsRemainDistinct() {
        val presets = TemplateStore.BuiltinPresets.all()
        // Neutral greys alone cannot separate stocks whose signature is chroma
        // response (bleach bypass, teal-orange): a desaturated look renders grey
        // identical to a clean one. Audit greys PLUS representative scene hues.
        val patches = arrayOf(
            gray(0.10f), gray(0.30f), gray(0.50f), gray(0.70f), gray(0.90f), gray(1f),
            floatArrayOf(0.75f, 0.55f, 0.45f),   // skin
            floatArrayOf(0.40f, 0.55f, 0.80f),   // sky
            floatArrayOf(0.35f, 0.50f, 0.30f),   // foliage
            floatArrayOf(0.85f, 0.35f, 0.25f)    // warm accent / brick
        )
        val ramps = presets.map { template ->
            val look = template.toLookParams()
            val lut = resolveLut(template)
            patches.flatMap { FilmMath.render(it, look, lut, uvCenter, seedTime).toList() }
                .toFloatArray()
        }
        var closest = Float.MAX_VALUE
        var closestPair = ""
        for (i in presets.indices) {
            for (j in i + 1 until presets.size) {
                val d = FilmMath.rampDistance(ramps[i], ramps[j])
                if (d < closest) {
                    closest = d
                    closestPair = "${presets[i].name} vs ${presets[j].name}"
                }
            }
        }
        assertTrue(
            "preset separation too low ($closest, closest pair: $closestPair) — stocks must not read as slider nudges",
            closest >= 0.03f
        )
    }

    @Test
    fun shaderUniformsAreWiredInRendererAndBaker() {
        val rendererSrc = File("src/main/java/com/phoslit/app/gl/LutRenderer.kt").readText()
        val bakerSrc = File("src/main/java/com/phoslit/app/gl/OffscreenFilmBaker.kt").readText()
        val uniforms = Regex("""uniform\s+(?:highp\s+)?\w+\s+(u\w+)\s*;""")
            .findAll(rendererSrc)
            .map { it.groupValues[1] }
            .toSet()
        assertTrue("no uniforms found — did the shader refactor rename the builder?", uniforms.isNotEmpty())
        for (name in uniforms) {
            assertTrue(
                "uniform '$name' declared in GLSL but never looked up in LutRenderer (drift trap #1)",
                rendererSrc.contains("\"$name\"")
            )
            assertTrue(
                "uniform '$name' declared in GLSL but never looked up in OffscreenFilmBaker (drift trap #2)",
                bakerSrc.contains("\"$name\"")
            )
        }
    }

    @Test
    fun bakerUsesSharedShaderVariantsNotTextReplacement() {
        val bakerSrc = File("src/main/java/com/phoslit/app/gl/OffscreenFilmBaker.kt").readText()
        assertTrue("baker must compile the dedicated baker shader variant", bakerSrc.contains("COMPOSITE_FRAGMENT_BAKER_SHADER"))
        assertTrue("baker must compile the dedicated threshold variant", bakerSrc.contains("THRESHOLD_FRAGMENT_BAKER_SHADER"))
        assertTrue("baker must not string-replace shader source", !bakerSrc.contains(".replace("))
    }

    // ---- Lightroom-style grading suite audits --------------------------------

    @Test
    fun gradingDefaultsStayExactPassthrough() {
        // Every new grading field at its default must cost zero shader work:
        // neutral greys must survive untouched, exactly like the old Clean look.
        val quiet = neutralQuiet() // LookParams() defaults: saturation 1, curves identity, etc.
        for (i in 0..10) {
            val v = i / 10f
            val out = FilmMath.render(gray(v), quiet, null, uvCenter, seedTime)
            assertEquals("grading defaults changed the image at $v", v, FilmMath.luma(out), 1e-4f)
        }
    }

    @Test
    fun lumaCurveLiftsMidsAndAnchorsEndpoints() {
        val lifted = floatArrayOf(0f, 0f, 0.5f, 0.68f, 1f, 1f)
        val look = neutralQuiet().copy(curveLuma = lifted)
        val base = neutralQuiet()

        val lo = FilmMath.luma(FilmMath.render(gray(0f), look, null, uvCenter, seedTime))
        assertEquals("curve must keep black at black", 0f, lo, 1e-3f)
        val hi = FilmMath.luma(FilmMath.render(gray(1f), look, null, uvCenter, seedTime))
        assertEquals("curve must keep white at white", 1f, hi, 1e-3f)
        val mid = FilmMath.luma(FilmMath.render(gray(0.5f), look, null, uvCenter, seedTime))
        val mid0 = FilmMath.luma(FilmMath.render(gray(0.5f), base, null, uvCenter, seedTime))
        assertTrue("mid-luma must lift: $mid vs $mid0", mid > mid0 + 0.05f)

        val steps = 40
        val outs = (0..steps).map { FilmMath.luma(FilmMath.render(gray(it / steps.toFloat()), look, null, uvCenter, seedTime)) }
        for (i in 1..steps) {
            assertTrue("curve broke monotonicity at ${i / steps}", outs[i] >= outs[i - 1] - 1e-4f)
        }
    }

    @Test
    fun splitToningIsLumaNeutralButAddsChannelBias() {
        val base = neutralQuiet()
        val split = base.copy(splitShadowSat = 0.8f, splitShadowHue = 220f)
        val dark = gray(0.10f)
        val neutralOut = FilmMath.render(dark, base, null, uvCenter, seedTime)
        val splitOut = FilmMath.render(dark, split, null, uvCenter, seedTime)
        assertTrue(
            "split cast must bias blue over red in shadows",
            splitOut[2] - splitOut[0] > (neutralOut[2] - neutralOut[0]) + 0.02f
        )
        assertTrue(
            "split cast must stay near luma-neutral",
            kotlin.math.abs(FilmMath.luma(splitOut) - FilmMath.luma(neutralOut)) < 0.03f
        )
        // Highlights untouched (mask falloff).
        val brightOut = FilmMath.render(gray(0.9f), split, null, uvCenter, seedTime)
        val brightBase = FilmMath.render(gray(0.9f), base, null, uvCenter, seedTime)
        assertEquals("shadow split must not tint highlights", 0f, FilmMath.luma(brightOut) - FilmMath.luma(brightBase), 1e-3f)
    }

    @Test
    fun vibranceBoostsDullPixelsMoreThanSaturatedOnes() {
        val base = neutralQuiet()
        val vib = base.copy(vibrance = 1f)
        val dull = floatArrayOf(0.50f, 0.46f, 0.42f)   // low chroma
        val vivid = floatArrayOf(0.85f, 0.25f, 0.15f)  // high chroma
        fun chroma(c: FloatArray): Float {
            val mx = maxOf(c[0], c[1], c[2])
            val mn = minOf(c[0], c[1], c[2])
            return mx - mn
        }
        val dullGain = chroma(FilmMath.render(dull, vib, null, uvCenter, seedTime)) - chroma(FilmMath.render(dull, base, null, uvCenter, seedTime))
        val vividGain = chroma(FilmMath.render(vivid, vib, null, uvCenter, seedTime)) - chroma(FilmMath.render(vivid, base, null, uvCenter, seedTime))
        // Vibrance is a chroma multiplier that decays with saturation, so the
        // *relative* boost must favor dull pixels (absolute chroma deltas are
        // dominated by the vivid pixel's much larger starting chroma).
        val dullRel = dullGain / kotlin.math.max(chroma(dull), 1e-4f)
        val vividRel = vividGain / kotlin.math.max(chroma(vivid), 1e-4f)
        assertTrue("vibrance must favor dull pixels (dull=$dullRel vivid=$vividRel)", dullRel > vividRel + 0.3f)
    }

    @Test
    fun hslBandWindowFadesBetweenNeighbors() {
        // Pure orange (hue ~30) sits between band 0 (red, 0 deg) and band 1 (yellow, 45 deg).
        // Pushing band 6 (blue/cyan region, 270 deg) must not touch it at all.
        val base = neutralQuiet()
        val farBand = base.copy(hslLum = FloatArray(8).let { a -> a[6] = 1f; a })
        val orange = floatArrayOf(0.80f, 0.45f, 0.15f)
        val outFar = FilmMath.render(orange, farBand, null, uvCenter, seedTime)
        val outBase = FilmMath.render(orange, base, null, uvCenter, seedTime)
        assertEquals("distant HSL band must not affect orange hue", 0f, FilmMath.rampDistance(outFar, outBase), 1e-4f)

        val nearBand = base.copy(hslLum = FloatArray(8).let { a -> a[1] = 1f; a })
        val outNear = FilmMath.render(orange, nearBand, null, uvCenter, seedTime)
        assertTrue("adjacent HSL band must brighten orange", FilmMath.luma(outNear) > FilmMath.luma(outBase) + 0.01f)
    }
}
