package com.phoslit.app.core

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Selectable capture framings, cycled by the top-bar pill.
 *
 * Ratios are stated in their canonical LANDSCAPE form (4:3, 3:2, 16:9, 65:24)
 * but every crop is computed orientation-aware against the actual frame, so a
 * portrait phone preview crops the portrait representation of the same ratio
 * (e.g. 16:9 -> 9:16 pillarbox) and the baked .jpg matches the viewfinder
 * framing 1:1 by construction: both paths call [cropSizeFor].
 *
 * Lives in `core/` (pure data, zero Android imports) so the viewfinder
 * renderer, the offscreen baker, and JVM parity tests share one truth.
 */
enum class AspectRatio(val label: String, val ratioWidth: Float, val ratioHeight: Float) {
    RATIO_4_3("4:3", 4f, 3f),
    RATIO_3_2("3:2", 3f, 2f),
    RATIO_16_9("16:9", 16f, 9f),
    RATIO_1_1("1:1", 1f, 1f),
    RATIO_XPAN("65:24", 65f, 24f);

    fun next(): AspectRatio = entries[(ordinal + 1) % entries.size]

    /**
     * Center-crop pixel dimensions of a [frameW]x[frameH] frame to this ratio,
     * interpreted against the frame's own orientation: the ratio's long edge
     * always follows the frame's long edge, so a portrait 3:4 frame cycling to
     * "16:9" yields a tall 9:16-style pillarbox crop, never a sideways crop.
     * Never upscales: results are clamped to the input bounds, and identity
     * ratios (or frames already at the target ratio) return the full frame.
     */
    fun cropSizeFor(frameW: Int, frameH: Int): Pair<Int, Int> {
        if (frameW <= 0 || frameH <= 0) return frameW to frameH
        val portraitFrame = frameH >= frameW
        // Target width/height expressed in the frame's own orientation.
        val target = if (portraitFrame) {
            minOf(ratioWidth, ratioHeight) / max(ratioWidth, ratioHeight)
        } else {
            maxOf(ratioWidth, ratioHeight) / minOf(ratioWidth, ratioHeight)
        }
        val frameAspect = frameW.toFloat() / frameH.toFloat()
        return if (frameAspect < target) {
            // Frame is narrower than the target: crop height (letterbox bars top/bottom).
            val h = ((frameW / target).roundToInt()).coerceIn(1, frameH)
            frameW to h
        } else {
            // Frame is wider: crop width (pillarbox bars left/right).
            val w = ((frameH * target).roundToInt()).coerceIn(1, frameW)
            w to frameH
        }
    }

    companion object {
        /** Defensive preference read: null/unknown names fall back to the native 4:3. */
        fun fromName(name: String?): AspectRatio =
            entries.firstOrNull { it.name == name } ?: RATIO_4_3
    }
}
