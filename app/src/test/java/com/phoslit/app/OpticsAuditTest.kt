package com.phoslit.app

import com.phoslit.app.core.LookParams
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * First-pass end-to-end optics audit. Every parameter that renders in the
 * OPTICS tab (and every other scalar in [LookParams]) must keep all six links
 * of its chain alive: UI listener -> draft state -> funnel/render trigger ->
 * GLSL declaration -> uniform lookup+bind in BOTH passes -> persistence in
 * store, archive and sidecar. The CPU mirrors for the three spatial effects
 * (chromatic aberration, lens softness, clarity) plus the FilmMath delta
 * matrix prove each formula is *visible* on an 8-bit frame, not just wired.
 */
class OpticsAuditTest {

    private fun src(path: String): String = File(path).readText().replace("\r\n", "\n")
    private fun root(path: String): String = File("../$path").readText().replace("\r\n", "\n")

    private val mainSrc = root("app/src/main/java/com/phoslit/app/MainActivity.kt")
    private val rendererSrc = root("app/src/main/java/com/phoslit/app/gl/LutRenderer.kt")
    private val bakerSrc = root("app/src/main/java/com/phoslit/app/gl/OffscreenFilmBaker.kt")
    private val storeSrc = root("app/src/main/java/com/phoslit/app/templates/TemplateStore.kt")
    private val archiveSrc = root("app/src/main/java/com/phoslit/app/templates/PresetArchive.kt")
    private val encoderSrc = root("app/src/main/java/com/phoslit/app/camera/AndroidRawEncoder.kt")
    private val glViewSrc = root("app/src/main/java/com/phoslit/app/gl/GlesViewfinder.kt")

    /** field -> composite-shader uniform (drift on either side fails here). */
    private val fieldToUniform: Map<String, String> = linkedMapOf(
        "intensity" to "uIntensity",
        "exposureEv" to "uExposureEv",
        "brightness" to "uBrightness",
        "contrast" to "uContrast",
        "highlights" to "uHighlights",
        "shadows" to "uShadows",
        "whites" to "uWhites",
        "blacks" to "uBlacks",
        "warmth" to "uWarmth",
        "tint" to "uTint",
        "vibrance" to "uVibrance",
        "saturation" to "uSaturation",
        "clarity" to "uClarity",
        "dehaze" to "uDehaze",
        "splitShadowHue" to "uSplitShadowHue",
        "splitShadowSat" to "uSplitShadowSat",
        "splitHighlightHue" to "uSplitHighlightHue",
        "splitHighlightSat" to "uSplitHighlightSat",
        "splitBalance" to "uSplitBalance",
        "bloom" to "uBloom",
        "halation" to "uHalation",
        "halationContrast" to "uHalationContrast",
        "chromaAberration" to "uChromaAberration",
        "grain" to "uGrain",
        "grainSize" to "uGrainSize",
        "grainClump" to "uGrainClump",
        "colorGrain" to "uColorGrain",
        "fade" to "uFade",
        "vignette" to "uVignette",
        "cornerSoftness" to "uCornerSoftness",
        "lensSoftness" to "uLensSoftness",
        "highlightRolloff" to "uHighlightRolloff",
        "lightLeak" to "uLightLeak",
        "blackFloor" to "uBlackFloor",
        "paperDmaxTint" to "uPaperDmaxTint",
        "pushPull" to "uPushPull"
    )

    // ------------------------------------------------------------------
    // 1. Six-link static chain, every scalar field
    // ------------------------------------------------------------------

    @Test
    fun everyScalarFieldHasUiMappingUniformAndPersistence() {
        for ((field, uniform) in fieldToUniform) {
            // Link 1: UI slider/pill mutates the draft look by exact field name.
            assertTrue("$field: no UI copy($field =) in MainActivity",
                mainSrc.contains("copy($field ="))
            // Link 2: FilmTemplate -> LookParams mapping inside toLookParams().
            assertTrue("$field: toLookParams does not map it",
                storeSrc.contains("$field = $field"))
            // Link 3: declared in the shared composite GLSL.
            assertTrue("$field: $uniform not declared in GLSL",
                Regex("uniform (?:highp |mediump )?float $uniform;").containsMatchIn(rendererSrc))
            // Links 4+5: looked up AND bound in both render passes.
            for ((name, file) in listOf("renderer" to rendererSrc, "baker" to bakerSrc)) {
                val lookup = Regex("""(\w+) = GLES30\.glGetUniformLocation\(\w+, "$uniform"\)""")
                    .find(file)
                assertTrue("$uniform: no glGetUniformLocation in $name", lookup != null)
                val locVar = lookup!!.groups[1]!!.value
                assertTrue("$uniform: $locVar never bound via glUniform1f in $name",
                    file.contains("glUniform1f($locVar"))
            }
            // Link 6: persisted in store json, archive json (write+parse) and sidecar.
            assertTrue("$field: TemplateStore does not serialize it",
                storeSrc.contains("put(\"$field\", t.$field.toDouble())"))
            assertTrue("$field: TemplateStore does not parse it",
                storeSrc.contains("optDouble(\"$field\""))
            assertTrue("$field: archive does not serialize it",
                archiveSrc.contains("put(\"$field\","))
            assertTrue("$field: archive does not parse it",
                archiveSrc.contains("optDouble(\"$field\""))
            assertTrue("$field: sidecar does not record it",
                encoderSrc.contains("put(\"$field\", look.$field.toDouble())"))
        }
    }

    @Test
    fun arrayFieldsPersistInAllThreeStores() {
        for (field in listOf(
            "hslHue", "hslSat", "hslLum", "curveLuma", "curveRed", "curveGreen", "curveBlue"
        )) {
            assertTrue("$field missing from sidecar",
                encoderSrc.contains("bandJson(look.$field)"))
            assertTrue("$field missing from archive",
                archiveSrc.contains("\"$field\""))
            assertTrue("$field missing from store",
                storeSrc.contains("\"$field\""))
        }
    }

    @Test
    fun everyChangeTriggersDirtyRenderAndSceneRefresh() {
        // Single funnel: draft update pushes LookParams, re-renders the dirty
        // GLSurfaceView and refreshes the static reference pages 1..3.
        val funnel = mainSrc.substringAfter("private fun updateDraftLook")
            .substringBefore("\n    }")
        assertTrue("funnel must push setLook", funnel.contains("viewfinder.setLook"))
        assertTrue("funnel must refresh scene previews", funnel.contains("refreshScenePreviews()"))
        assertTrue("GlesViewfinder.setLook must requestRender (RENDERMODE_WHEN_DIRTY)",
            Regex("""override fun setLook\([\s\S]{0,120}requestRender\(\)""").containsMatchIn(glViewSrc))
    }

    @Test
    fun glowPassGateFboGuardAndTextureUnitsMatch() {
        // Gate must read the CURRENT look and require live FBOs (renderer) —
        // a stale gate strands halation/bloom at 0.
        assertTrue("renderer glow gate must read current look + FBO handles",
            Regex("""\(look\.halation > 0\.001f \|\| look\.bloom > 0\.001f\)\s*&&\s*fboA != 0 && fboB != 0 && fboMidA != 0 && fboMidB != 0""")
                .containsMatchIn(rendererSrc))
        assertTrue("baker glow gate must read current look",
            bakerSrc.contains("val runGlow = look.halation > 0.001f || look.bloom > 0.001f"))
        // Halation texture unit contract: sampler uniform 1 == GL_TEXTURE1.
        for ((name, file) in listOf("renderer" to rendererSrc, "baker" to bakerSrc)) {
            assertTrue("composite uHalationTex must bind to unit 1 in $name",
                file.contains("glUniform1i(compositeHalationTexLoc, 1)"))
            assertTrue("unit 1 must be activated in $name",
                file.contains("glActiveTexture(GLES30.GL_TEXTURE1)"))
        }
    }

    // ------------------------------------------------------------------
    // 2. FilmMath delta matrix: every optics knob moves pixels, visibly
    // ------------------------------------------------------------------

    private val black = floatArrayOf(0f, 0f, 0f)
    private val mid = floatArrayOf(0.5f, 0.5f, 0.5f)
    private val hot = floatArrayOf(1.0f, 0.95f, 0.82f)
    private val center = floatArrayOf(0.5f, 0.5f)
    private val corner = floatArrayOf(0.03f, 0.97f)

    private fun neutral(mutate: (LookParams.() -> LookParams)? = null): LookParams {
        val base = LookParams(
            intensity = 1f, grain = 0f, halation = 0f, vignette = 0f,
            contrast = 1f, saturation = 1f
        )
        return if (mutate == null) base else base.mutate()
    }

    private fun render(px: FloatArray, look: LookParams, uv: FloatArray, time: Float = 0.42f) =
        FilmMath.render(px, look, null, uv, time)

    private fun lumaOf(c: FloatArray) = FilmMath.luma(c)

    @Test
    fun fadeLiftsBlacksMonotonically() {
        val n = lumaOf(render(black, neutral(), center))
        val f5 = lumaOf(render(black, neutral { copy(fade = 0.5f) }, center))
        val f10 = lumaOf(render(black, neutral { copy(fade = 1f) }, center))
        assertTrue("fade 0.5 must lift pure black (delta ${f5 - n})", f5 - n > 0.02f)
        assertTrue("fade must be monotonic", f10 > f5)
    }

    @Test
    fun vignetteDarkensCornersNotCenter() {
        val nC = lumaOf(render(mid, neutral(), corner))
        val vC = lumaOf(render(mid, neutral { copy(vignette = 1f) }, corner))
        val nM = lumaOf(render(mid, neutral(), center))
        val vM = lumaOf(render(mid, neutral { copy(vignette = 1f) }, center))
        assertTrue("corner must darken by >0.02 at vignette=1 (was $nC, now $vC)", nC - vC > 0.02f)
        assertTrue("center must stay untouched", abs(nM - vM) < 0.002f)
    }

    @Test
    fun grainAddsDeterministicLuminanceVariance() {
        val uvs = (0 until 16).map { i -> floatArrayOf(0.11f + i * 0.05f, 0.37f) }
        val neutralOut = uvs.map { lumaOf(render(mid, neutral(), it)) }
        val grainOut = uvs.map { lumaOf(render(mid, neutral { copy(grain = 1f) }, it)) }
        fun variance(v: List<Float>): Double {
            val m = v.average()
            return v.sumOf { (it - m) * (it - m).toDouble() } / v.size
        }
        assertTrue("grain must produce variance", variance(grainOut) > 1e-4)
        assertTrue("neutral must be variance-free", variance(neutralOut) < 1e-9)
        // Determinism: same time seed -> identical output.
        assertEquals(grainOut[3], lumaOf(render(mid, neutral { copy(grain = 1f) }, uvs[3])), 0f)
    }

    @Test
    fun smallerGrainSizeProducesFinerLattice() {
        fun adjacentVariance(size: Float): Double {
            var sum = 0.0
            var count = 0
            for (i in 0 until 40) {
                val x = floatArrayOf(0.31f + i / 4000f, 0.62f)
                val y = floatArrayOf(0.31f + (i + 1) / 4000f, 0.62f)
                val a = lumaOf(render(mid, neutral { copy(grain = 1f, grainSize = size) }, x))
                val b = lumaOf(render(mid, neutral { copy(grain = 1f, grainSize = size) }, y))
                sum += (a - b).toDouble() * (a - b); count++
            }
            return sum / count
        }
        val fine = adjacentVariance(0.4f)
        val coarse = adjacentVariance(2.4f)
        assertTrue("grainSize must change lattice frequency (fine=$fine coarse=$coarse)",
            fine > coarse * 2.5 && fine > 1e-4)
    }

    @Test
    fun grainClumpReweightsShadowNoise() {
        val shadow = floatArrayOf(0.08f, 0.08f, 0.08f)
        var maxDelta = 0f
        for (i in 0 until 8) {
            val uv = floatArrayOf((i + 0.5f) / 8f, 0.8f)
            val plain = render(shadow, neutral { copy(grain = 0.5f) }, uv)
            val clumped = render(shadow, neutral { copy(grain = 0.5f, grainClump = 1f) }, uv)
            maxDelta = maxOf(maxDelta, abs(plain[0] - clumped[0]))
        }
        assertTrue("clump must alter shadow grain value (maxDelta $maxDelta)", maxDelta > 0.001f)
    }

    @Test
    fun halationAndBloomLiftHotPixels() {
        val n = lumaOf(render(hot, neutral(), center))
        val h5 = lumaOf(render(hot, neutral { copy(halation = 0.5f) }, center))
        val h10 = lumaOf(render(hot, neutral { copy(halation = 1f) }, center))
        val b10 = lumaOf(render(hot, neutral { copy(bloom = 1f) }, center))
        assertTrue("halation 0.5 must raise hot luma (delta ${h5 - n})", h5 - n > 0.004f)
        assertTrue("halation must be monotonic", h10 > h5 + 0.004f)
        assertTrue("bloom must raise hot luma", b10 > n + 0.005f)
        // Unclipped channels confirm the crimson-biased add: green lifts a lot,
        // blue least.
        val hg = render(hot, neutral { copy(halation = 1f) }, center)
        assertTrue("halation g must rise (got ${hg[1]})", hg[1] > 0.96f)
        assertTrue("halation b must stay restrained (got ${hg[2]})", hg[2] < 0.84f)
    }

    @Test
    fun halationContrastGatesTheCoreRing() {
        // Core gate closes on a flat hot field (edgeDiff==0): compare GREEN, the
        // channel that escapes the red clip, core vs wide rebalance.
        val plain = render(hot, neutral { copy(halation = 1f) }, center)
        val gated = render(hot, neutral { copy(halation = 1f, halationContrast = 1f) }, center)
        assertTrue("contrast gate must visibly reshape the glow (g-delta ${plain[1] - gated[1]})",
            abs(plain[1] - gated[1]) > 0.004f)
    }

    @Test
    fun highlightRolloffCompressesTopBandSlope() {
        // Shoulder semantics: gradient compression in the >0.65 band, not a flat
        // per-pixel darkening. Compare neutral vs rolloff ramp slope over the top.
        fun topSlope(roll: Float): Float {
            val lo = lumaOf(render(floatArrayOf(0.80f, 0.80f, 0.80f), neutral { copy(highlightRolloff = roll) }, center))
            val hi = lumaOf(render(floatArrayOf(0.95f, 0.95f, 0.95f), neutral { copy(highlightRolloff = roll) }, center))
            return hi - lo
        }
        val plain = topSlope(0f)
        val soft = topSlope(1f)
        assertTrue("rolloff must compress the top slope (plain $plain soft $soft)", soft < plain - 0.02f)
        assertTrue("rolloff must stay visible at half", abs(topSlope(0.5f) - plain) > 1f / 255f)
    }

    @Test
    fun colorGrainIntroducesChannelSpread() {
        val plain = render(mid, neutral { copy(grain = 1f) }, corner)
        val dyed = render(mid, neutral { copy(colorGrain = 1f) }, corner)
        val plainSpread = max(plain[0], max(plain[1], plain[2])) - min(plain[0], min(plain[1], plain[2]))
        val dyedSpread = max(dyed[0], max(dyed[1], dyed[2])) - min(dyed[0], min(dyed[1], dyed[2]))
        assertTrue("color grain must split channels (spread $dyedSpread vs $plainSpread, " +
                "dyed=[${dyed[0]},${dyed[1]},${dyed[2]}])",
            dyedSpread > plainSpread + 0.004f)
    }

    @Test
    fun lightLeakAddsWarmGlowsAtSomePhases() {
        // time=0 puts the leak anchor near (0.5, 1.12): top edge glows warm.
        val n = render(mid, neutral(), floatArrayOf(0.87f, 1.0f), 0f)
        val leak = render(mid, neutral { copy(lightLeak = 1f) }, floatArrayOf(0.87f, 1.0f), 0f)
        assertTrue("leak must raise red (delta ${leak[0] - n[0]})", leak[0] - n[0] > 0.02f)
        assertTrue("leak must be warm", leak[0] - n[0] > leak[2] - n[2])
    }

    @Test
    fun blackFloorLiftsOnlyTheToeWarmly() {
        val n = render(black, neutral(), center)
        val bf = render(black, neutral { copy(blackFloor = 1f) }, center)
        assertTrue("black floor must lift pure black", lumaOf(bf) - lumaOf(n) > 0.02f)
        assertTrue("lift must be r-dominant", bf[0] > bf[2])
        val hi = render(floatArrayOf(0.9f, 0.9f, 0.9f), neutral { copy(blackFloor = 1f) }, center)
        assertTrue("highlights must be untouched", abs(lumaOf(hi) - 0.9f) < 0.01f)
    }

    @Test
    fun paperDmaxLiftsWithCoolPrintBias() {
        val dmax = render(black, neutral { copy(paperDmaxTint = 1f) }, center)
        assertTrue("dmax must lift black", dmax[2] > 0.02f)
        assertTrue("dmax must be cool (b > r)", dmax[2] > dmax[0])
    }

    @Test
    fun pushPullCouplesExposureAndGrain() {
        val n = lumaOf(render(mid, neutral(), center))
        val push = lumaOf(render(mid, neutral { copy(pushPull = 1f) }, center))
        assertTrue("push must lift via coupled exposure", push - n > 0.05f)
    }

    @Test
    fun toneSuiteMovesItsBands() {
        // Each tone/color scalar must move ITS masked band by > 1/255.
        val bright = floatArrayOf(0.9f, 0.88f, 0.86f)
        val pale = floatArrayOf(0.85f, 0.8f, 0.75f)
        val dark = floatArrayOf(0.2f, 0.22f, 0.25f)
        val moves = mapOf(
            "exposureEv" to (mid to { l: LookParams -> l.copy(exposureEv = 1f) }),
            "brightness" to (mid to { l: LookParams -> l.copy(brightness = 0.5f) }),
            "contrast" to (pale to { l: LookParams -> l.copy(contrast = 1.5f) }),
            "highlights" to (pale to { l: LookParams -> l.copy(highlights = 1f) }),
            "shadows" to (dark to { l: LookParams -> l.copy(shadows = 1f) }),
            "whites" to (bright to { l: LookParams -> l.copy(whites = 1f) }),
            "blacks" to (black to { l: LookParams -> l.copy(blacks = 1f) }),
            "warmth" to (mid to { l: LookParams -> l.copy(warmth = 1f) }),
            "tint" to (mid to { l: LookParams -> l.copy(tint = 1f) }),
            "vibrance" to (floatArrayOf(0.62f, 0.45f, 0.30f) to
                { l: LookParams -> l.copy(vibrance = 1f) }),
            "saturation" to (floatArrayOf(0.62f, 0.45f, 0.30f) to
                { l: LookParams -> l.copy(saturation = 0f) }),
            "dehaze" to (floatArrayOf(0.3f, 0.32f, 0.34f) to
                { l: LookParams -> l.copy(dehaze = 1f) })
        )
        for ((name, spec) in moves) {
            val px = spec.first
            val a = render(px, neutral(), center)
            val b = render(px, neutral(spec.second), center)
            val delta = max(abs(a[0] - b[0]), max(abs(a[1] - b[1]), abs(a[2] - b[2])))
            assertTrue("$name produced no measurable delta ($delta)", delta > 1f / 255f)
        }
    }

    // ------------------------------------------------------------------
    // 3. Spatial-effect CPU mirrors (per-pixel oracle cannot see these)
    // ------------------------------------------------------------------

    private fun bilinear(tex: Array<Array<FloatArray>>, u: Float, v: Float): FloatArray {
        // tex[y][x] == rgb; u -> x, v -> y (same orientation on both sides).
        val n = tex.size
        val fx = (u * (n - 1)).coerceIn(0f, (n - 1).toFloat())
        val fy = (v * (n - 1)).coerceIn(0f, (n - 1).toFloat())
        val x0 = floor(fx).toInt().coerceIn(0, n - 2)
        val y0 = floor(fy).toInt().coerceIn(0, n - 2)
        val tx = fx - x0
        val ty = fy - y0
        return FloatArray(3) { ch ->
            val a = tex[y0][x0][ch] * (1 - tx) + tex[y0][x0 + 1][ch] * tx
            val b = tex[y0 + 1][x0][ch] * (1 - tx) + tex[y0 + 1][x0 + 1][ch] * tx
            a * (1 - ty) + b * ty
        }
    }

    /** Exact mirror of the composite shader's radial CA taps on a 1-D ramp. */
    private fun caSplit(axisU: Float, off: Float, edge: Float, n: Int): Pair<Float, Float> {
        // Texel centers at integers; step edge between texels edge-1 and edge.
        val px = axisU * (n - 1)
        val offPx = off * (n - 1)
        fun v(p: Float) = (edge - p).coerceIn(0f, 1f)
        return v(px + offPx) to v(px - offPx)
    }

    private fun caOffset(uv: FloatArray, ca: Float, psx: Float, psy: Float): FloatArray {
        val dRawX = (uv[0] - 0.5f) * psx
        val dRawY = (uv[1] - 0.5f) * psy
        val cornerLen = max(0.5f * sqrt((psx * psx + psy * psy).toDouble()).toFloat(), 1e-4f)
        val dX = dRawX * (0.7071f / cornerLen)
        val dY = dRawY * (0.7071f / cornerLen)
        val offScale = (dX * dX + dY * dY) * ca * 0.018f
        return floatArrayOf(dX * offScale / psx, dY * offScale / psy)
    }

    @Test
    fun chromaticAberrationSeparatesRedBlueAtFrameEdges() {
        val n = 64
        val edge = 57f // vertical black/white transition near uv.x = 0.902
        val sampleUv = floatArrayOf(57f / (n - 1) * 0.998f, 0.5f)
        // Square framing.
        val off = caOffset(sampleUv, 1f, 1f, 1f)
        val (rSq, bSq) = caSplit(sampleUv[0], off[0], edge, n)
        val neutralPair = caSplit(sampleUv[0], 0f, edge, n)
        assertTrue("CA=0 must keep R==B", abs(neutralPair.first - neutralPair.second) < 1e-6f)
        assertTrue("CA=1 must split R/B at the edge (spread ${abs(rSq - bSq)})",
            abs(rSq - bSq) > 1f / 255f)
        // Center of frame: d == 0 -> zero offset.
        val centerOff = caOffset(floatArrayOf(0.5f, 0.5f), 1f, 1f, 1f)
        assertTrue("center offset must vanish", abs(centerOff[0]) < 1e-6f && abs(centerOff[1]) < 1e-6f)
        // Pixel isotropy: portrait (narrow width, psx<1) and landscape (psy<1)
        // at mirrored uv must displace by the SAME number of texels.
        val offP = caOffset(floatArrayOf(0.5f, sampleUv[0]), 1f, 0.5625f, 1f)
        val offL = caOffset(floatArrayOf(sampleUv[0], 0.5f), 1f, 1f, 0.5625f)
        val texelPx = { duv: Float -> abs(duv) * (n - 1) }
        assertTrue("portrait/landscape CA must be pixel-isotropic " +
                "(${texelPx(offP[1])} vs ${texelPx(offL[0])})",
            abs(texelPx(offP[1]) - texelPx(offL[0])) < 0.01f)
        assertTrue("isotropic offset must still be visible (${texelPx(offL[0])} texels)",
            texelPx(offL[0]) > 0.05f)
    }

    @Test
    fun lensSoftnessBlursEdgesAndKeepsFlats() {
        val n = 64
        val tex = Array(n) { Array(n) { x ->
            val v = if (x < 32) 1f else 0f
            floatArrayOf(v, v, v)
        } }
        val texel = 1f / (n - 1)
        fun soften(uv: FloatArray, amount: Float, cs: Float): FloatArray {
            val base = bilinear(tex, uv[0], uv[1])
            if (amount <= 0.001f) return base
            val scX = uv[0] - 0.5f
            val scY = uv[1] - 0.5f
            val csScale = if (cs <= 0.001f) 1f else {
                val d = min(scX * scX + scY * scY, 1f) * 4.5f
                1f + (min(d, 1f) - 1f) * cs
            }
            val off = texel * 0.75f * csScale
            val sum = floatArrayOf(
                bilinear(tex, uv[0] + off, uv[1])[0],
                bilinear(tex, uv[0] - off, uv[1])[0],
                bilinear(tex, uv[0], uv[1] + off)[0],
                bilinear(tex, uv[0], uv[1] - off)[0]
            )
            val avg = (sum[0] + sum[1] + sum[2] + sum[3]) * 0.25f
            return floatArrayOf(
                base[0] + (avg - base[0]) * amount * 0.85f,
                base[1], base[2]
            )
        }
        val edge = floatArrayOf(32f / (n - 1), 0.5f)
        val sharp = soften(edge, 0f, 0f)[0]
        val soft = soften(edge, 1f, 0f)[0]
        assertTrue("softness must move the edge pixel (sharp $sharp -> $soft)",
            abs(soft - sharp) > 0.05f)
        val flat = floatArrayOf(0.15f, 0.5f)
        assertTrue("flat white must stay put", abs(soften(flat, 1f, 0f)[0] - soften(flat, 0f, 0f)[0]) < 1e-4f)
        // cornerSoftness shrinks the blur near the frame center (defocus lives in
        // the periphery): at the center-crossing edge column the profile changes.
        val a = soften(edge, 1f, 0f)[0]
        val b = soften(edge, 1f, 1f)[0]
        assertTrue("cornerSoftness must modulate the blur (a=$a b=$b)", abs(a - b) > 0.01f)
    }

    @Test
    fun clarityAmplifiesMidtoneDetailAndIgnoresExtremes() {
        val n = 64
        // Vertical bright bar (luma .65) on mid-gray (.5) -> strong local detail
        // in the mid band; plus an almost-black row to test the mask.
        val tex = Array(n) { y ->
            Array(n) { x ->
                val base = if (y > 56) 0.03f else 0.5f
                val bar = if (x in 28..36) 0.15f else 0f
                val v = base + bar
                floatArrayOf(v, v, v)
            }
        }
        fun lowFreq(u: Float, v: Float): FloatArray {
            var s = FloatArray(3)
            var cnt = 0
            for (dx in -2..2) for (dy in -2..2) {
                val xx = ((u * (n - 1)).toInt() + dx).coerceIn(0, n - 1)
                val yy = ((v * (n - 1)).toInt() + dy).coerceIn(0, n - 1)
                for (ch in 0..2) s[ch] += tex[yy][xx][ch]
                cnt++
            }
            for (ch in 0..2) s[ch] /= cnt
            return s
        }
        fun applyClarity(uv: FloatArray, clarity: Float): FloatArray {
            val base = bilinear(tex, uv[0], uv[1])
            if (abs(clarity) <= 0.001f) return base
            val lf = lowFreq(uv[0], uv[1])
            val l = FilmMath.luma(base)
            val midMask = 4f * l * (1f - l)
            return FloatArray(3) { ch -> base[ch] + (base[ch] - lf[ch]) * clarity * 0.90f * midMask }
        }
        val edgeUv = floatArrayOf(28f / (n - 1), 0.4f)
        val plain = applyClarity(edgeUv, 0f)
        val clarified = applyClarity(edgeUv, 1f)
        assertTrue("clarity must amplify mid-tone detail (${abs(clarified[0] - plain[0])})",
            abs(clarified[0] - plain[0]) > 0.01f)
        val deepShadow = applyClarity(floatArrayOf(0.5f, 0.95f), 1f)
        assertTrue("clarity must not touch near-black (midMask gate)",
            abs(deepShadow[0] - bilinear(tex, 0.5f, 0.95f)[0]) < 0.002f)
    }

    // ------------------------------------------------------------------
    // 4. Viewfinder-only overlays can never leak (re-pinned for optics)
    // ------------------------------------------------------------------

    @Test
    fun splitAndBypassSentinelsStayDisabledInBaker() {
        // uCompareSplitX sentinel -1 and bypass 0 on every bake (already gated
        // in FilmPipelineAuditTest; re-pinned with the exact sentinel values).
        assertTrue("baker must pin split sentinel to -1",
            bakerSrc.contains("glUniform1f(compositeCompareSplitLoc, -1f") ||
                bakerSrc.contains("glUniform1f(compositeCompareSplitLoc, -1.0f"))
        assertTrue("baker must pin bypass to 0",
            bakerSrc.contains("glUniform1f(compositeBypassLoc, 0f") ||
                bakerSrc.contains("glUniform1f(compositeBypassLoc, 0.0f"))
    }

    @Test
    fun viewfinderKeepsItsPerformanceFastPaths() {
        // 60fps contract: dirty-mode gating, blur skips at neutral, no-op frame
        // skip, allocation-free curve diff, double-buffered histogram delivery.
        assertTrue("viewfinder must render on demand only",
            glViewSrc.contains("RENDERMODE_WHEN_DIRTY"))
        assertTrue("glow passes must skip when halation+bloom neutral",
            Regex("""\(look\.halation > 0\.001f \|\| look\.bloom > 0\.001f\)\s*&&\s*fboA != 0 && fboB != 0""")
                .containsMatchIn(rendererSrc))
        assertTrue("clarity passes must skip at neutral clarity",
            rendererSrc.contains("abs(look.clarity) > 0.001f && fboC != 0 && fboD != 0"))
        assertTrue("updateTexImage must stay guarded by getAndSet(false)",
            rendererSrc.contains("frameAvailable.getAndSet(false)"))
        assertTrue("no-op requestRender frames must be skipped before drawing",
            rendererSrc.contains("lastDrawnLook == look"))
        assertTrue("curve-diff hot path must not allocate per frame",
            !rendererSrc.contains("arrayOf(look.curveLuma"))
        assertTrue("histogram must deliver via preallocated double buffer",
            rendererSrc.contains("histBuffers") && !rendererSrc.contains("val copy = ByteArray("))
    }

    @Test
    fun noOpticsKnobIsSubQuantumAtHalfStrength() {
        // The classic invisible-parameter bug: mathematically alive but below
        // 1/255 at mid strength. Assert every optics knob clears 1/255 at 0.5.
        val checks = listOf(
            Triple("fade", neutral { copy(fade = 0.5f) }, black to center),
            Triple("vignette", neutral { copy(vignette = 0.5f) }, mid to corner),
            Triple("halation", neutral { copy(halation = 0.5f) }, hot to center),
            Triple("bloom", neutral { copy(bloom = 0.5f) }, hot to center),
            Triple("highlightRolloff", neutral { copy(highlightRolloff = 0.5f) },
                floatArrayOf(0.94f, 0.92f, 0.90f) to center),
            Triple("blackFloor", neutral { copy(blackFloor = 0.5f) }, black to center),
            Triple("pushPull", neutral { copy(pushPull = 0.5f) }, mid to center),
            Triple("dehaze", neutral { copy(dehaze = 0.5f) },
                floatArrayOf(0.3f, 0.32f, 0.34f) to center)
        )
        for ((name, look, pair) in checks) {
            val px = pair.first
            val uv = pair.second
            val d = abs(lumaOf(render(px, look, uv)) - lumaOf(render(px, neutral(), uv)))
            assertTrue("$name at 0.5 is sub-quantum (delta $d)", d > 1f / 255f)
        }
        // Grain at 0.5: at least one of 16 lattice points deviates > 1/255.
        val anyGrain = (0 until 16).any { i ->
            val uv = floatArrayOf(0.1f + i * 0.05f, 0.2f + i * 0.04f)
            abs(lumaOf(render(mid, neutral { copy(grain = 0.5f) }, uv)) -
                lumaOf(render(mid, neutral(), uv))) > 1f / 255f
        }
        assertTrue("grain at 0.5 must be visible somewhere", anyGrain)
    }
}
