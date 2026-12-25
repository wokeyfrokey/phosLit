package com.phoslit.app.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator

/**
 * Flagship-camera-style tap-to-focus reticle: a 64dp amber square with inward
 * midpoint ticks that pops in on tap, holds, dims, and fades out.
 *
 * Strictly a viewfinder overlay (`clickable = false`, `focusable = false`): it
 * lives in the live page above the GL surface and is never rendered into baked
 * .jpg or .dng output. Allocations happen only at construction; the draw path
 * is allocation-free (stability-pass convention).
 */
class FocusReticleView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val boxSize = 64f * density
    private val tickLen = 6f * density
    private val amber = Color.parseColor("#FF9F0A")

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = amber
    }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        // Slightly brighter core so ticks read on dark subjects.
        color = amber
    }

    /** Reticle center in this view's coordinate space. */
    private var centerX = 0f
    private var centerY = 0f

    init {
        isClickable = false
        isFocusable = false
        visibility = GONE
    }

    /**
     * Replay the pop-in → hold → dim → fade sequence at (x, y):
     * scale 1.25→1.0 + alpha 0→1 over 180ms (decelerate), hold ~900ms,
     * dim to 45% alpha, then fade out by ~1.8s total.
     */
    fun showAt(x: Float, y: Float) {
        centerX = x
        centerY = y
        animate().cancel()
        alpha = 0f
        scaleX = 1.25f
        scaleY = 1.25f
        visibility = VISIBLE
        invalidate()
        animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                // Hold at full strength, then dim; a second tap cancels this
                // chain because showAt() re-cancels all animations above.
                animate()
                    .alpha(0.45f)
                    .setStartDelay(900L)
                    .setDuration(300L)
                    .withEndAction {
                        animate()
                            .alpha(0f)
                            .setStartDelay(600L)
                            .setDuration(250L)
                            .withEndAction { visibility = GONE }
                            .start()
                    }
                    .start()
            }
            .start()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (alpha <= 0f) return
        val half = boxSize / 2f
        val left = centerX - half
        val top = centerY - half
        val right = centerX + half
        val bottom = centerY + half
        canvas.drawRect(left, top, right, bottom, stroke)
        // Inward midpoint ticks (pro camera apps): one per edge, 6dp long.
        canvas.drawLine(centerX, top, centerX, top + tickLen, tick)
        canvas.drawLine(centerX, bottom, centerX, bottom - tickLen, tick)
        canvas.drawLine(left, centerY, left + tickLen, centerY, tick)
        canvas.drawLine(right, centerY, right - tickLen, centerY, tick)
    }
}
