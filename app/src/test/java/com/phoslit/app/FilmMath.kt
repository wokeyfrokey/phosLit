package com.phoslit.app

import com.phoslit.app.core.CubeLut
import com.phoslit.app.core.LookParams
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Deterministic CPU mirror of the GLES composite shader (LutRenderer.compositeFragment).
 *
 * NOT shipped code — a test oracle. If the shader math changes, this file must be
 * updated in the same commit; FilmMathParityTest greps the GLSL for uniform names so a
 * silently-added uniform fails the build, and the color-ramp assertions below catch
 * behavioral drift in the shared formulas.
 *
 * Simplification (documented, deliberate): the halation/bloom glow term uses the
 * single-pixel threshold value instead of the 1/4-res blurred field. For flat synthetic
 * ramps the blur of a uniform region is the region itself, so ramp audits stay exact;
 * photographic detail would differ from the GPU (the blur kernel is not mirrored here).
 */
object FilmMath {

    fun smooth(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    fun luma(c: FloatArray): Float = 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2]

    /** GLSL hash12, mirrored exactly (p3 = fract(vec3(p.xyx) * 0.1031)). */
    fun hash12(px: Float, py: Float): Float {
        val x0 = (px * 0.1031f) - floor(px * 0.1031f)
        val y0 = (py * 0.1031f) - floor(py * 0.1031f)
        var x = x0
        var y = y0
        var z = x0
        val dot = x * (y + 33.33f) + y * (z + 33.33f) + z * (x + 33.33f)
        x += dot; y += dot; z += dot
        val r = (x + y) * z
        return r - floor(r)
    }

    /** Trilinear sample of a CubeLut laid out red-fastest (same as the GLSL sampler3D). */
    fun sampleLut(lut: CubeLut, color: FloatArray): FloatArray {
        val n = lut.size
        val scale = (n - 1).toFloat()
        val c = FloatArray(3) { (color[it].coerceIn(0f, 1f)) * scale }
        val i0 = IntArray(3) { c[it].toInt().coerceAtMost(n - 2) }
        val f = FloatArray(3) { c[it] - i0[it] }
        fun at(r: Int, g: Int, b: Int, ch: Int): Float =
            lut.data[((b * n + g) * n + r) * 3 + ch]
        val out = FloatArray(3)
        for (ch in 0..2) {
            val c000 = at(i0[0], i0[1], i0[2], ch)
            val c100 = at(i0[0] + 1, i0[1], i0[2], ch)
            val c010 = at(i0[0], i0[1] + 1, i0[2], ch)
            val c110 = at(i0[0] + 1, i0[1] + 1, i0[2], ch)
            val c001 = at(i0[0], i0[1], i0[2] + 1, ch)
            val c101 = at(i0[0] + 1, i0[1], i0[2] + 1, ch)
            val c011 = at(i0[0], i0[1] + 1, i0[2] + 1, ch)
            val c111 = at(i0[0] + 1, i0[1] + 1, i0[2] + 1, ch)
            val x00 = c000 + (c100 - c000) * f[0]
            val x10 = c010 + (c110 - c010) * f[0]
            val x01 = c001 + (c101 - c001) * f[0]
            val x11 = c011 + (c111 - c011) * f[0]
            val y0 = x00 + (x10 - x00) * f[1]
            val y1 = x01 + (x11 - x01) * f[1]
            out[ch] = y0 + (y1 - y0) * f[2]
        }
        return out
    }

    /**
     * Full deterministic finish chain for one pixel at [uv] and grain seed [time]:
     * tone -> glow (approx, see header) -> highlight shoulder -> LUT mix ->
     * grain -> dye grain -> light leak -> black floor -> fade -> vignette.
     */
    fun render(input: FloatArray, look: LookParams, lut: CubeLut?, uv: FloatArray, time: Float): FloatArray {
        val l = look.clamped()
        val c = input.copyOf()

        // 2) Basic tone (identical order to the shader).
        val ev = exp(l.exposureEv * ln2)
        c[0] *= ev; c[1] *= ev; c[2] *= ev
        c[0] += l.brightness; c[1] += l.brightness; c[2] += l.brightness
        c[0] *= 1f + l.warmth * 0.15f
        c[2] *= 1f - l.warmth * 0.15f
        for (i in 0..2) c[i] = (c[i] - 0.5f) * l.contrast + 0.5f
        val toneLuma = luma(floatArrayOf(c[0].coerceIn(0f, 1f), c[1].coerceIn(0f, 1f), c[2].coerceIn(0f, 1f)))
        val hiMask = smooth(0.5f, 1.0f, toneLuma)
        val shMask = 1f - smooth(0f, 0.5f, toneLuma)
        val toneBoost = l.highlights * 0.35f * hiMask + l.shadows * 0.45f * shMask
        for (i in 0..2) c[i] = (c[i] * (1f + toneBoost)).coerceIn(0f, 1f)

        // 3) Glow (uniform-field approximation of the blurred threshold).
        if (l.halation > 0.001f || l.bloom > 0.001f) {
            val glow = smooth(0.72f, 1.0f, luma(c))
            c[0] = (c[0] + glow * c[0] * (1f * l.halation * 1.15f + l.bloom * 0.45f)).coerceIn(0f, 1f)
            c[1] = (c[1] + glow * c[1] * (0.24f * l.halation * 1.15f + l.bloom * 0.45f)).coerceIn(0f, 1f)
            c[2] = (c[2] + glow * c[2] * (0.04f * l.halation * 1.15f + l.bloom * 0.45f)).coerceIn(0f, 1f)
        }

        // 3b) Filmic highlight shoulder (endpoint-preserving rational curve).
        if (l.highlightRolloff > 0.001f) {
            val shoulderLuma = luma(c)
            if (shoulderLuma > 0.65f) {
                val t = (shoulderLuma - 0.65f) / 0.35f
                val a = l.highlightRolloff * 1.9f
                val cT = t / (1f + a * t)
                val c1 = 1f / (1f + a)
                val hRaw = cT / c1
                val h = t + (hRaw - t) * smooth(0f, 0.40f, t)
                val targetLuma = 0.65f + 0.35f * h
                val gain = targetLuma / max(shoulderLuma, 1e-4f)
                c[0] = c[0] * gain; c[1] = c[1] * gain; c[2] = c[2] * gain
                c[0] += 0.014f * h * l.highlightRolloff
                c[1] += 0.006f * h * l.highlightRolloff
                for (i in 0..2) c[i] = c[i].coerceIn(0f, 1f)
            }
        }

        // 4) 3D LUT mix.
        if (lut != null) {
            val graded = sampleLut(lut, c)
            for (i in 0..2) c[i] = c[i] + (graded[i] - c[i]) * l.intensity
        }

        // 5) Organic grain.
        if (l.grain > 0.001f) {
            val gx = floor(uv[0] * (900f / l.grainSize))
            val gy = floor(uv[1] * (900f / l.grainSize))
            val seed = fract(time) * 257f
            val n = hash12(gx + seed, gy + seed) - 0.5f
            val gl = luma(floatArrayOf(c[0].coerceIn(0f, 1f), c[1].coerceIn(0f, 1f), c[2].coerceIn(0f, 1f)))
            val w = 0.25f + 3f * gl * (1f - gl)
            for (i in 0..2) c[i] += n * l.grain * w * 0.42f
        }

        // 5b) RGB dye-cloud grain.
        if (l.colorGrain > 0.001f) {
            val dx = floor(uv[0] * (820f / l.grainSize))
            val dy = floor(uv[1] * (820f / l.grainSize))
            val seed = fract(time) * 257f
            val nr = hash12(dx + seed, dy + seed) - 0.5f
            val ng = hash12(dx + seed + 31.7f, dy + seed + 11.3f) - 0.5f
            val nb = hash12(dx + seed + 57.1f, dy + seed + 91.7f) - 0.5f
            val dl = luma(floatArrayOf(c[0].coerceIn(0f, 1f), c[1].coerceIn(0f, 1f), c[2].coerceIn(0f, 1f)))
            val w = 0.30f + 2f * dl * (1f - dl) + 0.55f * (1f - dl)
            c[0] += nr * l.colorGrain * w * 0.30f
            c[1] += ng * 0.55f * l.colorGrain * w * 0.30f
            c[2] += nb * (1.25f + (1f - dl) * 0.5f) * l.colorGrain * w * 0.30f
        }

        // 5c) Light leak (position-driven).
        if (l.lightLeak > 0.001f) {
            val leakPhase = fract(time * 0.021f)
            val ax = 0.5f + 0.62f * sin(leakPhase * 6.28318f)
            val ay = 0.5f + 0.62f * kotlin.math.cos(leakPhase * 4.71f)
            val lx = (uv[0] - ax) * 1.12f
            val ly = uv[1] - ay
            val mask = max(1f - kotlin.math.sqrt(lx * lx + ly * ly) / 0.95f, 0f).pow(2.3f)
            val breath = max(0.72f + 0.28f * sin(time * 0.55f), 0f)
            c[0] += 0.34f * mask * l.lightLeak * 0.85f * breath
            c[1] += 0.12f * mask * l.lightLeak * 0.85f * breath
            c[2] += 0.03f * mask * l.lightLeak * 0.85f * breath
        }

        // 5d) Print black floor (toe-only lift).
        if (l.blackFloor > 0.001f) {
            val floorLuma = luma(floatArrayOf(c[0].coerceIn(0f, 1f), c[1].coerceIn(0f, 1f), c[2].coerceIn(0f, 1f)))
            val toe = 1f - smooth(0f, 0.30f, floorLuma)
            val lift = l.blackFloor * 0.13f * toe * toe
            c[0] += lift
            c[1] += lift * 0.985f
            c[2] += lift * 0.965f
        }

        // 6) Matte fade.
        if (l.fade > 0.001f) {
            for (i in 0..2) c[i] = c[i] * (1f - l.fade * 0.14f) + l.fade * 0.10f
        }

        // 7) Vignette.
        if (l.vignette > 0.001f) {
            val dx = uv[0] - 0.5f
            val dy = uv[1] - 0.5f
            val vig = (1f - (dx * dx + dy * dy) * l.vignette * 2.4f).coerceIn(0f, 1f)
            for (i in 0..2) c[i] *= vig
        }

        return floatArrayOf(c[0].coerceIn(0f, 1f), c[1].coerceIn(0f, 1f), c[2].coerceIn(0f, 1f))
    }

    /** Mean absolute channel difference over a neutral gray ramp at fixed uv. */
    fun rampDistance(a: FloatArray, b: FloatArray): Float {
        require(a.size == b.size)
        return a.indices.sumOf { kotlin.math.abs(a[it] - b[it]).toDouble() }.toFloat() / a.size
    }

    private const val ln2 = 0.6931472f

    private fun fract(x: Float): Float = x - floor(x)
}
