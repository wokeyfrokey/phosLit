package com.phoslit.app

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Size
import android.view.HapticFeedbackConstants
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.phoslit.app.camera.AndroidRawEncoder
import com.phoslit.app.camera.CameraController
import com.phoslit.app.camera.RawLensInfo
import com.phoslit.app.core.CubeLut
import com.phoslit.app.core.LookParams
import com.phoslit.app.core.LutParser
import com.phoslit.app.core.RawEncoder
import com.phoslit.app.core.ViewfinderRenderer
import com.phoslit.app.databinding.ActivityMainBinding
import com.phoslit.app.gl.GlesViewfinder
import com.phoslit.app.lut.KotlinLutParser
import com.phoslit.app.templates.FilmTemplate
import com.phoslit.app.templates.PresetAdapter
import com.phoslit.app.templates.PresetIcon
import com.phoslit.app.templates.TemplateStore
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
    private var isUpdatingSlidersProgrammatically: Boolean = false

    private var rawLenses: List<RawLensInfo> = emptyList()
    private var selectedCameraId: String? = null
    private var configurePreviewSurface: ((Size) -> Surface)? = null

    private var cachedUpdateInfo: UpdateInfo? = null
    private var statusHideJob: Job? = null
    private var identityLut: CubeLut? = null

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
            onCaptureSaved = { fileName, success ->
                runOnUiThread {
                    if (success) {
                        showStatusPill("Saved $fileName")
                    } else {
                        showStatusPill("RAW capture failed")
                    }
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
        setupPresetCarousel()
        setupShutterDeck()
        setupInlineEditor()

        loadInitialTemplates()
        ensureCameraPermissionAndStart()
        checkForUpdates(manual = false)
    }

    override fun onResume() {
        super.onResume()
        viewfinder.onResume()
        if (hasCameraPermission() && configurePreviewSurface != null) {
            openSelectedCameraIfReady()
        }
    }

    override fun onPause() {
        cameraController.close()
        viewfinder.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        statusHideJob?.cancel()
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
        binding.previewContainer.removeAllViews()
        binding.previewContainer.addView(
            viewfinder.view,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        viewfinder.setOnSurfaceReadyListener { surfaceConfigurer ->
            configurePreviewSurface = surfaceConfigurer
            if (hasCameraPermission()) {
                openSelectedCameraIfReady()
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
            cameraController.captureRaw(currentLookParams())
        }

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

        binding.sliderIntensity.addOnChangeListener { _, value, _ ->
            binding.tvIntensityValue.text = value.roundToInt().toString()
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(intensity = value / 100f) }
            }
        }

        binding.sliderGrain.addOnChangeListener { _, value, _ ->
            binding.tvGrainValue.text = value.roundToInt().toString()
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(grain = value / 100f) }
            }
        }

        binding.sliderHalation.addOnChangeListener { _, value, _ ->
            binding.tvHalationValue.text = value.roundToInt().toString()
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(halation = value / 100f) }
            }
        }

        binding.sliderVignette.addOnChangeListener { _, value, _ ->
            binding.tvVignetteValue.text = value.roundToInt().toString()
            if (!isUpdatingSlidersProgrammatically) {
                updateDraftLook { copy(vignette = value / 100f) }
            }
        }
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
        val lutName = template.lutFileName
        binding.tvActiveLutBadge.text = lutName?.removeSuffix(".cube") ?: "Identity"

        if (lutName.isNullOrBlank()) {
            identityLut?.let { viewfinder.setLut(it) }
            return
        }

        lifecycleScope.launch {
            val bytes = withContext(Dispatchers.IO) {
                templateStore.readLutBytes(lutName)
            }
            if (bytes == null) {
                identityLut?.let { viewfinder.setLut(it) }
                return@launch
            }
            try {
                val parsed = lutParser.parse(bytes, lutName.removeSuffix(".cube"))
                viewfinder.setLut(parsed)
                binding.tvActiveLutBadge.text = parsed.title
            } catch (e: Exception) {
                identityLut?.let { viewfinder.setLut(it) }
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
            "LUT: ${template.lutFileName ?: "Identity (None)"}"

        isUpdatingSlidersProgrammatically = true
        binding.sliderIntensity.value = (template.intensity * 100f).roundToInt().toFloat().coerceIn(0f, 100f)
        binding.sliderGrain.value = (template.grain * 100f).roundToInt().toFloat().coerceIn(0f, 100f)
        binding.sliderHalation.value = (template.halation * 100f).roundToInt().toFloat().coerceIn(0f, 100f)
        binding.sliderVignette.value = (template.vignette * 100f).roundToInt().toFloat().coerceIn(0f, 100f)
        binding.tvIntensityValue.text = binding.sliderIntensity.value.roundToInt().toString()
        binding.tvGrainValue.text = binding.sliderGrain.value.roundToInt().toString()
        binding.tvHalationValue.text = binding.sliderHalation.value.roundToInt().toString()
        binding.tvVignetteValue.text = binding.sliderVignette.value.roundToInt().toString()
        isUpdatingSlidersProgrammatically = false

        binding.cameraControlsGroup.visibility = View.GONE
        binding.editorSheet.visibility = View.VISIBLE
    }

    private fun updateDraftLook(transform: FilmTemplate.() -> FilmTemplate) {
        val current = draftTemplate ?: activeTemplate ?: return
        val updated = current.transform()
        draftTemplate = updated
        viewfinder.setLook(updated.toLookParams())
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

        binding.editorSheet.visibility = View.GONE
        binding.cameraControlsGroup.visibility = View.VISIBLE
        selectTemplate(finalTemplate)
        showStatusPill("Saved preset ${finalTemplate.name}")
    }

    private fun closeInlineEditor(discardChanges: Boolean) {
        isEditorOpen = false
        draftTemplate = null
        binding.editorSheet.visibility = View.GONE
        binding.cameraControlsGroup.visibility = View.VISIBLE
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

                viewfinder.setLut(parsedLut)
                binding.tvActiveLutBadge.text = parsedLut.title

                if (isEditorOpen) {
                    updateDraftLook { copy(lutFileName = savedFileName) }
                    binding.tvEditorLutName.text = "LUT: $savedFileName"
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

    private fun currentLookParams(): LookParams =
        (if (isEditorOpen) draftTemplate else activeTemplate)?.toLookParams() ?: LookParams()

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
        if (rawLenses.isEmpty()) {
            showStatusPill("No RAW-capable back camera found", persistent = true)
            return
        }

        if (selectedCameraId == null || rawLenses.none { it.cameraId == selectedCameraId }) {
            selectedCameraId = (rawLenses.firstOrNull { it.label == "1x" } ?: rawLenses.first()).cameraId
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

        for (lens in rawLenses) {
            val isSelected = lens.cameraId == selectedCameraId
            val pill = TextView(this).apply {
                text = lens.label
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
                    if (selectedCameraId == lens.cameraId) return@setOnClickListener
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    selectedCameraId = lens.cameraId
                    renderLensSwitcherPills()
                    openSelectedCameraIfReady()
                }
            }
            binding.lensSwitcherContainer.addView(pill)
        }
    }

    private fun openSelectedCameraIfReady() {
        val camId = selectedCameraId ?: return
        val configurer = configurePreviewSurface ?: return
        cameraController.open(camId, configurer)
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
