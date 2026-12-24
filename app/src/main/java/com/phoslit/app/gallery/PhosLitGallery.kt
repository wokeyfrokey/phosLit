package com.phoslit.app.gallery

import android.app.Dialog
import android.content.ContentUris
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import android.provider.MediaStore
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import android.util.LruCache
import android.util.Size
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * phosLit-only mini gallery: strictly the photos this app captured in
 * DCIM/phosLit (never Camera, Screenshots, Downloads...).
 *
 * Zero third-party dependencies: MediaStore query + ContentResolver.loadThumbnail
 * + LruCache for the grid; BitmapFactory -> ImageDecoder -> loadThumbnail fallback
 * chain for the full-screen viewer so RAW-only .dng shots still display.
 * Two stacked views inside one dark Dialog: 3-column grid -> swipeable viewer
 * with Share and scoped-storage Delete (MediaStore.createDeleteRequest).
 */
object PhosLitGallery {

    data class Shot(
        val id: Long,
        val uri: Uri,
        val name: String,
        val isRaw: Boolean,
        val dateAddedSec: Long
    )

    /** Strict folder query: only DCIM/phosLit, published rows only, newest first. */
    fun queryShots(resolver: android.content.ContentResolver): MutableList<Shot> {
        val shots = mutableListOf<Shot>()
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_ADDED
        )
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? " +
            "AND ${MediaStore.MediaColumns.IS_PENDING} = 0"
        runCatching {
            resolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                arrayOf("%DCIM/phosLit%"),
                "${MediaStore.MediaColumns.DATE_ADDED} DESC, ${MediaStore.MediaColumns._ID} DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol) ?: "phos_$id"
                    shots += Shot(
                        id = id,
                        uri = ContentUris.withAppendedId(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id
                        ),
                        name = name,
                        isRaw = name.endsWith(".dng", ignoreCase = true),
                        dateAddedSec = cursor.getLong(dateCol)
                    )
                }
            }
        }
        return shots
    }

    fun show(
        activity: ComponentActivity,
        deleteLauncher: ActivityResultLauncher<IntentSenderRequest>,
        onClosed: () -> Unit
    ): Dialog? {
        val shots = queryShots(activity.contentResolver)
        if (shots.isEmpty()) {
            Toast.makeText(activity, "No phosLit photos yet", Toast.LENGTH_SHORT).show()
            return null
        }

        val density = activity.resources.displayMetrics.density
        val dp: (Int) -> Int = { value -> (value * density).toInt() }

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.black)
            setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT
            )
            addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            navigationBarColor = Color.BLACK
            statusBarColor = Color.BLACK
        }

        val root = FrameLayout(activity)
        root.setBackgroundColor(Color.BLACK)

        // ---------- Grid view ----------
        val grid = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        grid.addView(topBar(
            activity, dp,
            title = "phosLit",
            subtitleView = TextView(activity).apply {
                fontFeatureSettings = "tnum"
                setTextColor(0xFFA1A1A6.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                text = "${shots.size} · ${shots.count { !it.isRaw }} JPG · ${shots.count { it.isRaw }} RAW"
            },
            trailing = closeLabel(activity, dp) { dialog.dismiss() }
        ), LinearLayout.LayoutParams.MATCH_PARENT, dp(52))

        val gridList = RecyclerView(activity).apply {
            layoutManager = GridLayoutManager(activity, 3)
            addItemDecoration(object : RecyclerView.ItemDecoration() {
                override fun getItemOffsets(
                    outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State
                ) = outRect.set(dp(2), dp(2), dp(2), dp(2))
            })
            setBackgroundColor(Color.BLACK)
        }
        grid.addView(
            gridList,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        // ---------- Full-screen viewer ----------
        val viewer = FrameLayout(activity)
        viewer.visibility = View.GONE
        val pager = ViewPager2(activity)
        viewer.addView(
            pager,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val fileName = TextView(activity).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            letterSpacing = 0.04f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            isSingleLine = true
            fontFeatureSettings = "tnum"
        }
        val shotBadge = TextView(activity).apply {
            setTextColor(0xFFFF9F0A.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            letterSpacing = 0.1f
        }
        val viewerTop = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setBackgroundColor(0xCC000000.toInt())
        }
        viewerTop.addView(labelButton(activity, dp, "←") {
            viewer.visibility = View.GONE
            grid.visibility = View.VISIBLE
        })
        viewerTop.addView(fileName, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            .apply { marginStart = dp(8); marginEnd = dp(8) })
        viewerTop.addView(shotBadge)
        viewer.addView(
            viewerTop,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val viewerBottom = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(6), dp(8), dp(10))
            setBackgroundColor(0xCC000000.toInt())
        }
        val shareLabel = labelButton(activity, dp, "SHARE") { }
        val deleteLabel = labelButton(activity, dp, "DELETE") { }
        deleteLabel.setTextColor(0xFFFF453A.toInt())
        viewerBottom.addView(shareLabel)
        viewerBottom.addView(
            labelButton(activity, dp, "·") {
                viewer.visibility = View.GONE
                grid.visibility = View.VISIBLE
            }.apply { isEnabled = false }
        )
        viewerBottom.addView(deleteLabel)
        viewer.addView(
            viewerBottom,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )

        // ---------- Wiring ----------
        val thumbCache = object : LruCache<Long, Bitmap>(
            (Runtime.getRuntime().maxMemory() / 8 / 1024).toInt()
        ) {
            override fun sizeOf(key: Long, value: Bitmap) = value.byteCount / 1024
        }
        val scope: CoroutineScope = activity.lifecycleScope

        val viewerBitmaps = arrayOfNulls<Bitmap>(shots.size)

        fun applyViewerChrome(shot: Shot) {
            fileName.text = shot.name
            shotBadge.text = if (shot.isRaw) "RAW" else "JPG"
            shareLabel.setOnClickListener {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = if (shot.isRaw) "image/x-adobe-dng" else "image/jpeg"
                    putExtra(Intent.EXTRA_STREAM, shot.uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                activity.startActivity(Intent.createChooser(intent, "Share from phosLit"))
            }
            deleteLabel.setOnClickListener {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                runCatching {
                    val request = MediaStore.createDeleteRequest(
                        activity.contentResolver, listOf(shot.uri)
                    )
                    deleteLauncher.launch(
                        IntentSenderRequest.Builder(request.intentSender).build()
                    )
                    // Success is surfaced by the launcher callback; grid refresh
                    // happens through onClosed after the dialog exits.
                }.onFailure {
                    Toast.makeText(activity, "Delete unavailable: ${it.message}", Toast.LENGTH_SHORT)
                        .show()
                }
            }
        }

        gridList.adapter = GridAdapter(
            shots = shots,
            thumbCache = thumbCache,
            scope = scope,
            activity = activity,
            onClick = { position ->
                grid.visibility = View.GONE
                viewer.visibility = View.VISIBLE
                pager.setCurrentItem(position, false)
                applyViewerChrome(shots[position])
            }
        )

        pager.adapter = object : RecyclerView.Adapter<PageHolder>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder {
                // Explicit RecyclerView page root: ViewPager2 measures pages to the
                // full viewport, so the page container AND the image both need
                // MATCH_PARENT (adjustViewBounds stays off: it fights fixed bounds).
                val frame = FrameLayout(parent.context).apply {
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    setBackgroundColor(Color.BLACK)
                }
                val image = ImageView(parent.context).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    adjustViewBounds = false
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
                frame.addView(image)
                return PageHolder(frame, image)
            }

            override fun getItemCount() = shots.size

            override fun onBindViewHolder(holder: PageHolder, position: Int) {
                val shot = shots[position]
                holder.boundId = shot.id
                val cached = viewerBitmaps[position]
                if (cached != null && !cached.isRecycled) {
                    holder.image.setImageBitmap(cached)
                    return
                }
                // Immediate feedback: paint the cached grid thumbnail while the
                // full-size decode runs, then swap seamlessly on the main thread.
                holder.image.setImageBitmap(thumbCache.get(shot.id)?.takeIf { !it.isRecycled })
                scope.launch {
                    val bitmap = withContext(Dispatchers.IO) {
                        decodeForDisplay(activity, shot, 1440)
                    }
                    withContext(Dispatchers.Main) {
                        // Deliberately no dialog.isShowing gate: the first bind can
                        // race ahead of show() after setCurrentItem; only a recycled
                        // holder (id mismatch) may drop the decoded bitmap.
                        if (holder.boundId == shot.id && bitmap != null) {
                            viewerBitmaps[position] = bitmap
                            holder.image.setImageBitmap(bitmap)
                        } else {
                            bitmap?.recycle()
                        }
                    }
                }
            }
        }
        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                applyViewerChrome(shots[position])
            }
        })

        root.addView(grid, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        root.addView(viewer, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        dialog.setContentView(root)

        // Back: viewer -> grid -> dismiss, so the camera never gets a stray exit.
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                if (viewer.visibility == View.VISIBLE) {
                    viewer.visibility = View.GONE
                    grid.visibility = View.VISIBLE
                } else {
                    dialog.dismiss()
                }
                true
            } else {
                false
            }
        }
        dialog.setOnDismissListener {
            viewerBitmaps.filterNotNull().forEach { if (!it.isRecycled) it.recycle() }
            onClosed()
        }
        dialog.setOnShowListener {
            // Re-assert full-screen AFTER show(): some dialog themes resize the
            // window at first attach, which would letterbox the viewer page.
            dialog.window?.setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT
            )
            applyViewerChrome(shots.first())
        }
        dialog.show()
        return dialog
    }

    // ---------------- helpers ----------------

    private class PageHolder(val root: FrameLayout, val image: ImageView) :
        RecyclerView.ViewHolder(root) {
        var boundId: Long = -1L
    }

    private fun topBar(
        activity: ComponentActivity,
        dp: (Int) -> Int,
        title: String,
        subtitleView: TextView,
        trailing: View
    ): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), 0, dp(8), 0)
        setBackgroundColor(0xFF000000.toInt())
        addView(TextView(activity).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            letterSpacing = 0.08f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        val params = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        params.marginStart = dp(10)
        addView(subtitleView, params)
        addView(trailing)
    }

    private fun closeLabel(
        activity: ComponentActivity,
        dp: (Int) -> Int,
        onClick: () -> Unit
    ): TextView = labelButton(activity, dp, "CLOSE") {
        it.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        onClick()
    }

    private fun labelButton(
        activity: ComponentActivity,
        dp: (Int) -> Int,
        text: String,
        onClick: (View) -> Unit
    ): TextView = TextView(activity).apply {
        this.text = text
        setTextColor(0xFFFFFFFF.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        letterSpacing = 0.08f
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        minWidth = dp(44)
        minHeight = dp(44)
        setPadding(dp(12), 0, dp(12), 0)
        setOnClickListener { onClick(it) }
    }

    private class GridAdapter(
        private val shots: List<Shot>,
        private val thumbCache: LruCache<Long, Bitmap>,
        private val scope: CoroutineScope,
        private val activity: ComponentActivity,
        private val onClick: (Int) -> Unit
    ) : RecyclerView.Adapter<GridHolder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GridHolder {
            val cell = FrameLayout(parent.context)
            val image = ImageView(parent.context).apply {
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(0xFF101012.toInt())
            }
            cell.addView(
                image,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            val rawTag = TextView(parent.context).apply {
                text = "RAW"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 8f)
                letterSpacing = 0.12f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setBackgroundColor(0xB3000000.toInt())
                setPadding(6, 2, 6, 2)
                visibility = View.GONE
            }
            cell.addView(
                rawTag,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.START
                )
            )
            // Square cells: match the column width via post-layout measurement.
            cell.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                if (v.layoutParams.height != v.width && v.width > 0) {
                    val lp = v.layoutParams
                    lp.height = v.width
                    v.layoutParams = lp
                }
            }
            return GridHolder(cell, image, rawTag)
        }

        override fun getItemCount() = shots.size

        override fun onBindViewHolder(holder: GridHolder, position: Int) {
            val shot = shots[position]
            holder.rawTag.visibility = if (shot.isRaw) View.VISIBLE else View.GONE
            holder.itemView.setOnClickListener {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                onClick(holder.bindingAdapterPosition.coerceAtLeast(0))
            }
            val cached = thumbCache.get(shot.id)
            if (cached != null && !cached.isRecycled) {
                holder.image.setImageBitmap(cached)
                return
            }
            holder.image.setImageDrawable(null)
            holder.boundId = shot.id
            scope.launch(Dispatchers.IO) {
                val bitmap = runCatching {
                    activity.contentResolver.loadThumbnail(shot.uri, Size(360, 360), null)
                }.getOrNull() ?: decodeForDisplay(activity, shot, 360)
                withContext(Dispatchers.Main) {
                    if (holder.boundId == shot.id) {
                        if (bitmap != null) thumbCache.put(shot.id, bitmap)
                        holder.image.setImageBitmap(bitmap)
                    } else if (bitmap != null && thumbCache.get(shot.id) == null) {
                        // Stale bind (recycled holder): drop the private copy;
                        // anything already cached is shared and must survive.
                        bitmap.recycle()
                    }
                }
            }
        }
    }

    private class GridHolder(
        val cell: FrameLayout,
        val image: ImageView,
        val rawTag: TextView
    ) : RecyclerView.ViewHolder(cell) {
        var boundId: Long = -1L
    }

    /**
     * Decode for display at (<=) [targetLongEdge], EXIF-upright, with a full
     * fallback chain so EVERY media type in DCIM/phosLit renders:
     * 1. BitmapFactory with power-of-two inSampleSize (never a full 12MP heap hit).
     * 2. ImageDecoder (HEIF / JPEG_R / anything the platform decoder knows).
     * 3. MediaStore renderThumbnail via loadThumbnail — the only path that can
     *    display RAW Bayer .dng files (the encoder embeds a full-size JPEG preview
     *    that the media provider serves back).
     */
    private fun decodeForDisplay(
        activity: ComponentActivity,
        shot: Shot,
        targetLongEdge: Int
    ): Bitmap? {
        decodeViaBitmapFactory(activity, shot, targetLongEdge)?.let { return it }
        runCatching {
            val source = ImageDecoder.createSource(activity.contentResolver, shot.uri)
            ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                decoder.setTargetSize(targetLongEdge, targetLongEdge)
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE)
            }
        }.getOrNull()?.let { return it }
        return runCatching {
            activity.contentResolver.loadThumbnail(shot.uri, Size(targetLongEdge, targetLongEdge), null)
        }.getOrNull()
    }

    private fun decodeViaBitmapFactory(
        activity: ComponentActivity,
        shot: Shot,
        targetLongEdge: Int
    ): Bitmap? {
        return runCatching {
            // Bounds pass on its own stream: decodeStream consumes the InputStream,
            // so the pixel pass below MUST re-open a fresh one (a reused stream
            // here silently decodes nothing and returns null).
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            activity.contentResolver.openInputStream(shot.uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
            var sample = 1
            val longEdge = maxOf(bounds.outWidth, bounds.outHeight)
            while (longEdge / (sample * 2) >= targetLongEdge) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bitmap = activity.contentResolver.openInputStream(shot.uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            } ?: return@runCatching null
            // EXIF failures (e.g. odd DNG containers) must not lose a good decode.
            val orientation = runCatching {
                activity.contentResolver.openFileDescriptor(shot.uri, "r")?.use { fd ->
                    ExifInterface(fd.fileDescriptor)
                        .getAttributeInt(
                            ExifInterface.TAG_ORIENTATION,
                            ExifInterface.ORIENTATION_NORMAL
                        )
                } ?: ExifInterface.ORIENTATION_NORMAL
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
            val rotation = when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
            if (rotation == 0) bitmap else {
                val matrix = android.graphics.Matrix().apply { postRotate(rotation.toFloat()) }
                val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                if (rotated != bitmap) bitmap.recycle()
                rotated
            }
        }.getOrNull()
    }
}
