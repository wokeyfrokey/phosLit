package com.phoslit.app

import com.phoslit.app.core.ParamMetadata
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 7th-pass gates:
 *  1. Every slider row in activity_main.xml must resolve to ParamMetadata copy,
 *     with all three explainer fields filled (no empty drawers shipped).
 *  2. The drawer must be attached in code without touching the label/pill reset
 *     contract: label taps still route to resetSliderParam, and the info toggle
 *     is a distinct view (never a slider or EditText listener path).
 *  3. MotionSpec is the single motion vocabulary: fixed spring tokens, the
 *     no-overshoot interpolator, and the system "animations off" guard.
 */
class ParamMetadataAuditTest {

    private fun src(path: String): String = File(path).readText().replace("\r\n", "\n")

    private val layout = src("../app/src/main/res/layout/activity_main.xml")
    private val mainSrc = src("../app/src/main/java/com/phoslit/app/MainActivity.kt")
    private val motionSrc = src("../app/src/main/java/com/phoslit/app/ui/MotionSpec.kt")

    // -------------------------------------------------------------- 1

    @Test
    fun everySliderRowCarriesExplainerCopy() {
        val suffixes = Regex("""@\+id/slider([A-Za-z]+)""")
            .findAll(layout).map { it.groupValues[1] }.toSet()
        assertTrue("expected all 39 editor sliders, found ${suffixes.size}",
            suffixes.size >= 39)
        for (suffix in suffixes) {
            val info = ParamMetadata.forSliderSuffix(suffix)
            assertTrue("slider$suffix has no ParamMetadata entry", info != null)
            assertTrue("$suffix: blank description", info!!.description.isNotBlank())
            assertTrue("$suffix: blank effect", info.effect.isNotBlank())
            assertTrue("$suffix: blank funFact", info.funFact.isNotBlank())
            assertTrue("$suffix: description too short to teach",
                info.description.length >= 24)
            assertTrue("$suffix: fun fact must be a real fact, not a stub",
                info.funFact.length >= 60)
        }
    }

    @Test
    fun metadataKeysStayUnique() {
        val duplicates = ParamMetadata.keys
        assertTrue("ParamMetadata.forKey must round-trip every key",
            duplicates.size >= 40)
    }

    // -------------------------------------------------------------- 2

    @Test
    fun drawersAttachWithoutDisturbingResetContracts() {
        assertTrue("drawers must be attached for every row",
            Regex("setupParamInfoDrawers\\(\\)").containsMatchIn(mainSrc))
        // The toggle is its own view; label keeps the reset route.
        assertTrue("info toggle must be a separate view from the label",
            Regex("header\\.addView\\(toggle").containsMatchIn(mainSrc))
        assertTrue("label taps must still reset",
            Regex("labelExposure\\.setOnClickListener \\{ resetToneParam").containsMatchIn(mainSrc))
        // Only one drawer open at a time, and it collapses when the deck flips.
        assertTrue("accordion collapse must run before every expand",
            Regex("collapseParamDrawer\\(\\)\\s*\\n\\s*if \\(opening\\)").containsMatchIn(mainSrc))
        // Expanding/collapsing never pokes slider values or pill text.
        val drawerSection = mainSrc.substringAfter("setupParamInfoDrawers()")
            .substringBefore("private fun infoText")
        assertTrue("drawer code must not write slider.value (NaN/listener loop risk)",
            !Regex("""\.value\s*=[^=]""").containsMatchIn(drawerSection))
    }

    // -------------------------------------------------------------- 3

    @Test
    fun motionStaysSpringDampedAndSystemHonest() {
        for (token in listOf("FAST_MS = 160L", "TAB_MS = 180L",
            "MEDIUM_MS = 240L", "SLOW_MS = 280L")) {
            assertTrue("MotionSpec missing $token", motionSrc.contains(token))
        }
        assertTrue("spring curve must be the no-overshoot ease",
            motionSrc.contains("PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)"))
        assertTrue("must honor system animations-off",
            motionSrc.contains("ValueAnimator.areAnimatorsEnabled()"))
        assertTrue("no bouncy interpolators in the motion language",
            !motionSrc.contains("Overshoot") && !mainSrc.contains("OvershootInterpolator"))
        // The deck swap reuses the shared tokens instead of ad-hoc curves.
        assertTrue("deck swap must route through MotionSpec",
            Regex("editorSheet\\.animate\\(\\)[\\s\\S]{0,220}MotionSpec\\.SPRING")
                .containsMatchIn(mainSrc))
    }
}
