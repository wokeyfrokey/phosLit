package com.phoslit.app.lut

import com.phoslit.app.core.CubeLut
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.pow
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Eight curated, trademark-free cinematic color recipes generated purely in code
 * (no external assets). Each is a 33^3 3D LUT built on Dispatchers.Default and
 * cached, so switching presets never touches disk.
 *
 * Referenced from presets as lutFileName = "builtin:<key>" and resolved live in
 * the GLES composite shader exactly like an imported .cube.
 */
object BuiltInFilmLuts {

    const val PREFIX = "builtin:"
    private const val LUT_SIZE = 33

    private data class Recipe(val display: String, val transform: (FloatArray) -> Unit)

    fun isBuiltin(fileName: String?): Boolean = fileName?.startsWith(PREFIX) == true

    fun keyOf(fileName: String): String = fileName.removePrefix(PREFIX)

    /** Human-friendly label for badges / editor rows; null maps to Identity upstream. */
    fun displayLabel(fileName: String?): String? = when {
        fileName == null -> null
        isBuiltin(fileName) -> recipes[keyOf(fileName)]?.display ?: keyOf(fileName)
        else -> fileName.removeSuffix(".cube")
    }

    suspend fun get(key: String): CubeLut? = withContext(Dispatchers.Default) {
        cached[key]?.let { return@withContext it }
        if (!recipes.containsKey(key)) return@withContext null
        mutex.withLock {
            cached[key] ?: buildLut(key).also { cached[key] = it }
        }
    }

    private val cached = HashMap<String, CubeLut>()
    private val mutex = Mutex()

    private fun buildLut(key: String): CubeLut {
        val recipe = recipes.getValue(key)
        val total = LUT_SIZE * LUT_SIZE * LUT_SIZE * 3
        val buffer = ByteBuffer
            .allocateDirect(total * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()

        val rgb = FloatArray(3)
        val inv = 1.0f / (LUT_SIZE - 1)
        // Same red-fastest traversal as CubeLutParser / .cube files.
        for (bi in 0 until LUT_SIZE) {
            val b = bi * inv
            for (gi in 0 until LUT_SIZE) {
                val g = gi * inv
                for (ri in 0 until LUT_SIZE) {
                    rgb[0] = ri * inv
                    rgb[1] = g
                    rgb[2] = b
                    recipe.transform(rgb)
                    buffer.put(rgb[0].coerceIn(0f, 1f))
                    buffer.put(rgb[1].coerceIn(0f, 1f))
                    buffer.put(rgb[2].coerceIn(0f, 1f))
                }
            }
        }
        buffer.position(0)
        return CubeLut(title = recipe.display, size = LUT_SIZE, data = buffer)
    }

    // ---------- Shared color math ----------

    private fun smooth(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun luma(r: Float, g: Float, b: Float): Float =
        0.2126f * r + 0.7152f * g + 0.0722f * b

    /** Symmetric contrast pivot around `pivot`. */
    private fun sCurve(x: Float, amount: Float, pivot: Float = 0.5f): Float =
        (x - pivot) * (1f + amount) + pivot

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    // ---------- The curated moods ----------

    private val recipes: Map<String, Recipe> = linkedMapOf(
        // Overcast bus-stop cinema: emerald-pine greens, slate-teal shadows,
        // creamy warm-yellow highlights, gentle cinematic S-curve.
        "jade_transit" to Recipe("Jade Transit") { c ->
            var r = c[0]; var g = c[1]; var b = c[2]
            val l = luma(r, g, b)
            val lowW = 1f - smooth(0.05f, 0.38f, l)
            val hiW = smooth(0.58f, 0.95f, l)
            // Cool slate-teal shadows — pushed: neutrals must read blue-green, not grey.
            r -= 0.034f * lowW; g += 0.038f * lowW; b += 0.062f * lowW
            // Deepen existing greens into rich emerald-pine.
            val greenDom = smooth(0.02f, 0.12f, g - maxOf(r, b))
            g += 0.060f * greenDom; r -= 0.026f * greenDom
            // Warm cream nudges in the highlights (contrast against the teal toe).
            r += 0.046f * hiW; g += 0.030f * hiW; b -= 0.048f * hiW
            // Gentle cinematic contrast.
            c[0] = sCurve(r, 0.08f); c[1] = sCurve(g, 0.08f); c[2] = sCurve(b, 0.08f)
        },

        // Late-night elevator & shutter alley: fluorescent chartreuse midtones,
        // crushed teal-floored shadows, amber skin and red accents kept alive.
        "neon_fluor" to Recipe("Neon Fluor") { c ->
            var r = c[0]; var g = c[1]; var b = c[2]
            val l = luma(r, g, b)
            val midW = smooth(0.10f, 0.45f, l) * (1f - smooth(0.60f, 0.95f, l))
            val lowW = 1f - smooth(0.03f, 0.25f, l)
            val hiW = smooth(0.55f, 0.92f, l)
            // Moody fluorescent chartreuse in the mids — the stock's whole identity,
            // pushed hard enough that grey walls turn sickly-green under tube light.
            g += 0.105f * midW; r += 0.035f * midW; b -= 0.080f * midW
            // Crush deep shadows with a dark teal-green floor.
            r = r * (1f - 0.26f * lowW) + 0.008f * lowW
            g = g * (1f - 0.16f * lowW) + 0.030f * lowW
            b = b * (1f - 0.20f * lowW) + 0.014f * lowW
            // Preserve warm amber skin / flame highlights and cut through green
            // so deep reds stay vivid.
            val redDom = smooth(0.03f, 0.22f, r - maxOf(g, b))
            r += hiW * (0.020f + 0.050f * redDom)
            g += 0.015f * hiW
            b -= 0.035f * hiW * (0.5f + 0.5f * redDom)
            c[0] = sCurve(r, 0.06f); c[1] = sCurve(g, 0.06f); c[2] = sCurve(b, 0.06f)
        },

        // 90s photobook over concrete: punchy slide-film curve, deep cobalt
        // turquoise skies, warm golden-ochre highlights, clean deep blacks.
        "cobalt_98" to Recipe("Cobalt 98") { c ->
            var r = c[0]; var g = c[1]; var b = c[2]
            val l = luma(r, g, b)
            val hiW = smooth(0.60f, 0.98f, l)
            // Saturate and deepen blues into cobalt with a slight cyan shift.
            val blueDom = smooth(0.02f, 0.15f, b - maxOf(r, g))
            b += 0.060f * blueDom; g += 0.025f * blueDom; r -= 0.030f * blueDom
            // Warm golden highlights so concrete and skin pop against blue sky.
            r += 0.030f * hiW; g += 0.012f * hiW; b -= 0.020f * hiW
            // Slide-film punch with clean (not lifted) deep blacks.
            val toe = 0.85f
            r = if (r < 0.08f) r * toe else r
            g = if (g < 0.08f) g * toe else g
            b = if (b < 0.08f) b * toe else b
            c[0] = sCurve(r, 0.16f); c[1] = sCurve(g, 0.16f); c[2] = sCurve(b, 0.16f)
        },

        // Gritty highway cinema: bleach-bypass sage-olive neutrals with a
        // milky lifted floor, while crimson and red accents keep full pop.
        "overpass_bleach" to Recipe("Overpass Bleach") { c ->
            var r = c[0]; var g = c[1]; var b = c[2]
            val l = luma(r, g, b)
            // Blend toward (sage-olive tinted) luminance EXCEPT where red dominates.
            val redDom = r - maxOf(g, b)
            val preserve = smooth(0.08f, 0.28f, redDom)
            val desat = 0.45f * (1f - preserve)
            r = lerp(r, l * 1.01f, desat)
            g = lerp(g, l * 1.02f, desat)
            b = lerp(b, l * 0.90f, desat)
            // Milky lifted black floor + high midtone contrast.
            r = 0.04f + r * 0.96f
            g = 0.04f + g * 0.96f
            b = 0.04f + b * 0.96f
            c[0] = sCurve(r, 0.18f); c[1] = sCurve(g, 0.18f); c[2] = sCurve(b, 0.18f)
        },

        // Dusty truck cabin & coastal sedan: terracotta-amber midtones,
        // olive-teal shadows, teal-shifted water blues, creamy highlight shoulder.
        "rust_coast" to Recipe("Rust & Coast") { c ->
            var r = c[0]; var g = c[1]; var b = c[2]
            val l = luma(r, g, b)
            val midW = smooth(0.15f, 0.50f, l) * (1f - smooth(0.62f, 0.92f, l))
            val lowW = 1f - smooth(0.05f, 0.35f, l)
            // Warm terracotta/amber midtones.
            r += 0.050f * midW; g += 0.015f * midW; b -= 0.040f * midW
            // Deep olive-teal shadows.
            r -= 0.025f * lowW; g += 0.020f * lowW; b += 0.012f * lowW
            // Slight teal shift on blues for coastal water.
            val blueDom = smooth(0.02f, 0.14f, b - maxOf(r, g))
            g += 0.030f * blueDom; r -= 0.020f * blueDom
            // Soft nostalgic highlight shoulder roll-off + gentle contrast.
            r = sCurve(shoulder(r), 0.06f)
            g = sCurve(shoulder(g), 0.06f)
            b = sCurve(shoulder(b), 0.06f)
            c[0] = r; c[1] = g; c[2] = b
        },

        // Bright coastal crossing & urban afternoon: airy pastel-cyan skies,
        // creamy daylight, clean vermilion/yellow pops, light breezy contrast.
        "seaside_air" to Recipe("Seaside Air") { c ->
            var r = c[0]; var g = c[1]; var b = c[2]
            val l = luma(r, g, b)
            val lowW = 1f - smooth(0.05f, 0.30f, l)
            // Lifted shadows for an airy daylight base.
            r += 0.045f * lowW; g += 0.045f * lowW; b += 0.050f * lowW
            // Clean pastel-cyan shift wherever blues dominate.
            val blueDom = smooth(0.02f, 0.15f, b - maxOf(r, g))
            g += 0.040f * blueDom; b += 0.050f * blueDom; r -= 0.012f * blueDom
            // Keep reds/yellows crisp: small saturation push on red-dominant pixels.
            val redDom = smooth(0.03f, 0.18f, r - maxOf(g, b))
            r += 0.030f * redDom; g -= 0.015f * redDom; b -= 0.015f * redDom
            // Soft highlight compression, gentle luminance pivot, light contrast.
            r = sCurve(shoulder(r), 0.04f, 0.55f)
            g = sCurve(shoulder(g), 0.04f, 0.55f)
            b = sCurve(shoulder(b), 0.04f, 0.55f)
            c[0] = r; c[1] = g; c[2] = b
        },

        // Prestige indie-cinema 35mm print: restrained naturalism. Velvety lifted
        // shadows with a cool slate-olive undertone, warm natural skin tones,
        // muted foliage greens, and a soft mist-like highlight roll-off.
        "matinee_35" to Recipe("Matinee 35") { c ->
            var r = c[0]; var g = c[1]; var b = c[2]
            val l = luma(r, g, b)
            val lowW = (1f - l) * (1f - l)
            val hiW = smooth(0.55f, 0.95f, l)
            // Cool slate-olive shadow bias, weighted by squared shadow depth.
            r -= 0.015f * lowW; g += 0.015f * lowW; b += 0.025f * lowW
            // Mute harsh digital foliage greens.
            val greenDom = smooth(0.02f, 0.14f, g - maxOf(r, b))
            g -= 0.030f * greenDom
            // Restrained overall desaturation (~14% toward luminance), softened
            // where warm skin / amber dominance (r > b) so faces stay alive.
            val warm = smooth(0.0f, 0.12f, r - b)
            val desat = 0.14f * (1f - 0.6f * warm)
            r = lerp(r, l, desat); g = lerp(g, l, desat); b = lerp(b, l, desat)
            // Mist-like shoulder compression with a warm cream highlight tint.
            r = shoulder(r) + 0.025f * hiW
            g = shoulder(g) + 0.015f * hiW
            b = shoulder(b) - 0.020f * hiW
            // Subtle lifted black floor keeps shadows velvety, never crushed.
            r = 0.025f + r * 0.975f
            g = 0.025f + g * 0.975f
            b = 0.025f + b * 0.975f
            // Gentle S-curve for filmic separation with preserved shadow detail.
            c[0] = sCurve(r, 0.09f); c[1] = sCurve(g, 0.09f); c[2] = sCurve(b, 0.09f)
        },

        // 1970s-2000s family-album 4x6 print scan: color crossover instead of a
        // flat warm filter (amber-peach mids over green-cyan aging-neg shadows),
        // paper dynamic range with a dusty black floor, creamy shoulder, and
        // tamed modern neon so the frame reads photochemical, not digital.
        "shoebox_94" to Recipe("Shoebox 94") { c ->
            var r = c[0]; var g = c[1]; var b = c[2]
            val l = luma(r, g, b)
            // Cool green-cyan shadow cast from aged C-41 neg + minilab paper,
            // weighted by (1 - luma)^2.2 so it lives only in the deep tones.
            val shadowW = (1f - l).let { it * it * it.pow(0.2f) } // (1-l)^2.2
            r -= 0.012f * shadowW; g += 0.022f * shadowW; b += 0.018f * shadowW
            // Warm nostalgic amber midtones on a bell curve; skin, reds and
            // oranges ride the same bias so they stay rich and natural.
            val midW = 4f * l * (1f - l)
            r += 0.028f * midW; g += 0.008f * midW; b -= 0.024f * midW
            // Vintage gamut compression: ~12% global desaturation toward luma,
            // extra damping on hyper-modern digital greens/cyans (foliage, LEDs).
            val modernGreen = smooth(0.02f, 0.16f, g - maxOf(r, b)) +
                smooth(0.02f, 0.16f, (g + b) * 0.5f - r) * 0.5f
            val desat = 0.12f + 0.18f * modernGreen.coerceAtMost(1f)
            r = lerp(r, l, desat); g = lerp(g, l, desat); b = lerp(b, l, desat)
            // Paper highlight roll-off: punchy S-curve then a soft 0.88-1.0
            // shoulder tinted creamy off-white so whites never clip clinically.
            r = sCurve(r, 0.11f); g = sCurve(g, 0.11f); b = sCurve(b, 0.11f)
            r = printShoulder(r); g = printShoulder(g); b = printShoulder(b)
            val hiW = smooth(0.70f, 1.0f, l)
            r += 0.018f * hiW; g += 0.010f * hiW; b -= 0.015f * hiW
            // Slightly dusty paper black floor: 4x6 prints never hit #000000.
            r = 0.032f + r * 0.968f
            g = 0.032f + g * 0.968f
            b = 0.032f + b * 0.968f
            c[0] = r; c[1] = g; c[2] = b
        },

        // Bright mid-century storybook exterior: pastel robin's-egg skies,
        // clean soft pinks/reds, muted mint-sage greens, and butter-cream highs.
        "lobby_pastel" to Recipe("Lobby Pastel") { c ->
            var r = c[0]; var g = c[1]; var b = c[2]
            val l = luma(r, g, b)
            val shW = (1f - l) * (1f - l)
            val hiW = smooth(0.55f, 0.95f, l)
            // Sky blues smoothly toward pastel robin's-egg / cyan.
            val blueDom = smooth(0.02f, 0.18f, b - maxOf(r, g * 0.92f))
            g += 0.035f * blueDom; b += 0.030f * blueDom
            // Soft pinks/reds warmed and cleaned without clipping.
            val redDom = smooth(0.02f, 0.18f, r - maxOf(g, b * 0.92f))
            r += 0.030f * redDom; g += 0.008f * redDom; b += 0.012f * redDom
            // Harsh digital greens softened toward muted mint-sage.
            val greenDom = smooth(0.02f, 0.16f, g - maxOf(r, b))
            r += 0.015f * greenDom; g += 0.010f * greenDom; b += 0.018f * greenDom
            // Butter-yellow / warm ivory highlight roll-off.
            r += 0.030f * hiW; g += 0.024f * hiW; b -= 0.028f * hiW
            // Subtle teal-blue shadow bias over a warm-slate 0.028 floor.
            r -= 0.010f * shW; g += 0.015f * shW; b += 0.022f * shW
            r = 0.028f + r * 0.972f
            g = 0.028f + g * 0.972f
            b = 0.028f + b * 0.972f
            // Gentle, airy S-curve keeping pastels bright and open.
            c[0] = sCurve(r, 0.05f); c[1] = sCurve(g, 0.05f); c[2] = sCurve(b, 0.05f)
        },

        // Sun-baked ochre, vintage terracotta, and crisp turquoise daylight look.
        "yellow_train" to Recipe("Yellow Train") { c ->
            var r = c[0]; var g = c[1]; var b = c[2]
            val l = luma(r, g, b)
            val shW = (1f - l) * (1f - l)
            val midW = 4f * l * (1f - l)
            val hiW = smooth(0.58f, 0.96f, l)
            // Mustard-ochre / goldenrod warmth across yellows and bright neutrals.
            val yellowW = smooth(0.02f, 0.18f, minOf(r, g) - b) + 0.35f * midW
            r += 0.045f * yellowW.coerceAtMost(1f)
            g += 0.032f * yellowW.coerceAtMost(1f)
            b -= 0.048f * yellowW.coerceAtMost(1f)
            // Blues smoothly pushed toward rich vintage turquoise.
            val blueDom = smooth(0.02f, 0.18f, b - maxOf(r, g * 0.90f))
            g += 0.040f * blueDom; b += 0.025f * blueDom
            // Punchy, coral-warm vermilion / crimson accents.
            val redDom = smooth(0.02f, 0.18f, r - maxOf(g, b))
            r += 0.040f * redDom; b -= 0.018f * redDom
            // Sunlit cream highlight roll-off with smooth compression.
            r += 0.024f * hiW; g += 0.018f * hiW; b -= 0.022f * hiW
            // Clean, slightly warm olive-teal toe (0.020 floor).
            r += 0.004f * shW; g += 0.010f * shW; b += 0.008f * shW
            r = 0.020f + r * 0.980f
            g = 0.020f + g * 0.980f
            b = 0.020f + b * 0.980f
            // Slightly punchier midtone contrast for crisp sunlit exteriors.
            r = sCurve(r, 0.10f); g = sCurve(g, 0.10f); b = sCurve(b, 0.10f)
            c[0] = softShoulder(r, 0.78f, 0.30f)
            c[1] = softShoulder(g, 0.78f, 0.30f)
            c[2] = softShoulder(b, 0.78f, 0.30f)
        },

        // Warm mahogany, dusty rose, mustard lamp, and deep bottle-green interior.
        "velvet_parlor" to Recipe("Velvet Parlor") { c ->
            var r = c[0]; var g = c[1]; var b = c[2]
            val l = luma(r, g, b)
            val shW = (1f - l) * (1f - l)
            val midW = 4f * l * (1f - l)
            val hiW = smooth(0.56f, 0.95f, l)
            // Amber-mahogany warmth across midtones and skin.
            r += 0.042f * midW; g += 0.014f * midW; b -= 0.035f * midW
            // Lift dusty rose / burgundy tones cleanly.
            val roseDom = smooth(0.02f, 0.20f, r - g)
            r += 0.028f * roseDom; b += 0.012f * roseDom
            // Mute harsh electric blues softly toward neutral slate.
            val blueDom = smooth(0.03f, 0.20f, b - maxOf(r, g))
            r = lerp(r, l, 0.28f * blueDom)
            g = lerp(g, l, 0.20f * blueDom)
            b = lerp(b, l, 0.30f * blueDom)
            // Soft tungsten champagne-gold highlight shoulder.
            r += 0.035f * hiW; g += 0.020f * hiW; b -= 0.032f * hiW
            // Velvety deep bottle-green / espresso toe (0.025 floor).
            r += 0.010f * shW; g += 0.016f * shW; b -= 0.015f * shW
            r = 0.025f + r * 0.975f
            g = 0.025f + g * 0.975f
            b = 0.025f + b * 0.975f
            // Smooth theatrical S-curve preserving shadow richness.
            r = sCurve(r, 0.11f); g = sCurve(g, 0.11f); b = sCurve(b, 0.11f)
            c[0] = softShoulder(r, 0.76f, 0.32f)
            c[1] = softShoulder(g, 0.76f, 0.32f)
            c[2] = softShoulder(b, 0.76f, 0.32f)
        }
    )

    /** Smooth C1 highlight shoulder using smoothstep weight (zero hard branches). */
    private fun softShoulder(x: Float, knee: Float, strength: Float): Float {
        val w = smooth(knee, 1.0f, x)
        val compressed = knee + (x - knee) * (1f - strength)
        return lerp(x, compressed, w)
    }

    /** Creamy shoulder roll-off above 0.78 for negative-like highlight compression. */
    private fun shoulder(x: Float): Float =
        if (x > 0.78f) 0.78f + (x - 0.78f) * 0.72f else x

    /** Tighter consumer-print paper shoulder: compression starts at 0.88, whites gather softly. */
    private fun printShoulder(x: Float): Float =
        if (x > 0.88f) 0.88f + (x - 0.88f) * 0.60f else x
}
