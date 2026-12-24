package com.phoslit.app.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.phoslit.app.R
import kotlin.math.sqrt

/**
 * RGB + luma histogram card fed by the viewfinder's ~10 fps readback frames
 * (LutRenderer.sampleHistogramFrame). Bins are computed from the already-graded
 * preview pixels, so it shows exactly what the film bake will contain.
 *
 * [submitFrame] may be called off the main thread; it computes bins and posts a
 * throttled invalidate. Zero third-party dependencies, design-token styling.
 */
class LiveHistogramView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val binsR = IntArray(BINS)
    private val binsG = IntArray(BINS)
    private val binsB = IntArray(BINS)
    private val binsL = IntArray(BINS)
    private var peak = 1

    @Volatile
    private var dirty = false

    private val density = resources.displayMetrics.density
    private val corner = 14f * density

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.phos_surface)
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.phos_card_border)
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val redPaint = areaPaint(Color.rgb(255, 80, 80))
    private val greenPaint = areaPaint(Color.rgb(80, 255, 110))
    private val bluePaint = areaPaint(Color.rgb(90, 140, 255))
    private val lumaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.phos_text_primary)
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
        alpha = 150
    }

    private fun areaPaint(color: Int): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.FILL
        alpha = 88
    }

    /**
     * RGBA8 pixel dump of a small graded frame. Cheap for 96x64; safe to call
     * from the main thread (delivered posted by LutRenderer).
     */
    fun submitFrame(pixels: ByteArray, width: Int, height: Int) {
        java.util.Arrays.fill(binsR, 0)
        java.util.Arrays.fill(binsG, 0)
        java.util.Arrays.fill(binsB, 0)
        java.util.Arrays.fill(binsL, 0)
        var i = 0
        while (i + 3 < pixels.size) {
            val r = pixels[i].toInt() and 0xFF
            val g = pixels[i + 1].toInt() and 0xFF
            val b = pixels[i + 2].toInt() and 0xFF
            binsR[r]++
            binsG[g]++
            binsB[b]++
            // Rec.709 luma, integer fast path.
            binsL[(r * 54 + g * 183 + b * 19 shr 8).coerceIn(0, 255)]++
            i += 4
        }
        var max = 1
        for (bin in binsR) if (bin > max) max = bin
        for (bin in binsG) if (bin > max) max = bin
        for (bin in binsB) if (bin > max) max = bin
        peak = max
        dirty = true
        postInvalidateOnAnimation()
    }

    private fun areaPath(out: Path, bins: IntArray, base: RectF, maxBins: Int, close: Boolean = true) {
        out.reset()
        if (close) out.moveTo(base.left, base.bottom) else out.moveTo(
            base.left,
            base.bottom - base.height() * (sqrt(bins[0].toFloat()) / sqrt(maxBins.toFloat())).coerceIn(0f, 1f)
        )
        val sqrtPeak = sqrt(maxBins.toFloat())
        for (bin in 0 until BINS) {
            val x = base.left + base.width() * bin / (BINS - 1).toFloat()
            val norm = sqrt(bins[bin].toFloat()) / sqrtPeak
            val y = base.bottom - base.height() * norm.coerceIn(0f, 1f)
            out.lineTo(x, y)
        }
        if (close) {
            out.lineTo(base.right, base.bottom)
            out.close()
        }
    }

    private val scratch = Path()
    private val cardRect = RectF()
    private val baseRect = RectF()

    override fun onDraw(canvas: Canvas) {
        cardRect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(cardRect, corner, corner, fillPaint)

        val pad = 8f * density
        val base = baseRect
        base.set(pad, pad, width - pad, height - pad)
        if (dirty) {
            areaPath(scratch, binsR, base, peak)
            canvas.drawPath(scratch, redPaint)
            areaPath(scratch, binsG, base, peak)
            canvas.drawPath(scratch, greenPaint)
            areaPath(scratch, binsB, base, peak)
            canvas.drawPath(scratch, bluePaint)
            areaPath(scratch, binsL, base, peak, close = false)
            canvas.drawPath(scratch, lumaPaint)
            dirty = false
        }
        canvas.drawRoundRect(cardRect, corner, corner, borderPaint)
    }

    fun clearData() {
        java.util.Arrays.fill(binsR, 0)
        java.util.Arrays.fill(binsG, 0)
        java.util.Arrays.fill(binsB, 0)
        java.util.Arrays.fill(binsL, 0)
        invalidate()
    }

    private companion object {
        const val BINS = 256
    }
}
