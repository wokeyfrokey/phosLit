package com.phoslit.app.core

import android.util.Size
import android.view.Surface
import android.view.View

interface ViewfinderRenderer {
    val view: View
    fun setOnSurfaceReadyListener(listener: (configureSize: (Size) -> Surface) -> Unit)
    fun setLook(params: LookParams)
    fun setLut(lut: CubeLut)
    fun onResume()
    fun onPause()
    fun release()

    /** Before/After comparison: true renders the raw camera frame, grading skipped. */
    fun setBypassGrading(active: Boolean) {}

    /** DaVinci-style split wipe: left of x shows the raw frame. Negative disables. */
    fun setCompareSplit(x: Float) {}

    /** Aspect framing mask (viewfinder-only; exports crop instead of masking). */
    fun setAspectRatio(ratio: com.phoslit.app.core.AspectRatio) {}

    /** Live histogram tap-back sampling on/off (only meaningful while the editor is open). */
    fun setHistogramEnabled(enabled: Boolean) {}

    /** Receives RGBA8 pixels of a small graded frame on the main thread when enabled. */
    fun setHistogramFrameListener(listener: ((ByteArray, Int, Int) -> Unit)?) {}
}
