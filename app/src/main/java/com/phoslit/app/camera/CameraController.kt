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
import com.phoslit.app.core.LookParams
import com.phoslit.app.core.RawEncoder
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
    private val onCaptureSaved: ((fileName: String, success: Boolean) -> Unit)? = null,
    private val onTelemetryUpdated: ((iso: Int?, exposureTimeNs: Long?) -> Unit)? = null
) {

    private data class PendingResult(
        val result: TotalCaptureResult,
        val look: LookParams?,
        val cameraId: String,
        val characteristics: CameraCharacteristics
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

    @Volatile
    private var cameraDevice: CameraDevice? = null

    @Volatile
    private var captureSession: CameraCaptureSession? = null

    @Volatile
    private var rawReader: ImageReader? = null

    @Volatile
    private var previewSurface: Surface? = null

    @Volatile
    private var activeCameraId: String? = null

    @Volatile
    private var activeCharacteristics: CameraCharacteristics? = null

    @Volatile
    private var openGeneration: Long = 0L

    private var lastTelemetryUpdateMs: Long = 0L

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

            activeCameraId = cameraId
            activeCharacteristics = chars
            previewSurface = surface
            rawReader = reader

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
                            createCaptureSession(camera, surface, reader, chars, generation)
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
        chars: CameraCharacteristics,
        generation: Long
    ) {
        try {
            val outputs = listOf(
                OutputConfiguration(surface),
                OutputConfiguration(reader.surface)
            )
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
                        captureSession = session
                        startPreview(camera, session, surface, chars)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.e(TAG, "Failed to configure CameraCaptureSession")
                        session.close()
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
                set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                if (afModes != null && afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) {
                    set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                }
                set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
                set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
            }

            session.setRepeatingRequest(
                requestBuilder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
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

    fun captureRaw(look: LookParams?) {
        bgHandler.post {
            val camera = cameraDevice ?: return@post
            val session = captureSession ?: return@post
            val reader = rawReader ?: return@post
            val camId = activeCameraId ?: return@post
            val chars = activeCharacteristics ?: return@post

            try {
                val requestBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(reader.surface)
                    previewSurface?.let { if (it.isValid) addTarget(it) }
                    set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                    set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
                    set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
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
                    },
                    bgHandler
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to issue RAW capture request", e)
                onCaptureSaved?.invoke("", false)
            }
        }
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
                } finally {
                    runCatching { image.close() }
                    onCaptureSaved?.invoke("$baseName.dng", success)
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
        ioExecutor.shutdown()
        bgThread.quitSafely()
    }

    companion object {
        private const val TAG = "CameraController"
        private const val RAW_MAX_IMAGES = 4
        private const val MAX_PENDING_ENTRIES = 6
        private const val MAX_PREVIEW_WIDTH = 1920
        private const val MAX_PREVIEW_HEIGHT = 1440
        private const val TELEMETRY_INTERVAL_MS = 200L
    }
}
