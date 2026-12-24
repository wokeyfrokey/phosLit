package com.phoslit.app.core

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.TotalCaptureResult
import android.media.Image

interface RawEncoder {
    /**
     * Encodes and saves the captured RAW image and accompanying look sidecar.
     * Implementations MUST NOT close [image]; CameraController owns [image.close].
     */
    fun encodeAndSave(
        baseName: String,
        image: Image,
        characteristics: CameraCharacteristics,
        result: TotalCaptureResult,
        cameraId: String,
        look: LookParams?,
        aspectRatio: AspectRatio = AspectRatio.RATIO_4_3
    )

    /**
     * Saves an already-baked film JPEG (from OffscreenFilmBaker) as
     * `<baseName>.jpg` into DCIM/phosLit atomically. Returns true on success.
     */
    fun saveFilmJpeg(baseName: String, jpegBytes: ByteArray, dateTakenMs: Long): Boolean
}
