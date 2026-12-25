package com.phoslit.app

import android.Manifest
import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.transition.ChangeBounds
import android.transition.Fade
import android.transition.TransitionManager
import android.transition.TransitionSet
import android.util.Size
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TouchDelegate
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.graphics.Typeface
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.addCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.slider.Slider
import com.phoslit.app.camera.AndroidRawEncoder
import com.phoslit.app.camera.CameraController
import com.phoslit.app.camera.RawLensInfo
import com.phoslit.app.camera.ZoomStep
import com.phoslit.app.core.AspectRatio
import com.phoslit.app.core.CaptureMode
import com.phoslit.app.core.CubeLut
import com.phoslit.app.core.LookParams
import com.phoslit.app.core.LutParser
import com.phoslit.app.core.ParamMetadata
import com.phoslit.app.core.RawEncoder
import com.phoslit.app.core.ViewfinderRenderer
import com.phoslit.app.databinding.ActivityMainBinding
import com.phoslit.app.gallery.PhosLitGallery
import com.phoslit.app.gl.GlesViewfinder
import com.phoslit.app.gl.PreviewSceneGrader
import com.phoslit.app.lut.BuiltInFilmLuts
import com.phoslit.app.lut.KotlinLutParser
import com.phoslit.app.templates.FilmTemplate
import com.phoslit.app.templates.PresetAdapter
import com.phoslit.app.templates.PresetArchive
import com.phoslit.app.templates.PresetIcon
import com.phoslit.app.templates.TemplateStore
import com.phoslit.app.ui.MotionSpec
import com.phoslit.app.updater.GitHubUpdater
import com.phoslit.app.updater.UpdateInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    // Core abstraction seams (single injection point for v2.0 Rust/Vulkan upgrades)
    private lateinit var viewfinder: ViewfinderRenderer
    private lateinit var lutParser: LutParser
    private lateinit var rawEncoder: RawEncoder
    private lateinit var cameraController: CameraController
    private lateinit var templateStore: TemplateStore
    private lateinit var presetAdapter: PresetAdapter
    private lateinit var updater: GitHubUpdater

    private var templates: MutableList<FilmTemplate> = mutableListOf()
    private var activeTemplate: FilmTemplate? = null
    private var draftTemplate: FilmTemplate? = null
    private var isEditorOpen: Boolean = false

    /** Accordion state for the per-parameter info drawers: one row open at a time. */
    private var openParamDrawer: LinearLayout? = null
    private var openParamToggle: ImageView? = null
    private var editorTab = 0 // 0 = LUT, 1 = Light, 2 = Curve, 3 = Color, 4 = Effects
    private var isUpdatingSlidersProgrammatically: Boolean = false

    // ---- Grading suite state ----
    private var curveChannel = 0 // 0 = LUMA, 1 = R, 2 = G, 3 = B
    private var selectedHslBand = 0
    private var histogramOn = false
    private var beforeAfterBypass = false
    private var bypassHoldX = 0f
    private var bypassHoldY = 0f
    private var bypassHoldSlot: Int? = null // null = live page, 1..3 = scene page
    private val activateBypassRunnable = Runnable { enterBeforeAfter() }

    // ---- Preview carousel: page 0 live viewfinder + pages 1..3 graded scenes ----
    private var previewGrader: PreviewSceneGrader? = null
    private val carouselPages = arrayOfNulls<View>(4)
    private val sceneViews = arrayOfNulls<ImageView>(4)
    private val sceneHints = arrayOfNulls<TextView>(4)
    private val sceneSourceCache = arrayOfNulls<Bitmap>(4)
    private val sceneGradedCache = arrayOfNulls<Bitmap>(4)
    private val sceneOriginalViews = arrayOfNulls<ImageView>(4)
    private val dotViews = mutableListOf<View>()

    // ---- DaVinci-style split-compare wipe (editor + preview only) ----
    private var splitCompareOn = false
    private var splitCompareX = 0.5f
    private var splitDragging = false

    private var rawLenses: List<RawLensInfo> = emptyList()
    private var zoomSteps: List<ZoomStep> = emptyList()
    private var selectedZoomIndex: Int = 0
    private var selectedCameraId: String? = null
    private var configurePreviewSurface: ((Size) -> Surface)? = null

    private var cachedUpdateInfo: UpdateInfo? = null
    private var statusHideJob: Job? = null
    private var identityLut: CubeLut? = null
    private var lutLoadGeneration = 0

    /** The LUT currently painted into the viewfinder; handed to the offscreen baker. */
    private var activeLutForBake: CubeLut? = null
    private var captureMode = CaptureMode.RAW_PLUS_FILM
    private var aspectRatio = AspectRatio.RATIO_4_3

    /** Tap-to-focus reticle overlay on the live page (viewfinder-only chrome). */
    private var focusReticle: com.phoslit.app.ui.views.FocusReticleView? = null

    /** Open mini-gallery dialog, tracked so a completed delete can close it. */
    private var galleryDialog: Dialog? = null

    /** uptimeMillis of the last ORIGINAL bypass release (focus-tap suppression). */
    private var lastBypassExitMs = 0L

    /** True once a gesture grows a second pointer (pinch), killing tap intent. */
    private var gestureMultiPointer = false

    /**
     * Single-tap detector for Camera2 tap-to-focus on the live viewfinder.
     * Fed from the activity's dispatchTouchEvent, so it observes every gesture
     * no matter which child (the pager included) consumes the stream.
     * onSingleTapConfirmed waits out the long-press timeout so a before/after
     * hold never also burns a focus tap.
     */
    private val focusGestureDetector by lazy {
        GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    requestViewfinderFocus(e)
                    return true
                }
            }
        )
    }

    /** Scoped-storage delete confirmation from the mini gallery (API 30+ flow). */
    private val galleryDeleteLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        when (result.resultCode) {
            android.app.Activity.RESULT_OK -> {
                showStatusPill("Photo deleted")
                // The gallery list would be stale after a removal: close it so
                // the next open requeries (dismiss also refreshes the thumb).
                galleryDialog?.dismiss() ?: refreshGalleryThumb()
            }
            else -> showStatusPill("Delete cancelled")
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            initializeLensesAndOpenCamera()
        } else {
            showStatusPill("Camera permission required for RAW capture", persistent = true)
        }
    }

    private val importCubeLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            importCubeFromUri(uri)
        }
    }

    // ---- .phoslit preset sharing (self-contained ZIP: params + custom cube) ----
    private var pendingExportTemplate: FilmTemplate? = null

    private val exportPresetLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri: Uri? ->
        if (uri != null) {
            writePresetArchive(uri)
        } else {
            pendingExportTemplate = null
        }
    }

    private val importPresetLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            importPresetFromUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()

        // Single composition root for core implementations
        lutParser = KotlinLutParser()
        rawEncoder = AndroidRawEncoder(applicationContext)
        viewfinder = GlesViewfinder(this)
        templateStore = TemplateStore(applicationContext)
        updater = GitHubUpdater(
            context = this,
            githubOwner = BuildConfig.GITHUB_OWNER,
            githubRepo = BuildConfig.GITHUB_REPO,
            githubToken = BuildConfig.GITHUB_PAT
        )
        identityLut = lutParser.createIdentity(17)

        cameraController = CameraController(
            context = applicationContext,
            rawEncoder = rawEncoder,
            onCaptureSaved = { fileName, success, detail ->
                runOnUiThread {
                    if (fileName.isBlank()) {
                        showStatusPill(if (success) "Capture started" else "Capture failed: $detail")
                    } else if (fileName.endsWith(".jpg")) {
                        showStatusPill(
                            if (success) "Saved Film JPG"
                            else "Film bake failed: ${detail ?: "unknown"} (RAW kept)"
                        )
                    } else if (success) {
                        showStatusPill("Saved $fileName")
                    } else {
                        showStatusPill("RAW capture failed: ${detail ?: "encode error"}")
                    }
                    if (success && fileName.isNotBlank()) refreshGalleryThumb()
                }
            },
            onTelemetryUpdated = { iso, exposureNs ->
                runOnUiThread {
                    binding.tvTelemetryInfo.text = formatTelemetry(iso, exposureNs)
                }
            }
        )

        setupViewfinder()
        setupTelemetryBar()
        setupCaptureModeBadge()
        setupAspectRatioBadge()
        setupGalleryButton()
        setupPresetCarousel()
        setupShutterDeck()
        setupInlineEditor()

        // Native-style back stack: the editor is a dock state, not an activity —
        // back closes the editor first, only then leaves the camera.
        onBackPressedDispatcher.addCallback(this) {
            if (isEditorOpen) {
                closeInlineEditor(discardChanges = true)
            } else {
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        }

        loadInitialTemplates()
        ensureCameraPermissionAndStart()
        checkForUpdates(manual = false)
        // A .phoslit tapped from Files/WhatsApp/Telegram lands here on cold start.
        handleViewIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        viewfinder.onResume()
        refreshGalleryThumb()
        if (hasCameraPermission() && configurePreviewSurface != null) {
            openSelectedCameraIfReady()
        } else if (!hasCameraPermission()) {
            // Permission revoked from system settings while we were away: never
            // crash, just tell the user why the viewfinder is dark.
            showStatusPill("Camera permission required — grant it in Settings")
        }
    }

    override fun onPause() {
        cameraController.close()
        viewfinder.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        statusHideJob?.cancel()
        previewGrader?.shutdown()
        previewGrader = null
        cameraController.release()
        viewfinder.release()
        super.onDestroy()
    }

    private fun applySystemBarInsets() {
        val initialTopPadding = binding.topTelemetryBar.paddingTop
        val initialBottomPadding = binding.thumbDeckContainer.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootLayout) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.topTelemetryBar.updatePadding(top = initialTopPadding + bars.top)
            binding.thumbDeckContainer.updatePadding(bottom = initialBottomPadding + bars.bottom)
            insets
        }
    }

    private fun setupViewfinder() {
        // Page 0 of the preview carousel hosts the live GL viewfinder; pages
        // 1..3 grade res/raw reference scenes through the export shader path.
        val livePage = FrameLayout(this).apply {
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(
                viewfinder.view,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            // Focus reticle sits above the GL surface: pure overlay chrome,
            // never clickable, never part of any baked output.
            focusReticle = com.phoslit.app.ui.views.FocusReticleView(context).also {
                addView(
                    it,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }
        }
        carouselPages[0] = livePage
        setupPreviewPager()
        viewfinder.setOnSurfaceReadyListener { surfaceConfigurer ->
            configurePreviewSurface = surfaceConfigurer
            if (hasCameraPermission()) {
                openSelectedCameraIfReady()
            }
        }
    }

    private class PreviewPageHolder(view: View) : RecyclerView.ViewHolder(view)

    private fun setupPreviewPager() {
        previewGrader = PreviewSceneGrader(this)
        binding.previewPager.apply {
            // All four pages stay retained: the GL viewfinder must never be
            // detached-recycled mid-session and scene bitmaps stay warm.
            offscreenPageLimit = 3
            setUserInputEnabled(false) // swiping is an editor-only affordance
            adapter = object : RecyclerView.Adapter<PreviewPageHolder>() {
                override fun getItemCount(): Int = 4
                override fun getItemViewType(position: Int): Int = position
                override fun onCreateViewHolder(
                    parent: ViewGroup,
                    viewType: Int
                ): PreviewPageHolder = PreviewPageHolder(
                    carouselPages[viewType] ?: buildScenePage(viewType)
                        .also { carouselPages[viewType] = it }
                )

                override fun onBindViewHolder(holder: PreviewPageHolder, position: Int) {
                    // Stable identity: one cached page view per position.
                    ensureSceneGraded(position)
                }
            }
            registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) {
                    updateCarouselChrome(position)
                    ensureSceneGraded(position)
                }
            })
        }
        buildPaginationDots()
        binding.btnPagerPrev.setOnClickListener {
            val current = binding.previewPager.currentItem
            if (current > 0) binding.previewPager.setCurrentItem(current - 1, true)
        }
        binding.btnPagerNext.setOnClickListener {
            val current = binding.previewPager.currentItem
            if (current < carouselPages.size - 1) {
                binding.previewPager.setCurrentItem(current + 1, true)
            }
        }
        binding.btnToggleSplit.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            setSplitCompare(!splitCompareOn)
        }
        // Explicit press-and-hold compare affordance (top-right action row). It
        // reuses the page-hold bypass pipeline so LIVE and SCENE pages behave the
        // same as pressing the image itself, just without stealing the swipe.
        binding.btnHoldOriginal.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.isPressed = true
                    bypassHoldSlot = binding.previewPager.currentItem.takeIf { it > 0 }
                    cancelBypassHold()
                    binding.root.postDelayed(activateBypassRunnable, 120L)
                    view.animate().scaleX(0.96f).scaleY(0.96f)
                        .setDuration(MotionSpec.duration(MotionSpec.FAST_MS / 2))
                        .setInterpolator(MotionSpec.SPRING).start()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    exitBeforeAfter()
                    view.animate().scaleX(1f).scaleY(1f)
                        .setDuration(MotionSpec.duration(MotionSpec.FAST_MS))
                        .setInterpolator(MotionSpec.SPRING).start()
                    true
                }
                else -> false
            }
        }
        MotionSpec.attachPressScale(binding.btnToggleSplit)
        applyTouchTargetExpansions()
        setupSplitDividerTouch()
        // Before/After press-hold lives on the live page now (the pager's
        // RecyclerView consumes touches before previewContainer ever sees them).
        attachBeforeAfterHold(carouselPages[0], null)
    }

    /** Static reference scene page: graded ImageView + graceful missing-file hint. */
    private fun buildScenePage(scene: Int): View {
        val page = FrameLayout(this).apply {
            // ViewPager2 pages must fill the viewport; be explicit for the
            // RecyclerView-generated layout params.
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        // Split-compare needs an original layer BEHIND the graded image: the
        // graded view gets clipped at the divider so the raw frame shows left.
        val original = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        sceneOriginalViews[scene] = original
        page.addView(original)
        val image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val hint = TextView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            gravity = Gravity.CENTER
            letterSpacing = 0.1f
            setLineSpacing(0f, 1.4f)
            text = "SCENE $scene\nDrop preview_scene_$scene.jpg\ninto res/raw/"
            setTextColor(ContextCompat.getColor(context, R.color.phos_text_muted))
            textSize = 11f
            typeface = Typeface.MONOSPACE
        }
        page.addView(image)
        page.addView(hint)
        sceneViews[scene] = image
        sceneHints[scene] = hint
        attachBeforeAfterHold(page, scene)
        // Prime the ungraded original so the hold-compare never waits on disk.
        previewGrader?.requestSource(scene) { source ->
            sceneSourceCache[scene] = source
            applySceneSplitClips()
        }
        return page
    }

    /**
     * Before/After press-and-hold, shared by every carousel page. `scene` null
     * bypasses the live shader; otherwise the page swaps to its raw bitmap.
     */
    private fun attachBeforeAfterHold(target: View?, scene: Int?) {
        target?.setOnTouchListener { _, event ->
            if (!isEditorOpen) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    bypassHoldX = event.x
                    bypassHoldY = event.y
                    bypassHoldSlot = scene
                    binding.root.postDelayed(activateBypassRunnable, 260L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (kotlin.math.abs(event.x - bypassHoldX) > 30f ||
                        kotlin.math.abs(event.y - bypassHoldY) > 30f
                    ) cancelBypassHold()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    exitBeforeAfter()
                    true
                }
                else -> false
            }
        }
    }

    /** Debounced offscreen re-grade of whichever static page is on screen. */
    private fun ensureSceneGraded(position: Int) {
        if (position !in 1..PreviewSceneGrader.SCENE_COUNT) return
        val grader = previewGrader ?: return
        val lut = activeLutForBake ?: identityLut ?: return
        grader.requestGrade(position, currentLookParams(), lut) { graded ->
            if (graded == null) {
                // Scene file missing/unreadable: keep the friendly hint card.
                sceneHints[position]?.visibility = View.VISIBLE
                return@requestGrade
            }
            val stale = sceneGradedCache[position]
            sceneGradedCache[position] = graded
            // Hold-compare shows the source; the graded frame applies on release.
            if (!(beforeAfterBypass && bypassHoldSlot == position)) {
                sceneViews[position]?.setImageBitmap(graded)
                sceneHints[position]?.visibility = View.GONE
                // Fresh drawable: re-assert the split clip on the graded layer.
                applySceneSplitClips()
            }
            if (stale != null && stale !== graded && !stale.isRecycled) stale.recycle()
        }
    }

    /** Every look/LUT mutation funnels through here while the editor is open. */
    private fun refreshScenePreviews() {
        if (!isEditorOpen) return
        ensureSceneGraded(binding.previewPager.currentItem)
    }

    private fun buildPaginationDots() {
        val density = resources.displayMetrics.density
        val dotSize = (7f * density).toInt()
        val gap = (4f * density).toInt()
        for (i in carouselPages.indices) {
            val dot = View(this).apply {
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_pager_dot)
                layoutParams = LinearLayout.LayoutParams(dotSize, dotSize).apply {
                    if (i > 0) marginStart = gap
                }
            }
            binding.pagerDotsPill.addView(dot)
            dotViews.add(dot)
        }
        updateCarouselChrome(0)
    }

    private fun updateCarouselChrome(position: Int) {
        binding.tvSceneBadge.text = if (position == 0) "LIVE" else "SCENE $position"
        val amber = ContextCompat.getColor(this, R.color.phos_accent_amber)
        val mutedWhite = ColorStateList.valueOf(0x66FFFFFF.toInt())
        dotViews.forEachIndexed { index, dot ->
            dot.backgroundTintList =
                if (index == position) ColorStateList.valueOf(amber) else mutedWhite
        }
        binding.btnPagerPrev.alpha = if (position == 0) 0.3f else 0.85f
        binding.btnPagerNext.alpha =
            if (position == carouselPages.size - 1) 0.3f else 0.85f
    }

    // ---- DaVinci-style split-compare wipe -------------------------------------

    /** Toggle the wipe. Active: divider starts centered at 0.5. Inactive: -1 off. */
    private fun setSplitCompare(active: Boolean) {
        if (active == splitCompareOn) return
        splitCompareOn = active
        if (active) {
            splitCompareX = 0.5f
            binding.splitCompareOverlay.visibility = View.VISIBLE
            binding.btnToggleSplit.setBackgroundResource(R.drawable.bg_pill_active)
            binding.btnToggleSplit.setTextColor(
                ContextCompat.getColor(this, R.color.phos_accent_amber)
            )
        } else {
            splitDragging = false
            binding.previewPager.requestDisallowInterceptTouchEvent(false)
            // A drag may have locked the pager right before the wipe was turned
            // off from elsewhere (second finger on the toggle): restore input so
            // the editor carousel never stays frozen with no divider to scrub.
            if (isEditorOpen) binding.previewPager.setUserInputEnabled(true)
            binding.splitCompareOverlay.visibility = View.GONE
            binding.btnToggleSplit.setBackgroundResource(R.drawable.bg_pager_dots_pill)
            binding.btnToggleSplit.setTextColor(
                ContextCompat.getColor(this, R.color.phos_text_secondary)
            )
        }
        applySplitGeometry()
    }

    /** Push the current divider position to the shader + the scene clip layers. */
    private fun applySplitGeometry() {
        viewfinder.setCompareSplit(if (splitCompareOn) splitCompareX else -1f)
        if (!splitCompareOn) {
            applySceneSplitClips()
            return
        }
        val overlay = binding.splitCompareOverlay
        if (overlay.width <= 0) {
            overlay.post { applySplitGeometry() }
            return
        }
        val px = splitCompareX * overlay.width
        binding.splitDividerShadow.translationX = px - binding.splitDividerShadow.width / 2f
        binding.splitDividerLine.translationX = px - binding.splitDividerLine.width / 2f
        // The handle rides at 40% height (clear of the top pill row, the centered
        // chevrons and the bottom dots) and is clamped so its labels can never
        // be pushed outside the active preview area or onto another pill zone.
        val group = binding.splitDividerGroup
        val margin = (8f * resources.displayMetrics.density)
        val left = (px - group.width / 2f).coerceIn(margin, (overlay.width - group.width - margin).coerceAtLeast(margin))
        group.translationX = left
        group.translationY = overlay.height * 0.40f - group.height / 2f
        applySceneSplitClips()
    }

    /**
     * Static pages fake the wipe in the view layer: the graded ImageView is
     * clip-bounded to the divider's right side while an identical-layout raw
     * ImageView underneath shows the untouched source. Fraction-of-view-x
     * matches the shader's vScreenUv.x, so LIVE and SCENE pages line up.
     */
    private fun applySceneSplitClips() {
        for (scene in 1..PreviewSceneGrader.SCENE_COUNT) {
            val graded = sceneViews[scene] ?: continue
            val original = sceneOriginalViews[scene] ?: continue
            val src = sceneSourceCache[scene]
            if (!splitCompareOn || src == null || src.isRecycled) {
                graded.clipBounds = null
                original.visibility = View.GONE
                continue
            }
            original.setImageBitmap(src)
            original.visibility = View.VISIBLE
            if (graded.width <= 0) {
                graded.post { applySceneSplitClips() }
            } else {
                graded.clipBounds = Rect(
                    (splitCompareX * graded.width).toInt(), 0, graded.width, graded.height
                )
            }
        }
    }

    /**
     * Grows every small floating control toward a >=44dp touch box *without*
     * moving or resizing the visible capsule. Growth is applied vertically for
     * pills that sit inside horizontal rows (so click zones never overlap a
     * neighbour) and in both axes for free-standing controls with clear space.
     */
    private fun applyTouchTargetExpansions() = with(binding) {
        // Free-standing: chevrons have clear space on all sides.
        expandTouch(btnPagerPrev, 12, 12)
        expandTouch(btnPagerNext, 12, 12)
        // Top-right action row: pad vertically only (the pills are 8dp apart).
        expandTouch(btnToggleSplit, 0, 20)
        expandTouch(btnHoldOriginal, 0, 20)
        // Editor header: the 40dp icon pills grow sideways by exactly their
        // inter-pill gaps (4dp) so hit boxes meet but never overlap a neighbour;
        // SAVE is already ~48dp wide and needs nothing.
        expandTouch(btnEditorDuplicate, 4, 0)
        expandTouch(btnEditorDelete, 4, 0)
        expandTouch(btnEditorClose, 8, 0)
        // Editor header + equal-width 5-tab bar.
        expandTouch(tabLut, 0, 10)
        expandTouch(tabLight, 0, 10)
        expandTouch(tabCurve, 0, 10)
        expandTouch(tabColor, 0, 10)
        expandTouch(tabEffects, 0, 10)
        expandTouch(btnResetCurve, 0, 14)
        expandTouch(tabCurveLuma, 0, 14)
        expandTouch(tabCurveRed, 0, 14)
        expandTouch(tabCurveGreen, 0, 14)
        expandTouch(tabCurveBlue, 0, 14)
    }

    /** Hit-box padding applied through the parent's TouchDelegate (post-layout). */
    private fun expandTouch(view: View, growWDp: Int, growHDp: Int) {
        if (growWDp <= 0 && growHDp <= 0) return
        view.post {
            val parent = view.parent as? View ?: return@post
            val d = resources.displayMetrics.density
            val rect = Rect()
            view.getHitRect(rect)
            if (growHDp > 0) rect.inset(0, -(growHDp * d / 2f).roundToInt())
            if (growWDp > 0) rect.inset(-(growWDp * d / 2f).roundToInt(), 0)
            parent.touchDelegate = TouchDelegate(rect, view)
        }
    }

    /**
     * Divider gestures: DOWN within +/-24dp of the line captures the whole
     * stream and scrubs the wipe; anywhere else returns false so the touch
     * falls through to the ViewPager2 for normal page swiping.
     */
    private fun setupSplitDividerTouch() {
        val slopPx = 24f * resources.displayMetrics.density
        binding.splitCompareOverlay.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!splitCompareOn) return@setOnTouchListener false
                    val w = binding.splitCompareOverlay.width
                    splitDragging = w > 0 &&
                        kotlin.math.abs(event.x - splitCompareX * w) <= slopPx
                    if (splitDragging) {
                        // Belt and braces: no accidental page swipe mid-scrub.
                        binding.previewPager.requestDisallowInterceptTouchEvent(true)
                        binding.previewPager.setUserInputEnabled(false)
                    }
                    splitDragging
                }
                MotionEvent.ACTION_MOVE -> {
                    if (splitDragging && splitCompareOn) {
                        val w = binding.splitCompareOverlay.width
                        if (w > 0) {
                            splitCompareX = (event.x / w).coerceIn(0.02f, 0.98f)
                            applySplitGeometry()
                        }
                    }
                    splitDragging
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    // Cleanup runs unconditionally: splitCompareOn can flip to
                    // false (toggle tap / mode hop) while a drag still holds the
                    // pager locked; an early return here used to strand
                    // setUserInputEnabled(false) and freeze the carousel.
                    val consumed = splitDragging
                    splitDragging = false
                    binding.previewPager.requestDisallowInterceptTouchEvent(false)
                    if (isEditorOpen) binding.previewPager.setUserInputEnabled(true)
                    consumed
                }
                else -> false
            }
        }
    }

    private fun setupTelemetryBar() {
        binding.tvUpdateBadge.text = BuildConfig.GIT_SHA
        binding.tvUpdateBadge.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val available = cachedUpdateInfo
            if (available != null) {
                showUpdateDialog(available)
            } else {
                checkForUpdates(manual = true)
            }
        }
    }

    private fun setupPresetCarousel() {
        presetAdapter = PresetAdapter(
            onPresetClick = { template, isAlreadyActive ->
                if (isAlreadyActive) {
                    binding.rvPresets.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    openInlineEditor(template)
                } else {
                    binding.rvPresets.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    selectTemplate(template)
                }
            },
            onAddNewClick = {
                binding.rvPresets.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                val created = templateStore.createNewTemplate(templates.size)
                templates = templateStore.upsertTemplate(created)
                selectTemplate(created)
                openInlineEditor(created)
            }
        )

        binding.rvPresets.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvPresets.adapter = presetAdapter
    }

    private fun setupShutterDeck() {
        binding.btnQuickEdit.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            activeTemplate?.let { current -> openInlineEditor(current) }
        }

        binding.btnShutter.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            triggerShutterFlash()
            cameraController.capture(
                mode = captureMode,
                look = currentLookParams(),
                lut = activeLutForBake ?: identityLut ?: return@setOnClickListener,
                displayRotationDegrees = displayRotationDegrees(),
                aspectRatio = aspectRatio
            )
        }
        MotionSpec.attachPressScale(binding.btnShutter)

        binding.btnQuickImportLut.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            importCubeLauncher.launch(arrayOf("*/*"))
        }
    }

    private fun setupInlineEditor() {
        binding.btnEditorIcon.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            showIconPickerDialog()
        }

        binding.btnEditorImportLut.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            importCubeLauncher.launch(arrayOf("*/*"))
        }

        binding.btnEditorSave.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            commitEditorDraft()
        }

        binding.btnEditorClose.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            closeInlineEditor(discardChanges = true)
        }

        binding.btnEditorDuplicate.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            duplicateActiveDraft()
        }

        binding.btnEditorDelete.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            deleteActivePreset()
        }

        // ---- .phoslit self-contained preset export / import ----
        binding.btnExportPreset.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            exportActivePreset()
        }

        binding.btnImportPreset.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            importPresetLauncher.launch(arrayOf("*/*"))
        }

        // Category tabs: LUT | Light | Curve | Color | Effects.
        binding.tabLut.setOnClickListener { selectEditorTab(0) }
        binding.tabLight.setOnClickListener { selectEditorTab(1) }
        binding.tabCurve.setOnClickListener { selectEditorTab(2) }
        binding.tabColor.setOnClickListener { selectEditorTab(3) }
        binding.tabEffects.setOnClickListener { selectEditorTab(4) }

        // ---- Film / LUT sliders ----
        binding.sliderIntensity.addOnChangeListener { _, value, _ ->
            binding.tvIntensityValue.setText("${value.roundToInt()}%")
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(intensity = value / 100f) }
            }
        }

        binding.sliderGrain.addOnChangeListener { _, value, _ ->
            binding.tvGrainValue.setText(value.roundToInt().toString())
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(grain = value / 100f) }
            }
        }

        binding.sliderHalation.addOnChangeListener { _, value, _ ->
            binding.tvHalationValue.setText(value.roundToInt().toString())
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(halation = value / 100f) }
            }
        }

        binding.sliderVignette.addOnChangeListener { _, value, _ ->
            binding.tvVignetteValue.setText(value.roundToInt().toString())
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(vignette = value / 100f) }
            }
        }

        // ---- Tone sliders (applied in-shader before the 3D LUT) ----
        binding.sliderExposure.addOnChangeListener { _, value, _ ->
            binding.tvExposureValue.setText(formatSigned(value / 10f, 1, "EV"))
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(exposureEv = value / 10f) }
            }
        }

        binding.sliderBrightness.addOnChangeListener { _, value, _ ->
            binding.tvBrightnessValue.setText(formatSignedInt(value))
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(brightness = value / 100f) }
            }
        }

        binding.sliderContrast.addOnChangeListener { _, value, _ ->
            binding.tvContrastValue.setText(value.roundToInt().toString())
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(contrast = value / 100f) }
            }
        }

        binding.sliderHighlights.addOnChangeListener { _, value, _ ->
            binding.tvHighlightsValue.setText(formatSignedInt(value))
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(highlights = value / 100f) }
            }
        }

        binding.sliderShadows.addOnChangeListener { _, value, _ ->
            binding.tvShadowsValue.setText(formatSignedInt(value))
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(shadows = value / 100f) }
            }
        }

        binding.sliderWarmth.addOnChangeListener { _, value, _ ->
            binding.tvWarmthValue.setText(formatSignedInt(value))
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(warmth = value / 100f) }
            }
        }

        // Tapping a slider's label resets that parameter to its neutral default.
        binding.labelExposure.setOnClickListener { resetToneParam(ToneParam.EXPOSURE) }
        binding.labelBrightness.setOnClickListener { resetToneParam(ToneParam.BRIGHTNESS) }
        binding.labelContrast.setOnClickListener { resetToneParam(ToneParam.CONTRAST) }
        binding.labelHighlights.setOnClickListener { resetToneParam(ToneParam.HIGHLIGHTS) }
        binding.labelShadows.setOnClickListener { resetToneParam(ToneParam.SHADOWS) }
        binding.labelWarmth.setOnClickListener { resetToneParam(ToneParam.WARMTH) }
        binding.labelIntensity.setOnClickListener { resetSliderParam(binding.sliderIntensity, 100f) }
        binding.labelGrain.setOnClickListener { resetSliderParam(binding.sliderGrain, 8f) }
        binding.labelHalation.setOnClickListener { resetSliderParam(binding.sliderHalation, 15f) }
        binding.labelVignette.setOnClickListener { resetSliderParam(binding.sliderVignette, 18f) }

        // ---- Optics sliders (optional film-emulation layer; neutral = pure .cube path) ----
        binding.sliderBloom.addOnChangeListener { _, value, _ ->
            binding.tvBloomValue.setText(value.roundToInt().toString())
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(bloom = value / 100f) }
            }
        }

        binding.sliderChroma.addOnChangeListener { _, value, _ ->
            binding.tvChromaValue.setText(value.roundToInt().toString())
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(chromaAberration = value / 100f) }
            }
        }

        binding.sliderGrainSize.addOnChangeListener { _, value, _ ->
            binding.tvGrainSizeValue.setText(
                String.format(Locale.US, "%.1fx", value / 100f))
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(grainSize = value / 100f) }
            }
        }

        binding.sliderFade.addOnChangeListener { _, value, _ ->
            binding.tvFadeValue.setText(value.roundToInt().toString())
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(fade = value / 100f) }
            }
        }

        binding.sliderSoftness.addOnChangeListener { _, value, _ ->
            binding.tvSoftnessValue.setText(value.roundToInt().toString())
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(lensSoftness = value / 100f) }
            }
        }

        binding.sliderRolloff.addOnChangeListener { _, value, _ ->
            binding.tvRolloffValue.setText(value.roundToInt().toString())
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(highlightRolloff = value / 100f) }
            }
        }

        binding.sliderColorGrain.addOnChangeListener { _, value, _ ->
            binding.tvColorGrainValue.setText(value.roundToInt().toString())
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(colorGrain = value / 100f) }
            }
        }

        binding.sliderLightLeak.addOnChangeListener { _, value, _ ->
            binding.tvLightLeakValue.setText(value.roundToInt().toString())
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(lightLeak = value / 100f) }
            }
        }

        binding.sliderBlackFloor.addOnChangeListener { _, value, _ ->
            binding.tvBlackFloorValue.setText(value.roundToInt().toString())
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(blackFloor = value / 100f) }
            }
        }

        // ---- Advanced analog physics (OPTICS tab tail) ----
        binding.sliderGrainClump.addOnChangeListener { _, value, _ ->
            binding.tvGrainClumpValue.setText(value.roundToInt().toString())
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(grainClump = value / 100f) }
            }
        }
        binding.sliderHalationContrast.addOnChangeListener { _, value, _ ->
            binding.tvHalationContrastValue.setText(value.roundToInt().toString())
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(halationContrast = value / 100f) }
            }
        }
        binding.sliderPaperDmax.addOnChangeListener { _, value, _ ->
            binding.tvPaperDmaxValue.setText(value.roundToInt().toString())
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(paperDmaxTint = value / 100f) }
            }
        }
        binding.sliderCornerSoftness.addOnChangeListener { _, value, _ ->
            binding.tvCornerSoftnessValue.setText(value.roundToInt().toString())
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(cornerSoftness = value / 100f) }
            }
        }
        binding.sliderPushPull.addOnChangeListener { _, value, _ ->
            binding.tvPushPullValue.setText(formatPushPull(value))
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(pushPull = value / 50f) }
            }
        }

        binding.labelBloom.setOnClickListener { resetSliderParam(binding.sliderBloom, 0f) }
        binding.labelChroma.setOnClickListener { resetSliderParam(binding.sliderChroma, 0f) }
        binding.labelGrainSize.setOnClickListener { resetSliderParam(binding.sliderGrainSize, 100f) }
        binding.labelFade.setOnClickListener { resetSliderParam(binding.sliderFade, 0f) }
        binding.labelSoftness.setOnClickListener { resetSliderParam(binding.sliderSoftness, 0f) }
        binding.labelRolloff.setOnClickListener { resetSliderParam(binding.sliderRolloff, 0f) }
        binding.labelColorGrain.setOnClickListener { resetSliderParam(binding.sliderColorGrain, 0f) }
        binding.labelLightLeak.setOnClickListener { resetSliderParam(binding.sliderLightLeak, 0f) }
        binding.labelBlackFloor.setOnClickListener { resetSliderParam(binding.sliderBlackFloor, 0f) }
        binding.labelGrainClump.setOnClickListener { resetSliderParam(binding.sliderGrainClump, 0f) }
        binding.labelHalationContrast.setOnClickListener { resetSliderParam(binding.sliderHalationContrast, 0f) }
        binding.labelPaperDmax.setOnClickListener { resetSliderParam(binding.sliderPaperDmax, 0f) }
        binding.labelCornerSoftness.setOnClickListener { resetSliderParam(binding.sliderCornerSoftness, 0f) }
        binding.labelPushPull.setOnClickListener { resetSliderParam(binding.sliderPushPull, 0f) }

        // ---- Grading suite sliders (Cube: whites/blacks; Color: presence + split; HSL: bands) ----
        binding.sliderWhites.addOnChangeListener { _, value, _ ->
            binding.tvWhitesValue.setText(formatSignedInt(value))
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(whites = value / 100f) }
            }
        }
        binding.sliderBlacks.addOnChangeListener { _, value, _ ->
            binding.tvBlacksValue.setText(formatSignedInt(value))
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(blacks = value / 100f) }
            }
        }
        binding.sliderTint.addOnChangeListener { _, value, _ ->
            binding.tvTintValue.setText(formatSignedInt(value))
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(tint = value / 100f) }
            }
        }
        binding.sliderVibrance.addOnChangeListener { _, value, _ ->
            binding.tvVibranceValue.setText(formatSignedInt(value))
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(vibrance = value / 100f) }
            }
        }
        binding.sliderSaturation.addOnChangeListener { _, value, _ ->
            binding.tvSaturationValue.setText(value.roundToInt().toString())
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(saturation = value / 100f) }
            }
        }
        binding.sliderClarity.addOnChangeListener { _, value, _ ->
            binding.tvClarityValue.setText(formatSignedInt(value))
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(clarity = value / 100f) }
            }
        }
        binding.sliderDehaze.addOnChangeListener { _, value, _ ->
            binding.tvDehazeValue.setText(formatSignedInt(value))
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(dehaze = value / 100f) }
            }
        }
        binding.sliderSplitShadowHue.addOnChangeListener { _, value, _ ->
            binding.tvSplitShadowHueValue.setText(value.roundToInt().toString())
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(splitShadowHue = value) }
            }
        }
        binding.sliderSplitShadowSat.addOnChangeListener { _, value, _ ->
            binding.tvSplitShadowSatValue.setText(value.roundToInt().toString())
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(splitShadowSat = value / 100f) }
            }
        }
        binding.sliderSplitHighlightHue.addOnChangeListener { _, value, _ ->
            binding.tvSplitHighlightHueValue.setText(value.roundToInt().toString())
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(splitHighlightHue = value) }
            }
        }
        binding.sliderSplitHighlightSat.addOnChangeListener { _, value, _ ->
            binding.tvSplitHighlightSatValue.setText(value.roundToInt().toString())
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(splitHighlightSat = value / 100f) }
            }
        }
        binding.sliderSplitBalance.addOnChangeListener { _, value, _ ->
            binding.tvSplitBalanceValue.setText(formatSignedInt(value))
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(splitBalance = value / 100f) }
            }
        }
        // (The three HSL band sliders are wired in setupGradingControls.)

        // Tap-label reset for the grading rows.
        binding.labelWhites.setOnClickListener { resetSliderParam(binding.sliderWhites, 0f) }
        binding.labelBlacks.setOnClickListener { resetSliderParam(binding.sliderBlacks, 0f) }
        binding.labelTint.setOnClickListener { resetSliderParam(binding.sliderTint, 0f) }
        binding.labelVibrance.setOnClickListener { resetSliderParam(binding.sliderVibrance, 0f) }
        binding.labelSaturation.setOnClickListener { resetSliderParam(binding.sliderSaturation, 100f) }
        binding.labelClarity.setOnClickListener { resetSliderParam(binding.sliderClarity, 0f) }
        binding.labelDehaze.setOnClickListener { resetSliderParam(binding.sliderDehaze, 0f) }
        binding.labelSplitShadowHue.setOnClickListener { resetSliderParam(binding.sliderSplitShadowHue, 30f) }
        binding.labelSplitShadowSat.setOnClickListener { resetSliderParam(binding.sliderSplitShadowSat, 0f) }
        binding.labelSplitHighlightHue.setOnClickListener { resetSliderParam(binding.sliderSplitHighlightHue, 210f) }
        binding.labelSplitHighlightSat.setOnClickListener { resetSliderParam(binding.sliderSplitHighlightSat, 0f) }
        binding.labelSplitBalance.setOnClickListener { resetSliderParam(binding.sliderSplitBalance, 0f) }
        binding.labelHslHue.setOnClickListener { resetSliderParam(binding.sliderHslHue, 0f) }
        binding.labelHslSat.setOnClickListener { resetSliderParam(binding.sliderHslSat, 0f) }
        binding.labelHslLum.setOnClickListener { resetSliderParam(binding.sliderHslLum, 0f) }

        setupGradingControls()
        bindEditableValuePills()
        setupParamInfoDrawers()

        setupHardwareExposureControls()
    }

    // ============ Per-parameter info drawers ============

    /** Attaches the expandable "what does this do" drawer to every slider row. */
    private fun setupParamInfoDrawers() = with(binding) {
        listOf(
            sliderIntensity, sliderExposure, sliderBrightness, sliderContrast,
            sliderHighlights, sliderShadows, sliderWhites, sliderBlacks,
            sliderWarmth, sliderTint, sliderVibrance, sliderSaturation,
            sliderHslHue, sliderHslSat, sliderHslLum,
            sliderSplitShadowHue, sliderSplitShadowSat,
            sliderSplitHighlightHue, sliderSplitHighlightSat, sliderSplitBalance,
            sliderClarity, sliderDehaze, sliderHalation, sliderBloom,
            sliderChroma, sliderGrain, sliderGrainSize, sliderGrainClump,
            sliderColorGrain, sliderFade, sliderPaperDmax, sliderSoftness,
            sliderCornerSoftness, sliderRolloff, sliderLightLeak, sliderPushPull,
            sliderVignette, sliderBlackFloor, sliderHalationContrast
        ).forEach { attachParamInfo(it) }
    }

    /**
     * Builds the info toggle (inside the row header, between label and pill) and
     * the collapsed drawer (below the slider) entirely in code, so all 39 inline
     * rows stay layout-XML untouched. Tap target: full header height x 44dp wide.
     */
    private fun attachParamInfo(slider: Slider) {
        val suffix = resources.getResourceEntryName(slider.id).removePrefix("slider")
        val info = ParamMetadata.forSliderSuffix(suffix) ?: return
        val card = slider.parent as? LinearLayout ?: return
        val header = card.getChildAt(0) as? LinearLayout ?: return
        if (header.findViewById<ImageView>(R.id.paramInfoToggle) != null) return
        val d = resources.displayMetrics.density
        val idle = ContextCompat.getColor(this, R.color.phos_info_idle)
        val amber = ContextCompat.getColor(this, R.color.phos_accent_amber)

        val toggle = ImageView(this).apply {
            id = R.id.paramInfoToggle
            setImageResource(R.drawable.ic_param_info)
            imageTintList = ColorStateList.valueOf(idle)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            alpha = 0.9f
            isClickable = true
            isFocusable = false
            contentDescription = "What does $suffix do?"
            layoutParams = LinearLayout.LayoutParams(
                (44 * d).roundToInt(), LinearLayout.LayoutParams.MATCH_PARENT
            )
        }
        header.addView(toggle, 1)

        val drawer = LinearLayout(this).apply {
            id = R.id.paramInfoDrawer
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, (10 * d).roundToInt(), 0, (4 * d).roundToInt())
        }
        drawer.addView(View(this).apply {
            setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.phos_hairline))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (1 * d).roundToInt().coerceAtLeast(1)
            )
        })
        drawer.addView(infoText(info.description, R.color.phos_text_label, 12f, (10 * d).roundToInt()))
        drawer.addView(infoText(info.effect, R.color.phos_text_secondary, 12f, (6 * d).roundToInt()))
        drawer.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_param_fun_fact)
            setPadding((10 * d).roundToInt(), (8 * d).roundToInt(), (10 * d).roundToInt(), (8 * d).roundToInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (9 * d).roundToInt() }
            addView(TextView(this@MainActivity).apply {
                text = "FUN FACT"
                setTextColor(amber)
                textSize = 10f
                letterSpacing = 0.08f
                typeface = Typeface.DEFAULT_BOLD
            })
            addView(infoText(info.funFact, R.color.phos_text_secondary, 11.5f, (3 * d).roundToInt()))
        })
        card.addView(drawer)

        toggle.setOnClickListener {
            // Accordion: the tab group roots the transition so rows that get
            // pushed down glide with the drawer instead of snapping.
            val opening = drawer.visibility != View.VISIBLE
            collapseParamDrawer()
            if (opening) {
                beginDrawerTransition((card.parent as? ViewGroup) ?: card)
                drawer.visibility = View.VISIBLE
                openParamDrawer = drawer
                openParamToggle = toggle
                toggle.imageTintList = ColorStateList.valueOf(amber)
                toggle.animate().rotation(180f)
                    .setDuration(MotionSpec.duration(MotionSpec.FAST_MS))
                    .setInterpolator(MotionSpec.SPRING)
                    .start()
                revealDrawer(drawer)
            }
        }
    }

    private fun infoText(
        text: String,
        colorRes: Int,
        sizeSp: Float,
        topMarginPx: Int
    ) = TextView(this).apply {
        this.text = text
        setTextColor(ContextCompat.getColor(this@MainActivity, colorRes))
        textSize = sizeSp
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = topMarginPx }
    }

    private fun collapseParamDrawer() {
        val drawer = openParamDrawer ?: return
        val toggle = openParamToggle
        beginDrawerTransition(drawer)
        drawer.visibility = View.GONE
        openParamDrawer = null
        openParamToggle = null
        toggle?.imageTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, R.color.phos_info_idle)
        )
        toggle?.animate()?.rotation(0f)
            ?.setDuration(MotionSpec.duration(MotionSpec.FAST_MS))
            ?.setInterpolator(MotionSpec.SPRING)
            ?.start()
    }

    /** Spring-eased bounds + fade so neighboring rows glide instead of jumping. */
    private fun beginDrawerTransition(root: ViewGroup) {
        if (!MotionSpec.animatorsEnabled()) return
        val set = TransitionSet().apply {
            ordering = TransitionSet.ORDERING_TOGETHER
            addTransition(
                ChangeBounds()
                    .setDuration(MotionSpec.MEDIUM_MS)
                    .setInterpolator(MotionSpec.SPRING)
            )
            addTransition(
                Fade()
                    .setDuration(MotionSpec.FAST_MS)
                    .setInterpolator(MotionSpec.SPRING)
            )
        }
        TransitionManager.beginDelayedTransition(root, set)
    }

    /** Minimal reveal nudge: only scrolls when the drawer falls outside the pool. */
    private fun revealDrawer(drawer: View) {
        drawer.postDelayed({
            var parent = drawer.parent
            while (parent != null && parent !is NestedScrollView) parent = parent.parent
            val pool = parent as? NestedScrollView ?: return@postDelayed
            val rect = Rect()
            rect.set(0, 0, drawer.width, drawer.height)
            pool.offsetDescendantRectToMyCoords(drawer, rect)
            val overflow = rect.bottom - (pool.height - pool.paddingBottom)
            if (overflow > 0) {
                pool.smoothScrollBy(
                    0,
                    overflow + (12 * resources.displayMetrics.density).roundToInt()
                )
            }
        }, MotionSpec.duration(MotionSpec.MEDIUM_MS) + 40L)
    }

    /** Alpha dip on the row's value pill so a label-tap reset reads as confirmation. */
    private fun flashRowPill(slider: Slider) {
        val card = slider.parent as? ViewGroup ?: return
        val header = card.getChildAt(0) as? ViewGroup ?: return
        for (i in 0 until header.childCount) {
            val child = header.getChildAt(i)
            if (child is EditText) {
                MotionSpec.flashPill(child)
                return
            }
        }
    }

    /**
     * Makes every parameter pill typeable: parse -> clamp/snap through the Slider
     * (single source of truth, so its existing listener refreshes both the pill and
     * LookParams) -> restore canonical text. No TextWatchers anywhere, so there is
     * no slider<->text recursion path.
     */
    private fun bindEditableValuePills() = with(binding) {
        val plain: (Float) -> String = { it.roundToInt().toString() }
        bindEditablePill(tvExposureValue, sliderExposure, suffix = "EV") { formatSigned(it / 10f, 1, "EV") }
        bindEditablePill(tvBrightnessValue, sliderBrightness, formatter = ::formatSignedInt)
        bindEditablePill(tvContrastValue, sliderContrast, formatter = plain)
        bindEditablePill(tvHighlightsValue, sliderHighlights, formatter = ::formatSignedInt)
        bindEditablePill(tvShadowsValue, sliderShadows, formatter = ::formatSignedInt)
        bindEditablePill(tvWarmthValue, sliderWarmth, formatter = ::formatSignedInt)
        bindEditablePill(tvIntensityValue, sliderIntensity, suffix = "%") { "${it.roundToInt()}%" }
        bindEditablePill(tvGrainValue, sliderGrain, formatter = plain)
        bindEditablePill(tvHalationValue, sliderHalation, formatter = plain)
        bindEditablePill(tvVignetteValue, sliderVignette, formatter = plain)
        bindEditablePill(tvBloomValue, sliderBloom, formatter = plain)
        bindEditablePill(tvChromaValue, sliderChroma, formatter = plain)
        bindEditablePill(tvSoftnessValue, sliderSoftness, formatter = plain)
        bindEditablePill(tvRolloffValue, sliderRolloff, formatter = plain)
        bindEditablePill(tvGrainSizeValue, sliderGrainSize, suffix = "x") {
            String.format(Locale.US, "%.1fx", it / 100f)
        }
        bindEditablePill(tvFadeValue, sliderFade, formatter = plain)
        bindEditablePill(tvColorGrainValue, sliderColorGrain, formatter = plain)
        bindEditablePill(tvLightLeakValue, sliderLightLeak, formatter = plain)
        bindEditablePill(tvBlackFloorValue, sliderBlackFloor, formatter = plain)
        // Grading suite pills.
        bindEditablePill(tvWhitesValue, sliderWhites, formatter = ::formatSignedInt)
        bindEditablePill(tvBlacksValue, sliderBlacks, formatter = ::formatSignedInt)
        bindEditablePill(tvTintValue, sliderTint, formatter = ::formatSignedInt)
        bindEditablePill(tvVibranceValue, sliderVibrance, formatter = ::formatSignedInt)
        bindEditablePill(tvSaturationValue, sliderSaturation, formatter = plain)
        bindEditablePill(tvClarityValue, sliderClarity, formatter = ::formatSignedInt)
        bindEditablePill(tvDehazeValue, sliderDehaze, formatter = ::formatSignedInt)
        bindEditablePill(tvSplitShadowHueValue, sliderSplitShadowHue, formatter = plain)
        bindEditablePill(tvSplitShadowSatValue, sliderSplitShadowSat, formatter = plain)
        bindEditablePill(tvSplitHighlightHueValue, sliderSplitHighlightHue, formatter = plain)
        bindEditablePill(tvSplitHighlightSatValue, sliderSplitHighlightSat, formatter = plain)
        bindEditablePill(tvSplitBalanceValue, sliderSplitBalance, formatter = ::formatSignedInt)
        bindEditablePill(tvHslHueValue, sliderHslHue, formatter = ::formatSignedInt)
        bindEditablePill(tvHslSatValue, sliderHslSat, formatter = ::formatSignedInt)
        bindEditablePill(tvHslLumValue, sliderHslLum, formatter = ::formatSignedInt)
        // Advanced analog physics pills (push/pull commits in stops: +1.5 -> slider 75).
        bindEditablePill(tvGrainClumpValue, sliderGrainClump, formatter = plain)
        bindEditablePill(tvHalationContrastValue, sliderHalationContrast, formatter = plain)
        bindEditablePill(tvPaperDmaxValue, sliderPaperDmax, formatter = plain)
        bindEditablePill(tvCornerSoftnessValue, sliderCornerSoftness, formatter = plain)
        bindEditablePill(
            tvPushPullValue,
            sliderPushPull,
            formatter = ::formatPushPull,
            parse = { raw -> raw.toFloatOrNull()?.let { stops -> (stops * 50f).roundToInt().toFloat() } }
        )
    }

    /** Slider value (-200..200) -> signed stop label like "+1.5" / "-0.0". */
    private fun formatPushPull(sliderValue: Float): String =
        String.format(Locale.US, "%+.1f", sliderValue / 50f)

    private fun bindEditablePill(
        pill: EditText,
        slider: Slider,
        suffix: String = "",
        parse: (String) -> Float? = { it.toFloatOrNull() },
        formatter: (Float) -> String,
    ) {
        val commit = {
            val cleaned = pill.text.toString().trim()
                .removeSuffix(suffix)
                .replace(',', '.')
            val typed = parse(cleaned)
            // toFloatOrNull happily accepts "NaN" / "Infinity" text; a
            // non-finite pill value must never reach the slider or the draft.
            if (typed != null && typed.isFinite()) {
                // Slider clamps to range and snaps to stepSize itself; its change
                // listener then pushes the value to the draft look + viewfinder.
                slider.value = typed
            }
            pill.setText(formatter(slider.value))
            pill.clearFocus()
            hideKeyboardFrom(pill)
        }
        pill.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                binding.root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                commit()
                true
            } else {
                false
            }
        }
        pill.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) commit() }
    }

    private fun hideKeyboardFrom(view: View) {
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    private enum class ToneParam { EXPOSURE, BRIGHTNESS, CONTRAST, HIGHLIGHTS, SHADOWS, WARMTH }

    private fun resetToneParam(param: ToneParam) {
        binding.root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        when (param) {
            ToneParam.EXPOSURE -> binding.sliderExposure.value = 0f
            ToneParam.BRIGHTNESS -> binding.sliderBrightness.value = 0f
            ToneParam.CONTRAST -> binding.sliderContrast.value = 100f
            ToneParam.HIGHLIGHTS -> binding.sliderHighlights.value = 0f
            ToneParam.SHADOWS -> binding.sliderShadows.value = 0f
            ToneParam.WARMTH -> binding.sliderWarmth.value = 0f
        }
        val pill = when (param) {
            ToneParam.EXPOSURE -> binding.tvExposureValue
            ToneParam.BRIGHTNESS -> binding.tvBrightnessValue
            ToneParam.CONTRAST -> binding.tvContrastValue
            ToneParam.HIGHLIGHTS -> binding.tvHighlightsValue
            ToneParam.SHADOWS -> binding.tvShadowsValue
            ToneParam.WARMTH -> binding.tvWarmthValue
        }
        MotionSpec.flashPill(pill)
    }

    /** Shared tap-label reset: same CLOCK_TICK feedback as the tone rows; the
     *  slider listener then refreshes pill text and the draft look in one hop. */
    private fun resetSliderParam(
        slider: com.google.android.material.slider.Slider,
        neutral: Float
    ) {
        binding.root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        slider.value = neutral
        flashRowPill(slider)
    }

    private fun selectEditorTab(tab: Int) {
        if (tab == editorTab) return
        editorTab = tab
        binding.root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        val groups = listOf(
            binding.lutTabGroup,
            binding.lightTabGroup,
            binding.curveTabGroup,
            binding.colorTabGroup,
            binding.effectsTabGroup
        )
        MotionSpec.swapPanels(
            groups.firstOrNull { it !== groups[tab] && it.visibility == View.VISIBLE },
            groups[tab]
        )
        val activeBg = R.drawable.bg_pill_active
        val idleBg = R.drawable.bg_pill_translucent
        val amber = ContextCompat.getColor(this, R.color.phos_accent_amber)
        val muted = ContextCompat.getColor(this, R.color.phos_text_secondary)
        val tabs = listOf(
            binding.tabLut,
            binding.tabLight,
            binding.tabCurve,
            binding.tabColor,
            binding.tabEffects
        )
        tabs.forEachIndexed { idx, view ->
            view.setBackgroundResource(if (idx == tab) activeBg else idleBg)
            view.setTextColor(if (idx == tab) amber else muted)
        }

        if (tab == 2) pushCurveToView()
        if (tab == 3) pushHslToSliders()
        applyHistogramEnabled()
    }

    /** Histogram readback only runs when the user toggled it on in the LUT tab. */
    private fun applyHistogramEnabled() {
        val active = histogramOn && isEditorOpen && editorTab == 0
        viewfinder.setHistogramEnabled(active)
        binding.histogramView.visibility = if (active) View.VISIBLE else View.GONE
    }

    /** Wire the grading controls and per-tab Reset (long-press resets all fields). */
    private fun setupGradingControls() {
        binding.btnHistogramToggle.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            histogramOn = !histogramOn
            val amber = ContextCompat.getColor(this, R.color.phos_accent_amber)
            val muted = ContextCompat.getColor(this, R.color.phos_text_secondary)
            binding.btnHistogramToggle.setTextColor(if (histogramOn) amber else muted)
            applyHistogramEnabled()
        }
        viewfinder.setHistogramFrameListener { pixels, w, h ->
            if (histogramOn) binding.histogramView.submitFrame(pixels, w, h)
        }

        val onLongResetAll = View.OnLongClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            resetAllLookFields()
            true
        }

        // RESET LUT: clears only LUT tab fields (intensity + active LUT).
        binding.btnResetCube.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            resetLutTab()
        }
        binding.btnResetCube.setOnLongClickListener(onLongResetAll)

        // RESET LIGHT: clears only Light tab fields.
        binding.btnResetLight.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            resetLightTab()
        }
        binding.btnResetLight.setOnLongClickListener(onLongResetAll)

        // ---- Curve channel tabs ----
        binding.tabCurveLuma.setOnClickListener { selectCurveChannel(0) }
        binding.tabCurveRed.setOnClickListener { selectCurveChannel(1) }
        binding.tabCurveGreen.setOnClickListener { selectCurveChannel(2) }
        binding.tabCurveBlue.setOnClickListener { selectCurveChannel(3) }

        binding.toneCurveView.onCurveChanged = { points ->
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook {
                    when (curveChannel) {
                        0 -> copy(curveLuma = points)
                        1 -> copy(curveRed = points)
                        2 -> copy(curveGreen = points)
                        else -> copy(curveBlue = points)
                    }
                }
            }
        }

        binding.btnResetCurve.setOnClickListener { resetCurveChannel() }
        binding.btnResetCurve.setOnLongClickListener(onLongResetAll)

        // RESET COLOR: clears only Color tab fields (WB, saturation/mix, HSL, split toning).
        binding.btnResetColor.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            resetColorTab()
        }
        binding.btnResetColor.setOnLongClickListener(onLongResetAll)

        // ---- HSL band chips ----
        buildHslChips()
        binding.sliderHslHue.addOnChangeListener { _, value, _ -> writeHslBand(0, value / 100f) }
        binding.sliderHslSat.addOnChangeListener { _, value, _ -> writeHslBand(1, value / 100f) }
        binding.sliderHslLum.addOnChangeListener { _, value, _ -> writeHslBand(2, value / 100f) }
        binding.btnResetHsl.setOnClickListener { resetHsl() }
        binding.btnResetHsl.setOnLongClickListener(onLongResetAll)

        // RESET EFFECTS: clears only Effects tab fields (Lens & Glow, Grain, Paper & Frame).
        binding.btnResetEffects.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            resetEffectsTab()
        }
        binding.btnResetEffects.setOnLongClickListener(onLongResetAll)

        // Before/After press-hold is attached per carousel page in setupPreviewPager().
    }

    private fun resetLutTab() {
        binding.sliderIntensity.value = 100f
        updateDraftLook { copy(lutFileName = null, intensity = 1f) }
        binding.tvEditorLutName.text = "LUT: Identity (None)"
        identityLut?.let { pushLutToViewfinder(it) }
        binding.tvActiveLutBadge.text = "Identity"
    }

    private fun resetLightTab() {
        binding.sliderExposure.value = 0f
        binding.sliderBrightness.value = 0f
        binding.sliderContrast.value = 100f
        binding.sliderHighlights.value = 0f
        binding.sliderShadows.value = 0f
        binding.sliderWhites.value = 0f
        binding.sliderBlacks.value = 0f
        binding.sliderRolloff.value = 0f
        binding.sliderDehaze.value = 0f
        binding.sliderPushPull.value = 0f
    }

    private fun resetColorTab() {
        binding.sliderWarmth.value = 0f
        binding.sliderTint.value = 0f
        binding.sliderVibrance.value = 0f
        binding.sliderSaturation.value = 100f
        binding.sliderSplitShadowHue.value = 30f
        binding.sliderSplitShadowSat.value = 0f
        binding.sliderSplitHighlightHue.value = 210f
        binding.sliderSplitHighlightSat.value = 0f
        binding.sliderSplitBalance.value = 0f
        resetHsl()
    }

    private fun resetEffectsTab() {
        binding.sliderBloom.value = 0f
        binding.sliderHalation.value = 0f
        binding.sliderHalationContrast.value = 0f
        binding.sliderChroma.value = 0f
        binding.sliderSoftness.value = 0f
        binding.sliderCornerSoftness.value = 0f
        binding.sliderClarity.value = 0f
        binding.sliderGrain.value = 0f
        binding.sliderGrainSize.value = 100f
        binding.sliderGrainClump.value = 0f
        binding.sliderColorGrain.value = 0f
        binding.sliderFade.value = 0f
        binding.sliderBlackFloor.value = 0f
        binding.sliderPaperDmax.value = 0f
        binding.sliderLightLeak.value = 0f
        binding.sliderVignette.value = 0f
    }

    private fun resetAllLookFields() {
        resetLutTab()
        resetLightTab()
        resetColorTab()
        resetEffectsTab()
        updateDraftLook {
            copy(
                curveLuma = LookParams.IDENTITY_CURVE.copyOf(),
                curveRed = LookParams.IDENTITY_CURVE.copyOf(),
                curveGreen = LookParams.IDENTITY_CURVE.copyOf(),
                curveBlue = LookParams.IDENTITY_CURVE.copyOf()
            )
        }
        pushCurveToView()
        showStatusPill("Reset all parameters")
    }

    private fun cancelBypassHold() {
        binding.root.removeCallbacks(activateBypassRunnable)
    }

    private fun enterBeforeAfter() {
        if (!isEditorOpen) return
        beforeAfterBypass = true
        val scene = bypassHoldSlot
        if (scene == null) {
            viewfinder.setBypassGrading(true)
        } else {
            sceneSourceCache[scene]?.let { sceneViews[scene]?.setImageBitmap(it) }
        }
        binding.root.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        showStatusPill("BEFORE · original", persistent = true)
    }

    private fun exitBeforeAfter() {
        cancelBypassHold()
        if (!beforeAfterBypass) return
        beforeAfterBypass = false
        // A released ORIGINAL hold must not also register as a focus tap once
        // the gesture detector's confirmed-tap callback lands (~300ms later).
        lastBypassExitMs = android.os.SystemClock.uptimeMillis()
        val scene = bypassHoldSlot
        bypassHoldSlot = null
        if (scene == null) {
            viewfinder.setBypassGrading(false)
        } else {
            sceneGradedCache[scene]?.let { sceneViews[scene]?.setImageBitmap(it) }
        }
        showStatusPill("AFTER · graded")
    }

    // ---- Curve channel helpers ----

    private fun selectCurveChannel(channel: Int) {
        curveChannel = channel
        binding.root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        val activeBg = R.drawable.bg_pill_active
        val idleBg = 0
        val amber = ContextCompat.getColor(this, R.color.phos_accent_amber)
        val muted = ContextCompat.getColor(this, R.color.phos_text_secondary)
        binding.tabCurveLuma.setBackgroundResource(if (channel == 0) activeBg else idleBg)
        binding.tabCurveLuma.setTextColor(if (channel == 0) amber else muted)
        binding.tabCurveRed.setBackgroundResource(if (channel == 1) activeBg else idleBg)
        binding.tabCurveRed.setTextColor(if (channel == 1) amber else muted)
        binding.tabCurveGreen.setBackgroundResource(if (channel == 2) activeBg else idleBg)
        binding.tabCurveGreen.setTextColor(if (channel == 2) amber else muted)
        binding.tabCurveBlue.setBackgroundResource(if (channel == 3) activeBg else idleBg)
        binding.tabCurveBlue.setTextColor(if (channel == 3) amber else muted)
        pushCurveToView()
    }

    private fun currentDraftCurvePoints(): FloatArray {
        val t = draftTemplate ?: activeTemplate ?: return com.phoslit.app.core.LookParams.IDENTITY_CURVE
        return when (curveChannel) {
            0 -> t.curveLuma
            1 -> t.curveRed
            2 -> t.curveGreen
            else -> t.curveBlue
        }
    }

    private fun pushCurveToView() {
        isUpdatingSlidersProgrammatically = true
        binding.toneCurveView.setPoints(currentDraftCurvePoints())
        isUpdatingSlidersProgrammatically = false
    }

    private fun resetCurveChannel() {
        updateDraftLook {
            when (curveChannel) {
                0 -> copy(curveLuma = com.phoslit.app.core.LookParams.IDENTITY_CURVE)
                1 -> copy(curveRed = com.phoslit.app.core.LookParams.IDENTITY_CURVE)
                2 -> copy(curveGreen = com.phoslit.app.core.LookParams.IDENTITY_CURVE)
                else -> copy(curveBlue = com.phoslit.app.core.LookParams.IDENTITY_CURVE)
            }
        }
        pushCurveToView()
    }

    // ---- HSL band helpers ----

    private val hslBandColors = intArrayOf(
        0xFFFF453A.toInt(), // red
        0xFFFF9500.toInt(), // orange / amber
        0xFFFFD60A.toInt(), // yellow
        0xFF30D158.toInt(), // green
        0xFF64D2FF.toInt(), // aqua
        0xFF0A84FF.toInt(), // blue
        0xFFBF5AF2.toInt(), // purple
        0xFFFF6482.toInt()  // magenta
    )

    private val hslChips = ArrayList<TextView>(8)

    private fun buildHslChips() {
        val row = binding.hslBandRow
        row.removeAllViews()
        row.gravity = android.view.Gravity.CENTER_VERTICAL
        hslChips.clear()
        val d = resources.displayMetrics.density
        val size = (22 * d).toInt()
        for (i in 0 until 8) {
            val chip = TextView(this)
            val lp = LinearLayout.LayoutParams(size, size)
            val side = (4 * d).toInt()
            lp.marginStart = side
            lp.marginEnd = side
            chip.layoutParams = lp
            val dot = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(hslBandColors[i])
                setStroke(1, 0x26FFFFFF)
            }
            chip.background = dot
            chip.isClickable = true
            chip.contentDescription = "HSL band $i"
            chip.setOnClickListener { selectHslBand(i) }
            hslChips.add(chip)
            row.addView(chip)
        }
        selectHslBand(selectedHslBand)
    }

    private fun selectHslBand(band: Int) {
        selectedHslBand = band
        for (i in hslChips.indices) {
            hslChips[i].alpha = if (i == band) 1f else 0.35f
            hslChips[i].scaleX = if (i == band) 1.18f else 1f
            hslChips[i].scaleY = if (i == band) 1.18f else 1f
        }
        pushHslToSliders()
    }

    private fun pushHslToSliders() {
        val t = draftTemplate ?: activeTemplate ?: return
        isUpdatingSlidersProgrammatically = true
        val hue = t.hslHue.getOrElse(selectedHslBand) { 0f } * 100f
        val sat = t.hslSat.getOrElse(selectedHslBand) { 0f } * 100f
        val lum = t.hslLum.getOrElse(selectedHslBand) { 0f } * 100f
        binding.sliderHslHue.value = hue.roundToInt().coerceIn(-100, 100).toFloat()
        binding.sliderHslSat.value = sat.roundToInt().coerceIn(-100, 100).toFloat()
        binding.sliderHslLum.value = lum.roundToInt().coerceIn(-100, 100).toFloat()
        binding.tvHslHueValue.setText(formatSignedInt(binding.sliderHslHue.value))
        binding.tvHslSatValue.setText(formatSignedInt(binding.sliderHslSat.value))
        binding.tvHslLumValue.setText(formatSignedInt(binding.sliderHslLum.value))
        isUpdatingSlidersProgrammatically = false
    }

    private fun writeHslBand(which: Int, value: Float) {
        if (isUpdatingSlidersProgrammatically) return
        updateDraftLook {
            when (which) {
                0 -> copy(hslHue = putBand(hslHue, value))
                1 -> copy(hslSat = putBand(hslSat, value))
                else -> copy(hslLum = putBand(hslLum, value))
            }
        }
    }

    private fun putBand(band: FloatArray, value: Float): FloatArray =
        band.copyOf().also { it[selectedHslBand.coerceIn(0, 7)] = value }

    private fun resetHsl() {
        updateDraftLook {
            copy(
                hslHue = FloatArray(8),
                hslSat = FloatArray(8),
                hslLum = FloatArray(8)
            )
        }
        pushHslToSliders()
    }

    private fun setupHardwareExposureControls() {
        binding.btnEvDown.setOnClickListener { nudgeHardwareEv(-1) }
        binding.btnEvUp.setOnClickListener { nudgeHardwareEv(+1) }
        binding.btnEvValue.setOnClickListener {
            // Tap to zero out hardware EV compensation.
            binding.root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            applyHardwareEv(0f)
        }
        binding.btnManualLock.setOnClickListener {
            binding.root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val engaged = cameraController.toggleManualExposure()
            if (!engaged && !cameraController.isManualExposureActive()) {
                showStatusPill("No exposure solution yet to lock")
            }
            refreshHardwareExposureUi()
        }
        refreshHardwareExposureUi()
    }

    private fun nudgeHardwareEv(direction: Int) {
        binding.root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        val current = cameraController.currentExposureEv()
        val (minEv, maxEv) = cameraController.exposureEvRange()
        if (minEv == 0f && maxEv == 0f) {
            showStatusPill("Camera has no EV compensation range")
            return
        }
        // Quantize to the sensor's own step by nudging one index unit at a time.
        val stepEv = if (current != 0f) {
            // Reuse the applied quantized magnitude; fall back to 1/3 EV for the first move.
            1f / 3f
        } else 1f / 3f
        val target = (current + direction * stepEv).coerceIn(minEv, maxEv)
        applyHardwareEv(target)
    }

    private fun applyHardwareEv(targetEv: Float) {
        cameraController.setExposureEv(targetEv)
        refreshHardwareExposureUi()
    }

    private fun refreshHardwareExposureUi() {
        val appliedEv = cameraController.currentExposureEv()
        binding.btnEvValue.text = formatSigned(appliedEv, 1, "EV")
        val (minEv, maxEv) = cameraController.exposureEvRange()
        val supported = !(minEv == 0f && maxEv == 0f)
        binding.btnEvDown.isEnabled = supported
        binding.btnEvUp.isEnabled = supported
        binding.btnEvValue.alpha = if (supported) 1f else 0.4f
        binding.btnEvDown.alpha = if (supported) 1f else 0.4f
        binding.btnEvUp.alpha = if (supported) 1f else 0.4f

        val manual = cameraController.isManualExposureActive()
        binding.btnManualLock.text = if (manual) "MANUAL" else "AUTO"
        binding.btnManualLock.setBackgroundResource(
            if (manual) R.drawable.bg_pill_active else R.drawable.bg_pill_translucent
        )
        binding.btnManualLock.setTextColor(
            ContextCompat.getColor(
                this,
                if (manual) R.color.phos_accent_amber else R.color.phos_text_secondary
            )
        )
    }

    private fun formatSigned(value: Float, decimals: Int, suffix: String): String {
        val rounded = if (decimals == 1) (value * 10f).roundToInt() / 10f else value.roundToInt().toFloat()
        val sign = if (rounded > 0f) "+" else if (rounded < 0f) "-" else "+"
        val abs = if (decimals == 1) String.format(Locale.US, "%.1f", kotlin.math.abs(rounded))
        else kotlin.math.abs(rounded).roundToInt().toString()
        return "$sign$abs$suffix"
    }

    private fun formatSignedInt(value: Float): String {
        val int = value.roundToInt()
        val sign = if (int > 0) "+" else ""
        return "$sign$int"
    }

    private fun loadInitialTemplates() {
        templates = templateStore.loadTemplates()
        val initial = templates.firstOrNull() ?: return
        selectTemplate(initial)
    }

    private fun selectTemplate(template: FilmTemplate) {
        activeTemplate = template
        presetAdapter.submitList(templates, template.id)
        binding.btnQuickEdit.text = PresetIcon.fromKey(template.iconKey).glyph
        applyTemplateToViewfinder(template)
    }

    private fun applyTemplateToViewfinder(template: FilmTemplate) {
        viewfinder.setLook(template.toLookParams())
        refreshScenePreviews()
        val lutName = template.lutFileName
        binding.tvActiveLutBadge.text = BuiltInFilmLuts.displayLabel(lutName) ?: "Identity"

        if (lutName.isNullOrBlank()) {
            identityLut?.let { pushLutToViewfinder(it) }
            return
        }

        val generation = ++lutLoadGeneration
        lifecycleScope.launch {
            // Curated procedural builtin: LUTs never touch disk; cached in-memory.
            if (BuiltInFilmLuts.isBuiltin(lutName)) {
                val built = BuiltInFilmLuts.get(BuiltInFilmLuts.keyOf(lutName))
                if (generation != lutLoadGeneration) return@launch
                if (built != null) {
                    pushLutToViewfinder(built)
                    binding.tvActiveLutBadge.text = built.title
                } else {
                    identityLut?.let { pushLutToViewfinder(it) }
                    showStatusPill("Unknown built-in LUT: ${BuiltInFilmLuts.keyOf(lutName)}")
                }
                return@launch
            }

            val bytes = withContext(Dispatchers.IO) {
                templateStore.readLutBytes(lutName)
            }
            // A newer selection may have landed while we were reading disk.
            if (generation != lutLoadGeneration) return@launch

            if (bytes == null) {
                identityLut?.let { pushLutToViewfinder(it) }
                return@launch
            }
            try {
                val parsed = lutParser.parse(bytes, lutName.removeSuffix(".cube"))
                if (generation != lutLoadGeneration) return@launch
                pushLutToViewfinder(parsed)
                binding.tvActiveLutBadge.text = parsed.title
            } catch (e: Exception) {
                if (generation != lutLoadGeneration) return@launch
                identityLut?.let { pushLutToViewfinder(it) }
                showStatusPill("LUT load error: ${e.message ?: "invalid .cube"}")
            }
        }
    }

    private fun openInlineEditor(template: FilmTemplate) {
        isEditorOpen = true
        draftTemplate = template

        binding.btnEditorIcon.text = PresetIcon.fromKey(template.iconKey).glyph
        binding.etPresetName.setText(template.name)
        binding.tvEditorLutName.text =
            "LUT: ${BuiltInFilmLuts.displayLabel(template.lutFileName) ?: "Identity (None)"}"

        isUpdatingSlidersProgrammatically = true
        // Film / LUT
        binding.sliderIntensity.value = (template.intensity * 100f).roundToInt().toFloat().coerceIn(0f, 100f)
        binding.sliderGrain.value = (template.grain * 100f).roundToInt().toFloat().coerceIn(0f, 40f)
        binding.sliderHalation.value = (template.halation * 100f).roundToInt().toFloat().coerceIn(0f, 100f)
        binding.sliderVignette.value = (template.vignette * 100f).roundToInt().toFloat().coerceIn(0f, 100f)
        binding.tvIntensityValue.setText("${binding.sliderIntensity.value.roundToInt()}%")
        binding.tvGrainValue.setText(binding.sliderGrain.value.roundToInt().toString())
        binding.tvHalationValue.setText(binding.sliderHalation.value.roundToInt().toString())
        binding.tvVignetteValue.setText(binding.sliderVignette.value.roundToInt().toString())
        // Tone
        binding.sliderExposure.value = (template.exposureEv * 10f).roundToInt().toFloat().coerceIn(-20f, 20f)
        binding.sliderBrightness.value = (template.brightness * 100f).roundToInt().toFloat().coerceIn(-50f, 50f)
        binding.sliderContrast.value = (template.contrast * 100f).roundToInt().toFloat().coerceIn(50f, 150f)
        binding.sliderHighlights.value = (template.highlights * 100f).roundToInt().toFloat().coerceIn(-100f, 100f)
        binding.sliderShadows.value = (template.shadows * 100f).roundToInt().toFloat().coerceIn(-100f, 100f)
        binding.sliderWarmth.value = (template.warmth * 100f).roundToInt().toFloat().coerceIn(-100f, 100f)
        binding.tvExposureValue.setText(formatSigned(binding.sliderExposure.value / 10f, 1, "EV"))
        binding.tvBrightnessValue.setText(formatSignedInt(binding.sliderBrightness.value))
        binding.tvContrastValue.setText(binding.sliderContrast.value.roundToInt().toString())
        binding.tvHighlightsValue.setText(formatSignedInt(binding.sliderHighlights.value))
        binding.tvShadowsValue.setText(formatSignedInt(binding.sliderShadows.value))
        binding.tvWarmthValue.setText(formatSignedInt(binding.sliderWarmth.value))
        // Optics
        binding.sliderBloom.value = (template.bloom * 100f).roundToInt().toFloat().coerceIn(0f, 100f)
        binding.sliderChroma.value = (template.chromaAberration * 100f).roundToInt().toFloat().coerceIn(0f, 100f)
        binding.sliderGrainSize.value = (template.grainSize * 100f).roundToInt().toFloat().coerceIn(50f, 250f)
        binding.sliderFade.value = (template.fade * 100f).roundToInt().toFloat().coerceIn(0f, 100f)
        binding.sliderSoftness.value = (template.lensSoftness * 100f).roundToInt().toFloat().coerceIn(0f, 100f)
        binding.sliderRolloff.value = (template.highlightRolloff * 100f).roundToInt().toFloat().coerceIn(0f, 100f)
        binding.sliderColorGrain.value = (template.colorGrain * 100f).roundToInt().toFloat().coerceIn(0f, 100f)
        binding.sliderLightLeak.value = (template.lightLeak * 100f).roundToInt().toFloat().coerceIn(0f, 100f)
        binding.sliderBlackFloor.value = (template.blackFloor * 100f).roundToInt().toFloat().coerceIn(0f, 100f)
        binding.sliderGrainClump.value = (template.grainClump * 100f).roundToInt().toFloat().coerceIn(0f, 100f)
        binding.sliderHalationContrast.value = (template.halationContrast * 100f).roundToInt().toFloat().coerceIn(0f, 100f)
        binding.sliderPaperDmax.value = (template.paperDmaxTint * 100f).roundToInt().toFloat().coerceIn(0f, 100f)
        binding.sliderCornerSoftness.value = (template.cornerSoftness * 100f).roundToInt().toFloat().coerceIn(0f, 100f)
        binding.sliderPushPull.value = (template.pushPull * 50f).roundToInt().toFloat().coerceIn(-200f, 200f)
        binding.tvBloomValue.setText(binding.sliderBloom.value.roundToInt().toString())
        binding.tvChromaValue.setText(binding.sliderChroma.value.roundToInt().toString())
        binding.tvGrainSizeValue.setText(String.format(Locale.US, "%.1fx", binding.sliderGrainSize.value / 100f))
        binding.tvFadeValue.setText(binding.sliderFade.value.roundToInt().toString())
        binding.tvSoftnessValue.setText(binding.sliderSoftness.value.roundToInt().toString())
        binding.tvRolloffValue.setText(binding.sliderRolloff.value.roundToInt().toString())
        binding.tvColorGrainValue.setText(binding.sliderColorGrain.value.roundToInt().toString())
        binding.tvLightLeakValue.setText(binding.sliderLightLeak.value.roundToInt().toString())
        binding.tvBlackFloorValue.setText(binding.sliderBlackFloor.value.roundToInt().toString())
        binding.tvGrainClumpValue.setText(binding.sliderGrainClump.value.roundToInt().toString())
        binding.tvHalationContrastValue.setText(binding.sliderHalationContrast.value.roundToInt().toString())
        binding.tvPaperDmaxValue.setText(binding.sliderPaperDmax.value.roundToInt().toString())
        binding.tvCornerSoftnessValue.setText(binding.sliderCornerSoftness.value.roundToInt().toString())
        binding.tvPushPullValue.setText(formatPushPull(binding.sliderPushPull.value))
        syncGradingUi(template)
        isUpdatingSlidersProgrammatically = false

        // Reset to the TONE tab each time the editor opens.
        selectEditorTab(0)

        showDock(editor = true)
    }

    /** Push the template's grading-suite fields into the LUT-tab sub-segment UI. */
    private fun syncGradingUi(t: FilmTemplate) {
        // Cube sub-tab: whites / blacks.
        binding.sliderWhites.value = (t.whites * 100f).roundToInt().toFloat().coerceIn(-100f, 100f)
        binding.sliderBlacks.value = (t.blacks * 100f).roundToInt().toFloat().coerceIn(-100f, 100f)
        binding.tvWhitesValue.setText(formatSignedInt(binding.sliderWhites.value))
        binding.tvBlacksValue.setText(formatSignedInt(binding.sliderBlacks.value))
        // Color sub-tab.
        binding.sliderTint.value = (t.tint * 100f).roundToInt().toFloat().coerceIn(-100f, 100f)
        binding.sliderVibrance.value = (t.vibrance * 100f).roundToInt().toFloat().coerceIn(-100f, 100f)
        binding.sliderSaturation.value = (t.saturation * 100f).roundToInt().toFloat().coerceIn(0f, 200f)
        binding.sliderClarity.value = (t.clarity * 100f).roundToInt().toFloat().coerceIn(-100f, 100f)
        binding.sliderDehaze.value = (t.dehaze * 100f).roundToInt().toFloat().coerceIn(-100f, 100f)
        binding.tvTintValue.setText(formatSignedInt(binding.sliderTint.value))
        binding.tvVibranceValue.setText(formatSignedInt(binding.sliderVibrance.value))
        binding.tvSaturationValue.setText(binding.sliderSaturation.value.roundToInt().toString())
        binding.tvClarityValue.setText(formatSignedInt(binding.sliderClarity.value))
        binding.tvDehazeValue.setText(formatSignedInt(binding.sliderDehaze.value))
        binding.sliderSplitShadowHue.value = t.splitShadowHue.roundToInt().toFloat().coerceIn(0f, 360f)
        binding.sliderSplitShadowSat.value = (t.splitShadowSat * 100f).roundToInt().toFloat().coerceIn(0f, 100f)
        binding.sliderSplitHighlightHue.value = t.splitHighlightHue.roundToInt().toFloat().coerceIn(0f, 360f)
        binding.sliderSplitHighlightSat.value = (t.splitHighlightSat * 100f).roundToInt().toFloat().coerceIn(0f, 100f)
        binding.sliderSplitBalance.value = (t.splitBalance * 100f).roundToInt().toFloat().coerceIn(-100f, 100f)
        binding.tvSplitShadowHueValue.setText(binding.sliderSplitShadowHue.value.roundToInt().toString())
        binding.tvSplitShadowSatValue.setText(binding.sliderSplitShadowSat.value.roundToInt().toString())
        binding.tvSplitHighlightHueValue.setText(binding.sliderSplitHighlightHue.value.roundToInt().toString())
        binding.tvSplitHighlightSatValue.setText(binding.sliderSplitHighlightSat.value.roundToInt().toString())
        binding.tvSplitBalanceValue.setText(formatSignedInt(binding.sliderSplitBalance.value))
        // Curve + HSL editors.
        pushCurveToView()
        pushHslToSliders()
        applyHistogramEnabled()
    }

    /**
     * Unified bottom-dock state machine: CAMERA <-> PRESET_EDITOR with smooth
     * cross-slide fades. The viewfinder never dims — controls swap in place.
     */
    private fun showDock(editor: Boolean) {
        val d = resources.displayMetrics.density
        if (editor) {
            if (binding.editorSheet.visibility == View.VISIBLE) return
            binding.cameraControlsGroup.animate().cancel()
            binding.cameraControlsGroup.animate()
                .alpha(0f)
                .translationY(18f * d)
                .setInterpolator(MotionSpec.SPRING)
                .setDuration(MotionSpec.duration(MotionSpec.SLOW_MS / 2))
                .withEndAction {
                    binding.cameraControlsGroup.visibility = View.GONE
                    binding.cameraControlsGroup.alpha = 1f
                    binding.cameraControlsGroup.translationY = 0f
                }
                .start()
            binding.editorSheet.animate().cancel()
            binding.editorSheet.alpha = 0f
            binding.editorSheet.translationY = 18f * d
            binding.editorSheet.visibility = View.VISIBLE
            binding.editorSheet.animate()
                .alpha(1f)
                .translationY(0f)
                .setInterpolator(MotionSpec.SPRING)
                .setDuration(MotionSpec.duration(MotionSpec.SLOW_MS))
                .start()
            // Editor mode: unlock carousel swiping, float the chevrons/dots/badge
            // over the preview, and slide the lens pills away (dots own that spot).
            binding.previewPager.setUserInputEnabled(true)
            binding.btnPagerPrev.visibility = View.VISIBLE
            binding.btnPagerNext.visibility = View.VISIBLE
            binding.tvSceneBadge.visibility = View.VISIBLE
            binding.pagerDotsPill.visibility = View.VISIBLE
            // Split wipe: fresh editor sessions always start with it off.
            setSplitCompare(false)
            binding.topEndOverlay.visibility = View.VISIBLE
            binding.lensSwitcherContainer.animate().cancel()
            binding.lensSwitcherContainer.animate()
                .alpha(0f)
                .setInterpolator(MotionSpec.SPRING)
                .setDuration(MotionSpec.duration(MotionSpec.FAST_MS))
                .withEndAction { binding.lensSwitcherContainer.visibility = View.GONE }
                .start()
            updateCarouselChrome(binding.previewPager.currentItem)
            refreshScenePreviews()
        } else {
            if (binding.editorSheet.visibility == View.GONE &&
                binding.cameraControlsGroup.visibility == View.VISIBLE
            ) return
            binding.editorSheet.animate().cancel()
            binding.editorSheet.animate()
                .alpha(0f)
                .translationY(18f * d)
                .setInterpolator(MotionSpec.SPRING)
                .setDuration(MotionSpec.duration(MotionSpec.SLOW_MS / 2))
                .withEndAction {
                    binding.editorSheet.visibility = View.GONE
                    binding.editorSheet.alpha = 1f
                    binding.editorSheet.translationY = 0f
                }
                .start()
            collapseParamDrawer()
            binding.cameraControlsGroup.animate().cancel()
            binding.cameraControlsGroup.alpha = 0f
            binding.cameraControlsGroup.translationY = -18f * d
            binding.cameraControlsGroup.visibility = View.VISIBLE
            binding.cameraControlsGroup.animate()
                .alpha(1f)
                .translationY(0f)
                .setInterpolator(MotionSpec.SPRING)
                .setDuration(MotionSpec.duration(MotionSpec.SLOW_MS))
                .start()
            // Camera mode: lock the carousel back on LIVE and clear all chrome so
            // shooting stays completely uncluttered.
            setSplitCompare(false)
            binding.topEndOverlay.visibility = View.GONE
            binding.previewPager.setUserInputEnabled(false)
            if (binding.previewPager.currentItem != 0) {
                binding.previewPager.setCurrentItem(0, false)
            }
            binding.btnPagerPrev.visibility = View.GONE
            binding.btnPagerNext.visibility = View.GONE
            binding.tvSceneBadge.visibility = View.GONE
            binding.pagerDotsPill.visibility = View.GONE
            binding.lensSwitcherContainer.animate().cancel()
            binding.lensSwitcherContainer.visibility = View.VISIBLE
            binding.lensSwitcherContainer.alpha = 1f
        }
    }

    private fun duplicateActiveDraft() {
        val source = draftTemplate ?: activeTemplate ?: return
        val copy = templateStore.createNewTemplate(templates.size).copy(
            name = "${source.name} copy",
            iconKey = source.iconKey,
            lutFileName = source.lutFileName,
            intensity = source.intensity,
            grain = source.grain,
            halation = source.halation,
            vignette = source.vignette,
            exposureEv = source.exposureEv,
            brightness = source.brightness,
            contrast = source.contrast,
            highlights = source.highlights,
            shadows = source.shadows,
            warmth = source.warmth,
            bloom = source.bloom,
            chromaAberration = source.chromaAberration,
            grainSize = source.grainSize,
            fade = source.fade,
            lensSoftness = source.lensSoftness,
            highlightRolloff = source.highlightRolloff,
            colorGrain = source.colorGrain,
            lightLeak = source.lightLeak,
            blackFloor = source.blackFloor
        )
        templates = templateStore.upsertTemplate(copy)
        draftTemplate = copy
        activeTemplate = copy
        selectTemplate(copy)
        openInlineEditor(copy)
        showStatusPill("Duplicated to ${copy.name}")
    }

    private fun deleteActivePreset() {
        val target = draftTemplate ?: activeTemplate ?: return
        if (templates.size <= 1) {
            showStatusPill("Cannot delete the last preset")
            return
        }
        val remaining = templates.filterNot { it.id == target.id }.toMutableList()
        templateStore.saveTemplates(remaining)
        templates = remaining
        isEditorOpen = false
        draftTemplate = null
        showDock(editor = false)
        selectTemplate(remaining.first())
        showStatusPill("Deleted ${target.name}")
    }

    private fun updateDraftLook(transform: FilmTemplate.() -> FilmTemplate) {
        val current = draftTemplate ?: activeTemplate ?: return
        val updated = current.transform()
        draftTemplate = updated
        viewfinder.setLook(updated.toLookParams())
        refreshScenePreviews()
    }

    private fun commitEditorDraft() {
        val currentDraft = draftTemplate ?: return
        val typedName = binding.etPresetName.text?.toString()?.trim().orEmpty()
        val finalTemplate = currentDraft.copy(
            name = typedName.ifBlank { currentDraft.name }
        )
        templates = templateStore.upsertTemplate(finalTemplate)
        activeTemplate = finalTemplate
        draftTemplate = null
        isEditorOpen = false

        showDock(editor = false)
        selectTemplate(finalTemplate)
        showStatusPill("Saved preset ${finalTemplate.name}")
    }

    private fun closeInlineEditor(discardChanges: Boolean) {
        isEditorOpen = false
        draftTemplate = null
        cancelBypassHold()
        exitBeforeAfter()
        bypassHoldSlot = null
        histogramOn = false
        applyHistogramEnabled()
        showDock(editor = false)
        if (discardChanges) {
            activeTemplate?.let { applyTemplateToViewfinder(it) }
        }
    }

    private fun showIconPickerDialog() {
        val icons = PresetIcon.entries
        val labels = icons.map { "${it.glyph}   ${it.label}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Choose Preset Icon")
            .setItems(labels) { _, which ->
                val chosen = icons[which]
                binding.btnEditorIcon.text = chosen.glyph
                updateDraftLook { copy(iconKey = chosen.key) }
            }
            .show()
    }

    private fun importCubeFromUri(uri: Uri) {
        lifecycleScope.launch {
            showStatusPill("Parsing .cube LUT…")
            try {
                val (displayName, bytes) = withContext(Dispatchers.IO) {
                    val name = resolveDisplayName(uri) ?: "imported.cube"
                    val rawBytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalStateException("Unable to read selected file")
                    name to rawBytes
                }

                // Parse off-main-thread on Dispatchers.Default via LutParser
                val parsedLut = lutParser.parse(bytes, displayName.removeSuffix(".cube"))
                val savedFileName = withContext(Dispatchers.IO) {
                    templateStore.saveLutBytes(displayName, bytes)
                }

                pushLutToViewfinder(parsedLut)
                binding.tvActiveLutBadge.text = parsedLut.title

                if (isEditorOpen) {
                    updateDraftLook { copy(lutFileName = savedFileName) }
                    binding.tvEditorLutName.text =
                        "LUT: ${BuiltInFilmLuts.displayLabel(savedFileName) ?: savedFileName}"
                } else {
                    val target = activeTemplate ?: return@launch
                    val updated = target.copy(lutFileName = savedFileName)
                    templates = templateStore.upsertTemplate(updated)
                    activeTemplate = updated
                    presetAdapter.submitList(templates, updated.id)
                    viewfinder.setLook(updated.toLookParams())
                }
                showStatusPill("Loaded ${parsedLut.title} (${parsedLut.size}³)")
            } catch (e: Exception) {
                showStatusPill("Invalid .cube: ${e.message ?: "parse error"}")
            }
        }
    }

    private fun resolveDisplayName(uri: Uri): String? {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) return cursor.getString(index)
            }
        }
        return uri.lastPathSegment
    }

    /** Snapshot the live draft (or active preset) and launch the create-file sheet. */
    private fun exportActivePreset() {
        val source = draftTemplate ?: activeTemplate ?: return
        // Fold any uncommitted name typed in the editor header into the file.
        val typedName = binding.etPresetName.text?.toString()?.trim().orEmpty()
        val snapshot = source.copy(name = typedName.ifBlank { source.name })
        pendingExportTemplate = snapshot
        exportPresetLauncher.launch(PresetArchive.suggestedFileName(snapshot))
    }

    private fun writePresetArchive(uri: Uri) {
        val template = pendingExportTemplate
        pendingExportTemplate = null
        if (template == null) {
            showStatusPill("Nothing to export")
            return
        }
        lifecycleScope.launch {
            showStatusPill("Exporting ${template.name}…")
            try {
                withContext(Dispatchers.IO) {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        PresetArchive.exportToStream(template, templateStore, out)
                    } ?: throw IllegalStateException("unable to open destination")
                }
                showStatusPill("Exported ${PresetArchive.suggestedFileName(template)}")
            } catch (e: Exception) {
                showStatusPill("Export failed: ${e.message ?: "IO error"}")
            }
        }
    }

    /** Reads a `.phoslit` (or bare JSON) preset, persists it, and applies it live. */
    private fun importPresetFromUri(uri: Uri) {
        lifecycleScope.launch {
            showStatusPill("Reading preset…")
            try {
                val imported = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use { input ->
                        PresetArchive.importFromStream(input, templateStore)
                    } ?: throw IllegalStateException("unable to read file")
                }
                templates = templateStore.upsertTemplate(imported)
                // Imported presets are independent copies; keep editor state clean.
                if (isEditorOpen) {
                    isEditorOpen = false
                    draftTemplate = null
                    showDock(editor = false)
                }
                selectTemplate(imported)
                showStatusPill("Imported ${imported.name}")
            } catch (e: Exception) {
                showStatusPill("Import failed: ${e.message ?: "invalid preset"}")
            }
        }
    }

    /** ACTION_VIEW handoff from Files / chat apps tapping a .phoslit file. */
    private fun handleViewIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        // Consume it so config changes / task re-entry never re-import silently.
        intent.data = null
        importPresetFromUri(uri)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleViewIntent(intent)
    }

    private fun currentLookParams(): LookParams =
        (if (isEditorOpen) draftTemplate else activeTemplate)?.toLookParams() ?: LookParams()

    /** Single funnel so the baker always gets exactly the viewfinder's current LUT. */
    private fun pushLutToViewfinder(lut: CubeLut) {
        activeLutForBake = lut
        viewfinder.setLut(lut)
        refreshScenePreviews()
    }

    private fun setupCaptureModeBadge() {
        captureMode = CaptureMode.fromName(
            getSharedPreferences(SETTINGS_PREFS, MODE_PRIVATE).getString(KEY_CAPTURE_MODE, null)
        )
        applyCaptureModeBadge()
        binding.tvRawBadge.isClickable = true
        binding.tvRawBadge.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            captureMode = captureMode.next()
            applyCaptureModeBadge()
            getSharedPreferences(SETTINGS_PREFS, MODE_PRIVATE)
                .edit().putString(KEY_CAPTURE_MODE, captureMode.name).apply()
            showStatusPill(captureMode.badgeText)
        }
    }

    /** Subtle active indicator: amber text whenever the film baker is live. */
    private fun applyCaptureModeBadge() {
        binding.tvRawBadge.text = captureMode.badgeText
        binding.tvRawBadge.setTextColor(
            if (captureMode == CaptureMode.RAW_ONLY) {
                ContextCompat.getColor(this, R.color.phos_text_primary)
            } else {
                ContextCompat.getColor(this, R.color.phos_accent_amber)
            }
        )
    }

    // ---- aspect framing pill (top telemetry bar, beside the capture-mode badge) ----

    private fun setupAspectRatioBadge() {
        aspectRatio = AspectRatio.fromName(
            getSharedPreferences(SETTINGS_PREFS, MODE_PRIVATE).getString(KEY_ASPECT_RATIO, null)
        )
        applyAspectBadge()
        // Seed the viewfinder mask before the first frame is ever drawn.
        viewfinder.setAspectRatio(aspectRatio)
        binding.tvAspectBadge.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            aspectRatio = aspectRatio.next()
            applyAspectBadge()
            getSharedPreferences(SETTINGS_PREFS, MODE_PRIVATE)
                .edit().putString(KEY_ASPECT_RATIO, aspectRatio.name).apply()
            viewfinder.setAspectRatio(aspectRatio)
            showStatusPill("Framing ${aspectRatio.label}")
        }
    }

    private fun applyAspectBadge() {
        binding.tvAspectBadge.text = aspectRatio.label
        binding.tvAspectBadge.setTextColor(
            if (aspectRatio == AspectRatio.RATIO_4_3) {
                ContextCompat.getColor(this, R.color.phos_text_secondary)
            } else {
                ContextCompat.getColor(this, R.color.phos_accent_amber)
            }
        )
    }

    // ---- mini gallery (DCIM/phosLit only) ----

    private fun setupGalleryButton() {
        binding.btnGallery.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            galleryDialog = PhosLitGallery.show(this, galleryDeleteLauncher) {
                galleryDialog = null
                refreshGalleryThumb()
            }
        }
        refreshGalleryThumb()
    }

    /**
     * Clean single tap landing inside the live viewfinder page: pop the amber
     * reticle and ask Camera2 for one-shot AF/AE metering at that point. The
     * detector sees the whole window stream, so hit-filtering happens here:
     * only taps over the live page (and off the editor chevrons) count.
     * Suppressed mid bypass-hold release, divider scrub, pinch, and off page 0.
     */
    private fun requestViewfinderFocus(event: MotionEvent) {
        if (gestureMultiPointer) return
        if (isEditorOpen && binding.previewPager.currentItem != 0) return
        if (beforeAfterBypass || splitDragging) return
        if (android.os.SystemClock.uptimeMillis() - lastBypassExitMs < 400L) return
        val page = carouselPages[0] ?: return
        if (page.width == 0 || page.height == 0) return
        val pageLoc = IntArray(2)
        page.getLocationOnScreen(pageLoc)
        val x = event.rawX - pageLoc[0]
        val y = event.rawY - pageLoc[1]
        if (x < 0f || y < 0f || x >= page.width || y >= page.height) return
        if (isEditorOpen &&
            (isTapOnVisible(binding.btnPagerPrev, event.rawX, event.rawY) ||
                isTapOnVisible(binding.btnPagerNext, event.rawX, event.rawY))
        ) {
            return
        }
        cameraController.focusAt(x / page.width, y / page.height)
        focusReticle?.showAt(x, y)
        page.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        showStatusPill("Focus: ${"%d%%".format((x / page.width * 100).toInt())}, ${"%d%%".format((y / page.height * 100).toInt())}")
    }

    /** True when a (visible) view's on-screen rect contains the raw point. */
    private fun isTapOnVisible(view: View, rawX: Float, rawY: Float): Boolean {
        if (view.visibility != View.VISIBLE || view.width == 0) return false
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        return rawX >= loc[0] && rawX <= loc[0] + view.width &&
            rawY >= loc[1] && rawY <= loc[1] + view.height
    }

    /** Newest phosLit capture as the shutter-row thumbnail; IO-thread loaded. */
    private fun refreshGalleryThumb() {
        lifecycleScope.launch {
            val newest = withContext(Dispatchers.IO) {
                PhosLitGallery.queryShots(contentResolver).firstOrNull()
            }
            if (newest == null) {
                binding.btnGallery.setImageDrawable(null)
                return@launch
            }
            val bitmap = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.loadThumbnail(newest.uri, Size(220, 220), null)
                }.getOrNull()
            }
            if (bitmap != null) {
                binding.btnGallery.setImageBitmap(bitmap)
            } else {
                // Fallback: let ImageView resolve the MediaStore thumbnail itself.
                binding.btnGallery.setImageURI(newest.uri)
            }
        }
    }

    /** Clockwise degrees the sensor frame must rotate to appear upright on screen. */
    private fun displayRotationDegrees(): Int = when (display?.rotation) {        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    private companion object {
        const val SETTINGS_PREFS = "phoslit_settings"
        const val KEY_CAPTURE_MODE = "capture_mode"
        const val KEY_ASPECT_RATIO = "aspect_ratio"
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun ensureCameraPermissionAndStart() {
        if (hasCameraPermission()) {
            initializeLensesAndOpenCamera()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun initializeLensesAndOpenCamera() {
        rawLenses = cameraController.discoverRawLenses()
        val profile = cameraController.deviceProfile
        if (rawLenses.isEmpty()) {
            showStatusPill(
                if (!profile.hasAnyBackCamera) "No usable back camera on ${profile.deviceSummary}"
                else "No RAW or JPEG capture stream on ${profile.deviceSummary}",
                persistent = true
            )
            return
        }
        if (!profile.hasAnyRawCapability) {
            // Friend's phone without RAW sensor access: viewfinder + film JPG still work.
            showStatusPill("No RAW support on this device — Film JPG mode", persistent = true)
        }

        zoomSteps = cameraController.discoverZoomSteps()
        if (selectedCameraId == null || zoomSteps.none { it.cameraId == selectedCameraId }) {
            selectedZoomIndex = zoomSteps.indexOfFirst { it.totalMagnification in 0.95f..1.05f }
                .takeIf { it >= 0 } ?: 0
            selectedCameraId = zoomSteps[selectedZoomIndex].cameraId
        } else {
            selectedZoomIndex = zoomSteps.indexOfFirst { it.cameraId == selectedCameraId }
                .coerceAtLeast(0)
        }

        renderLensSwitcherPills()
        openSelectedCameraIfReady()
    }

    private fun renderLensSwitcherPills() {
        binding.lensSwitcherContainer.removeAllViews()
        val density = resources.displayMetrics.density
        val padH = (12 * density).roundToInt()
        val padV = (5 * density).roundToInt()
        val marginH = (2 * density).roundToInt()

        for ((index, step) in zoomSteps.withIndex()) {
            val isSelected = index == selectedZoomIndex
            val pill = TextView(this).apply {
                text = step.label
                textSize = 11f
                setPadding(padH, padV, padH, padV)
                setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (isSelected) R.color.phos_accent_amber else R.color.phos_text_primary
                    )
                )
                setBackgroundResource(
                    if (isSelected) R.drawable.bg_pill_active else android.R.color.transparent
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = marginH
                    marginEnd = marginH
                }
                setOnClickListener {
                    if (selectedZoomIndex == index) return@setOnClickListener
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    selectedZoomIndex = index
                    selectedCameraId = step.cameraId
                    renderLensSwitcherPills()
                    openSelectedCameraIfReady()
                }
            }
            MotionSpec.attachPressScale(pill)
            binding.lensSwitcherContainer.addView(pill)
        }
    }

    /** Relabel only the selected pill live while pinching, e.g. "1x" -> "1.8x". */
    private fun updateSelectedPillLabel(zoom: Float) {
        val container = binding.lensSwitcherContainer
        val pill = container.getChildAt(selectedZoomIndex) as? TextView ?: return
        val step = zoomSteps.getOrNull(selectedZoomIndex) ?: return
        val total = step.totalMagnification * (zoom / step.zoomRatio.coerceAtLeast(0.01f))
        pill.text = if (total % 1f < 0.05f || total % 1f > 0.95f) {
            "${total.roundToInt()}x"
        } else {
            String.format(Locale.US, "%.1fx", total)
        }
    }

    // ---- Pinch-to-zoom: fine CONTROL_ZOOM_RATIO control, zero viewfinder UI ----
    private var pinchAccumZoom = 1f

    private val zoomScaleDetector by lazy {
        ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean = !isEditorOpen

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (isEditorOpen) return false
                    pinchAccumZoom *= detector.scaleFactor
                    val applied = cameraController.setZoomRatio(pinchAccumZoom)
                    updateSelectedPillLabel(applied)
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    val limits = cameraController.zoomLimits() ?: return
                    val current = cameraController.currentZoomRatio
                    if (current >= limits.second - 0.02f || current <= limits.first + 0.02f) {
                        showStatusPill("Zoom at hardware limit")
                    }
                }
            }
        )
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN ->
                pinchAccumZoom = cameraController.currentZoomRatio
        }
        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) gestureMultiPointer = true
        if (event.actionMasked == MotionEvent.ACTION_DOWN) gestureMultiPointer = false
        zoomScaleDetector.onTouchEvent(event)
        // Viewfinder tap-to-focus observes the full stream at the window level:
        // the live page sits inside ViewPager2's RecyclerView, which is free to
        // intercept/consume the gesture before the page view ever sees it.
        focusGestureDetector.onTouchEvent(event)
        return super.dispatchTouchEvent(event)
    }

    private fun openSelectedCameraIfReady() {
        val camId = selectedCameraId ?: return
        val configurer = configurePreviewSurface ?: return
        val zoom = zoomSteps.getOrNull(selectedZoomIndex)?.zoomRatio ?: 1f
        cameraController.open(camId, zoom, configurer)
        // Characteristics load asynchronously on the camera bg thread; refresh EV controls shortly after.
        binding.root.postDelayed({ refreshHardwareExposureUi() }, 400L)
    }

    private fun triggerShutterFlash() {
        binding.shutterFlashOverlay.animate().cancel()
        binding.shutterFlashOverlay.alpha = 0.45f
        binding.shutterFlashOverlay.animate()
            .alpha(0f)
            .setDuration(140L)
            .start()
    }

    private fun showStatusPill(message: String, persistent: Boolean = false) {
        statusHideJob?.cancel()
        binding.tvCaptureStatus.text = message
        binding.tvCaptureStatus.visibility = View.VISIBLE
        if (!persistent) {
            statusHideJob = lifecycleScope.launch {
                delay(2400L)
                binding.tvCaptureStatus.visibility = View.GONE
            }
        }
    }

    private fun formatTelemetry(iso: Int?, exposureNs: Long?): String {
        val isoText = iso?.let { "ISO $it" } ?: "ISO —"
        val shutterText = when {
            exposureNs == null || exposureNs <= 0L -> "—"
            exposureNs >= 1_000_000_000L -> String.format(Locale.US, "%.1fs", exposureNs / 1e9)
            else -> {
                val denom = (1_000_000_000.0 / exposureNs.toDouble()).roundToInt().coerceAtLeast(1)
                "1/$denom"
            }
        }
        return "$isoText · $shutterText"
    }

    private fun checkForUpdates(manual: Boolean) {
        if (BuildConfig.GITHUB_OWNER.isBlank()) {
            if (manual) {
                Toast.makeText(
                    this,
                    "Local build (${BuildConfig.GIT_SHA}): updater configured in CI",
                    Toast.LENGTH_SHORT
                ).show()
            }
            return
        }

        lifecycleScope.launch {
            if (manual) {
                showStatusPill("Checking for updates…")
            }
            try {
                val info = updater.checkForUpdate()
                cachedUpdateInfo = info
                if (info != null) {
                    binding.tvUpdateBadge.text = "↑ ${info.shortSha}"
                    binding.tvUpdateBadge.setBackgroundResource(R.drawable.bg_pill_active)
                    binding.tvUpdateBadge.setTextColor(
                        ContextCompat.getColor(this@MainActivity, R.color.phos_accent_amber)
                    )
                    if (manual) {
                        showUpdateDialog(info)
                    }
                } else {
                    binding.tvUpdateBadge.text = BuildConfig.GIT_SHA
                    binding.tvUpdateBadge.setBackgroundResource(R.drawable.bg_pill_translucent)
                    binding.tvUpdateBadge.setTextColor(
                        ContextCompat.getColor(this@MainActivity, R.color.phos_text_secondary)
                    )
                    if (manual) {
                        showStatusPill("Up to date (${BuildConfig.GIT_SHA})")
                    }
                }
            } catch (e: Exception) {
                if (manual) {
                    showStatusPill("Update check failed: ${e.message ?: "network error"}")
                }
            }
        }
    }

    private fun showUpdateDialog(info: UpdateInfo) {
        val message = buildString {
            append("New commit-head build available.\n\n")
            append("Current: ${BuildConfig.GIT_SHA} (v${BuildConfig.VERSION_CODE})\n")
            append("Latest: ${info.shortSha} (v${info.versionCode})")
            if (info.commitMessage.isNotBlank()) {
                append("\n\n\"${info.commitMessage}\"")
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Update phosLit")
            .setMessage(message)
            .setNegativeButton("Later", null)
            .setPositiveButton("Download & Install") { _, _ ->
                downloadAndInstallUpdate(info)
            }
            .show()
    }

    private fun downloadAndInstallUpdate(info: UpdateInfo) {
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
            progress = 0
        }
        val statusLabel = TextView(this).apply {
            text = "Downloading phosLit (${info.shortSha})… 0%"
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.phos_text_primary))
            textSize = 13f
        }
        val pad = (20 * resources.displayMetrics.density).roundToInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(statusLabel)
            addView(progressBar)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("Updating phosLit")
            .setView(container)
            .setCancelable(false)
            .show()

        lifecycleScope.launch {
            try {
                val apkFile = updater.downloadApk(info) { progress ->
                    runOnUiThread {
                        progressBar.progress = progress
                        statusLabel.text = "Downloading phosLit (${info.shortSha})… $progress%"
                    }
                }
                dialog.dismiss()
                val launchedInstaller = updater.triggerInstall(apkFile)
                if (!launchedInstaller) {
                    Toast.makeText(
                        this@MainActivity,
                        "Enable 'Install unknown apps' for phosLit, then tap the update badge again.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: Exception) {
                dialog.dismiss()
                showStatusPill("Download failed: ${e.message ?: "error"}")
            }
        }
    }
}
