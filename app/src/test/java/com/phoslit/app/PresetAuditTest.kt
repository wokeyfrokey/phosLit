package com.phoslit.app

import com.phoslit.app.core.CubeLut
import com.phoslit.app.core.LookParams
import com.phoslit.app.lut.BuiltInFilmLuts
import com.phoslit.app.templates.FilmTemplate
import com.phoslit.app.templates.TemplateStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max

/**
 * Whole-catalog audit of every seeded stock (TemplateStore defaults + every
 * built-in generated LUT): numeric sanity of the 33³ tables, plus a Markdown
 * metrics report per stock — black floor, mid-gray cast, highlight clipping,
 * ramp step continuity and pairwise separation — so tone drift is visible in
 * CI output, not just in pass/fail booleans.
 */
class PresetAuditTest {

    private val uvCenter = floatArrayOf(0.5f, 0.5f)
    private val seedTime = 11.7f

    private val sky = floatArrayOf(0.40f, 0.55f, 0.80f)
    private val patches = arrayOf(
        floatArrayOf(0.10f, 0.10f, 0.10f), floatArrayOf(0.30f, 0.30f, 0.30f),
        floatArrayOf(0.50f, 0.50f, 0.50f), floatArrayOf(0.70f, 0.70f, 0.70f),
        floatArrayOf(0.90f, 0.90f, 0.90f), floatArrayOf(1f, 1f, 1f),
        floatArrayOf(0.75f, 0.55f, 0.45f), floatArrayOf(0.40f, 0.55f, 0.80f),
        floatArrayOf(0.35f, 0.50f, 0.30f), floatArrayOf(0.85f, 0.35f, 0.25f),
        floatArrayOf(0.30f, 0.65f, 0.70f), floatArrayOf(0.70f, 0.30f, 0.60f)
    )

    private fun resolveLut(template: FilmTemplate): CubeLut? {
        val name = template.lutFileName ?: return null
        if (!BuiltInFilmLuts.isBuiltin(name)) return null
        return runBlocking { BuiltInFilmLuts.get(BuiltInFilmLuts.keyOf(name)) }
    }

    /** Tone metrics exclude stochastic finish (grain/dye/leak) for determinism. */
    private fun cleanLook(template: FilmTemplate): LookParams =
        template.toLookParams().copy(grain = 0f, colorGrain = 0f, lightLeak = 0f)

    private class Row(
        val name: String,
        val blackFloor: Float,
        val castR: Float, val castG: Float, val castB: Float,
        val clipPct: Float,
        val jumpNeutral: Float,
        val jumpSky: Float,
        val lutOk: Boolean
    )

    @Test
    fun fullCatalogAuditReportsAndGuardsNumerics() {
        val templates = TemplateStore.BuiltinPresets.all()
        assertTrue("catalog empty", templates.isNotEmpty())
        val rows = templates.map { it.audit() }

        // ---- Hard gates ----
        val offenders = StringBuilder()
        for (r in rows) {
            if (!r.lutOk) offenders.append("  LUT table NaN/out-of-range: ${r.name}\n")
            if (r.blackFloor > 0.28f) offenders.append("  milky black: ${r.name} (${r.blackFloor})\n")
        }
        assertTrue("hard numeric violations:\n$offenders", offenders.isEmpty())

        // ---- Markdown report ----
        val sb = StringBuilder()
        sb.append("\n## phosLit Preset Audit (").append(rows.size).append(" stocks)\n\n")
        sb.append("| Stock | BlackFloor | MidGray Cast (ΔR,ΔG,ΔB) | HiClip% (0.85-1.0) | MaxStep neutral | MaxStep sky | Flags |\n")
        sb.append("|---|---|---|---|---|---|---|\n")
        for (r in rows) {
            val flags = ArrayList<String>()
            if (r.blackFloor > 0.08f) flags.add("washout>")
            if (r.clipPct > 25f) flags.add("hiclip>")
            if (max(r.jumpNeutral, r.jumpSky) > 0.025f) flags.add("steep>")
            sb.append("| ").append(r.name)
                .append(" | ").append("%.4f".format(r.blackFloor))
                .append(" | ").append("%+.4f %+.4f %+.4f".format(r.castR, r.castG, r.castB))
                .append(" | ").append("%.1f%%".format(r.clipPct))
                .append(" | ").append("%.4f".format(r.jumpNeutral))
                .append(" | ").append("%.4f".format(r.jumpSky))
                .append(" | ").append(if (flags.isEmpty()) "—" else flags.joinToString(" "))
                .append(" |\n")
        }

        // ---- Pairwise separation matrix over the 12-patch fingerprint ----
        // Tone-only fingerprint: chroma/tone response WITHOUT stochastic finish
        // (grain/leak). Clustering here is a design smell, not a shipping bug —
        // many stocks separate primarily through their grain signature — so it
        // only REPORTS flags. The hard gate mirrors the ship metric below.
        val tonePrints = templates.map { t ->
            val lut = resolveLut(t)
            patches.flatMap {
                FilmMath.render(it, cleanLook(t), lut, uvCenter, seedTime).toList()
            }.toFloatArray()
        }
        sb.append("\n### Closest tone pairs (grain-free 12-patch distance, flag < 0.05)\n\n")
        var close = 0
        for (i in templates.indices) for (j in i + 1 until templates.size) {
            val d = FilmMath.rampDistance(tonePrints[i], tonePrints[j])
            if (d < 0.05f) {
                sb.append("- ").append(templates[i].name).append(" vs ").append(templates[j].name)
                    .append(": ").append("%.4f".format(d)).append(if (d < 0.03f) " ⚠️ tone" else " ·")
                    .append('\n')
                close++
            }
        }
        if (close == 0) sb.append("- none below 0.05 — catalog fully separated on tone alone\n")

        // Hard guard on the shipped fingerprint (full look params, grain
        // included): catches near-duplicate stocks. The authoritative ship
        // gate lives in FilmPipelineAuditTest.presetsRemainDistinct (0.030 on
        // its 10-patch metric); this 12-patch view only blocks true clones.
        val shipPrints = templates.map { t ->
            val lut = resolveLut(t)
            patches.flatMap {
                FilmMath.render(it, t.toLookParams(), lut, uvCenter, seedTime).toList()
            }.toFloatArray()
        }
        var minD = Float.MAX_VALUE
        var minPair = ""
        for (i in templates.indices) for (j in i + 1 until templates.size) {
            val d = FilmMath.rampDistance(shipPrints[i], shipPrints[j])
            if (d < minD) { minD = d; minPair = "${templates[i].name} vs ${templates[j].name}" }
        }
        sb.append("\nShipped-fingerprint separation: min=").append("%.4f".format(minD))
            .append(" (").append(minPair).append(")\n")
        println(sb)
        assertTrue("preset fingerprints are clones ($minD, $minPair)", minD >= 0.02f)
    }

    private fun FilmTemplate.audit(): Row {
        val look = cleanLook(this)
        val lut = resolveLut(this)
        var lutOk = true
        if (lut != null) {
            val data = lut.data.duplicate()
            data.position(0)
            while (data.hasRemaining()) {
                val v = data.get()
                if (v.isNaN() || v.isInfinite() || v < 0f || v > 1f) { lutOk = false; break }
            }
        }

        val black = FilmMath.luma(FilmMath.render(floatArrayOf(0.02f, 0.02f, 0.02f), look, lut, uvCenter, seedTime))

        val mid = FilmMath.render(floatArrayOf(0.5f, 0.5f, 0.5f), look, lut, uvCenter, seedTime)
        val midLuma = FilmMath.luma(mid)

        var clip = 0
        var total = 0
        // NOTE: the CPU mirror renders glow/bloom as a flat-field add (no spatial
        // blur), so this metric measures the deterministic tone pipeline (LUT +
        // curves + filmic shoulder). Stocks whose LUT itself maps the top band to
        // white (cross-process blow-out) legitimately clip here.
        var i = 0
        while (i <= 30) {
            val v = 0.85f + 0.15f * i / 30f
            val out = FilmMath.luma(FilmMath.render(floatArrayOf(v, v, v), look, lut, uvCenter, seedTime))
            if (out >= 0.995f) clip++
            total++
            i++
        }

        val jumpNeutral = maxStep(floatArrayOf(1f, 1f, 1f), look, lut)
        val jumpSky = maxStep(sky, look, lut)
        return Row(name, black, mid[0] - midLuma, mid[1] - midLuma, mid[2] - midLuma,
            100f * clip / total, jumpNeutral, jumpSky, lutOk)
    }

    /** Largest adjacent-channel jump over a 256-step ramp along [direction]. */
    private fun maxStep(direction: FloatArray, look: LookParams, lut: CubeLut?): Float {
        var prev: FloatArray? = null
        var maxJump = 0f
        for (s in 0..255) {
            val k = s / 255f
            val patch = FloatArray(3) { direction[it] * k }
            val out = FilmMath.render(patch, look, lut, uvCenter, seedTime)
            prev?.let { p ->
                for (ch in 0..2) maxJump = max(maxJump, abs(out[ch] - p[ch]))
            }
            prev = out
        }
        return maxJump
    }
}
