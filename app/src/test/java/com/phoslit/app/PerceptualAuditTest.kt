package com.phoslit.app

import com.phoslit.app.core.LookParams
import com.phoslit.app.gl.LutRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Perceptual amplitude, reach, continuity, and directionality regression tests
 * locking all 5 fixes from the Stable 2.0 (602d92e) Mathematical Audit.
 */
class PerceptualAuditTest {

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun luma(rgb: FloatArray): Float =
        0.2126f * rgb[0] + 0.7152f * rgb[1] + 0.0722f * rgb[2]

    private val blurTaps = arrayOf(
        0f to 0.2270270270f,
        1.3846153846f to 0.3162162162f,
        -1.3846153846f to 0.3162162162f,
        3.2307692308f to 0.0702702703f,
        -3.2307692308f to 0.0702702703f
    )

    private fun sampleBilinear(src: FloatArray, w: Int, h: Int, u: Float, v: Float): Float {
        val fx = (u * w - 0.5f).coerceIn(0f, (w - 1).toFloat())
        val fy = (v * h - 0.5f).coerceIn(0f, (h - 1).toFloat())
        val x0 = floor(fx).toInt()
        val y0 = floor(fy).toInt()
        val x1 = min(x0 + 1, w - 1)
        val y1 = min(y0 + 1, h - 1)
        val tx = fx - x0
        val ty = fy - y0
        val c00 = src[y0 * w + x0]
        val c10 = src[y0 * w + x1]
        val c01 = src[y1 * w + x0]
        val c11 = src[y1 * w + x1]
        val a = c00 * (1f - tx) + c10 * tx
        val b = c01 * (1f - tx) + c11 * tx
        return a * (1f - ty) + b * ty
    }

    private fun blurPass(
        src: FloatArray,
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
        horizontal: Boolean
    ): FloatArray {
        val dst = FloatArray(dstW * dstH)
        for (y in 0 until dstH) {
            val v = (y + 0.5f) / dstH
            for (x in 0 until dstW) {
                val u = (x + 0.5f) / dstW
                var sum = 0f
                for ((off, weight) in blurTaps) {
                    val su = if (horizontal) u + off / dstW else u
                    val sv = if (horizontal) v else v + off / dstH
                    sum += weight * sampleBilinear(src, srcW, srcH, su, sv)
                }
                dst[y * dstW + x] = sum
            }
        }
        return dst
    }

    /**
     * Runs the 3-level HDR blur pyramid (L0 -> L1 -> L2) matching LutRenderer & OffscreenFilmBaker.
     */
    private fun runPyramid(
        l0Src: FloatArray,
        l0W: Int,
        l0H: Int
    ): Triple<FloatArray, FloatArray, FloatArray> {
        val l0HBlur = blurPass(l0Src, l0W, l0H, l0W, l0H, horizontal = true)
        val l0 = blurPass(l0HBlur, l0W, l0H, l0W, l0H, horizontal = false)

        val l1W = max(1, l0W / 2)
        val l1H = max(1, l0H / 2)
        val l1HBlur = blurPass(l0, l0W, l0H, l1W, l1H, horizontal = true)
        val l1 = blurPass(l1HBlur, l1W, l1H, l1W, l1H, horizontal = false)

        val l2W = max(1, l1W / 2)
        val l2H = max(1, l1H / 2)
        val l2HBlur = blurPass(l1, l1W, l1H, l2W, l2H, horizontal = true)
        val l2 = blurPass(l2HBlur, l2W, l2H, l2W, l2H, horizontal = false)

        return Triple(l0, l1, l2)
    }

    @Test
    fun halationPyramidReachesOverThreePercentWithoutGhostGap() {
        val (l0W, l0H) = LutRenderer.computeReferenceSize(1080, 1440, LutRenderer.GLOW_REFERENCE_SHORT_EDGE)
        val (bakeW, bakeH) = LutRenderer.computeReferenceSize(3000, 4000, LutRenderer.GLOW_REFERENCE_SHORT_EDGE)
        assertEquals("preview and bake glow width must match 1:1", l0W, bakeW)
        assertEquals("preview and bake glow height must match 1:1", l0H, bakeH)

        // Bright point light (radius ~2% frame width) at center on black background.
        val cx = l0W / 2
        val cy = l0H / 2
        val src = FloatArray(l0W * l0H)
        val r = 6
        for (y in (cy - r)..(cy + r)) {
            for (x in (cx - r)..(cx + r)) {
                if ((x - cx) * (x - cx) + (y - cy) * (y - cy) <= r * r) {
                    src[y * l0W + x] = 1.0f
                }
            }
        }

        val (l0, l1, l2) = runPyramid(src, l0W, l0H)
        val l1W = l0W / 2; val l1H = l0H / 2
        val l2W = l1W / 2; val l2H = l1H / 2

        fun combinedHaloR(u: Float, v: Float): Float {
            val g0 = sampleBilinear(l0, l0W, l0H, u, v)
            val g1 = sampleBilinear(l1, l1W, l1H, u, v)
            val g2 = sampleBilinear(l2, l2W, l2H, u, v)
            val core = g0 * 0.55f + g1 * 0.45f
            val wide = g1 * 0.40f + g2 * 0.60f
            val linR = (core * 0.65f + wide * 0.55f) * 1.45f
            return linR.coerceAtLeast(0f).pow(1f / 2.2f)
        }

        // At 3.5% of frame width past the edge of the point light, radial energy must be clearly visible.
        val edgeU = (cx + r + 0.5f) / l0W
        val vCenter = (cy + 0.5f) / l0H
        val at35Pct = combinedHaloR(edgeU + 0.035f, vCenter)
        assertTrue(
            "halation at +3.5% frame width must be clearly non-zero (got $at35Pct)",
            at35Pct > 0.08f
        )

        // Monotonic radial falloff (no dead gap or secondary detached spike!).
        var prev = combinedHaloR(edgeU + 0.005f, vCenter)
        for (step in 1..10) {
            val dist = 0.005f + step * 0.006f
            val cur = combinedHaloR(edgeU + dist, vCenter)
            assertTrue(
                "halation must fall off monotonically without dead gap at dist=$dist ($cur > $prev)",
                cur <= prev + 1e-4f
            )
            prev = cur
        }
    }

    @Test
    fun realisticHighlightProducesVisibleHalationNextToMidGrey() {
        // Highlight at luma 0.85 next to a 0.50 grey background (uHalation = 1.0, uHalationContrast = 0).
        val hiSrgb = 0.85f
        val hiLin = hiSrgb.pow(2.2f)
        val knee = smoothstep(0.30f, 0.90f, hiLin)
        val glowSrc = hiLin * knee

        // 1 glow texel outside a step edge (~0.3865 from L0, ~0.45 from L1, ~0.48 from L2).
        val g0 = glowSrc * 0.3865f
        val g1 = glowSrc * 0.45f
        val g2 = glowSrc * 0.48f
        val haloCore = g0 * 0.55f + g1 * 0.45f
        val haloWide = g1 * 0.40f + g2 * 0.60f
        val baseSrgb = 0.50f
        val baseLin = baseSrgb.pow(2.2f)
        val scatter = 1f // baseSrgb < 0.65
        val outLinR = baseLin + (haloCore * 0.65f + haloWide * 0.55f) * 1.45f * scatter
        val outSrgbR = outLinR.pow(1f / 2.2f).coerceIn(0f, 1f)
        val delta8Bit = (outSrgbR - baseSrgb) * 255f
        assertTrue(
            "0.85 highlight next to 0.50 grey must add >= 20/255 red at +1 tx (got $delta8Bit/255)",
            delta8Bit >= 20f
        )
    }

    @Test
    fun highlightRolloffStrictlyCompressesUpperHighlights() {
        val base = LookParams(grain = 0f, halation = 0f, vignette = 0f)
        val rolled = base.copy(highlightRolloff = 1f)
        for (input in floatArrayOf(0.72f, 0.80f, 0.90f, 0.95f)) {
            val out = FilmMath.render(
                floatArrayOf(input, input, input),
                rolled,
                null,
                floatArrayOf(0.5f, 0.5f),
                0f
            )
            val outLuma = luma(out)
            assertTrue(
                "highlightRolloff=1.0 must strictly compress luma $input (got $outLuma)",
                outLuma < input
            )
        }
    }

    @Test
    fun clarityIsZeroOnUniformFlatWallWithExposureShift() {
        // Because Pass 1c applies applyBasicTone before blurring, on a uniform frame
        // with exposureEv = +0.5, lowFreq == baseColor identically -> clarity adds 0.0.
        val flat = floatArrayOf(0.42f, 0.42f, 0.42f)
        val baseLook = LookParams(grain = 0f, halation = 0f, vignette = 0f, exposureEv = 0.5f)
        val withClarity = baseLook.copy(clarity = 1.0f)

        val a = FilmMath.render(flat, baseLook, null, floatArrayOf(0.5f, 0.5f), 0f)
        val b = FilmMath.render(flat, withClarity, null, floatArrayOf(0.5f, 0.5f), 0f)
        assertEquals(a[0], b[0], 1e-5f)
        assertEquals(a[1], b[1], 1e-5f)
        assertEquals(a[2], b[2], 1e-5f)

        val rendererSrc = java.io.File("src/main/java/com/phoslit/app/gl/LutRenderer.kt").readText()
        assertTrue(
            "threshold shader must apply tone math when uThresholdOn < 0.5",
            rendererSrc.contains("applyBasicTone(rgb)")
        )
    }

    @Test
    fun hslBandWeightsNeverExceedOneAcrossFullHueCircle() {
        for (deg in 0..360) {
            val hue = deg.toFloat()
            val wArr = FloatArray(8)
            var wSum = 0f
            for (i in 0 until 8) {
                val center = i * 45f
                var dist = abs(hue - center)
                dist = min(dist, 360f - dist)
                val w = 1f - smoothstep(15f, 37.5f, dist)
                wArr[i] = w
                wSum += w
            }
            val invWSum = if (wSum > 1f) 1f / wSum else 1f
            var normSum = 0f
            for (i in 0 until 8) normSum += wArr[i] * invWSum
            assertTrue(
                "normalized HSL band sum at hue=$hue exceeded 1.0 (got $normSum)",
                normSum <= 1.0f + 1e-4f
            )
        }
    }

    @Test
    fun grainClumpRemainsActiveInShadowsEvenWhenBaseGrainIsZero() {
        val shadow = floatArrayOf(0.05f, 0.05f, 0.05f)
        val lookNoClump = LookParams(grain = 0f, grainClump = 0f, halation = 0f, vignette = 0f)
        val lookClumpOnly = lookNoClump.copy(grainClump = 1f)

        var maxDiff = 0f
        for (i in 0 until 32) {
            val uv = floatArrayOf((i + 0.5f) / 32f, 0.5f)
            val a = FilmMath.render(shadow, lookNoClump, null, uv, 1.3f)
            val b = FilmMath.render(shadow, lookClumpOnly, null, uv, 1.3f)
            maxDiff = max(maxDiff, abs(b[0] - a[0]))
        }
        assertTrue(
            "uGrainClump=1.0 must produce visible shadow clumping even when grain=0 (maxDiff=$maxDiff)",
            maxDiff > 0.01f
        )
    }
}
