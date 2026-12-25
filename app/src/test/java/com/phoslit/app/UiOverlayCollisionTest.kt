package com.phoslit.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 8th-pass gates: the preview frame's floating chrome must live in mutually
 * exclusive, edge-anchored zones, so no pill/badge/divider-label combination can
 * ever overlap - in CAMERA mode, PRESET_EDITOR mode (all tabs, LIVE page and
 * static scenes) or while the DaVinci split wipe is dragged to any position.
 */
class UiOverlayCollisionTest {

    private fun src(path: String): String = File(path).readText().replace("\r\n", "\n")

    private val layout = src("../app/src/main/res/layout/activity_main.xml")
    private val mainSrc = src("../app/src/main/java/com/phoslit/app/MainActivity.kt")
    private val styles = src("../app/src/main/res/values/styles.xml")

    /** The opening tag block of the view carrying [id]. */
    private fun element(id: String): String {
        val marker = "android:id=\"@+id/$id\""
        val at = layout.indexOf(marker)
        assertTrue("layout is missing @$id", at >= 0)
        return layout.substring(layout.lastIndexOf('<', at), layout.indexOf('>', at) + 1)
    }

    /** True when [childId] is nested inside the element [parentId]. */
    private fun isNested(parentId: String, childId: String): Boolean {
        val parentAt = layout.indexOf("android:id=\"@+id/$parentId\"")
        assertTrue("layout is missing @$parentId", parentAt >= 0)
        val childAt = layout.indexOf("android:id=\"@+id/$childId\"")
        assertTrue("layout is missing @$childId", childAt >= 0)
        if (childAt < parentAt) return false
        // The parent element must still be open where the child tag begins.
        return layout.indexOf("</LinearLayout>", parentAt) > childAt
    }

    // -------------------------------------------------------------- 1

    @Test
    fun topRightActionRowIsOneEdgePinnedCapsule() {
        assertTrue("split toggle must live inside the topEnd row",
            isNested("topEndOverlay", "btnToggleSplit"))
        assertTrue("before/after hold pill belongs to the same topEnd row",
            isNested("topEndOverlay", "btnHoldOriginal"))
        val row = element("topEndOverlay")
        assertTrue("topEnd row must be horizontal", row.contains("android:orientation=\"horizontal\""))
        assertTrue("topEnd row pins to the preview's top-right",
            row.contains("layout_constraintEnd_toEndOf=\"@id/previewContainer\"") &&
                row.contains("layout_constraintTop_toTopOf=\"@id/previewContainer\""))
        assertTrue("topEnd row keeps the 10dp edge inset",
            row.contains("android:layout_marginTop=\"10dp\"") &&
                row.contains("android:layout_marginEnd=\"10dp\""))
        // Fixed internal gap so the two capsules never share coordinates.
        assertTrue("action pills need an 8dp internal gap",
            element("btnHoldOriginal").contains("android:layout_marginStart=\"8dp\""))
    }

    @Test
    fun sceneBadgeCannotGrowIntoTheActionRow() {
        val badge = element("tvSceneBadge")
        assertTrue("badge must chain against the topEnd row",
            badge.contains("layout_constraintEnd_toStartOf=\"@id/topEndOverlay\""))
        assertTrue("badge must shrink instead of colliding",
            badge.contains("layout_constrainedWidth=\"true\""))
        assertTrue("badge stays single-line",
            badge.contains("android:maxLines=\"1\"") && badge.contains("android:ellipsize=\"end\""))
    }

    @Test
    fun bottomZoneIsASingleVerticalStack() {
        assertTrue("lens switcher must be inside bottomCenterOverlay",
            isNested("bottomCenterOverlay", "lensSwitcherContainer"))
        assertTrue("pagination pill must be inside bottomCenterOverlay",
            isNested("bottomCenterOverlay", "pagerDotsPill"))
        val zone = element("bottomCenterOverlay")
        assertTrue("bottom zone stacks vertically",
            zone.contains("android:orientation=\"vertical\"") &&
                zone.contains("android:gravity=\"center_horizontal\""))
        assertTrue("bottom zone anchors to the preview bottom",
            zone.contains("layout_constraintBottom_toBottomOf=\"@id/previewContainer\"") &&
                zone.contains("android:layout_marginBottom=\"10dp\""))
        // The stack gap lives on the lens row so hiding it never leaves a hole.
        assertTrue("stacked rows keep an 8dp gap",
            element("lensSwitcherContainer").contains("android:layout_marginBottom=\"8dp\""))
        assertTrue("lens row and dots must not carry their own conflicting bottom anchors",
            !element("lensSwitcherContainer").contains("layout_constraintBottom_toBottomOf") &&
                !element("pagerDotsPill").contains("layout_constraintBottom_toBottomOf"))
    }

    @Test
    fun statusPillSitsBelowTheTopCapsuleBand() {
        val status = element("tvCaptureStatus")
        assertTrue("capture status must clear the top pill row",
            status.contains("android:layout_marginTop=\"44dp\""))
        assertTrue("capture status stays single-line",
            status.contains("android:maxLines=\"1\"") && status.contains("android:ellipsize=\"end\""))
    }

    // -------------------------------------------------------------- 2

    @Test
    fun dividerLabelsRideTheHandleInsteadOfTheCorners() {
        assertTrue("ORIG label must be glued to the divider group",
            isNested("splitDividerGroup", "splitLabelOriginal"))
        assertTrue("handle must be inside the divider group",
            isNested("splitDividerGroup", "splitDragHandle"))
        assertTrue("FILM label must be glued to the divider group",
            isNested("splitDividerGroup", "splitLabelGraded"))
        // No corner-pinned labels survive inside the wipe overlay.
        val overlay = layout.substring(
            layout.indexOf("android:id=\"@+id/splitCompareOverlay\""),
            layout.indexOf("android:id=\"@+id/splitDividerGroup\"")
        )
        assertTrue("wipe overlay must keep no top-corner children",
            !overlay.contains("android:layout_gravity=\"top|start\"") &&
                !overlay.contains("android:layout_gravity=\"top|end\""))
    }

    @Test
    fun dividerGroupStaysClippedAndClearOfPillZones() {
        val geo = mainSrc.substringAfter("val group = binding.splitDividerGroup")
            .substringBefore("applySceneSplitClips()")
        assertTrue("divider group must be clamped inside the preview", geo.contains("coerceIn"))
        assertTrue("divider group must sit at 40% height", geo.contains("overlay.height * 0.40f"))
    }

    // -------------------------------------------------------------- 3

    @Test
    fun shutterDeckUsesChainsNotCenteredOverlaps() {
        val shutter = element("btnShutter")
        assertTrue("shutter must chain off the left cluster",
            shutter.contains("layout_constraintStart_toEndOf=\"@id/btnQuickEdit\""))
        assertTrue("shutter must chain off the +LUT pill",
            shutter.contains("layout_constraintEnd_toStartOf=\"@id/btnQuickImportLut\""))
        assertTrue("shutter must no longer be parent-centered (overlap on narrow screens)",
            !shutter.contains("layout_constraintStart_toStartOf=\"parent\""))
        assertTrue("shutter ring keeps a >=44dp touch box",
            element("btnShutter").contains("android:layout_width=\"74dp\""))
        for (id in listOf("btnGallery", "btnQuickEdit", "btnQuickImportLut")) {
            val e = element(id)
            val w = Regex("""layout_width="(\d+)dp"""").find(e)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val h = Regex("""layout_height="(\d+)dp"""").find(e)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            assertTrue("@$id touches 44dp on both axes", w >= 44 && h >= 44)
        }
    }

    @Test
    fun telemetryBadgesStaySingleLineWithGaps() {
        for (id in listOf("tvRawBadge", "tvTelemetryInfo", "tvActiveLutBadge")) {
            val e = element(id)
            assertTrue("@$id must ellipsize on narrow screens",
                e.contains("android:maxLines=\"1\"") && e.contains("android:ellipsize=\"end\""))
        }
        val aspect = element("tvAspectBadge")
        assertTrue("aspect pill keeps a 44dp touch box",
            aspect.contains("android:minHeight=\"44dp\"") && aspect.contains("android:minWidth=\"44dp\""))
    }

    @Test
    fun editorHeaderNameFieldYieldsSpace() {
        val name = element("etPresetName")
        assertTrue("preset name must be the flexible child",
            name.contains("android:layout_width=\"0dp\"") && name.contains("android:layout_weight=\"1\""))
        assertTrue("preset name stays single-line", name.contains("android:maxLines=\"1\""))
    }

    // -------------------------------------------------------------- 4

    @Test
    fun segmentedTabsNeverWrapTheirCaptions() {
        for (id in listOf("tabLut", "tabLight", "tabCurve", "tabColor", "tabEffects")) {
            val e = element(id)
            assertTrue("@$id must stay single-line", e.contains("android:maxLines=\"1\""))
            assertTrue("@$id must share its row by weight (even spacing)",
                e.contains("android:layout_width=\"0dp\"") && e.contains("android:layout_weight=\"1\""))
        }
    }

    @Test
    fun parameterRowsKeepLabelToggleAndPillSeparated() {
        val label = styles.substringAfter("<style name=\"ParamLabel\"")
            .substringBefore("</style>")
        assertTrue("row label must be the weighted, yielding child",
            label.contains("android:layout_width\">0dp") && label.contains("android:layout_weight\">1"))
        val pill = styles.substringAfter("<style name=\"ValuePill\"")
            .substringBefore("</style>")
        val minWidth = Regex("""minWidth">(\d+)dp""").find(pill)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        assertTrue("value pill needs >=56dp so typed values never crush the label",
            minWidth >= 56)
        // The info toggle is a fixed 44dp column between label and pill.
        assertTrue("info toggle owns a 44dp touch column",
            mainSrc.contains("(44 * d).roundToInt(), LinearLayout.LayoutParams.MATCH_PARENT"))
    }

    @Test
    fun editorScrollPoolsPadTheirTailBeyondTheLastRow() {
        val pools = layout.split("<androidx.core.widget.NestedScrollView")
            .drop(1)
            .map { it.substringBefore(">") }
        assertTrue("expected the five editor scroll pools", pools.size == 5)
        for (pool in pools) {
            val pad = Regex("""paddingBottom="(\d+)dp"""").find(pool)
                ?.groupValues?.get(1)?.toIntOrNull() ?: 0
            assertTrue("scroll pool must pad >=16dp so open drawers clear the nav inset",
                pad >= 16)
            assertTrue("scroll pool must set clipToPadding=false",
                pool.contains("android:clipToPadding=\"false\""))
        }
    }

    // -------------------------------------------------------------- 5

    @Test
    fun touchExpansionNeverInvadesNeighbouringPills() {
        val section = mainSrc.substringAfter("private fun applyTouchTargetExpansions()")
            .substringBefore("private fun expandTouch")
        val calls = Regex("""expandTouch\((\w+),\s*(\d+),\s*(\d+)\)""").findAll(section)
            .toList()
        assertTrue("floating chrome must declare touch padding", calls.size >= 10)
        val rows = setOf("btnToggleSplit", "btnHoldOriginal", "tabLut", "tabLight",
            "tabCurve", "tabColor", "tabEffects", "btnResetCurve",
            "tabCurveLuma", "tabCurveRed", "tabCurveGreen", "tabCurveBlue")
        for (call in calls) {
            val (name, growW, growH) = call.destructured
            if (name in rows) {
                assertTrue("@$name grows horizontally and would steal a neighbour's taps",
                    growW == "0")
                assertTrue("@$name needs vertical growth to reach 44dp", growH.toInt() >= 10)
            }
        }
        assertTrue("delegates must be applied through the parent",
            mainSrc.contains("parent.touchDelegate = TouchDelegate(rect, view)"))
    }

    @Test
    fun wipeDragStillProtectsPagerSwiping() {
        // Divider capture is radius-gated, so the pager keeps every other touch.
        assertTrue("divider hit-slop must stay radius-gated",
            Regex("abs\\(event\\.x - splitCompareX \\* w\\) <= slopPx").containsMatchIn(mainSrc))
        assertTrue("holding the divider must lock page swiping",
            Regex("if \\(splitDragging\\)[\\s\\S]{0,320}setUserInputEnabled\\(false\\)")
                .containsMatchIn(mainSrc))
        assertTrue("release must restore page swiping even if the wipe toggled off",
            Regex("ACTION_UP, MotionEvent\\.ACTION_CANCEL -> \\{[\\s\\S]{0,700}setUserInputEnabled\\(true\\)")
                .containsMatchIn(mainSrc))
    }
}
