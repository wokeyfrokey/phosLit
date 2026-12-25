package com.phoslit.app.templates

import com.phoslit.app.core.LookParams
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Contract tests for the `.phoslit` archive format: schema completeness, safe
 * ZIP extraction, and bit-identical export -> import round-trips. reelLits
 * reads this exact container, so the asserted key set IS the public spec.
 */
class PresetArchiveTest {

    private class FakeLutStorage : PresetArchive.PresetLutStorage {
        var lutBytes: ByteArray? = null
        var savedLutBytes: ByteArray? = null
        var savedName: String? = null

        override fun readLutBytes(fileName: String): ByteArray? = lutBytes

        // Mirrors the real TemplateStore sanitizer (imported_ prefix survives).
        override fun saveLutBytes(displayName: String, bytes: ByteArray): String {
            savedLutBytes = bytes
            val sanitized = displayName
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .replace(Regex("[^a-zA-Z0-9._-]"), "_")
                .ifBlank { "lut_${System.currentTimeMillis()}.cube" }
            savedName = if (sanitized.endsWith(".cube", ignoreCase = true)) {
                sanitized
            } else {
                "$sanitized.cube"
            }
            return savedName!!
        }
    }

    private fun richTemplate(): FilmTemplate = FilmTemplate(
        id = "local-id-123",
        name = "Matinee 35",
        iconKey = "prism",
        accentHex = "#30D158",
        lutFileName = "sunset2383.cube",
        intensity = 0.73f,
        grain = 0.31f,
        halation = 0.22f,
        vignette = 0.44f,
        exposureEv = 0.35f,
        brightness = 0.12f,
        contrast = 1.18f,
        highlights = -0.3f,
        shadows = 0.25f,
        warmth = 0.18f,
        bloom = 0.2f,
        chromaAberration = 0.15f,
        grainSize = 1.4f,
        fade = 0.1f,
        lensSoftness = 0.2f,
        highlightRolloff = 0.3f,
        colorGrain = 0.25f,
        lightLeak = 0.4f,
        blackFloor = 0.05f,
        whites = 0.1f,
        blacks = -0.2f,
        tint = 0.05f,
        vibrance = 0.3f,
        saturation = 0.9f,
        clarity = 0.2f,
        dehaze = -0.1f,
        splitShadowHue = 45f,
        splitShadowSat = 0.3f,
        splitHighlightHue = 200f,
        splitHighlightSat = 0.2f,
        splitBalance = -0.15f,
        hslHue = FloatArray(LookParams.HSL_BANDS) { it * 0.03f - 0.1f },
        hslSat = FloatArray(LookParams.HSL_BANDS) { it * 0.05f - 0.2f },
        hslLum = FloatArray(LookParams.HSL_BANDS) { it * 0.01f },
        curveLuma = floatArrayOf(0f, 0.1f, 0.5f, 0.9f, 1f).copyOf(4),
        curveRed = floatArrayOf(0f, 0.2f, 0.8f, 1f),
        curveGreen = floatArrayOf(0f, 0.05f, 0.95f, 1f),
        curveBlue = floatArrayOf(0f, 0.3f, 0.7f, 1f),
        grainClump = 0.6f,
        halationContrast = 0.4f,
        paperDmaxTint = 0.2f,
        cornerSoftness = 0.8f,
        pushPull = -0.5f
    )

    private fun zipEntries(bytes: ByteArray): Map<String, ByteArray> {
        val out = mutableMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                out[entry.name] = zip.readBytes()
            }
        }
        return out
    }

    /** Bit-exact LookParams comparison (FloatArray fields need element checks). */
    private fun assertLookIdentical(expected: LookParams, actual: LookParams) {
        val eVals = expected.javaClass.declaredFields.filter { it.type == Float::class.java }
        val aVals = actual.javaClass.declaredFields.filter { it.type == Float::class.java }
        assertEquals(
            "LookParams float field sets differ",
            eVals.map { it.name }.sorted(), aVals.map { it.name }.sorted()
        )
        for (field in eVals) {
            field.isAccessible = true
            assertEquals(
                "field '${field.name}' drifted through the .phoslit round trip",
                field.get(expected), field.get(actual)
            )
        }
        for (pair in listOf(
            expected.hslHue to actual.hslHue,
            expected.hslSat to actual.hslSat,
            expected.hslLum to actual.hslLum,
            expected.curveLuma to actual.curveLuma,
            expected.curveRed to actual.curveRed,
            expected.curveGreen to actual.curveGreen,
            expected.curveBlue to actual.curveBlue
        )) {
            assertTrue("float array drifted: ${pair.first.toList()} vs ${pair.second.toList()}",
                pair.first.contentEquals(pair.second))
        }
    }

    @Test
    fun everyTemplateFieldIsSerialised() {
        val store = FakeLutStorage()
        store.lutBytes = "0 1 2\n".toByteArray()
        val out = ByteArrayOutputStream()
        PresetArchive.exportToStream(richTemplate(), store, out)

        val entries = zipEntries(out.toByteArray())
        assertTrue("preset.json must be in the archive", entries.containsKey(PresetArchive.JSON_ENTRY))
        assertTrue("custom cube must be embedded", entries.containsKey(PresetArchive.LUT_ENTRY))
        val json = JSONObject(String(entries.getValue(PresetArchive.JSON_ENTRY), Charsets.UTF_8))
        // The public v1 spec key set. Any new FilmTemplate/LookParams field must
        // be added to PresetArchive or this gate goes red.
        val required = listOf(
            "schemaVersion", "app", "name", "iconKey", "accentHex", "lutFileName",
            "intensity", "exposureEv", "brightness", "contrast", "highlights",
            "shadows", "warmth", "grain", "grainSize", "grainClump", "halation",
            "halationContrast", "bloom", "chromaAberration", "fade", "paperDmaxTint",
            "lensSoftness", "cornerSoftness", "highlightRolloff", "colorGrain",
            "lightLeak", "pushPull", "vignette", "blackFloor", "whites", "blacks",
            "tint", "vibrance", "saturation", "clarity", "dehaze", "splitShadowHue",
            "splitShadowSat", "splitHighlightHue", "splitHighlightSat", "splitBalance",
            "hslHue", "hslSat", "hslLum", "curveLuma", "curveRed", "curveGreen",
            "curveBlue"
        )
        for (key in required) {
            assertTrue("preset.json missing '$key'", json.has(key))
        }
        assertEquals(1, json.getInt("schemaVersion"))
        assertEquals("phosLit", json.getString("app"))
    }

    @Test
    fun exportImportRoundTripPreservesEveryParameter() {
        val store = FakeLutStorage()
        val lut = ByteArray(4096) { (it % 251).toByte() }
        store.lutBytes = lut

        val out = ByteArrayOutputStream()
        PresetArchive.exportToStream(richTemplate(), store, out)

        val imported = PresetArchive.importFromStream(
            ByteArrayInputStream(out.toByteArray()), store
        )
        // Metadata + relocated custom LUT.
        assertEquals("Matinee 35", imported.name)
        assertEquals("prism", imported.iconKey)
        assertEquals("#30D158", imported.accentHex)
        assertTrue(
            "imported cube name must be collision-safe: ${imported.lutFileName}",
            imported.lutFileName != null && imported.lutFileName.startsWith("imported_") &&
                imported.lutFileName.endsWith(".cube")
        )
        assertNotEquals("sunset2383.cube", imported.lutFileName)
        assertEquals(lut.toList(), store.savedLutBytes?.toList())
        assertNotEquals("imported id must be a fresh UUID", "local-id-123", imported.id)

        // Every grading number, bit-identical.
        assertLookIdentical(richTemplate().toLookParams(), imported.toLookParams())
    }

    @Test
    fun builtinLutExportsWithoutEmbeddedCube() {
        val store = FakeLutStorage()
        store.lutBytes = "should-never-be-read".toByteArray()
        val template = richTemplate().copy(lutFileName = "builtin:legacy", name = "Std")
        val out = ByteArrayOutputStream()
        PresetArchive.exportToStream(template, store, out)

        val entries = zipEntries(out.toByteArray())
        assertNull("builtin LUTs must not embed lut.cube", entries[PresetArchive.LUT_ENTRY])
        val imported = PresetArchive.importFromStream(
            ByteArrayInputStream(out.toByteArray()), store
        )
        assertEquals("builtin:legacy", imported.lutFileName)
        assertNull(store.savedLutBytes)
    }

    @Test
    fun missingCustomLutStillExportsJsonOnly() {
        val store = FakeLutStorage()
        store.lutBytes = null // cube referenced but gone from disk
        val out = ByteArrayOutputStream()
        PresetArchive.exportToStream(richTemplate(), store, out)
        val entries = zipEntries(out.toByteArray())
        assertNull(entries[PresetArchive.LUT_ENTRY])
        // Import must not choke: the template keeps the (dangling) lut name.
        val imported = PresetArchive.importFromStream(
            ByteArrayInputStream(out.toByteArray()), store
        )
        assertEquals("sunset2383.cube", imported.lutFileName)
    }

    @Test
    fun plainJsonFallbackImportWorks() {
        val json = JSONObject()
            .put("name", "Handcrafted")
            .put("contrast", 1.5)
            .put("pushPull", 0.4)
            .put("lutFileName", JSONObject.NULL)
            .put("unknownFutureField", 42)
            .toString()
        val store = FakeLutStorage()
        val imported = PresetArchive.importFromStream(
            ByteArrayInputStream(json.toByteArray(Charsets.UTF_8)), store
        )
        assertEquals("Handcrafted", imported.name)
        assertEquals(1.5f, imported.contrast, 0f)
        assertEquals(0.4f, imported.pushPull, 0f)
        assertNull(imported.lutFileName)
        // Missing keys fall back to neutral defaults, unknown keys ignored.
        assertEquals(1.0f, imported.saturation, 0f)
        assertEquals(0.0f, imported.grainClump, 0f)
        assertEquals(30.0f, imported.splitShadowHue, 0f)
    }

    @Test
    fun unsafeArchiveEntriesAreRejected() {
        val store = FakeLutStorage()
        val bad = JSONObject()
            .put("lutFileName", "../evil.cube")
            .put("schemaVersion", 99)
            .toString()
            .toByteArray(Charsets.UTF_8)
        val zip = ByteArrayOutputStream()
        ZipOutputStream(zip).use { out ->
            out.putNextEntry(ZipEntry(PresetArchive.JSON_ENTRY))
            out.write(bad)
            out.closeEntry()
            out.putNextEntry(ZipEntry(PresetArchive.LUT_ENTRY))
            out.write(ByteArray(16))
            out.closeEntry()
            out.putNextEntry(ZipEntry("evil.txt"))
            out.write("junk".toByteArray())
            out.closeEntry()
        }
        try {
            PresetArchive.importFromStream(ByteArrayInputStream(zip.toByteArray()), store)
            throw AssertionError("path traversal in lutFileName must be rejected")
        } catch (expected: IllegalArgumentException) {
        }
        assertNull(store.savedLutBytes)

        // Oversized lut.cube must be rejected too (zip-bomb guard). Zeros
        // compress to almost nothing, so the probe stays cheap on the JVM.
        val fatZip = ByteArrayOutputStream()
        ZipOutputStream(fatZip).use { out ->
            out.putNextEntry(ZipEntry(PresetArchive.JSON_ENTRY))
            out.write("{}".toByteArray())
            out.closeEntry()
            out.putNextEntry(ZipEntry(PresetArchive.LUT_ENTRY))
            val limit = PresetArchive.MAX_LUT_BYTES.toInt() + 1
            var written = 0
            while (written < limit) {
                val block = minOf(65536, limit - written)
                out.write(ByteArray(block))
                written += block
            }
            out.closeEntry()
        }
        try {
            PresetArchive.importFromStream(ByteArrayInputStream(fatZip.toByteArray()), store)
            throw AssertionError("oversized lut.cube must be rejected")
        } catch (expected: IllegalArgumentException) {
        }
        assertNull(store.savedLutBytes)
    }
}
