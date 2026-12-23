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
}
