package com.phoslit.app.gl

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.phoslit.app.core.AspectRatio
import com.phoslit.app.core.CubeLut
import com.phoslit.app.core.LookParams
import com.phoslit.app.core.ToneCurveMath
import com.phoslit.app.lut.CubeLutParser
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.max

class LutRenderer(
    private val onRequestRender: () -> Unit,
    private val onSurfaceTextureCreated: (SurfaceTexture) -> Unit
) : GLSurfaceView.Renderer {

    private val frameAvailable = AtomicBoolean(false)
    private val lutDirty = AtomicBoolean(true)
    private val activeLook = AtomicReference(LookParams())
    private val activeLut = AtomicReference<CubeLut>(CubeLutParser.createIdentity(17))

    /** Before/After comparison: long-press on the viewfinder while the editor is open. */
    private val bypassGrading = AtomicBoolean(false)

    /** DaVinci split-wipe divider in screen-uv space; negative = wipe disabled. */
    @Volatile
    private var compareSplitX = -1f

    /** Active capture framing; the mask rect is recomputed per frame from the viewport. */
    @Volatile
    private var aspectRatio = AspectRatio.RATIO_4_3

    /** Live histogram sampling (only active while the editor's LUT tab toggle is on). */
    @Volatile
    var histogramEnabled = false

    /** Delivered on the main thread: RGBA8 pixels of a small downsampled graded frame. */
    @Volatile
    var onHistogramFrame: ((ByteArray, Int, Int) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var histFrameId = 0

    // No-op frame fast-path state (plain fields: only touched on the GL thread).
    private var lastDrawnLook: LookParams? = null
    private var lastDrawnBypass = false
    private var lastDrawnSplit = Float.NaN
    private var lastDrawnAspect: AspectRatio? = null
    private var lastDrawnW = 0
    private var lastDrawnH = 0
    private var histFbo = 0
    private var histTex = 0
    private var histPixels: ByteBuffer? = null
    private val histBuffers = arrayOfNulls<ByteArray>(2)
    private var histWrite = 0
    @Volatile
    private var histPublished = 0
    private val histDeliver = Runnable {
        val callback = onHistogramFrame
        val buffer = histBuffers[histPublished]
        if (callback != null && buffer != null) callback(buffer, HIST_W, HIST_H)
    }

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
    private var curveTexId = 0
    private var currentLutSize = 17f

    // 256x1 RGBA8 tone-curve ramp, re-baked (CPU spline) only when points change.
    private val curveRampBytes = ByteBuffer
        .allocateDirect(ToneCurveMath.RAMP_SIZE * 4)
        .order(ByteOrder.nativeOrder())
    private var lastCurve: Array<FloatArray>? = null

    private var fboA = 0
    private var texA = 0
    private var fboB = 0
    private var texB = 0
    private var fboMidA = 0
    private var texMidA = 0
    private var fboMidB = 0
    private var texMidB = 0
    private var fboWideA = 0
    private var texWideA = 0
    private var fboWideB = 0
    private var texWideB = 0
    private var fboC = 0
    private var texC = 0
    private var fboD = 0
    private var texD = 0

    private var glowMidWidth = 1
    private var glowMidHeight = 1
    private var glowWideWidth = 1
    private var glowWideHeight = 1
    private var clarityWidth = 1
    private var clarityHeight = 1

    // Scratch uniform staging (allocated once, refilled per frame — zero GC on the GL path).
    private val hslUniform = FloatArray(24)

    // Shader programs
    private var thresholdProgram = 0
    private var blurProgram = 0
    private var compositeProgram = 0

    // Cached uniform locations: Pass 1 (threshold & tone-matched clarity downsample)
    private var thresholdTexMatrixLoc = -1
    private var thresholdCameraTexLoc = -1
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

    // Cached uniform locations: Pass 2 & 3 (blur)
    private var blurInputTexLoc = -1
    private var blurTexelStepLoc = -1

    // Cached uniform locations: Pass 4 (composite)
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

    fun setBypassGrading(active: Boolean) {
        bypassGrading.set(active)
    }

    /** Toggle the viewfinder-only split-compare wipe (x in 0..1, negative off). */
    fun setCompareSplit(x: Float) {
        compareSplitX = x
    }

    /** Set the viewfinder framing mask; the baker crops instead of masking. */
    fun setAspectRatio(ratio: AspectRatio) {
        aspectRatio = ratio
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
        setupCurveTexture()

        lutDirty.set(true)
        lastCurve = null
        lastDrawnLook = null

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
        val glowDims = computeReferenceSize(viewWidth, viewHeight, GLOW_REFERENCE_SHORT_EDGE)
        fboWidth = glowDims.first
        fboHeight = glowDims.second
        glowMidWidth = max(1, fboWidth / 2)
        glowMidHeight = max(1, fboHeight / 2)
        glowWideWidth = max(1, glowMidWidth / 2)
        glowWideHeight = max(1, glowMidHeight / 2)
        val clarityDims = computeReferenceSize(viewWidth, viewHeight, GLOW_REFERENCE_SHORT_EDGE / 2)
        clarityWidth = clarityDims.first
        clarityHeight = clarityDims.second
        recreateQuarterResFbos(fboWidth, fboHeight)
        setupHistogramTarget()
    }

    override fun onDrawFrame(gl: GL10?) {
        val newFrame = frameAvailable.getAndSet(false)
        if (newFrame) {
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
        val bypass = bypassGrading.get()
        // No-op frame fast-path: with RENDERMODE_WHEN_DIRTY a redundant requestRender
        // must never re-issue the full composite. Safe only when nothing observable
        // changed: no new camera frame, the look object is identical, and uTime is
        // inert (uTime feeds exclusively grain/clump/color-grain animation and the
        // light-leak drift, so both must be neutral). The histogram re-render is a
        // visible consumer, so sampling frames always draw.
        val split = compareSplitX
        val ratio = aspectRatio
        val timeNeutral = look.grain <= 0.001f && look.grainClump <= 0.001f && look.lightLeak <= 0.001f
        if (!newFrame && !histogramEnabled && timeNeutral &&
            bypass == lastDrawnBypass && split == lastDrawnSplit && ratio == lastDrawnAspect &&
            viewWidth == lastDrawnW && viewHeight == lastDrawnH &&
            lastDrawnLook == look
        ) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            return
        }
        lastDrawnLook = look
        lastDrawnBypass = bypass
        lastDrawnSplit = split
        lastDrawnAspect = ratio
        lastDrawnW = viewWidth
        lastDrawnH = viewHeight
        // One shared 3-level HDR blur pyramid serves both halation and bloom:
        // L0 (ref 360) tight core, L1 (ref 180) mid spread, L2 (ref 90) wide base-bounce.
        val runGlowPasses = !bypass &&
            (look.halation > 0.001f || look.bloom > 0.001f) &&
            fboA != 0 && fboB != 0 && fboMidA != 0 && fboMidB != 0 &&
            fboWideA != 0 && fboWideB != 0
        // Clarity needs a tone-matched low-frequency field: separate ping-pong pair.
        val runClarityPasses = !bypass &&
            abs(look.clarity) > 0.001f && fboC != 0 && fboD != 0

        GLES30.glBindVertexArray(vaoId)

        if (runGlowPasses) {
            // Pass 1: exposure-aware linear-space highlight threshold -> fboA (L0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboA)
            GLES30.glViewport(0, 0, fboWidth, fboHeight)
            GLES30.glUseProgram(thresholdProgram)
            GLES30.glUniform1f(thresholdOnLoc, 1f)
            GLES30.glUniformMatrix4fv(thresholdTexMatrixLoc, 1, false, stMatrix, 0)
            bindThresholdToneUniforms(look)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
            GLES30.glUniform1i(thresholdCameraTexLoc, 0)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

            // L0 separable blur: texA -> fboB (H) -> fboA (V)
            runBlurPass(texA, fboB, fboWidth, fboHeight, horizontal = true)
            runBlurPass(texB, fboA, fboWidth, fboHeight, horizontal = false)

            // L1 (1/2 of L0): downsample texA -> fboMidA, blur H/V
            GLES30.glViewport(0, 0, glowMidWidth, glowMidHeight)
            runBlurPass(texA, fboMidB, glowMidWidth, glowMidHeight, horizontal = true)
            runBlurPass(texMidB, fboMidA, glowMidWidth, glowMidHeight, horizontal = false)

            // L2 (1/4 of L0): downsample texMidA -> fboWideA, blur H/V
            GLES30.glViewport(0, 0, glowWideWidth, glowWideHeight)
            runBlurPass(texMidA, fboWideB, glowWideWidth, glowWideHeight, horizontal = true)
            runBlurPass(texWideB, fboWideA, glowWideWidth, glowWideHeight, horizontal = false)
        }

        if (runClarityPasses) {
            // Pass 1c: tone-matched low-frequency downsample (threshold off) -> fboC
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboC)
            GLES30.glViewport(0, 0, clarityWidth, clarityHeight)
            GLES30.glUseProgram(thresholdProgram)
            GLES30.glUniform1f(thresholdOnLoc, 0f)
            GLES30.glUniformMatrix4fv(thresholdTexMatrixLoc, 1, false, stMatrix, 0)
            bindThresholdToneUniforms(look)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
            GLES30.glUniform1i(thresholdCameraTexLoc, 0)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

            // Pass 2c/3c: separable blur texC -> fboD -> fboC
            runBlurPass(texC, fboD, clarityWidth, clarityHeight, horizontal = true)
            runBlurPass(texD, fboC, clarityWidth, clarityHeight, horizontal = false)
        }

        // Pass 4: Full-res composite (linear HDR halation/bloom -> shoulder -> 3D LUT -> finish)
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

        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texC)
        GLES30.glUniform1i(compositeLowFreqTexLoc, 3)

        if (maybeUploadCurveRamp(look)) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE4)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, curveTexId)
            GLES30.glUniform1i(compositeCurveTexLoc, 4)
        }

        GLES30.glActiveTexture(GLES30.GL_TEXTURE5)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (texMidA != 0) texMidA else texA)
        GLES30.glUniform1i(compositeHalationMidTexLoc, 5)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE6)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (texWideA != 0) texWideA else texA)
        GLES30.glUniform1i(compositeHalationWideTexLoc, 6)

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
        val texelW = if (sourceWidth > 0) 1f / sourceWidth else 1f / viewWidth
        val texelH = if (sourceHeight > 0) 1f / sourceHeight else 1f / viewHeight
        GLES30.glUniform2f(compositeTexelSizeLoc, texelW, texelH)
        GLES30.glUniform1f(compositeSoftnessLoc, look.lensSoftness.coerceIn(0f, 1f))
        GLES30.glUniform1f(compositeRolloffLoc, look.highlightRolloff.coerceIn(0f, 1f))
        GLES30.glUniform1f(compositeColorGrainLoc, look.colorGrain.coerceIn(0f, 1f))
        GLES30.glUniform1f(compositeLightLeakLoc, look.lightLeak.coerceIn(0f, 1f))
        GLES30.glUniform1f(compositeBlackFloorLoc, look.blackFloor.coerceIn(0f, 1f))
        // Full grading suite.
        GLES30.glUniform1f(compositeWhitesLoc, look.whites.coerceIn(-1f, 1f))
        GLES30.glUniform1f(compositeBlacksLoc, look.blacks.coerceIn(-1f, 1f))
        GLES30.glUniform1f(compositeTintLoc, look.tint.coerceIn(-1f, 1f))
        GLES30.glUniform1f(compositeDehazeLoc, look.dehaze.coerceIn(-1f, 1f))
        GLES30.glUniform1f(compositeClarityLoc, look.clarity.coerceIn(-1f, 1f))
        GLES30.glUniform1f(compositeCurveActiveLoc, if (look.isCurveIdentity()) 0f else 1f)
        GLES30.glUniform1f(compositeVibranceLoc, look.vibrance.coerceIn(-1f, 1f))
        GLES30.glUniform1f(compositeSaturationLoc, look.saturation.coerceIn(0f, 2f))
        fillHslUniform(look)
        GLES30.glUniform3fv(compositeHslLoc, 8, hslUniform, 0)
        GLES30.glUniform1f(compositeHslActiveLoc, if (look.isHslNeutral()) 0f else 1f)
        GLES30.glUniform1f(compositeSplitShadowHueLoc, look.splitShadowHue.coerceIn(0f, 360f))
        GLES30.glUniform1f(compositeSplitShadowSatLoc, look.splitShadowSat.coerceIn(0f, 1f))
        GLES30.glUniform1f(compositeSplitHighlightHueLoc, look.splitHighlightHue.coerceIn(0f, 360f))
        GLES30.glUniform1f(compositeSplitHighlightSatLoc, look.splitHighlightSat.coerceIn(0f, 1f))
        GLES30.glUniform1f(compositeSplitBalanceLoc, look.splitBalance.coerceIn(-1f, 1f))
        GLES30.glUniform1f(compositeSplitActiveLoc, if (look.isSplitNeutral()) 0f else 1f)
        // Advanced analog physics (all zero = previous build, bit-identical path).
        GLES30.glUniform1f(compositeGrainClumpLoc, look.grainClump.coerceIn(0f, 1f))
        GLES30.glUniform1f(compositeHalationContrastLoc, look.halationContrast.coerceIn(0f, 1f))
        GLES30.glUniform1f(compositePaperDmaxLoc, look.paperDmaxTint.coerceIn(0f, 1f))
        GLES30.glUniform1f(compositeCornerSoftnessLoc, look.cornerSoftness.coerceIn(0f, 1f))
        GLES30.glUniform1f(compositePushPullLoc, look.pushPull.coerceIn(-2f, 2f))
        GLES30.glUniform1f(compositeBypassLoc, if (bypass) 1f else 0f)
        // Viewfinder-only DaVinci split wipe; exports never see a non-negative value
        // (the baker hardcodes -1f). Read once per frame for a coherent divider.
        GLES30.glUniform1f(compositeCompareSplitLoc, compareSplitX)
        // Viewfinder-only aspect framing mask: black letterbox outside the exact
        // crop region the baker will cut for this ratio (shared AspectRatio math),
        // plus a faint hairline on the frame edge. vec4(-1) sentinel = disabled,
        // which is also the GLSL no-uniform default, so 4:3 native never masks.
        val (cropW, cropH) = aspectRatio.cropSizeFor(viewWidth, viewHeight)
        if (cropW >= viewWidth && cropH >= viewHeight) {
            GLES30.glUniform4f(compositeAspectRectLoc, -1f, -1f, -1f, -1f)
        } else {
            val halfX = (1f - cropW.toFloat() / viewWidth) / 2f
            val halfY = (1f - cropH.toFloat() / viewHeight) / 2f
            GLES30.glUniform4f(
                compositeAspectRectLoc,
                halfX, halfY, 1f - halfX, 1f - halfY
            )
        }
        // Aspect-corrected grain lattice: (w/minSide, h/minSide) so grain cells
        // are square in pixel space at any framing/orientation (shared with the
        // baker, which binds its cropped output dimensions instead).
        val minSide = minOf(viewWidth, viewHeight).coerceAtLeast(1)
        GLES30.glUniform2f(
            compositePixelScaleLoc,
            viewWidth.toFloat() / minSide, viewHeight.toFloat() / minSide
        )

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        sampleHistogramFrame(vaoBound = true)
        GLES30.glBindVertexArray(0)
    }

    /** Re-bake + upload the 256x1 curve ramp only when the control points changed.
     *  Hot path: runs every frame, so the unchanged comparison must never allocate. */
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
            GLES30.glUniform2f(blurTexelStepLoc, 1.0f / targetW.toFloat(), 0.0f)
        } else {
            GLES30.glUniform2f(blurTexelStepLoc, 0.0f, 1.0f / targetH.toFloat())
        }
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun maybeUploadCurveRamp(look: LookParams): Boolean {
        if (curveTexId == 0) return false
        val last = lastCurve
        if (last != null && last.size == 4 &&
            last[0].contentEquals(look.curveLuma) &&
            last[1].contentEquals(look.curveRed) &&
            last[2].contentEquals(look.curveGreen) &&
            last[3].contentEquals(look.curveBlue)
        ) {
            return true
        }
        lastCurve = arrayOf(
            look.curveLuma.copyOf(), look.curveRed.copyOf(),
            look.curveGreen.copyOf(), look.curveBlue.copyOf()
        )
        if (look.isCurveIdentity()) return true
        val bytes = ToneCurveMath.bakeCurveRampBytes(
            look.curveLuma, look.curveRed, look.curveGreen, look.curveBlue
        )
        curveRampBytes.position(0)
        curveRampBytes.put(bytes)
        curveRampBytes.position(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, curveTexId)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexSubImage2D(
            GLES30.GL_TEXTURE_2D, 0, 0, 0, ToneCurveMath.RAMP_SIZE, 1,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, curveRampBytes
        )
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return true
    }

    /** Stage the 8 HSL bands into the preallocated vec3-array buffer. */
    private fun fillHslUniform(look: LookParams) {
        for (i in 0 until 8) {
            hslUniform[i * 3] = look.hslHue.getOrElse(i) { 0f }.coerceIn(-1f, 1f)
            hslUniform[i * 3 + 1] = look.hslSat.getOrElse(i) { 0f }.coerceIn(-1f, 1f)
            hslUniform[i * 3 + 2] = look.hslLum.getOrElse(i) { 0f }.coerceIn(-1f, 1f)
        }
    }

    /**
     * Every ~6th frame, re-run the composite into a tiny FBO and read it back so the
     * editor's histogram reflects the graded image at ~10 fps. Runs on the GL render
     * thread; delivery is posted to main. (Called before the VAO is unbound.)
     */
    private fun sampleHistogramFrame(vaoBound: Boolean) {
        if (!histogramEnabled || histFbo == 0) return
        if (++histFrameId % HIST_SAMPLE_EVERY != 0) return
        val buffer = histPixels ?: return

        if (!vaoBound) GLES30.glBindVertexArray(vaoId)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, histFbo)
        GLES30.glViewport(0, 0, HIST_W, HIST_H)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        if (!vaoBound) GLES30.glBindVertexArray(0)

        buffer.position(0)
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
        GLES30.glReadPixels(0, 0, HIST_W, HIST_H, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buffer)
        buffer.position(0)
        // Double-buffered, zero-allocation delivery: the GL thread writes the
        // inactive slot while the main thread bins the published one (the view
        // copies into its own bin arrays synchronously, but two slots keep the
        // contract safe for any future async consumer).
        val write = histWrite xor 1
        var target = histBuffers[write]
        if (target == null) {
            target = ByteArray(HIST_W * HIST_H * 4)
            histBuffers[write] = target
        }
        buffer.get(target)
        histPublished = write
        histWrite = write
        if (onHistogramFrame != null) mainHandler.post(histDeliver)
    }

    private fun setupHistogramTarget() {
        if (histFbo != 0) return
        val pair = createFboWithTexture(HIST_W, HIST_H)
        histFbo = pair.first
        histTex = pair.second
        histPixels = ByteBuffer
            .allocateDirect(HIST_W * HIST_H * 4)
            .order(ByteOrder.nativeOrder())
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

        blurProgram = linkProgram(BLUR_VERTEX_SHADER, BLUR_FRAGMENT_SHADER)
        blurInputTexLoc = GLES30.glGetUniformLocation(blurProgram, "uInputTex")
        blurTexelStepLoc = GLES30.glGetUniformLocation(blurProgram, "uTexelStep")

        compositeProgram = linkProgram(CAMERA_VERTEX_SHADER, COMPOSITE_FRAGMENT_SHADER)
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

    private fun setupCurveTexture() {
        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        curveTexId = textures[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, curveTexId)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
            ToneCurveMath.RAMP_SIZE, 1, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, curveRampBytes
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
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
        val pairA = createFboWithTexture(width, height, preferFloat = true)
        fboA = pairA.first
        texA = pairA.second

        val pairB = createFboWithTexture(width, height, preferFloat = true)
        fboB = pairB.first
        texB = pairB.second

        val midA = createFboWithTexture(glowMidWidth, glowMidHeight, preferFloat = true)
        fboMidA = midA.first
        texMidA = midA.second

        val midB = createFboWithTexture(glowMidWidth, glowMidHeight, preferFloat = true)
        fboMidB = midB.first
        texMidB = midB.second

        val wideA = createFboWithTexture(glowWideWidth, glowWideHeight, preferFloat = true)
        fboWideA = wideA.first
        texWideA = wideA.second

        val wideB = createFboWithTexture(glowWideWidth, glowWideHeight, preferFloat = true)
        fboWideB = wideB.first
        texWideB = wideB.second

        // Low-frequency ping-pong pair for the tone-matched clarity stage.
        val pairC = createFboWithTexture(clarityWidth, clarityHeight, preferFloat = true)
        fboC = pairC.first
        texC = pairC.second

        val pairD = createFboWithTexture(clarityWidth, clarityHeight, preferFloat = true)
        fboD = pairD.first
        texD = pairD.second
    }

    private fun createFboWithTexture(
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
            // Clear stale GL errors before probing RGBA16F render target support.
            while (GLES30.glGetError() != GLES30.GL_NO_ERROR) { /* drain */ }
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D,
                0,
                GLES30.GL_RGBA16F,
                width,
                height,
                0,
                GLES30.GL_RGBA,
                GLES30.GL_HALF_FLOAT,
                null
            )
            if (GLES30.glGetError() == GLES30.GL_NO_ERROR) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
                GLES30.glFramebufferTexture2D(
                    GLES30.GL_FRAMEBUFFER,
                    GLES30.GL_COLOR_ATTACHMENT0,
                    GLES30.GL_TEXTURE_2D,
                    tex,
                    0
                )
                complete = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) ==
                    GLES30.GL_FRAMEBUFFER_COMPLETE
            }
        }

        if (!complete) {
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
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return fbo to tex
    }

    private fun deleteQuarterResFbos() {
        val fbos = intArrayOf(fboA, fboB, fboMidA, fboMidB, fboWideA, fboWideB, fboC, fboD)
            .filter { it != 0 }.toIntArray()
        if (fbos.isNotEmpty()) GLES30.glDeleteFramebuffers(fbos.size, fbos, 0)
        val texs = intArrayOf(texA, texB, texMidA, texMidB, texWideA, texWideB, texC, texD)
            .filter { it != 0 }.toIntArray()
        if (texs.isNotEmpty()) GLES30.glDeleteTextures(texs.size, texs, 0)
        fboA = 0; texA = 0
        fboB = 0; texB = 0
        fboMidA = 0; texMidA = 0
        fboMidB = 0; texMidB = 0
        fboWideA = 0; texWideA = 0
        fboWideB = 0; texWideB = 0
        fboC = 0; texC = 0
        fboD = 0; texD = 0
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
        if (curveTexId != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(curveTexId), 0)
            curveTexId = 0
        }
        if (histFbo != 0) {
            GLES30.glDeleteFramebuffers(1, intArrayOf(histFbo), 0)
            histFbo = 0
        }
        if (histTex != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(histTex), 0)
            histTex = 0
        }
        histPixels = null
        histBuffers[0] = null
        histBuffers[1] = null
        histWrite = 0
        histPublished = 0
        lastDrawnLook = null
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
        private const val HIST_W = 96
        private const val HIST_H = 64
        private const val HIST_SAMPLE_EVERY = 6
        /** Shared blur reference short edge so live viewfinder and 12MP baker have 1:1 spread. */
        internal const val GLOW_REFERENCE_SHORT_EDGE = 360

        internal fun computeReferenceSize(
            width: Int,
            height: Int,
            referenceShortEdge: Int
        ): Pair<Int, Int> {
            val shortEdge = minOf(width, height).coerceAtLeast(1)
            val ref = referenceShortEdge.coerceAtMost(shortEdge).coerceAtLeast(1)
            return if (width <= height) {
                ref to maxOf(1, (ref.toLong() * height / width).toInt())
            } else {
                maxOf(1, (ref.toLong() * width / height).toInt()) to ref
            }
        }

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
uniform float uThresholdOn;
uniform float uExposureEv;
uniform float uBrightness;
uniform float uContrast;
uniform float uHighlights;
uniform float uShadows;
uniform float uWarmth;
uniform float uWhites;
uniform float uBlacks;
uniform float uTint;
uniform float uDehaze;
uniform float uPushPull;

out vec4 fragColor;

const vec3 LUMA_W = vec3(0.2126, 0.7152, 0.0722);

vec3 applyBasicTone(vec3 c) {
    float effExposureEv = uExposureEv + uPushPull * 0.35;
    float effContrast = uContrast * (1.0 + uPushPull * 0.14);
    c *= exp2(effExposureEv);
    c += uBrightness;
    c.r *= (1.0 + uWarmth * 0.15);
    c.b *= (1.0 - uWarmth * 0.15);
    if (abs(uTint) > 0.001) {
        c.r *= (1.0 + uTint * 0.07);
        c.b *= (1.0 + uTint * 0.07);
        c.g *= (1.0 - uTint * 0.14);
    }
    c = (c - 0.5) * effContrast + 0.5;
    float toneLuma = dot(clamp(c, 0.0, 1.0), LUMA_W);
    float hiMask = smoothstep(0.5, 1.0, toneLuma);
    float shMask = 1.0 - smoothstep(0.0, 0.5, toneLuma);
    c += c * (uHighlights * 0.35 * hiMask + uShadows * 0.45 * shMask);
    c = clamp(c, 0.0, 1.0);
    if (abs(uWhites) > 0.001) {
        c += vec3(uWhites * 0.35) * smoothstep(0.5, 1.0, toneLuma);
    }
    if (abs(uBlacks) > 0.001) {
        float wbLuma = dot(clamp(c, 0.0, 1.0), LUMA_W);
        c += vec3(uBlacks * 0.35) * (1.0 - smoothstep(0.0, 0.5, wbLuma));
    }
    if (abs(uDehaze) > 0.001) {
        float dhLuma = dot(clamp(c, 0.0, 1.0), LUMA_W);
        float veil = 1.0 - smoothstep(0.0, 0.65, dhLuma);
        c = c * (1.0 + uDehaze * 0.25 * veil) - uDehaze * 0.10 * veil;
        c = clamp(c, 0.0, 1.0);
    }
    return c;
}

void main() {
    vec3 rgb = texture(uCameraTex, vCameraUv).rgb;
    if (uThresholdOn < 0.5) {
        // Tone-matched low-frequency field for Clarity: on a uniform wall with
        // any tone shift, (baseColor - lowFreq) == 0.0 exactly.
        fragColor = vec4(applyBasicTone(rgb), 1.0);
        return;
    }
    // Exposure-adjusted linear-space HDR highlight energy (no quartic suppression).
    float effExposureEv = uExposureEv + uPushPull * 0.35;
    vec3 exposed = max(rgb * exp2(effExposureEv), vec3(0.0));
    vec3 lin = pow(exposed, vec3(2.2));
    float luma = dot(lin, LUMA_W);
    float knee = smoothstep(0.30, 0.90, luma);
    fragColor = vec4(lin * knee, 1.0);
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
uniform sampler2D uHalationMidTex;
uniform sampler2D uHalationWideTex;
uniform highp sampler3D uLutTex;
uniform highp float uLutSize;

uniform float uIntensity;
uniform float uGrain;
uniform float uHalation;
uniform float uVignette;
uniform highp float uTime;

// RAW tone controls (a classic Basic-panel stage) applied BEFORE halation + LUT,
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

// Full grading suite (LUT tab: Cube / Curve / Color / HSL). Every stage
// is guarded by a neutral check, so untouched presets cost zero shader work.
uniform float uWhites;
uniform float uBlacks;
uniform float uTint;
uniform float uDehaze;
uniform float uClarity;
uniform sampler2D uLowFreqTex;
uniform sampler2D uCurveTex;
uniform float uCurveActive;
uniform float uVibrance;
uniform float uSaturation;
uniform highp vec3 uHsl[8];
uniform float uHslActive;
uniform float uSplitShadowHue;
uniform float uSplitShadowSat;
uniform float uSplitHighlightHue;
uniform float uSplitHighlightSat;
uniform float uSplitBalance;
uniform float uSplitActive;
uniform float uGrainClump;
uniform float uHalationContrast;
uniform float uPaperDmaxTint;
uniform float uCornerSoftness;
uniform float uPushPull;
uniform float uBeforeAfterBypass;
uniform float uCompareSplitX;
// Viewfinder framing mask in screen uv: (x0,y0,x1,y1). Disabled when the rect
// is degenerate (unset default vec4(0) or the baker's explicit vec4(-1) bind),
// so baked/exported pixels are never masked.
uniform vec4 uAspectRect;
// Frame pixel-shape correction (w/minSide, h/minSide; one component always 1).
// Grain lattices multiply uv by this so silver-halide cells are SQUARE in pixel
// space: coarseness reads identical at 4:3, 3:2, 16:9, 1:1 and 65:24, portrait or
// landscape, instead of smearing rectangular at non-square frames.
uniform highp vec2 uPixelScale;

out vec4 fragColor;

const vec3 LUMA_W = vec3(0.2126, 0.7152, 0.0722);

highp float hash12(highp vec2 p) {
    highp vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

float rgbHue(vec3 c) {
    float mx = max(c.r, max(c.g, c.b));
    float mn = min(c.r, min(c.g, c.b));
    float d = mx - mn;
    if (d < 1e-5) return -1.0;
    float h;
    if (mx == c.r) h = mod((c.g - c.b) / d, 6.0);
    else if (mx == c.g) h = (c.b - c.r) / d + 2.0;
    else h = (c.r - c.g) / d + 4.0;
    return h * 60.0;
}

vec3 hueToRgb(float hueDeg) {
    // hue 0..360 -> unit rgb hex cone (s==1, v==1 support function), same
    // convention as rgbHue above: 0=red, 120=green, 240=blue.
    vec3 k = mod(vec3(0.0, 4.0, 2.0) + hueDeg / 60.0, 6.0);
    return clamp(abs(k - 3.0) - 1.0, 0.0, 1.0);
}

vec3 hsv2rgb(vec3 hsv) {
    // hsv: hue degrees, sat 0..1, val 0..1.
    return hsv.z * mix(vec3(1.0), hueToRgb(hsv.x), hsv.y);
}

float curveCoord(float v) {
    // Texel-center u for the 256x1 ramp: texel i centers (i+0.5)/256, value i/255.
    return (clamp(v, 0.0, 1.0) * 255.0 + 0.5) / 256.0;
}

// Viewfinder-only aspect framing: pure black outside the active crop rect with a
// ~1px #33FFFFFF hairline just inside its edge. Degenerate rects (default/baker
// sentinel) pass the pixel through untouched, keeping exports unmasked.
vec4 aspectFrame(vec4 color, vec2 uv) {
    if (uAspectRect.z <= uAspectRect.x || uAspectRect.w <= uAspectRect.y) {
        return color;
    }
    bool insideX = uv.x >= uAspectRect.x && uv.x <= uAspectRect.z;
    bool insideY = uv.y >= uAspectRect.y && uv.y <= uAspectRect.w;
    if (!insideX || !insideY) return vec4(0.0, 0.0, 0.0, 1.0);
    float dEdge = min(
        min(uv.x - uAspectRect.x, uAspectRect.z - uv.x),
        min(uv.y - uAspectRect.y, uAspectRect.w - uv.y)
    );
    float hair = max(fwidth(uv.x), fwidth(uv.y)) * 1.5;
    if (dEdge < hair) return vec4(0.2, 0.2, 0.2, 1.0);
    return color;
}

void main() {
    // --- 0) Before/After comparison: long-press on the viewfinder shows the raw frame.
    if (uBeforeAfterBypass > 0.5) {
        fragColor = aspectFrame(
            vec4(clamp(texture(uCameraTex, vCameraUv).rgb, 0.0, 1.0), 1.0), vScreenUv);
        return;
    }

    // --- 0b) Coupled push/pull chemistry: one dial drives the whole develop recipe
    //         the way a lab change would — speed, midtone slope, emulsion coarseness,
    //         shoulder tightness. At 0 every effective value equals its raw uniform,
    //         so the neutral path is bit-identical to the pre-push/pull build.
    float effExposureEv = uExposureEv + uPushPull * 0.35;
    float effContrast = uContrast * (1.0 + uPushPull * 0.14);
    float effGrainSize = uGrainSize * (1.0 + max(uPushPull, 0.0) * 0.25);
    float effGrain = uGrain + max(uPushPull, 0.0) * 0.05;
    float effRolloff = uHighlightRolloff * (1.0 + uPushPull * 0.18);

    // --- 0c) DaVinci-style split wipe input: capture the untouched frame BEFORE
    //         any optics/tone/LUT math so the left of the divider can output it
    //         verbatim at the end. uCompareSplitX < 0 disables the wipe entirely
    //         (the export baker always runs disabled; the sample is skipped, so
    //         the neutral path costs zero extra texture fetches).
    vec3 rawFrame;
    if (uCompareSplitX >= 0.0) {
        rawFrame = texture(uCameraTex, vCameraUv).rgb;
    }

    // --- 1) Lens input: edge-weighted radial chromatic aberration (R/B split, sharp center).
    vec3 baseColor;
    if (uChromaAberration > 0.001) {
        // Pixel-isotropic radial split: distance measured in SQUARE pixels via
        // uPixelScale (portrait vs landscape identical fringe geometry),
        // renormalized so the frame-corner strength matches the pre-correction
        // uv-space look (|d| ~ 0.707), and divided back out so the offset is
        // equal in PIXELS along both axes.
        vec2 dRaw = (vScreenUv - 0.5) * uPixelScale;
        float cornerLen = max(0.5 * length(uPixelScale), 1e-4);
        vec2 d = dRaw * (0.7071 / cornerLen);
        vec2 caOff = d * dot(d, d) * uChromaAberration * 0.018 / uPixelScale;
        baseColor.r = texture(uCameraTex, vCameraUv + caOff).r;
        baseColor.g = texture(uCameraTex, vCameraUv).g;
        baseColor.b = texture(uCameraTex, vCameraUv - caOff).b;
    } else {
        baseColor = texture(uCameraTex, vCameraUv).rgb;
    }

    // --- 1b) Vintage glass softness: 4-tap frame-percentage UV blend so 12MP
    //         bakes and live viewfinder match identically above Nyquist.
    if (uLensSoftness > 0.001) {
        vec2 scD = vScreenUv - 0.5;
        float csScale = mix(1.0, min(dot(scD, scD) * 4.5, 1.0), uCornerSoftness);
        highp vec2 soft = (vec2(0.0028) / uPixelScale) * csScale;
        vec3 softSum = texture(uCameraTex, vCameraUv + vec2(soft.x, 0.0)).rgb
            + texture(uCameraTex, vCameraUv - vec2(soft.x, 0.0)).rgb
            + texture(uCameraTex, vCameraUv + vec2(0.0, soft.y)).rgb
            + texture(uCameraTex, vCameraUv - vec2(0.0, soft.y)).rgb;
        baseColor = mix(baseColor, softSum * 0.25, uLensSoftness * 0.85);
    }

    // --- 2) Basic tone: Exposure -> Brightness -> Warmth/Tint -> Contrast ->
    //        Highlights/Shadows -> Whites/Blacks -> Dehaze -> Clarity.
    baseColor *= exp2(effExposureEv);
    baseColor += uBrightness;
    baseColor.r *= (1.0 + uWarmth * 0.15);
    baseColor.b *= (1.0 - uWarmth * 0.15);
    if (abs(uTint) > 0.001) {
        baseColor.r *= (1.0 + uTint * 0.07);
        baseColor.b *= (1.0 + uTint * 0.07);
        baseColor.g *= (1.0 - uTint * 0.14);
    }
    baseColor = (baseColor - 0.5) * effContrast + 0.5;
    float toneLuma = dot(clamp(baseColor, 0.0, 1.0), LUMA_W);
    float hiMask = smoothstep(0.5, 1.0, toneLuma);
    float shMask = 1.0 - smoothstep(0.0, 0.5, toneLuma);
    baseColor += baseColor * (uHighlights * 0.35 * hiMask + uShadows * 0.45 * shMask);
    baseColor = clamp(baseColor, 0.0, 1.0);

    if (abs(uWhites) > 0.001) {
        baseColor += vec3(uWhites * 0.35) * smoothstep(0.5, 1.0, toneLuma);
    }
    if (abs(uBlacks) > 0.001) {
        float wbLuma = dot(clamp(baseColor, 0.0, 1.0), LUMA_W);
        baseColor += vec3(uBlacks * 0.35) * (1.0 - smoothstep(0.0, 0.5, wbLuma));
    }

    if (abs(uDehaze) > 0.001) {
        float dhLuma = dot(clamp(baseColor, 0.0, 1.0), LUMA_W);
        float veil = 1.0 - smoothstep(0.0, 0.65, dhLuma);
        baseColor = baseColor * (1.0 + uDehaze * 0.25 * veil) - uDehaze * 0.10 * veil;
        baseColor = clamp(baseColor, 0.0, 1.0);
    }

    if (abs(uClarity) > 0.001) {
        vec3 lowFreq = texture(uLowFreqTex, vScreenUv).rgb;
        float clLuma = dot(clamp(baseColor, 0.0, 1.0), LUMA_W);
        float midMask = 4.0 * clLuma * (1.0 - clLuma);
        baseColor += (baseColor - lowFreq) * (uClarity * 0.90 * midMask);
        baseColor = clamp(baseColor, 0.0, 1.0);
    }

    // --- 2a''') Pushed shadow-toe tint drift (photochemical olive-cool cast on pushes).
    if (uPushPull > 0.001) {
        float ppLuma = dot(clamp(baseColor, 0.0, 1.0), LUMA_W);
        float ppToe = 1.0 - smoothstep(0.0, 0.4, ppLuma);
        baseColor += vec3(-0.032, 0.022, -0.012) * uPushPull * ppToe;
    }

    // --- 2b) Tone curve from the CPU-baked 256x1 ramp (r=luma, g=red, b=green, a=blue):
    //         per-channel splines first, then the luma curve as a hue-preserving gain.
    if (uCurveActive > 0.5) {
        baseColor.r = texture(uCurveTex, vec2(curveCoord(baseColor.r), 0.5)).g;
        baseColor.g = texture(uCurveTex, vec2(curveCoord(baseColor.g), 0.5)).b;
        baseColor.b = texture(uCurveTex, vec2(curveCoord(baseColor.b), 0.5)).a;
        float curLuma = max(dot(baseColor, LUMA_W), 1e-4);
        float curvedLuma = texture(uCurveTex, vec2(curveCoord(curLuma), 0.5)).r;
        baseColor *= curvedLuma / curLuma;
        baseColor = clamp(baseColor, 0.0, 1.0);
    }

    // --- 3) Linear-space HDR glow from the 3-level blur pyramid (L0/L1/L2):
    //        all sampled strictly at vScreenUv — smooth radial spread reaching
    //        ~3.5-6% of frame width with zero detached diagonal ghost taps.
    vec3 baseLin = pow(max(baseColor, vec3(0.0)), vec3(2.2));
    if (uHalation > 0.001 || uBloom > 0.001) {
        vec3 glow0 = texture(uHalationTex, vScreenUv).rgb;
        vec3 glow1 = texture(uHalationMidTex, vScreenUv).rgb;
        vec3 glow2 = texture(uHalationWideTex, vScreenUv).rgb;
        vec3 haloCore = glow0 * 0.55 + glow1 * 0.45;
        vec3 haloWide = glow1 * 0.40 + glow2 * 0.60;
        float glowBaseLuma = dot(clamp(baseColor, 0.0, 1.0), LUMA_W);
        // Gentle roll-off preserves glowing core on bright sources instead of zeroing self-glow.
        float scatter = mix(1.0, 0.35, smoothstep(0.65, 1.0, glowBaseLuma));
        if (uHalation > 0.001 && uHalationContrast > 0.001) {
            float edgeDiff = clamp((dot(haloCore, LUMA_W) - dot(baseLin, LUMA_W)) * 2.5 + 0.15, 0.0, 1.0);
            float haloGate = mix(1.0, edgeDiff, uHalationContrast);
            baseLin += haloCore * vec3(1.0, 0.24, 0.04) * (uHalation * 1.45 * haloGate * scatter);
            baseLin += haloWide * vec3(0.95, 0.10, 0.03) * (uHalation * (0.45 + uHalationContrast * 0.95) * scatter);
        } else if (uHalation > 0.001) {
            baseLin += (haloCore * 0.65 + haloWide * 0.55) * vec3(1.0, 0.24, 0.04) * (uHalation * 1.45 * scatter);
        }
        if (uBloom > 0.001) {
            baseLin += (glow0 * 0.35 + glow1 * 0.35 + glow2 * 0.30) * (uBloom * 0.65 * scatter);
        }
    }

    // --- 3b) Filmic highlight shoulder (strictly compressing, C1-continuous at 0.65):
    //         operates on unclamped HDR headroom above 0.65 BEFORE final [0,1] clamp
    //         and 3D LUT so bright areas roll off smoothly instead of clipping.
    vec3 preRolloff = pow(max(baseLin, vec3(0.0)), vec3(1.0 / 2.2));
    if (effRolloff > 0.001) {
        float shoulderLuma = dot(preRolloff, LUMA_W);
        if (shoulderLuma > 0.65) {
            float excess = shoulderLuma - 0.65;
            float a = effRolloff * 0.85;
            float compressed = excess / (1.0 + 2.0 * a * excess);
            float targetLuma = 0.65 + compressed;
            preRolloff *= targetLuma / max(shoulderLuma, 1e-4);
            float delta = shoulderLuma - targetLuma;
            preRolloff += vec3(0.008, 0.003, 0.0) * min(delta * 0.35, delta * 0.25);
        }
    }
    baseColor = clamp(preRolloff, 0.0, 1.0);

    // --- 4) Color science: 3D LUT lookup mixed by intensity.
    highp float scale = (uLutSize - 1.0) / uLutSize;
    highp float offset = 0.5 / uLutSize;
    highp vec3 lutCoord = clamp(baseColor, 0.0, 1.0) * scale + offset;
    vec3 graded = texture(uLutTex, lutCoord).rgb;
    vec3 color = mix(baseColor, graded, uIntensity);

    // --- 4b) Color suite AFTER the LUT (presence, color and split-toning):
    //         skin-safe vibrance -> global saturation -> normalized luminance-preserving
    //         8-band HSL -> split toning as luma-neutral additive casts.
    if (abs(uVibrance) > 0.001) {
        float mx = max(color.r, max(color.g, color.b));
        float mn = min(color.r, min(color.g, color.b));
        float sat = mx - mn;
        float vibLuma = dot(clamp(color, 0.0, 1.0), LUMA_W);
        float hue = rgbHue(color);
        float skin = (1.0 - smoothstep(0.0, 26.0, abs(hue - 28.0)))
            * smoothstep(0.08, 0.20, sat) * (1.0 - smoothstep(0.45, 0.75, sat));
        float gain = uVibrance * (1.0 - smoothstep(0.1, 0.6, sat) * 0.85) * (1.0 - 0.55 * skin);
        color = mix(vec3(vibLuma), color, clamp(1.0 + gain, 0.0, 2.2));
    }

    if (abs(uSaturation - 1.0) > 0.001) {
        float satLuma = dot(clamp(color, 0.0, 1.0), LUMA_W);
        color = mix(vec3(satLuma), color, uSaturation);
    }

    if (uHslActive > 0.5) {
        float hue = rgbHue(color);
        if (hue >= 0.0) {
            float origLuma = dot(clamp(color, 0.0, 1.0), LUMA_W);
            float mx = max(color.r, max(color.g, color.b));
            float mn = min(color.r, min(color.g, color.b));
            float chroma = mx - mn;
            float wArr[8];
            float wSum = 0.0;
            for (int i = 0; i < 8; i++) {
                float center = float(i) * 45.0;
                float dist = abs(hue - center);
                dist = min(dist, 360.0 - dist);
                float w = 1.0 - smoothstep(15.0, 37.5, dist);
                wArr[i] = w;
                wSum += w;
            }
            float invWSum = wSum > 1.0 ? (1.0 / wSum) : 1.0;
            float hueShift = 0.0;
            float satMul = 1.0;
            float lumShift = 0.0;
            for (int i = 0; i < 8; i++) {
                float wn = wArr[i] * invWSum;
                hueShift += uHsl[i].x * 30.0 * wn;
                satMul += uHsl[i].y * wn;
                lumShift += uHsl[i].z * 0.30 * wn;
            }
            float s = chroma / max(mx, 1e-4);
            float newHue = mod(hue + hueShift, 360.0);
            float newS = clamp(s * clamp(satMul, 0.0, 2.5), 0.0, 1.0);
            vec3 shifted = hsv2rgb(vec3(newHue, newS, mx));
            // Preserve perceptual luminance under hue/sat shifts, then apply requested lumShift.
            float shiftedLuma = max(dot(shifted, LUMA_W), 1e-4);
            float targetLuma = clamp(origLuma * (1.0 + lumShift), 0.0, 1.0);
            color = clamp(shifted * (targetLuma / shiftedLuma), 0.0, 1.0);
        }
    }

    if (uSplitActive > 0.5) {
        float splitLuma = dot(clamp(color, 0.0, 1.0), LUMA_W);
        float bal = uSplitBalance * 0.20;
        float shMask = 1.0 - smoothstep(0.25 - bal, 0.60 - bal, splitLuma);
        float hiMask = smoothstep(0.40 + bal, 0.75 + bal, splitLuma);
        if (uSplitShadowSat > 0.001) {
            vec3 shTint = hsv2rgb(vec3(uSplitShadowHue, 1.0, 1.0)) * uSplitShadowSat;
            vec3 shCast = shTint - vec3(dot(shTint, LUMA_W));
            color += shCast * shMask * 0.55;
        }
        if (uSplitHighlightSat > 0.001) {
            vec3 hiTint = hsv2rgb(vec3(uSplitHighlightHue, 1.0, 1.0)) * uSplitHighlightSat;
            vec3 hiCast = hiTint - vec3(dot(hiTint, LUMA_W));
            color += hiCast * hiMask * 0.55;
        }
        color = clamp(color, 0.0, 1.0);
    }

    // --- 5) Emulsion finish: luminance-weighted organic grain (cell floor >= ~1px
    //        on 1080w previews) + independent shadow-weighted silver-halide clumping.
    if (effGrain > 0.001 || uGrainClump > 0.001) {
        float grainLuma = dot(clamp(color, 0.0, 1.0), LUMA_W);
        float delta = 0.0;
        if (effGrain > 0.001) {
            highp vec2 grainCell = floor(vScreenUv * uPixelScale * (520.0 / effGrainSize));
            highp float n = hash12(grainCell + fract(uTime) * 257.0) - 0.5;
            float grainWeight = 0.25 + 3.0 * grainLuma * (1.0 - grainLuma);
            delta += n * effGrain * grainWeight * 0.48;
        }
        if (uGrainClump > 0.001) {
            // Un-nested from grainWeight toe suppression: strongest in shadows (luma 0.0-0.2).
            highp vec2 clumpCell = floor(vScreenUv * uPixelScale * (210.0 / effGrainSize));
            highp float nc = hash12(
                clumpCell + vec2(31.7, 57.1) + fract(uTime) * 91.0) - 0.5;
            float shadowBias = 1.0 - smoothstep(0.0, 0.65, grainLuma);
            float clumpAmp = max(effGrain, 0.16) * (0.25 + 0.75 * shadowBias * shadowBias);
            delta += nc * uGrainClump * clumpAmp * 0.42;
        }
        color += vec3(delta);
    }

    // --- 5b) RGB dye-cloud grain: per-channel silver-halide speckle (C-41 blue
    //         layer coarsest, green finest), clustered in midtones + shadows like
    //         a scanned color negative instead of uniform monochrome static.
    if (uColorGrain > 0.001) {
        highp vec2 dyeCell = floor(vScreenUv * uPixelScale * (500.0 / effGrainSize));
        highp float dyeSeed = fract(uTime) * 257.0;
        highp float nr = hash12(dyeCell + dyeSeed + vec2(0.0, 0.0)) - 0.5;
        highp float ng = hash12(dyeCell + dyeSeed + vec2(31.7, 11.3)) - 0.5;
        highp float nb = hash12(dyeCell + dyeSeed + vec2(57.1, 91.7)) - 0.5;
        float dyeLuma = dot(clamp(color, 0.0, 1.0), LUMA_W);
        float dyeWeight = 0.30 + 2.0 * dyeLuma * (1.0 - dyeLuma) + 0.55 * (1.0 - dyeLuma);
        color += vec3(nr, ng * 0.55, nb * (1.25 + (1.0 - dyeLuma) * 0.5))
            * uColorGrain * dyeWeight * 0.32;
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

    // --- 5d) Print black floor: toe-only lift below ~0.30 luma with a faint warm fog.
    if (uBlackFloor > 0.001) {
        float floorLuma = dot(clamp(color, 0.0, 1.0), LUMA_W);
        float toe = 1.0 - smoothstep(0.0, 0.30, floorLuma);
        color += vec3(1.0, 0.985, 0.965) * (uBlackFloor * 0.15 * toe * toe);
    }

    // uFade: legible matte floor (black -> ~0.16, white -> ~0.92).
    // uPaperDmaxTint: fiber print cool/olive shadow toe (under 0.35 luma).
    if (uFade > 0.001 || uPaperDmaxTint > 0.001) {
        float dmaxLuma = dot(clamp(color, 0.0, 1.0), LUMA_W);
        vec3 dmaxFloor = vec3(0.060, 0.075, 0.088)
            * uPaperDmaxTint * (1.0 - smoothstep(0.0, 0.35, dmaxLuma));
        color = color * (1.0 - uFade * 0.24) + (uFade * 0.16) + dmaxFloor;
    }

    // Corner darkening with uCornerSoftness-driven cat-eye eccentricity: the horizontal
    // squeeze + r^4 term makes extreme corners fall faster than mid-edges, the way a
    // barrel-lens vignette actually looks instead of a symmetric digital falloff.
    if (uVignette > 0.001) {
        // Aspect-corrected radial falloff: (vScreenUv - 0.5) is scaled into
        // square-pixel space (uPixelScale) so the vignette is a physical circle
        // — identical geometry for portrait vs landscape exports — and
        // normalized by the frame corner (nd = 1.0 at corners) so the corner
        // strength keeps the exact pre-correction feel on square frames
        // (nd then equals the old distSq / 0.5, i.e. a mathematical no-op at
        // uPixelScale = (1, 1)).
        vec2 centered = (vScreenUv - 0.5) * uPixelScale * vec2(
            mix(1.0, 1.12, uCornerSoftness),
            mix(1.0, 0.92, uCornerSoftness)
        );
        float cornerSq = max(0.25 * dot(uPixelScale, uPixelScale), 1e-4);
        float nd = dot(centered, centered) / cornerSq;
        float vigFall = nd * uVignette * 1.2
            + uCornerSoftness * nd * nd * 0.45;
        float vig = clamp(1.0 - vigFall, 0.0, 1.0);
        color *= vig;
    }

    // --- 8) Output. With the split wipe active, everything left of the divider
    //         shows the pristine source frame (no grading, LUT, grain, fade or
    //         vignette); everything right shows the fully graded result.
    if (uCompareSplitX >= 0.0 && vScreenUv.x < uCompareSplitX) {
        fragColor = aspectFrame(vec4(clamp(rawFrame, 0.0, 1.0), 1.0), vScreenUv);
    } else {
        fragColor = aspectFrame(vec4(clamp(color, 0.0, 1.0), 1.0), vScreenUv);
    }
}
"""

        internal val COMPOSITE_FRAGMENT_SHADER = compositeFragment(EXT_EXTERNAL, SAMPLER_EXTERNAL)
        internal val COMPOSITE_FRAGMENT_BAKER_SHADER = compositeFragment("", SAMPLER_2D)
    }
}
