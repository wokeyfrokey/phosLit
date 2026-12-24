package com.phoslit.app.gl

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.Surface
import android.view.View
import com.phoslit.app.core.CubeLut
import com.phoslit.app.core.LookParams
import com.phoslit.app.core.ViewfinderRenderer

class GlesViewfinder(context: Context) : ViewfinderRenderer {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val surfaceLock = Any()

    private var surfaceTexture: SurfaceTexture? = null
    private var activeSurface: Surface? = null
    private var surfaceReadyListener: ((configureSize: (Size) -> Surface) -> Unit)? = null

    private val glView: GLSurfaceView = GLSurfaceView(context)
    private val renderer: LutRenderer

    override val view: View
        get() = glView

    init {
        renderer = LutRenderer(
            onRequestRender = { glView.requestRender() },
            onSurfaceTextureCreated = { st ->
                val listenerToNotify = synchronized(surfaceLock) {
                    surfaceTexture = st
                    surfaceReadyListener
                }
                if (listenerToNotify != null) {
                    mainHandler.post {
                        listenerToNotify.invoke(::configureSurfaceForSize)
                    }
                }
            }
        )

        glView.setEGLContextClientVersion(3)
        glView.preserveEGLContextOnPause = true
        glView.setRenderer(renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
    }

    override fun setOnSurfaceReadyListener(listener: (configureSize: (Size) -> Surface) -> Unit) {
        val alreadyReady = synchronized(surfaceLock) {
            surfaceReadyListener = listener
            surfaceTexture != null
        }
        if (alreadyReady) {
            mainHandler.post {
                listener.invoke(::configureSurfaceForSize)
            }
        }
    }

    private fun configureSurfaceForSize(size: Size): Surface {
        synchronized(surfaceLock) {
            val st = surfaceTexture
                ?: throw IllegalStateException("SurfaceTexture is not initialized")
            st.setDefaultBufferSize(size.width, size.height)
            renderer.setSourceSize(size.width, size.height)
            activeSurface?.release()
            val newSurface = Surface(st)
            activeSurface = newSurface
            return newSurface
        }
    }

    override fun setLook(params: LookParams) {
        renderer.setLook(params)
        glView.requestRender()
    }

    override fun setLut(lut: CubeLut) {
        renderer.setLut(lut)
        glView.requestRender()
    }

    override fun setBypassGrading(active: Boolean) {
        renderer.setBypassGrading(active)
        glView.requestRender()
    }

    override fun setCompareSplit(x: Float) {
        renderer.setCompareSplit(x)
        glView.requestRender()
    }

    override fun setAspectRatio(ratio: com.phoslit.app.core.AspectRatio) {
        renderer.setAspectRatio(ratio)
        glView.requestRender()
    }

    override fun setHistogramEnabled(enabled: Boolean) {
        renderer.histogramEnabled = enabled
        if (enabled) glView.requestRender()
    }

    override fun setHistogramFrameListener(listener: ((ByteArray, Int, Int) -> Unit)?) {
        renderer.onHistogramFrame = listener
    }

    override fun onResume() {
        glView.onResume()
        glView.requestRender()
    }

    override fun onPause() {
        glView.onPause()
    }

    override fun release() {
        synchronized(surfaceLock) {
            surfaceReadyListener = null
            activeSurface?.release()
            activeSurface = null
            surfaceTexture = null
        }
        renderer.release()
    }
}
