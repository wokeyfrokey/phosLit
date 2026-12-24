package com.phoslit.app.core

import kotlin.math.max
import kotlin.math.min

/**
 * Monotone cubic spline (Fritsch-Carlson) shared by the tone-curve editor UI and
 * the GPU curve ramp bake. Because LutRenderer and OffscreenFilmBaker both call
 * [bakeRamp] with the same points, the live preview and the baked print stay 1:1
 * with each other AND with the curve the user drew — no GLSL spline needed.
 */
object ToneCurveMath {

    const val RAMP_SIZE = 256

    /** Identity diagonal [(0,0), (1,1)]. */
    fun isIdentity(points: FloatArray): Boolean =
        points.size == 4 && points[0] == 0f && points[1] == 0f && points[2] == 1f && points[3] == 1f

    /**
     * Normalizes raw editor points: sorted by x, strictly increasing x (nudge ties),
     * y clamped to 0..1, endpoints pinned to x=0 and x=1 (missing ones interpolated
     * from the nearest control point), at most MAX_POINTS-2 interior points.
     */
    fun sanitize(points: FloatArray): FloatArray {
        if (points.size < 4 || points.size % 2 != 0) return floatArrayOf(0f, 0f, 1f, 1f)
        val pairs = ArrayList<Pair<Float, Float>>(points.size / 2)
        var i = 0
        while (i + 1 < points.size && pairs.size < MAX_POINTS) {
            val x = points[i]
            val y = points[i + 1]
            // NaN survives coerceIn; drop hostile control points outright so a
            // corrupt curve can never poison a uniform.
            if (!x.isNaN() && !y.isNaN()) pairs += x.coerceIn(0f, 1f) to y.coerceIn(0f, 1f)
            i += 2
        }
        if (pairs.size < 2) return floatArrayOf(0f, 0f, 1f, 1f)
        pairs.sortBy { it.first }
        // Enforce strictly increasing x.
        for (j in 1 until pairs.size) {
            if (pairs[j].first <= pairs[j - 1].first) {
                pairs[j] = min(pairs[j - 1].first + MIN_DX, 1f) to pairs[j].second
            }
        }
        val out = FloatArray(pairs.size * 2)
        pairs.forEachIndexed { j, (x, y) ->
            out[j * 2] = if (j == 0) 0f else if (j == pairs.lastIndex) 1f else x
            out[j * 2 + 1] = y
        }
        return out
    }

    /** Evaluate the monotone cubic through [points] (already [sanitize]d) at [x]. */
    fun evaluate(points: FloatArray, x: Float): Float {
        val n = points.size / 2
        if (n < 2) return x
        val cx = FloatArray(n)
        val cy = FloatArray(n)
        for (i in 0 until n) {
            cx[i] = points[i * 2]
            cy[i] = points[i * 2 + 1]
        }
        val xi = x.coerceIn(0f, 1f)
        if (xi <= cx[0]) return cy[0]
        if (xi >= cx[n - 1]) return cy[n - 1]

        // Secant slopes.
        val delta = FloatArray(n - 1)
        for (i in 0 until n - 1) {
            delta[i] = (cy[i + 1] - cy[i]) / max(cx[i + 1] - cx[i], 1e-6f)
        }
        // Fritsch-Carlson tangents.
        val m = FloatArray(n)
        m[0] = delta[0]
        m[n - 1] = delta[n - 2]
        for (i in 1 until n - 1) {
            m[i] = if (delta[i - 1] * delta[i] <= 0f) 0f
            else (delta[i - 1] + delta[i]) / 2f
        }
        for (i in 0 until n - 1) {
            if (delta[i] == 0f) {
                m[i] = 0f
                m[i + 1] = 0f
                continue
            }
            val alpha = m[i] / delta[i]
            val beta = m[i + 1] / delta[i]
            val hyp = alpha * alpha + beta * beta
            if (hyp > 9f) {
                val tau = 3f / kotlin.math.sqrt(hyp)
                m[i] = tau * alpha * delta[i]
                m[i + 1] = tau * beta * delta[i]
            }
        }
        // Locate segment.
        var seg = 0
        while (seg < n - 2 && xi > cx[seg + 1]) seg++
        val h = max(cx[seg + 1] - cx[seg], 1e-6f)
        val t = (xi - cx[seg]) / h
        val t2 = t * t
        val t3 = t2 * t
        val y = (2f * t3 - 3f * t2 + 1f) * cy[seg] +
            (t3 - 2f * t2 + t) * h * m[seg] +
            (-2f * t3 + 3f * t2) * cy[seg + 1] +
            (t3 - t2) * h * m[seg + 1]
        return y.coerceIn(0f, 1f)
    }

    /**
     * Bake one channel's spline into [RAMP_SIZE] linear values. The GPU consumes all
     * four channels packed as RGBA float data (see [bakeCurveRamp]).
     */
    fun bakeChannel(points: FloatArray, out: FloatArray, offset: Int) {
        require(out.size - offset >= RAMP_SIZE)
        val p = sanitize(points)
        for (i in 0 until RAMP_SIZE) {
            out[offset + i] = evaluate(p, i / (RAMP_SIZE - 1).toFloat())
        }
    }

    /**
     * Pack Luma/R/G/B curves into a 256x1 RGBA float array (1024 floats), the exact
     * texture both the viewfinder and the baker upload. Identity detection lets the
     * caller skip the texture unit entirely for the fast path.
     */
    fun bakeCurveRamp(
        luma: FloatArray,
        red: FloatArray,
        green: FloatArray,
        blue: FloatArray
    ): FloatArray {
        val ramp = FloatArray(RAMP_SIZE * 4)
        // RGBA interleaved: per texel r=luma ramp, g=red ramp, b=green ramp, a=blue ramp.
        val r = FloatArray(RAMP_SIZE)
        val g = FloatArray(RAMP_SIZE)
        val b = FloatArray(RAMP_SIZE)
        val a = FloatArray(RAMP_SIZE)
        bakeChannel(luma, r, 0)
        bakeChannel(red, g, 0)
        bakeChannel(green, b, 0)
        bakeChannel(blue, a, 0)
        for (i in 0 until RAMP_SIZE) {
            ramp[i * 4] = r[i]
            ramp[i * 4 + 1] = g[i]
            ramp[i * 4 + 2] = b[i]
            ramp[i * 4 + 3] = a[i]
        }
        return ramp
    }

    /**
     * GL upload form: 256x1 RGBA8 bytes (value 0..1 -> 0..255). Both the viewfinder
     * and the baker upload exactly this array; FilmMath mirrors its linear sampling
     * so the JVM oracle stays honest.
     */
    fun bakeCurveRampBytes(
        luma: FloatArray,
        red: FloatArray,
        green: FloatArray,
        blue: FloatArray
    ): ByteArray {
        val ramp = bakeCurveRamp(luma, red, green, blue)
        val bytes = ByteArray(ramp.size)
        for (i in ramp.indices) {
            bytes[i] = (ramp[i] * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
        }
        return bytes
    }

    private const val MAX_POINTS = 12
    private const val MIN_DX = 0.008f
}
