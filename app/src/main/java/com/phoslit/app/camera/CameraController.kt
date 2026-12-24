package com.phoslit.app.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import com.phoslit.app.core.AspectRatio
import com.phoslit.app.core.CaptureMode
import com.phoslit.app.core.CubeLut
import com.phoslit.app.core.LookParams
import com.phoslit.app.core.RawEncoder
import com.phoslit.app.gl.OffscreenFilmBaker
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.abs
import kotlin.math.roundToInt

data class RawLensInfo(
    val cameraId: String,
    val label: String,
    val focalLengthMm: Float,
    /** 35mm-equivalent focal length, used to derive relative zoom magnification. */
    val equivalentFocalMm: Float,
    /** Optical magnification of this lens relative to the device's ~24mm main camera. */
    val nativeMagnification: Float,
    val supportsRaw: Boolean,
    val zoomMin: Float,
    val zoomMax: Float
)

/** One tappable zoom step: a physical lens plus the digital/hybrid ratio on top. */
data class ZoomStep(
    val label: String,
    val cameraId: String,
    val zoomRatio: Float,
    /** Total magnification vs the main camera (native x digital). */
    val totalMagnification: Float,
    val optical: Boolean
)

/** Runtime hardware capability snapshot so the UI can adapt to any Android device. */
data class DeviceProfile(
    val deviceSummary: String,
    val isS24Ultra: Boolean,
    val hasAnyRawCapability: Boolean,
    val hasAnyBackCamera: Boolean
)

class CameraController(
    private val context: Context,
    private val rawEncoder: RawEncoder,
    /**
     * Reports each saved artifact. [detail] carries the human-readable failure
     * reason (e.g. why an offscreen film bake aborted) so the UI is never silent.
     */
    private val onCaptureSaved: ((fileName: String, success: Boolean, detail: String?) -> Unit)? = null,
    private val onTelemetryUpdated: ((iso: Int?, exposureTimeNs: Long?) -> Unit)? = null
) {

    private data class PendingResult(
        val result: TotalCaptureResult,
        val look: LookParams?,
        val cameraId: String,
        val characteristics: CameraCharacteristics,
        val aspectRatio: AspectRatio
    )

    /** Per-still metadata registered at capture-completion, consumed by the JPEG stream
     *  so RAW, film bake, and sidecar all share one SENSOR_TIMESTAMP base filename. */
    private class PendingStill(
        val look: LookParams,
        val lut: CubeLut,
        val rotationDegrees: Int,
        val sensorTimestampMs: Long,
        val aspectRatio: AspectRatio
    )

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private val bgThread = HandlerThread("phosLitCameraBg").apply { start() }
    private val bgHandler = Handler(bgThread.looper)
    private val bgExecutor = Executor { command -> bgHandler.post(command) }

    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "phosLitDngWriter").apply { isDaemon = false }
    }

    private val correlationLock = Any()
    private val pendingImages = LinkedHashMap<Long, Image>()
    private val pendingResults = LinkedHashMap<Long, PendingResult>()
    // Still-capture bookkeeping for the dual RAW + JPEG stream.
    private val pendingStills = LinkedHashMap<Long, PendingStill>()
    private val stashedJpegs = LinkedHashMap<Long, ByteArray>()

    @Volatile
    private var cameraDevice: CameraDevice? = null

    @Volatile
    private var captureSession: CameraCaptureSession? = null

    @Volatile
    private var rawReader: ImageReader? = null

    @Volatile
    private var jpegReader: ImageReader? = null

    /** True while the active capture session actually includes the JPEG surface. */
    @Volatile
    private var jpegSurfaceInSession = false

    /** True while the active capture session actually includes the RAW_SURFACE. */
    @Volatile
    private var rawSurfaceInSession = false

    // ---- Zoom (CONTROL_ZOOM_RATIO, API 30+; minSdk is 31 so always present) ----
    /** Ratio the next open() must apply, set from the chosen ZoomStep or a pinch. */
    @Volatile
    private var requestedZoomRatio = 1f

    @Volatile
    var currentZoomRatio = 1f
        private set

    /** Device-wide camera capability profile, computed once on first access. */
    val deviceProfile: DeviceProfile by lazy { buildDeviceProfile() }

    // Owns a private EGL14 pbuffer context; only ever touched on ioExecutor.
    private val filmBaker = OffscreenFilmBaker()

    @Volatile
    private var previewSurface: Surface? = null

    @Volatile
    private var activeCameraId: String? = null

    @Volatile
    private var activeCharacteristics: CameraCharacteristics? = null

    @Volatile
    private var openGeneration: Long = 0L

    private var lastTelemetryUpdateMs: Long = 0L

    // ---- Hardware exposure controls (affect the physical sensor / captured DNG) ----
    /** Index in units of CONTROL_AE_COMPENSATION_STEP, clamped to the camera's AE range on apply. */
    @Volatile
    private var evCompensationIndex: Int = 0

    @Volatile
    private var manualIso: Int? = null

    @Volatile
    private var manualShutterNs: Long? = null

    // Latest measured auto-exposure values, used as the lock point when entering manual mode.
    @Volatile
    private var lastAutoIso: Int? = null

    @Volatile
    private var lastAutoShutterNs: Long? = null

    // ---- Tap-to-focus state (viewfinder-only; stills never inherit the region) ----
    private var focusAfRegion: MeteringRectangle? = null
    private var focusAeRegion: MeteringRectangle? = null
    private var focusIdleRunnable: Runnable? = null
    private var focusResumeRunnable: Runnable? = null

    fun discoverRawLenses(): List<RawLensInfo> {
        val rawCandidates = mutableListOf<Pair<RawLensInfo, Long>>()
        val fallbackCandidates = mutableListOf<Pair<RawLensInfo, Long>>()
        val ids = try {
            cameraManager.cameraIdList
        } catch (e: Exception) {
            Log.e(TAG, "Failed to enumerate camera IDs", e)
            return emptyList()
        }

        for (id in ids) {
            val chars = try {
                cameraManager.getCameraCharacteristics(id)
            } catch (_: Exception) {
                continue
            }

            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (facing != CameraCharacteristics.LENS_FACING_BACK) continue

            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
            val rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR)?.takeIf { it.isNotEmpty() }
            val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?: IntArray(0)
            val supportsRaw =
                capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) &&
                    rawSizes != null

            // A lens is usable if it can deliver RAW (the core promise) or at least
            // hardware JPEG (film baking still works on RAW-less mid-range phones).
            val hasJpeg = map.getOutputSizes(ImageFormat.JPEG)?.isNotEmpty() == true
            if (!supportsRaw && !hasJpeg) continue

            val focalLength = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                ?.firstOrNull()
                ?: continue

            // 35mm-equivalent focal from the physical sensor width: eq = f * 43.266 / w.
            val sensorWidthMm = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width
            val equivalent = if (sensorWidthMm != null && sensorWidthMm > 0.5f) {
                focalLength * 43.266f / sensorWidthMm
            } else {
                // No sensor size reported: assume typical phone main-sensor geometry so
                // relative labels degrade gracefully instead of being skipped.
                focalLength * 5.6f
            }

            val zoomRange = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)

            val info = RawLensInfo(
                cameraId = id,
                label = "", // assigned after normalization against the main lens
                focalLengthMm = focalLength,
                equivalentFocalMm = equivalent,
                nativeMagnification = 1f,
                supportsRaw = supportsRaw,
                zoomMin = zoomRange?.lower ?: 1f,
                zoomMax = zoomRange?.upper ?: 1f
            )

            val maxPixels = buildList {
                rawSizes?.maxOfOrNull { it.width.toLong() * it.height.toLong() }?.let { add(it) }
                map.getOutputSizes(ImageFormat.JPEG)
                    ?.maxOfOrNull { it.width.toLong() * it.height.toLong() }?.let { add(it) }
            }.maxOrNull() ?: 0L

            if (supportsRaw) rawCandidates.add(info to maxPixels) else fallbackCandidates.add(info to maxPixels)
        }

        val pool = rawCandidates.ifEmpty { fallbackCandidates }
        if (pool.isEmpty()) return emptyList()

        // Deduplicate cameras sharing the same focal length (logical vs physical
        // wrappers) keeping the biggest sensor of each group.
        val deduped = linkedMapOf<Int, Pair<RawLensInfo, Long>>()
        for (entry in pool) {
            val focalKey = (entry.first.focalLengthMm * 10f).roundToInt()
            val existing = deduped[focalKey]
            if (existing == null || entry.second > existing.second) {
                deduped[focalKey] = entry
            }
        }
        val lenses = deduped.values.map { it.first }.sortedBy { it.equivalentFocalMm }

        // "1x" reference = lens closest to a ~24mm-equivalent main camera; fall back
        // to the second-widest (classic UW+main pairs) or the only lens.
        val main = lenses.minByOrNull { kotlin.math.abs(it.equivalentFocalMm - 24f) } ?: lenses.first()

        val isUltra = deviceProfile.isS24Ultra
        return lenses.map { lens ->
            val magnification = if (isUltra) {
                // Galaxy S24 Ultra: keep the exact marketing steps of the proven map.
                when {
                    lens.focalLengthMm < 3.0f -> 0.6f
                    lens.focalLengthMm < 8.0f -> 1.0f
                    lens.focalLengthMm < 12.0f -> 3.0f
                    else -> 5.0f
                }
            } else {
                (lens.equivalentFocalMm / main.equivalentFocalMm * 10f).roundToInt() / 10f
            }.coerceAtLeast(0.1f)
            lens.copy(label = formatMagnification(magnification) + "x", nativeMagnification = magnification)
        }
    }

    /**
     * Tappable zoom steps for the current device: every optical lens at ratio 1,
     * plus hybrid steps (2x on the main lens, ~10x on the longest lens) whenever
     * that lens's CONTROL_ZOOM_RATIO_RANGE can actually deliver them. On the
     * S24 Ultra this yields 0.6x / 1x / 2x / 3x / 5x / 10x; on smaller arrays it
     * simply yields what the hardware supports.
     */
    fun discoverZoomSteps(): List<ZoomStep> {
        val lenses = discoverRawLenses()
        if (lenses.isEmpty()) return emptyList()

        val steps = mutableListOf<ZoomStep>()
        for (lens in lenses) {
            steps.add(
                ZoomStep(lens.label, lens.cameraId, 1f, lens.nativeMagnification, optical = true)
            )
        }
        fun addHybrid(lens: RawLensInfo, targetMagnification: Float) {
            if (lens.nativeMagnification >= targetMagnification) return // already optical
            val ratio = (targetMagnification / lens.nativeMagnification)
            if (ratio > lens.zoomMax + 0.001f) return // hardware cannot reach it
            val clamped = ratio.coerceIn(lens.zoomMin, lens.zoomMax)
            steps.add(
                ZoomStep(
                    label = formatMagnification(targetMagnification) + "x",
                    cameraId = lens.cameraId,
                    zoomRatio = clamped,
                    totalMagnification = lens.nativeMagnification * clamped,
                    optical = false
                )
            )
        }
        val main = lenses.minByOrNull { kotlin.math.abs(it.equivalentFocalMm - 24f) }
        val longest = lenses.maxByOrNull { it.nativeMagnification }
        main?.let { addHybrid(it, 2f) }
        longest?.let { addHybrid(it, 10f) }

        return steps.sortedBy { it.totalMagnification }
    }

    private fun formatMagnification(magnification: Float): String =
        if (magnification % 1f < 0.05f || magnification % 1f > 0.95f) {
            magnification.roundToInt().toString()
        } else {
            String.format(java.util.Locale.US, "%.1f", magnification)
        }

    private fun buildDeviceProfile(): DeviceProfile {
        val model = "${Build.MANUFACTURER} ${Build.MODEL}".uppercase(Locale.US)
        val device = Build.DEVICE.uppercase(Locale.US)
        val isUltra = model.contains("S24 ULTRA") || device.startsWith("SM-S928")
        var anyBack = false
        var anyRaw = false
        try {
            for (id in cameraManager.cameraIdList) {
                val chars = try {
                    cameraManager.getCameraCharacteristics(id)
                } catch (_: Exception) {
                    continue
                }
                if (chars.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) {
                    continue
                }
                anyBack = true
                val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                    ?: IntArray(0)
                if (capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) &&
                    chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                        ?.getOutputSizes(ImageFormat.RAW_SENSOR)?.isNotEmpty() == true
                ) {
                    anyRaw = true
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Device profile enumeration failed", e)
        }
        val profile = DeviceProfile(
            deviceSummary = "${Build.MANUFACTURER} ${Build.MODEL}",
            isS24Ultra = isUltra,
            hasAnyRawCapability = anyRaw,
            hasAnyBackCamera = anyBack
        )
        Log.i(TAG, "Device profile: $profile")
        return profile
    }

    /** Active lens's supported digital-zoom bounds, or null before first open. */
    fun zoomLimits(): Pair<Float, Float>? {
        val range = activeCharacteristics?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            ?: return null
        return range.lower to range.upper
    }

    /**
     * Applies a digital/hybrid zoom ratio to the live preview and all subsequent
     * still captures. Clamped to the hardware's CONTROL_ZOOM_RATIO_RANGE; returns
     * the actually-applied value so callers can reflect the clamp in the UI.
     */
    fun setZoomRatio(ratio: Float): Float {
        val chars = activeCharacteristics
        val range = chars?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        val applied = if (range != null) ratio.coerceIn(range.lower, range.upper) else 1f
        currentZoomRatio = applied
        requestedZoomRatio = applied
        bgHandler.post {
            val camera = cameraDevice ?: return@post
            val session = captureSession ?: return@post
            val surface = previewSurface ?: return@post
            val active = activeCharacteristics ?: return@post
            runCatching { startPreview(camera, session, surface, active) }
                .onFailure { Log.w(TAG, "Zoom update repeat-request refresh failed", it) }
        }
        return applied
    }

    private fun applyZoomControl(builder: CaptureRequest.Builder, chars: CameraCharacteristics) {
        val range = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: return
        builder.set(
            CaptureRequest.CONTROL_ZOOM_RATIO,
            currentZoomRatio.coerceIn(range.lower, range.upper)
        )
    }

    @SuppressLint("MissingPermission")
    fun open(cameraId: String, zoomRatio: Float = 1f, configurePreviewSurface: (Size) -> Surface) {
        val generation = ++openGeneration
        bgHandler.post {
            if (generation != openGeneration) return@post
            closeInternal()
            requestedZoomRatio = zoomRatio.coerceAtLeast(1f)

            val chars = try {
                cameraManager.getCameraCharacteristics(cameraId)
            } catch (e: Exception) {
                Log.e(TAG, "Unable to read characteristics for camera $cameraId", e)
                return@post
            }

            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (map == null) {
                Log.e(TAG, "No StreamConfigurationMap for camera $cameraId")
                return@post
            }

            val rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR)?.takeIf { it.isNotEmpty() }
            val rawSize = rawSizes?.maxByOrNull { it.width.toLong() * it.height.toLong() }
            // RAW-less devices keep working: the lens is then JPEG-only (film baking).
            if (rawSize == null && map.getOutputSizes(ImageFormat.JPEG)?.isEmpty() != false) {
                Log.e(TAG, "Camera $cameraId has neither RAW_SENSOR nor JPEG output sizes")
                return@post
            }

            val previewSizes = map.getOutputSizes(SurfaceTexture::class.java)
            if (previewSizes.isNullOrEmpty()) {
                Log.e(TAG, "Camera $cameraId has no SurfaceTexture preview sizes")
                return@post
            }
            val previewSize = selectPreviewSize(previewSizes)

            val surface = try {
                configurePreviewSurface(previewSize)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to configure preview surface", e)
                return@post
            }

            // Clamp the requested zoom into this lens's hardware range.
            val zoomRange = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            currentZoomRatio = if (zoomRange != null) {
                requestedZoomRatio.coerceIn(zoomRange.lower, zoomRange.upper)
            } else {
                1f
            }

            val reader = rawSize?.let { size ->
                ImageReader.newInstance(
                    size.width,
                    size.height,
                    ImageFormat.RAW_SENSOR,
                    RAW_MAX_IMAGES
                ).apply {
                    setOnImageAvailableListener({ r ->
                        val image = try {
                            r.acquireNextImage()
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to acquire RAW image", e)
                            null
                        } ?: return@setOnImageAvailableListener

                        onImageAvailable(image)
                    }, bgHandler)
                }
            }

            // Full-res hardware JPEG surface for the film bake (LEVEL_3 devices
            // guarantee preview + RAW_SENSOR + JPEG in one session).
            val jpegSize = selectJpegSize(map.getOutputSizes(ImageFormat.JPEG))
            val jpeg = jpegSize?.let {
                val jReader = ImageReader.newInstance(it.width, it.height, ImageFormat.JPEG, RAW_MAX_IMAGES)
                jReader.setOnImageAvailableListener({ r ->
                    val jImage = try {
                        r.acquireNextImage()
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to acquire JPEG image", e)
                        null
                    } ?: return@setOnImageAvailableListener
                    onJpegAvailable(jImage)
                }, bgHandler)
                jReader
            }

            activeCameraId = cameraId
            activeCharacteristics = chars
            previewSurface = surface
            rawReader = reader
            jpegReader = jpeg
            jpegSurfaceInSession = false
            rawSurfaceInSession = false

            // Manual ISO/shutter locks are sensor-specific; drop them when swapping lenses.
            manualIso = null
            manualShutterNs = null
            lastAutoIso = null
            lastAutoShutterNs = null

            try {
                cameraManager.openCamera(
                    cameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            if (generation != openGeneration) {
                                camera.close()
                                return
                            }
                            cameraDevice = camera
                            createCaptureSession(
                                camera, surface, reader, jpeg, chars, generation,
                                useRaw = reader != null, useJpeg = jpeg != null
                            )
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            if (cameraDevice === camera) {
                                closeInternal()
                            } else {
                                camera.close()
                            }
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            Log.e(TAG, "CameraDevice $cameraId error=$error")
                            if (cameraDevice === camera) {
                                closeInternal()
                            } else {
                                camera.close()
                            }
                        }
                    },
                    bgHandler
                )
            } catch (e: SecurityException) {
                Log.e(TAG, "CAMERA permission missing when opening $cameraId", e)
                closeInternal()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to open camera $cameraId", e)
                closeInternal()
            }
        }
    }

    private fun createCaptureSession(
        camera: CameraDevice,
        surface: Surface,
        reader: ImageReader?,
        jpeg: ImageReader?,
        chars: CameraCharacteristics,
        generation: Long,
        useRaw: Boolean,
        useJpeg: Boolean
    ) {
        try {
            val outputs = buildList {
                add(OutputConfiguration(surface))
                if (useRaw && reader != null) add(OutputConfiguration(reader.surface))
                if (useJpeg && jpeg != null) add(OutputConfiguration(jpeg.surface))
            }
            val config = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputs,
                bgExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (generation != openGeneration || cameraDevice !== camera) {
                            session.close()
                            return
                        }
                        rawSurfaceInSession = useRaw && reader != null
                        jpegSurfaceInSession = useJpeg && jpeg != null
                        captureSession = session
                        startPreview(camera, session, surface, chars)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.e(TAG, "Failed to configure CameraCaptureSession (raw=$useRaw jpeg=$useJpeg)")
                        session.close()
                        if (generation != openGeneration || cameraDevice !== camera) return
                        // Capability ladder: 3-surface -> preview+RAW -> preview+JPEG.
                        // Non-LEVEL_3 devices that reject simultaneous streams still
                        // keep capturing, just with one pipeline dropped.
                        when {
                            useRaw && useJpeg -> {
                                Log.w(TAG, "Retrying capture session without the JPEG surface")
                                createCaptureSession(
                                    camera, surface, reader, jpeg, chars, generation,
                                    useRaw = true, useJpeg = false
                                )
                            }
                            useRaw && !useJpeg && jpeg != null -> {
                                Log.w(TAG, "RAW session rejected; retrying preview+JPEG (film-only)")
                                createCaptureSession(
                                    camera, surface, reader, jpeg, chars, generation,
                                    useRaw = false, useJpeg = true
                                )
                            }
                            !useRaw && useJpeg && reader != null -> {
                                Log.w(TAG, "JPEG session rejected; retrying preview+RAW")
                                createCaptureSession(
                                    camera, surface, reader, jpeg, chars, generation,
                                    useRaw = true, useJpeg = false
                                )
                            }
                        }
                    }
                }
            )
            camera.createCaptureSession(config)
        } catch (e: Exception) {
            Log.e(TAG, "Exception creating CameraCaptureSession", e)
        }
    }

    private fun startPreview(
        camera: CameraDevice,
        session: CameraCaptureSession,
        surface: Surface,
        chars: CameraCharacteristics,
        focusTriggerNow: Boolean = false
    ) {
        try {
            val requestBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                if (afModes != null && afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) {
                    set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                }
                set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
                set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
                applyZoomControl(this, chars)
                applyExposureControls(this, chars)
                applyFocusControls(this, focusTriggerNow)
            }

            session.setRepeatingRequest(
                requestBuilder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        // Always track the sensor's auto-exposure solution so manual mode can
                        // lock onto live values even between throttled UI telemetry updates.
                        result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { lastAutoIso = it }
                        result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lastAutoShutterNs = it }

                        val callback = onTelemetryUpdated ?: return
                        val now = SystemClock.uptimeMillis()
                        if (now - lastTelemetryUpdateMs >= TELEMETRY_INTERVAL_MS) {
                            lastTelemetryUpdateMs = now
                            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                            val exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                            callback.invoke(iso, exposureNs)
                        }
                    }
                },
                bgHandler
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start repeating preview request", e)
        }
    }

    // ================= Tap-to-focus (AF/AE) =================

    /**
     * One-shot tap-to-focus + tap-to-expose at a point inside the live viewfinder
     * rect (0f..1f, x left-to-right, y top-to-bottom, portrait preview space).
     *
     * Triggers AF/AE on the tapped subject by re-issuing the repeating preview
     * request with a CONTROL_AF_MODE_AUTO region + trigger, holds the lock at
     * IDLE once the hardware consumes the trigger, then restores continuous
     * autofocus after [FOCUS_RESUME_CONTINUOUS_MS]. Entirely viewfinder state:
     * still captures build their own request, so no region is ever burned into
     * baked .jpg or .dng output. Safe no-ops on fixed-focus lenses, region-
     * incapable HALs, or before the camera is open. Must run on the bg handler.
     */
    fun focusAt(normalizedX: Float, normalizedY: Float) {
        bgHandler.post {
            val camera = cameraDevice ?: return@post
            val session = captureSession ?: return@post
            val surface = previewSurface ?: return@post
            val chars = activeCharacteristics ?: return@post
            val array = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                ?: return@post
            val maxAf = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            val maxAe = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
            // 0 diopters minimum = fixed-focus lens: AF regions are pointless.
            val fixedFocus =
                (chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f) == 0f
            if ((maxAf <= 0 || fixedFocus) && maxAe <= 0) return@post

            // Undo the CONTROL_ZOOM_RATIO crop so taps hit what is on screen.
            val zoom = currentZoomRatio.coerceAtLeast(1f)
            val du = 0.5f + (normalizedX.coerceIn(0f, 1f) - 0.5f) / zoom
            val dv = 0.5f + (normalizedY.coerceIn(0f, 1f) - 0.5f) / zoom
            // Map portrait-viewfinder uv into the sensor's native landscape array,
            // rotating by SENSOR_ORIENTATION (90 = viewfinder-right is sensor-down).
            val w = array.width()
            val h = array.height()
            val (sx, sy) = when (chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0) {
                90 -> (w * dv).toInt() to (h * (1f - du)).toInt()
                180 -> (w * (1f - du)).toInt() to (h * (1f - dv)).toInt()
                270 -> (w * (1f - dv)).toInt() to (h * du).toInt()
                else -> (w * du).toInt() to (h * dv).toInt()
            }
            val halfW = (w / 14).coerceIn(FOCUS_REGION_MIN_HALF_PX, FOCUS_REGION_MAX_HALF_PX)
            val halfH = (h / 14).coerceIn(FOCUS_REGION_MIN_HALF_PX, FOCUS_REGION_MAX_HALF_PX)
            val rect = Rect(
                (sx - halfW).coerceAtLeast(0),
                (sy - halfH).coerceAtLeast(0),
                (sx + halfW).coerceAtLeast(0),
                (sy + halfH).coerceAtLeast(0)
            )
            if (rect.width() <= 0 || rect.height() <= 0) return@post

            focusAfRegion = if (maxAf > 0 && !fixedFocus) MeteringRectangle(rect, 1000) else null
            // Manual exposure locks AE OFF; metering regions must not clobber that.
            val manualExposure = manualIso != null && manualShutterNs != null
            focusAeRegion = if (maxAe > 0 && !manualExposure) MeteringRectangle(rect, 1000) else null
            if (focusAfRegion == null && focusAeRegion == null) return@post

            startPreview(camera, session, surface, chars, focusTriggerNow = true)
            clearFocusTimers()
            // Hold the START trigger briefly so HALs that snapshot per repeating
            // request actually consume it, then re-issue with both triggers IDLE:
            // focus/exposure stay locked on the subject until the resume timer.
            focusIdleRunnable = Runnable {
                focusIdleRunnable = null
                if (focusAfRegion == null && focusAeRegion == null) return@Runnable
                restartPreviewWithoutTrigger()
            }?.also { bgHandler.postDelayed(it, FOCUS_TRIGGER_HOLD_MS) }
            focusResumeRunnable = Runnable {
                focusResumeRunnable = null
                clearFocusRegion()
                restartPreviewWithoutTrigger()
            }.also { bgHandler.postDelayed(it, FOCUS_RESUME_CONTINUOUS_MS) }
        }
    }

    private fun restartPreviewWithoutTrigger() {
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        val surface = previewSurface ?: return
        val chars = activeCharacteristics ?: return
        runCatching { startPreview(camera, session, surface, chars) }
            .onFailure { Log.w(TAG, "Focus-state preview refresh failed", it) }
    }

    /** Folds the active tap focus/measure regions into a preview request. */
    private fun applyFocusControls(builder: CaptureRequest.Builder, triggerNow: Boolean) {
        val af = focusAfRegion
        val ae = focusAeRegion
        if (af == null && ae == null) return
        if (af != null) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(af))
            builder.set(
                CaptureRequest.CONTROL_AF_TRIGGER,
                if (triggerNow) CameraMetadata.CONTROL_AF_TRIGGER_START
                else CameraMetadata.CONTROL_AF_TRIGGER_IDLE
            )
        }
        if (ae != null) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(ae))
            builder.set(
                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                if (triggerNow) CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START
                else CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE
            )
        }
    }

    private fun clearFocusRegion() {
        focusAfRegion = null
        focusAeRegion = null
        clearFocusTimers()
    }

    private fun clearFocusTimers() {
        focusIdleRunnable?.let { bgHandler.removeCallbacks(it) }
        focusResumeRunnable?.let { bgHandler.removeCallbacks(it) }
        focusIdleRunnable = null
        focusResumeRunnable = null
    }

    // ================= Hardware exposure API =================

    /** Applies the current EV compensation / manual ISO-shutter state to a capture request builder. */
    private fun applyExposureControls(builder: CaptureRequest.Builder, chars: CameraCharacteristics) {
        val iso = manualIso
        val shutter = manualShutterNs
        if (iso != null && shutter != null) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            builder.set(
                CaptureRequest.SENSOR_SENSITIVITY,
                if (isoRange != null) iso.coerceIn(isoRange.lower, isoRange.upper) else iso
            )
            var exposure: Long = shutter
            chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let { range ->
                exposure = exposure.coerceIn(range.lower, range.upper)
            }
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)

            // Frame duration must be >= exposure time and <= the sensor maximum, while not
            // demanding more fps than the AE fps ranges allow.
            val maxFrame: Long = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION)
                ?: Long.MAX_VALUE
            val minFrameFromFps: Long = chars
                .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?.maxOfOrNull { it.upper }
                ?.let { fps -> (1_000_000_000L / fps.toLong()).coerceAtLeast(1L) }
                ?: 33_333_333L
            builder.set(
                CaptureRequest.SENSOR_FRAME_DURATION,
                maxOf(exposure, minFrameFromFps).coerceAtMost(maxFrame)
            )
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)?.let { range ->
                builder.set(
                    CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                    evCompensationIndex.coerceIn(range.lower, range.upper)
                )
            }
        }
    }

    private fun evStepInStops(): Float {
        val step = activeCharacteristics
            ?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
        return if (step != null && step.denominator != 0) {
            (step.numerator.toDouble() / step.denominator).toFloat().takeIf { it > 0f } ?: (1f / 3f)
        } else {
            1f / 3f
        }
    }

    /** Supported hardware EV compensation window in stops, e.g. -2.0..+2.0. */
    fun exposureEvRange(): Pair<Float, Float> {
        val range = activeCharacteristics?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            ?: return 0f to 0f
        val step = evStepInStops()
        return range.lower * step to range.upper * step
    }

    fun currentExposureEv(): Float {
        val range = activeCharacteristics?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            ?: return 0f
        return evCompensationIndex.coerceIn(range.lower, range.upper) * evStepInStops()
    }

    /**
     * Requests an EV compensation in stops. Clamped to the camera's
     * CONTROL_AE_COMPENSATION_RANGE and quantized to its compensation step.
     * Returns the actually applied EV value (or 0f when unsupported).
     * Manual mode takes priority over EV, so entering a value drops the manual lock.
     */
    fun setExposureEv(ev: Float): Float {
        val chars = activeCharacteristics ?: return 0f
        val range = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: return 0f
        val step = evStepInStops()
        manualIso = null
        manualShutterNs = null
        evCompensationIndex = (ev / step).roundToInt().coerceIn(range.lower, range.upper)
        bgHandler.post { refreshRepeatingPreview() }
        return evCompensationIndex * step
    }

    fun isManualExposureActive(): Boolean = manualIso != null && manualShutterNs != null

    fun currentManualIso(): Int? = manualIso

    fun currentManualShutterNs(): Long? = manualShutterNs

    /**
     * Toggles the manual ISO / shutter lock. When engaging, freezes the sensor at the
     * latest measured auto-exposure solution. Returns the new manual state,
     * or false when no exposure solution has been observed yet.
     */
    fun toggleManualExposure(): Boolean {
        if (isManualExposureActive()) {
            manualIso = null
            manualShutterNs = null
            bgHandler.post { refreshRepeatingPreview() }
            return false
        }
        val iso = lastAutoIso ?: return false
        val shutter = lastAutoShutterNs ?: return false
        manualIso = iso
        manualShutterNs = shutter
        bgHandler.post { refreshRepeatingPreview() }
        return true
    }

    private fun refreshRepeatingPreview() {
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        val surface = previewSurface ?: return
        val chars = activeCharacteristics ?: return
        startPreview(camera, session, surface, chars)
    }

    /**
     * Dual-capture entry point. Depending on [mode] the same shutter press yields:
     *  - RAW_PLUS_FILM: untouched 12-bit .dng + .json sidecar + baked film .jpg
     *  - FILM_ONLY:     baked film .jpg only
     *  - RAW_ONLY:      .dng + .json only
     * All artifacts of one frame share the sensor-timestamp base filename.
     */
    fun capture(
        mode: CaptureMode,
        look: LookParams,
        lut: CubeLut,
        displayRotationDegrees: Int,
        aspectRatio: AspectRatio = AspectRatio.RATIO_4_3
    ) {
        bgHandler.post {
            val camera = cameraDevice ?: return@post
            val session = captureSession ?: return@post
            val camId = activeCameraId ?: return@post
            val chars = activeCharacteristics ?: return@post
            val reader = rawReader?.takeIf { rawSurfaceInSession }
            val jpeg = jpegReader?.takeIf { jpegSurfaceInSession }

            val wantRaw = mode != CaptureMode.FILM_ONLY && reader != null
            val wantJpeg = mode != CaptureMode.RAW_ONLY && jpeg != null
            if (!wantRaw && !wantJpeg) {
                val reason = when {
                    mode == CaptureMode.FILM_ONLY && jpeg == null ->
                        "No JPEG surface on this lens; film capture unavailable"
                    mode != CaptureMode.FILM_ONLY && rawReader == null ->
                        "This lens has no RAW capability on this device"
                    mode != CaptureMode.FILM_ONLY ->
                        "RAW stream dropped by the capture session fallback"
                    else -> "Capture surfaces unavailable"
                }
                Log.w(TAG, reason)
                onCaptureSaved?.invoke("", false, reason)
                return@post
            }
            if (mode != CaptureMode.RAW_ONLY && jpeg == null) {
                Log.w(TAG, "Film bake requested but this lens has no in-session JPEG surface")
            }
            val jpegOrientation = computeJpegOrientation(chars, displayRotationDegrees)

            try {
                val requestBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    if (wantRaw) reader?.let { addTarget(it.surface) }
                    if (wantJpeg) jpeg?.let { addTarget(it.surface) }
                    previewSurface?.let { if (it.isValid) addTarget(it) }
                    set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                    set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
                    set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
                    if (wantJpeg) {
                        // Keeps the hardware-encoded JPEG upright so the baker can
                        // decode, rotate to match, and center vignette/CA correctly.
                        set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                    }
                    applyZoomControl(this, chars)
                    applyExposureControls(this, chars)
                }

                session.capture(
                    requestBuilder.build(),
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult
                        ) {
                            val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                            if (wantJpeg) {
                                onStillResultAvailable(
                                    timestamp = timestamp,
                                    still = PendingStill(
                                        look = look.clamped(),
                                        lut = lut,
                                        rotationDegrees = jpegOrientation,
                                        sensorTimestampMs = SystemClock.uptimeMillis(),
                                        aspectRatio = aspectRatio
                                    )
                                )
                            }
                            if (wantRaw) {
                                onResultAvailable(
                                    timestamp = timestamp,
                                    pending = PendingResult(
                                        result = result,
                                        look = look,
                                        cameraId = camId,
                                        characteristics = chars,
                                        aspectRatio = aspectRatio
                                    )
                                )
                            }
                        }

                        override fun onCaptureFailed(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            failure: CaptureFailure
                        ) {
                            val reason = "Capture failed reason=" + when (failure.reason) {
                                CaptureFailure.REASON_ERROR -> "ERROR"
                                CaptureFailure.REASON_FLUSHED -> "FLUSHED"
                                else -> "0x${failure.reason}"
                            }
                            Log.e(TAG, "$reason (frame=${failure.frameNumber}, surfaces targets still capture)")
                            onCaptureSaved?.invoke("", false, reason)
                        }
                    },
                    bgHandler
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to issue still capture request", e)
                onCaptureSaved?.invoke("", false, "Request rejected: ${e.message}")
            }
        }
    }

    private fun computeJpegOrientation(chars: CameraCharacteristics, displayRotationDegrees: Int): Int {
        val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        return ((sensor - displayRotationDegrees) % 360 + 360) % 360
    }

    private fun onJpegAvailable(image: Image) {
        val timestamp = image.timestamp
        val bytes = try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        } finally {
            runCatching { image.close() }
        }

        val dispatch: Pair<PendingStill, ByteArray>? = synchronized(correlationLock) {
            val still = pendingStills.remove(timestamp)
            if (still == null) {
                // JPEG beat the capture result (rare): stash briefly, trimmed by age.
                stashedJpegs.put(timestamp, bytes)
                trimStillsLocked(timestamp)
                null
            } else {
                still to bytes
            }
        }

        if (dispatch != null) {
            dispatchFilmBake(timestamp, dispatch.first, dispatch.second)
        }
    }

    private fun onStillResultAvailable(timestamp: Long, still: PendingStill) {
        val lateJpeg: ByteArray? = synchronized(correlationLock) {
            val stashed = stashedJpegs.remove(timestamp)
            if (stashed == null) {
                pendingStills[timestamp] = still
                trimStillsLocked(timestamp)
            }
            stashed
        }
        if (lateJpeg != null) {
            dispatchFilmBake(timestamp, still, lateJpeg)
        }
    }

    private fun dispatchFilmBake(timestamp: Long, still: PendingStill, jpegBytes: ByteArray) {
        try {
            ioExecutor.execute {
                val baseName = buildBaseName(timestamp)
                var success = false
                try {
                    // Deterministic grain seed from this frame's sensor timestamp.
                    val timeSeed = ((timestamp / 1_000_000L) % 60_000L) / 1000.0f
                    val baked = filmBaker.bake(
                        jpegBytes = jpegBytes,
                        look = still.look,
                        lut = still.lut,
                        rotationDegrees = still.rotationDegrees,
                        timeSeedSec = timeSeed,
                        aspectRatio = still.aspectRatio
                    )
                    if (baked != null) {
                        rawEncoder.saveFilmJpeg(baseName, baked, System.currentTimeMillis())
                        success = true
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error baking film JPG for $baseName", e)
                }
                onCaptureSaved?.invoke(
                    "$baseName.jpg",
                    success,
                    if (success) null else (filmBaker.lastError ?: "Unknown bake failure")
                )
            }
        } catch (e: RejectedExecutionException) {
            Log.w(TAG, "ioExecutor already shut down; dropping film frame", e)
        }
    }

    private fun selectJpegSize(available: Array<Size>?): Size? {
        if (available.isNullOrEmpty()) return null
        val capped = available.filter { it.width <= MAX_JPEG_DIMENSION && it.height <= MAX_JPEG_DIMENSION }
        val fourByThree = capped.filter { size ->
            abs(size.width.toFloat() / size.height.toFloat() - 4f / 3f) < 0.06f
        }
        return fourByThree.maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: capped.maxByOrNull { it.width.toLong() * it.height.toLong() }
    }

    private fun onImageAvailable(image: Image) {
        val timestamp = image.timestamp
        val matchedResult: PendingResult? = synchronized(correlationLock) {
            val found = pendingResults.remove(timestamp)
            if (found == null) {
                pendingImages.put(timestamp, image)?.let { previous ->
                    runCatching { previous.close() }
                }
                trimPendingLocked(timestamp)
            }
            found
        }

        if (matchedResult != null) {
            dispatchEncode(timestamp, image, matchedResult)
        }
    }

    private fun onResultAvailable(timestamp: Long, pending: PendingResult) {
        val matchedImage: Image? = synchronized(correlationLock) {
            val found = pendingImages.remove(timestamp)
            if (found == null) {
                pendingResults[timestamp] = pending
                trimPendingLocked(timestamp)
            }
            found
        }

        if (matchedImage != null) {
            dispatchEncode(timestamp, matchedImage, pending)
        }
    }

    /**
     * Correlation leak guard. Sensor timestamps are monotonic nanoseconds, so
     * the entry keys double as age stamps: anything the newest frame has
     * outlived by [MAX_PENDING_AGE_NS] belongs to a dropped CaptureResult and
     * is reclaimed immediately (its RAW buffer gets closed). The count caps are
     * kept as a second line of defence for pathological same-clock bursts.
     */
    private fun trimPendingLocked(newestTimestampNs: Long) {
        while (true) {
            val oldest = pendingImages.entries.firstOrNull() ?: break
            if (pendingImages.size <= MAX_PENDING_ENTRIES &&
                newestTimestampNs - oldest.key <= MAX_PENDING_AGE_NS
            ) break
            pendingImages.remove(oldest.key)?.let { evicted ->
                runCatching { evicted.close() }
                Log.w(TAG, "Reclaimed stale RAW frame with no capture result")
            }
        }
        while (true) {
            val oldest = pendingResults.entries.firstOrNull() ?: break
            if (pendingResults.size <= MAX_PENDING_ENTRIES &&
                newestTimestampNs - oldest.key <= MAX_PENDING_AGE_NS
            ) break
            pendingResults.remove(oldest.key)
        }
    }

    private fun trimStillsLocked(newestTimestampNs: Long) {
        while (true) {
            val oldest = pendingStills.entries.firstOrNull() ?: break
            if (pendingStills.size <= MAX_PENDING_ENTRIES &&
                newestTimestampNs - oldest.key <= MAX_PENDING_AGE_NS
            ) break
            pendingStills.remove(oldest.key)
        }
        while (true) {
            val oldest = stashedJpegs.entries.firstOrNull() ?: break
            if (stashedJpegs.size <= MAX_STASHED_JPEGS &&
                newestTimestampNs - oldest.key <= MAX_PENDING_AGE_NS
            ) break
            stashedJpegs.remove(oldest.key)
        }
    }

    private fun dispatchEncode(timestamp: Long, image: Image, pending: PendingResult) {
        try {
            ioExecutor.execute {
                val baseName = buildBaseName(timestamp)
                var success = false
                var detail: String? = null
                try {
                    rawEncoder.encodeAndSave(
                        baseName = baseName,
                        image = image,
                        characteristics = pending.characteristics,
                        result = pending.result,
                        cameraId = pending.cameraId,
                        look = pending.look,
                        aspectRatio = pending.aspectRatio
                    )
                    success = true
                } catch (e: Exception) {
                    Log.e(TAG, "Error encoding RAW capture $baseName", e)
                    detail = "DNG encode failed: ${e.message}"
                } finally {
                    runCatching { image.close() }
                    onCaptureSaved?.invoke("$baseName.dng", success, detail)
                }
            }
        } catch (e: RejectedExecutionException) {
            Log.w(TAG, "ioExecutor already shut down; dropping RAW frame", e)
            runCatching { image.close() }
        }
    }

    private fun buildBaseName(sensorTimestampNs: Long): String {
        val formatter = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        val msSuffix = ((sensorTimestampNs / 1_000_000L) % 1000L).let { if (it < 0) -it else it }
        return String.format(Locale.US, "PHOS_%s_%03d", formatter.format(Date()), msSuffix)
    }

    private fun selectPreviewSize(available: Array<Size>): Size {
        val capped = available.filter { it.width <= MAX_PREVIEW_WIDTH && it.height <= MAX_PREVIEW_HEIGHT }
        val targetAspect = 4f / 3f

        val fourByThree = capped.filter { size ->
            val ratio = size.width.toFloat() / size.height.toFloat()
            abs(ratio - targetAspect) < 0.05f
        }

        return fourByThree.maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: capped.maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: available.minByOrNull { it.width.toLong() * it.height.toLong() }
            ?: Size(1440, 1080)
    }

    fun close() {
        openGeneration++
        if (Thread.currentThread() === bgThread) {
            closeInternal()
        } else {
            bgHandler.post { closeInternal() }
        }
    }

    private fun closeInternal() {
        clearFocusRegion()
        runCatching { captureSession?.close() }
        captureSession = null

        runCatching { cameraDevice?.close() }
        cameraDevice = null

        previewSurface = null
        activeCameraId = null
        activeCharacteristics = null
        rawSurfaceInSession = false
        jpegSurfaceInSession = false

        synchronized(correlationLock) {
            for (img in pendingImages.values) {
                runCatching { img.close() }
            }
            pendingImages.clear()
            pendingResults.clear()
            pendingStills.clear()
            stashedJpegs.clear()
        }

        val readerToClose = rawReader
        rawReader = null
        if (readerToClose != null) {
            try {
                ioExecutor.execute {
                    runCatching { readerToClose.close() }
                }
            } catch (_: RejectedExecutionException) {
                runCatching { readerToClose.close() }
            }
        }

        val jpegReaderToClose = jpegReader
        jpegReader = null
        jpegSurfaceInSession = false
        if (jpegReaderToClose != null) {
            try {
                ioExecutor.execute {
                    runCatching { jpegReaderToClose.close() }
                }
            } catch (_: RejectedExecutionException) {
                runCatching { jpegReaderToClose.close() }
            }
        }
    }

    fun release() {
        openGeneration++
        val done = java.util.concurrent.CountDownLatch(1)
        bgHandler.post {
            try {
                closeInternal()
            } finally {
                done.countDown()
            }
        }
        runCatching { done.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS) }
        // Tear the baker's EGL down on its own ioExecutor thread before shutdown.
        runCatching { ioExecutor.execute { runCatching { filmBaker.release() } } }
        ioExecutor.shutdown()
        bgThread.quitSafely()
    }

    companion object {
        private const val TAG = "CameraController"
        private const val RAW_MAX_IMAGES = 4
        private const val MAX_PENDING_ENTRIES = 6
        private const val MAX_STASHED_JPEGS = 2
        // A capture result never arrives >1s late on any shipped HAL; 5s is a
        // generous dead-letter threshold for dropped frames / CaptureFailure.
        private const val MAX_PENDING_AGE_NS = 5_000_000_000L
        private const val MAX_JPEG_DIMENSION = 4096
        private const val MAX_PREVIEW_WIDTH = 1920
        private const val MAX_PREVIEW_HEIGHT = 1440
        private const val TELEMETRY_INTERVAL_MS = 200L

        /** ms the AF/AE START trigger stays on the repeating request before IDLE. */
        private const val FOCUS_TRIGGER_HOLD_MS = 450L

        /** ms of inactivity after a tap before continuous AF/AE resumes. */
        private const val FOCUS_RESUME_CONTINUOUS_MS = 3500L

        /** Tapped metering window half-extent bounds, in sensor-array pixels. */
        private const val FOCUS_REGION_MIN_HALF_PX = 150
        private const val FOCUS_REGION_MAX_HALF_PX = 200
    }
}
