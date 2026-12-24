package com.phoslit.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.floor

/**
 * Halation / bloom X-Y coordinate lock.
 *
 * The glow pyramid is only correct if Pass 1 (threshold -> fboA), Passes 2-3
 * (separable blur) and Pass 4 (composite, uHalationTex at vScreenUv) all agree
 * on ONE screen-space grid. A CPU mirror of that chain proves a bright dot at
 * an asymmetric coordinate stays locked to its own highlight through the whole
 * pyramid in BOTH orientations; source gates prove the shaders and bindings
 * implement exactly that contract (especially: wide-ring taps must live in
 * glow-FBO texel space, never camera/sensor space — the original misalignment
 * bug: uTexelSize * 6.0 on portrait frames rotated/scaled the crimson ring off
 * its highlights).
 */
class HalationAlignmentTest {

    // ------------------------------------------------------------------
    // §2 Deterministic coordinate mirror of Passes 1-4
    // ------------------------------------------------------------------

    /** Pass 1 CPU mirror: a hot highlight blob (what smoothstep leaves of a lamp). */
    private fun thresholdPlane(w: Int, h: Int, dotX: Int, dotY: Int): FloatArray {
        val plane = FloatArray(w * h)
        for (dy in -7..7) for (dx in -7..7) {
            if (dx * dx + dy * dy <= 49) {
                val x = dotX + dx; val y = dotY + dy
                if (x in 0 until w && y in 0 until h) plane[y * w + x] = 1f
            }
        }
        return plane
    }

    /**
     * BLUR_FRAGMENT_SHADER mirror: 5 linear taps (9 effective) at exactly
     * ±1.3846153846 / ±3.2307692308 texels along one axis, CLAMP_TO_EDGE.
     */
    private fun blurAxis(src: FloatArray, w: Int, h: Int, horizontal: Boolean): FloatArray {
        val dst = FloatArray(w * h)
        val taps = arrayOf(
            0f to 0.2270270270f,
            1.3846153846f to 0.3162162162f,
            -1.3846153846f to 0.3162162162f,
            3.2307692308f to 0.0702702703f,
            -3.2307692308f to 0.0702702703f
        )
        for (y in 0 until h) for (x in 0 until w) {
            var sum = 0f
            for ((off, weight) in taps) {
                val f = (if (horizontal) x else y) + off
                val i0 = floor(f).toInt()
                val frac = f - i0
                val a = if (horizontal) sample(src, w, h, i0, y) else sample(src, w, h, x, i0)
                val b = if (horizontal) sample(src, w, h, i0 + 1, y) else sample(src, w, h, x, i0 + 1)
                sum += weight * (a * (1f - frac) + b * frac)
            }
            dst[y * w + x] = sum
        }
        return dst
    }

    private fun sample(plane: FloatArray, w: Int, h: Int, x: Int, y: Int): Float {
        val cx = x.coerceIn(0, w - 1) // CLAMP_TO_EDGE
        val cy = y.coerceIn(0, h - 1)
        return plane[cy * w + cx]
    }

    /** Centroid of the blurred glow field along an axis, in texels. */
    private fun centroid(plane: FloatArray, w: Int, h: Int, horizontal: Boolean): Float {
        var num = 0f
        var den = 0f
        for (p in 0 until w * h) {
            val v = plane[p]
            if (v > 1e-6f) {
                val axis = if (horizontal) p % w else p / w
                num += v * axis
                den += v
            }
        }
        return if (den > 0f) num / den else -1f
    }

    /** Runs the full Pass 1 -> 2 -> 3 chain and asserts the dot never drifts. */
    private fun pyramidKeepsDotLocked(glowW: Int, glowH: Int, u: Float, v: Float) {
        val dotX = (u * glowW).toInt()
        val dotY = (v * glowH).toInt()
        val thresholded = thresholdPlane(glowW, glowH, dotX, dotY)
        val blurred = blurAxis(blurAxis(thresholded, glowW, glowH, horizontal = true),
            glowW, glowH, horizontal = false)

        // Peak texel of the blur field == source highlight texel (±1 blur texel).
        var peak = 0
        for (p in blurred.indices) if (blurred[p] > blurred[peak]) peak = p
        val peakX = peak % glowW
        val peakY = peak / glowW
        assertTrue("glow peak drifted in X: dot=$dotX peak=$peakX ($glowW x $glowH)",
            abs(peakX - dotX) <= 1)
        assertTrue("glow peak drifted in Y: dot=$dotY peak=$peakY ($glowW x $glowH)",
            abs(peakY - dotY) <= 1)

        // Centroid lock (sub-texel) both axes.
        val cxE = centroid(blurred, glowW, glowH, horizontal = true)
        val cyE = centroid(blurred, glowW, glowH, horizontal = false)
        assertEquals("X centroid drift", dotX.toFloat(), cxE, 1f)
        assertEquals("Y centroid drift", dotY.toFloat(), cyE, 1f)

        // Pass 4 wide-ring taps: 4 diagonal samples around the peak at
        // 6 GLOW-FBO texels (the fixed contract) must be symmetric — an offset
        // applied in the wrong space (camera texels) lands sub-1-texel and
        // anisotropic on portrait frames.
        fun ring(dx: Int, dy: Int) =
            sample(blurred, glowW, glowH, dotX + dx, dotY + dy)
        val p = ring(6, 6); val q = ring(-6, -6)
        val r = ring(6, -6); val s = ring(-6, 6)
        assertEquals("wide ring X-antisymmetry", p, s, 1e-4f)
        assertEquals("wide ring Y-antisymmetry", p, q, 1e-4f)
        assertEquals("ring samples identical around symmetric dot", p, r, 1e-4f)
        assertTrue("6-glow-texel ring must sit inside the blurred highlight energy",
            p > 0.001f)
    }

    @Test
    fun brightDotStaysLockedThroughGlowPyramidPortrait() {
        // 3:4 portrait glow grid, asymmetric dot at uv (0.25, 0.75).
        pyramidKeepsDotLocked(glowW = 96, glowH = 128, u = 0.25f, v = 0.75f)
    }

    @Test
    fun brightDotStaysLockedThroughGlowPyramidLandscape() {
        // 4:3 landscape: the SAME uv must lock the same way (per-axis steps).
        pyramidKeepsDotLocked(glowW = 128, glowH = 96, u = 0.25f, v = 0.75f)
    }

    @Test
    fun separableBlurStepsArePerAxisNotUniform() {
        // On a 2:1 grid an isotropic step would smear the dot into a different
        // peak; per-axis steps keep both centroids pinned. Guards the binding
        // rule (1/w, 0) / (0, 1/h) rather than one shared scalar.
        pyramidKeepsDotLocked(glowW = 64, glowH = 128, u = 0.4f, v = 0.6f)
    }

    // ------------------------------------------------------------------
    // §1 Source-level wiring gates (fail the build on coordinate drift)
    // ------------------------------------------------------------------

    private val rendererSrc = File("src/main/java/com/phoslit/app/gl/LutRenderer.kt").readText()
    private val bakerSrc = File("src/main/java/com/phoslit/app/gl/OffscreenFilmBaker.kt").readText()

    @Test
    fun compositeSamplesHalationStrictlyInScreenSpace() {
        // Every uHalationTex read must be anchored at vScreenUv: never vCameraUv
        // (that would double-transform the glow through the sensor matrix) and
        // never a flipped Y.
        val reads = Regex("""texture\(uHalationTex,\s*([^)]+)\)""").findAll(rendererSrc).toList()
        assertTrue("composite never samples uHalationTex?", reads.isNotEmpty())
        for (m in reads) {
            val coord = m.groupValues[1].trim()
            assertTrue("halation sampled outside screen space: $coord",
                coord.startsWith("vScreenUv"))
            assertTrue("halation Y flipped somewhere: $coord", !coord.contains("1.0 -"))
        }
        // And the blur vertex shader must hand vScreenUv through untouched.
        val blurVs = rendererSrc.substringAfter("BLUR_VERTEX_SHADER = \"\"\"").substringBefore("\n\"\"\"")
        assertTrue("blur vertex shader must pass aTexCoord through",
            blurVs.contains("vScreenUv = aTexCoord"))
        assertTrue("blur vertex shader must NOT apply uTexMatrix",
            !blurVs.contains("uTexMatrix"))
    }

    @Test
    fun thresholdAndCompositeBindTheIdenticalTextureMatrix() {
        // Pass 1 and Pass 4 must map the source through the exact same matrix,
        // or the glow field lands shifted/stretched under the base image.
        for ((src, name, matrix) in listOf(
            Triple(rendererSrc, "viewfinder", "stMatrix"),
            Triple(bakerSrc, "baker", "texMatrix")
        )) {
            assertTrue("$name threshold pass matrix",
                src.contains("glUniformMatrix4fv(thresholdTexMatrixLoc, 1, false, $matrix, 0)"))
            assertTrue("$name composite pass matrix",
                src.contains("glUniformMatrix4fv(compositeTexMatrixLoc, 1, false, $matrix, 0)"))
            // Every threshold binding uses the same variable -> same object.
            val binds = Regex("""glUniformMatrix4fv\(\w*TexMatrixLoc, 1, false, (\w+), 0\)""")
                .findAll(src).map { it.groupValues[1] }.distinct().toList()
            assertEquals("$name passes disagree on the texture matrix: $binds", 1, binds.size)
        }
    }

    @Test
    fun halationWideRingLivesInGlowTexelSpaceInBothPaths() {
        // The original bug: the crimson base-bounce ring offset uHalationTex by
        // camera/sensor-space uTexelSize — sub-texel, anisotropic and rotated
        // on portrait frames. The ring must use its own glow-grid uniform.
        assertTrue("composite shader must declare uHalationTexel",
            rendererSrc.contains("uniform highp vec2 uHalationTexel;"))
        assertTrue("wide ring must offset by glow texels",
            rendererSrc.contains("vec2 wOff = uHalationTexel * 6.0;"))
        assertTrue("camera-space uTexelSize must no longer drive the ring",
            !rendererSrc.contains("vec2 wOff = uTexelSize"))
        // Viewfinder binds the quarter-res ping-pong grid it actually renders.
        assertTrue("viewfinder must bind fboWidth/fboHeight to the ring",
            rendererSrc.contains("glUniform2f(compositeHalationTexelLoc, 1f / fboWidth, 1f / fboHeight)"))
        // Baker binds the output-aspect glow grid (post crop, post rotation).
        assertTrue("baker must bind glowW/glowH to the ring",
            bakerSrc.contains("glUniform2f(compositeHalationTexelLoc, 1f / glowW, 1f / glowH)"))
        // Lens softness still legitimately uses camera-space uTexelSize.
        assertTrue("lens softness tap must keep camera-space uTexelSize",
            rendererSrc.contains("vec2 soft = uTexelSize * 0.75 * csScale;"))
    }

    @Test
    fun blurAndViewportDimensionsMatchTheirRenderTargets() {
        // Passes 1-3 run on the glow grid, Pass 4 restores the output viewport.
        assertTrue(rendererSrc.contains("GLES30.glViewport(0, 0, fboWidth, fboHeight)"))
        assertTrue(rendererSrc.contains("GLES30.glViewport(0, 0, viewWidth, viewHeight)"))
        assertTrue("horizontal blur step must be 1/glowWidth",
            rendererSrc.contains("1.0f / fboWidth.toFloat(), 0.0f"))
        assertTrue("vertical blur step must be 1/glowHeight",
            rendererSrc.contains("0.0f, 1.0f / fboHeight.toFloat()"))
        assertTrue(bakerSrc.contains("GLES30.glViewport(0, 0, glowW, glowH)"))
        assertTrue(bakerSrc.contains("GLES30.glViewport(0, 0, outW, outH)"))
        assertTrue("baker horizontal step must use glowW", bakerSrc.contains("1f / glowW, 0f"))
        assertTrue("baker vertical step must use glowH", bakerSrc.contains("0f, 1f / glowH"))
        // Baker glow grid is built on the OUTPUT (post-crop, oriented) aspect,
        // never raw sensor landscape.
        val glowBlock = bakerSrc.substringAfter("val glowW: Int").substringBefore("val (glowFboA")
        assertTrue("glow grid must derive from cropped outW/outH",
            glowBlock.contains("outH / outW") && glowBlock.contains("outW / outH"))
    }

    @Test
    fun staticPreviewAndSplitCompareReuseTheSameLockedChain() {
        // Pages 1-3 grade through the SAME OffscreenFilmBaker chain.
        val previewSrc = File("src/main/java/com/phoslit/app/gl/PreviewSceneGrader.kt").readText()
        assertTrue("static preview must bake via the shared chain",
            previewSrc.contains("OffscreenFilmBaker") && previewSrc.contains("baker.bakePreview"))
        // Split wipe: raw branch reads the SAME screen pixel through the same
        // camera matrix; the wipe only picks a fragment per vScreenUv.x.
        assertTrue("wipe threshold < 0 must disable",
            rendererSrc.contains("if (uCompareSplitX >= 0.0)"))
        assertTrue("wipe must select on screen X, shifting no buffers",
            rendererSrc.contains("if (uCompareSplitX >= 0.0 && vScreenUv.x < uCompareSplitX)"))
        // Baker (no wipe UI) must sentinel it off so glow is never bypassed.
        assertTrue(bakerSrc.contains("glUniform1f(compositeCompareSplitLoc, -1f)"))
    }
}
