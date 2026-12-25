package com.phoslit.app.templates

import android.content.Context
import com.phoslit.app.core.LookParams
import com.phoslit.app.core.nanOr
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

enum class PresetIcon(val key: String, val label: String, val glyph: String) {
    FILM("film", "35mm", "🎞"),
    SUN("sun", "Daylight", "☀"),
    MOON("moon", "Night", "🌙"),
    FLAME("flame", "Warm", "🔥"),
    PRISM("prism", "Cinema", "◈"),
    BW("bw", "Mono", "◐"),
    STAR("star", "Custom", "✦");

    companion object {
        fun fromKey(key: String): PresetIcon =
            entries.firstOrNull { it.key == key } ?: FILM
    }
}

data class FilmTemplate(
    val id: String,
    val name: String,
    val iconKey: String,
    val accentHex: String,
    val lutFileName: String?,
    val intensity: Float,
    val grain: Float,
    val halation: Float,
    val vignette: Float,
    val exposureEv: Float = 0.0f,
    val brightness: Float = 0.0f,
    val contrast: Float = 1.0f,
    val highlights: Float = 0.0f,
    val shadows: Float = 0.0f,
    val warmth: Float = 0.0f,
    val bloom: Float = 0.0f,
    val chromaAberration: Float = 0.0f,
    val grainSize: Float = 1.0f,
    val fade: Float = 0.0f,
    val lensSoftness: Float = 0.0f,
    val highlightRolloff: Float = 0.0f,
    val colorGrain: Float = 0.0f,
    val lightLeak: Float = 0.0f,
    val blackFloor: Float = 0.0f,
    // Full grading suite (LUT-tab sub-segments). Defaults are neutral.
    val whites: Float = 0.0f,
    val blacks: Float = 0.0f,
    val tint: Float = 0.0f,
    val vibrance: Float = 0.0f,
    val saturation: Float = 1.0f,
    val clarity: Float = 0.0f,
    val dehaze: Float = 0.0f,
    val splitShadowHue: Float = 30.0f,
    val splitShadowSat: Float = 0.0f,
    val splitHighlightHue: Float = 210.0f,
    val splitHighlightSat: Float = 0.0f,
    val splitBalance: Float = 0.0f,
    val hslHue: FloatArray = FloatArray(LookParams.HSL_BANDS),
    val hslSat: FloatArray = FloatArray(LookParams.HSL_BANDS),
    val hslLum: FloatArray = FloatArray(LookParams.HSL_BANDS),
    val curveLuma: FloatArray = LookParams.IDENTITY_CURVE,
    val curveRed: FloatArray = LookParams.IDENTITY_CURVE,
    val curveGreen: FloatArray = LookParams.IDENTITY_CURVE,
    val curveBlue: FloatArray = LookParams.IDENTITY_CURVE,
    // Advanced analog physics (OPTICS tab tail). Neutral 0 = previous-build rendering.
    val grainClump: Float = 0.0f,
    val halationContrast: Float = 0.0f,
    val paperDmaxTint: Float = 0.0f,
    val cornerSoftness: Float = 0.0f,
    val pushPull: Float = 0.0f
) {
    /** True while every grading-suite field sits at its neutral value. */
    fun isGradingNeutral(): Boolean =
        whites == 0f && blacks == 0f && tint == 0f && vibrance == 0f &&
            saturation == 1f && clarity == 0f && dehaze == 0f &&
            splitShadowSat == 0f && splitHighlightSat == 0f &&
            hslHue.all { it == 0f } && hslSat.all { it == 0f } && hslLum.all { it == 0f } &&
            com.phoslit.app.core.ToneCurveMath.isIdentity(curveLuma) &&
            com.phoslit.app.core.ToneCurveMath.isIdentity(curveRed) &&
            com.phoslit.app.core.ToneCurveMath.isIdentity(curveGreen) &&
            com.phoslit.app.core.ToneCurveMath.isIdentity(curveBlue)

    fun toLookParams(): LookParams = LookParams(
        lutFileName = lutFileName,
        intensity = intensity,
        grain = grain,
        halation = halation,
        vignette = vignette,
        exposureEv = exposureEv,
        brightness = brightness,
        contrast = contrast,
        highlights = highlights,
        shadows = shadows,
        warmth = warmth,
        bloom = bloom,
        chromaAberration = chromaAberration,
        grainSize = grainSize,
        fade = fade,
        lensSoftness = lensSoftness,
        highlightRolloff = highlightRolloff,
        colorGrain = colorGrain,
        lightLeak = lightLeak,
        blackFloor = blackFloor,
        whites = whites,
        blacks = blacks,
        tint = tint,
        vibrance = vibrance,
        saturation = saturation,
        clarity = clarity,
        dehaze = dehaze,
        splitShadowHue = splitShadowHue,
        splitShadowSat = splitShadowSat,
        splitHighlightHue = splitHighlightHue,
        splitHighlightSat = splitHighlightSat,
        splitBalance = splitBalance,
        hslHue = hslHue,
        hslSat = hslSat,
        hslLum = hslLum,
        curveLuma = curveLuma,
        curveRed = curveRed,
        curveGreen = curveGreen,
        curveBlue = curveBlue,
        grainClump = grainClump,
        halationContrast = halationContrast,
        paperDmaxTint = paperDmaxTint,
        cornerSoftness = cornerSoftness,
        pushPull = pushPull
    ).clamped()
}

class TemplateStore(context: Context) : PresetArchive.PresetLutStorage {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lutDir = File(context.filesDir, "luts").apply { mkdirs() }

    fun loadTemplates(): MutableList<FilmTemplate> {
        val raw = prefs.getString(KEY_TEMPLATES_JSON, null)
        if (raw.isNullOrBlank()) {
            val defaults = defaultTemplates()
            saveTemplates(defaults)
            return defaults
        }

        return try {
            val array = JSONArray(raw)
            val list = ArrayList<FilmTemplate>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val lutName = if (obj.isNull("lutFileName")) {
                    null
                } else {
                    obj.optString("lutFileName").ifBlank { null }
                }
                list.add(
                    FilmTemplate(
                        id = obj.getString("id"),
                        name = obj.getString("name"),
                        iconKey = obj.optString("iconKey", PresetIcon.FILM.key),
                        accentHex = obj.optString("accentHex", "#FF9F0A"),
                        lutFileName = lutName,
                        intensity = obj.optDouble("intensity", 1.0).toFloat().nanOr(1.0f).coerceIn(0f, 1f),
                        grain = obj.optDouble("grain", 0.08).toFloat().nanOr(0.08f).coerceIn(0f, 0.4f),
                        halation = obj.optDouble("halation", 0.15).toFloat().nanOr(0.15f).coerceIn(0f, 1f),
                        vignette = obj.optDouble("vignette", 0.18).toFloat().nanOr(0.18f).coerceIn(0f, 1f),
                        exposureEv = obj.optDouble("exposureEv", 0.0).toFloat().nanOr(0.0f).coerceIn(-2f, 2f),
                        brightness = obj.optDouble("brightness", 0.0).toFloat().nanOr(0.0f).coerceIn(-0.5f, 0.5f),
                        contrast = obj.optDouble("contrast", 1.0).toFloat().nanOr(1.0f).coerceIn(0.5f, 1.5f),
                        highlights = obj.optDouble("highlights", 0.0).toFloat().nanOr(0.0f).coerceIn(-1f, 1f),
                        shadows = obj.optDouble("shadows", 0.0).toFloat().nanOr(0.0f).coerceIn(-1f, 1f),
                        warmth = obj.optDouble("warmth", 0.0).toFloat().nanOr(0.0f).coerceIn(-1f, 1f),
                        bloom = obj.optDouble("bloom", 0.0).toFloat().nanOr(0.0f).coerceIn(0f, 1f),
                        chromaAberration = obj.optDouble("chromaAberration", 0.0).toFloat().nanOr(0.0f).coerceIn(0f, 1f),
                        grainSize = obj.optDouble("grainSize", 1.0).toFloat().nanOr(1.0f).coerceIn(0.5f, 2.5f),
                        fade = obj.optDouble("fade", 0.0).toFloat().nanOr(0.0f).coerceIn(0f, 1f),
                        lensSoftness = obj.optDouble("lensSoftness", 0.0).toFloat().nanOr(0.0f).coerceIn(0f, 1f),
                        highlightRolloff = obj.optDouble("highlightRolloff", 0.0).toFloat().nanOr(0.0f).coerceIn(0f, 1f),
                        colorGrain = obj.optDouble("colorGrain", 0.0).toFloat().nanOr(0.0f).coerceIn(0f, 1f),
                        lightLeak = obj.optDouble("lightLeak", 0.0).toFloat().nanOr(0.0f).coerceIn(0f, 1f),
                        blackFloor = obj.optDouble("blackFloor", 0.0).toFloat().nanOr(0.0f).coerceIn(0f, 1f),
                        whites = obj.optDouble("whites", 0.0).toFloat().nanOr(0.0f).coerceIn(-1f, 1f),
                        blacks = obj.optDouble("blacks", 0.0).toFloat().nanOr(0.0f).coerceIn(-1f, 1f),
                        tint = obj.optDouble("tint", 0.0).toFloat().nanOr(0.0f).coerceIn(-1f, 1f),
                        vibrance = obj.optDouble("vibrance", 0.0).toFloat().nanOr(0.0f).coerceIn(-1f, 1f),
                        saturation = obj.optDouble("saturation", 1.0).toFloat().nanOr(1.0f).coerceIn(0f, 2f),
                        clarity = obj.optDouble("clarity", 0.0).toFloat().nanOr(0.0f).coerceIn(-1f, 1f),
                        dehaze = obj.optDouble("dehaze", 0.0).toFloat().nanOr(0.0f).coerceIn(-1f, 1f),
                        splitShadowHue = obj.optDouble("splitShadowHue", 30.0).toFloat().nanOr(30.0f).coerceIn(0f, 360f),
                        splitShadowSat = obj.optDouble("splitShadowSat", 0.0).toFloat().nanOr(0.0f).coerceIn(0f, 1f),
                        splitHighlightHue = obj.optDouble("splitHighlightHue", 210.0).toFloat().nanOr(210.0f).coerceIn(0f, 360f),
                        splitHighlightSat = obj.optDouble("splitHighlightSat", 0.0).toFloat().nanOr(0.0f).coerceIn(0f, 1f),
                        splitBalance = obj.optDouble("splitBalance", 0.0).toFloat().nanOr(0.0f).coerceIn(-1f, 1f),
                        hslHue = optBandArray(obj, "hslHue"),
                        hslSat = optBandArray(obj, "hslSat"),
                        hslLum = optBandArray(obj, "hslLum"),
                        curveLuma = optCurve(obj, "curveLuma"),
                        curveRed = optCurve(obj, "curveRed"),
                        curveGreen = optCurve(obj, "curveGreen"),
                        curveBlue = optCurve(obj, "curveBlue"),
                        grainClump = obj.optDouble("grainClump", 0.0).toFloat().nanOr(0.0f).coerceIn(0f, 1f),
                        halationContrast = obj.optDouble("halationContrast", 0.0).toFloat().nanOr(0.0f).coerceIn(0f, 1f),
                        paperDmaxTint = obj.optDouble("paperDmaxTint", 0.0).toFloat().nanOr(0.0f).coerceIn(0f, 1f),
                        cornerSoftness = obj.optDouble("cornerSoftness", 0.0).toFloat().nanOr(0.0f).coerceIn(0f, 1f),
                        pushPull = obj.optDouble("pushPull", 0.0).toFloat().nanOr(0.0f).coerceIn(-2f, 2f)
                    )
                )
            }
            if (list.isEmpty()) {
                val defaults = defaultTemplates()
                saveTemplates(defaults)
                defaults
            } else {
                refreshBuiltinRecipes(mergeMissingBuiltinPresets(list))
            }
        } catch (_: Exception) {
            val defaults = defaultTemplates()
            saveTemplates(defaults)
            defaults
        }
    }

    /**
     * One-time migration for existing installs: appends any curated `builtin:` presets
     * that are absent, without touching or renaming user-created presets. If a user later
     * deletes a built-in preset it stays deleted (the migration flag runs once).
     */
    private fun mergeMissingBuiltinPresets(list: ArrayList<FilmTemplate>): MutableList<FilmTemplate> {
        if (prefs.getBoolean(KEY_BUILTIN_PACK_MIGRATED, false)) return list
        val missing = defaultTemplates().filter { d -> list.none { it.id == d.id } }
        if (missing.isNotEmpty()) {
            list.addAll(missing)
            saveTemplates(list)
        }
        prefs.edit().putBoolean(KEY_BUILTIN_PACK_MIGRATED, true).apply()
        return list
    }

    /**
     * One-time recipe refresh for existing installs: curated built-in presets get
     * their tuned parameters (e.g. the vintage physics layer: lens softness,
     * highlight rolloff, dye grain, light leak) re-applied from the shipped
     * defaults. User-created presets are never touched; only ids present in
     * defaultTemplates() are replaced. Runs once per refresh-version bump.
     */
    private fun refreshBuiltinRecipes(list: MutableList<FilmTemplate>): MutableList<FilmTemplate> {
        if (prefs.getBoolean(KEY_BUILTIN_RECIPES_REFRESHED, false)) return list
        val defaults = defaultTemplates().associateBy { it.id }
        var changed = false
        for (i in list.indices) {
            val d = defaults[list[i].id] ?: continue // user preset: leave alone
            if (list[i] != d) {
                list[i] = d
                changed = true
            }
        }
        if (changed) saveTemplates(list)
        prefs.edit().putBoolean(KEY_BUILTIN_RECIPES_REFRESHED, true).apply()
        return list
    }

    fun saveTemplates(templates: List<FilmTemplate>) {
        val array = JSONArray()
        for (t in templates) {
            array.put(
                JSONObject().apply {
                    put("id", t.id)
                    put("name", t.name)
                    put("iconKey", t.iconKey)
                    put("accentHex", t.accentHex)
                    put("lutFileName", t.lutFileName ?: JSONObject.NULL)
                    put("intensity", t.intensity.toDouble())
                    put("grain", t.grain.toDouble())
                    put("halation", t.halation.toDouble())
                    put("vignette", t.vignette.toDouble())
                    put("exposureEv", t.exposureEv.toDouble())
                    put("brightness", t.brightness.toDouble())
                    put("contrast", t.contrast.toDouble())
                    put("highlights", t.highlights.toDouble())
                    put("shadows", t.shadows.toDouble())
                    put("warmth", t.warmth.toDouble())
                    put("bloom", t.bloom.toDouble())
                    put("chromaAberration", t.chromaAberration.toDouble())
                    put("grainSize", t.grainSize.toDouble())
                    put("fade", t.fade.toDouble())
                    put("lensSoftness", t.lensSoftness.toDouble())
                    put("highlightRolloff", t.highlightRolloff.toDouble())
                    put("colorGrain", t.colorGrain.toDouble())
                    put("lightLeak", t.lightLeak.toDouble())
                    put("blackFloor", t.blackFloor.toDouble())
                    put("whites", t.whites.toDouble())
                    put("blacks", t.blacks.toDouble())
                    put("tint", t.tint.toDouble())
                    put("vibrance", t.vibrance.toDouble())
                    put("saturation", t.saturation.toDouble())
                    put("clarity", t.clarity.toDouble())
                    put("dehaze", t.dehaze.toDouble())
                    put("splitShadowHue", t.splitShadowHue.toDouble())
                    put("splitShadowSat", t.splitShadowSat.toDouble())
                    put("splitHighlightHue", t.splitHighlightHue.toDouble())
                    put("splitHighlightSat", t.splitHighlightSat.toDouble())
                    put("splitBalance", t.splitBalance.toDouble())
                    put("hslHue", jsonArrayFrom(t.hslHue))
                    put("hslSat", jsonArrayFrom(t.hslSat))
                    put("hslLum", jsonArrayFrom(t.hslLum))
                    put("curveLuma", jsonArrayFrom(t.curveLuma))
                    put("curveRed", jsonArrayFrom(t.curveRed))
                    put("curveGreen", jsonArrayFrom(t.curveGreen))
                    put("curveBlue", jsonArrayFrom(t.curveBlue))
                    put("grainClump", t.grainClump.toDouble())
                    put("halationContrast", t.halationContrast.toDouble())
                    put("paperDmaxTint", t.paperDmaxTint.toDouble())
                    put("cornerSoftness", t.cornerSoftness.toDouble())
                    put("pushPull", t.pushPull.toDouble())
                }
            )
        }
        prefs.edit().putString(KEY_TEMPLATES_JSON, array.toString()).apply()
    }

    fun upsertTemplate(template: FilmTemplate): MutableList<FilmTemplate> {
        val list = loadTemplates()
        val index = list.indexOfFirst { it.id == template.id }
        if (index >= 0) {
            list[index] = template
        } else {
            list.add(template)
        }
        saveTemplates(list)
        return list
    }

    fun createNewTemplate(existingCount: Int): FilmTemplate {
        val accents = listOf("#FF9F0A", "#30D158", "#64D2FF", "#BF5AF2", "#FF453A", "#FFD60A")
        val accent = accents[existingCount % accents.size]
        return FilmTemplate(
            id = UUID.randomUUID().toString(),
            name = "Look ${existingCount + 1}",
            iconKey = PresetIcon.STAR.key,
            accentHex = accent,
            lutFileName = null,
            intensity = 1.0f,
            grain = 0.08f,
            halation = 0.15f,
            vignette = 0.18f,
            exposureEv = 0.0f,
            brightness = 0.0f,
            contrast = 1.0f,
            highlights = 0.0f,
            shadows = 0.0f,
            warmth = 0.0f,
            bloom = 0.0f,
            chromaAberration = 0.0f,
            grainSize = 1.0f,
            fade = 0.0f
        )
    }

    private fun jsonArrayFrom(values: FloatArray): JSONArray =
        JSONArray().apply { for (v in values) put(v.toDouble()) }

    /** Eight HSL band values, missing/short entries default to 0 (neutral). */
    private fun optBandArray(obj: JSONObject, key: String): FloatArray {
        val out = FloatArray(LookParams.HSL_BANDS)
        val arr = obj.optJSONArray(key) ?: return out
        for (i in 0 until minOf(arr.length(), out.size)) {
            out[i] = arr.optDouble(i, 0.0).toFloat().nanOr(0f).coerceIn(-1f, 1f)
        }
        return out
    }

    /** Flat [x0,y0,x1,y1,...] curve points, sanitized through ToneCurveMath. */
    private fun optCurve(obj: JSONObject, key: String): FloatArray {
        val arr = obj.optJSONArray(key) ?: return LookParams.IDENTITY_CURVE
        if (arr.length() < 4 || arr.length() % 2 != 0) return LookParams.IDENTITY_CURVE
        val flat = FloatArray(arr.length()) { arr.optDouble(it, 0.0).toFloat().nanOr(0f) }
        return com.phoslit.app.core.ToneCurveMath.sanitize(flat)
    }

    override fun saveLutBytes(displayName: String, bytes: ByteArray): String {
        val sanitized = displayName
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .ifBlank { "lut_${System.currentTimeMillis()}.cube" }
        val finalName = if (sanitized.endsWith(".cube", ignoreCase = true)) {
            sanitized
        } else {
            "$sanitized.cube"
        }
        val target = File(lutDir, finalName)
        target.writeBytes(bytes)
        return finalName
    }

    override fun readLutBytes(fileName: String): ByteArray? {
        val file = File(lutDir, fileName)
        return if (file.isFile) file.readBytes() else null
    }

    /**
     * Shipped built-in preset recipes as pure data (no Android dependencies),
     * exposed to JVM unit tests for black-floor / highlight / separation audits
     * of every look the app seeds.
     */
    internal object BuiltinPresets {
        fun all(): MutableList<FilmTemplate> = mutableListOf(
        FilmTemplate(
            id = "preset_8mm_home_reel",
            name = "8mm Home Reel",
            iconKey = PresetIcon.FILM.key,
            accentHex = "#FF9F0A",
            lutFileName = null,
            intensity = 1.0f,
            grain = 0.30f,
            halation = 0.28f,
            vignette = 0.26f,
            warmth = 0.18f,
            bloom = 0.15f,
            chromaAberration = 0.35f,
            grainSize = 1.8f,
            lensSoftness = 0.45f,
            highlightRolloff = 0.60f,
            colorGrain = 0.60f,
            lightLeak = 0.40f,
            blackFloor = 0.12f
        ),
        FilmTemplate(
            id = "preset_instant_matte",
            name = "Instant Matte",
            iconKey = PresetIcon.PRISM.key,
            accentHex = "#64D2FF",
            lutFileName = null,
            intensity = 1.0f,
            grain = 0.14f,
            halation = 0.10f,
            vignette = 0.16f,
            contrast = 0.88f,
            shadows = 0.15f,
            bloom = 0.20f,
            fade = 0.18f,
            lensSoftness = 0.40f,
            highlightRolloff = 0.65f,
            colorGrain = 0.45f,
            lightLeak = 0.20f,
            // The matte stock's signature: a real toe lift, not a global grey wash.
            blackFloor = 0.45f
        ),
        FilmTemplate(
            id = "preset_sunlit_400",
            name = "Sunlit 400",
            iconKey = PresetIcon.SUN.key,
            accentHex = "#FFD60A",
            lutFileName = null,
            intensity = 1.0f,
            grain = 0.16f,
            halation = 0.22f,
            vignette = 0.18f,
            highlights = -0.20f,
            bloom = 0.12f,
            grainSize = 1.2f
        ),
        FilmTemplate(
            id = "preset_tungsten_800",
            name = "Tungsten 800",
            iconKey = PresetIcon.MOON.key,
            accentHex = "#BF5AF2",
            lutFileName = null,
            intensity = 1.0f,
            // Signature: night-interior push film — deep cold cast, big glowing
            // point sources with creamy shoulders, coarse grain. No LUT, pure grade.
            grain = 0.30f,
            grainSize = 1.7f,
            halation = 0.45f,
            bloom = 0.45f,
            vignette = 0.30f,
            contrast = 1.20f,
            shadows = -0.18f,
            highlights = 0.12f,
            warmth = -0.42f,
            chromaAberration = 0.40f,
            lensSoftness = 0.30f,
            highlightRolloff = 0.75f,
            colorGrain = 0.25f,
            blackFloor = 0.18f
        ),

        // ---- Six curated cinematic color-and-optics moods (procedural builtin: LUTs) ----
        FilmTemplate(
            id = "preset_jade_transit",
            name = "Jade Transit",
            iconKey = PresetIcon.FILM.key,
            accentHex = "#2A9D8F",
            lutFileName = "builtin:jade_transit",
            intensity = 1.0f,
            grain = 0.11f,
            grainSize = 1.0f,
            halation = 0.18f,
            vignette = 0.22f,
            contrast = 1.06f,
            lensSoftness = 0.20f,
            highlightRolloff = 0.35f,
            colorGrain = 0.25f,
            blackFloor = 0.06f
        ),
        FilmTemplate(
            id = "preset_neon_fluor",
            name = "Neon Fluor",
            iconKey = PresetIcon.MOON.key,
            accentHex = "#AACC00",
            lutFileName = "builtin:neon_fluor",
            intensity = 1.0f,
            grain = 0.16f,
            grainSize = 1.3f,
            halation = 0.48f,
            bloom = 0.40f,
            vignette = 0.28f,
            contrast = 1.10f,
            // Signature: hard shoulder (bleach bypass never rolls off softly) and a
            // crushed floor, so no blackFloor here.
            highlightRolloff = 0.10f,
            colorGrain = 0.30f
        ),
        FilmTemplate(
            id = "preset_cobalt_98",
            name = "Cobalt 98",
            iconKey = PresetIcon.SUN.key,
            accentHex = "#2563EB",
            lutFileName = "builtin:cobalt_98",
            intensity = 1.0f,
            grain = 0.14f,
            grainSize = 1.4f,
            halation = 0.0f,
            chromaAberration = 0.15f,
            vignette = 0.18f,
            contrast = 1.12f,
            lensSoftness = 0.10f,
            highlightRolloff = 0.15f,
            colorGrain = 0.20f
        ),
        FilmTemplate(
            id = "preset_overpass_bleach",
            name = "Overpass Bleach",
            iconKey = PresetIcon.BW.key,
            accentHex = "#D62828",
            lutFileName = "builtin:overpass_bleach",
            intensity = 1.0f,
            grain = 0.18f,
            grainSize = 1.5f,
            halation = 0.0f,
            fade = 0.10f,
            blackFloor = 0.25f,
            bloom = 0.20f,
            vignette = 0.22f,
            contrast = 1.15f,
            // Bleach bypass: hard shoulder, milky toe from the dedicated floor.
            highlightRolloff = 0.10f,
            colorGrain = 0.35f
        ),
        FilmTemplate(
            id = "preset_rust_coast",
            name = "Rust & Coast",
            iconKey = PresetIcon.FLAME.key,
            accentHex = "#E76F51",
            lutFileName = "builtin:rust_coast",
            intensity = 1.0f,
            grain = 0.12f,
            grainSize = 1.2f,
            halation = 0.24f,
            bloom = 0.28f,
            fade = 0.25f,
            chromaAberration = 0.20f,
            warmth = 0.12f,
            vignette = 0.0f,
            lensSoftness = 0.25f,
            highlightRolloff = 0.45f,
            colorGrain = 0.40f,
            lightLeak = 0.10f,
            blackFloor = 0.12f
        ),
        FilmTemplate(
            id = "preset_seaside_air",
            name = "Seaside Air",
            iconKey = PresetIcon.PRISM.key,
            accentHex = "#38BDF8",
            lutFileName = "builtin:seaside_air",
            intensity = 1.0f,
            grain = 0.08f,
            grainSize = 0.9f,
            halation = 0.0f,
            bloom = 0.18f,
            vignette = 0.10f,
            exposureEv = 0.15f,
            shadows = 0.18f,
            lensSoftness = 0.15f,
            highlightRolloff = 0.20f,
            blackFloor = 0.20f
        ),
        FilmTemplate(
            id = "preset_matinee_35",
            name = "Matinee 35",
            iconKey = PresetIcon.PRISM.key,
            accentHex = "#C8A97E",
            lutFileName = "builtin:matinee_35",
            intensity = 1.0f,
            grain = 0.13f,
            grainSize = 1.15f,
            halation = 0.20f,
            bloom = 0.24f,
            fade = 0.08f,
            blackFloor = 0.25f,
            vignette = 0.20f,
            contrast = 1.04f,
            highlights = -0.15f,
            shadows = -0.08f,
            warmth = 0.06f,
            lensSoftness = 0.35f,
            highlightRolloff = 0.55f,
            colorGrain = 0.40f,
            lightLeak = 0.15f
        ),
        FilmTemplate(
            id = "preset_shoebox_94",
            name = "Shoebox 94",
            iconKey = PresetIcon.FILM.key,
            accentHex = "#E09F5A",
            lutFileName = "builtin:shoebox_94",
            intensity = 1.0f,
            // Signature: expired drug-store prints — flash-bright warm cast, coarse
            // speckled grain, heavy glow around lamps. Deliberately far from Matinee 35.
            grain = 0.28f,
            grainSize = 1.9f,
            halation = 0.36f,
            bloom = 0.32f,
            chromaAberration = 0.42f,
            exposureEv = 0.10f,
            fade = 0.14f,
            blackFloor = 0.10f,
            vignette = 0.34f,
            contrast = 1.07f,
            highlights = -0.18f,
            shadows = 0.06f,
            warmth = 0.34f,
            lensSoftness = 0.40f,
            highlightRolloff = 0.60f,
            colorGrain = 0.66f,
            lightLeak = 0.30f
        ),

        // ---- Storybook Pastel Cinema pack (3 procedural 33^3 builtin: LUTs) ----
        FilmTemplate(
            id = "preset_lobby_pastel",
            name = "Lobby Pastel",
            iconKey = PresetIcon.PRISM.key,
            accentHex = "#F4A6B8",
            lutFileName = "builtin:lobby_pastel",
            intensity = 1.0f,
            exposureEv = 0.08f,
            contrast = 0.98f,
            highlights = -0.18f,
            shadows = 0.10f,
            warmth = 0.06f,
            bloom = 0.14f,
            halation = 0.10f,
            highlightRolloff = 0.50f,
            lensSoftness = 0.18f,
            grain = 0.08f,
            grainSize = 0.95f,
            colorGrain = 0.25f,
            fade = 0.04f,
            vignette = 0.12f
        ),
        FilmTemplate(
            id = "preset_yellow_train",
            name = "Yellow Train",
            iconKey = PresetIcon.SUN.key,
            accentHex = "#EAB308",
            lutFileName = "builtin:yellow_train",
            intensity = 1.0f,
            exposureEv = 0.04f,
            contrast = 1.05f,
            highlights = -0.16f,
            shadows = 0.04f,
            warmth = 0.14f,
            bloom = 0.16f,
            halation = 0.14f,
            highlightRolloff = 0.45f,
            lensSoftness = 0.15f,
            grain = 0.10f,
            grainSize = 1.05f,
            colorGrain = 0.30f,
            fade = 0.03f,
            vignette = 0.16f
        ),
        FilmTemplate(
            id = "preset_velvet_parlor",
            name = "Velvet Parlor",
            iconKey = PresetIcon.FLAME.key,
            accentHex = "#B91C1C",
            lutFileName = "builtin:velvet_parlor",
            intensity = 1.0f,
            exposureEv = 0.0f,
            contrast = 1.06f,
            highlights = -0.20f,
            shadows = -0.04f,
            warmth = 0.12f,
            bloom = 0.22f,
            halation = 0.24f,
            highlightRolloff = 0.55f,
            lensSoftness = 0.22f,
            grain = 0.12f,
            grainSize = 1.15f,
            colorGrain = 0.35f,
            fade = 0.05f,
            vignette = 0.22f
        )
    )
    }

    private fun defaultTemplates(): MutableList<FilmTemplate> = BuiltinPresets.all()

    companion object {
        private const val PREFS_NAME = "phoslit_templates"
        private const val KEY_TEMPLATES_JSON = "templates_json"
        // v4: re-runs the one-time append so migrated installs receive the
        // Storybook Pastel Cinema pack (user presets are never touched).
        private const val KEY_BUILTIN_PACK_MIGRATED = "builtin_pack_migrated_v4"
        // v5: rewrites curated presets with the print black-floor split and the
        // distinctness retune (user-created preset ids are still never touched).
        private const val KEY_BUILTIN_RECIPES_REFRESHED = "builtin_recipes_refresh_v5"
    }
}
