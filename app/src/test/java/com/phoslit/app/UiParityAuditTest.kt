package com.phoslit.app

import com.phoslit.app.core.AspectRatio
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * 4th-pass gates:
 *  1. UI reachability - every slider declared in activity_main.xml must be
 *     listener-wired, pill-editable, tap-reset (with CLOCK_TICK haptics) and
 *     programmatically synced, so no LookParams control can be orphaned,
 *     invisible or desynced in the PRESET_EDITOR.
 *  2. Strict renderer <-> baker binding-expression parity: the same uniform
 *     must be fed the same expression in both passes, except for a short,
 *     documented allowlist of context-driven sources (time seed, texel grid,
 *     viewfinder-only sentinels).
 *  3. AspectRatio crop math: exact target ratio, single-axis trim, never
 *     upscales - identical math on all five shipping ratios and both frame
 *     orientations (the same function feeds uAspectRect masking and the
 *     baker's center-crop output shrink).
 *  4. The static carousel previews must ride the exact export shader chain
 *     (shared GLSL constants, no copied math) at the 360px glow reference.
 */
class UiParityAuditTest {

    private fun src(path: String): String = File(path).readText().replace("\r\n", "\n")

    private val layout = src("../app/src/main/res/layout/activity_main.xml")
    private val mainSrc = src("../app/src/main/java/com/phoslit/app/MainActivity.kt")
    private val rendererSrc = src("../app/src/main/java/com/phoslit/app/gl/LutRenderer.kt")
    private val bakerSrc = src("../app/src/main/java/com/phoslit/app/gl/OffscreenFilmBaker.kt")
    private val graderSrc = src("../app/src/main/java/com/phoslit/app/gl/PreviewSceneGrader.kt")

    // -------------------------------------------------------------- 1

    private val toneSliders = setOf(
        "sliderExposure", "sliderBrightness", "sliderContrast",
        "sliderHighlights", "sliderShadows", "sliderWarmth"
    )

    @Test
    fun everyXmlSliderIsWiredPillableResettableAndSynced() {
        val xmlSliders = Regex("""@\+id/(slider[A-Za-z]+)""")
            .findAll(layout).map { it.groupValues[1] }.toSet()
        assertTrue("expected all 39 editor sliders, found ${xmlSliders.size}",
            xmlSliders.size >= 39)

        for (name in xmlSliders) {
            // Live listener updates state + pill.
            assertTrue("$name: no addOnChangeListener",
                Regex("binding\\.$name\\.addOnChangeListener").containsMatchIn(mainSrc))
            // Editable numeric pill (accepts wrapped multi-line call arguments).
            val pillName = "tv" + name.removePrefix("slider") + "Value"
            assertTrue("$name: pill $pillName not bound for typing",
                Regex("tv${name.removePrefix("slider")}Value[^)]{0,80}$name").containsMatchIn(mainSrc))
            // Tap-label reset: tone rows route through resetToneParam (haptic),
            // every other row through resetSliderParam (same CLOCK_TICK contract).
            val labelName = "label" + name.removePrefix("slider")
            assertTrue("$name: $labelName not clickable-reset",
                Regex("binding\\.$labelName\\.setOnClickListener").containsMatchIn(mainSrc))
            if (name !in toneSliders) {
                assertTrue("$name: reset must route through haptic resetSliderParam",
                    Regex("resetSliderParam\\(binding\\.$name,").containsMatchIn(mainSrc))
            }
            // Preset selection must push stored values back into the slider.
            assertTrue("$name: never set programmatically (desyncs on preset load)",
                Regex("binding\\.$name\\.value =").containsMatchIn(mainSrc))
        }

        // The haptic contract itself: both reset paths fire CLOCK_TICK.
        assertTrue("resetToneParam must haptic",
            Regex("fun resetToneParam[\\s\\S]{0,160}CLOCK_TICK").containsMatchIn(mainSrc))
        assertTrue("resetSliderParam must haptic",
            Regex("fun resetSliderParam[\\s\\S]{0,220}CLOCK_TICK").containsMatchIn(mainSrc))
    }

    @Test
    fun editorScrollPoolsStayHeightCapped() {
        // The preview must never be pushed off-screen: every editor
        // NestedScrollView caps its height and pads its tail.
        val pools = layout.split("<androidx.core.widget.NestedScrollView")
            .drop(1)
            .map { it.substringBefore(">") }
        assertTrue("expected 3 editor scroll pools, found ${pools.size}", pools.size >= 3)
        for (pool in pools) {
            assertTrue("scroll pool missing maxHeight", pool.contains("android:maxHeight"))
            assertTrue("scroll pool missing bottom padding", pool.contains("android:paddingBottom"))
        }
        // Viewfinder sits in a ratio-locked, screen-anchored container.
        assertTrue("preview carousel must stay screen-anchored",
            layout.contains("app:layout_constraintDimensionRatio=\"3:4\"") &&
                layout.contains("app:layout_constraintBottom_toTopOf=\"@id/thumbDeckContainer\""))
    }

    // -------------------------------------------------------------- 2

    private fun bindingMap(source: String): Map<String, List<String>> {
        val locToUniform = HashMap<String, String>()
        Regex("""(\w+) = GLES30\.glGetUniformLocation\(\w+, "(u\w+)"\)""")
            .findAll(source).forEach { locToUniform[it.groupValues[1]] = it.groupValues[2] }
        val out = HashMap<String, MutableList<String>>()
        Regex("""GLES30\.glUniform[0-9fdi]+\((\w+), ([^\n]*)\)""").findAll(source).forEach { m ->
            val uniform = locToUniform[m.groupValues[1]] ?: return@forEach
            val expr = m.groupValues[2].replace(Regex("\\s+"), "")
            out.getOrPut(uniform) { mutableListOf() }.add(expr)
        }
        return out
    }

    @Test
    fun rendererAndBakerFeedIdenticalExpressionsPerUniform() {
        // Documented context exceptions only - everything else must be the
        // literally same normalized expression on both sides.
        val allowlisted = setOf(
            "uTime",            // animated elapsed vs fixed bake seed
            "uTexelSize",       // sensor texel vs source texel (same formula shape)
            "uHalationTexel",   // view quarter-res grid vs 360px reference grid
            "uTexelStep",       // blur steps follow each pass' grid sizes
            "uLutSize",         // uploaded table size (tracked identically)
            "uCurveActive",     // negated-boolean spelling of the same check
            "uBeforeAfterBypass", // renderer live state vs baker hard 0
            "uCompareSplitX",     // renderer wipe vs baker hard -1
            "uAspectRect"         // renderer mask vs baker crop matrix
        )
        val r = bindingMap(rendererSrc)
        val b = bindingMap(bakerSrc)
        assertEquals("renderer/baker bind different uniform counts", r.keys, b.keys)
        for (uniform in r.keys) {
            if (uniform in allowlisted) continue
            val re = r.getValue(uniform).toSet()
            val be = b.getValue(uniform).toSet()
            assertTrue("$uniform expression drift:\n  renderer=$re\n  baker=$be",
                re == be || (re.size == 1 && be.size == 1 && re.first() == be.first()))
        }
    }

    // -------------------------------------------------------------- 3

    @Test
    fun cropMathIsExactOnEveryRatioAndOrientation() {
        val frames = listOf(4032 to 3024, 3024 to 4032, 1080 to 1440, 4000 to 4000)
        val ratios = AspectRatio.entries
        assertEquals("five shipping ratios", 5, ratios.size)
        assertEquals("XPAN label", "65:24",
            ratios.first { it.name == "RATIO_XPAN" }.label)
        for (ratio in ratios) {
            for ((w, h) in frames) {
                val (cw, ch) = ratio.cropSizeFor(w, h)
                assertTrue("${ratio.label} ${w}x$h produced $cw x $ch", cw > 0 && ch > 0)
                assertTrue("${ratio.label} ${w}x$h upscaled to $cw x $ch", cw <= w && ch <= h)
                // A center crop trims exactly one axis (or neither for native).
                assertTrue("${ratio.label} ${w}x$h trimmed both axes ($cw x $ch)",
                    cw == w || ch == h)
                // Mirror of cropSizeFor's orientation rule: portrait frames
                // always get the vertically-framed target, landscape the
                // horizontal one; the W/H result must match within 1px rounding.
                val r = ratio.ratioWidth / ratio.ratioHeight
                val portrait = h >= w
                val expected = if (portrait) minOf(r, 1f / r) else maxOf(r, 1f / r)
                assertEquals("${ratio.label} on ${w}x$h aspect drift",
                    expected, cw.toFloat() / ch, 1f / ch + 1f / cw + 0.01f)
            }
        }
    }

    // -------------------------------------------------------------- 4

    @Test
    fun staticPreviewsRideTheExportShaderChain() {
        // Carousel pages 1-3 grade through OffscreenFilmBaker itself, not a
        // re-implementation, at the fixed 360px glow reference short edge.
        assertTrue("grader must use the offscreen baker",
            graderSrc.contains("OffscreenFilmBaker") && graderSrc.contains("bakePreview"))
        assertTrue("baker preview and export must share one composite entry",
            Regex("fun bakePreview[\\s\\S]{0,400}renderComposite").containsMatchIn(bakerSrc) &&
                Regex("fun bake[\\s\\S]{0,600}renderComposite").containsMatchIn(bakerSrc))
        assertTrue("glow reference must stay pinned at 360px short edge",
            bakerSrc.contains("GLOW_REFERENCE_SHORT_EDGE = 360"))
        // No private shader copies in the baker: it links the renderer's
        // shared GLSL builder constants.
        assertTrue("baker must not embed its own shader source",
            !bakerSrc.contains("\"\"\"#version"))
        for (shared in listOf("LutRenderer.CAMERA_VERTEX_SHADER", "LutRenderer.BLUR_VERTEX_SHADER",
                "LutRenderer.BLUR_FRAGMENT_SHADER", "LutRenderer.THRESHOLD_FRAGMENT_BAKER_SHADER",
                "LutRenderer.COMPOSITE_FRAGMENT_BAKER_SHADER")) {
            assertTrue("baker must link $shared", bakerSrc.contains(shared))
        }
        // Both composite variants come from one builder -> identical stage order.
        assertTrue("composite variants share one builder",
            Regex("""internal val COMPOSITE_FRAGMENT_SHADER = compositeFragment""").containsMatchIn(rendererSrc) &&
                Regex("""internal val COMPOSITE_FRAGMENT_BAKER_SHADER = compositeFragment""").containsMatchIn(rendererSrc))
    }
}
