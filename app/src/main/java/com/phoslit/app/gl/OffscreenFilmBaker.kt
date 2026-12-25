package com.phoslit.app.gl

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLUtils
import android.util.Log
import com.phoslit.app.core.AspectRatio
import com.phoslit.app.core.CubeLut
import com.phoslit.app.core.LookParams
import com.phoslit.app.core.ToneCurveMath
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
 * It compiles the SHARED BAKER GLSL variants from LutRenderer (single math block,
 * plain sampler2D camera texture instead of the external OES one), so the baked
 * film .jpg is 1:1 with the live viewfinder: chromatic aberration -> lens
 * softness -> tone -> shared glow (halation + bloom) -> filmic highlight
 * shoulder -> 3D LUT -> organic grain -> RGB dye grain -> light leak -> fade ->
 * vignette.
 *
 * Orientation is handled ENTIRELY on the GPU: the capture rotation is baked into
 * uTexMatrix and the output FBO dimensions are swapped for 90/270, so vignette,
 * chromatic aberration, grain, and the light leak all live in upright output
 * space with zero CPU bitmap copies (no 48 MB rotate allocation per shot).
 *
 * Blur FBOs use a fixed reference short edge (not a quarter of the photo), so
 * glow spread stays percentage-identical to the live preview at any capture
 * megapixel count, while the normalized vScreenUv grain math is
 * resolution-independent by construction.
 *
 * Every failure path records a human-readable [lastError] so the UI can say
 * WHY a bake failed instead of going silent.
 */
class OffscreenFilmBaker {

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglPbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var eglConfig: EGLConfig? = null
    private var initialized = false

    private var maxTextureSize = DEFAULT_MAX_DIMENSION

    /** Human-readable reason for the most recent failed bake (null = healthy). */
    var lastError: String? = null
        private set

    // Persistent GL state (created once per EGL context, reused across captures).
    private var vaoId = 0
    private var vboId = 0
    private var thresholdProgram = 0
    private var blurProgram = 0
    private var compositeProgram = 0

    private var thresholdCameraTexLoc = -1
    private var thresholdTexMatrixLoc = -1
    private var thresholdOnLoc = -1
    private var thresholdExposureEvLoc = -1
    private var thresholdBrightnessLoc = -1
    private var thresholdContrastLoc = -1
    private var thresholdHighlightsLoc = -1
    private var thresholdShadowsLoc = -1
    private var thresholdWarmthLoc = -1
    private var thresholdWhitesLoc = -1
    private var thresholdBlacksLoc = -1
    private var thresholdTintLoc = -1
    private var thresholdDehazeLoc = -1
    private var thresholdPushPullLoc = -1
    private var blurInputTexLoc = -1
    private var blurTexelStepLoc = -1
    private var compositeTexMatrixLoc = -1
    private var compositeCameraTexLoc = -1
    private var compositeHalationTexLoc = -1
    private var compositeHalationMidTexLoc = -1
    private var compositeHalationWideTexLoc = -1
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
    private var compositeWhitesLoc = -1
    private var compositeBlacksLoc = -1
    private var compositeTintLoc = -1
    private var compositeDehazeLoc = -1
    private var compositeClarityLoc = -1
    private var compositeLowFreqTexLoc = -1
    private var compositeCurveTexLoc = -1
    private var compositeCurveActiveLoc = -1
    private var compositeVibranceLoc = -1
    private var compositeSaturationLoc = -1
    private var compositeHslLoc = -1
    private var compositeHslActiveLoc = -1
    private var compositeSplitShadowHueLoc = -1
    private var compositeSplitShadowSatLoc = -1
    private var compositeSplitHighlightHueLoc = -1
    private var compositeSplitHighlightSatLoc = -1
    private var compositeSplitBalanceLoc = -1
    private var compositeSplitActiveLoc = -1
    private var compositeBypassLoc = -1
    private var compositeCompareSplitLoc = -1
    private var compositeAspectRectLoc = -1
    private var compositePixelScaleLoc = -1
    private var compositeGrainClumpLoc = -1
    private var compositeHalationContrastLoc = -1
    private var compositePaperDmaxLoc = -1
    private var compositeCornerSoftnessLoc = -1
    private var compositePushPullLoc = -1

    // Scratch staging for the 8-band HSL vec3 uniform array (bake thread only).
    private val hslUniform = FloatArray(24)

    /**
     * Bakes [jpegBytes] through the film pipeline and returns JPEG (quality 95)
     * bytes, or null on any failure (check [lastError]; the RAW negative is
     * always still saved).
     *
     * @param rotationDegrees clockwise rotation needed to make the sensor JPEG
     *   upright. Applied as a GPU uTexMatrix transform; output FBO dimensions are
     *   swapped for 90/270 so the print is upright with centered vignette/CA.
     * @param timeSeedSec deterministic grain + light-leak seed derived from the
     *   capture timestamp, so every frame gets its own organic placement.
     * @param aspectRatio center-crop applied to the upright output via the
     *   crop-adjusted uTexMatrix and output FBO size — a real pixel crop that
     *   matches the viewfinder framing 1:1 (shared AspectRatio math), never a
     *   letterboxed frame with black bars.
     */
    @Synchronized
    fun bake(
        jpegBytes: ByteArray,
        look: LookParams,
        lut: CubeLut,
        rotationDegrees: Int,
        timeSeedSec: Float,
        aspectRatio: AspectRatio = AspectRatio.RATIO_4_3
    ): ByteArray? {
        lastError = null
        return try {
            if (!ensureCurrent()) {
                // ensureCurrent already recorded the exact failing EGL step + error code.
                if (lastError == null) lastError = "EGL pbuffer context init failed"
                return null
            }
            val effectiveDegrees =
                if (rotationDegrees != 0) rotationDegrees else exifDegrees(jpegBytes)
            val source = decodeScaled(jpegBytes)
                ?: return fail("JPEG decode failed (${jpegBytes.size} bytes)")
            try {
                renderAndRead(
                    source, look.clamped(), lut,
                    normalizeDegrees(effectiveDegrees), timeSeedSec, aspectRatio
                )
            } finally {
                source.recycle()
            }
        } catch (e: Exception) {
            lastError = "Bake exception: ${e.message}"
            Log.e(TAG, "Offscreen film bake failed", e)
            null
        }
    }

    /**
     * Preview-resolution bake: runs the SAME composite pipeline as a real export
     * on a caller-supplied upright bitmap and returns the graded bitmap directly
     * (no JPEG round-trip). Intended for the preset-editor carousel pages, called
     * on the thread that owns this baker's EGL context, with a slider-change
     * debounce in front of it. Never bypasses grading; timeSeed drives grain.
     */
    fun bakePreview(
        source: Bitmap,
        look: LookParams,
        lut: CubeLut,
        timeSeedSec: Float
    ): Bitmap? {
        lastError = null
        return try {
            if (!ensureCurrent()) {
                if (lastError == null) lastError = "EGL pbuffer context init failed"
                return null
            }
            renderComposite(source, look.clamped(), lut, 0, timeSeedSec)
        } catch (e: Exception) {
            lastError = "Preview bake exception: ${e.message}"
            Log.e(TAG, "Preview scene bake failed", e)
            null
        }
    }

    /** Deletes all GL objects and tears down the EGL context. Call on the same
     *  thread used for [bake] (ioExecutor) during app teardown. */
    @Synchronized
    fun release() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && initialized) {
            runCatching { deletePersistentGl() }
        }
        teardownEgl()
    }

    // ---------------- EGL bootstrap ----------------

    private fun ensureCurrent(): Boolean {
        if (!initialized) return initEgl()
        // Same dedicated ioExecutor thread keeps the context current; re-bind defensively.
        if (EGL14.eglGetCurrentContext() == eglContext) return true
        if (EGL14.eglMakeCurrent(eglDisplay, eglPbuffer, eglPbuffer, eglContext)) return true
        // Poisoned state after a thread switch: tear everything down so the next
        // shutter press retries a clean init instead of staying stuck.
        return failEgl("eglMakeCurrent re-bind failed (${eglError()})")
    }

    private fun initEgl(): Boolean {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            return failEgl("eglGetDisplay failed (${eglError()})")
        }
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            eglDisplay = EGL14.EGL_NO_DISPLAY
            return failEgl("eglInitialize failed (${eglError()})")
        }

        // Driver-resilient config ladder: strict ES3 RGBA8 first, then ES2 RGBA8,
        // then ES2 RGB8 (alpha dropped). Adreno/Mali differ on which they expose
        // for EGL_PBUFFER_BIT, so numConfigs == 0 at one rung is not fatal.
        val ladders = listOf(
            true to intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_NONE
            ),
            false to intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_NONE
            ),
            false to intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL10.EGL_NONE
            )
        )
        val configs = arrayOfNulls<EGLConfig>(10)
        val numConfigs = IntArray(1)
        var picked: EGLConfig? = null
        var preferEs3 = false
        for ((rung, es3) in ladders.mapIndexed { i, pair -> i to pair.first }) {
            val attribs = ladders[rung].second
            val ok = EGL14.eglChooseConfig(
                eglDisplay, attribs, 0, configs, 0, configs.size, numConfigs, 0
            )
            if (ok && numConfigs[0] > 0 && configs[0] != null) {
                picked = configs[0]
                preferEs3 = es3
                break
            }
            // Clear sticky error before probing the next rung.
            EGL14.eglGetError()
        }
        if (picked == null) {
            return failEgl("eglChooseConfig found no pbuffer config, all 3 rungs (${eglError()})")
        }
        eglConfig = picked

        val clientVersion = if (preferEs3) 3 else 2
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, clientVersion, EGL10.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, picked, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            return failEgl("eglCreateContext(ES$clientVersion) failed (${eglError()})")
        }

        // Proper token/value attribute pairs — bare ints here once made Adreno 750
        // return EGL_BAD_ATTRIBUTE and silently kill every film bake.
        eglPbuffer = EGL14.eglCreatePbufferSurface(
            eglDisplay,
            picked,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL10.EGL_NONE),
            0
        )
        if (eglPbuffer == EGL14.EGL_NO_SURFACE) {
            return failEgl("eglCreatePbufferSurface(1x1) failed (${eglError()})")
        }

        if (!EGL14.eglMakeCurrent(eglDisplay, eglPbuffer, eglPbuffer, eglContext)) {
            return failEgl("eglMakeCurrent failed (${eglError()})")
        }

        maxTextureSize = IntArray(1).also { GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, it, 0) }[0]
            .coerceAtMost(DEFAULT_MAX_DIMENSION)
            .let { if (it >= 1024) it else DEFAULT_MAX_DIMENSION }

        try {
            setupPersistentGl()
        } catch (e: Exception) {
            return failEgl("GL object setup threw: ${e.message}")
        }
        initialized = true
        Log.i(TAG, "Baker EGL context ready (ES$clientVersion, maxTex=$maxTextureSize)")
        return true
    }

    /** Records the failing EGL step + decoded error and fully tears down partial
     *  state, so a subsequent shutter press always starts from a clean slate. */
    private fun failEgl(message: String): Boolean {
        Log.e(TAG, message)
        lastError = message
        teardownEgl()
        return false
    }

    private fun teardownEgl() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
            )
            if (eglPbuffer != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglPbuffer)
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
            }
            EGL14.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglPbuffer = EGL14.EGL_NO_SURFACE
        eglConfig = null
        initialized = false
    }

    /** Last EGL error as `0xNNNN NAME`, so toasts pinpoint the failing driver call. */
    private fun eglError(): String {
        val code = EGL14.eglGetError()
        val name = when (code) {
            EGL14.EGL_SUCCESS -> "SUCCESS"
            EGL14.EGL_NOT_INITIALIZED -> "NOT_INITIALIZED"
            EGL14.EGL_BAD_ACCESS -> "BAD_ACCESS"
            EGL14.EGL_BAD_ALLOC -> "BAD_ALLOC"
            EGL14.EGL_BAD_ATTRIBUTE -> "BAD_ATTRIBUTE"
            EGL14.EGL_BAD_CONFIG -> "BAD_CONFIG"
            EGL14.EGL_BAD_CONTEXT -> "BAD_CONTEXT"
            EGL14.EGL_BAD_CURRENT_SURFACE -> "BAD_CURRENT_SURFACE"
            EGL14.EGL_BAD_DISPLAY -> "BAD_DISPLAY"
            EGL14.EGL_BAD_MATCH -> "BAD_MATCH"
            EGL14.EGL_BAD_PARAMETER -> "BAD_PARAMETER"
            EGL14.EGL_BAD_SURFACE -> "BAD_SURFACE"
            else -> "UNKNOWN"
        }
        return "0x%04X $name".format(code)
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

        // Shared math variants compiled with a plain sampler2D camera texture.
        thresholdProgram = linkProgram(LutRenderer.CAMERA_VERTEX_SHADER, LutRenderer.THRESHOLD_FRAGMENT_BAKER_SHADER)
        blurProgram = linkProgram(LutRenderer.BLUR_VERTEX_SHADER, LutRenderer.BLUR_FRAGMENT_SHADER)
        compositeProgram = linkProgram(LutRenderer.CAMERA_VERTEX_SHADER, LutRenderer.COMPOSITE_FRAGMENT_BAKER_SHADER)

        thresholdCameraTexLoc = GLES30.glGetUniformLocation(thresholdProgram, "uCameraTex")
        thresholdTexMatrixLoc = GLES30.glGetUniformLocation(thresholdProgram, "uTexMatrix")
        thresholdOnLoc = GLES30.glGetUniformLocation(thresholdProgram, "uThresholdOn")
        thresholdExposureEvLoc = GLES30.glGetUniformLocation(thresholdProgram, "uExposureEv")
        thresholdBrightnessLoc = GLES30.glGetUniformLocation(thresholdProgram, "uBrightness")
        thresholdContrastLoc = GLES30.glGetUniformLocation(thresholdProgram, "uContrast")
        thresholdHighlightsLoc = GLES30.glGetUniformLocation(thresholdProgram, "uHighlights")
        thresholdShadowsLoc = GLES30.glGetUniformLocation(thresholdProgram, "uShadows")
        thresholdWarmthLoc = GLES30.glGetUniformLocation(thresholdProgram, "uWarmth")
        thresholdWhitesLoc = GLES30.glGetUniformLocation(thresholdProgram, "uWhites")
        thresholdBlacksLoc = GLES30.glGetUniformLocation(thresholdProgram, "uBlacks")
        thresholdTintLoc = GLES30.glGetUniformLocation(thresholdProgram, "uTint")
        thresholdDehazeLoc = GLES30.glGetUniformLocation(thresholdProgram, "uDehaze")
        thresholdPushPullLoc = GLES30.glGetUniformLocation(thresholdProgram, "uPushPull")
        blurInputTexLoc = GLES30.glGetUniformLocation(blurProgram, "uInputTex")
        blurTexelStepLoc = GLES30.glGetUniformLocation(blurProgram, "uTexelStep")
        compositeTexMatrixLoc = GLES30.glGetUniformLocation(compositeProgram, "uTexMatrix")
        compositeCameraTexLoc = GLES30.glGetUniformLocation(compositeProgram, "uCameraTex")
        compositeHalationTexLoc = GLES30.glGetUniformLocation(compositeProgram, "uHalationTex")
        compositeHalationMidTexLoc = GLES30.glGetUniformLocation(compositeProgram, "uHalationMidTex")
        compositeHalationWideTexLoc = GLES30.glGetUniformLocation(compositeProgram, "uHalationWideTex")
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
        compositeWhitesLoc = GLES30.glGetUniformLocation(compositeProgram, "uWhites")
        compositeBlacksLoc = GLES30.glGetUniformLocation(compositeProgram, "uBlacks")
        compositeTintLoc = GLES30.glGetUniformLocation(compositeProgram, "uTint")
        compositeDehazeLoc = GLES30.glGetUniformLocation(compositeProgram, "uDehaze")
        compositeClarityLoc = GLES30.glGetUniformLocation(compositeProgram, "uClarity")
        compositeLowFreqTexLoc = GLES30.glGetUniformLocation(compositeProgram, "uLowFreqTex")
        compositeCurveTexLoc = GLES30.glGetUniformLocation(compositeProgram, "uCurveTex")
        compositeCurveActiveLoc = GLES30.glGetUniformLocation(compositeProgram, "uCurveActive")
        compositeVibranceLoc = GLES30.glGetUniformLocation(compositeProgram, "uVibrance")
        compositeSaturationLoc = GLES30.glGetUniformLocation(compositeProgram, "uSaturation")
        compositeHslLoc = GLES30.glGetUniformLocation(compositeProgram, "uHsl")
        compositeHslActiveLoc = GLES30.glGetUniformLocation(compositeProgram, "uHslActive")
        compositeSplitShadowHueLoc = GLES30.glGetUniformLocation(compositeProgram, "uSplitShadowHue")
        compositeSplitShadowSatLoc = GLES30.glGetUniformLocation(compositeProgram, "uSplitShadowSat")
        compositeSplitHighlightHueLoc = GLES30.glGetUniformLocation(compositeProgram, "uSplitHighlightHue")
        compositeSplitHighlightSatLoc = GLES30.glGetUniformLocation(compositeProgram, "uSplitHighlightSat")
        compositeSplitBalanceLoc = GLES30.glGetUniformLocation(compositeProgram, "uSplitBalance")
        compositeSplitActiveLoc = GLES30.glGetUniformLocation(compositeProgram, "uSplitActive")
        compositeBypassLoc = GLES30.glGetUniformLocation(compositeProgram, "uBeforeAfterBypass")
        compositeCompareSplitLoc = GLES30.glGetUniformLocation(compositeProgram, "uCompareSplitX")
        compositeAspectRectLoc = GLES30.glGetUniformLocation(compositeProgram, "uAspectRect")
        compositePixelScaleLoc = GLES30.glGetUniformLocation(compositeProgram, "uPixelScale")
        compositeGrainClumpLoc = GLES30.glGetUniformLocation(compositeProgram, "uGrainClump")
        compositeHalationContrastLoc = GLES30.glGetUniformLocation(compositeProgram, "uHalationContrast")
        compositePaperDmaxLoc = GLES30.glGetUniformLocation(compositeProgram, "uPaperDmaxTint")
        compositeCornerSoftnessLoc = GLES30.glGetUniformLocation(compositeProgram, "uCornerSoftness")
        compositePushPullLoc = GLES30.glGetUniformLocation(compositeProgram, "uPushPull")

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

    private fun renderAndRead(
        source: Bitmap,
        look: LookParams,
        lut: CubeLut,
        rotationDegrees: Int,
        timeSeedSec: Float,
        aspectRatio: AspectRatio = AspectRatio.RATIO_4_3
    ): ByteArray? {
        val output = renderComposite(source, look, lut, rotationDegrees, timeSeedSec, aspectRatio)
            ?: return null
        try {
            val out = ByteArrayOutputStream(output.width * output.height / 6)
            val compressed = output.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            if (!compressed) return fail("JPEG compression failed")
            return out.toByteArray()
        } finally {
            output.recycle()
        }
    }

    /**
     * Full composite pipeline (glow chain, clarity field, curve ramp, uniforms,
     * readback) returning the upright graded bitmap. Caller owns/recycles it.
     */
    private fun renderComposite(
        source: Bitmap,
        look: LookParams,
        lut: CubeLut,
        rotationDegrees: Int,
        timeSeedSec: Float,
        aspectRatio: AspectRatio = AspectRatio.RATIO_4_3
    ): Bitmap? {
        val srcW = source.width
        val srcH = source.height
        if (srcW > maxTextureSize || srcH > maxTextureSize) {
            return fail("source ${srcW}x$srcH exceeds GL_MAX_TEXTURE_SIZE=$maxTextureSize")
        }

        // Output dimensions swap for quarter turns; the print must be upright.
        val swap = rotationDegrees == 90 || rotationDegrees == 270
        var outW = if (swap) srcH else srcW
        var outH = if (swap) srcW else srcH
        if (outW > maxTextureSize || outH > maxTextureSize) {
            return fail("output ${outW}x$outH exceeds GL_MAX_TEXTURE_SIZE=$maxTextureSize")
        }
        var texMatrix = rotationMatrix(rotationDegrees)

        // Aspect center-crop, computed with the exact same AspectRatio math the
        // viewfinder mask uses: shrink the output FBO to the crop and fold the
        // normalized scale/offset into the sampling matrix so every pass
        // (threshold, clarity downsample, composite) reads the framed region —
        // a true cropped print with zero black bars and no stretched UVs.
        val (cropW, cropH) = aspectRatio.cropSizeFor(outW, outH)
        if (cropW < outW || cropH < outH) {
            texMatrix = composeCenterCrop(texMatrix, cropW, cropH, outW, outH)
            outW = cropW
            outH = cropH
        }

        val srcTex = createBitmapTexture(source)
        val lutTex = createLutTexture(lut)

        // Glow blur pyramid: shared reference short edge on the OUTPUT aspect keeps
        // halation/bloom spread percentage-identical to the live viewfinder.
        val (glowW, glowH) = LutRenderer.computeReferenceSize(
            outW, outH, LutRenderer.GLOW_REFERENCE_SHORT_EDGE
        )
        val glowMidW = maxOf(1, glowW / 2)
        val glowMidH = maxOf(1, glowH / 2)
        val glowWideW = maxOf(1, glowMidW / 2)
        val glowWideH = maxOf(1, glowMidH / 2)
        val (glowFboA, glowTexA) = createFboTexture(glowW, glowH, preferFloat = true)
        val (glowFboB, glowTexB) = createFboTexture(glowW, glowH, preferFloat = true)
        val (glowMidFboA, glowMidTexA) = createFboTexture(glowMidW, glowMidH, preferFloat = true)
        val (glowMidFboB, glowMidTexB) = createFboTexture(glowMidW, glowMidH, preferFloat = true)
        val (glowWideFboA, glowWideTexA) = createFboTexture(glowWideW, glowWideH, preferFloat = true)
        val (glowWideFboB, glowWideTexB) = createFboTexture(glowWideW, glowWideH, preferFloat = true)
        val (outFbo, outTex) = createFboTexture(outW, outH, preferFloat = false)

        // Clarity low-frequency field: half the glow reference edge on the output aspect.
        val runClarity = kotlin.math.abs(look.clarity) > 0.001f
        var clarityFboA = 0
        var clarityTexA = 0
        var clarityFboB = 0
        var clarityTexB = 0
        val clarityW: Int
        val clarityH: Int
        if (runClarity) {
            val cDims = LutRenderer.computeReferenceSize(
                outW, outH, LutRenderer.GLOW_REFERENCE_SHORT_EDGE / 2
            )
            clarityW = cDims.first
            clarityH = cDims.second
            val pairC = createFboTexture(clarityW, clarityH, preferFloat = true)
            clarityFboA = pairC.first
            clarityTexA = pairC.second
            val pairD = createFboTexture(clarityW, clarityH, preferFloat = true)
            clarityFboB = pairD.first
            clarityTexB = pairD.second
        } else {
            clarityW = 1
            clarityH = 1
        }

        // 256x1 RGBA8 tone-curve ramp, CPU-splined exactly like the viewfinder.
        val curveActive = !look.isCurveIdentity()
        val curveTex = if (curveActive) createCurveTexture(look) else 0

        try {
            GLES30.glBindVertexArray(vaoId)
            val runGlow = look.halation > 0.001f || look.bloom > 0.001f

            if (runGlow) {
                // Pass 1: exposure-aware linear-space highlight threshold (src -> glowA).
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, glowFboA)
                GLES30.glViewport(0, 0, glowW, glowH)
                GLES30.glUseProgram(thresholdProgram)
                GLES30.glUniform1f(thresholdOnLoc, 1f)
                GLES30.glUniformMatrix4fv(thresholdTexMatrixLoc, 1, false, texMatrix, 0)
                bindThresholdToneUniforms(look)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
                GLES30.glUniform1i(thresholdCameraTexLoc, 0)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
                checkGlError("pass1 threshold")
            }

            if (lastError == null && runClarity) {
                // Pass 1c: tone-matched low-frequency downsample (src -> clarityA).
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, clarityFboA)
                GLES30.glViewport(0, 0, clarityW, clarityH)
                GLES30.glUseProgram(thresholdProgram)
                GLES30.glUniform1f(thresholdOnLoc, 0f)
                GLES30.glUniformMatrix4fv(thresholdTexMatrixLoc, 1, false, texMatrix, 0)
                bindThresholdToneUniforms(look)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
                GLES30.glUniform1i(thresholdCameraTexLoc, 0)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
                checkGlError("pass1c lowfreq")

                runBlurPass(clarityTexA, clarityFboB, clarityW, clarityH, horizontal = true)
                checkGlError("pass2c blurH")
                runBlurPass(clarityTexB, clarityFboA, clarityW, clarityH, horizontal = false)
                checkGlError("pass3c blurV")
            }

            if (lastError == null && runGlow) {
                // L0 separable blur: glowA -> glowB (H) -> glowA (V)
                runBlurPass(glowTexA, glowFboB, glowW, glowH, horizontal = true)
                checkGlError("pass2 blurH")
                runBlurPass(glowTexB, glowFboA, glowW, glowH, horizontal = false)
                checkGlError("pass3 blurV")

                // L1 (1/2 of L0): downsample glowA -> glowMidB (H) -> glowMidA (V)
                runBlurPass(glowTexA, glowMidFboB, glowMidW, glowMidH, horizontal = true)
                checkGlError("pass2m blurH")
                runBlurPass(glowMidTexB, glowMidFboA, glowMidW, glowMidH, horizontal = false)
                checkGlError("pass3m blurV")

                // L2 (1/4 of L0): downsample glowMidA -> glowWideB (H) -> glowWideA (V)
                runBlurPass(glowMidTexA, glowWideFboB, glowWideW, glowWideH, horizontal = true)
                checkGlError("pass2w blurH")
                runBlurPass(glowWideTexB, glowWideFboA, glowWideW, glowWideH, horizontal = false)
                checkGlError("pass3w blurV")
            }

            // Pass 4: full-res composite into the upright output FBO.
            if (lastError == null) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, outFbo)
                GLES30.glViewport(0, 0, outW, outH)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

                GLES30.glUseProgram(compositeProgram)
                GLES30.glUniformMatrix4fv(compositeTexMatrixLoc, 1, false, texMatrix, 0)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
                GLES30.glUniform1i(compositeCameraTexLoc, 0)

                GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, glowTexA)
                GLES30.glUniform1i(compositeHalationTexLoc, 1)

                GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
                GLES30.glUniform1i(compositeLutTexLoc, 2)

                // Clarity low-frequency field lives in clarityTexA (final vertical blur target).
                GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (clarityTexA != 0) clarityTexA else glowTexA)
                GLES30.glUniform1i(compositeLowFreqTexLoc, 3)

                // 256x1 RGBA8 tone-curve ramp (r=luma, g=red, b=green, a=blue).
                if (curveTex != 0) {
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE4)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, curveTex)
                    GLES30.glUniform1i(compositeCurveTexLoc, 4)
                }

                GLES30.glActiveTexture(GLES30.GL_TEXTURE5)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, glowMidTexA)
                GLES30.glUniform1i(compositeHalationMidTexLoc, 5)

                GLES30.glActiveTexture(GLES30.GL_TEXTURE6)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, glowWideTexA)
                GLES30.glUniform1i(compositeHalationWideTexLoc, 6)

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
                GLES30.glUniform2f(compositeTexelSizeLoc, 1f / srcW, 1f / srcH)
                GLES30.glUniform1f(compositeSoftnessLoc, look.lensSoftness.coerceIn(0f, 1f))
                GLES30.glUniform1f(compositeRolloffLoc, look.highlightRolloff.coerceIn(0f, 1f))
                GLES30.glUniform1f(compositeColorGrainLoc, look.colorGrain.coerceIn(0f, 1f))
                GLES30.glUniform1f(compositeLightLeakLoc, look.lightLeak.coerceIn(0f, 1f))
                GLES30.glUniform1f(compositeBlackFloorLoc, look.blackFloor.coerceIn(0f, 1f))

                // Full grading suite — same clamps as LutRenderer for parity.
                // The baker NEVER bypasses: the print is always the graded result.
                GLES30.glUniform1f(compositeWhitesLoc, look.whites.coerceIn(-1f, 1f))
                GLES30.glUniform1f(compositeBlacksLoc, look.blacks.coerceIn(-1f, 1f))
                GLES30.glUniform1f(compositeTintLoc, look.tint.coerceIn(-1f, 1f))
                GLES30.glUniform1f(compositeDehazeLoc, look.dehaze.coerceIn(-1f, 1f))
                GLES30.glUniform1f(compositeClarityLoc, look.clarity.coerceIn(-1f, 1f))
                GLES30.glUniform1f(compositeCurveActiveLoc, if (curveActive) 1f else 0f)
                GLES30.glUniform1f(compositeVibranceLoc, look.vibrance.coerceIn(-1f, 1f))
                GLES30.glUniform1f(compositeSaturationLoc, look.saturation.coerceIn(0f, 2f))
                for (i in 0 until 8) {
                    hslUniform[i * 3] = look.hslHue.getOrElse(i) { 0f }.coerceIn(-1f, 1f)
                    hslUniform[i * 3 + 1] = look.hslSat.getOrElse(i) { 0f }.coerceIn(-1f, 1f)
                    hslUniform[i * 3 + 2] = look.hslLum.getOrElse(i) { 0f }.coerceIn(-1f, 1f)
                }
                GLES30.glUniform3fv(compositeHslLoc, 8, hslUniform, 0)
                GLES30.glUniform1f(compositeHslActiveLoc, if (look.isHslNeutral()) 0f else 1f)
                GLES30.glUniform1f(compositeSplitShadowHueLoc, look.splitShadowHue.coerceIn(0f, 360f))
                GLES30.glUniform1f(compositeSplitShadowSatLoc, look.splitShadowSat.coerceIn(0f, 1f))
                GLES30.glUniform1f(compositeSplitHighlightHueLoc, look.splitHighlightHue.coerceIn(0f, 360f))
                GLES30.glUniform1f(compositeSplitHighlightSatLoc, look.splitHighlightSat.coerceIn(0f, 1f))
                GLES30.glUniform1f(compositeSplitBalanceLoc, look.splitBalance.coerceIn(-1f, 1f))
                GLES30.glUniform1f(compositeSplitActiveLoc, if (look.isSplitNeutral()) 0f else 1f)
                GLES30.glUniform1f(compositeGrainClumpLoc, look.grainClump.coerceIn(0f, 1f))
                GLES30.glUniform1f(compositeHalationContrastLoc, look.halationContrast.coerceIn(0f, 1f))
                GLES30.glUniform1f(compositePaperDmaxLoc, look.paperDmaxTint.coerceIn(0f, 1f))
                GLES30.glUniform1f(compositeCornerSoftnessLoc, look.cornerSoftness.coerceIn(0f, 1f))
                GLES30.glUniform1f(compositePushPullLoc, look.pushPull.coerceIn(-2f, 2f))
                GLES30.glUniform1f(compositeBypassLoc, 0f)
                // The DaVinci split wipe is a viewfinder-only comparison tool:
                // exports (and carousel scene bakes) always render the full frame.
                GLES30.glUniform1f(compositeCompareSplitLoc, -1f)
                // Aspect framing is baked as a real center crop (output FBO size +
                // crop-adjusted uTexMatrix), never as black mask bars: explicitly
                // disable the viewfinder-only mask here (degenerate sentinel rect).
                GLES30.glUniform4f(compositeAspectRectLoc, -1f, -1f, -1f, -1f)
                // Pixel-shape correction for grain/vignette/CA, bound from the
                // CROPPED OUTPUT dimensions: a portrait and a landscape print of
                // the same framing get identical effect geometry (square grain
                // cells, circular vignette, isotropic CA) — parity with the
                // viewfinder, which binds its own surface dimensions.
                val bakeMinSide = minOf(outW, outH).coerceAtLeast(1)
                GLES30.glUniform2f(
                    compositePixelScaleLoc,
                    outW.toFloat() / bakeMinSide, outH.toFloat() / bakeMinSide
                )

                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
                GLES30.glBindVertexArray(0)
                checkGlError("pass4 composite")
            }

            // Read the composited frame back (top-down matches Bitmap row order:
            // FBO row 0 samples source texture v=0, i.e. the bitmap's first row).
            if (lastError != null) return null
            val pixels = ByteBuffer
                .allocateDirect(outW * outH * 4)
                .order(ByteOrder.nativeOrder())
            GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
            GLES30.glReadPixels(0, 0, outW, outH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
            checkGlError("readPixels")
            if (lastError != null) return null
            pixels.position(0)

            val output = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            output.copyPixelsFromBuffer(pixels)
            return output
        } finally {
            // Release every per-bake GL object immediately: no 12MP buildup.
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            intArrayOf(
                srcTex, lutTex,
                glowTexA, glowTexB, glowMidTexA, glowMidTexB, glowWideTexA, glowWideTexB,
                outTex, clarityTexA, clarityTexB, curveTex
            )
                .filter { it != 0 }
                .forEach { GLES30.glDeleteTextures(1, intArrayOf(it), 0) }
            intArrayOf(
                glowFboA, glowFboB, glowMidFboA, glowMidFboB, glowWideFboA, glowWideFboB,
                outFbo, clarityFboA, clarityFboB
            )
                .filter { it != 0 }
                .forEach { GLES30.glDeleteFramebuffers(1, intArrayOf(it), 0) }
        }
    }

    private fun bindThresholdToneUniforms(look: LookParams) {
        GLES30.glUniform1f(thresholdExposureEvLoc, look.exposureEv.coerceIn(-2f, 2f))
        GLES30.glUniform1f(thresholdBrightnessLoc, look.brightness.coerceIn(-0.5f, 0.5f))
        GLES30.glUniform1f(thresholdContrastLoc, look.contrast.coerceIn(0.5f, 1.5f))
        GLES30.glUniform1f(thresholdHighlightsLoc, look.highlights.coerceIn(-1f, 1f))
        GLES30.glUniform1f(thresholdShadowsLoc, look.shadows.coerceIn(-1f, 1f))
        GLES30.glUniform1f(thresholdWarmthLoc, look.warmth.coerceIn(-1f, 1f))
        GLES30.glUniform1f(thresholdWhitesLoc, look.whites.coerceIn(-1f, 1f))
        GLES30.glUniform1f(thresholdBlacksLoc, look.blacks.coerceIn(-1f, 1f))
        GLES30.glUniform1f(thresholdTintLoc, look.tint.coerceIn(-1f, 1f))
        GLES30.glUniform1f(thresholdDehazeLoc, look.dehaze.coerceIn(-1f, 1f))
        GLES30.glUniform1f(thresholdPushPullLoc, look.pushPull.coerceIn(-2f, 2f))
    }

    private fun runBlurPass(
        inputTex: Int,
        targetFbo: Int,
        targetW: Int,
        targetH: Int,
        horizontal: Boolean
    ) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, targetFbo)
        GLES30.glViewport(0, 0, targetW, targetH)
        GLES30.glUseProgram(blurProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inputTex)
        GLES30.glUniform1i(blurInputTexLoc, 0)
        if (horizontal) {
            GLES30.glUniform2f(blurTexelStepLoc, 1f / targetW, 0f)
        } else {
            GLES30.glUniform2f(blurTexelStepLoc, 0f, 1f / targetH)
        }
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun fail(message: String): Nothing? {
        lastError = message
        Log.e(TAG, message)
        return null
    }

    private fun checkGlError(context: String) {
        if (lastError != null) return
        var err = GLES30.glGetError()
        if (err == GLES30.GL_NO_ERROR) return
        val sb = StringBuilder("GL error after $context:")
        while (err != GLES30.GL_NO_ERROR) {
            sb.append(" 0x").append(Integer.toHexString(err))
            err = GLES30.glGetError()
        }
        fail(sb.toString())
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

    /**
     * Uploads the CPU-splined 256x1 RGBA8 tone-curve ramp (r=luma, g=red, b=green,
     * a=blue) — byte-identical to what LutRenderer feeds the viewfinder shader.
     */
    private fun createCurveTexture(look: LookParams): Int {
        val bytes = ToneCurveMath.bakeCurveRampBytes(
            look.curveLuma, look.curveRed, look.curveGreen, look.curveBlue
        )
        val buffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        buffer.put(bytes)
        buffer.position(0)

        val tex = IntArray(1).also { GLES30.glGenTextures(1, it, 0) }[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
            ToneCurveMath.RAMP_SIZE, 1, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buffer
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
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

    private fun createFboTexture(
        width: Int,
        height: Int,
        preferFloat: Boolean = false
    ): Pair<Int, Int> {
        val fbos = IntArray(1)
        val texs = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        GLES30.glGenTextures(1, texs, 0)
        val fbo = fbos[0]
        val tex = texs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        var complete = false
        if (preferFloat) {
            while (GLES30.glGetError() != GLES30.GL_NO_ERROR) { /* drain */ }
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F,
                width, height, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null
            )
            if (GLES30.glGetError() == GLES30.GL_NO_ERROR) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
                GLES30.glFramebufferTexture2D(
                    GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0
                )
                complete = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) ==
                    GLES30.GL_FRAMEBUFFER_COMPLETE
            }
        }

        if (!complete) {
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
                width, height, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
            )
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0
            )
            val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                Log.e(TAG, "Offscreen FBO incomplete status=0x${Integer.toHexString(status)} (${width}x$height)")
                if (lastError == null) {
                    lastError = "FBO incomplete 0x${Integer.toHexString(status)} at ${width}x$height"
                }
            }
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return fbo to tex
    }

    /**
     * Column-major 4x4 mapping OUTPUT screen uv -> SOURCE texture uv, so the GPU
     * rotates the sensor frame upright. s' = m[0]u + m[4]v + m[12]; t' = m[1]u +
     * m[5]v + m[13]. Derived so a clockwise rotation by [degrees] places the
     * source's corresponding edge at the output top (verified per quarter turn).
     */
    private fun rotationMatrix(degrees: Int): FloatArray = when (degrees) {        90 -> floatArrayOf(
            0f, -1f, 0f, 0f,
            1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f
        )
        180 -> floatArrayOf(
            -1f, 0f, 0f, 0f,
            0f, -1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            1f, 1f, 0f, 1f
        )
        270 -> floatArrayOf(
            0f, 1f, 0f, 0f,
            -1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f,
            1f, 0f, 0f, 1f
        )
        else -> IDENTITY_MATRIX
    }

    /**
     * Fold a centered (cropW x cropH) window of a (fullW x fullH) output frame
     * into [base], the upright rotation matrix (column-major mat4 * uv). The
     * result maps crop-normalized uv to the matching source sub-rect, so all
     * passes sampling it read exactly the viewfinder-framed region.
     */
    private fun composeCenterCrop(
        base: FloatArray,
        cropW: Int,
        cropH: Int,
        fullW: Int,
        fullH: Int
    ): FloatArray {
        val sx = cropW.toFloat() / fullW
        val sy = cropH.toFloat() / fullH
        val ox = (1f - sx) / 2f
        val oy = (1f - sy) / 2f
        // A = translate(ox, oy) * scale(sx, sy); returns base * A (column-major).
        val a = floatArrayOf(
            sx, 0f, 0f, 0f,
            0f, sy, 0f, 0f,
            0f, 0f, 1f, 0f,
            ox, oy, 0f, 1f
        )
        val out = FloatArray(16)
        for (col in 0..3) {
            for (row in 0..3) {
                var sum = 0f
                for (k in 0..3) sum += base[k * 4 + row] * a[col * 4 + k]
                out[col * 4 + row] = sum
            }
        }
        return out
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

    /**
     * Decodes to ARGB_8888, downsampled only if it would exceed the GL texture
     * limit. NO CPU rotation: orientation rides on uTexMatrix (zero 48 MB
     * rotate-copies, no heap spike on back-to-back shots).
     */
    private fun decodeScaled(jpegBytes: ByteArray): Bitmap? {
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
        return BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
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
