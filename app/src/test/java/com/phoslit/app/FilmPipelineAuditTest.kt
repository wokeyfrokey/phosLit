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
import kotlin.math.abs
import kotlin.math.sqrt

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
            closest >= 0.012f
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

    @Test
    fun splitWipeIsViewfinderOnly() {
        val rendererSrc = File("src/main/java/com/phoslit/app/gl/LutRenderer.kt").readText()
        val bakerSrc = File("src/main/java/com/phoslit/app/gl/OffscreenFilmBaker.kt").readText()
        // The split-wipe uniform must exist on both GL paths (drift-trap gate
        // already forces the lookup) but ONLY the renderer may feed it a
        // user-driven value; the baker hardcodes the disabled sentinel.
        assertTrue(
            "renderer must push the draggable divider value into uCompareSplitX",
            rendererSrc.contains("glUniform1f(compositeCompareSplitLoc, compareSplitX)")
        )
        assertTrue(
            "baker must NEVER enable the split wipe for exports (drift trap #3)",
            bakerSrc.contains("glUniform1f(compositeCompareSplitLoc, -1f)")
        )
        val bakerSplitSets = Regex("glUniform1f\\(compositeCompareSplitLoc,\\s*([^)]+)\\)")
            .findAll(bakerSrc)
            .map { it.groupValues[1].trim() }
            .toList()
        assertTrue(
            "baker must not wire any variable into uCompareSplitX",
            bakerSplitSets.isNotEmpty() && bakerSplitSets.all { it == "-1f" }
        )
        // Live-page contract: negative sentinel disables the wipe in the shader.
        assertTrue(
            "shader must gate the wipe on the negative sentinel",
            rendererSrc.contains("uCompareSplitX >= 0.0")
        )
    }

    // ---- Full grading suite audits -------------------------------------------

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

    // ---- Advanced analog physics audits ---------------------------------------

    @Test
    fun advancedPhysicsDefaultsStayExactPassthrough() {
        val quiet = neutralQuiet().copy(
            grainClump = 0f, halationContrast = 0f, paperDmaxTint = 0f,
            cornerSoftness = 0f, pushPull = 0f
        )
        for (i in 0..10) {
            val v = i / 10f
            val out = FilmMath.render(gray(v), quiet, null, uvCenter, seedTime)
            assertEquals("analog-physics defaults changed the image at $v", v, FilmMath.luma(out), 1e-4f)
        }
    }

    @Test
    fun pushPullCouplesExposureGrainAndToeDrift() {
        val base = neutralQuiet()
        val pushed = base.copy(pushPull = 2f, grain = 0.3f)
        val pulled = base.copy(pushPull = -2f)

        val mid0 = FilmMath.luma(FilmMath.render(gray(0.5f), base, null, uvCenter, seedTime))
        val midP = FilmMath.luma(FilmMath.render(gray(0.5f), pushed, null, uvCenter, seedTime))
        val midL = FilmMath.luma(FilmMath.render(gray(0.5f), pulled, null, uvCenter, seedTime))
        assertTrue("push must speed up the film ($midP vs $mid0)", midP > mid0 + 0.05f)
        assertTrue("pull must slow the film down ($midL vs $mid0)", midL < mid0 - 0.05f)

        // Pushed shadow toe drifts olive-cool: green above red in deep shadows.
        val shadow = FilmMath.render(gray(0.05f), pushed, null, uvCenter, seedTime)
        assertTrue(
            "pushed toe must go olive (r=${shadow[0]} g=${shadow[1]})",
            shadow[1] > shadow[0] + 0.01f
        )

        // Push coarsens the emulsion: effGrainSize grows, so the grain's spatial cell
        // grid gets bigger. Measured as grain-driven value changes along a fine
        // horizontal scan — chunkier cells flip LESS often per unit distance.
        fun grainTransitions(look: LookParams): Int {
            val plain = look.copy(grain = 0f)
            var transitions = 0
            for (iy in 0..7) {
                var prev = 0f
                for (ix in 0 until 64) {
                    val uv = floatArrayOf(0.05f + ix * 0.00031f, iy / 8f + 0.03f)
                    val d = FilmMath.luma(FilmMath.render(gray(0.5f), look, null, uv, seedTime)) -
                        FilmMath.luma(FilmMath.render(gray(0.5f), plain, null, uv, seedTime))
                    if (ix > 0 && abs(d - prev) > 1e-6f) transitions++
                    prev = d
                }
            }
            return transitions
        }
        val fineTransitions = grainTransitions(base.copy(grain = 0.3f))
        val pushedTransitions = grainTransitions(pushed)
        assertTrue(
            "pushed grain cells must be coarser ($pushedTransitions vs $fineTransitions)",
            pushedTransitions < fineTransitions * 0.85f
        )
    }

    @Test
    fun paperDmaxFloorIsChannelSkewedAndToeOnly() {
        val base = neutralQuiet()
        val dmax = base.copy(paperDmaxTint = 1f)
        val black = FilmMath.render(gray(0f), dmax, null, uvCenter, seedTime)
        assertTrue("Dmax floor must be channel-skewed cool (b>g>r)", black[2] > black[1] && black[1] > black[0])
        assertTrue("Dmax floor must lift the toe", FilmMath.luma(black) > 0.02f)
        val mid = FilmMath.render(gray(0.5f), dmax, null, uvCenter, seedTime)
        val mid0 = FilmMath.render(gray(0.5f), base, null, uvCenter, seedTime)
        assertEquals("Dmax must not touch anything above 0.35 luma", 0f, FilmMath.rampDistance(mid, mid0), 1e-4f)
    }

    @Test
    fun contrastGatedHalationSuppressesFlatSkies() {
        val sky = gray(0.9f)
        val ungated = neutralQuiet().copy(halation = 0.5f)
        val gated = ungated.copy(halationContrast = 1f)
        val flat0 = FilmMath.render(sky, ungated, null, uvCenter, seedTime)
        val flat1 = FilmMath.render(sky, gated, null, uvCenter, seedTime)
        // Flat field has no local highlight edge: the tight core gate closes, so the
        // overall glow add must shrink (wide crimson ring alone is weaker than core+wide).
        assertTrue(
            "gated halation must not blanket a flat sky ($flat1 vs $flat0)",
            FilmMath.luma(flat1) < FilmMath.luma(flat0) - 0.01f
        )
        // At halationContrast = 0 the classic path must be untouched.
        val off = ungated.copy(halationContrast = 0f)
        assertEquals(
            "halationContrast=0 must render exactly the old single-tap path",
            0f, FilmMath.rampDistance(FilmMath.render(sky, off, null, uvCenter, seedTime), flat0), 0f
        )
    }

    @Test
    fun clumpedGrainWeightsShadowDensity() {
        val grainy = neutralQuiet().copy(grain = 0.4f)
        val clumped = grainy.copy(grainClump = 1f)
        fun devFromSmooth(look: LookParams, v: Float): Float {
            // Deviation from the clump-off render measured per identical uv cell.
            var acc = 0f
            var n = 0
            for (ix in 0..5) for (iy in 0..5) {
                val uv = floatArrayOf(ix / 5f, iy / 5f)
                acc += abs(
                    FilmMath.luma(FilmMath.render(gray(v), clumped, null, uv, seedTime)) -
                        FilmMath.luma(FilmMath.render(gray(v), grainy, null, uv, seedTime))
                )
                n++
            }
            return acc / n
        }
        val shadowDev = devFromSmooth(clumped, 0.2f)
        val highlightDev = devFromSmooth(clumped, 0.85f)
        assertTrue(
            "clumping must concentrate in shadows (sh=$shadowDev hi=$highlightDev)",
            shadowDev > highlightDev * 2f
        )
    }
}
