package com.phoslit.app.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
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
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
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
    val focalLengthMm: Float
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
        val characteristics: CameraCharacteristics
    )

    /** Per-still metadata registered at capture-completion, consumed by the JPEG stream
     *  so RAW, film bake, and sidecar all share one SENSOR_TIMESTAMP base filename. */
    private class PendingStill(
        val look: LookParams,
        val lut: CubeLut,
        val rotationDegrees: Int,
        val sensorTimestampMs: Long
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

    fun discoverRawLenses(): List<RawLensInfo> {
        val candidates = mutableListOf<Pair<RawLensInfo, Long>>()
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

            val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: continue
            if (!capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)) continue

            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
            val rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR) ?: continue
            if (rawSizes.isEmpty()) continue

            val maxRawPixels = rawSizes.maxOf { it.width.toLong() * it.height.toLong() }
            val focalLength = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                ?.firstOrNull()
                ?: continue

            val label = when {
                focalLength < 3.0f -> "0.6x"
                focalLength < 8.0f -> "1x"
                focalLength < 12.0f -> "3x"
                else -> "5x"
            }

            candidates.add(RawLensInfo(id, label, focalLength) to maxRawPixels)
        }

        // Deduplicate cameras sharing the same focal length (e.g., logical vs physical) by largest RAW sensor
        val deduped = linkedMapOf<Int, Pair<RawLensInfo, Long>>()
        for (entry in candidates) {
            val focalKey = (entry.first.focalLengthMm * 10f).roundToInt()
            val existing = deduped[focalKey]
            if (existing == null || entry.second > existing.second) {
                deduped[focalKey] = entry
            }
        }

        return deduped.values
            .map { it.first }
            .sortedBy { it.focalLengthMm }
    }

    @SuppressLint("MissingPermission")
    fun open(cameraId: String, configurePreviewSurface: (Size) -> Surface) {
        val generation = ++openGeneration
        bgHandler.post {
            if (generation != openGeneration) return@post
            closeInternal()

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

            val rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR)
            val rawSize = rawSizes?.maxByOrNull { it.width.toLong() * it.height.toLong() }
            if (rawSize == null) {
                Log.e(TAG, "Camera $cameraId has no RAW_SENSOR output sizes")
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

            val reader = ImageReader.newInstance(
                rawSize.width,
                rawSize.height,
                ImageFormat.RAW_SENSOR,
                RAW_MAX_IMAGES
            )
            reader.setOnImageAvailableListener({ r ->
                val image = try {
                    r.acquireNextImage()
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to acquire RAW image", e)
                    null
                } ?: return@setOnImageAvailableListener

                onImageAvailable(image)
            }, bgHandler)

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
                            createCaptureSession(camera, surface, reader, jpeg, chars, generation, includeJpeg = jpeg != null)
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
        reader: ImageReader,
        jpeg: ImageReader?,
        chars: CameraCharacteristics,
        generation: Long,
        includeJpeg: Boolean
    ) {
        try {
            val outputs = buildList {
                add(OutputConfiguration(surface))
                add(OutputConfiguration(reader.surface))
                if (includeJpeg && jpeg != null) add(OutputConfiguration(jpeg.surface))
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
                        jpegSurfaceInSession = includeJpeg && jpeg != null
                        captureSession = session
                        startPreview(camera, session, surface, chars)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.e(TAG, "Failed to configure CameraCaptureSession (jpeg=$includeJpeg)")
                        session.close()
                        // Devices without a guaranteed 3-stream session fall back to
                        // preview + RAW only; film baking is disabled until re-open.
                        if (includeJpeg && generation == openGeneration && cameraDevice === camera) {
                            Log.w(TAG, "Retrying capture session without the JPEG surface")
                            createCaptureSession(camera, surface, reader, jpeg, chars, generation, includeJpeg = false)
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
        chars: CameraCharacteristics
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
                applyExposureControls(this, chars)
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
        displayRotationDegrees: Int
    ) {
        bgHandler.post {
            val camera = cameraDevice ?: return@post
            val session = captureSession ?: return@post
            val camId = activeCameraId ?: return@post
            val chars = activeCharacteristics ?: return@post
            val reader = rawReader
            val jpeg = jpegReader?.takeIf { jpegSurfaceInSession }

            val wantRaw = mode != CaptureMode.FILM_ONLY && reader != null
            val wantJpeg = mode != CaptureMode.RAW_ONLY && jpeg != null
            if (!wantRaw && !wantJpeg) {
                val reason = when {
                    mode == CaptureMode.FILM_ONLY -> "No JPEG surface on this lens; film capture unavailable"
                    reader == null -> "No RAW ImageReader available"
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
                                        sensorTimestampMs = SystemClock.uptimeMillis()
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
                                        characteristics = chars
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
                // JPEG beat the capture result (rare): stash briefly, trimmed by size.
                stashedJpegs.put(timestamp, bytes)?.let { /* evicted entry drops naturally */ }
                while (stashedJpegs.size > MAX_STASHED_JPEGS) {
                    stashedJpegs.remove(stashedJpegs.entries.first().key)
                }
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
                while (pendingStills.size > MAX_PENDING_ENTRIES) {
                    pendingStills.remove(pendingStills.entries.first().key)
                }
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
                        timeSeedSec = timeSeed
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
                trimPendingLocked()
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
                trimPendingLocked()
            }
            found
        }

        if (matchedImage != null) {
            dispatchEncode(timestamp, matchedImage, pending)
        }
    }

    private fun trimPendingLocked() {
        while (pendingImages.size > MAX_PENDING_ENTRIES) {
            val oldestKey = pendingImages.entries.first().key
            pendingImages.remove(oldestKey)?.let { evicted ->
                runCatching { evicted.close() }
            }
        }
        while (pendingResults.size > MAX_PENDING_ENTRIES) {
            val oldestKey = pendingResults.entries.first().key
            pendingResults.remove(oldestKey)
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
                        look = pending.look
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
        runCatching { captureSession?.close() }
        captureSession = null

        runCatching { cameraDevice?.close() }
        cameraDevice = null

        previewSurface = null
        activeCameraId = null
        activeCharacteristics = null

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
        private const val MAX_JPEG_DIMENSION = 4096
        private const val MAX_PREVIEW_WIDTH = 1920
        private const val MAX_PREVIEW_HEIGHT = 1440
        private const val TELEMETRY_INTERVAL_MS = 200L
    }
}
