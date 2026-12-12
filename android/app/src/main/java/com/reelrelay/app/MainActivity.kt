package com.reelrelay.app

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import coil.load
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.imageview.ShapeableImageView
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.tabs.TabLayout
import com.google.android.material.textfield.TextInputEditText
import com.reelrelay.app.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: MainViewModel by viewModels()

    private var player: ExoPlayer? = null
    private var pendingChoice: FormatChoice? = null
    private var pendingImage: ImageChoice? = null
    private var lastPreview: PreviewSource? = null
    private var lastInfo: MediaSummary? = null
    private var lastVideoChoices: List<FormatChoice> = emptyList()
    private var lastAudioChoices: List<FormatChoice> = emptyList()
    private var lastImages: List<ImageChoice> = emptyList()
    private var lastError: String? = null
    private var lastDownloading = false
    private var lastProgress = -1
    private var lastPercentText = ""
    private var lastStatusText = ""
    private var lastEngineText = ""
    private var selectedTab = TAB_VIDEO
    private var suppressTabCallback = false
    private var suppressCoverShape = false
    private var suppressImageShape = false
    private var pendingFileName: String? = null
    private var lastTabCounts = intArrayOf(-1, -1, -1)
    private var suppressExtras = false
    private var lastCaptionKey = ""
    private var lastSubtitleCode = ""

    private val storagePermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val choice = pendingChoice
            val image = pendingImage
            val name = pendingFileName
            pendingChoice = null
            pendingImage = null
            pendingFileName = null
            if (granted) {
                choice?.let { viewModel.startDownload(it, name) }
                image?.let { viewModel.downloadImage(it, name) }
            } else {
                Snackbar.make(binding.root, R.string.storage_permission, Snackbar.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Draw edge-to-edge on modern Android without letting content sit under
        // the status or navigation bars.
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.versionText.text = getString(
            R.string.version_label,
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE,
        )

        binding.previewButton.setOnClickListener { submit() }
        binding.pasteButton.setOnClickListener { pasteLink() }
        binding.cancelButton.setOnClickListener { viewModel.cancelDownload() }
        binding.settingsButton.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.urlInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else {
                false
            }
        }
        binding.coverShapeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressCoverShape || !isChecked) return@addOnButtonCheckedListener
            viewModel.setCoverShape(
                when (checkedId) {
                    R.id.coverShapeLandscape -> "landscape"
                    R.id.coverShapePortrait -> "portrait"
                    R.id.coverShapeSquare -> "square"
                    else -> "auto"
                }
            )
        }
        binding.imageShapeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressImageShape || !isChecked) return@addOnButtonCheckedListener
            viewModel.setImageShape(
                when (checkedId) {
                    R.id.imageShapeLandscape -> "landscape"
                    R.id.imageShapePortrait -> "portrait"
                    R.id.imageShapeSquare -> "square"
                    else -> "auto"
                }
            )
        }
        binding.imageCarouselPrev.setOnClickListener { scrollImageCarousel(-1) }
        binding.imageCarouselNext.setOnClickListener { scrollImageCarousel(1) }

        binding.saveLyricsSwitch.setOnCheckedChangeListener { _, checked ->
            if (!suppressExtras) viewModel.setSaveLyrics(checked)
        }
        binding.fillTagsSwitch.setOnCheckedChangeListener { _, checked ->
            if (!suppressExtras) viewModel.setFillTagsAi(checked)
        }
        binding.saveSubtitlesSwitch.setOnCheckedChangeListener { _, checked ->
            if (!suppressExtras) viewModel.setSaveSubtitles(checked)
        }
        binding.subtitleLanguageSpinner.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long,
                ) {
                    if (suppressExtras) return
                    val captions = viewModel.state.value.info?.captions.orEmpty()
                    captions.getOrNull(position)?.let { viewModel.setSubtitleLanguage(it.code) }
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        binding.subtitleFormatGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressExtras || !isChecked) return@addOnButtonCheckedListener
            viewModel.setSubtitleFormat(if (checkedId == R.id.subtitleFormatVtt) "vtt" else "srt")
        }

        binding.downloadTabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                if (suppressTabCallback) return
                selectedTab = tab.position
                applySectionVisibility()
            }

            override fun onTabUnselected(tab: TabLayout.Tab) = Unit

            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect(::render)
            }
        }

        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun submit() {
        hideKeyboard()
        viewModel.extract(binding.urlInput.text?.toString().orEmpty())
    }

    /** Fills the field from the clipboard, which is how most links arrive. */
    private fun pasteLink() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = clipboard.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(this)
            ?.toString()
            ?.trim()
            .orEmpty()
        if (text.isEmpty()) return
        binding.urlInput.setText(text)
        binding.urlInput.setSelection(text.length)
    }

    private fun needsLegacyPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) != PackageManager.PERMISSION_GRANTED

    private fun requestDownload(choice: FormatChoice) {
        val state = viewModel.state.value
        if (state.downloading || choice.downloadKey() in state.completedKeys) return
        promptFileName(defaultFileName()) { name ->
            pendingFileName = name
            if (needsLegacyPermission()) {
                pendingChoice = choice
                pendingImage = null
                storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            } else {
                viewModel.startDownload(choice, name)
            }
        }
    }

    private fun requestImageDownload(image: ImageChoice) {
        val state = viewModel.state.value
        if (state.downloading || image.downloadKey() in state.completedKeys) return
        val count = state.info?.images?.size ?: 0
        val suggested = if (count > 1) {
            "${defaultFileName()} ${image.index + 1}"
        } else {
            defaultFileName()
        }
        val size = imageOutputLabel(image, state.imageShape)
        promptFileName(suggested, size) { name ->
            pendingFileName = name
            if (needsLegacyPermission()) {
                pendingImage = image
                pendingChoice = null
                storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            } else {
                viewModel.downloadImage(image, name)
            }
        }
    }

    /** The title-based name shown before every download starts. */
    private fun defaultFileName(): String {
        val title = viewModel.state.value.info?.title.orEmpty().trim()
        return sanitizeFileName(title.ifBlank { "ReelRelay" })
    }

    /**
     * Lets the user rename the file before downloading. The extension is added
     * by the downloader, so only the base name is shown here. [output] describes
     * the real saved resolution/format when the caller knows it (images).
     */
    private fun promptFileName(
        suggested: String,
        output: String? = null,
        onConfirm: (String) -> Unit,
    ) {
        val dialog = layoutInflater.inflate(R.layout.dialog_filename, null)
        val input = dialog.findViewById<TextInputEditText>(R.id.fileNameInput)
        input.setText(suggested)
        input.setSelection(suggested.length)
        val outputView = dialog.findViewById<TextView>(R.id.fileOutput)
        if (!output.isNullOrBlank()) {
            outputView.text = output
            outputView.isVisible = true
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.filename_title)
            .setView(dialog)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.download) { _, _ ->
                val typed = input.text?.toString()?.trim().orEmpty()
                onConfirm(typed.ifBlank { suggested })
            }
            .show()
    }

    /** Moves the image strip roughly one thumbnail left or right. */
    private fun scrollImageCarousel(direction: Int) {
        val step = (92 * resources.displayMetrics.density).toInt() +
            (8 * resources.displayMetrics.density).toInt()
        binding.imageCarouselScroll.smoothScrollBy(direction * step, 0)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND || intent.type != "text/plain") return
        val shared = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        val url = Regex("https?://\\S+").find(shared)?.value ?: shared.trim()
        if (url.startsWith("http://") || url.startsWith("https://")) {
            binding.urlInput.setText(url)
            viewModel.extract(url)
        }
    }

    private fun render(state: MainUiState) {
        binding.loadingBar.isVisible = state.loadingInfo
        binding.previewButton.isEnabled = !state.loadingInfo && !state.downloading

        val engineText = when {
            state.engineError != null -> "Engine error: ${state.engineError}"
            state.engineReady -> "On-device engine ready · yt-dlp + ffmpeg"
            else -> getString(R.string.startup)
        }
        if (engineText != lastEngineText) {
            lastEngineText = engineText
            binding.engineStatus.text = engineText
            binding.engineStatus.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (state.engineError != null) R.color.rr_rose else R.color.rr_white,
                )
            )
        }

        val info = state.info
        binding.mediaCard.isVisible = info != null
        binding.homeHint.isVisible = info == null && !state.loadingInfo
        if (info != null && info !== lastInfo) {
            lastInfo = info
            selectedTab = TAB_VIDEO
            binding.titleText.text = info.title
            binding.uploaderText.text = info.uploader
            binding.uploaderText.isVisible = info.uploader.isNotBlank()
            binding.metaText.text = info.durationLabel
            binding.metaText.isVisible = info.durationLabel.isNotBlank()
            binding.thumbnail.load(info.thumbnail) {
                crossfade(220)
                info.images.firstOrNull()?.headers?.forEach { (key, value) -> addHeader(key, value) }
            }

            val playlist = state.playlist
            binding.playlistText.isVisible = playlist != null
            if (playlist != null) {
                binding.playlistText.text = playlistPreview(playlist)
                lastPreview = null
                releasePlayer()
                binding.playerView.isVisible = false
                binding.previewUnavailable.isVisible = false
            } else if (info.preview != lastPreview) {
                lastPreview = info.preview
                showPreview(info.preview)
            }
        } else if (info == null && lastInfo != null) {
            lastInfo = null
            lastPreview = null
            releasePlayer()
            binding.playerView.isVisible = false
            binding.previewUnavailable.isVisible = false
        }

        val images = info?.images.orEmpty()
        val videoChoices = state.choices.filter { it.height > 0 }
        val audioChoices = state.choices.filter { it.height == 0 }
        val hasContent = videoChoices.isNotEmpty() || audioChoices.isNotEmpty() || images.isNotEmpty()

        binding.downloadCard.isVisible = info != null && hasContent
        binding.actionBar.isVisible = info != null && hasContent

        renderVideoChoices(videoChoices, state)
        renderAudioChoices(audioChoices, state)
        renderImages(images, state)
        renderExtras(state, info)
        syncCoverShape(state.coverShape)
        syncImageShape(state.imageShape)
        updateTabs(videoChoices.size, audioChoices.size, images.size)
        updateActionBar(state)

        if (state.downloading != lastDownloading) {
            lastDownloading = state.downloading
            if (state.downloading) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                binding.downloadProgress.post { scrollToProgress() }
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }

        val error = state.error
        if (error == null) {
            lastError = null
        } else if (error != lastError) {
            lastError = error
            Snackbar.make(binding.root, error, Snackbar.LENGTH_LONG).show()
        }
    }

    private fun updateTabs(videoCount: Int, audioCount: Int, imageCount: Int) {
        val counts = intArrayOf(videoCount, audioCount, imageCount)
        val labels = arrayOf(
            getString(R.string.tab_video),
            getString(R.string.tab_audio),
            getString(R.string.tab_images),
        )
        if (!counts.contentEquals(lastTabCounts)) {
            lastTabCounts = counts.copyOf()
            for (index in counts.indices) {
                val tab = binding.downloadTabs.getTabAt(index) ?: continue
                tab.text = getString(R.string.tab_with_count, labels[index], counts[index])
                tab.view.isEnabled = counts[index] > 0
                tab.view.isClickable = counts[index] > 0
                tab.view.alpha = if (counts[index] > 0) 1f else 0.4f
            }
        }

        if (counts[selectedTab] == 0) {
            val firstAvailable = counts.indexOfFirst { it > 0 }
            if (firstAvailable >= 0) selectedTab = firstAvailable
        }
        if (binding.downloadTabs.selectedTabPosition != selectedTab) {
            suppressTabCallback = true
            binding.downloadTabs.getTabAt(selectedTab)?.select()
            suppressTabCallback = false
        }
        applySectionVisibility()
    }

    private fun applySectionVisibility() {
        val state = viewModel.state.value
        val info = state.info
        val hasCaptions = !info?.captions.isNullOrEmpty()
        val showLyrics = selectedTab == TAB_AUDIO
        val showSubtitles = selectedTab == TAB_VIDEO && hasCaptions
        binding.videoSection.isVisible = selectedTab == TAB_VIDEO
        binding.audioSection.isVisible = selectedTab == TAB_AUDIO
        binding.imagesSection.isVisible = selectedTab == TAB_IMAGES
        // Lyrics are an audio companion and subtitles a video companion, so
        // only the matching option is shown on each tab.
        binding.extrasSection.isVisible = info != null && (showLyrics || showSubtitles)
        binding.saveLyricsSwitch.isVisible = showLyrics
        binding.fillTagsSwitch.isVisible = showLyrics
        binding.saveSubtitlesSwitch.isVisible = showSubtitles
        binding.subtitleOptions.isVisible = showSubtitles && state.saveSubtitles
    }

    /**
     * Companion-file card: lyrics toggle, subtitle toggle and the language/
     * format pickers. It is rebuilt only when the caption list changes, so the
     * selected language is not reset on every progress tick.
     */
    private fun renderExtras(state: MainUiState, info: MediaSummary?) {
        if (info == null) {
            binding.extrasSection.isVisible = false
            return
        }
        val captions = info.captions
        val captionKey = captions.joinToString("|") { "${it.code}:${it.automatic}" }
        if (captionKey != lastCaptionKey) {
            lastCaptionKey = captionKey
            val labels = captions.map { it.toString() }
            binding.subtitleLanguageSpinner.adapter = ArrayAdapter(
                this,
                android.R.layout.simple_spinner_item,
                labels,
            ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            lastSubtitleCode = ""
        }
        val wanted = state.subtitleCode.ifBlank {
            captions.firstOrNull { !it.automatic }?.code ?: captions.firstOrNull()?.code.orEmpty()
        }
        if (wanted.isNotEmpty() && wanted != lastSubtitleCode) {
            val index = captions.indexOfFirst { it.code == wanted }
            if (index >= 0) {
                lastSubtitleCode = wanted
                suppressExtras = true
                binding.subtitleLanguageSpinner.setSelection(index, false)
                suppressExtras = false
            }
        }

        suppressExtras = true
        binding.saveLyricsSwitch.isChecked = state.saveLyrics
        binding.fillTagsSwitch.isChecked = state.fillTagsAi
        binding.saveSubtitlesSwitch.isChecked = state.saveSubtitles
        binding.saveSubtitlesSwitch.isEnabled = captions.isNotEmpty()
        binding.subtitleOptions.isVisible =
            selectedTab == TAB_VIDEO && state.saveSubtitles && captions.isNotEmpty()
        val formatId = if (state.subtitleFormat == "vtt") R.id.subtitleFormatVtt else R.id.subtitleFormatSrt
        if (binding.subtitleFormatGroup.checkedButtonId != formatId) {
            binding.subtitleFormatGroup.check(formatId)
        }
        suppressExtras = false
    }

    private fun renderVideoChoices(choices: List<FormatChoice>, state: MainUiState) {
        if (choices != lastVideoChoices) {
            lastVideoChoices = choices
            rebuildFormatRows(binding.videoList, choices)
        }
        updateFormatRows(binding.videoList, choices, state)
        binding.videoEmpty.isVisible = choices.isEmpty()
    }

    private fun renderAudioChoices(choices: List<FormatChoice>, state: MainUiState) {
        if (choices != lastAudioChoices) {
            lastAudioChoices = choices
            rebuildFormatRows(binding.audioList, choices)
        }
        updateFormatRows(binding.audioList, choices, state)
        binding.audioEmpty.isVisible = choices.isEmpty()
    }

    private fun rebuildFormatRows(container: LinearLayout, choices: List<FormatChoice>) {
        container.removeAllViews()
        for (choice in choices) {
            val row = layoutInflater.inflate(R.layout.item_option, container, false)
            row.findViewById<TextView>(R.id.optionTitle).text = choice.displayTitle()
            val detail = row.findViewById<TextView>(R.id.optionDetail)
            detail.text = choice.detail
            detail.isVisible = choice.detail.isNotBlank()
            row.findViewById<MaterialButton>(R.id.optionDownload).setOnClickListener {
                requestDownload(choice)
            }
            container.addView(row)
        }
    }

    private fun updateFormatRows(
        container: LinearLayout,
        choices: List<FormatChoice>,
        state: MainUiState,
    ) {
        for (index in 0 until container.childCount) {
            val choice = choices.getOrNull(index) ?: continue
            val row = container.getChildAt(index)
            val key = choice.downloadKey()
            val downloaded = key in state.completedKeys
            val active = state.downloading && state.activeKey == key
            val button = row.findViewById<MaterialButton>(R.id.optionDownload)
            button.text = getString(
                when {
                    active -> R.string.downloading_status
                    downloaded -> R.string.downloaded_status
                    else -> R.string.download
                }
            )
            // A completed row stays green and inert; it must not download again.
            button.isEnabled = !state.downloading && !downloaded
            button.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (downloaded) R.color.rr_green else R.color.rr_text_soft,
                )
            )
            row.findViewById<TextView>(R.id.optionStatus).isVisible = downloaded
            row.alpha = if (state.downloading && !active) 0.55f else 1f
        }
    }

    /**
     * Renders the Images tab: carousel slides or the video's cover image.
     *
     * Rows are rebuilt only when the photos change, so Coil keeps its cache
     * while the download state toggles the buttons.
     */
    private fun renderImages(images: List<ImageChoice>, state: MainUiState) {
        binding.imagesSummary.isVisible = images.isNotEmpty()
        binding.imagesEmpty.isVisible = images.isEmpty()
        binding.imageCarouselBar.isVisible = images.size > 1
        binding.imagesSummary.text = if (images.isEmpty()) {
            ""
        } else {
            getString(
                if (images.size == 1) R.string.images_summary else R.string.images_summary_plural,
                images.size,
            )
        }

        if (images != lastImages) {
            lastImages = images
            rebuildImageCarousel(images)
            binding.imagesList.removeAllViews()
            for (image in images) {
                val row = layoutInflater.inflate(R.layout.item_image, binding.imagesList, false)
                row.findViewById<TextView>(R.id.imageTitle).text = image.label
                row.findViewById<ShapeableImageView>(R.id.imageThumb).load(image.url) {
                    crossfade(180)
                    image.headers.forEach { (key, value) -> addHeader(key, value) }
                }
                row.findViewById<MaterialButton>(R.id.imageDownload).setOnClickListener {
                    requestImageDownload(image)
                }
                binding.imagesList.addView(row)
            }
        }

        for (index in 0 until binding.imagesList.childCount) {
            val image = images.getOrNull(index) ?: continue
            val row = binding.imagesList.getChildAt(index)
            // Keep the promised download size in step with the shape toggle.
            row.findViewById<TextView>(R.id.imageDetail).text = image.detailFor(state.imageShape)
            applyPreviewShape(row.findViewById(R.id.imageThumb), image, state.imageShape)
            val key = image.downloadKey()
            val downloaded = key in state.completedKeys
            val active = state.downloading && state.activeKey == key
            val button = row.findViewById<MaterialButton>(R.id.imageDownload)
            button.text = getString(
                when {
                    active -> R.string.downloading_status
                    downloaded -> R.string.downloaded_status
                    else -> R.string.download
                }
            )
            // Keep a finished photo inert as well; only an unfinished row runs.
            button.isEnabled = !state.downloading && !downloaded
            button.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (downloaded) R.color.rr_green else R.color.rr_text_soft,
                )
            )
            row.findViewById<TextView>(R.id.imageStatus).isVisible = downloaded
            row.alpha = if (state.downloading && !active) 0.55f else 1f
        }

        // The preview strip follows the same shape so the image itself, not
        // just the caption, shows what the crop will look like.
        for (index in 0 until binding.imageCarousel.childCount) {
            val image = images.getOrNull(index) ?: continue
            applyPreviewShape(
                binding.imageCarousel.getChildAt(index),
                image,
                state.imageShape,
            )
        }
    }

    /**
     * Resolution and format the Images tab will save for [shape].
     *
     * Auto keeps the uploaded photo untouched; the other shapes centre-crop
     * exactly like [ImageCropper], and the extension becomes JPEG.
     */
    private fun imageOutputLabel(image: ImageChoice, shape: String): String =
        image.outputLabel(shape)

    /**
     * Resizes a thumbnail to the aspect ratio of the file [shape] will save,
     * so changing Auto/Landscape/Portrait/Square reshapes the picture itself
     * like an editor's live crop preview. Coil's centre-crop then paints the
     * same centre area [ImageCropper] writes.
     */
    private fun applyPreviewShape(view: View, image: ImageChoice, shape: String) {
        val params = view.layoutParams ?: return
        if (params.width <= 0) return
        val (outWidth, outHeight) = image.outputSize(shape)
        val height = if (outWidth > 0 && outHeight > 0) {
            (params.width.toLong() * outHeight / outWidth).toInt().coerceAtLeast(1)
        } else {
            params.width
        }
        if (params.height == height) return
        params.height = height
        view.layoutParams = params
    }

    /** Keeps the segmented control in step with the ViewModel's saved choice. */
    private fun syncCoverShape(shape: String) {
        val target = when (shape) {
            "landscape" -> R.id.coverShapeLandscape
            "portrait" -> R.id.coverShapePortrait
            "square" -> R.id.coverShapeSquare
            else -> R.id.coverShapeAuto
        }
        if (binding.coverShapeGroup.checkedButtonId == target) return
        suppressCoverShape = true
        binding.coverShapeGroup.check(target)
        suppressCoverShape = false
    }

    /** Keeps the Images-tab shape control in step with the saved choice. */
    private fun syncImageShape(shape: String) {
        val target = when (shape) {
            "landscape" -> R.id.imageShapeLandscape
            "portrait" -> R.id.imageShapePortrait
            "square" -> R.id.imageShapeSquare
            else -> R.id.imageShapeAuto
        }
        if (binding.imageShapeGroup.checkedButtonId == target) return
        suppressImageShape = true
        binding.imageShapeGroup.check(target)
        suppressImageShape = false
    }

    /**
     * Builds the horizontal preview strip. A single photo has no strip, so the
     * rows stay as compact as before; a carousel gets visible side arrows.
     */
    private fun rebuildImageCarousel(images: List<ImageChoice>) {
        binding.imageCarousel.removeAllViews()
        for (image in images) {
            val slide = layoutInflater.inflate(R.layout.item_carousel_image, binding.imageCarousel, false)
            val thumb = slide.findViewById<ShapeableImageView>(R.id.carouselImage)
            thumb.contentDescription = image.label
            thumb.load(image.url) {
                crossfade(180)
                image.headers.forEach { (key, value) -> addHeader(key, value) }
            }
            thumb.setOnClickListener { requestImageDownload(image) }
            binding.imageCarousel.addView(slide)
        }
        binding.imageCarouselScroll.scrollTo(0, 0)
    }

    private fun updateActionBar(state: MainUiState) {
        val showProgress = state.downloading || state.progress >= 100
        binding.downloadProgress.isVisible = showProgress
        binding.downloadProgress.isIndeterminate = state.indeterminate
        if (state.progress != lastProgress) {
            lastProgress = state.progress
            binding.downloadProgress.setProgressCompat(state.progress, true)
        }
        binding.progressPercent.isVisible = showProgress
        val percentText = "${state.progress}%"
        if (percentText != lastPercentText) {
            lastPercentText = percentText
            binding.progressPercent.text = percentText
        }

        val status = state.status.ifBlank {
            if (state.downloading) getString(R.string.downloading) else getString(R.string.downloads_hint)
        }
        if (status != lastStatusText) {
            lastStatusText = status
            binding.statusText.text = status
        }
        val completed = !state.downloading && state.completedKeys.isNotEmpty() && state.error == null
        binding.statusText.setTextColor(
            ContextCompat.getColor(
                this,
                if (completed) R.color.rr_green else R.color.rr_text_soft,
            )
        )
        binding.progressPercent.setTextColor(
            ContextCompat.getColor(this, if (completed) R.color.rr_green else R.color.rr_white)
        )
        binding.cancelButton.isVisible = state.downloading
        binding.urlLayout.isEnabled = !state.downloading
    }

    /** Brings the format list into view when a download starts. */
    private fun scrollToProgress() {
        binding.scroll.smoothScrollTo(0, binding.downloadCard.top)
    }

    private fun playlistPreview(listing: PlaylistListing): String {
        val shown = listing.entries.take(5).mapIndexed { index, entry ->
            "${index + 1}. ${entry.title}"
        }
        return buildString {
            append(shown.joinToString("\n"))
            val rest = listing.entries.size - shown.size
            if (rest > 0) append("\n…and $rest more")
        }
    }

    /**
     * media3 marks the data-source factories as unstable, but they are the
     * documented way to attach request headers to the preview stream.
     */
    @androidx.annotation.OptIn(UnstableApi::class)
    private fun showPreview(source: PreviewSource?) {
        releasePlayer()
        if (source == null) {
            binding.playerView.isVisible = false
            binding.previewUnavailable.isVisible = true
            return
        }

        binding.previewUnavailable.isVisible = false
        binding.playerView.isVisible = true

        val headers = source.headers.toMutableMap()
        val userAgent = headers.entries
            .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.value
            ?: "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
        headers.keys.removeAll { it.equals("User-Agent", ignoreCase = true) }

        val dataSourceFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(userAgent)
            .setDefaultRequestProperties(headers)
            .setAllowCrossProtocolRedirects(true)

        val exoPlayer = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()
        binding.playerView.player = exoPlayer
        exoPlayer.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                binding.playerView.isVisible = false
                binding.previewUnavailable.isVisible = true
            }
        })
        exoPlayer.setMediaItem(MediaItem.fromUri(source.url))
        exoPlayer.prepare()
        player = exoPlayer
    }

    private fun releasePlayer() {
        if (::binding.isInitialized) {
            binding.playerView.player = null
        }
        player?.release()
        player = null
    }

    private fun hideKeyboard() {
        val manager = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        manager.hideSoftInputFromWindow(binding.urlInput.windowToken, 0)
        binding.urlInput.clearFocus()
    }

    override fun onStop() {
        player?.pause()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        // The Settings screen can add a session through the in-app login.
        viewModel.refreshSession()
    }

    override fun onDestroy() {
        releasePlayer()
        super.onDestroy()
    }

    private companion object {
        const val TAB_VIDEO = 0
        const val TAB_AUDIO = 1
        const val TAB_IMAGES = 2
    }
}

/** Title line, with a star for the suggested row. */
internal fun FormatChoice.displayTitle(): String = if (recommended) "★ $label" else label
