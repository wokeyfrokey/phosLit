package com.phoslit.app

import com.phoslit.app.core.CubeLut
import com.phoslit.app.core.LookParams
import com.phoslit.app.core.ToneCurveMath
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

    /** GLSL rgbHue: degrees 0..360, or -1 for achromatic pixels. */
    fun rgbHue(c: FloatArray): Float {
        val mx = max(c[0], max(c[1], c[2]))
        val mn = min(c[0], min(c[1], c[2]))
        val d = mx - mn
        if (d < 1e-5f) return -1f
        val h = when (mx) {
            c[0] -> ((c[1] - c[2]) / d).let { if (it < 0) it + 6 else it }
            c[1] -> (c[2] - c[0]) / d + 2f
            else -> (c[0] - c[1]) / d + 4f
        }
        return h * 60f
    }

    /** GLSL hueToRgb (unit rgb hex cone at hue degrees; 0=red, matches rgbHue). */
    fun hueToRgb(hueDeg: Float): FloatArray {
        val base = floatArrayOf(0f, 4f, 2f)
        val k = FloatArray(3) { mod(base[it] + hueDeg / 60f, 6f) }
        return FloatArray(3) { kotlin.math.abs(k[it] - 3f) - 1f }
            .map { it.coerceIn(0f, 1f) }
            .toFloatArray()
    }

    /** GLSL hsv2rgb: hue degrees, sat 0..1, val 0..1. */
    fun hsv2rgb(hsv: FloatArray): FloatArray {
        val rgb = hueToRgb(hsv[0])
        return FloatArray(3) { hsv[2] * (1f + (rgb[it] - 1f) * hsv[1]) }
    }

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
     *
     * [pixelScale] mirrors the GLSL uPixelScale uniform: (w/minSide, h/minSide)
     * of the rendered frame; (1, 1) reproduces the historical square-frame math
     * exactly. Grain lattices, vignette geometry and CA radius all run through it.
     * (Chromatic aberration itself is a sampling shift: identical taps on flat
     * synthetic ramps, so it is a documented no-op in this mirror.)
     */
    fun render(
        input: FloatArray,
        look: LookParams,
        lut: CubeLut?,
        uv: FloatArray,
        time: Float,
        pixelScale: FloatArray = DEFAULT_PIXEL_SCALE
    ): FloatArray {
        val psx = pixelScale[0]
        val psy = pixelScale[1]
        val l = look.clamped()
        val c = input.copyOf()

        // 0b) Coupled push/pull chemistry — mirrors the shader's eff* derivation exactly.
        val push = l.pushPull
        val effExposureEv = l.exposureEv + push * 0.35f
        val effContrast = l.contrast * (1f + push * 0.14f)
        val effGrainSize = l.grainSize * (1f + maxOf(push, 0f) * 0.25f)
        val effGrain = l.grain + maxOf(push, 0f) * 0.05f
        val effRolloff = l.highlightRolloff * (1f + push * 0.18f)

        // 2) Basic tone (identical order to the shader).
        val ev = exp(effExposureEv * ln2)
        c[0] *= ev; c[1] *= ev; c[2] *= ev
        c[0] += l.brightness; c[1] += l.brightness; c[2] += l.brightness
        c[0] *= 1f + l.warmth * 0.15f
        c[2] *= 1f - l.warmth * 0.15f
        if (kotlin.math.abs(l.tint) > 0.001f) {
            c[0] *= 1f + l.tint * 0.07f
            c[2] *= 1f + l.tint * 0.07f
            c[1] *= 1f - l.tint * 0.14f
        }
        for (i in 0..2) c[i] = (c[i] - 0.5f) * effContrast + 0.5f
        val toneLuma = luma(floatArrayOf(c[0].coerceIn(0f, 1f), c[1].coerceIn(0f, 1f), c[2].coerceIn(0f, 1f)))
        val hiMask = smooth(0.5f, 1.0f, toneLuma)
        val shMask = 1f - smooth(0f, 0.5f, toneLuma)
        val toneBoost = l.highlights * 0.35f * hiMask + l.shadows * 0.45f * shMask
        for (i in 0..2) c[i] = (c[i] * (1f + toneBoost)).coerceIn(0f, 1f)

        // 2a) Whites / Blacks (masked additive, beyond Highlights/Shadows).
        if (kotlin.math.abs(l.whites) > 0.001f) {
            val wAdd = l.whites * 0.35f * smooth(0.5f, 1.0f, toneLuma)
            for (i in 0..2) c[i] += wAdd
        }
        if (kotlin.math.abs(l.blacks) > 0.001f) {
            val wbLuma = luma(floatArrayOf(c[0].coerceIn(0f, 1f), c[1].coerceIn(0f, 1f), c[2].coerceIn(0f, 1f)))
            val bAdd = l.blacks * 0.35f * (1f - smooth(0f, 0.5f, wbLuma))
            for (i in 0..2) c[i] += bAdd
        }
        // Shader leaves whites/blacks unclamped here; the next active stage clamps.

        // 2a') Dehaze: veil lift/crush on the low-luma band.
        if (kotlin.math.abs(l.dehaze) > 0.001f) {
            val dhLuma = luma(c)
            val veil = 1f - smooth(0f, 0.65f, dhLuma)
            for (i in 0..2) {
                c[i] = (c[i] * (1f + l.dehaze * 0.25f * veil) - l.dehaze * 0.10f * veil).coerceIn(0f, 1f)
            }
        }

        // 2a'') Clarity mirrors the (color - lowFreq) detail gain; the same uniform-field
        //       approximation as the glow header makes lowFreq == color, so it is a
        //       documented no-op for flat synthetic ramps and intentionally skipped.

        // 2a''') Pushed shadow-toe olive drift (pushes only, masked below 0.4 luma).
        if (l.pushPull > 0.001f) {
            val ppLuma = luma(floatArrayOf(c[0].coerceIn(0f, 1f), c[1].coerceIn(0f, 1f), c[2].coerceIn(0f, 1f)))
            val ppToe = 1f - smooth(0f, 0.4f, ppLuma)
            c[0] += -0.032f * l.pushPull * ppToe
            c[1] += 0.022f * l.pushPull * ppToe
            c[2] += -0.012f * l.pushPull * ppToe
        }

        // 2b) Tone curves: per-channel splines first, then the luma curve as a
        //     hue-preserving gain (linear ramp sampling == spline evaluation here).
        if (!l.isCurveIdentity()) {
            val pR = ToneCurveMath.sanitize(l.curveRed)
            val pG = ToneCurveMath.sanitize(l.curveGreen)
            val pB = ToneCurveMath.sanitize(l.curveBlue)
            val pL = ToneCurveMath.sanitize(l.curveLuma)
            c[0] = ToneCurveMath.evaluate(pR, c[0])
            c[1] = ToneCurveMath.evaluate(pG, c[1])
            c[2] = ToneCurveMath.evaluate(pB, c[2])
            val curLuma = max(luma(c), 1e-4f)
            val curvedLuma = ToneCurveMath.evaluate(pL, curLuma)
            val gain = curvedLuma / curLuma
            for (i in 0..2) c[i] = (c[i] * gain).coerceIn(0f, 1f)
        }

        // 3) Linear-space HDR glow (uniform-field mirror of the 3-level blur pyramid).
        val baseLin = floatArrayOf(
            max(c[0], 0f).pow(2.2f),
            max(c[1], 0f).pow(2.2f),
            max(c[2], 0f).pow(2.2f)
        )
        if (l.halation > 0.001f || l.bloom > 0.001f) {
            val exposedR = max(input[0] * 2f.pow(effExposureEv), 0f).pow(2.2f)
            val exposedG = max(input[1] * 2f.pow(effExposureEv), 0f).pow(2.2f)
            val exposedB = max(input[2] * 2f.pow(effExposureEv), 0f).pow(2.2f)
            val knee = smooth(0.30f, 0.90f, luma(floatArrayOf(exposedR, exposedG, exposedB)))
            val gR = exposedR * knee
            val gG = exposedG * knee
            val gB = exposedB * knee
            val glowBaseLuma = luma(
                floatArrayOf(c[0].coerceIn(0f, 1f), c[1].coerceIn(0f, 1f), c[2].coerceIn(0f, 1f))
            )
            val scatter = 1f + (0.35f - 1f) * smooth(0.65f, 1.0f, glowBaseLuma)
            if (l.halation > 0.001f && l.halationContrast > 0.001f) {
                val glowL = luma(floatArrayOf(gR, gG, gB))
                val baseL = luma(baseLin)
                val edgeDiff = ((glowL - baseL) * 2.5f + 0.15f).coerceIn(0f, 1f)
                val haloGate = 1f + (edgeDiff - 1f) * l.halationContrast
                val coreMul = l.halation * 1.45f * haloGate * scatter
                val wideMul = l.halation * (0.45f + l.halationContrast * 0.95f) * scatter
                baseLin[0] += gR * (1.0f * coreMul + 0.95f * wideMul)
                baseLin[1] += gG * (0.24f * coreMul + 0.10f * wideMul)
                baseLin[2] += gB * (0.04f * coreMul + 0.03f * wideMul)
            } else if (l.halation > 0.001f) {
                val mul = 1.20f * l.halation * 1.45f * scatter
                baseLin[0] += gR * 1.0f * mul
                baseLin[1] += gG * 0.24f * mul
                baseLin[2] += gB * 0.04f * mul
            }
            if (l.bloom > 0.001f) {
                val bm = l.bloom * 0.65f * scatter
                baseLin[0] += gR * bm
                baseLin[1] += gG * bm
                baseLin[2] += gB * bm
            }
        }

        // 3b) Filmic highlight shoulder (strictly compressing, C1-continuous at 0.65).
        val preR = max(baseLin[0], 0f).pow(1f / 2.2f)
        val preG = max(baseLin[1], 0f).pow(1f / 2.2f)
        val preB = max(baseLin[2], 0f).pow(1f / 2.2f)
        c[0] = preR; c[1] = preG; c[2] = preB
        if (effRolloff > 0.001f) {
            val shoulderLuma = luma(c)
            if (shoulderLuma > 0.65f) {
                val excess = shoulderLuma - 0.65f
                val a = effRolloff * 0.85f
                val compressed = excess / (1f + 2f * a * excess)
                val targetLuma = 0.65f + compressed
                val gain = targetLuma / max(shoulderLuma, 1e-4f)
                c[0] *= gain; c[1] *= gain; c[2] *= gain
                val delta = shoulderLuma - targetLuma
                val warmAmt = delta * 0.25f
                c[0] += 0.008f * warmAmt
                c[1] += 0.003f * warmAmt
            }
        }
        for (i in 0..2) c[i] = c[i].coerceIn(0f, 1f)

        // 4) 3D LUT mix.
        if (lut != null) {
            val graded = sampleLut(lut, c)
            for (i in 0..2) c[i] = c[i] + (graded[i] - c[i]) * l.intensity
        }

        // 4b) Color suite AFTER the LUT (mirrors the shader stage order exactly).
        if (kotlin.math.abs(l.vibrance) > 0.001f) {
            val mx = max(c[0], max(c[1], c[2]))
            val mn = min(c[0], min(c[1], c[2]))
            val sat = mx - mn
            val vibLuma = luma(floatArrayOf(c[0].coerceIn(0f, 1f), c[1].coerceIn(0f, 1f), c[2].coerceIn(0f, 1f)))
            val hue = rgbHue(c)
            val skin = (1f - smooth(0f, 26f, kotlin.math.abs(hue - 28f))) *
                smooth(0.08f, 0.20f, sat) * (1f - smooth(0.45f, 0.75f, sat))
            val gain = l.vibrance * (1f - smooth(0.1f, 0.6f, sat) * 0.85f) * (1f - 0.55f * skin)
            val mul = (1f + gain).coerceIn(0f, 2.2f)
            for (i in 0..2) c[i] = vibLuma + (c[i] - vibLuma) * mul
        }

        if (kotlin.math.abs(l.saturation - 1f) > 0.001f) {
            val satLuma = luma(floatArrayOf(c[0].coerceIn(0f, 1f), c[1].coerceIn(0f, 1f), c[2].coerceIn(0f, 1f)))
            for (i in 0..2) c[i] = satLuma + (c[i] - satLuma) * l.saturation
        }

        if (!l.isHslNeutral()) {
            val hue = rgbHue(c)
            if (hue >= 0f) {
                val origLuma = luma(floatArrayOf(c[0].coerceIn(0f, 1f), c[1].coerceIn(0f, 1f), c[2].coerceIn(0f, 1f)))
                val mx = max(c[0], max(c[1], c[2]))
                val mn = min(c[0], min(c[1], c[2]))
                val chroma = mx - mn
                val wArr = FloatArray(8)
                var wSum = 0f
                for (i in 0 until 8) {
                    val center = i * 45f
                    var dist = kotlin.math.abs(hue - center)
                    dist = min(dist, 360f - dist)
                    val w = 1f - smooth(15f, 37.5f, dist)
                    wArr[i] = w
                    wSum += w
                }
                val invWSum = if (wSum > 1f) 1f / wSum else 1f
                var hueShift = 0f
                var satMul = 1f
                var lumShift = 0f
                for (i in 0 until 8) {
                    val wn = wArr[i] * invWSum
                    hueShift += l.hslHue.getOrElse(i) { 0f } * 30f * wn
                    satMul += l.hslSat.getOrElse(i) { 0f } * wn
                    lumShift += l.hslLum.getOrElse(i) { 0f } * 0.30f * wn
                }
                val s = chroma / max(mx, 1e-4f)
                val newHue = mod(hue + hueShift, 360f)
                val newS = (s * satMul.coerceIn(0f, 2.5f)).coerceIn(0f, 1f)
                val rgb = hsv2rgb(floatArrayOf(newHue, newS, mx))
                val shiftedLuma = max(luma(rgb), 1e-4f)
                val targetLuma = (origLuma * (1f + lumShift)).coerceIn(0f, 1f)
                val gain = targetLuma / shiftedLuma
                c[0] = (rgb[0] * gain).coerceIn(0f, 1f)
                c[1] = (rgb[1] * gain).coerceIn(0f, 1f)
                c[2] = (rgb[2] * gain).coerceIn(0f, 1f)
            }
        }

        if (!l.isSplitNeutral()) {
            val splitLuma = luma(floatArrayOf(c[0].coerceIn(0f, 1f), c[1].coerceIn(0f, 1f), c[2].coerceIn(0f, 1f)))
            val bal = l.splitBalance * 0.20f
            val splitShMask = 1f - smooth(0.25f - bal, 0.60f - bal, splitLuma)
            val splitHiMask = smooth(0.40f + bal, 0.75f + bal, splitLuma)
            if (l.splitShadowSat > 0.001f) {
                val tint = hsv2rgb(floatArrayOf(l.splitShadowHue, 1f, 1f))
                    .let { floatArrayOf(it[0] * l.splitShadowSat, it[1] * l.splitShadowSat, it[2] * l.splitShadowSat) }
                val cast = tint[0] * 0.2126f + tint[1] * 0.7152f + tint[2] * 0.0722f
                for (i in 0..2) c[i] += (tint[i] - cast) * splitShMask * 0.55f
            }
            if (l.splitHighlightSat > 0.001f) {
                val tint = hsv2rgb(floatArrayOf(l.splitHighlightHue, 1f, 1f))
                    .let { floatArrayOf(it[0] * l.splitHighlightSat, it[1] * l.splitHighlightSat, it[2] * l.splitHighlightSat) }
                val cast = tint[0] * 0.2126f + tint[1] * 0.7152f + tint[2] * 0.0722f
                for (i in 0..2) c[i] += (tint[i] - cast) * splitHiMask * 0.55f
            }
            for (i in 0..2) c[i] = c[i].coerceIn(0f, 1f)
        }

        // 5) Organic grain + independent shadow-weighted silver-halide clumping.
        if (effGrain > 0.001f || l.grainClump > 0.001f) {
            val gl = luma(floatArrayOf(c[0].coerceIn(0f, 1f), c[1].coerceIn(0f, 1f), c[2].coerceIn(0f, 1f)))
            var delta = 0f
            if (effGrain > 0.001f) {
                val gx = floor(uv[0] * psx * (520f / effGrainSize))
                val gy = floor(uv[1] * psy * (520f / effGrainSize))
                val seed = fract(time) * 257f
                val n = hash12(gx + seed, gy + seed) - 0.5f
                val w = 0.25f + 3f * gl * (1f - gl)
                delta += n * effGrain * w * 0.48f
            }
            if (l.grainClump > 0.001f) {
                val cx = floor(uv[0] * psx * (210f / effGrainSize)) + 31.7f
                val cy = floor(uv[1] * psy * (210f / effGrainSize)) + 57.1f
                val cseed = fract(time) * 91f
                val nc = hash12(cx + cseed, cy + cseed) - 0.5f
                val shadowBias = 1f - smooth(0f, 0.65f, gl)
                val clumpAmp = max(effGrain, 0.16f) * (0.25f + 0.75f * shadowBias * shadowBias)
                delta += nc * l.grainClump * clumpAmp * 0.42f
            }
            for (i in 0..2) c[i] += delta
        }

        // 5b) RGB dye-cloud grain (pixel-square lattice, mirrors the GLSL).
        if (l.colorGrain > 0.001f) {
            val dx = floor(uv[0] * psx * (500f / effGrainSize))
            val dy = floor(uv[1] * psy * (500f / effGrainSize))
            val seed = fract(time) * 257f
            val nr = hash12(dx + seed, dy + seed) - 0.5f
            val ng = hash12(dx + seed + 31.7f, dy + seed + 11.3f) - 0.5f
            val nb = hash12(dx + seed + 57.1f, dy + seed + 91.7f) - 0.5f
            val dl = luma(floatArrayOf(c[0].coerceIn(0f, 1f), c[1].coerceIn(0f, 1f), c[2].coerceIn(0f, 1f)))
            val w = 0.30f + 2f * dl * (1f - dl) + 0.55f * (1f - dl)
            c[0] += nr * l.colorGrain * w * 0.32f
            c[1] += ng * 0.55f * l.colorGrain * w * 0.32f
            c[2] += nb * (1.25f + (1f - dl) * 0.5f) * l.colorGrain * w * 0.32f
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
            val lift = l.blackFloor * 0.15f * toe * toe
            c[0] += lift
            c[1] += lift * 0.985f
            c[2] += lift * 0.965f
        }

        // 6) Matte fade + print-paper Dmax floor (channel-skewed, toe-only).
        if (l.fade > 0.001f || l.paperDmaxTint > 0.001f) {
            val dmaxLuma = luma(floatArrayOf(c[0].coerceIn(0f, 1f), c[1].coerceIn(0f, 1f), c[2].coerceIn(0f, 1f)))
            val dmaxToe = 1f - smooth(0f, 0.35f, dmaxLuma)
            c[0] = c[0] * (1f - l.fade * 0.24f) + l.fade * 0.16f + 0.060f * l.paperDmaxTint * dmaxToe
            c[1] = c[1] * (1f - l.fade * 0.24f) + l.fade * 0.16f + 0.075f * l.paperDmaxTint * dmaxToe
            c[2] = c[2] * (1f - l.fade * 0.24f) + l.fade * 0.16f + 0.088f * l.paperDmaxTint * dmaxToe
        }

        // 7) Vignette (aspect-corrected circle + cat-eye eccentricity, mirrors GLSL:
        //    square-pixel distance normalized by the frame corner, so nd == distSq/0.5
        //    on square frames == exact pre-correction math).
        if (l.vignette > 0.001f) {
            val dx = (uv[0] - 0.5f) * psx * (1f + 0.12f * l.cornerSoftness)
            val dy = (uv[1] - 0.5f) * psy * (1f - 0.08f * l.cornerSoftness)
            val distSq = dx * dx + dy * dy
            val cornerSq = max(0.25f * (psx * psx + psy * psy), 1e-4f)
            val nd = distSq / cornerSq
            val vigFall = nd * l.vignette * 1.2f + l.cornerSoftness * nd * nd * 0.45f
            val vig = (1f - vigFall).coerceIn(0f, 1f)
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

    /** Neutral square-frame uPixelScale: render() reproduces historical math. */
    val DEFAULT_PIXEL_SCALE = floatArrayOf(1f, 1f)

    private fun fract(x: Float): Float = x - floor(x)

    /** GLSL mod(x, y) = x - y * floor(x / y). */
    private fun mod(x: Float, y: Float): Float = x - y * floor(x / y)
}
