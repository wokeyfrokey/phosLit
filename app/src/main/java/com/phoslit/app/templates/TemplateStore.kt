package com.phoslit.app.templates

import android.content.Context
import com.phoslit.app.core.LookParams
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
    val vignette: Float
) {
    fun toLookParams(): LookParams = LookParams(
        lutFileName = lutFileName,
        intensity = intensity,
        grain = grain,
        halation = halation,
        vignette = vignette
    )
}

class TemplateStore(context: Context) {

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
                        intensity = obj.optDouble("intensity", 1.0).toFloat().coerceIn(0f, 1f),
                        grain = obj.optDouble("grain", 0.08).toFloat().coerceIn(0f, 1f),
                        halation = obj.optDouble("halation", 0.15).toFloat().coerceIn(0f, 1f),
                        vignette = obj.optDouble("vignette", 0.18).toFloat().coerceIn(0f, 1f)
                    )
                )
            }
            if (list.isEmpty()) {
                val defaults = defaultTemplates()
                saveTemplates(defaults)
                defaults
            } else {
                list
            }
        } catch (_: Exception) {
            val defaults = defaultTemplates()
            saveTemplates(defaults)
            defaults
        }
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
            vignette = 0.18f
        )
    }

    fun saveLutBytes(displayName: String, bytes: ByteArray): String {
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

    fun readLutBytes(fileName: String): ByteArray? {
        val file = File(lutDir, fileName)
        return if (file.isFile) file.readBytes() else null
    }

    private fun defaultTemplates(): MutableList<FilmTemplate> = mutableListOf(
        FilmTemplate(
            id = "preset_raw_clean",
            name = "RAW Clean",
            iconKey = PresetIcon.PRISM.key,
            accentHex = "#E5E5EA",
            lutFileName = null,
            intensity = 1.0f,
            grain = 0.0f,
            halation = 0.0f,
            vignette = 0.0f
        ),
        FilmTemplate(
            id = "preset_35mm_grain",
            name = "35mm Grain",
            iconKey = PresetIcon.FILM.key,
            accentHex = "#FF9F0A",
            lutFileName = null,
            intensity = 1.0f,
            grain = 0.18f,
            halation = 0.22f,
            vignette = 0.20f
        ),
        FilmTemplate(
            id = "preset_noir_halo",
            name = "Noir Halo",
            iconKey = PresetIcon.MOON.key,
            accentHex = "#5E5CE6",
            lutFileName = null,
            intensity = 1.0f,
            grain = 0.26f,
            halation = 0.38f,
            vignette = 0.34f
        )
    )

    companion object {
        private const val PREFS_NAME = "phoslit_templates"
        private const val KEY_TEMPLATES_JSON = "templates_json"
    }
}
