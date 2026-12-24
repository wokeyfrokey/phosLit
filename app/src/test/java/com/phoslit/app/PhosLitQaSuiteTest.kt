package com.phoslit.app

import com.phoslit.app.core.AspectRatio
import com.phoslit.app.core.CaptureMode
import com.phoslit.app.core.LookParams
import com.phoslit.app.core.ToneCurveMath
import com.phoslit.app.lut.BuiltInFilmLuts
import com.phoslit.app.lut.CubeLutParser
import com.phoslit.app.templates.FilmTemplate
import com.phoslit.app.templates.PresetArchive
import com.phoslit.app.templates.PresetIcon
import com.phoslit.app.templates.TemplateStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 6th-pass comprehensive QA suite: negative/corrupt input handling, cross-app
 * .phoslit interoperability, extreme math stress, halation/geometry parity,
 * state-machine persistence, and release manifest/updater contracts. Pure JVM,
 * deterministic, no Android runtime.
 */
class PhosLitQaSuiteTest {

    private fun src(path: String): String =
        File("../$path").readText().replace("\r\n", "\n")

    // ============================================== 1. negative & corrupt input

    @Test
    fun malformedCubePayloadsFailCleanly() {
        val garbage = ByteArray(4096) { (it * 137 % 256).toByte() } // non-UTF8 soup
        val cases = mapOf(
            "empty" to ByteArray(0),
            "non-utf8" to garbage,
            "size-too-large" to "LUT_3D_SIZE 200\n0 0 0".toByteArray(),
            "size-zero" to "LUT_3D_SIZE 0\n0 0 0".toByteArray(),
            "header-count-mismatch" to ("LUT_3D_SIZE 33\n" + "0 0 0\n".repeat(2)).toByteArray(),
            "table-overflow" to ("LUT_3D_SIZE 2\n" + "1 1 1\n".repeat(20)).toByteArray()
        )
        for ((label, bytes) in cases) {
            try {
                CubeLutParser.parse(bytes, "qa")
                fail("$label: malformed cube accepted")
            } catch (e: IllegalArgumentException) {
                assertTrue("$label: messageless rejection", !e.message.isNullOrBlank())
            }
            // Any other exception type (OOM, IndexOutOfBounds, NPE) fails the
            // test by propagating uncaught.
        }
    }

    @Test
    fun nonFiniteArchiveValuesNeutralize() {
        // org.json leniently turns "NaN" strings and bare NaN tokens into
        // Double.NaN; every one of them must land back on the neutral default,
        // and out-of-range numbers must clamp finite at the render boundary.
        val json = """
            {"name":"Poisoned",
             "grain":"NaN", "halation":NaN, "vignette":"nan",
             "pushPull":NaN, "grainSize":"Infinity",
             "splitShadowHue":1e30, "saturation":-5, "intensity":42,
             "curveLuma":["NaN", 0.5, 0.5, 1]}
        """.trimIndent()
        val store = QaLutStore()
        val t = try {
            PresetArchive.importFromStream(ByteArrayInputStream(json.toByteArray()), store)
        } catch (e: org.json.JSONException) {
            return // strict parser refusal is also a clean outcome.
        }
        val look = t.toLookParams()
        for ((name, v) in mapOf(
                "grain" to look.grain, "halation" to look.halation,
                "vignette" to look.vignette, "pushPull" to look.pushPull,
                "grainSize" to look.grainSize, "saturation" to look.saturation,
                "intensity" to look.intensity, "splitShadowHue" to look.splitShadowHue
        )) {
            assertTrue("$name=$v survived the parser", v.isFinite())
        }
        assertTrue("NaN curve point survived",
            look.curveLuma.all { it.isFinite() } && look.curveLuma.isNotEmpty())
        val clamped = look.clamped()
        val all = listOf(
            clamped.intensity, clamped.grain, clamped.halation, clamped.vignette,
            clamped.exposureEv, clamped.contrast, clamped.grainSize,
            clamped.saturation, clamped.pushPull, clamped.splitShadowHue
        )
        assertTrue("clamped() leaked non-finite", all.all { it.isFinite() })
        // NaN lands back on each field's documented neutral default (the
        // store's artistic wash), never on garbage or zero-crushed values.
        assertEquals(0.08f, clamped.grain, 1e-6f)
        assertEquals(0.15f, clamped.halation, 1e-6f)
        assertEquals(0.18f, clamped.vignette, 1e-6f)
        assertEquals(1f, clamped.intensity, 1e-6f)
        // "Infinity" is refused by the JSON layer (or clamped by clamped()):
        // either way grainSize must land inside its real band, not NaN.
        assertTrue("grainSize escaped its band: ${clamped.grainSize}",
            clamped.grainSize in 0.5f..2.5f)
        // A poisoned template must also serialize without org.json throwing.
        JSONObject().apply { all.forEachIndexed { i, v -> put("v$i", v.toDouble()) } }
            .toString()
    }

    @Test
    fun legacyArchiveMissingOptFieldsIsSafe() {
        // Pre-grading-era preset: none of the newer fields exist.
        val json = """{"name":"Ancient","lutFileName":null,"grain":0.2}"""
        val t = PresetArchive.importFromStream(
            ByteArrayInputStream(json.toByteArray()), QaLutStore()
        )
        val look = t.toLookParams()
        assertEquals(0f, look.grainClump, 1e-6f)
        assertEquals(0f, look.halationContrast, 1e-6f)
        assertEquals(0f, look.paperDmaxTint, 1e-6f)
        assertEquals(0f, look.cornerSoftness, 1e-6f)
        assertEquals(0f, look.pushPull, 1e-6f)
        assertEquals(LookParams.IDENTITY_CURVE.toList(), look.curveLuma.toList())
        assertEquals(LookParams.HSL_BANDS, look.hslHue.size)
        assertEquals(1f, look.saturation, 1e-6f)
        assertEquals(1f, look.contrast, 1e-6f)
        // The whole look must survive the render-boundary clamp finite.
        val baked = look.clamped()
        assertTrue("clamped curve leaked NaN", baked.curveLuma.all { it.isFinite() })
        assertTrue("clamped bands leaked NaN",
            baked.hslHue.all { it.isFinite() } && baked.hslSat.all { it.isFinite() } &&
                baked.hslLum.all { it.isFinite() })
    }

    @Test
    fun templateStoreCorruptJsonGate() {
        // The on-device store must self-heal: any parse failure falls back to
        // the curated defaults AND rewrites the corrupt preference blob.
        val store = src("app/src/main/java/com/phoslit/app/templates/TemplateStore.kt")
        assertTrue("loadTemplates must catch-all and restore defaults",
            Regex("catch \\(_: Exception\\) \\{\\s*val defaults = defaultTemplates\\(\\)\\s*saveTemplates\\(defaults\\)")
                .containsMatchIn(store))
        assertTrue("empty store must seed defaults",
            Regex("raw\\.isNullOrBlank\\(\\)\\) \\{\\s*val defaults = defaultTemplates\\(\\)")
                .containsMatchIn(store))
        // Every scalar in the reader must be NaN-guarded.
        val guards = Regex("optDouble\\(\"\\w+\", [-0-9.]+\\)\\.toFloat\\(\\)\\.nanOr").findAll(store).count()
        assertTrue("expected 30+ NaN-guarded store fields, found $guards", guards >= 30)
    }

    @Test
    fun hostileZipArchivesRejected() {
        val store = QaLutStore()
        // (a) ZIP without preset.json is not a preset at all.
        val noJson = ByteArrayOutputStream()
        ZipOutputStream(noJson).apply {
            putNextEntry(ZipEntry("lut.cube"))
            write("LUT_3D_SIZE 2\n".toByteArray())
            closeEntry()
            finish()
        }
        try {
            PresetArchive.importFromStream(
                ByteArrayInputStream(noJson.toByteArray()), store
            )
            fail("archive without preset.json accepted")
        } catch (e: IllegalArgumentException) {
            assertTrue("rejection must name preset.json", e.message!!.contains("preset.json"))
        }

        // (b) preset.json beyond the hard size cap is refused mid-stream.
        val bloated = ByteArrayOutputStream()
        ZipOutputStream(bloated).apply {
            putNextEntry(ZipEntry("preset.json"))
            write(ByteArray((PresetArchive.MAX_JSON_BYTES + 1).toInt()) { 'a'.code.toByte() })
            closeEntry()
            finish()
        }
        try {
            PresetArchive.importFromStream(
                ByteArrayInputStream(bloated.toByteArray()), store
            )
            fail("oversized preset.json accepted")
        } catch (e: IllegalArgumentException) {
            assertTrue("size refusal message", e.message!!.contains("exceeds"))
        }

        // (c) lut.cube beyond its cap cannot OOM the importer either.
        val fatLut = ByteArrayOutputStream()
        ZipOutputStream(fatLut).apply {
            putNextEntry(ZipEntry("preset.json"))
            write("""{"name":"Bomb","lutFileName":"lut.cube"}""".toByteArray())
            closeEntry()
            putNextEntry(ZipEntry("lut.cube"))
            write(ByteArray(1 shl 20) { '0'.code.toByte() }) // stream 1 MB+ over cap
            // ZipOutputStream compresses zeros flat, so keep writing until the
            // inflater-side cap trips (readLimited counts decoded bytes).
            write(ByteArray(16 shl 20) { '0'.code.toByte() })
            closeEntry()
            finish()
        }
        try {
            PresetArchive.importFromStream(
                ByteArrayInputStream(fatLut.toByteArray()), store
            )
            fail("oversized lut.cube accepted")
        } catch (e: IllegalArgumentException) {
            assertTrue("lut size refusal message", e.message!!.contains("exceeds"))
        }
    }

    // ============================================== 2. cross-app .phoslit interop

    @Test
    fun reelLitMotionKeysRideAlongWithoutLoss() {
        // A .phoslit authored by reelLit carries extra motion keys. Importing
        // it in phosLit must succeed and keep every shared LookParams value.
        val original = TemplateStore.BuiltinPresets.all().first { it.vignette > 0f || it.grain > 0f }
        val json = PresetArchive.presetJson(original).apply {
            put("gateWeave", 0.4)
            put("imperfectionShake", 0.1)
            put("rollingShake", 0.7)
            put("flicker", 0.25)
            put("aspectGate", "1.85:1")
        }
        val store = QaLutStore()
        val t = PresetArchive.importFromStream(
            ByteArrayInputStream(json.toString().toByteArray()), store
        )
        assertEquals(original.name, t.name)
        assertEquals(original.iconKey, t.iconKey)
        assertEquals(original.accentHex, t.accentHex)
        assertNotEquals("fresh id required", original.id, t.id)
        val a = original.toLookParams()
        val b = t.toLookParams()
        assertEquals(a.grain, b.grain, 1e-5f)
        assertEquals(a.halation, b.halation, 1e-5f)
        assertEquals(a.vignette, b.vignette, 1e-5f)
        assertEquals(a.pushPull, b.pushPull, 1e-5f)
        assertEquals(a.splitShadowHue, b.splitShadowHue, 1e-5f)
        assertEquals(a.curveLuma.toList(), b.curveLuma.toList())
        assertEquals(a.hslHue.toList(), b.hslHue.toList())
    }

    @Test
    fun exportBundlesCubeForCustomAndOmitsForBuiltin() {
        val store = QaLutStore()
        val cube = ("LUT_3D_SIZE 2\n" + "0.5 0.5 0.5\n".repeat(8)).toByteArray()
        store.luts["custom_stock.cube"] = cube
        val custom = FilmTemplate(
            id = "c1", name = "Carrier", iconKey = PresetIcon.entries.first().key,
            accentHex = "#FFAA00", lutFileName = "custom_stock.cube",
            intensity = 1f, grain = 0.1f, halation = 0.2f, vignette = 0.3f
        )
        val out = ByteArrayOutputStream()
        PresetArchive.exportToStream(custom, store, out)
        assertEquals(setOf(PresetArchive.JSON_ENTRY, PresetArchive.LUT_ENTRY),
            zipNames(out.toByteArray()))

        // Builtin procedural stock: no cube bytes exist -> json-only archive.
        val builtin = FilmTemplate(
            id = "b1", name = "Stock", iconKey = PresetIcon.entries.first().key,
            accentHex = "#FFAA00", lutFileName = BuiltInFilmLuts.PREFIX + "matinee_35",
            intensity = 1f, grain = 0.1f, halation = 0.2f, vignette = 0.3f
        )
        val out2 = ByteArrayOutputStream()
        PresetArchive.exportToStream(builtin, store, out2)
        assertEquals(setOf(PresetArchive.JSON_ENTRY), zipNames(out2.toByteArray()))

        // And the custom archive re-imports with a collision-safe name.
        val reimported = PresetArchive.importFromStream(
            ByteArrayInputStream(out.toByteArray()), store
        )
        assertTrue("re-imported lut name must be collision-safe",
            reimported.lutFileName!!.startsWith("imported_"))
        assertNotEquals(custom.id, reimported.id)
    }

    // ============================================== 3. boundary & extreme stress

    private fun extremes(minimum: Boolean, mixed: Boolean = false): LookParams {
        fun pair(lo: Float, hi: Float, index: Int): Float = when {
            mixed && index % 2 == 1 -> hi
            else -> if (minimum) lo else hi
        }
        val bounds = listOf(
            0f to 1f,      // intensity
            0f to 0.4f,    // grain
            0f to 1f,      // halation
            0f to 1f,      // vignette
            -2f to 2f,     // exposureEv
            -0.5f to 0.5f, // brightness
            0.5f to 1.5f,  // contrast
            -1f to 1f,     // highlights
            -1f to 1f,     // shadows
            -1f to 1f,     // warmth
            0f to 1f,      // bloom
            0f to 1f,      // chromaAberration
            0.5f to 2.5f,  // grainSize
            0f to 1f,      // fade
            0f to 1f,      // lensSoftness
            0f to 1f,      // highlightRolloff
            0f to 1f,      // colorGrain
            0f to 1f,      // lightLeak
            0f to 1f,      // blackFloor
            -1f to 1f,     // whites
            -1f to 1f,     // blacks
            -1f to 1f,     // tint
            -1f to 1f,     // vibrance
            0f to 2f,      // saturation
            -1f to 1f,     // clarity
            -1f to 1f,     // dehaze
            0f to 360f,    // splitShadowHue
            0f to 1f,      // splitShadowSat
            0f to 360f,    // splitHighlightHue
            0f to 1f,      // splitHighlightSat
            -1f to 1f,     // splitBalance
            0f to 1f,      // grainClump
            0f to 1f,      // halationContrast
            0f to 1f,      // paperDmaxTint
            0f to 1f,      // cornerSoftness
            -2f to 2f      // pushPull
        )
        fun v(i: Int) = pair(bounds[i].first, bounds[i].second, i)
        return LookParams(
            intensity = v(0), grain = v(1), halation = v(2), vignette = v(3),
            exposureEv = v(4), brightness = v(5), contrast = v(6),
            highlights = v(7), shadows = v(8), warmth = v(9), bloom = v(10),
            chromaAberration = v(11), grainSize = v(12), fade = v(13),
            lensSoftness = v(14), highlightRolloff = v(15), colorGrain = v(16),
            lightLeak = v(17), blackFloor = v(18), whites = v(19),
            blacks = v(20), tint = v(21), vibrance = v(22), saturation = v(23),
            clarity = v(24), dehaze = v(25), splitShadowHue = v(26),
            splitShadowSat = v(27), splitHighlightHue = v(28),
            splitHighlightSat = v(29), splitBalance = v(30),
            grainClump = v(31), halationContrast = v(32),
            paperDmaxTint = v(33), cornerSoftness = v(34), pushPull = v(35)
        )
    }

    @Test
    fun allBoundsStacksStayFiniteAndInBand() {
        val uvs = listOf(floatArrayOf(0.5f, 0.5f), floatArrayOf(0.07f, 0.93f), floatArrayOf(0.93f, 0.07f))
        val grays = listOf(0f, 0.5f, 1f)
        for (mode in listOf(
                "all-min" to extremes(minimum = true),
                "all-max" to extremes(minimum = false),
                "mixed" to extremes(minimum = true, mixed = true)
        )) {
            for (g in grays) {
                for ((ix, uv) in uvs.withIndex()) {
                    val out = FilmMath.render(
                        floatArrayOf(g, g, g), mode.second, null, uv, 0.35f + ix
                    )
                    for (ch in 0..2) {
                        val v = out[ch]
                        assertTrue("${mode.first} gray $g uv$ix ch$ch -> $v",
                            v.isFinite() && v in -0.001f..1.001f)
                    }
                }
            }
        }
    }

    @Test
    fun rawCleanIdentityHoldsAndRampsStaySeamless() {
        // Pass-3 convention: LookParams() defaults carry the artistic wash, so
        // the neutral identity look zeroes grain/halation/vignette explicitly.
        val neutral = LookParams(grain = 0f, halation = 0f, vignette = 0f)
        val lut = CubeLutParser.createIdentity(33)
        for (steps in listOf(256, 129)) {
            // Gray ramp and a sky-blue diagonal ramp: identity path must be a
            // true passthrough and never jump more than one ramp step's worth.
            for (channelTint in listOf(0f, 0.55f)) {
                var prev: FloatArray? = null
                var maxJump = 0f
                for (i in 0 until steps) {
                    val x = i / (steps - 1f)
                    val px = floatArrayOf(x, x * (1f - channelTint) + channelTint * 0.7f, x)
                    val out = FilmMath.render(px.copyOf(), neutral, lut,
                        floatArrayOf(0.5f, 0.5f), 0.25f)
                    for (ch in 0..2) {
                        assertTrue("identity leaked ${out[ch]}", out[ch].isFinite())
                    }
                    prev?.let { p ->
                        maxJump = maxOf(maxJump, FilmMath.rampDistance(p, out))
                    }
                    prev = out
                }
                assertTrue("ramp seam jump $maxJump", maxJump <= 0.025f)
            }
        }
        // Identity within 1e-4 on sampled midtones.
        for (x in listOf(0.2f, 0.4f, 0.6f, 0.8f)) {
            val out = FilmMath.render(floatArrayOf(x, x, x), neutral, lut,
                floatArrayOf(0.5f, 0.5f), 0.25f)
            assertEquals(x, out[0], 1e-4f)
        }
    }

    // ============================================== 4. halation & geometry QA

    @Test
    fun texMatrixAndHalationSamplingAreOrientationLocked() {
        // Baker: threshold and composite share ONE texMatrix variable ->
        // impossible for the glow pass to sample a differently-oriented image.
        val baker = src("app/src/main/java/com/phoslit/app/gl/OffscreenFilmBaker.kt")
        val binds = Regex("glUniformMatrix4fv\\((\\w+), 1, false, (\\w+), 0\\)")
            .findAll(baker).map { it.groupValues[1] to it.groupValues[2] }.toList()
        assertTrue("baker must bind a tex matrix", binds.isNotEmpty())
        assertTrue("baker passes must share one matrix source",
            binds.all { it.second == "texMatrix" })
        // Renderer likewise binds one stMatrix everywhere.
        val renderer = src("app/src/main/java/com/phoslit/app/gl/LutRenderer.kt")
        val rBinds = Regex("glUniformMatrix4fv\\((\\w+), 1, false, (\\w+), 0\\)")
            .findAll(renderer).map { it.groupValues[2] }.toList()
        assertTrue("renderer must bind a tex matrix", rBinds.isNotEmpty())
        assertTrue("renderer passes must share one matrix source",
            rBinds.all { it == "stMatrix" })
        // GLSL: the halation/glow texture must be sampled at vScreenUv, never
        // at the rotated camera UV (no Y-flip drift between passes).
        val halationSamples = Regex("texture\\(uHalationTex, ([^)]+)\\)")
            .findAll(renderer).map { it.groupValues[1] }.toList()
        assertTrue("no halation samples found", halationSamples.isNotEmpty())
        assertTrue("halation must anchor on vScreenUv, got $halationSamples",
            halationSamples.all { it.contains("vScreenUv") })
        assertTrue("glow texture must never read vCameraUv",
            !Regex("texture\\(uHalationTex, vCameraUv").containsMatchIn(renderer))
    }

    @Test
    fun curveSanitizerDropsNaNPoints() {
        val out = ToneCurveMath.sanitize(floatArrayOf(Float.NaN, 0.5f, 0.25f, Float.NaN, 0.6f, 0.7f, 1f, 1f))
        assertTrue("sanitized curve leaked non-finite", out.all { it.isFinite() })
        assertTrue("sanitized curve must keep >= 2 points", out.size >= 4)
        val allBad = ToneCurveMath.sanitize(floatArrayOf(Float.NaN, Float.NaN, Float.NaN, Float.NaN))
        assertEquals(listOf(0f, 0f, 1f, 1f), allBad.toList())
    }

    @Test
    fun aspectCropBoundsAllRatiosBothOrientations() {
        assertEquals(5, AspectRatio.entries.size)
        for (ratio in AspectRatio.entries) {
            for (frame in listOf(4000 to 3000, 3000 to 4000)) {
                val (cw, ch) = ratio.cropSizeFor(frame.first, frame.second)
                assertTrue("${ratio.label} -> $cw x $ch", cw > 0 && ch > 0)
                assertTrue("${ratio.label} exceeded source",
                    cw <= frame.first && ch <= frame.second)
            }
        }
    }

    // ============================================== 5. state machine & persistence

    @Test
    fun modeAndAspectCyclesPersistRoundTrip() {
        // CaptureMode: full cycle + persistence-key round trip.
        var mode = CaptureMode.RAW_PLUS_FILM
        repeat(3) { mode = mode.next() }
        assertEquals("cycle must close", CaptureMode.RAW_PLUS_FILM, mode)
        for (m in CaptureMode.entries) {
            assertEquals("stored key round trip", m, CaptureMode.fromName(m.name))
            assertTrue("${m.name} badge blank", m.badgeText.isNotBlank())
        }
        assertEquals(CaptureMode.RAW_PLUS_FILM, CaptureMode.fromName("corrupted"))
        // AspectRatio: same contract through its persisted name.
        for (r in AspectRatio.entries) {
            assertEquals("aspect round trip", r, AspectRatio.fromName(r.name))
            assertTrue("${r.name} bad dims", r.ratioWidth > 0 && r.ratioHeight > 0)
        }
        assertEquals(AspectRatio.RATIO_4_3, AspectRatio.fromName("4:5"))
        assertEquals(AspectRatio.RATIO_4_3, AspectRatio.fromName(null))
    }

    @Test
    fun editorHistoryIsDeliberatelyAbsent() {
        // QA contract: phosLit ships NO undo/redo stack (verified absent in
        // code AND layout across passes 4-6). Draft edits are last-write-wins
        // through updateDraftLook; per-tab RESET buttons are the only revert.
        // This gate fails if a half-wired history ever sneaks in untested.
        val main = src("app/src/main/java/com/phoslit/app/MainActivity.kt")
        val layout = src("app/src/main/res/layout/activity_main.xml")
        assertTrue("unexpected undo/redo surface appeared",
            !Regex("btnUndo|btnRedo|fun undo\\(|fun redo\\(|undoStack|redoStack").containsMatchIn(main) &&
                !layout.contains("btnUndo") && !layout.contains("btnRedo"))
        assertTrue("draft edits must stay last-write-wins",
            main.contains("private fun updateDraftLook"))
        // The only revert contract: per-tab resets + tap-label resets.
        assertTrue("per-tab reset buttons must exist",
            main.contains("btnResetCube") && main.contains("btnResetCurve") &&
                main.contains("btnResetHsl"))
    }

    // ============================================== 6. release, manifest, updater

    @Test
    fun manifestDeclaresReleasePermissionsAndProvider() {
        val manifest = src("app/src/main/AndroidManifest.xml")
        for (permission in listOf(
                "android.permission.CAMERA",
                "android.permission.INTERNET",
                "android.permission.REQUEST_INSTALL_PACKAGES"
        )) {
            assertTrue("missing permission $permission", manifest.contains(permission))
        }
        assertTrue("camera+raw+GLES3 features required",
            manifest.contains("android.hardware.camera") &&
                manifest.contains("android.hardware.camera.raw") &&
                manifest.contains("0x00030000"))
        assertTrue("FileProvider must use the applicationId authority",
            manifest.contains("androidx.core.content.FileProvider") &&
                manifest.contains("\${applicationId}.fileprovider") &&
                manifest.contains("android:exported=\"false\"") &&
                manifest.contains("android:grantUriPermissions=\"true\"") &&
                manifest.contains("@xml/file_paths"))
        // .phoslit deep link: pathPattern + mimeType + scheme on ONE element.
        assertTrue("must register .phoslit VIEW intent",
            manifest.contains("android.intent.action.VIEW") &&
                manifest.contains(".phoslit") &&
                dataElementCarriesPathAndMime(manifest))
        // file_paths contract: cache-path updates/ matches GitHubUpdater target.
        val paths = src("app/src/main/res/xml/file_paths.xml")
        assertTrue("file_paths must expose cache updates/",
            Regex("<cache-path[^>]*path=\"updates/\"").containsMatchIn(paths))
    }

    /** pathPattern, mimeType and scheme must co-occur inside one <data .../>. */
    private fun dataElementCarriesPathAndMime(manifest: String): Boolean {
        Regex("<data\\b[^>]*/?>").findAll(manifest).forEach { el ->
            if (el.value.contains("pathPattern") && el.value.contains("android:scheme") &&
                el.value.contains("mimeType")
            ) return true
        }
        return false
    }

    @Test
    fun updaterKeepsAuthOffTheRedirectHop() {
        val updater = src("app/src/main/java/com/phoslit/app/updater/GitHubUpdater.kt")
        assertTrue("authenticated connection must not auto-follow redirects",
            updater.contains("instanceFollowRedirects = false"))
        // The manual redirect follower must exist and must NOT attach the auth
        // header (no Authorization inside a block that enables following).
        val followerBlocks = Regex("instanceFollowRedirects = true[\\s\\S]{0,400}")
            .findAll(updater).toList()
        if (followerBlocks.isNotEmpty()) {
            assertTrue("redirect hop must stay unauthenticated",
                followerBlocks.none { it.value.contains("setRequestProperty(\"Authorization\"") })
        }
        assertTrue("install flow gated on the permission",
            updater.contains("canRequestPackageInstalls()"))
        assertTrue("APK target must be the FileProvider-backed updates cache",
            updater.contains("File(context.cacheDir, \"updates\""))
    }

    // ------------------------------------------------------------------ utils

    private fun zipNames(bytes: ByteArray): Set<String> {
        val names = mutableSetOf<String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                names += entry.name
                zip.closeEntry()
            }
        }
        return names
    }

    private class QaLutStore : PresetArchive.PresetLutStorage {
        val luts = LinkedHashMap<String, ByteArray>()
        override fun readLutBytes(fileName: String): ByteArray? = luts[fileName]
        override fun saveLutBytes(displayName: String, bytes: ByteArray): String {
            val safe = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            luts[safe] = bytes
            return safe
        }
    }
}
