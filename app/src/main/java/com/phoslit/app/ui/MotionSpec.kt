package com.phoslit.app.ui

import android.animation.ValueAnimator
import android.view.MotionEvent
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.TextView

/**
 * Single source of truth for the app's motion language: restrained,
 * spring-damped, never bouncy. Every animated transition in the preset
 * editor routes through these tokens so drawers, tabs and the deck swap
 * share one feel.
 *
 * Motion is honored-but-skippable: when the system has animations disabled
 * ([ValueAnimator.areAnimatorsEnabled]) all durations collapse to 0 and
 * views snap straight to their resting state.
 */
object MotionSpec {

    /** Drawer chevron + small state flips. */
    const val FAST_MS = 160L

    /** Tab crossfades, pill flashes. */
    const val TAB_MS = 180L

    /** Info-drawer expand/collapse, tile reveals. */
    const val MEDIUM_MS = 240L

    /** CAMERA <-> EDITOR deck swap. */
    const val SLOW_MS = 280L

    /** Decelerating ease with no overshoot: fast out, feather-light landing. */
    val SPRING: PathInterpolator = PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)

    /** Press micro-feedback scale for shutter, lens pills and preset tiles. */
    const val PRESS_SCALE = 0.96f

    /** "Value reset" acknowledgement dip on numeric pills. */
    const val PILL_FLASH_MS = 140L

    fun animatorsEnabled(): Boolean = ValueAnimator.areAnimatorsEnabled()

    /** Duration scaled to the current system animation setting. */
    fun duration(ms: Long): Long = if (animatorsEnabled()) ms else 0L

    /**
     * Spring-damped press feedback: scales [view] to [PRESS_SCALE] while the
     * finger is down and releases back. Never swallows the click.
     */
    fun attachPressScale(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate()
                    .scaleX(PRESS_SCALE)
                    .scaleY(PRESS_SCALE)
                    .setDuration(duration(FAST_MS / 2))
                    .setInterpolator(SPRING)
                    .start()

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(duration(FAST_MS))
                    .setInterpolator(SPRING)
                    .start()
            }
            false
        }
    }

    /**
     * Brief alpha dip (0.65 -> 1.0) used as a "value reset" acknowledgement
     * on the numeric pills beside sliders.
     */
    fun flashPill(pill: TextView) {
        pill.animate().cancel()
        if (!animatorsEnabled()) {
            pill.alpha = 1f
            return
        }
        pill.alpha = 0.65f
        pill.animate()
            .alpha(1f)
            .setDuration(PILL_FLASH_MS)
            .setInterpolator(SPRING)
            .start()
    }

    /**
     * Swaps two panels that never share vertical space (editor tabs, film
     * sub-panels): the outgoing half fades and glides up, then the incoming
     * half glides in. Sequenced so the sheet height never grows mid-motion.
     */
    fun swapPanels(outgoing: View?, incoming: View) {
        val d = incoming.resources.displayMetrics.density
        incoming.animate().cancel()
        if (outgoing == null || outgoing === incoming ||
            outgoing.visibility != View.VISIBLE || !animatorsEnabled()
        ) {
            outgoing?.animate()?.cancel()
            outgoing?.visibility = View.GONE
            incoming.alpha = 1f
            incoming.translationY = 0f
            incoming.visibility = View.VISIBLE
            if (outgoing != null && animatorsEnabled()) glideIn(incoming, d)
            return
        }
        outgoing.animate().cancel()
        outgoing.animate()
            .alpha(0f)
            .translationY(-6f * d)
            .setDuration(TAB_MS / 2)
            .setInterpolator(SPRING)
            .withEndAction {
                outgoing.alpha = 1f
                outgoing.translationY = 0f
                outgoing.visibility = View.GONE
                glideIn(incoming, d)
            }
            .start()
    }

    private fun glideIn(view: View, density: Float) {
        view.animate().cancel()
        view.alpha = 0f
        view.translationY = 6f * density
        view.visibility = View.VISIBLE
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(TAB_MS / 2)
            .setInterpolator(SPRING)
            .start()
    }
}
