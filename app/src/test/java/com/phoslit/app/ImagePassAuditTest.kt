package com.phoslit.app

import com.phoslit.app.core.AspectRatio
import com.phoslit.app.core.CubeLut
import com.phoslit.app.core.LookParams
import com.phoslit.app.lut.CubeLutParser
import com.phoslit.app.templates.FilmTemplate
import com.phoslit.app.templates.PresetArchive
import com.phoslit.app.templates.PresetIcon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs

/**
 * Full image-pass audit: synthetic test-chart pixel proofs (FilmMath CPU oracle),
 * aspect/rotation geometry, the 3-way parity contract (viewfinder / reference
 * carousel / offscreen baker), gallery decode hygiene and `.phoslit` render
 * equivalence. Source-level gates here protect contracts a JVM-only pixel mirror
 * cannot sample (radial tap offsets, stage order, FBO sizing, stream hygiene).
 */
class ImagePassAuditTest {

    private fun src(path: String): String = File(path).readText().replace("\r\n", "\n")

    private val rendererSrc = src("../app/src/main/java/com/phoslit/app/gl/LutRenderer.kt")
    private val bakerSrc = src("../app/src/main/java/com/phoslit/app/gl/OffscreenFilmBaker.kt")
    private val graderSrc = src("../app/src/main/java/com/phoslit/app/gl/PreviewSceneGrader.kt")
    private val cameraSrc = src("../app/src/main/java/com/phoslit/app/camera/CameraController.kt")
    private val gallerySrc = src("../app/src/main/java/com/phoslit/app/gallery/PhosLitGallery.kt")

    private val quiet = LookParams(grain = 0f, halation = 0f, vignette = 0f)
    private val time = 7.3f

    private fun uv(x: Float, y: Float) = floatArrayOf(x, y)
    private val uvCenter = uv(0.5f, 0.5f)
    private fun gray(v: Float) = floatArrayOf(v, v, v)

    private fun render(px: FloatArray, look: LookParams, uv: FloatArray = uvCenter,
                       lut: CubeLut? = null): FloatArray =
        FilmMath.render(px, look, lut, uv, time)

    // ================================================== 1. test-chart pixels

    @Test
    fun rawCleanIdentityOnFullTestChart() {
        val chart = listOf(
            gray(0f), gray(0.5f), gray(1f),
            floatArrayOf(0.75f, 0.55f, 0.45f),           // skin
            floatArrayOf(0.9f, 0.1f, 0.1f), floatArrayOf(0.1f, 0.8f, 0.2f),
            floatArrayOf(0.1f, 0.2f, 0.9f),              // RGB primaries
            floatArrayOf(0.1f, 0.8f, 0.8f), floatArrayOf(0.8f, 0.1f, 0.8f),
            floatArrayOf(0.8f, 0.8f, 0.1f),              // CMY
            gray(0.25f), gray(0.75f)                     // ramp anchors
        )
        val points = listOf(uvCenter, uv(0.02f, 0.02f), uv(0.98f, 0.02f),
            uv(0.02f, 0.98f), uv(0.98f, 0.98f))
        for (patch in chart) {
            for (p in points) {
                val out = render(patch, quiet, p)
                for (ch in 0..2) {
                    assertTrue("identity drift ${out[ch]} vs ${patch[ch]}",
                        abs(out[ch] - patch[ch]) <= 1e-4f)
                }
            }
        }
    }

    @Test
    fun highlightSpotStaysTexturedUnderRolloff() {
        // Mid-strength shoulder (same operating point as the monotonicity audit):
        // the rational curve is endpoint-preserving, so separation must survive
        // with a warm additive tip instead of a flat 1.0 slab.
        val look = quiet.copy(highlightRolloff = 0.6f)
        val trio = listOf(0.86f, 0.91f, 0.96f).map { render(gray(it), look) }
        for (c in trio) {
            assertTrue("rolloff output luma must stay below full white (${FilmMath.luma(c)})",
                FilmMath.luma(c) < 1f - 1e-3f)
        }
        val g0 = FilmMath.luma(trio[0]); val g1 = FilmMath.luma(trio[1]); val g2 = FilmMath.luma(trio[2])
        assertTrue("rolloff must keep texture separation ($g0/$g1/$g2)",
            g1 - g0 > 1e-3f && g2 - g1 > 1e-3f)
        // Shoulder squeeze: spacing vs the untouched path must shrink.
        val plain = listOf(0.86f, 0.91f, 0.96f).map { render(gray(it), quiet) }
        assertTrue("rolloff must compress the upper band",
            (g2 - g0) < (plain[2][0] - plain[0][0]))
        // Creaminess: the tip tints warm (R rises above G/B at full strength).
        val strong = quiet.copy(highlightRolloff = 1f)
        val hot = render(gray(0.98f), strong)
        assertTrue("rolloff tip must be warm, not neutral (${hot[0]}/${hot[1]}/${hot[2]})",
            hot[0] >= hot[1] && hot[1] >= hot[2])
    }

    @Test
    fun halationWarmsHotPixelsWithoutPinkCastingMids() {
        val look = quiet.copy(halation = 1f)
        val hot = floatArrayOf(0.94f, 0.90f, 0.86f)
        val base = render(hot, quiet)
        val glow = render(hot, look)
        assertTrue("halation must lift hot pixels", FilmMath.luma(glow) > FilmMath.luma(base) + 0.01f)
        assertTrue("glow must be warm (R-B rises)",
            (glow[0] - glow[2]) > (base[0] - base[2]) + 0.005f)
        // Mid-grey sits under the 0.72 luma threshold: zero pink cast.
        val midBase = render(gray(0.5f), quiet)
        val midGlow = render(gray(0.5f), look)
        assertTrue("mids must stay uncoloured (${midGlow[0] - midBase[0]})",
            abs(midGlow[0] - midBase[0]) < 1e-4f && abs(midGlow[2] - midBase[2]) < 1e-4f)
    }

    @Test
    fun grainVariancePeaksInMidtonesAndFadesAtTheEnds() {
        val look = quiet.copy(grain = 1f)
        fun variance(v: Float): Double {
            val vs = ArrayList<Float>(256)
            for (i in 0..15) for (j in 0..15) {
                vs += FilmMath.luma(render(gray(v), look, uv(i / 15f, j / 15f)))
            }
            val m = vs.average()
            return vs.sumOf { (it - m) * (it - m) } / vs.size
        }
        val mid = variance(0.5f)
        val hi = variance(0.97f)
        val lo = variance(0.06f)
        assertTrue("grain must be alive in mids ($mid)", mid > 1e-6)
        assertTrue("midtone bell must outrun highlights (mid=$mid hi=$hi)", mid > hi * 2f)
        assertTrue("midtone bell must outrun blacks (mid=$mid lo=$lo)", mid > lo * 1.5f)
    }

    @Test
    fun colorGrainAddsUncorrelatedDyeSpread() {
        val look = quiet.copy(colorGrain = 1f)
        fun spread(v: Float): Double {
            var acc = 0.0
            var n = 0
            for (i in 0..15) for (j in 0..15) {
                val c = render(gray(v), look, uv(i / 15f, j / 15f))
                acc += (c[0] - c[1]) * (c[0] - c[1]) + (c[1] - c[2]) * (c[1] - c[2])
                n++
            }
            return acc / n
        }
        val base = spread(0.5f)
        assertTrue("dye grain must open channel spread at mids (base=$base)", base > 1e-6)
        assertTrue("dye grain favours shadows over whites (${base} vs ${spread(0.95f)})",
            base > spread(0.95f) * 2f)
    }

    @Test
    fun vignetteIsMirrorSymmetricAroundCenter() {
        val look = quiet.copy(vignette = 1f)
        val corners = listOf(uv(0.02f, 0.02f), uv(0.98f, 0.02f),
            uv(0.02f, 0.98f), uv(0.98f, 0.98f))
            .map { FilmMath.luma(render(gray(0.5f), look, it)) }
        val centre = FilmMath.luma(render(gray(0.5f), look, uvCenter))
        val spread = corners.max() - corners.min()
        assertTrue("corners must agree within 1/255 (spread $spread)", spread < 1f / 255f)
        assertTrue("corners must darken vs centre ($centre vs ${corners.min()})",
            corners.max() < centre - 0.05f)
        // Monotone falloff along the diagonal.
        val inner = FilmMath.luma(render(gray(0.5f), look, uv(0.75f, 0.75f)))
        assertTrue("falloff must grow radially", inner > corners.min() + 0.01f)
    }

    // ============================================ 2. geometry & orientation

    @Test
    fun cropBoundsHoldForSensorResolutionsBothOrientations() {
        for (ratio in AspectRatio.entries) {
            for (frame in listOf(4000 to 3000, 3000 to 4000, 4032 to 3024, 1080 to 1080)) {
                val (w, h) = ratio.cropSizeFor(frame.first, frame.second)
                assertTrue("${ratio.label} ${frame}: positive ${w}x$h", w > 0 && h > 0)
                assertTrue("${ratio.label} ${frame}: exceeds source ${w}x$h",
                    w <= frame.first && h <= frame.second)
                // Long edge of the ratio follows the long edge of the frame.
                val target = if (frame.second >= frame.first) {
                    ratio.ratioHeight / ratio.ratioWidth   // portrait: w/h shrinks
                } else {
                    ratio.ratioWidth / ratio.ratioHeight   // landscape: w/h grows
                }
                val got = w.toDouble() / h.toDouble()
                assertTrue("${ratio.label} ${frame}: ratio drift ${"%.4f".format(got)} vs ${"%.4f".format(target)}",
                    abs(got - target) <= 2.0 / minOf(w, h))
            }
        }
    }

    @Test
    fun bakerRotatesUprightAndCropsWithoutBlackBars() {
        assertTrue("quarter turns must swap output FBO dimensions",
            Regex("val swap = rotationDegrees == 90 \\|\\| rotationDegrees == 270[\\s\\S]{0,80}if \\(swap\\) srcH else srcW")
                .containsMatchIn(bakerSrc))
        assertTrue("rotation must ride the shared texMatrix",
            bakerSrc.contains("var texMatrix = rotationMatrix(rotationDegrees)"))
        assertTrue("missing EXIF must fall back to the JPEG rotation tag",
            bakerSrc.contains("exifDegrees(jpegBytes)") && bakerSrc.contains("normalizeDegrees"))
        assertTrue("aspect framing must be a real crop, not mask bars",
            Regex("cropSizeFor\\(outW, outH\\)[\\s\\S]{0,200}composeCenterCrop")
                .containsMatchIn(bakerSrc))
        assertTrue("baker must disable the hairline/letterbox mask path",
            Regex("compositeAspectRectLoc, -1f, -1f, -1f, -1f").containsMatchIn(bakerSrc))
    }

    @Test
    fun dngStaysUntouchedNativeSensorWhileJpgCarriesTheBake() {
        assertTrue("RAW stream must be encoded through the standalone RawEncoder",
            cameraSrc.contains("rawEncoder.encodeAndSave("))
        assertTrue("encoder runs off the untouched sensor Image (12-bit RAW)",
            cameraSrc.contains("ImageFormat.RAW_SENSOR") ||
                cameraSrc.contains("RAW_SENSOR"))
        assertTrue("DNG path must be reported as .dng saves",
            cameraSrc.contains("\".dng\"") || cameraSrc.contains(".dng\""))
        assertTrue("the bake path must never touch the RAW encoder (film jpg only)",
            !bakerSrc.contains("RawEncoder") && !bakerSrc.contains("encodeAndSave"))
    }

    // ============================================== 3. three-way parity

    @Test
    fun compositeGlslIsASingleBuilderForAllThreePaths() {
        assertTrue("viewfinder and baker composites must share one GLSL builder",
            Regex("COMPOSITE_FRAGMENT_SHADER = compositeFragment\\(").containsMatchIn(rendererSrc) &&
                Regex("COMPOSITE_FRAGMENT_BAKER_SHADER = compositeFragment\\(").containsMatchIn(rendererSrc))
        assertTrue("baker must link the shared baker-variant composite",
            bakerSrc.contains("linkProgram(LutRenderer.CAMERA_VERTEX_SHADER, LutRenderer.COMPOSITE_FRAGMENT_BAKER_SHADER)"))
        assertTrue("carousel scenes must grade through the same baker",
            graderSrc.contains("OffscreenFilmBaker()") && graderSrc.contains("baker.bake"))
        assertTrue("only sampler preamble may differ between the two variants",
            Regex("""internal val COMPOSITE_FRAGMENT_SHADER = compositeFragment\(EXT_EXTERNAL, SAMPLER_EXTERNAL\)""")
                .containsMatchIn(rendererSrc) &&
                Regex("""internal val COMPOSITE_FRAGMENT_BAKER_SHADER = compositeFragment\("", SAMPLER_2D\)""")
                    .containsMatchIn(rendererSrc))
    }

    @Test
    fun shaderStageOrderIsLockedToThePipelineContract() {
        val stages = listOf(
            "1) Lens input",              // chroma aberration taps
            "1b) Vintage glass",          // lens + corner softness
            "2) Basic tone",              // exposure -> contrast -> tone suite
            "2b) Tone curve",             // 256x1 ramp texture
            "3) Linear-space HDR glow",   // 3-level HDR blur pyramid
            "3b) Filmic highlight",       // highlight rolloff shoulder
            "4) Color science",           // 3D LUT mixed by uIntensity
            "4b) Color suite",            // vibrance/sat/HSL/split toning
            "5) Emulsion finish",         // organic grain
            "5b) RGB dye-cloud grain",
            "5c) Analog edge light leak",
            "5d) Print black floor",      // blackFloor / paperDmax / fade block
            "8) Output"
        )
        var cursor = -1
        for (stage in stages) {
            val at = rendererSrc.indexOf(stage)
            assertTrue("composite stage '$stage' vanished", at >= 0)
            assertTrue("stage '$stage' drifted out of order", at > cursor)
            cursor = at
        }
        // Vignette and fade are the tail of the chain, right before output.
        assertTrue("vignette must be the final grade stage",
            rendererSrc.indexOf("if (uVignette > 0.001)") < rendererSrc.indexOf("8) Output") &&
                rendererSrc.indexOf("if (uVignette > 0.001)") > rendererSrc.indexOf("if (uFade > 0.001"))
        // push/pull chemistry couples ahead of everything else it feeds.
        assertTrue("push/pull coupling must precede tone",
            rendererSrc.indexOf("0b) Coupled push/pull") < rendererSrc.indexOf("2) Basic tone"))
    }

    @Test
    fun bakerPinsGlowFbosToTheViewfinderReferenceEdge() {
        assertTrue("glow reference edge must stay 360px",
            Regex("GLOW_REFERENCE_SHORT_EDGE = 360").containsMatchIn(bakerSrc))
        assertTrue("baker glow FBOs must use shared LutRenderer.computeReferenceSize",
            bakerSrc.contains("LutRenderer.computeReferenceSize(") &&
                bakerSrc.contains("LutRenderer.GLOW_REFERENCE_SHORT_EDGE"))
        assertTrue("clarity field runs at half the glow reference",
            bakerSrc.contains("LutRenderer.GLOW_REFERENCE_SHORT_EDGE / 2"))
    }

    // ==================================================== 4. gallery & archive

    @Test
    fun galleryOpensAFreshStreamPerDecodeAndBadgesRaw() {
        val freshStreams = Regex("openInputStream\\(shot\\.uri\\)\\?\\.use")
            .findAll(gallerySrc).count()
        assertTrue("every decode must own its stream (found $freshStreams)",
            freshStreams >= 2)
        assertTrue("dng rows must badge RAW from the extension",
            gallerySrc.contains("name.endsWith(\".dng\", ignoreCase = true)"))
        assertTrue("fallback chain must reach ImageDecoder",
            gallerySrc.contains("ImageDecoder"))
        assertTrue("fd-backed decode must close its descriptor",
            gallerySrc.contains("openFileDescriptor(shot.uri, \"r\")?.use"))
    }

    @Test
    fun archiveRoundTripRendersPixelIdenticalOnTheChart() {
        val cube = buildString {
            appendLine("LUT_3D_SIZE 4")
            for (i in 0 until 64) appendLine("${i / 63f} 0.5 ${1f - i / 63f}")
        }.toByteArray()
        val store = object : PresetArchive.PresetLutStorage {
            val luts = LinkedHashMap<String, ByteArray>()
            override fun readLutBytes(fileName: String): ByteArray? = luts[fileName]
            override fun saveLutBytes(displayName: String, bytes: ByteArray): String {
                val safe = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                luts[safe] = bytes
                return safe
            }
        }
        store.luts["stock.cube"] = cube
        val template = FilmTemplate(
            id = "render-parity", name = "Render Parity",
            iconKey = PresetIcon.entries.first().key, accentHex = "#FF9F0A",
            lutFileName = "stock.cube", intensity = 1f,
            grain = 0f, halation = 0f, vignette = 0f
        )
        val bytes = ByteArrayOutputStream()
        PresetArchive.exportToStream(template, store, bytes)
        val imported = PresetArchive.importFromStream(
            ByteArrayInputStream(bytes.toByteArray()), store
        )
        val before = CubeLutParser.parse(cube, "before")
        val after = CubeLutParser.parse(
            store.readLutBytes(imported.lutFileName!!)!!, "after"
        )
        val look = quiet.copy(grain = 0f)
        for (patch in listOf(gray(0.1f), gray(0.5f), gray(0.9f),
                floatArrayOf(0.8f, 0.3f, 0.2f), floatArrayOf(0.2f, 0.4f, 0.9f))) {
            val a = render(patch, look, uvCenter, before)
            val b = render(patch, look, uvCenter, after)
            for (ch in 0..2) assertEquals("render drift $patch ch$ch", a[ch], b[ch], 0f)
        }
    }
}
