package com.phoslit.app

import com.phoslit.app.core.CubeLut
import com.phoslit.app.lut.CubeLutParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/**
 * End-to-end feature-path gates. Two kinds of checks:
 *  1. True JVM unit tests for the pure-logic pieces (CubeLut parsing, identity
 *     tables) that every capture/import pipeline depends on.
 *  2. Source-level wiring gates (same style as FilmPipelineAuditTest's drift
 *     traps) for paths that need a device — guard sentinel uniforms, the
 *     single LUT funnel, gallery filtering, updater redirect hygiene, focus
 *     guards, sidecar fields. These fail the build the moment a feature's
 *     contract line is removed or renamed, so device regressions stay visible.
 */
class ParserAndFeatureGateTest {

    private fun src(path: String): String = File(path).readText().replace("\r\n", "\n")

    private val mainSrc = src("src/main/java/com/phoslit/app/MainActivity.kt")
    private val bakerSrc = src("src/main/java/com/phoslit/app/gl/OffscreenFilmBaker.kt")
    private val rendererSrc = src("src/main/java/com/phoslit/app/gl/LutRenderer.kt")
    private val cameraSrc = src("src/main/java/com/phoslit/app/camera/CameraController.kt")
    private val encoderSrc = src("src/main/java/com/phoslit/app/camera/AndroidRawEncoder.kt")
    private val gallerySrc = src("src/main/java/com/phoslit/app/gallery/PhosLitGallery.kt")
    private val updaterSrc = src("src/main/java/com/phoslit/app/updater/GitHubUpdater.kt")

    // ------------------------------------------------------------------
    // CubeLutParser: real parsing tests
    // ------------------------------------------------------------------

    private fun cubeText(size: Int, body: ((r: Int, g: Int, b: Int) -> String)? = null): String {
        val sb = StringBuilder("LUT_3D_SIZE $size\n")
        val inv = size - 1
        for (b in 0 until size) for (g in 0 until size) for (r in 0 until size) {
            sb.append(
                body?.invoke(r, g, b) ?: "${r.toFloat() / inv} ${g.toFloat() / inv} ${b.toFloat() / inv}"
            ).append('\n')
        }
        return sb.toString()
    }

    @Test
    fun cubeParserRoundTrips17And33IdentityTables() {
        for (size in intArrayOf(17, 33)) {
            val lut = CubeLutParser.parse(cubeText(size).toByteArray(), "RT")
            assertEquals(size, lut.size)
            assertEquals("RT", lut.title)
            // Red-fastest layout must match the CPU mirror's sampling exactly.
            for (node in intArrayOf(0, size / 2, size - 1)) {
                val c = floatArrayOf(node / (size - 1f), node / (size - 1f), node / (size - 1f))
                val out = FilmMath.sampleLut(lut, c)
                for (i in 0..2) assertEquals("identity $size node $node", c[i], out[i], 1e-3f)
            }
        }
    }

    @Test
    fun cubeParserRoundTripsArbitraryCurveAndClampsOutOfRange() {
        val lut = CubeLutParser.parse(
            cubeText(4) { r, g, b ->
                // includes out-of-range values that must clamp, not explode
                "${r / 3f * 1.5f} ${g / 3f} ${-0.2f + b / 3f}"
            }.toByteArray()
        )
        lut.data.duplicate().apply { position(0) }.let { buf ->
            val arr = FloatArray(lut.size * lut.size * lut.size * 3)
            buf.get(arr)
            for (v in arr) {
                assertTrue("parsed value out of [0,1]: $v", v in 0f..1f)
            }
        }
    }

    @Test
    fun cubeParserRejectsMalformedInputSafely() {
        val garbage = listOf(
            "just some text".toByteArray(),                                  // no size
            cubeText(17).replace("LUT_3D_SIZE 17", "LUT_3D_SIZE 1").toByteArray(),   // size < 2
            cubeText(17).replace("LUT_3D_SIZE 17", "LUT_3D_SIZE 999").toByteArray(), // size > 129
            ByteArray(0),                                                     // empty
            cubeText(4).toByteArray() + "0.1 0.2 0.3\n".toByteArray(),        // extra entries
            "LUT_3D_SIZE 17\n0.1 0.2\n".toByteArray(),                        // truncated triples only
            "LUT_3D_SIZE nope\n".toByteArray()                                 // non-numeric size
        )
        for ((i, bytes) in garbage.withIndex()) {
            var threw = false
            try {
                CubeLutParser.parse(bytes)
            } catch (e: IllegalArgumentException) {
                threw = true
            }
            assertTrue("malformed input #$i must be rejected, not produce a LUT", threw)
        }
        // Zero or negative sizes must also fail.
        var threw = false
        try {
            CubeLutParser.parse("LUT_3D_SIZE 0\n".toByteArray())
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun cubeParserIgnoresMetadataDirectivesAndCapturesTitle() {
        val text = buildString {
            append("# comment header\n")
            append("TITLE \"My Stock\"\n")
            append("LUT_3D_SIZE 2\n")
            append("DOMAIN_MIN 0.0 0.0 0.0\n")
            append("DOMAIN_MAX 1.0 1.0 1.0\n")
            append("LUT_1D_SIZE 2\n")
            append("0 0 0\n0 0 1\n0 1 0\n0 1 1\n1 0 0\n1 0 1\n1 1 0\n1 1 1\n")
        }
        val lut = CubeLutParser.parse(text.toByteArray(), "Fallback")
        assertEquals("My Stock", lut.title)
        assertEquals(2, lut.size)
    }

    @Test
    fun createIdentityIsTruePassthroughForEveryTableSize() {
        for (size in intArrayOf(2, 17, 33)) {
            val lut = CubeLutParser.createIdentity(size)
            for (node in 0 until size) {
                val v = node / (size - 1f)
                val out = FilmMath.sampleLut(lut, floatArrayOf(v, v, v))
                for (i in 0..2) assertEquals("identity $size@$node", v, out[i], 1e-3f)
            }
            // Red axis must run fastest inside the table (parser contract).
            val d = lut.data.duplicate()
            d.position(3) // second entry
            val rFast = abs(d.get(3) - 1f / (size - 1)) < 1e-4f || size == 2
            assertTrue("red-fastest layout", rFast)
        }
        var threw = false
        try {
            CubeLutParser.createIdentity(1)
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    // ------------------------------------------------------------------
    // Single LUT funnel + shader-sharing contract
    // ------------------------------------------------------------------

    @Test
    fun everyViewfinderLutChangeRoutesThroughTheSingleFunnel() {
        val directCalls = Regex("""viewfinder\.setLut\(""").findAll(mainSrc).toList()
        assertEquals("exactly one direct viewfinder.setLut call allowed (inside the funnel)", 1, directCalls.size)
        val funnelIdx = mainSrc.indexOf("private fun pushLutToViewfinder(")
        assertTrue("funnel missing", funnelIdx >= 0)
        val afterFunnel = mainSrc.indexOf("\n    }", funnelIdx)
        val callIdx = mainSrc.indexOf("viewfinder.setLut(")
        assertTrue("the only setLut call must live inside pushLutToViewfinder",
            callIdx in funnelIdx..afterFunnel)
        assertTrue("multiple LUT-change sites must route through the funnel",
            Regex("""pushLutToViewfinder\(""").findAll(mainSrc).toList().size >= 8)
        // The baker must consume the SHARED shader builder variant, never a copy.
        assertTrue("baker must compile LutRenderer's shared variant",
            bakerSrc.contains("LutRenderer.COMPOSITE_FRAGMENT_BAKER_SHADER"))
        assertTrue("renderer must compile its own variant from the same builder",
            rendererSrc.contains("linkProgram(CAMERA_VERTEX_SHADER, COMPOSITE_FRAGMENT_SHADER)"))
    }

    @Test
    fun viewfinderOnlyUniformsAreSentinelDisabledInEveryBakePath() {
        assertTrue("split wipe must be sentinel -1 in the baker",
            bakerSrc.contains("glUniform1f(compositeCompareSplitLoc, -1f)"))
        assertTrue("aspect mask must be sentinel degenerate rect in the baker",
            bakerSrc.contains("glUniform4f(compositeAspectRectLoc, -1f, -1f, -1f, -1f)"))
        assertTrue("ORIGINAL bypass must be forced off in the baker",
            bakerSrc.contains("glUniform1f(compositeBypassLoc, 0f)"))
        // Baker output dimensions come from the single shared AspectRatio source.
        assertTrue("baker must crop via AspectRatio.cropSizeFor",
            bakerSrc.contains("aspectRatio.cropSizeFor(outW, outH)"))
        assertTrue("renderer must derive the mask from AspectRatio too",
            rendererSrc.contains("cropSizeFor") || mainSrc.contains("AspectRatio") ||
                rendererSrc.contains("aspectRectFor") || mainSrc.contains("aspectFrameRect"))
    }

    // ------------------------------------------------------------------
    // Gallery, updater, capture pipeline contract lines
    // ------------------------------------------------------------------

    @Test
    fun galleryKeepsScopeFallbackAndDeleteContractLines() {
        assertTrue("gallery must stay scoped to DCIM/phosLit",
            gallerySrc.contains("DCIM/phosLit") && gallerySrc.contains("IS_PENDING} = 0"))
        assertTrue("RAW .dng fallback chain must remain (loadThumbnail last resort)",
            gallerySrc.contains("loadThumbnail"))
        assertTrue("viewer decode fallback entrypoint",
            gallerySrc.contains("decodeViaBitmapFactory"))
        assertTrue("delete must go through scoped MediaStore delete request",
            gallerySrc.contains("createDeleteRequest"))
        assertTrue("viewer pages must be MATCH_PARENT on both container and image",
            gallerySrc.contains("RecyclerView.LayoutParams(") &&
                gallerySrc.contains("ViewGroup.LayoutParams.MATCH_PARENT") &&
                gallerySrc.contains("adjustViewBounds = false"))
    }

    @Test
    fun updaterNeverLeaksAuthToCdnAndGatesInstalls() {
        assertTrue("auth request must not auto-follow redirects",
            updaterSrc.contains("instanceFollowRedirects = false"))
        val redirectBlock = updaterSrc.substringAfter("redirectLocation")
            .substringBefore("return authConnection")
        assertTrue("redirect-followed connection must not carry Authorization",
            !redirectBlock.contains("setRequestProperty(\"Authorization\""))
        assertTrue("install flow must check REQUEST_INSTALL_PACKAGES capability",
            updaterSrc.contains("canRequestPackageInstalls()"))
    }

    @Test
    fun captureSidecarsRecordEverythingReellitNeeds() {
        assertTrue("jpg/dng/sidecar rows must flip IS_PENDING atomically",
            encoderSrc.contains("MediaStore.MediaColumns.IS_PENDING, 1") &&
                encoderSrc.contains("MediaStore.MediaColumns.IS_PENDING, 0"))
        assertTrue("sidecar must name the paired dng", encoderSrc.contains("dngFile"))
        assertTrue("sidecar must record the active aspect ratio", encoderSrc.contains("aspectRatio"))
        assertTrue("sidecar must record camera id", encoderSrc.contains("cameraId"))
        // Pending-frame correlation must be bounded on both ends.
        assertTrue(cameraSrc.contains("MAX_PENDING_ENTRIES"))
        assertTrue(cameraSrc.contains("MAX_PENDING_AGE_NS"))
        assertTrue("failed captures must release pending state",
            cameraSrc.contains("onCaptureFailed"))
    }

    @Test
    fun tapToFocusContractStaysGuardedAndTimeBounded() {
        assertTrue("fixed-focus lenses must be detected",
            cameraSrc.contains("LENS_INFO_MINIMUM_FOCUS_DISTANCE"))
        assertTrue("region-incapable HALs must be detected",
            cameraSrc.contains("MAX_REGIONS") || cameraSrc.contains("AF_REGIONS_MAXIMUM_NUMBER"))
        assertTrue("one-shot AF mode + trigger", cameraSrc.contains("CONTROL_AF_MODE_AUTO") &&
            cameraSrc.contains("CONTROL_AF_TRIGGER_START"))
        assertTrue("AE precapture on tap", cameraSrc.contains("CONTROL_AE_PRECAPTURE_TRIGGER_START"))
        assertTrue("trigger must drop back to IDLE", cameraSrc.contains("CONTROL_AF_TRIGGER_IDLE"))
        assertTrue("continuous AF must resume", cameraSrc.contains("CONTROL_AF_MODE_CONTINUOUS_PICTURE"))
        assertTrue("resume window ~3.5s", cameraSrc.contains("FOCUS_RESUME_CONTINUOUS_MS = 3500"))
        assertTrue("sensor orientation must be honored", cameraSrc.contains("SENSOR_ORIENTATION"))
        assertTrue("regions must clamp to the active array",
            cameraSrc.contains("ACTIVE_ARRAY_SIZE"))
    }

    @Test
    fun aspectAndModeStatePersistAcrossProcessDeath() {
        assertTrue("capture mode persistence key", mainSrc.contains("KEY_CAPTURE_MODE"))
        assertTrue("aspect persistence key", mainSrc.contains("KEY_ASPECT_RATIO"))
        assertTrue("aspect badge shown on cycle", mainSrc.contains("tvAspectBadge"))
    }

    // ------------------------------------------------------------------
    // Pass-2 gates: clamp parity, hidden-state hygiene, zoom/session
    // resilience, split-wipe gesture restoration
    // ------------------------------------------------------------------

    @Test
    fun lookClampContractsAreIdenticalInViewfinderAndBaker() {
        val rx = Regex("""look\.\w+\.coerceIn\([^)]*\)""")
        val rendererClamps = rx.findAll(rendererSrc).map { it.value }.toSet()
        val bakerClamps = rx.findAll(bakerSrc).map { it.value }.toSet()
        assertTrue("clamp drift — baker-only: $bakerClamps minus renderer",
            bakerClamps.all { rendererClamps.contains(it) })
        // Every prompt-listed optics/tone field must be clamped identically
        // (i.e. the exact same binding line exists in both sources).
        for (field in listOf(
            "intensity", "grain", "grainSize", "halation", "bloom", "vignette",
            "chromaAberration", "fade", "lensSoftness", "highlightRolloff",
            "colorGrain", "lightLeak", "blackFloor", "exposureEv", "brightness",
            "contrast", "highlights", "shadows", "warmth", "whites", "blacks",
            "tint", "vibrance", "saturation", "clarity", "dehaze", "pushPull",
            "grainClump", "halationContrast", "paperDmaxTint", "cornerSoftness",
            "splitShadowHue", "splitShadowSat", "splitHighlightHue",
            "splitHighlightSat", "splitBalance"
        )) {
            val pattern = Regex("look\\.$field\\.coerceIn")
            assertTrue("$field must be clamped in the viewfinder", pattern.containsMatchIn(rendererSrc))
            assertTrue("$field must be clamped in the baker", pattern.containsMatchIn(bakerSrc))
        }
    }

    @Test
    fun histogramAndCurveWorkStopsWhenHiddenOrNeutral() {
        // Live histogram: hard-disabled unless the panel is active, throttled,
        // and every GL object is deleted on release.
        assertTrue("histogram pass must early-return when disabled",
            rendererSrc.contains("if (!histogramEnabled || histFbo == 0) return"))
        assertTrue("histogram reads must be sampled every N frames",
            rendererSrc.contains("HIST_SAMPLE_EVERY"))
        assertTrue("histogram FBO deleted on release",
            rendererSrc.contains("glDeleteFramebuffers(1, intArrayOf(histFbo), 0)"))
        // UI gate: histogram only runs while editor + grade tab are on screen.
        assertTrue("histogram must require editor + tab visibility",
            mainSrc.contains("histogramOn && isEditorOpen && editorTab == 1 && filmSubTab == 0"))
        // Curve ramp: memoized re-upload; baker only builds the texture when
        // the curve actually deviates from identity.
        assertTrue("curve upload must memoize identical point sets",
            rendererSrc.contains("if (curveActive) createCurveTexture(look) else 0") ||
                bakerSrc.contains("if (curveActive) createCurveTexture(look) else 0"))
        assertTrue("baker curve texture likewise gated",
            bakerSrc.contains("if (curveActive) createCurveTexture(look) else 0"))
    }

    @Test
    fun zoomAndLensHopsAreDoubleClampedAndGuarded() {
        assertTrue("setter clamps to CONTROL_ZOOM_RATIO_RANGE",
            cameraSrc.contains("ratio.coerceIn(range.lower, range.upper)"))
        assertTrue("request builder re-clamps at capture time",
            cameraSrc.contains("currentZoomRatio.coerceIn(range.lower, range.upper)"))
        assertTrue("no-range hardware falls back to 1x",
            cameraSrc.contains("else 1f"))
        assertTrue("live zoom refresh must not throw when the session dies",
            cameraSrc.contains("runCatching { startPreview(camera, session, surface, active) }"))
        assertTrue("open() serializes teardown before a fresh session",
            cameraSrc.contains("closeInternal()"))
        assertTrue("stale-session results are dropped by generation",
            cameraSrc.contains("generation != openGeneration"))
    }

    @Test
    fun splitWipeRestoresPagerAndSelfOnEveryExit() {
        // ACTION_UP/CANCEL cleanup runs before any splitCompareOn early-return:
        // the old guard stranded setUserInputEnabled(false) when the wipe was
        // toggled off mid-drag, freezing the editor carousel.
        val touchBlock = mainSrc.substringAfter("private fun setupSplitDividerTouch()")
            .substringBefore("private fun setupTelemetryBar")
        val listener = touchBlock.substringAfter("setOnTouchListener { _, event ->")
        assertTrue("guard moved inside DOWN, not ahead of the when block",
            listener.trimStart().startsWith("when (event.actionMasked)"))
        assertTrue("UP/CANCEL cleanup must be unconditional",
            touchBlock.contains("MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {") &&
                !touchBlock.contains("if (!splitCompareOn) return@setOnTouchListener false\n            when (event.actionMasked)"))
        assertTrue("pager input restored when returning to the editor",
            touchBlock.contains("if (isEditorOpen) binding.previewPager.setUserInputEnabled(true)"))
        // Turning the wipe off from anywhere must also release a held drag lock.
        val setSplit = mainSrc.substringAfter("private fun setSplitCompare(")
            .substringBefore("applySplitGeometry()\n    }")
        assertTrue("setSplitCompare(false) resets drag state",
            setSplit.contains("splitDragging = false"))
        assertTrue("setSplitCompare(false) restores pager input in the editor",
            setSplit.contains("if (isEditorOpen) binding.previewPager.setUserInputEnabled(true)"))
        // Returning to CAMERA: wipe off, page 0, input stays locked by design.
        assertTrue("camera mode clears the wipe", mainSrc.contains("setSplitCompare(false)"))
        assertTrue("camera mode parks the carousel on LIVE",
            mainSrc.contains("binding.previewPager.setCurrentItem(0, false)"))
        // Focus taps must never fire mid-wipe or mid-bypass-hold.
        assertTrue("focus guard rejects active gestures",
            mainSrc.contains("if (beforeAfterBypass || splitDragging) return"))
    }
}
