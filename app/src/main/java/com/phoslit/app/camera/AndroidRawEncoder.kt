package com.phoslit.app.camera

import android.content.ContentValues
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.ExifInterface
import android.media.Image
import android.os.Environment
import android.provider.MediaStore
import com.phoslit.app.core.AspectRatio
import com.phoslit.app.core.LookParams
import com.phoslit.app.core.RawEncoder
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.nio.charset.StandardCharsets

class AndroidRawEncoder(
    private val context: Context
) : RawEncoder {

    override fun encodeAndSave(
        baseName: String,
        image: Image,
        characteristics: CameraCharacteristics,
        result: TotalCaptureResult,
        cameraId: String,
        look: LookParams?,
        aspectRatio: AspectRatio
    ) {
        // The DNG is the precious artifact: if only the metadata sidecar fails,
        // log it but let the RAW save still report success (the negative is
        // already published to DCIM; failing the whole call would lie about it).
        writeDngAtomic(baseName, image, characteristics, result)
        try {
            writeSidecarAtomic(baseName, image, result, cameraId, look, aspectRatio)
        } catch (e: Exception) {
            android.util.Log.e("AndroidRawEncoder", "Sidecar write failed for $baseName", e)
        }
    }

    /**
     * Gallery-ready film print baked offscreen by the GPU. The frame arrives
     * already upright (rotation applied before the shader), so no EXIF rotate
     * tag is needed; capture time rides the MediaStore DATE_TAKEN column.
     */
    override fun saveFilmJpeg(baseName: String, jpegBytes: ByteArray, dateTakenMs: Long): Boolean {
        val resolver = context.contentResolver
        val fileName = "$baseName.jpg"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/phosLit")
            put(MediaStore.MediaColumns.DATE_TAKEN, dateTakenMs)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Failed to create MediaStore entry for $fileName")

        return try {
            resolver.openOutputStream(uri)?.use { stream ->
                stream.write(jpegBytes)
                stream.flush()
            } ?: throw IOException("Failed to open output stream for $uri")
            resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null,
                null
            )
            true
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    private fun writeDngAtomic(
        baseName: String,
        image: Image,
        characteristics: CameraCharacteristics,
        result: TotalCaptureResult
    ) {
        val resolver = context.contentResolver
        val fileName = "$baseName.dng"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/phosLit")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Failed to create MediaStore entry for $fileName")

        try {
            val out = resolver.openOutputStream(uri)
                ?: throw IOException("Failed to open output stream for $uri")
            out.use { stream ->
                DngCreator(characteristics, result).use { creator ->
                    val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                    creator.setOrientation(sensorOrientationToExif(sensorOrientation))
                    creator.writeImage(stream, image)
                }
            }

            val publishValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, publishValues, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    private fun writeSidecarAtomic(
        baseName: String,
        image: Image,
        result: TotalCaptureResult,
        cameraId: String,
        look: LookParams?,
        aspectRatio: AspectRatio
    ) {
        val resolver = context.contentResolver
        val fileName = "$baseName.json"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOCUMENTS}/phosLit")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values)
            ?: throw IOException("Failed to create MediaStore entry for $fileName")

        try {
            val json = JSONObject().apply {
                put("dngFile", "$baseName.dng")
                put("cameraId", cameraId)
                put("aspectRatio", aspectRatio.label)
                put("sensorTimestampNs", result.get(CaptureResult.SENSOR_TIMESTAMP) ?: image.timestamp)
                put("iso", result.get(CaptureResult.SENSOR_SENSITIVITY) ?: JSONObject.NULL)
                put("exposureTimeNs", result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: JSONObject.NULL)
                put("focalLengthMm", result.get(CaptureResult.LENS_FOCAL_LENGTH)?.toDouble() ?: JSONObject.NULL)
                if (look != null) {
                    put(
                        "look",
                        JSONObject().apply {
                            put("lutFileName", look.lutFileName ?: JSONObject.NULL)
                            put("intensity", look.intensity.toDouble())
                            put("grain", look.grain.toDouble())
                            put("halation", look.halation.toDouble())
                            put("vignette", look.vignette.toDouble())
                            // Non-destructive tone recipe (applied in-shader before the LUT).
                            put("exposureEv", look.exposureEv.toDouble())
                            put("brightness", look.brightness.toDouble())
                            put("contrast", look.contrast.toDouble())
                            put("highlights", look.highlights.toDouble())
                            put("shadows", look.shadows.toDouble())
                            put("warmth", look.warmth.toDouble())
                            // Optional optical film-emulation layer (neutral = pure LUT path).
                            put("bloom", look.bloom.toDouble())
                            put("chromaAberration", look.chromaAberration.toDouble())
                            put("grainSize", look.grainSize.toDouble())
                            put("fade", look.fade.toDouble())
                            // Vintage optical/photochemical physics layer.
                            put("lensSoftness", look.lensSoftness.toDouble())
                            put("highlightRolloff", look.highlightRolloff.toDouble())
                            put("colorGrain", look.colorGrain.toDouble())
                            put("lightLeak", look.lightLeak.toDouble())
                            put("blackFloor", look.blackFloor.toDouble())
                            // Lightroom-style grading suite recipe.
                            put("whites", look.whites.toDouble())
                            put("blacks", look.blacks.toDouble())
                            put("tint", look.tint.toDouble())
                            put("vibrance", look.vibrance.toDouble())
                            put("saturation", look.saturation.toDouble())
                            put("clarity", look.clarity.toDouble())
                            put("dehaze", look.dehaze.toDouble())
                            put("splitShadowHue", look.splitShadowHue.toDouble())
                            put("splitShadowSat", look.splitShadowSat.toDouble())
                            put("splitHighlightHue", look.splitHighlightHue.toDouble())
                            put("splitHighlightSat", look.splitHighlightSat.toDouble())
                            put("splitBalance", look.splitBalance.toDouble())
                            put("hslHue", bandJson(look.hslHue))
                            put("hslSat", bandJson(look.hslSat))
                            put("hslLum", bandJson(look.hslLum))
                            put("curveLuma", bandJson(look.curveLuma))
                            put("curveRed", bandJson(look.curveRed))
                            put("curveGreen", bandJson(look.curveGreen))
                            put("curveBlue", bandJson(look.curveBlue))
                            // Advanced analog physics.
                            put("grainClump", look.grainClump.toDouble())
                            put("halationContrast", look.halationContrast.toDouble())
                            put("paperDmaxTint", look.paperDmaxTint.toDouble())
                            put("cornerSoftness", look.cornerSoftness.toDouble())
                            put("pushPull", look.pushPull.toDouble())
                        }
                    )
                } else {
                    put("look", JSONObject.NULL)
                }
            }

            val out = resolver.openOutputStream(uri)
                ?: throw IOException("Failed to open output stream for $uri")
            out.use { stream ->
                stream.write(json.toString(2).toByteArray(StandardCharsets.UTF_8))
                stream.flush()
            }

            val publishValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, publishValues, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    private fun bandJson(values: FloatArray): JSONArray {
        val arr = JSONArray()
        for (v in values) arr.put(v.toDouble())
        return arr
    }

    private fun sensorOrientationToExif(degrees: Int): Int = when ((degrees % 360 + 360) % 360) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }
}
