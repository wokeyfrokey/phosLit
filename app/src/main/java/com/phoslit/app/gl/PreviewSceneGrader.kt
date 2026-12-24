package com.phoslit.app.gl

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import com.phoslit.app.core.CubeLut
import com.phoslit.app.core.LookParams
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * Grades the preset-editor carousel's static reference scenes (res/raw
 * preview_scene_1..3) through OffscreenFilmBaker — literally the same shader
 * chain that produces exported prints — on a dedicated EGL worker thread.
 *
 * Design rules:
 *  - Decoded sources are cached EXIF-upright at preview resolution (long edge
 *    ~768 px), so swiping never re-decodes and a 24 MP drop-in can't OOM.
 *  - Requests coalesce per scene: a slider drag posts dozens of changes; only
 *    the newest one survives a short debounce, and a bake already in flight is
 *    never duplicated (GL readback is synchronous on the worker).
 *  - Missing raw resources degrade to a null result; the UI shows a hint card.
 */
class PreviewSceneGrader(context: Context) {

    companion object {
        const val SCENE_COUNT = 3
        private const val TARGET_LONG_EDGE = 768
        private const val DEBOUNCE_MS = 80L
        /** Fixed grain seed: identical recipe -> identical pixels across pages. */
        private const val STATIC_TIME_SEED = 0.25f
    }

    private val appContext = context.applicationContext
    private val workerThread = HandlerThread("phos-preview-grader").apply { start() }
    private val worker = Handler(workerThread.looper)
    private val main = Handler(Looper.getMainLooper())

    private val baker = OffscreenFilmBaker()

    // Guarded by the worker thread for writes; reads only hop through post().
    private val sources = arrayOfNulls<Bitmap>(SCENE_COUNT + 1)
    private val pending = arrayOfNulls<Runnable>(SCENE_COUNT + 1)

    /** Upright downsampled source bitmap for a scene (null when file missing). */
    fun requestSource(scene: Int, onResult: (Bitmap?) -> Unit) {
        if (scene !in 1..SCENE_COUNT) {
            main.post { onResult(null) }
            return
        }
        worker.post {
            val bmp = sources[scene] ?: loadScene(scene)?.also { sources[scene] = it }
            main.post { onResult(bmp) }
        }
    }

    /** Debounced, coalesced grade of one scene with the caller's current recipe. */
    fun requestGrade(
        scene: Int,
        look: LookParams,
        lut: CubeLut,
        onGraded: (Bitmap?) -> Unit
    ) {
        if (scene !in 1..SCENE_COUNT) return
        pending[scene]?.let { worker.removeCallbacks(it) }
        val job = Runnable {
            pending[scene] = null
            val src = sources[scene] ?: loadScene(scene)?.also { sources[scene] = it }
            if (src == null) {
                main.post { onGraded(null) }
                return@Runnable
            }
            val graded = baker.bakePreview(src, look, lut, STATIC_TIME_SEED)
            main.post { onGraded(graded) }
        }
        pending[scene] = job
        worker.postDelayed(job, DEBOUNCE_MS)
    }

    fun shutdown() {
        worker.post {
            for (i in 1..SCENE_COUNT) {
                pending[i]?.let { worker.removeCallbacks(it) }
                pending[i] = null
            }
            baker.release()
            for (i in 1..SCENE_COUNT) {
                sources[i]?.takeIf { !it.isRecycled }?.recycle()
                sources[i] = null
            }
        }
        workerThread.quitSafely()
    }

    /**
     * Decodes res/raw/preview_scene_N downsampled to TARGET_LONG_EDGE and
     * pre-rotates to EXIF-upright orientation once (cheap at preview size).
     * Must run on the worker thread (disk I/O + bitmap allocs).
     */
    private fun loadScene(scene: Int): Bitmap? = runCatching {
        val resId = appContext.resources.getIdentifier(
            "preview_scene_$scene", "raw", appContext.packageName
        )
        if (resId == 0) return null
        val bytes = appContext.resources.openRawResource(resId).use { input ->
            val out = ByteArrayOutputStream(input.available().coerceAtLeast(16 * 1024))
            input.copyTo(out)
            out.toByteArray()
        }
        if (bytes.isEmpty()) return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= TARGET_LONG_EDGE) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null

        val orientation = runCatching {
            ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(-90f); m.postScale(-1f, 1f) }
            else -> Unit
        }
        if (!m.isIdentity) {
            val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true)
            if (rotated != decoded) decoded.recycle()
            decoded = rotated
        }
        decoded
    }.getOrNull()
}
