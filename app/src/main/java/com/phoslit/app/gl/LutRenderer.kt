package com.phoslit.app.gl

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.SystemClock
import android.util.Log
import com.phoslit.app.core.CubeLut
import com.phoslit.app.core.LookParams
import com.phoslit.app.lut.CubeLutParser
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.max

class LutRenderer(
    private val onRequestRender: () -> Unit,
    private val onSurfaceTextureCreated: (SurfaceTexture) -> Unit
) : GLSurfaceView.Renderer {

    private val frameAvailable = AtomicBoolean(false)
    private val lutDirty = AtomicBoolean(true)
    private val activeLook = AtomicReference(LookParams())
    private val activeLut = AtomicReference<CubeLut>(CubeLutParser.createIdentity(17))

    private var surfaceTexture: SurfaceTexture? = null
    private val stMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }

    private var viewWidth = 1
    private var viewHeight = 1
    private var fboWidth = 1
    private var fboHeight = 1

    private var vaoId = 0
    private var vboId = 0
    private var cameraTexId = 0
    private var lutTexId = 0
    private var currentLutSize = 17f

    private var fboA = 0
    private var texA = 0
    private var fboB = 0
    private var texB = 0

    // Shader programs
    private var thresholdProgram = 0
    private var blurProgram = 0
    private var compositeProgram = 0

    // Cached uniform locations: Pass 1 (threshold)
    private var thresholdTexMatrixLoc = -1
    private var thresholdCameraTexLoc = -1

    // Cached uniform locations: Pass 2 & 3 (blur)
    private var blurInputTexLoc = -1
    private var blurTexelStepLoc = -1

    // Cached uniform locations: Pass 4 (composite)
    private var compositeTexMatrixLoc = -1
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
    private var compositeTexelSizeLoc = -1
    private var compositeSoftnessLoc = -1
    private var compositeRolloffLoc = -1
    private var compositeColorGrainLoc = -1
    private var compositeLightLeakLoc = -1
    private var compositeBlackFloorLoc = -1

    // Sensor preview buffer dimensions (for uTexelSize in the micro-softness tap).
    @Volatile
    private var sourceWidth = 0

    @Volatile
    private var sourceHeight = 0

    fun setSourceSize(width: Int, height: Int) {
        sourceWidth = width
        sourceHeight = height
    }

    private var startTimeMs = SystemClock.uptimeMillis()

    fun setLook(params: LookParams) {
        activeLook.set(params)
    }

    fun setLut(lut: CubeLut) {
        activeLut.set(lut)
        lutDirty.set(true)
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        startTimeMs = SystemClock.uptimeMillis()
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE)

        // Context loss / re-entry safety: drop any previous GL objects before rebuilding,
        // otherwise recreating programs, the quad buffers, and textures would leak them.
        releaseGlObjects()

        setupQuadVao()
        setupPrograms()
        setupCameraTexture()
        setupLutTexture()

        lutDirty.set(true)

        surfaceTexture?.release()
        val st = SurfaceTexture(cameraTexId)
        st.setOnFrameAvailableListener {
            frameAvailable.set(true)
            onRequestRender()
        }
        surfaceTexture = st
        onSurfaceTextureCreated(st)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = max(1, width)
        viewHeight = max(1, height)
        fboWidth = max(1, viewWidth / 4)
        fboHeight = max(1, viewHeight / 4)
        recreateQuarterResFbos(fboWidth, fboHeight)
    }

    override fun onDrawFrame(gl: GL10?) {
        if (frameAvailable.getAndSet(false)) {
            surfaceTexture?.let { st ->
                runCatching {
                    st.updateTexImage()
                    st.getTransformMatrix(stMatrix)
                }
            }
        }

        if (lutDirty.getAndSet(false)) {
            uploadLutTexture(activeLut.get())
        }

        val look = activeLook.get()
        // One shared 1/4-res ping-pong blur serves both halation (red-orange) and bloom
        // (neutral diffusion): zero extra FBOs, zero extra passes, skipped when both are off.
        val runGlowPasses = (look.halation > 0.001f || look.bloom > 0.001f) && fboA != 0 && fboB != 0

        GLES30.glBindVertexArray(vaoId)

        if (runGlowPasses) {
            // Pass 1: 1/4-res highlight threshold -> fboA
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboA)
            GLES30.glViewport(0, 0, fboWidth, fboHeight)
            GLES30.glUseProgram(thresholdProgram)
            GLES30.glUniformMatrix4fv(thresholdTexMatrixLoc, 1, false, stMatrix, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
            GLES30.glUniform1i(thresholdCameraTexLoc, 0)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

            // Pass 2: Horizontal 9-tap separable Gaussian blur (5 linear taps) texA -> fboB
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboB)
            GLES30.glUseProgram(blurProgram)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texA)
            GLES30.glUniform1i(blurInputTexLoc, 0)
            GLES30.glUniform2f(blurTexelStepLoc, 1.0f / fboWidth.toFloat(), 0.0f)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

            // Pass 3: Vertical 9-tap separable Gaussian blur (5 linear taps) texB -> fboA
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboA)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texB)
            GLES30.glUniform1i(blurInputTexLoc, 0)
            GLES30.glUniform2f(blurTexelStepLoc, 0.0f, 1.0f / fboHeight.toFloat())
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        }

        // Pass 4: Full-res composite (halation -> 3D LUT -> grain -> radial vignette)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, viewWidth, viewHeight)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        GLES30.glUseProgram(compositeProgram)
        GLES30.glUniformMatrix4fv(compositeTexMatrixLoc, 1, false, stMatrix, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
        GLES30.glUniform1i(compositeCameraTexLoc, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texA)
        GLES30.glUniform1i(compositeHalationTexLoc, 1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glUniform1i(compositeLutTexLoc, 2)

        val elapsedSec = ((SystemClock.uptimeMillis() - startTimeMs) % 60_000L) / 1000.0f
        GLES30.glUniform1f(compositeLutSizeLoc, currentLutSize)
        GLES30.glUniform1f(compositeIntensityLoc, look.intensity.coerceIn(0f, 1f))
        GLES30.glUniform1f(compositeGrainLoc, look.grain.coerceIn(0f, 0.4f))
        GLES30.glUniform1f(compositeHalationLoc, look.halation.coerceIn(0f, 1f))
        GLES30.glUniform1f(compositeVignetteLoc, look.vignette.coerceIn(0f, 1f))
        GLES30.glUniform1f(compositeTimeLoc, elapsedSec)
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
        // uTexelSize: sensor buffer texel if known, else fall back to viewport scale.
        val texelW = if (sourceWidth > 0) 1f / sourceWidth else 1f / viewWidth
        val texelH = if (sourceHeight > 0) 1f / sourceHeight else 1f / viewHeight
        GLES30.glUniform2f(compositeTexelSizeLoc, texelW, texelH)
        GLES30.glUniform1f(compositeSoftnessLoc, look.lensSoftness.coerceIn(0f, 1f))
        GLES30.glUniform1f(compositeRolloffLoc, look.highlightRolloff.coerceIn(0f, 1f))
        GLES30.glUniform1f(compositeColorGrainLoc, look.colorGrain.coerceIn(0f, 1f))
        GLES30.glUniform1f(compositeLightLeakLoc, look.lightLeak.coerceIn(0f, 1f))
        GLES30.glUniform1f(compositeBlackFloorLoc, look.blackFloor.coerceIn(0f, 1f))

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
    }

    fun release() {
        surfaceTexture?.setOnFrameAvailableListener(null)
        runCatching { surfaceTexture?.release() }
        surfaceTexture = null
    }

    private fun setupQuadVao() {
        val quadVertices = floatArrayOf(
            // x, y, u, v
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f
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
        GLES30.glBufferData(
            GLES30.GL_ARRAY_BUFFER,
            quadVertices.size * 4,
            buffer,
            GLES30.GL_STATIC_DRAW
        )

        val stride = 4 * 4
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, stride, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, stride, 2 * 4)

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glBindVertexArray(0)
    }

    private fun setupPrograms() {
        thresholdProgram = linkProgram(CAMERA_VERTEX_SHADER, THRESHOLD_FRAGMENT_SHADER)
        thresholdTexMatrixLoc = GLES30.glGetUniformLocation(thresholdProgram, "uTexMatrix")
        thresholdCameraTexLoc = GLES30.glGetUniformLocation(thresholdProgram, "uCameraTex")

        blurProgram = linkProgram(BLUR_VERTEX_SHADER, BLUR_FRAGMENT_SHADER)
        blurInputTexLoc = GLES30.glGetUniformLocation(blurProgram, "uInputTex")
        blurTexelStepLoc = GLES30.glGetUniformLocation(blurProgram, "uTexelStep")

        compositeProgram = linkProgram(CAMERA_VERTEX_SHADER, COMPOSITE_FRAGMENT_SHADER)
        compositeTexMatrixLoc = GLES30.glGetUniformLocation(compositeProgram, "uTexMatrix")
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
        compositeTexelSizeLoc = GLES30.glGetUniformLocation(compositeProgram, "uTexelSize")
        compositeSoftnessLoc = GLES30.glGetUniformLocation(compositeProgram, "uLensSoftness")
        compositeRolloffLoc = GLES30.glGetUniformLocation(compositeProgram, "uHighlightRolloff")
        compositeColorGrainLoc = GLES30.glGetUniformLocation(compositeProgram, "uColorGrain")
        compositeLightLeakLoc = GLES30.glGetUniformLocation(compositeProgram, "uLightLeak")
        compositeBlackFloorLoc = GLES30.glGetUniformLocation(compositeProgram, "uBlackFloor")
    }

    private fun setupCameraTexture() {
        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        cameraTexId = textures[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_MIN_FILTER,
            GLES30.GL_LINEAR
        )
        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_MAG_FILTER,
            GLES30.GL_LINEAR
        )
        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_WRAP_S,
            GLES30.GL_CLAMP_TO_EDGE
        )
        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_WRAP_T,
            GLES30.GL_CLAMP_TO_EDGE
        )
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    private fun setupLutTexture() {
        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        lutTexId = textures[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, 0)
    }

    private fun uploadLutTexture(lut: CubeLut) {
        if (lutTexId == 0) return
        val buffer = lut.data.duplicate()
        buffer.position(0)
        currentLutSize = lut.size.toFloat()

        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D,
            0,
            GLES30.GL_RGB16F,
            lut.size,
            lut.size,
            lut.size,
            0,
            GLES30.GL_RGB,
            GLES30.GL_FLOAT,
            buffer
        )
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, 0)
    }

    private fun recreateQuarterResFbos(width: Int, height: Int) {
        deleteQuarterResFbos()
        val pairA = createFboWithTexture(width, height)
        fboA = pairA.first
        texA = pairA.second

        val pairB = createFboWithTexture(width, height)
        fboB = pairB.first
        texB = pairB.second
    }

    private fun createFboWithTexture(width: Int, height: Int): Pair<Int, Int> {
        val fbos = IntArray(1)
        val texs = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        GLES30.glGenTextures(1, texs, 0)

        val fbo = fbos[0]
        val tex = texs[0]

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D,
            0,
            GLES30.GL_RGBA8,
            width,
            height,
            0,
            GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_BYTE,
            null
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER,
            GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D,
            tex,
            0
        )

        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            Log.e(TAG, "Incomplete FBO status=$status")
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return fbo to tex
    }

    private fun deleteQuarterResFbos() {
        val fbos = intArrayOf(fboA, fboB).filter { it != 0 }.toIntArray()
        if (fbos.isNotEmpty()) GLES30.glDeleteFramebuffers(fbos.size, fbos, 0)
        val texs = intArrayOf(texA, texB).filter { it != 0 }.toIntArray()
        if (texs.isNotEmpty()) GLES30.glDeleteTextures(texs.size, texs, 0)
        fboA = 0
        texA = 0
        fboB = 0
        texB = 0
    }

    /** Deletes every GL object this renderer owns (safe to call when nothing is created yet). */
    private fun releaseGlObjects() {
        if (thresholdProgram != 0) {
            GLES30.glDeleteProgram(thresholdProgram)
            thresholdProgram = 0
        }
        if (blurProgram != 0) {
            GLES30.glDeleteProgram(blurProgram)
            blurProgram = 0
        }
        if (compositeProgram != 0) {
            GLES30.glDeleteProgram(compositeProgram)
            compositeProgram = 0
        }
        if (vaoId != 0) {
            GLES30.glDeleteVertexArrays(1, intArrayOf(vaoId), 0)
            vaoId = 0
        }
        if (vboId != 0) {
            GLES30.glDeleteBuffers(1, intArrayOf(vboId), 0)
            vboId = 0
        }
        if (cameraTexId != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(cameraTexId), 0)
            cameraTexId = 0
        }
        if (lutTexId != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(lutTexId), 0)
            lutTexId = 0
        }
        deleteQuarterResFbos()
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val info = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            throw IllegalStateException("Shader compile failed: $info")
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
            throw IllegalStateException("Program link failed: $info")
        }
        return program
    }

    companion object {
        private const val TAG = "LutRenderer"

        // The OffscreenFilmBaker compiles the *_BAKER_SHADER variants below: same
        // GLSL math block, plain sampler2D camera texture instead of the external
        // OES one. Shared builder functions guarantee the live viewfinder and the
        // baked film .jpg stay pixel-mathematically 1:1 with zero text replacement.
        private const val EXT_EXTERNAL = "#extension GL_OES_EGL_image_external_essl3 : require"
        private const val SAMPLER_EXTERNAL = "uniform samplerExternalOES uCameraTex;"
        private const val SAMPLER_2D = "uniform sampler2D uCameraTex;"

        internal const val CAMERA_VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec2 aPosition;
layout(location = 1) in vec2 aTexCoord;

uniform mat4 uTexMatrix;

out highp vec2 vCameraUv;
out highp vec2 vScreenUv;

void main() {
    gl_Position = vec4(aPosition, 0.0, 1.0);
    vScreenUv = aTexCoord;
    vCameraUv = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
}
"""

        internal const val BLUR_VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec2 aPosition;
layout(location = 1) in vec2 aTexCoord;

out highp vec2 vScreenUv;

void main() {
    gl_Position = vec4(aPosition, 0.0, 1.0);
    vScreenUv = aTexCoord;
}
"""

        private fun thresholdFragment(extension: String, cameraSampler: String): String =
            """#version 300 es
$extension
precision mediump float;

in highp vec2 vCameraUv;
$cameraSampler

out vec4 fragColor;

void main() {
    // Neutral highlight energy (no tint baked in): Pass 4 tints this buffer
    // red-orange for halation or leaves it neutral-white for bloom.
    vec3 rgb = texture(uCameraTex, vCameraUv).rgb;
    float luma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
    vec3 glow = smoothstep(0.72, 1.0, luma) * rgb;
    fragColor = vec4(glow, 1.0);
}
"""

        internal val THRESHOLD_FRAGMENT_SHADER = thresholdFragment(EXT_EXTERNAL, SAMPLER_EXTERNAL)
        internal val THRESHOLD_FRAGMENT_BAKER_SHADER = thresholdFragment("", SAMPLER_2D)

        internal const val BLUR_FRAGMENT_SHADER = """#version 300 es
precision mediump float;

in highp vec2 vScreenUv;
uniform sampler2D uInputTex;
uniform highp vec2 uTexelStep;

out vec4 fragColor;

void main() {
    vec3 sum = texture(uInputTex, vScreenUv).rgb * 0.2270270270;
    sum += texture(uInputTex, vScreenUv + uTexelStep * 1.3846153846).rgb * 0.3162162162;
    sum += texture(uInputTex, vScreenUv - uTexelStep * 1.3846153846).rgb * 0.3162162162;
    sum += texture(uInputTex, vScreenUv + uTexelStep * 3.2307692308).rgb * 0.0702702703;
    sum += texture(uInputTex, vScreenUv - uTexelStep * 3.2307692308).rgb * 0.0702702703;
    fragColor = vec4(sum, 1.0);
}
"""

        private fun compositeFragment(extension: String, cameraSampler: String): String =
            """#version 300 es
$extension
precision mediump float;

in highp vec2 vCameraUv;
in highp vec2 vScreenUv;

$cameraSampler
uniform sampler2D uHalationTex;
uniform highp sampler3D uLutTex;
uniform highp float uLutSize;

uniform float uIntensity;
uniform float uGrain;
uniform float uHalation;
uniform float uVignette;
uniform highp float uTime;

// RAW tone controls (Lightroom-style Basic panel) applied BEFORE halation + LUT,
// so they never fight the LUT's baked contrast curve.
uniform float uExposureEv;
uniform float uBrightness;
uniform float uContrast;
uniform float uHighlights;
uniform float uShadows;
uniform float uWarmth;

// Optional optical film-emulation layer. All-neutral (0 / 1) = pure .cube path:
// every optical branch below is skipped at runtime.
uniform float uBloom;
uniform float uChromaAberration;
uniform float uGrainSize;
uniform float uFade;

// Vintage optical/photochemical physics layer (all 0 = untouched .cube path).
uniform highp vec2 uTexelSize;
uniform float uLensSoftness;
uniform float uHighlightRolloff;
uniform float uColorGrain;
uniform float uLightLeak;
uniform float uBlackFloor;

out vec4 fragColor;

highp float hash12(highp vec2 p) {
    highp vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

void main() {
    // --- 1) Lens input: edge-weighted radial chromatic aberration (R/B split, sharp center).
    vec3 baseColor;
    if (uChromaAberration > 0.001) {
        vec2 d = vScreenUv - 0.5;
        vec2 caOff = d * dot(d, d) * uChromaAberration * 0.018;
        baseColor.r = texture(uCameraTex, vCameraUv + caOff).r;
        baseColor.g = texture(uCameraTex, vCameraUv).g;
        baseColor.b = texture(uCameraTex, vCameraUv - caOff).b;
    } else {
        baseColor = texture(uCameraTex, vCameraUv).rgb;
    }

    // --- 1b) Vintage glass micro-softness: 4-tap sub-texel radial blend that melts
    //         modern sensor micro-sharpening (uncoated 1980s glass feel) BEFORE tone.
    if (uLensSoftness > 0.001) {
        highp vec2 soft = uTexelSize * 0.75;
        vec3 softSum = texture(uCameraTex, vCameraUv + vec2(soft.x, 0.0)).rgb
            + texture(uCameraTex, vCameraUv - vec2(soft.x, 0.0)).rgb
            + texture(uCameraTex, vCameraUv + vec2(0.0, soft.y)).rgb
            + texture(uCameraTex, vCameraUv - vec2(0.0, soft.y)).rgb;
        baseColor = mix(baseColor, softSum * 0.25, uLensSoftness * 0.85);
    }

    // --- 2) Basic tone: Exposure -> Brightness -> Warmth -> Contrast -> Highlights/Shadows
    baseColor *= exp2(uExposureEv);
    baseColor += uBrightness;
    baseColor.r *= (1.0 + uWarmth * 0.15);
    baseColor.b *= (1.0 - uWarmth * 0.15);
    baseColor = (baseColor - 0.5) * uContrast + 0.5;
    float toneLuma = dot(clamp(baseColor, 0.0, 1.0), vec3(0.2126, 0.7152, 0.0722));
    float hiMask = smoothstep(0.5, 1.0, toneLuma);
    float shMask = 1.0 - smoothstep(0.0, 0.5, toneLuma);
    baseColor += baseColor * (uHighlights * 0.35 * hiMask + uShadows * 0.45 * shMask);
    baseColor = clamp(baseColor, 0.0, 1.0);

    // --- 3) Optical glow from the shared 1/4-res blurred highlight buffer:
    //        halation = red-orange scatter, bloom = neutral Pro-Mist diffusion.
    if (uHalation > 0.001 || uBloom > 0.001) {
        vec3 glow = texture(uHalationTex, vScreenUv).rgb;
        baseColor += glow * vec3(1.0, 0.24, 0.04) * (uHalation * 1.15);
        baseColor += glow * (uBloom * 0.45);
        baseColor = clamp(baseColor, 0.0, 1.0);
    }

    // --- 3b) Filmic highlight shoulder: concave rational compression of the upper
    //         luma band (>0.65) AFTER glow, BEFORE the LUT, so lamps and white
    //         surfaces roll off into creamy textured film highlights instead of
    //         clipping into flat digital white blocks. Endpoint-preserving: pure
    //         white still prints white, the SLOPE around it is what softens.
    //         Tinted faintly warm: print emulsion whites are never neutral.
    if (uHighlightRolloff > 0.001) {
        float shoulderLuma = dot(baseColor, vec3(0.2126, 0.7152, 0.0722));
        if (shoulderLuma > 0.65) {
            float t = (shoulderLuma - 0.65) / 0.35;
            float a = uHighlightRolloff * 1.9;
            float cT = t / (1.0 + a * t);
            float c1 = 1.0 / (1.0 + a);
            float hRaw = cT / c1;
            float h = t + (hRaw - t) * smoothstep(0.0, 0.40, t);
            float targetLuma = 0.65 + 0.35 * h;
            baseColor *= targetLuma / max(shoulderLuma, 1e-4);
            baseColor += vec3(0.014, 0.006, 0.0) * h * uHighlightRolloff;
            baseColor = clamp(baseColor, 0.0, 1.0);
        }
    }

    // --- 4) Color science: 3D LUT lookup mixed by intensity.
    highp float scale = (uLutSize - 1.0) / uLutSize;
    highp float offset = 0.5 / uLutSize;
    highp vec3 lutCoord = clamp(baseColor, 0.0, 1.0) * scale + offset;
    vec3 graded = texture(uLutTex, lutCoord).rgb;
    vec3 color = mix(baseColor, graded, uIntensity);

    // --- 5) Emulsion finish: luminance-weighted organic grain (midtone bell curve,
    //        cell size driven by grainSize) -> RGB dye-cloud speckle -> light leak
    //        -> matte fade -> vignette.
    if (uGrain > 0.001) {
        highp vec2 grainCell = floor(vScreenUv * (900.0 / uGrainSize));
        highp float n = hash12(grainCell + fract(uTime) * 257.0) - 0.5;
        float grainLuma = dot(clamp(color, 0.0, 1.0), vec3(0.2126, 0.7152, 0.0722));
        float grainWeight = 0.25 + 3.0 * grainLuma * (1.0 - grainLuma);
        color += vec3(n * uGrain * grainWeight * 0.42);
    }

    // --- 5b) RGB dye-cloud grain: per-channel silver-halide speckle (C-41 blue
    //         layer coarsest, green finest), clustered in midtones + shadows like
    //         a scanned color negative instead of uniform monochrome static.
    if (uColorGrain > 0.001) {
        highp vec2 dyeCell = floor(vScreenUv * (820.0 / uGrainSize));
        highp float dyeSeed = fract(uTime) * 257.0;
        highp float nr = hash12(dyeCell + dyeSeed + vec2(0.0, 0.0)) - 0.5;
        highp float ng = hash12(dyeCell + dyeSeed + vec2(31.7, 11.3)) - 0.5;
        highp float nb = hash12(dyeCell + dyeSeed + vec2(57.1, 91.7)) - 0.5;
        float dyeLuma = dot(clamp(color, 0.0, 1.0), vec3(0.2126, 0.7152, 0.0722));
        float dyeWeight = 0.30 + 2.0 * dyeLuma * (1.0 - dyeLuma) + 0.55 * (1.0 - dyeLuma);
        color += vec3(nr, ng * 0.55, nb * (1.25 + (1.0 - dyeLuma) * 0.5))
            * uColorGrain * dyeWeight * 0.30;
    }

    // --- 5c) Analog edge light leak: asymmetric amber-crimson wash drifting along
    //         the frame border, slowly breathing in the viewfinder, seeded per-shot
    //         by the baker's uTime so every print leaks from a different corner.
    if (uLightLeak > 0.001) {
        highp float leakPhase = fract(uTime * 0.021);
        vec2 anchor = vec2(
            0.5 + 0.62 * sin(leakPhase * 6.28318),
            0.5 + 0.62 * cos(leakPhase * 4.71)
        );
        vec2 leakD = (vScreenUv - anchor) * vec2(1.12, 1.0);
        float leakMask = pow(max(1.0 - length(leakD) / 0.95, 0.0), 2.3);
        float breath = max(0.72 + 0.28 * sin(uTime * 0.55), 0.0);
        color += vec3(0.34, 0.12, 0.03) * leakMask * uLightLeak * 0.85 * breath;
    }

    // --- 5d) Print black floor: toe-only lift below ~0.30 luma with a faint warm
    //         fog. Photobook/matte prints never hit clinical #000 but keep their
    //         mid-dark contrast, unlike a global fade lift that greys everything.
    if (uBlackFloor > 0.001) {
        float floorLuma = dot(clamp(color, 0.0, 1.0), vec3(0.2126, 0.7152, 0.0722));
        float toe = 1.0 - smoothstep(0.0, 0.30, floorLuma);
        color += vec3(1.0, 0.985, 0.965) * (uBlackFloor * 0.13 * toe * toe);
    }

    if (uFade > 0.001) {
        color = color * (1.0 - uFade * 0.14) + (uFade * 0.10);
    }

    if (uVignette > 0.001) {
        vec2 centered = vScreenUv - 0.5;
        float distSq = dot(centered, centered);
        float vig = clamp(1.0 - distSq * uVignette * 2.4, 0.0, 1.0);
        color *= vig;
    }

    fragColor = vec4(clamp(color, 0.0, 1.0), 1.0);
}
"""

        internal val COMPOSITE_FRAGMENT_SHADER = compositeFragment(EXT_EXTERNAL, SAMPLER_EXTERNAL)
        internal val COMPOSITE_FRAGMENT_BAKER_SHADER = compositeFragment("", SAMPLER_2D)
    }
}
