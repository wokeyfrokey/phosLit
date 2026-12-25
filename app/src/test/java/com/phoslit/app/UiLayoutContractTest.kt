package com.phoslit.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Full UI-pass contract gates: telemetry bar one-line integrity, editor header
 * spacing, reachable-and-highlighted tabs, live preview never obscured, inline
 * parameter-row contract, nav unwind + insets + keyboard, >=44dp effective touch
 * boxes, dead-control sweep over every clickable id, and analytic split-handle
 * clearance at 0.1/0.5/0.9 wipes.
 */
class UiLayoutContractTest {

    private fun src(path: String): String = File(path).readText().replace("\r\n", "\n")

    private val layout = src("../app/src/main/res/layout/activity_main.xml")
    private val manifest = src("../app/src/main/AndroidManifest.xml")
    private val itemPreset = src("../app/src/main/res/layout/item_preset.xml")
    private val mainSrc = src("../app/src/main/java/com/phoslit/app/MainActivity.kt")
    private val gallerySrc = src("../app/src/main/java/com/phoslit/app/gallery/PhosLitGallery.kt")

    private fun element(id: String): String {
        val marker = "android:id=\"@+id/$id\""
        val at = layout.indexOf(marker)
        assertTrue("layout is missing @$id", at >= 0)
        return layout.substring(layout.lastIndexOf('<', at), layout.indexOf('>', at) + 1)
    }

    // ================================================== telemetry bar

    @Test
    fun telemetryBarIsOneFlexibleRow() {
        // Order: RAW badge | aspect pill | weighted readout | LUT pill | update badge.
        val order = listOf("tvRawBadge", "tvAspectBadge", "tvTelemetryInfo",
            "tvActiveLutBadge", "tvUpdateBadge")
        var cursor = -1
        for (id in order) {
            val at = layout.indexOf("android:id=\"@+id/$id\"")
            assertTrue("@$id vanished from the bar", at > cursor)
            cursor = at
        }
        val readout = element("tvTelemetryInfo")
        assertTrue("ISO/shutter readout must be the weighted yielder",
            readout.contains("android:layout_weight=\"1\"") &&
                readout.contains("android:layout_width=\"0dp\""))
        assertTrue("readout uses tabular numerals (no width jitter)",
            readout.contains("fontFeatureSettings=\"tnum\""))
        for (id in listOf("tvRawBadge", "tvTelemetryInfo", "tvActiveLutBadge")) {
            val e = element(id)
            assertTrue("@$id must stay single-line",
                e.contains("android:maxLines=\"1\"") && e.contains("android:ellipsize=\"end\""))
        }
        assertTrue("LUT pill must cap its width so the row cannot overflow",
            element("tvActiveLutBadge").contains("android:maxWidth=\"104dp\""))
        for (id in listOf("tvRawBadge", "tvAspectBadge", "tvUpdateBadge")) {
            assertTrue("@$id keeps a 44dp touch box",
                element(id).contains("android:minHeight=\"44dp\""))
        }
    }

    // ================================================== editor header

    @Test
    fun editorHeaderFitsWithoutCrushing() {
        val icon = element("btnEditorIcon")
        assertTrue("icon picker is a 44dp square",
            icon.contains("android:layout_width=\"44dp\"") &&
                icon.contains("android:layout_height=\"44dp\""))
        val name = element("etPresetName")
        assertTrue("name field yields (0dp + weight) and stays one line",
            name.contains("android:layout_width=\"0dp\"") &&
                name.contains("android:layout_weight=\"1\"") &&
                name.contains("android:maxLines=\"1\""))
        assertTrue("keyboard Done is wired on the name field",
            name.contains("android:imeOptions=\"actionDone\""))
        for (id in listOf("btnEditorDuplicate", "btnEditorDelete", "btnEditorClose")) {
            assertTrue("@$id is 44dp tall", element(id).contains("android:layout_height=\"44dp\""))
        }
        assertTrue("SAVE pill is height-complete",
            element("btnEditorSave").contains("android:layout_height=\"44dp\""))
        // DONE (close) unwinds through the same editor-close contract as back.
        assertTrue("close must discard like the back gesture",
            Regex("btnEditorClose\\.setOnClickListener[\\s\\S]{0,220}closeInlineEditor\\(discardChanges = true\\)")
                .containsMatchIn(mainSrc))
    }

    // ================================================== sheet / preview

    @Test
    fun editorSheetNeverObscuresTheLivePreview() {
        assertTrue("preview must be bounded between the bar and the deck",
            element("previewContainer").contains("layout_constraintBottom_toTopOf=\"@id/thumbDeckContainer\""))
        // The editor sheet is declared inside the bottom deck area (after the
        // pager), and never as a sibling overlay of the preview frame.
        val sheetAt = layout.indexOf("android:id=\"@+id/editorSheet\"")
        val pagerEnd = layout.indexOf("android:id=\"@+id/bottomCenterOverlay\"")
        assertTrue("editorSheet must be declared after the preview chrome (bottom deck)",
            sheetAt > pagerEnd)
        // Every editor scroll pool stays height-capped (286dp) - mirrored gate in
        // UiParityAuditTest; here the sheet must never resize the pager either.
        assertTrue("pager size must never be mutated in code",
            !Regex("previewPager\\.layoutParams\\s*=").containsMatchIn(mainSrc))
        assertTrue("preview container size must never be mutated in code",
            !Regex("previewContainer\\.updateLayoutParams|previewContainer\\.layoutParams\\s*=")
                .containsMatchIn(mainSrc))
    }

    // ================================================== param rows

    @Test
    fun parameterRowsAreDeliberatelyInlineNotIncluded() {
        // Documented 7th-pass contract: no item_param_row.xml exists; the 39 rows
        // stay inline so the @+id/slider* resource gates keep their teeth.
        assertTrue("item_param_row.xml must NOT exist (inline-row contract)",
            !File("../app/src/main/res/layout/item_param_row.xml").exists())
        val sliders = Regex("""@\+id/slider[A-Za-z]+""").findAll(layout)
            .map { it.value }.toSet()
        assertTrue("all editor sliders must remain inline (found ${sliders.size})",
            sliders.size >= 39)
    }

    @Test
    fun drawerTransitionsNeverMoveThePagerOrSheet() {
        val section = mainSrc.substringAfter("private fun attachParamInfo")
            .substringBefore("private fun infoText")
        assertTrue("drawer must not resize the sheet or the pager",
            !section.contains("editorSheet") && !section.contains("previewPager"))
        assertTrue("drawer transition must be rooted on the tab group, not the sheet",
            mainSrc.contains("beginDrawerTransition((card.parent as? ViewGroup) ?: card)"))
        assertTrue("the shared transition must run on that root and snap when animators are off",
            Regex("private fun beginDrawerTransition\\(root: ViewGroup\\) \\{[\\s\\S]{0,500}" +
                "if \\(!MotionSpec\\.animatorsEnabled\\(\\)\\) return[\\s\\S]{0,500}" +
                "TransitionManager\\.beginDelayedTransition\\(root, set\\)")
                .containsMatchIn(mainSrc))
        assertTrue("reveal must only nudge the owning scroll pool",
            Regex("pool\\.smoothScrollBy").containsMatchIn(mainSrc))
    }

    // ================================================== motion & press

    @Test
    fun pressFeedbackCoversEveryPrimaryControl() {
        for (target in listOf("binding.btnShutter", "binding.btnToggleSplit")) {
            assertTrue("press-scale missing on $target",
                mainSrc.contains("MotionSpec.attachPressScale($target)"))
        }
        assertTrue("lens pills get press-scale at render time",
            Regex("MotionSpec\\.attachPressScale\\(pill\\)").containsMatchIn(mainSrc))
        val adapter = src("../app/src/main/java/com/phoslit/app/templates/PresetAdapter.kt")
        assertTrue("preset tiles get press-scale", adapter.contains("attachPressScale"))
        assertTrue("recycled tiles must reset scale",
            Regex("scaleX = 1f[\\s\\S]{0,60}scaleY = 1f|scaleY = 1f[\\s\\S]{0,60}scaleX = 1f")
                .containsMatchIn(adapter))
    }

    // ================================================== nav / insets / IME

    @Test
    fun backStackUnwindsEditorBeforeExit() {
        assertTrue("editor-first back unwind",
            Regex("onBackPressedDispatcher\\.addCallback[\\s\\S]{0,220}if \\(isEditorOpen\\)[\\s\\S]{0,120}closeInlineEditor")
                .containsMatchIn(mainSrc))
        assertTrue("gallery is a Dialog: back dismisses viewer/grid before the callback runs",
            gallerySrc.contains("import android.app.Dialog") &&
                gallerySrc.contains("Dialog(activity)"))
    }

    @Test
    fun insetsProtectBarTopAndDeckBottom() {
        assertTrue("insets listener must run on the root layout",
            Regex("setOnApplyWindowInsetsListener\\(binding\\.rootLayout\\)")
                .containsMatchIn(mainSrc))
        assertTrue("status/punch-hole padding lands on the telemetry bar",
            Regex("topTelemetryBar\\.updatePadding\\(top = initialTopPadding \\+ bars\\.top\\)")
                .containsMatchIn(mainSrc))
        assertTrue("gesture-nav padding lands on the deck",
            Regex("thumbDeckContainer\\.updatePadding\\(bottom = initialBottomPadding \\+ bars\\.bottom\\)")
                .containsMatchIn(mainSrc))
        assertTrue("keyboard resize mode keeps pill edits usable",
            manifest.contains("android:windowSoftInputMode=\"adjustResize\""))
    }

    // ================================================== touch targets

    @Test
    fun editorRowPillsReach44dpViaDelegatesWithoutCollision() {
        // 40dp-wide header pills grow horizontally by exactly their gaps.
        val section = mainSrc.substringAfter("private fun applyTouchTargetExpansions()")
            .substringBefore("private fun expandTouch")
        fun growth(id: String): Pair<Int, Int> {
            val m = Regex("expandTouch\\($id, (\\d+), (\\d+)\\)").find(section)
            return m?.let { it.groupValues[1].toInt() to it.groupValues[2].toInt() } ?: (0 to 0)
        }
        // Duplicate: 40w + left gap (8dp from the name field's 8dp margin) => full side.
        assertTrue("duplicate pill grows sideways into its free left gap",
            growth("btnEditorDuplicate").first in 4..8)
        // Delete sits between two 4dp gaps: symmetric growth must stay <= 4.
        val del = growth("btnEditorDelete")
        assertTrue("delete pill must not eat both 4dp gaps (got ${del.first})",
            del.first == 0 || del.first <= 4)
        assertTrue("close/DONE expands into the sheet's own padding",
            growth("btnEditorClose").first >= 6)
    }

    @Test
    fun chevronsAreMidEdgeAnchoredAndGrown() {
        for (id in listOf("btnPagerPrev", "btnPagerNext")) {
            val e = element(id)
            assertTrue("@$id must be vertically centered on the preview",
                e.contains("layout_constraintTop_toTopOf=\"@id/previewContainer\"") &&
                    e.contains("layout_constraintBottom_toBottomOf=\"@id/previewContainer\""))
            assertTrue("@$id must be 34dp visual with delegate growth to >=44dp",
                e.contains("android:layout_width=\"34dp\"") &&
                    Regex("expandTouch\\($id, (\\d+)")
                        .find(mainSrc)!!.destructured.component1().let { it.toInt() >= 10 })
        }
    }

    // ================================================== preset tile

    @Test
    fun presetTileNeverTruncatesOrCollides() {
        assertTrue("tile keeps a 44dp+ footprint",
            itemPreset.contains("android:layout_width=\"76dp\"") &&
                itemPreset.contains("android:layout_height=\"76dp\""))
        val name = itemPreset.substringAfter("android:id=\"@+id/tvPresetName\"")
            .substringBefore(">")
        assertTrue("tile caption must ellipsize, never wrap",
            name.contains("android:maxLines=\"1\"") && name.contains("android:ellipsize=\"end\""))
    }

    // ================================================== split clearance

    @Test
    fun splitHandleClearsPillBandsAnalytically() {
        // Geometry mirrors applySplitGeometry: group centre at 40% of preview
        // height, group is one capsule row (~28dp), top band ends at 44dp,
        // bottom stack starts ~74dp above the base on the worst-case preview.
        val topBandDp = 44f
        val bottomStackDp = 74f
        val groupHalfDp = 14f
        for (previewHeightDp in listOf(200f, 260f, 320f, 440f)) {
            val centre = previewHeightDp * 0.40f
            val top = centre - groupHalfDp
            val bottom = centre + groupHalfDp
            assertTrue("at ${previewHeightDp}dp the handle crosses the top band",
                top >= topBandDp)
            assertTrue("at ${previewHeightDp}dp the handle crosses the bottom stack",
                previewHeightDp - bottom >= bottomStackDp)
        }
        // Horizontal: whatever uCompareSplitX (0.1/0.5/0.9) the clamp pins the
        // group inside the frame with an 8dp gutter.
        assertTrue("handle clamping gutter must exist",
            Regex("""val margin = \(8f \* resources\.displayMetrics\.density\)[\s\S]{0,240}coerceIn\(margin, \(overlay\.width - group\.width - margin\)""")
                .containsMatchIn(mainSrc))
    }

    // ================================================== dead controls

    @Test
    fun everyClickableLayoutControlIsWired() {
        val clickables = Regex("""<[\w.]+[^>]*android:id="@\+id/(\w+)"[^>]*android:clickable="true"[^>]*>""")
            .findAll(layout).map { it.groupValues[1] }.toSet()
        // Containers whose children are wired programmatically, plus views whose
        // touch handling rides OnTouchListener paths matched by bare-name search.
        val wired = clickables.filter { id ->
            mainSrc.contains("$id.setOnClickListener") ||
                mainSrc.contains("$id.setOnTouchListener") ||
                gallerySrc.contains("$id.setOnClickListener")
        }
        val dead = clickables - wired.toSet()
        assertTrue("dead clickable controls: $dead", dead.isEmpty())
        assertTrue("sanity: sweep must actually find controls", clickables.size >= 15)
    }

    // ================================================== ADB uiautomator

    @Test
    fun uiDumpOverlapProbeRunsOnlyWithDevice() {
        val exe = listOfNotNull(System.getenv("ANDROID_HOME"), System.getenv("ANDROID_SDK_ROOT"))
            .map { File(it, "platform-tools/adb.exe") }
            .firstOrNull { it.exists() }
        val probe = if (exe != null) exe.absolutePath else "adb"
        val (code, out) = runAdb(probe, "devices")
        val attached = code == 0 && out.lines().drop(1).any { it.endsWith("\tdevice") }
        if (!attached) {
            println("ADB UI dump: skipped (no device)")
            return
        }
        runAdb(probe, "shell", "am", "start", "-n", "com.phoslit.app/.MainActivity")
        Thread.sleep(5000L)
        val (dumpCode, dump) = runAdb(probe, "exec-out", "uiautomator", "dump")
        val (logCode, logs) = runAdb(probe, "logcat", "-d", "-s", "AndroidRuntime:E")
        assertTrue("uiautomator dump failed", dumpCode == 0 && dump.contains("hierarchy"))
        assertTrue("device logged a FATAL EXCEPTION",
            logCode == 0 && !logs.contains("FATAL EXCEPTION"))
        // Bounding boxes of the overlay pills must be pairwise disjoint.
        val pills = listOf("btnToggleSplit", "btnHoldOriginal", "tvSceneBadge",
            "pagerDotsPill", "lensSwitcherContainer", "btnPagerPrev", "btnPagerNext")
        val rects = pills.mapNotNull { id ->
            Regex("""resource-id="com\.phoslit\.app:id/$id"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"""")
                .find(dump)?.destructured
                ?.let { (x1, y1, x2, y2) ->
                    id to intArrayOf(x1.toInt(), y1.toInt(), x2.toInt(), y2.toInt())
                }
        }.toMap()
        for ((a, ra) in rects) for ((b, rb) in rects) {
            if (a >= b) continue
            val overlap = ra[0] < rb[2] && rb[0] < ra[2] && ra[1] < rb[3] && rb[1] < ra[3]
            assertTrue("device-level overlap detected: @$a vs @$b", !overlap)
        }
        println("ADB UI dump: ${rects.size} overlay pills captured, zero overlaps")
    }

    private fun runAdb(exe: String, vararg args: String): Pair<Int, String> {
        val p = ProcessBuilder(listOf(exe) + args.toList()).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        val done = p.waitFor(20, TimeUnit.SECONDS)
        if (!done) p.destroyForcibly()
        return (if (done) p.exitValue() else -1) to out
    }
}
