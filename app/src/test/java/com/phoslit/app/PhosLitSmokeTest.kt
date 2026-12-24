package com.phoslit.app

import com.phoslit.app.core.AspectRatio
import com.phoslit.app.core.CaptureMode
import com.phoslit.app.core.LookParams
import com.phoslit.app.lut.BuiltInFilmLuts
import com.phoslit.app.lut.CubeLutParser
import com.phoslit.app.templates.FilmTemplate
import com.phoslit.app.templates.PresetArchive
import com.phoslit.app.templates.PresetIcon
import com.phoslit.app.templates.TemplateStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 5th-pass smoke suite: fast, deterministic exercises of every critical JVM
 * surface (preset catalog + archive round-trip + hostile input, procedural
 * LUT generation + .cube parser, framing geometry, shader-wiring contract,
 * capture-mode cycle, updater guards). No Android runtime, no device.
 */
class PhosLitSmokeTest {

    private fun src(path: String): String =
        java.io.File("../$path").readText().replace("\r\n", "\n")

    // ---------------------------------------------------------------- 1

    @Test
    fun presetCatalogSanityEveryField() {
        val presets = TemplateStore.BuiltinPresets.all()
        assertTrue("catalog empty", presets.size >= 8)
        val iconKeys = PresetIcon.entries.map { it.key }.toSet()
        for (t in presets) {
            assertTrue("blank preset name", t.name.isNotBlank())
            assertTrue("${t.name}: invalid iconKey ${t.iconKey}", t.iconKey in iconKeys)
            assertTrue("${t.name}: bad accentHex ${t.accentHex}",
                Regex("#[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?").matches(t.accentHex))
            val look = t.toLookParams().clamped()
            // Finite on every scalar (explicit list: no kotlin-reflect needed).
            val values = scalarLookValues(look)
            for (v in values) {
                assertTrue("${t.name}: non-finite param $v", v.isFinite())
            }
            for (arr in listOf(look.hslHue, look.hslSat, look.hslLum,
                    look.curveLuma, look.curveRed, look.curveGreen, look.curveBlue)) {
                assertTrue("${t.name}: non-finite array value", arr.all { it.isFinite() })
            }
        }
        // Round-trip through the archive JSON writer/parser: zero data loss.
        for (t in presets) {
            val store = FakeLutStore()
            val bytes = ByteArrayOutputStream()
            PresetArchive.exportToStream(t, store, bytes)
            val back = PresetArchive.importFromStream(ByteArrayInputStream(bytes.toByteArray()), store)
            assertEquals("${t.name}: name drift", t.name, back.name)
            assertEquals("${t.name}: icon drift", t.iconKey, back.iconKey)
            assertEquals("${t.name}: accent drift", t.accentHex, back.accentHex)
            assertEquals("${t.name}: lut drift", t.lutFileName, back.lutFileName)
            assertLookEqual(t.toLookParams(), back.toLookParams(), t.name)
            assertNotEquals("${t.name}: import must mint a fresh id", t.id, back.id)
        }
    }

    @Test
    fun legacyAndSparseJsonLoadsOnNeutralFallbacks() {
        // A hand-written pre-schema archive: only the name survives, everything
        // else must land on neutral defaults, never null/NaN/throw.
        val json = """{"app":"phosLit","name":"Legacy Stock"}"""
        val store = FakeLutStore()
        val t = PresetArchive.importFromStream(ByteArrayInputStream(json.toByteArray()), store)
        assertEquals("Legacy Stock", t.name)
        assertEquals(1f, t.intensity, 0f)
        assertEquals(1f, t.saturation, 0f)
        // Grain falls back to the app's artistic default wash, not garbage.
        assertTrue("grain fallback ${t.grain} must stay in range", t.grain in 0f..0.4f)
        assertEquals(30f, t.splitShadowHue, 0f)
        assertEquals(LookParams.HSL_BANDS, t.hslHue.size)
        assertEquals(LookParams.IDENTITY_CURVE.toList(), t.curveLuma.toList())
    }

    // ---------------------------------------------------------------- 2

    @Test
    fun everyBuiltinLutGeneratesFiniteFullSizeTable() {
        for (key in listOf("jade_transit", "neon_fluor", "cobalt_98", "overpass_bleach",
                "rust_coast", "seaside_air", "matinee_35", "shoebox_94")) {
            val lut = runBlocking { BuiltInFilmLuts.get(key) }
            assertTrue("$key missing", lut != null)
            lut!!
            assertEquals("$key table size", 33, lut.size)
            assertEquals("$key float count", 33 * 33 * 33 * 3, lut.data.remaining())
            val data = lut.data.duplicate()
            data.position(0)
            while (data.hasRemaining()) {
                val v = data.get()
                assertTrue("$key non-finite", v.isFinite())
                assertTrue("$key out of [0,1]: $v", v in 0f..1f)
            }
            // Every film stock must actually deviate from identity somewhere.
            val corner = floatArrayOf(0.85f, 0.30f, 0.15f)
            val graded = FilmMath.sampleLut(lut, corner.copyOf())
            val deviation = (0..2).maxOf { ch -> kotlin.math.abs(graded[ch] - corner[ch]) }
            assertTrue("$key looks like an identity table (dev $deviation)", deviation > 0.01f)
        }
    }

    @Test
    fun cubeParserAcceptsGoodAndRejectsBad() {
        // Minimal valid 2x2x2 cube (red channel steps, G/B flat).
        val good = buildString {
            appendLine("# phosLit smoke cube")
            appendLine("LUT_3D_SIZE 2")
            appendLine("0 0 0")
            appendLine("1 0 0")
            appendLine("0 0.5 0")
            appendLine("1 0.5 0")
            appendLine("0 0 0.25")
            appendLine("1 0 0.25")
            appendLine("0 0.5 0.25")
            appendLine("1 0.5 0.25")
        }
        val lut = CubeLutParser.parse(good.toByteArray(), "smoke")
        assertEquals(2, lut.size)
        assertEquals(2 * 2 * 2 * 3, lut.data.remaining())
        // Identity via the factory parses back through the same contract.
        val identity = CubeLutParser.createIdentity(17)
        assertEquals(17 * 17 * 17 * 3, identity.data.remaining())

        // Malformed inputs must fail with a descriptive IllegalArgumentException,
        // never an OOM/IndexOutOfBounds/NPE.
        val bads = listOf(
            "LUT_3D_SIZE banana\n0 0 0",           // garbage size
            "0 0 0\n1 1 1",                        // no header
            "LUT_3D_SIZE 33\n0 0 0",               // truncated table
            ""                                     // empty
        )
        for (bad in bads) {
            try {
                CubeLutParser.parse(bad.toByteArray(), "smoke")
                fail("malformed cube accepted: <<$bad>>")
            } catch (e: IllegalArgumentException) {
                assertTrue("exception needs a message", e.message != null)
            }
        }
    }

    // ---------------------------------------------------------------- 3

    @Test
    fun aspectGeometrySmoke() {
        for (ratio in AspectRatio.entries) {
            for (frame in listOf(4000 to 3000, 3000 to 4000)) {
                val (w, h) = frame
                val (cw, ch) = ratio.cropSizeFor(w, h)
                assertTrue("${ratio.label} $w x $h -> $cw x $ch",
                    cw > 0 && ch > 0 && cw <= w && ch <= h)
                val r = ratio.ratioWidth / ratio.ratioHeight
                val expected = if (h >= w) minOf(r, 1f / r) else maxOf(r, 1f / r)
                assertEquals("${ratio.label} on $w x $h ratio drift",
                    expected, cw.toFloat() / ch, 1f / ch + 1f / cw + 0.01f)
            }
        }
        // Unknown persisted label must degrade to the default framing.
        assertEquals(AspectRatio.RATIO_4_3, AspectRatio.fromName("99:1"))
        assertEquals(AspectRatio.RATIO_4_3, AspectRatio.fromName(null))
    }

    // ---------------------------------------------------------------- 4

    @Test
    fun archiveCarriesCustomCubePayload() {
        val cube = buildString {
            appendLine("LUT_3D_SIZE 2")
            for (i in 0 until 8) appendLine("0.$i 0.5 1")
        }.toByteArray()
        val store = FakeLutStore()
        store.luts["my_stock.cube"] = cube
        val template = FilmTemplate(
            id = "orig-id", name = "Custom Carrier", iconKey = PresetIcon.entries.first().key,
            accentHex = "#FFAA00", lutFileName = "my_stock.cube", intensity = 1f,
            grain = 0.2f, halation = 0.3f, vignette = 0.1f
        )
        val bytes = ByteArrayOutputStream()
        PresetArchive.exportToStream(template, store, bytes)

        val imported = PresetArchive.importFromStream(
            ByteArrayInputStream(bytes.toByteArray()), store
        )
        assertNotEquals("fresh uuid required", template.id, imported.id)
        assertTrue("imported lut name must be collision-safe",
            imported.lutFileName != null && imported.lutFileName!!.startsWith("imported_"))
        assertLookEqual(template.toLookParams(), imported.toLookParams(), "Custom Carrier")
        // The cube payload must survive byte-identical inside the archive.
        val stored = store.readLutBytes(imported.lutFileName!!)
        assertTrue("lut payload lost", stored != null && stored.contentEquals(cube))
    }

    @Test
    fun hostileArchiveEntriesRejected() {
        val store = FakeLutStore()
        // (a) traversal lutFileName inside preset.json.
        val hostile = ByteArrayOutputStream()
        ZipOutputStream(hostile).apply {
            putNextEntry(ZipEntry("preset.json"))
            write("""{"name":"Evil","lutFileName":"../evil.cube"}""".toByteArray())
            closeEntry()
            putNextEntry(ZipEntry("lut.cube"))
            write("junk".toByteArray())
            closeEntry()
            finish()
        }
        try {
            PresetArchive.importFromStream(
                ByteArrayInputStream(hostile.toByteArray()), store
            )
            fail("traversal lutFileName accepted")
        } catch (e: IllegalArgumentException) {
            assertTrue("must name the offender", e.message!!.contains("lutFileName"))
        }
        assertTrue("nothing may reach the fake store on rejection", store.luts.isEmpty())

        // (b) zip-slip entry names are never extracted, even when preset.json is valid.
        val slip = ByteArrayOutputStream()
        ZipOutputStream(slip).apply {
            putNextEntry(ZipEntry("preset.json"))
            write("""{"name":"Slip","lutFileName":"lut.cube"}""".toByteArray())
            closeEntry()
            putNextEntry(ZipEntry("../escaped.cube"))
            write("payload".toByteArray())
            closeEntry()
            finish()
        }
        val t = PresetArchive.importFromStream(
            ByteArrayInputStream(slip.toByteArray()), store
        )
        // The escaped entry is simply ignored (no lut.cube present); only the
        // declared-and-read entries may be stored.
        assertTrue("escaped entry written", store.luts.keys.none { it.contains("..") })
        assertEquals("Slip", t.name)

        // (c) JSON over the hard size cap is refused, not buffered forever.
        val bomb = ByteArrayOutputStream()
        ZipOutputStream(bomb).apply {
            putNextEntry(ZipEntry("preset.json"))
            write(ByteArray((PresetArchive.MAX_JSON_BYTES + 1024).toInt()) { 'a'.code.toByte() })
            closeEntry()
            finish()
        }
        try {
            PresetArchive.importFromStream(ByteArrayInputStream(bomb.toByteArray()), store)
            fail("oversized json accepted")
        } catch (e: IllegalArgumentException) {
            assertTrue("size refusal message", e.message!!.contains("exceeds"))
        }
    }

    // ---------------------------------------------------------------- 5

    @Test
    fun shaderUniformWiringAndSamplerSwapSmoke() {
        val renderer = src("app/src/main/java/com/phoslit/app/gl/LutRenderer.kt")
        val baker = src("app/src/main/java/com/phoslit/app/gl/OffscreenFilmBaker.kt")
        val declared = Regex("""uniform (?:highp |mediump )?\w+ (u\w+);""")
            .findAll(renderer).map { it.groupValues[1] }.toSet()
        assertTrue("expected the full uniform set, found ${declared.size}", declared.size >= 50)
        for (u in declared) {
            assertTrue("$u: no quoted lookup in renderer",
                renderer.contains("\"$u\""))
            assertTrue("$u: no quoted lookup in baker",
                baker.contains("\"$u\""))
        }
        // Baker variants must swap the external-OES sampler for a plain 2D one
        // AND drop the extension directive entirely.
        assertTrue(renderer.contains("""THRESHOLD_FRAGMENT_BAKER_SHADER = thresholdFragment("", SAMPLER_2D)"""))
        assertTrue(renderer.contains("""COMPOSITE_FRAGMENT_BAKER_SHADER = compositeFragment("", SAMPLER_2D)"""))
        assertTrue(renderer.contains("SAMPLER_2D = \"uniform sampler2D uCameraTex;\""))
        assertTrue("baker GLSL must never request the external extension",
            !Regex("extension GL_OES_EGL_image_external").containsMatchIn(baker))
    }

    // ---------------------------------------------------------------- 6

    @Test
    fun captureModeCyclesAndParsesSafely() {
        var mode = CaptureMode.RAW_PLUS_FILM
        val seen = mutableListOf(mode)
        repeat(3) { mode = mode.next(); seen += mode }
        assertEquals(
            listOf(CaptureMode.RAW_PLUS_FILM, CaptureMode.FILM_ONLY,
                CaptureMode.RAW_ONLY, CaptureMode.RAW_PLUS_FILM),
            seen
        )
        assertEquals("RAW + FILM", CaptureMode.RAW_PLUS_FILM.badgeText)
        assertEquals("FILM JPG", CaptureMode.FILM_ONLY.badgeText)
        assertEquals("RAW ONLY", CaptureMode.RAW_ONLY.badgeText)
        // Persistence keys parse defensively (enum names are the stored keys).
        assertEquals(CaptureMode.RAW_ONLY, CaptureMode.fromName("RAW_ONLY"))
        assertEquals(CaptureMode.RAW_PLUS_FILM, CaptureMode.fromName("garbage"))
        assertEquals(CaptureMode.RAW_PLUS_FILM, CaptureMode.fromName(null))
    }

    @Test
    fun updaterRedirectGuardSmoke() {
        val updater = src("app/src/main/java/com/phoslit/app/updater/GitHubUpdater.kt")
        assertTrue("authenticated connection must not auto-follow redirects",
            updater.contains("instanceFollowRedirects = false"))
        assertTrue("redirect hop must be a fresh unauthenticated connection",
            Regex("openConnection\\(\\) as HttpURLConnection\\).apply \\{[\\s\\S]{0,120}instanceFollowRedirects = true").containsMatchIn(updater) &&
                !Regex("setRequestProperty\\(\"Authorization\"[\\s\\S]{0,80}instanceFollowRedirects = true").containsMatchIn(updater))
        assertTrue("installs must be gated on the permission",
            updater.contains("canRequestPackageInstalls()"))
        assertTrue("downloads must land in cacheDir/updates",
            updater.contains("File(context.cacheDir, \"updates\""))
    }

    // ------------------------------------------------------------------ utils

    private fun scalarLookValues(l: LookParams): List<Float> = with(l) {
        listOf(intensity, exposureEv, brightness, contrast, highlights, shadows,
            whites, blacks, warmth, tint, vibrance, saturation, clarity, dehaze,
            splitShadowHue, splitShadowSat, splitHighlightHue, splitHighlightSat,
            splitBalance, bloom, halation, halationContrast, chromaAberration,
            grain, grainSize, grainClump, colorGrain, fade, vignette,
            cornerSoftness, lensSoftness, highlightRolloff, lightLeak,
            blackFloor, paperDmaxTint, pushPull)
    }

    private fun assertLookEqual(a: LookParams, b: LookParams, label: String) {
        val names = listOf("intensity", "exposureEv", "brightness", "contrast",
            "highlights", "shadows", "whites", "blacks", "warmth", "tint",
            "vibrance", "saturation", "clarity", "dehaze", "splitShadowHue",
            "splitShadowSat", "splitHighlightHue", "splitHighlightSat",
            "splitBalance", "bloom", "halation", "halationContrast",
            "chromaAberration", "grain", "grainSize", "grainClump",
            "colorGrain", "fade", "vignette", "cornerSoftness", "lensSoftness",
            "highlightRolloff", "lightLeak", "blackFloor", "paperDmaxTint",
            "pushPull")
        val va = scalarLookValues(a)
        val vb = scalarLookValues(b)
        for (i in names.indices) {
            assertEquals("$label: ${names[i]} drifted on round-trip", va[i], vb[i], 1e-5f)
        }
        for ((na, nb) in listOf(
                a.hslHue to b.hslHue, a.hslSat to b.hslSat, a.hslLum to b.hslLum,
                a.curveLuma to b.curveLuma, a.curveRed to b.curveRed,
                a.curveGreen to b.curveGreen, a.curveBlue to b.curveBlue
        )) {
            assertEquals("$label: array length drifted", na.size, nb.size)
            for (i in na.indices) {
                assertEquals("$label: array item $i drifted", na[i], nb[i], 1e-5f)
            }
        }
    }

    private class FakeLutStore : PresetArchive.PresetLutStorage {
        val luts = LinkedHashMap<String, ByteArray>()
        override fun readLutBytes(fileName: String): ByteArray? = luts[fileName]
        override fun saveLutBytes(displayName: String, bytes: ByteArray): String {
            val safe = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            luts[safe] = bytes
            return safe
        }
    }
}
