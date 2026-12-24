package com.phoslit.app.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import com.phoslit.app.R
import com.phoslit.app.core.ToneCurveMath
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Lightroom-style interactive tone curve card: monotone cubic through draggable
 * control points. Tap empty plot to add a point, drag points, double-tap a point
 * to remove it (endpoints stay). The rendered spline is the exact same
 * [ToneCurveMath] evaluation the GPU ramp bake uses — what you draw is what ships.
 *
 * Zero third-party dependencies; styled with the phos design tokens.
 */
class ToneCurveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** Callback with sanitized flat [x0,y0,x1,y1,...] points after every edit. */
    var onCurveChanged: ((FloatArray) -> Unit)? = null

    private val plot = ArrayList<Pair<Float, Float>>(6)
    private var dragIndex = -1
    private var lastTapTimeMs = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f

    private val cardColor = ContextCompat.getColor(context, R.color.phos_surface)
    private val hairline = ContextCompat.getColor(context, R.color.phos_card_border)
    private val gridColor = ContextCompat.getColor(context, R.color.phos_track_inactive)
    private val amber = ContextCompat.getColor(context, R.color.phos_accent_amber)

    private val density = resources.displayMetrics.density
    private val corner = 14f * density
    private val pad = 12f * density
    private val hitRadius = 20f * density
    private val pointRadius = 5f * density

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cardColor
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = hairline
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = gridColor
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val refPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.phos_text_muted)
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        pathEffect = DashPathEffect(floatArrayOf(4f * density, 4f * density), 0f)
    }
    private val curvePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = amber
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val pointFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val pointSelected = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = amber
        style = Paint.Style.FILL
    }
    private val pointStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.phos_black)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }

    init {
        setPoints(ToneCurveMath.sanitize(floatArrayOf(0f, 0f, 1f, 1f)))
    }

    /** Replace the editable points (e.g. when switching LUMA/R/G/B channel). */
    fun setPoints(flat: FloatArray) {
        plot.clear()
        val s = ToneCurveMath.sanitize(flat)
        var i = 0
        while (i + 1 < s.size) {
            plot += s[i] to s[i + 1]
            i += 2
        }
        invalidate()
    }

    fun pointsFlat(): FloatArray {
        val out = FloatArray(plot.size * 2)
        plot.forEachIndexed { j, (x, y) ->
            out[j * 2] = x
            out[j * 2 + 1] = y
        }
        return out
    }

    fun resetToIdentity() {
        setPoints(floatArrayOf(0f, 0f, 1f, 1f))
        onCurveChanged?.invoke(pointsFlat())
    }

    // Reused draw scratch (lint DrawAllocation: never allocate in onDraw).
    private val plotRectF = RectF()
    private val cardRect = RectF()
    private val curvePath = Path()

    private fun plotRect(): RectF {
        plotRectF.set(pad, pad, width - pad, height - pad)
        return plotRectF
    }

    private fun toPlot(x: Float, y: Float): FloatArray {
        val r = plotRect()
        return floatArrayOf(
            ((x - r.left) / max(r.width(), 1f)).coerceIn(0f, 1f),
            (1f - (y - r.top) / max(r.height(), 1f)).coerceIn(0f, 1f)
        )
    }

    private fun toScreen(px: Float, py: Float): FloatArray {
        val r = plotRect()
        return floatArrayOf(r.left + px * r.width(), r.top + (1f - py) * r.height())
    }

    private fun nearestPoint(x: Float, y: Float): Int {
        var best = -1
        var bestDist = hitRadius
        for (i in plot.indices) {
            val s = toScreen(plot[i].first, plot[i].second)
            val d = hypot((x - s[0]).toDouble(), (y - s[1]).toDouble()).toFloat()
            if (d <= bestDist) {
                bestDist = d
                best = i
            }
        }
        return best
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val hit = nearestPoint(event.x, event.y)
                val now = System.currentTimeMillis()
                val isDouble = hit >= 0 &&
                    now - lastTapTimeMs < DOUBLE_TAP_MS &&
                    abs(event.x - lastTapX) < hitRadius &&
                    abs(event.y - lastTapY) < hitRadius
                if (isDouble && hit > 0 && hit < plot.lastIndex) {
                    // Double tap on a removable interior point: delete it.
                    plot.removeAt(hit)
                    dragIndex = -1
                    commit()
                    performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                    return true
                }
                lastTapTimeMs = now
                lastTapX = event.x
                lastTapY = event.y
                dragIndex = if (hit >= 0) {
                    hit
                } else {
                    // Tap on empty plot: insert a new control point.
                    if (plot.size >= MAX_POINTS) {
                        -1
                    } else {
                        val p = toPlot(event.x, event.y)
                        var insertAt = plot.size
                        for (i in plot.indices) {
                            if (plot[i].first > p[0]) {
                                insertAt = i
                                break
                            }
                        }
                        plot.add(insertAt, p[0] to p[1])
                        enforceSpacing()
                        insertAt
                    }
                }
                parent?.requestDisallowInterceptTouchEvent(true)
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (dragIndex >= 0 && dragIndex < plot.size) {
                    val p = toPlot(event.x, event.y)
                    val isEndpoint = dragIndex == 0 || dragIndex == plot.lastIndex
                    plot[dragIndex] = (if (isEndpoint) plot[dragIndex].first else p[0]) to p[1]
                    enforceSpacing()
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragIndex >= 0) commit()
                dragIndex = -1
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    /** Keep strictly increasing x with a minimum gap so the spline stays valid. */
    private fun enforceSpacing() {
        for (i in 1 until plot.size) {
            val prev = plot[i - 1].first
            if (plot[i].first <= prev + MIN_SPACING) {
                plot[i] = min(prev + MIN_SPACING, 1f) to plot[i].second
            }
        }
        plot.sortBy { it.first }
        // Last point must own x=1, first must own x=0.
        if (plot.isNotEmpty()) plot[0] = 0f to plot[0].second
        plot[plot.lastIndex] = 1f to plot[plot.lastIndex].second
    }

    private fun commit() {
        onCurveChanged?.invoke(pointsFlat())
        performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
    }

    override fun onDraw(canvas: Canvas) {
        cardRect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(cardRect, corner, corner, fillPaint)
        canvas.drawRoundRect(cardRect, corner, corner, borderPaint)

        // 4x4 reference grid + identity diagonal.
        val r = plotRect()
        for (i in 1..3) {
            val gx = r.left + r.width() * i / 4f
            val gy = r.top + r.height() * i / 4f
            canvas.drawLine(gx, r.top, gx, r.bottom, gridPaint)
            canvas.drawLine(r.left, gy, r.right, gy, gridPaint)
        }
        canvas.drawLine(r.left, r.bottom, r.right, r.top, refPaint)

        // Spline sampled from the same monotone evaluator the ramp bake uses.
        val curve = curvePath
        curve.rewind()
        val flat = pointsFlat()
        val steps = 96
        for (s in 0..steps) {
            val x = s / steps.toFloat()
            val y = ToneCurveMath.evaluate(flat, x)
            val p = toScreen(x, y)
            if (s == 0) curve.moveTo(p[0], p[1]) else curve.lineTo(p[0], p[1])
        }
        canvas.drawPath(curve, curvePaint)

        // Control points (selected one amber).
        for (i in plot.indices) {
            val p = toScreen(plot[i].first, plot[i].second)
            canvas.drawCircle(p[0], p[1], pointRadius, if (i == dragIndex) pointSelected else pointFill)
            canvas.drawCircle(p[0], p[1], pointRadius, pointStroke)
        }
    }

    private companion object {
        const val DOUBLE_TAP_MS = 300L
        const val MAX_POINTS = 12
        const val MIN_SPACING = 0.012f
    }
}
