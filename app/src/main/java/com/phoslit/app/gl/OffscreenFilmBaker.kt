package com.phoslit.app.gl

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLUtils
import android.util.Log
import com.phoslit.app.core.CubeLut
import com.phoslit.app.core.LookParams
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGL10

/**
 * Headless OpenGL ES 3.0 film baker with its own EGL14 pbuffer context.
 *
 * Runs exclusively on the camera controller's single-threaded ioExecutor so the
 * GLSurfaceView render thread (live viewfinder) is never touched: a 12MP bake
 * (~100-200 ms on Adreno 750) never drops a preview frame.
 *
 * It compiles the EXACT same GLSL math as LutRenderer (same source strings,
 * only the samplerExternalOES camera texture swapped for a plain sampler2D),
 * so the baked film .jpg matches the viewfinder 1:1: chromatic aberration ->
 * tone -> shared 1/4-res glow (halation + bloom) -> 3D LUT -> organic grain ->
 * matte fade -> vignette.
 *
 * Blur FBOs are sized by a fixed reference short edge (not a quarter of the
 * photo), so glow spread stays percentage-identical to the live preview at any
 * capture megapixel count, while the normalized vScreenUv grain math is
 * resolution-independent by construction.
 */
class OffscreenFilmBaker {

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglPbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var eglConfig: EGLConfig? = null
    private var initialized = false

    private var maxTextureSize = DEFAULT_MAX_DIMENSION

    // Persistent GL state (created once per EGL context, reused across captures).
    private var vaoId = 0
    private var vboId = 0
    private var thresholdProgram = 0
    private var blurProgram = 0
    private var compositeProgram = 0

    private var thresholdCameraTexLoc = -1
    private var thresholdTexMatrixLoc = -1
    private var compositeTexMatrixLoc = -1
    private var blurInputTexLoc = -1
    private var blurTexelStepLoc = -1
    private var compositeCameraTexLoc = -1
    private var compositeHalationTexLoc = -1
    private var compositeLutTexLoc = -1
    private var compositeLutSizeLoc = -1
    private var compositeIntensityLoc = -1
    private var compositeGrainLoc = -1
    private var compositeHalationLoc = -1
    private var compositeVignetteLoc = -1
    private var compositeTimeLoc = -1
    private var compositeExposureEvLoc = -1
    private var compositeBrightnessLoc = -1
    private var compositeContrastLoc = -1
    private var compositeHighlightsLoc = -1
    private var compositeShadowsLoc = -1
    private var compositeWarmthLoc = -1
    private var compositeBloomLoc = -1
    private var compositeChromaLoc = -1
    private var compositeGrainSizeLoc = -1
    private var compositeFadeLoc = -1

    /**
     * Bakes [jpegBytes] through the film pipeline and returns JPEG (quality 95)
     * bytes, or null on any failure (the RAW negative is always still saved).
     *
     * @param rotationDegrees clockwise rotation needed to make the sensor JPEG
     *   upright. Applied on the CPU BEFORE GPU upload so radial vignette,
     *   edge chromatic aberration, and grain all orient with the photo.
     * @param timeSeedSec deterministic grain seed derived from the capture timestamp.
     */
    @Synchronized
    fun bake(
        jpegBytes: ByteArray,
        look: LookParams,
        lut: CubeLut,
        rotationDegrees: Int,
        timeSeedSec: Float
    ): ByteArray? {
        return try {
            if (!ensureCurrent()) return null
            val source = decodeUpright(jpegBytes, rotationDegrees) ?: return null
            try {
                renderAndRead(source, look.clamped(), lut, timeSeedSec)
            } finally {
                source.recycle()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Offscreen film bake failed", e)
            null
        }
    }

    /** Deletes all GL objects and tears down the EGL context. Call on the same
     *  thread used for [bake] (ioExecutor) during app teardown. */
    @Synchronized
    fun release() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && initialized) {
            runCatching { deletePersistentGl() }
            EGL14.eglMakeCurrent(
                eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
            )
            if (eglPbuffer != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglPbuffer)
                eglPbuffer = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            EGL14.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglConfig = null
        initialized = false
    }

    // ---------------- EGL bootstrap ----------------

    private fun ensureCurrent(): Boolean {
        if (!initialized) {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) return false
            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) return false

            val attribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, numConfigs, 0) ||
                numConfigs[0] == 0
            ) {
                EGL14.eglTerminate(eglDisplay)
                eglDisplay = EGL14.EGL_NO_DISPLAY
                return false
            }
            eglConfig = configs[0]

            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL10.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (eglContext == EGL14.EGL_NO_CONTEXT) return false

            eglPbuffer = EGL14.eglCreatePbufferSurface(
                eglDisplay, eglConfig, intArrayOf(1, 1, EGL10.EGL_NONE), 0
            )
            if (eglPbuffer == EGL14.EGL_NO_SURFACE) return false

            if (!EGL14.eglMakeCurrent(eglDisplay, eglPbuffer, eglPbuffer, eglContext)) return false

            maxTextureSize = IntArray(1).also { GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, it, 0) }[0]
                .coerceAtMost(DEFAULT_MAX_DIMENSION)
                .let { if (it >= 1024) it else DEFAULT_MAX_DIMENSION }

            setupPersistentGl()
            initialized = true
            return true
        }
        // Same dedicated ioExecutor thread keeps the context current; re-bind defensively.
        return EGL14.eglGetCurrentContext() == eglContext ||
            EGL14.eglMakeCurrent(eglDisplay, eglPbuffer, eglPbuffer, eglContext)
    }

    private fun setupPersistentGl() {
        // Fullscreen quad with position + uv, identical layout to LutRenderer.
        val quadVertices = floatArrayOf(
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f
        )
        val buffer = ByteBuffer
            .allocateDirect(quadVertices.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(quadVertices)
                position(0)
            }
        val vaos = IntArray(1)
        val vbos = IntArray(1)
        GLES30.glGenVertexArrays(1, vaos, 0)
        GLES30.glGenBuffers(1, vbos, 0)
        vaoId = vaos[0]
        vboId = vbos[0]
        GLES30.glBindVertexArray(vaoId)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboId)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, quadVertices.size * 4, buffer, GLES30.GL_STATIC_DRAW)
        val stride = 4 * 4
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, stride, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, stride, 2 * 4)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glBindVertexArray(0)

        thresholdProgram = linkProgram(LutRenderer.CAMERA_VERTEX_SHADER, externalToSampler2D(LutRenderer.THRESHOLD_FRAGMENT_SHADER))
        blurProgram = linkProgram(LutRenderer.BLUR_VERTEX_SHADER, LutRenderer.BLUR_FRAGMENT_SHADER)
        compositeProgram = linkProgram(LutRenderer.CAMERA_VERTEX_SHADER, externalToSampler2D(LutRenderer.COMPOSITE_FRAGMENT_SHADER))

        thresholdCameraTexLoc = GLES30.glGetUniformLocation(thresholdProgram, "uCameraTex")
        // uTexMatrix is fed the identity on this path; the matrix uniform is required by the shared vertex shader.
        thresholdTexMatrixLoc = GLES30.glGetUniformLocation(thresholdProgram, "uTexMatrix")
        compositeTexMatrixLoc = GLES30.glGetUniformLocation(compositeProgram, "uTexMatrix")
        blurInputTexLoc = GLES30.glGetUniformLocation(blurProgram, "uInputTex")
        blurTexelStepLoc = GLES30.glGetUniformLocation(blurProgram, "uTexelStep")
        compositeCameraTexLoc = GLES30.glGetUniformLocation(compositeProgram, "uCameraTex")
        compositeHalationTexLoc = GLES30.glGetUniformLocation(compositeProgram, "uHalationTex")
        compositeLutTexLoc = GLES30.glGetUniformLocation(compositeProgram, "uLutTex")
        compositeLutSizeLoc = GLES30.glGetUniformLocation(compositeProgram, "uLutSize")
        compositeIntensityLoc = GLES30.glGetUniformLocation(compositeProgram, "uIntensity")
        compositeGrainLoc = GLES30.glGetUniformLocation(compositeProgram, "uGrain")
        compositeHalationLoc = GLES30.glGetUniformLocation(compositeProgram, "uHalation")
        compositeVignetteLoc = GLES30.glGetUniformLocation(compositeProgram, "uVignette")
        compositeTimeLoc = GLES30.glGetUniformLocation(compositeProgram, "uTime")
        compositeExposureEvLoc = GLES30.glGetUniformLocation(compositeProgram, "uExposureEv")
        compositeBrightnessLoc = GLES30.glGetUniformLocation(compositeProgram, "uBrightness")
        compositeContrastLoc = GLES30.glGetUniformLocation(compositeProgram, "uContrast")
        compositeHighlightsLoc = GLES30.glGetUniformLocation(compositeProgram, "uHighlights")
        compositeShadowsLoc = GLES30.glGetUniformLocation(compositeProgram, "uShadows")
        compositeWarmthLoc = GLES30.glGetUniformLocation(compositeProgram, "uWarmth")
        compositeBloomLoc = GLES30.glGetUniformLocation(compositeProgram, "uBloom")
        compositeChromaLoc = GLES30.glGetUniformLocation(compositeProgram, "uChromaAberration")
        compositeGrainSizeLoc = GLES30.glGetUniformLocation(compositeProgram, "uGrainSize")
        compositeFadeLoc = GLES30.glGetUniformLocation(compositeProgram, "uFade")

        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
    }

    private fun deletePersistentGl() {
        // Delete each program explicitly (glDeleteProgram takes single ids).
        if (thresholdProgram != 0) GLES30.glDeleteProgram(thresholdProgram)
        if (blurProgram != 0) GLES30.glDeleteProgram(blurProgram)
        if (compositeProgram != 0) GLES30.glDeleteProgram(compositeProgram)
        thresholdProgram = 0; blurProgram = 0; compositeProgram = 0
        if (vaoId != 0) GLES30.glDeleteVertexArrays(1, intArrayOf(vaoId), 0)
        if (vboId != 0) GLES30.glDeleteBuffers(1, intArrayOf(vboId), 0)
        vaoId = 0; vboId = 0
    }

    // ---------------- Bake pipeline ----------------

    private fun renderAndRead(source: Bitmap, look: LookParams, lut: CubeLut, timeSeedSec: Float): ByteArray? {
        val width = source.width
        val height = source.height
        if (width > maxTextureSize || height > maxTextureSize) return null

        val srcTex = createBitmapTexture(source)
        val lutTex = createLutTexture(lut)

        // Glow blur FBOs: fixed reference short edge keeps halation/bloom spread
        // percentage-identical to the viewfinder at any photo resolution.
        val shortEdge = minOf(width, height)
        val ref = GLOW_REFERENCE_SHORT_EDGE.coerceAtMost(shortEdge)
        val glowW: Int
        val glowH: Int
        if (width <= height) {
            glowW = ref
            glowH = maxOf(1, ref.toLong().let { it * height / width }.toInt())
        } else {
            glowH = ref
            glowW = maxOf(1, ref.toLong().let { it * width / height }.toInt())
        }
        val (glowFboA, glowTexA) = createFboTexture(glowW, glowH)
        val (glowFboB, glowTexB) = createFboTexture(glowW, glowH)
        val (outFbo, outTex) = createFboTexture(width, height)

        try {
            GLES30.glBindVertexArray(vaoId)
            val runGlow = look.halation > 0.001f || look.bloom > 0.001f

            if (runGlow) {
                // Pass 1: neutral highlight threshold (src -> glowA)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, glowFboA)
                GLES30.glViewport(0, 0, glowW, glowH)
                GLES30.glUseProgram(thresholdProgram)
                GLES30.glUniformMatrix4fv(thresholdTexMatrixLoc, 1, false, IDENTITY_MATRIX, 0)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
                GLES30.glUniform1i(thresholdCameraTexLoc, 0)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

                // Pass 2: horizontal Gaussian blur (A -> B)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, glowFboB)
                GLES30.glUseProgram(blurProgram)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, glowTexA)
                GLES30.glUniform1i(blurInputTexLoc, 0)
                GLES30.glUniform2f(blurTexelStepLoc, 1f / glowW, 0f)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

                // Pass 3: vertical Gaussian blur (B -> A)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, glowFboA)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, glowTexB)
                GLES30.glUniform1i(blurInputTexLoc, 0)
                GLES30.glUniform2f(blurTexelStepLoc, 0f, 1f / glowH)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            }

            // Pass 4: full-res composite into the output FBO.
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, outFbo)
            GLES30.glViewport(0, 0, width, height)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

            GLES30.glUseProgram(compositeProgram)
            GLES30.glUniformMatrix4fv(compositeTexMatrixLoc, 1, false, IDENTITY_MATRIX, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
            GLES30.glUniform1i(compositeCameraTexLoc, 0)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, glowTexA)
            GLES30.glUniform1i(compositeHalationTexLoc, 1)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
            GLES30.glUniform1i(compositeLutTexLoc, 2)

            // Same clamps as LutRenderer.onDrawFrame for exact parity.
            GLES30.glUniform1f(compositeLutSizeLoc, lut.size.toFloat())
            GLES30.glUniform1f(compositeIntensityLoc, look.intensity.coerceIn(0f, 1f))
            GLES30.glUniform1f(compositeGrainLoc, look.grain.coerceIn(0f, 0.4f))
            GLES30.glUniform1f(compositeHalationLoc, look.halation.coerceIn(0f, 1f))
            GLES30.glUniform1f(compositeVignetteLoc, look.vignette.coerceIn(0f, 1f))
            GLES30.glUniform1f(compositeTimeLoc, timeSeedSec)
            GLES30.glUniform1f(compositeExposureEvLoc, look.exposureEv.coerceIn(-2f, 2f))
            GLES30.glUniform1f(compositeBrightnessLoc, look.brightness.coerceIn(-0.5f, 0.5f))
            GLES30.glUniform1f(compositeContrastLoc, look.contrast.coerceIn(0.5f, 1.5f))
            GLES30.glUniform1f(compositeHighlightsLoc, look.highlights.coerceIn(-1f, 1f))
            GLES30.glUniform1f(compositeShadowsLoc, look.shadows.coerceIn(-1f, 1f))
            GLES30.glUniform1f(compositeWarmthLoc, look.warmth.coerceIn(-1f, 1f))
            GLES30.glUniform1f(compositeBloomLoc, look.bloom.coerceIn(0f, 1f))
            GLES30.glUniform1f(compositeChromaLoc, look.chromaAberration.coerceIn(0f, 1f))
            GLES30.glUniform1f(compositeGrainSizeLoc, look.grainSize.coerceIn(0.5f, 2.5f))
            GLES30.glUniform1f(compositeFadeLoc, look.fade.coerceIn(0f, 1f))

            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glBindVertexArray(0)

            // Read the composited frame back (top-down matches Bitmap row order:
            // FBO row 0 samples source texture v=0, i.e. the bitmap's first row).
            val pixels = ByteBuffer
                .allocateDirect(width * height * 4)
                .order(ByteOrder.nativeOrder())
            GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
            GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
            pixels.position(0)

            val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            output.copyPixelsFromBuffer(pixels)
            try {
                val out = ByteArrayOutputStream(width * height / 6)
                output.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                return out.toByteArray()
            } finally {
                output.recycle()
            }
        } finally {
            // Release every per-bake GL object immediately: no 12MP buildup.
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            intArrayOf(srcTex, lutTex, glowTexA, glowTexB, outTex)
                .filter { it != 0 }
                .forEach { GLES30.glDeleteTextures(1, intArrayOf(it), 0) }
            intArrayOf(glowFboA, glowFboB, outFbo)
                .filter { it != 0 }
                .forEach { GLES30.glDeleteFramebuffers(1, intArrayOf(it), 0) }
        }
    }

    // ---------------- GL helpers ----------------

    private fun createBitmapTexture(bitmap: Bitmap): Int {
        val tex = IntArray(1).also { GLES30.glGenTextures(1, it, 0) }[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return tex
    }

    private fun createLutTexture(lut: CubeLut): Int {
        val tex = IntArray(1).also { GLES30.glGenTextures(1, it, 0) }[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, tex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        val buffer = lut.data.duplicate()
        buffer.position(0)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGB16F,
            lut.size, lut.size, lut.size, 0,
            GLES30.GL_RGB, GLES30.GL_FLOAT, buffer
        )
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, 0)
        return tex
    }

    private fun createFboTexture(width: Int, height: Int): Pair<Int, Int> {
        val fbos = IntArray(1)
        val texs = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        GLES30.glGenTextures(1, texs, 0)
        val fbo = fbos[0]
        val tex = texs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
            width, height, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0
        )
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            Log.e(TAG, "Offscreen FBO incomplete status=$status (${width}x$height)")
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return fbo to tex
    }

    private fun externalToSampler2D(source: String): String = source
        .replace("#extension GL_OES_EGL_image_external_essl3 : require\n", "")
        .replace("uniform samplerExternalOES uCameraTex;", "uniform sampler2D uCameraTex;")

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val info = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            throw IllegalStateException("Baker shader compile failed: $info")
        }
        return shader
    }

    private fun linkProgram(vertexSource: String, fragmentSource: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertexSource)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSource)
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vs)
        GLES30.glAttachShader(program, fs)
        GLES30.glLinkProgram(program)
        val linked = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linked, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (linked[0] == 0) {
            val info = GLES30.glGetProgramInfoLog(program)
            GLES30.glDeleteProgram(program)
            throw IllegalStateException("Baker program link failed: $info")
        }
        return program
    }

    private fun decodeUpright(jpegBytes: ByteArray, rotationDegrees: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val cap = maxTextureSize - 64
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= cap || bounds.outHeight / (sample * 2) >= cap) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bitmap = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts) ?: return null

        val degrees = normalizeDegrees(rotationDegrees.takeIf { it != 0 } ?: exifDegrees(jpegBytes))
        if (degrees != 0) {
            val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated !== bitmap) bitmap.recycle()
            bitmap = rotated
        }
        return bitmap
    }

    /** EXIF Orientation fallback when the capture request rotation was not supplied. */
    private fun exifDegrees(jpegBytes: ByteArray): Int = runCatching {
        val exif = ExifInterface(ByteArrayInputStream(jpegBytes))
        when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
    }.getOrDefault(0)

    private fun normalizeDegrees(degrees: Int): Int = ((degrees % 360) + 360) % 360

    companion object {
        private const val TAG = "OffscreenFilmBaker"
        // Khronos EGL_OPENGL_ES3_BIT_KHR; android.opengl.EGL14 does not expose it.
        private const val EGL_OPENGL_ES3_BIT_KHR = 0x0040
        private const val JPEG_QUALITY = 95
        // Blur reference short edge: matches the live viewfinder's quarter-res
        // glow spread in frame-percentage terms (trap #2 from the design notes).
        private const val GLOW_REFERENCE_SHORT_EDGE = 360
        private const val DEFAULT_MAX_DIMENSION = 4096
        private val IDENTITY_MATRIX = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
    }
}
