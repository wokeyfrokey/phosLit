package com.phoslit.app.templates

import com.phoslit.app.core.LookParams
import com.phoslit.app.core.nanOr
import com.phoslit.app.lut.BuiltInFilmLuts
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * `.phoslit` — phosLit's official self-contained preset container.
 *
 * A plain ZIP archive (java.util.zip only, zero third-party deps) holding:
 *  - `preset.json` : schemaVersion + the COMPLETE FilmTemplate/LookParams state
 *                    + UI metadata (name, iconKey, accentHex, lutFileName).
 *  - `lut.cube`    : optional, embedded only when lutFileName points at a custom
 *                    imported cube that still exists on disk (never for
 *                    `builtin:...` LUTs).
 *
 * Forward/backward compatibility rules reelLits relies on too:
 *  - unknown JSON keys are ignored, missing keys fall back to the neutral
 *    LookParams defaults via optDouble()/optBandArray()/optCurve().
 *  - imports always mint a fresh UUID so re-importing can never clobber an
 *    existing template.
 */
object PresetArchive {

    const val EXTENSION = "phoslit"
    const val SCHEMA_VERSION = 1
    const val JSON_ENTRY = "preset.json"
    const val LUT_ENTRY = "lut.cube"

    /** Hard caps: presets are tiny; anything bigger is a zip-bomb or a mistake. */
    const val MAX_JSON_BYTES = 256L * 1024L
    const val MAX_LUT_BYTES = 16L * 1024L * 1024L

    private const val ZIP_MAGIC = 0x50 // 'P' of the PK signature byte

    /**
     * The narrow slice of TemplateStore this format needs — also what makes the
     * round-trip contract testable on the JVM without any Android plumbing.
     */
    interface PresetLutStorage {
        fun readLutBytes(fileName: String): ByteArray?
        fun saveLutBytes(displayName: String, bytes: ByteArray): String
    }

    // ------------------------------------------------------------------ export

    fun exportToStream(
        template: FilmTemplate,
        templateStore: PresetLutStorage,
        out: OutputStream
    ) {
        val json = presetJson(template).toString(2)
        val lutBytes = customLutBytes(template, templateStore)
        ZipOutputStream(out.buffered()).use { zip ->
            zip.putNextEntry(ZipEntry(JSON_ENTRY))
            zip.write(json.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            if (lutBytes != null) {
                zip.putNextEntry(ZipEntry(LUT_ENTRY))
                zip.write(lutBytes)
                zip.closeEntry()
            }
        }
    }

    /** The shared v1 schema writer (also handy for tests and future sidecars). */
    fun presetJson(template: FilmTemplate): JSONObject {
        val params = template.toLookParams()
        return JSONObject().apply {
            put("schemaVersion", SCHEMA_VERSION)
            put("app", "phosLit")
            put("name", template.name)
            put("iconKey", template.iconKey)
            put("accentHex", template.accentHex)
            put("lutFileName", template.lutFileName ?: JSONObject.NULL)
            put("intensity", params.intensity)
            put("exposureEv", params.exposureEv)
            put("brightness", params.brightness)
            put("contrast", params.contrast)
            put("highlights", params.highlights)
            put("shadows", params.shadows)
            put("warmth", params.warmth)
            put("grain", params.grain)
            put("grainSize", params.grainSize)
            put("grainClump", params.grainClump)
            put("halation", params.halation)
            put("halationContrast", params.halationContrast)
            put("bloom", params.bloom)
            put("chromaAberration", params.chromaAberration)
            put("fade", params.fade)
            put("paperDmaxTint", params.paperDmaxTint)
            put("lensSoftness", params.lensSoftness)
            put("cornerSoftness", params.cornerSoftness)
            put("highlightRolloff", params.highlightRolloff)
            put("colorGrain", params.colorGrain)
            put("lightLeak", params.lightLeak)
            put("pushPull", params.pushPull)
            put("vignette", params.vignette)
            put("blackFloor", params.blackFloor)
            put("whites", params.whites)
            put("blacks", params.blacks)
            put("tint", params.tint)
            put("vibrance", params.vibrance)
            put("saturation", params.saturation)
            put("clarity", params.clarity)
            put("dehaze", params.dehaze)
            put("splitShadowHue", params.splitShadowHue)
            put("splitShadowSat", params.splitShadowSat)
            put("splitHighlightHue", params.splitHighlightHue)
            put("splitHighlightSat", params.splitHighlightSat)
            put("splitBalance", params.splitBalance)
            put("hslHue", JSONArray(params.hslHue.toList()))
            put("hslSat", JSONArray(params.hslSat.toList()))
            put("hslLum", JSONArray(params.hslLum.toList()))
            put("curveLuma", JSONArray(params.curveLuma.toList()))
            put("curveRed", JSONArray(params.curveRed.toList()))
            put("curveGreen", JSONArray(params.curveGreen.toList()))
            put("curveBlue", JSONArray(params.curveBlue.toList()))
        }
    }

    /** Bytes of the embedded custom cube, or null for builtin/none/missing. */
    private fun customLutBytes(
        template: FilmTemplate,
        store: PresetLutStorage
    ): ByteArray? {
        val name = template.lutFileName ?: return null
        if (name.isBlank() || name.startsWith(BuiltInFilmLuts.PREFIX)) return null
        return runCatching { store.readLutBytes(name) }.getOrNull()
    }

    // ------------------------------------------------------------------ import

    /**
     * Reads a `.phoslit` ZIP — or a bare `preset.json`-shaped plain JSON file as
     * a graceful fallback — into a brand-new FilmTemplate (fresh UUID). When
     * the archive carries `lut.cube`, it is written into the store's luts dir
     * under a collision-safe name and the template's lutFileName follows.
     */
    fun importFromStream(
        `in`: InputStream,
        templateStore: PresetLutStorage
    ): FilmTemplate {
        val source = if (`in`.markSupported()) `in` else BufferedInputStream(`in`)
        source.mark(4)
        val magic = source.read()
        source.reset()
        return if (magic == ZIP_MAGIC) {
            importZip(source, templateStore)
        } else {
            // Raw JSON preset fallback.
            val json = readLimited(source, MAX_JSON_BYTES).toString(Charsets.UTF_8)
            templateFromJson(JSONObject(json), lutFileName = null, templateStore)
        }
    }

    private fun importZip(
        source: InputStream,
        templateStore: PresetLutStorage
    ): FilmTemplate {
        var jsonBytes: ByteArray? = null
        var lutBytes: ByteArray? = null
        ZipInputStream(source).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                // Safe extraction: only the two whitelisted flat entries, ever.
                when (entry.name) {
                    JSON_ENTRY -> jsonBytes = readLimited(zip, MAX_JSON_BYTES)
                    LUT_ENTRY -> lutBytes = readLimited(zip, MAX_LUT_BYTES)
                }
                zip.closeEntry()
            }
        }
        val raw = jsonBytes
            ?: throw IllegalArgumentException("Not a .phoslit preset (no preset.json)")
        val json = JSONObject(String(raw, Charsets.UTF_8))
        // Reject hostile lutFileName values before they touch the filesystem;
        // saveLutBytes sanitizes, but a traversal name means a corrupt archive.
        json.optString("lutFileName").takeUnless { it.isBlank() || json.isNull("lutFileName") }
            ?.takeUnless { it.startsWith(BuiltInFilmLuts.PREFIX) }
            ?.let { declared ->
                if (declared.contains('/') || declared.contains('\\') ||
                    declared.contains("..")
                ) {
                    throw IllegalArgumentException("Unsafe lutFileName in archive: $declared")
                }
            }
        val importedLutName = lutBytes?.let { bytes ->
            val original = json.optString("lutFileName")
                .ifBlank { "lut.cube" }
                .substringAfterLast('/')
                .substringAfterLast('\\')
            // Collision-safe on-disk name: timestamped imported_ prefix that
            // TemplateStore's own sanitizer keeps intact.
            templateStore.saveLutBytes("imported_${System.currentTimeMillis()}_$original", bytes)
        }
        return templateFromJson(json, lutFileName = importedLutName, templateStore)
    }

    /** Read at most [max] bytes; anything larger is refused outright. */
    private fun readLimited(stream: InputStream, max: Long): ByteArray {
        val buffer = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        var total = 0L
        while (true) {
            val read = stream.read(chunk)
            if (read == -1) break
            total += read
            if (total > max) {
                throw IllegalArgumentException("Preset entry exceeds size limit")
            }
            buffer.write(chunk, 0, read)
        }
        return buffer.toByteArray()
    }

    // -------------------------------------------------------------- json -> v1

    /**
     * Maps the v1 schema onto FilmTemplate. Every numeric field uses the same
     * optDouble-with-neutral-default pattern TemplateStore's own persistence
     * relies on, so unknown keys are ignored and future/older schemas load.
     */
    private fun templateFromJson(
        json: JSONObject,
        lutFileName: String?,
        templateStore: PresetLutStorage
    ): FilmTemplate {
        val params = lookParamsFromJson(json)
        val iconKey = PresetIcon.fromKey(
            json.optString("iconKey", PresetIcon.FILM.key)
        ).key
        val accent = json.optString("accentHex", "#FF9F0A")
        return FilmTemplate(
            // Fresh identity: importing the same file twice must coexist.
            id = UUID.randomUUID().toString(),
            name = json.optString("name").ifBlank { "Imported Preset" },
            iconKey = iconKey,
            accentHex = if (ACCENT_REGEX.matches(accent)) accent else "#FF9F0A",
            lutFileName = lutFileName ?: json.declaredLutName(),
            intensity = params.intensity,
            grain = params.grain,
            halation = params.halation,
            vignette = params.vignette,
            exposureEv = params.exposureEv,
            brightness = params.brightness,
            contrast = params.contrast,
            highlights = params.highlights,
            shadows = params.shadows,
            warmth = params.warmth,
            bloom = params.bloom,
            chromaAberration = params.chromaAberration,
            grainSize = params.grainSize,
            fade = params.fade,
            lensSoftness = params.lensSoftness,
            highlightRolloff = params.highlightRolloff,
            colorGrain = params.colorGrain,
            lightLeak = params.lightLeak,
            blackFloor = params.blackFloor,
            whites = params.whites,
            blacks = params.blacks,
            tint = params.tint,
            vibrance = params.vibrance,
            saturation = params.saturation,
            clarity = params.clarity,
            dehaze = params.dehaze,
            splitShadowHue = params.splitShadowHue,
            splitShadowSat = params.splitShadowSat,
            splitHighlightHue = params.splitHighlightHue,
            splitHighlightSat = params.splitHighlightSat,
            splitBalance = params.splitBalance,
            hslHue = params.hslHue,
            hslSat = params.hslSat,
            hslLum = params.hslLum,
            curveLuma = params.curveLuma,
            curveRed = params.curveRed,
            curveGreen = params.curveGreen,
            curveBlue = params.curveBlue,
            grainClump = params.grainClump,
            halationContrast = params.halationContrast,
            paperDmaxTint = params.paperDmaxTint,
            cornerSoftness = params.cornerSoftness,
            pushPull = params.pushPull
        )
    }

    private val ACCENT_REGEX = Regex("#[0-9A-Fa-f]{6}")

    /** Declared cube name from the JSON metadata; null-safe against JSON null/absent. */
    private fun JSONObject.declaredLutName(): String? {
        if (isNull("lutFileName")) return null
        return optString("lutFileName").ifBlank { null }
    }

    /** The archive-side reader for every LookParams field (shared with raw-JSON imports). */
    private fun lookParamsFromJson(json: JSONObject): LookParams {
        fun bandArray(key: String): FloatArray {
            val out = FloatArray(LookParams.HSL_BANDS)
            val arr = json.optJSONArray(key) ?: return out
            for (i in 0 until LookParams.HSL_BANDS) {
                out[i] = if (i < arr.length()) arr.optDouble(i, 0.0).toFloat().nanOr(0f) else 0f
            }
            return out
        }

        fun curve(key: String): FloatArray {
            // Missing key must be TRUE identity [0,0,1,1]; a zero-filled array
            // sanitizes to a black-crushing curve and silently kills imports.
            val arr = json.optJSONArray(key) ?: return LookParams.IDENTITY_CURVE
            val out = FloatArray(4)
            out[0] = if (arr.length() > 0) arr.optDouble(0, 0.0).toFloat().nanOr(0.0f) else 0f
            out[1] = if (arr.length() > 1) arr.optDouble(1, 0.0).toFloat().nanOr(0.0f) else 0f
            out[2] = if (arr.length() > 2) arr.optDouble(2, 1.0).toFloat().nanOr(1.0f) else 1f
            out[3] = if (arr.length() > 3) arr.optDouble(3, 1.0).toFloat().nanOr(1.0f) else 1f
            return out
        }

        return LookParams(
            // The cube name lives in the JSON metadata but the on-disk file may
            // have been renamed during import; lutFileName is patched separately.
            intensity = json.optDouble("intensity", 1.0).toFloat().nanOr(1.0f),
            grain = json.optDouble("grain", 0.08).toFloat().nanOr(0.08f),
            halation = json.optDouble("halation", 0.15).toFloat().nanOr(0.15f),
            vignette = json.optDouble("vignette", 0.18).toFloat().nanOr(0.18f),
            exposureEv = json.optDouble("exposureEv", 0.0).toFloat().nanOr(0.0f),
            brightness = json.optDouble("brightness", 0.0).toFloat().nanOr(0.0f),
            contrast = json.optDouble("contrast", 1.0).toFloat().nanOr(1.0f),
            highlights = json.optDouble("highlights", 0.0).toFloat().nanOr(0.0f),
            shadows = json.optDouble("shadows", 0.0).toFloat().nanOr(0.0f),
            warmth = json.optDouble("warmth", 0.0).toFloat().nanOr(0.0f),
            bloom = json.optDouble("bloom", 0.0).toFloat().nanOr(0.0f),
            chromaAberration = json.optDouble("chromaAberration", 0.0).toFloat().nanOr(0.0f),
            grainSize = json.optDouble("grainSize", 1.0).toFloat().nanOr(1.0f),
            fade = json.optDouble("fade", 0.0).toFloat().nanOr(0.0f),
            lensSoftness = json.optDouble("lensSoftness", 0.0).toFloat().nanOr(0.0f),
            highlightRolloff = json.optDouble("highlightRolloff", 0.0).toFloat().nanOr(0.0f),
            colorGrain = json.optDouble("colorGrain", 0.0).toFloat().nanOr(0.0f),
            lightLeak = json.optDouble("lightLeak", 0.0).toFloat().nanOr(0.0f),
            blackFloor = json.optDouble("blackFloor", 0.0).toFloat().nanOr(0.0f),
            whites = json.optDouble("whites", 0.0).toFloat().nanOr(0.0f),
            blacks = json.optDouble("blacks", 0.0).toFloat().nanOr(0.0f),
            tint = json.optDouble("tint", 0.0).toFloat().nanOr(0.0f),
            vibrance = json.optDouble("vibrance", 0.0).toFloat().nanOr(0.0f),
            saturation = json.optDouble("saturation", 1.0).toFloat().nanOr(1.0f),
            clarity = json.optDouble("clarity", 0.0).toFloat().nanOr(0.0f),
            dehaze = json.optDouble("dehaze", 0.0).toFloat().nanOr(0.0f),
            splitShadowHue = json.optDouble("splitShadowHue", 30.0).toFloat().nanOr(30.0f),
            splitShadowSat = json.optDouble("splitShadowSat", 0.0).toFloat().nanOr(0.0f),
            splitHighlightHue = json.optDouble("splitHighlightHue", 210.0).toFloat().nanOr(210.0f),
            splitHighlightSat = json.optDouble("splitHighlightSat", 0.0).toFloat().nanOr(0.0f),
            splitBalance = json.optDouble("splitBalance", 0.0).toFloat().nanOr(0.0f),
            hslHue = bandArray("hslHue"),
            hslSat = bandArray("hslSat"),
            hslLum = bandArray("hslLum"),
            curveLuma = curve("curveLuma"),
            curveRed = curve("curveRed"),
            curveGreen = curve("curveGreen"),
            curveBlue = curve("curveBlue"),
            grainClump = json.optDouble("grainClump", 0.0).toFloat().nanOr(0.0f),
            halationContrast = json.optDouble("halationContrast", 0.0).toFloat().nanOr(0.0f),
            paperDmaxTint = json.optDouble("paperDmaxTint", 0.0).toFloat().nanOr(0.0f),
            cornerSoftness = json.optDouble("cornerSoftness", 0.0).toFloat().nanOr(0.0f),
            pushPull = json.optDouble("pushPull", 0.0).toFloat().nanOr(0.0f)
        ).clamped()
    }

    /** Suggested share filename for a preset: sanitized + `.phoslit`. */
    fun suggestedFileName(template: FilmTemplate): String {
        val safe = template.name
            .trim()
            .ifBlank { "phoslit-preset" }
            .replace(Regex("[^a-zA-Z0-9 ._()-]"), "")
            .replace(Regex("\\s+"), " ")
        return "$safe.$EXTENSION"
    }
}
