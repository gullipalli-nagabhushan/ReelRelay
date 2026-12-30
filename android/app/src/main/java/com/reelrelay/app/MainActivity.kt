package com.reelrelay.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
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
import androidx.core.widget.doAfterTextChanged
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
    private var lastCompletedCount = -1
    private var selectedTab = TAB_VIDEO
    private var suppressTabCallback = false
    private var suppressCoverShape = false
    private var suppressImageShape = false
    private var pendingFileName: String? = null
    private var lastTabCounts = intArrayOf(-1, -1, -1)
    private var suppressExtras = false
    private var lastCaptionKey = ""
    private var lastSubtitleCode = ""
    private var lastPlaylist: PlaylistListing? = null
    private var suppressPlaylist = false
    private var carouselWidthSetting = "comfortable"
    private var lastGroqStatus: Lyrics.KeyStatus? = null
    private var lastLyricsStatus: LyricsLookupStatus? = null
    private var lastFilledTagFields: List<String>? = null
    private var lastEngineLed = -1
    private var lastGuidance = ""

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
        binding.copyLinkButton.setOnClickListener { copyCurrentLink() }
        binding.shareLinkButton.setOnClickListener { shareCurrentLink() }
        binding.cancelButton.setOnClickListener { viewModel.cancelDownload() }
        binding.dockSettingsButton.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.settingsButton.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.urlLayout.setEndIconOnClickListener { clearLink() }
        binding.urlInput.doAfterTextChanged { text ->
            binding.urlLayout.isEndIconVisible = !text.isNullOrBlank()
        }
        binding.urlLayout.isEndIconVisible = false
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
        binding.playlistSelectAll.setOnCheckedChangeListener { _, checked ->
            if (!suppressPlaylist) viewModel.selectAllPlaylist(checked)
        }
        carouselWidthSetting = SettingsStore.load(this).carouselWidth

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

    /** Clears the field and any preview left behind, ready for a new link. */
    private fun clearLink() {
        if (viewModel.state.value.downloading) return
        binding.urlInput.setText("")
        binding.urlInput.requestFocus()
        viewModel.clearLink()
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
        if (state.playlist != null && state.playlistSelection.isEmpty()) {
            Snackbar.make(
                binding.root,
                getString(R.string.playlist_summary_none),
                Snackbar.LENGTH_LONG,
            ).show()
            return
        }
        if (state.playlist != null) {
            // Playlist files are never renamed through one shared dialog:
            // each entry is saved under its own video title.
            pendingFileName = null
            if (needsLegacyPermission()) {
                pendingChoice = choice
                pendingImage = null
                storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            } else {
                viewModel.startDownload(choice, null)
            }
            return
        }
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

    /** The canonical link for the current preview, falling back to the field. */
    private fun currentShareUrl(): String = shareUrlFor(
        viewModel.state.value.info,
        binding.urlInput.text?.toString().orEmpty(),
    )

    private fun copyCurrentLink() {
        val url = currentShareUrl()
        if (url.isBlank()) return
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.share_link_label), url))
        Snackbar.make(binding.root, R.string.link_copied, Snackbar.LENGTH_SHORT).show()
    }

    private fun shareCurrentLink() {
        val url = currentShareUrl()
        if (url.isBlank()) return
        val title = viewModel.state.value.info?.title.orEmpty()
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, url)
            if (title.isNotBlank()) putExtra(Intent.EXTRA_SUBJECT, title)
        }
        startActivity(Intent.createChooser(send, getString(R.string.share_link_chooser)))
    }

    /** Moves the image strip roughly one slide left or right. */
    private fun scrollImageCarousel(direction: Int) {
        val step = (binding.imageCarousel.getChildAt(0)?.width ?: slideWidthPx()) + dp(10)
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

        // The home dot is the real engine light: green only after yt-dlp and
        // ffmpeg both started, rose when boot failed, grey while starting.
        val engineColor = when {
            state.engineError != null -> R.color.rr_rose
            state.engineReady -> R.color.rr_green
            else -> R.color.rr_idle
        }
        if (engineColor != lastEngineLed) {
            lastEngineLed = engineColor
            binding.engineLed.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, engineColor))
            binding.engineLed.contentDescription = when {
                state.engineError != null -> getString(R.string.engine_bad)
                state.engineReady -> getString(R.string.engine_good)
                else -> getString(R.string.startup)
            }
        }

        val info = state.info
        binding.mediaCard.isVisible = info != null
        if (info != null && info !== lastInfo) {
            // A Settings change rebuilds the rows but describes the same media;
            // keeping the current tab and preview makes the change feel live.
            val sameMedia = lastInfo?.webpageUrl == info.webpageUrl &&
                lastInfo?.title == info.title
            lastInfo = info
            if (!sameMedia) selectedTab = TAB_VIDEO
            binding.titleText.text = info.title
            binding.uploaderText.text = info.uploader
            binding.uploaderText.isVisible = info.uploader.isNotBlank()
            binding.metaText.text = info.durationLabel
            binding.metaText.isVisible = info.durationLabel.isNotBlank()
            binding.thumbnail.load(info.thumbnail) {
                crossfade(220)
                info.images.firstOrNull()?.headers?.forEach { (key, value) -> addHeader(key, value) }
            }

            if (state.playlist != null) {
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
        renderVideoChoices(videoChoices, state)
        renderAudioChoices(audioChoices, state)
        renderImages(images, state)
        renderPlaylist(state)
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
        val videoTab = selectedTab == TAB_VIDEO
        binding.videoSection.isVisible = videoTab
        binding.audioSection.isVisible = selectedTab == TAB_AUDIO
        binding.imagesSection.isVisible = selectedTab == TAB_IMAGES
        if (selectedTab == TAB_IMAGES) {
            binding.imageCarouselScroll.post {
                val current = viewModel.state.value
                sizeCarouselSlides(current.info?.images.orEmpty(), current.imageShape)
            }
        }
        // Groq only powers audio companions, so the AI light stays out of the
        // video tab. Subtitles always come from YouTube's own caption list.
        // When that list is empty, say so instead of hiding the option.
        binding.extrasSection.isVisible = info != null && (showLyrics || videoTab)
        binding.extrasTitle.setText(R.string.extras_title)
        binding.saveLyricsSwitch.isVisible = showLyrics
        binding.fillTagsSwitch.isVisible = showLyrics
        binding.saveSubtitlesSwitch.isVisible = videoTab
        binding.saveSubtitlesSwitch.isEnabled = hasCaptions
        binding.subtitlesNotFound.isVisible = videoTab && !hasCaptions
        binding.subtitleOptions.isVisible = videoTab && hasCaptions && state.saveSubtitles
    }

    /**
     * Playlist picker: one checkbox per video, a select-all control and a
     * running count. Rows are rebuilt only when the listing itself changes, so
     * ticking a box never scrolls the list back to the top.
     */
    private fun renderPlaylist(state: MainUiState) {
        val listing = state.playlist
        binding.playlistSection.isVisible = listing != null
        val total = listing?.entries?.size ?: 0
        if (listing == null) {
            lastPlaylist = null
            binding.playlistList.removeAllViews()
            return
        }
        val selected = state.playlistSelection
        val chosen = listing.entries.count { it.url in selected }
        binding.playlistText.text = when {
            total == 0 -> getString(R.string.playlist_summary_none)
            chosen == 0 -> getString(R.string.playlist_summary_none)
            chosen == total -> getString(R.string.playlist_summary_all, total)
            else -> getString(R.string.playlist_summary, chosen, total)
        }
        binding.playlistSelectAll.isVisible = total > 1
        suppressPlaylist = true
        binding.playlistSelectAll.isChecked = total > 0 && chosen == total
        suppressPlaylist = false

        if (listing !== lastPlaylist) {
            lastPlaylist = listing
            binding.playlistList.removeAllViews()
            for ((index, entry) in listing.entries.withIndex()) {
                val row = layoutInflater.inflate(
                    R.layout.item_playlist_entry,
                    binding.playlistList,
                    false,
                )
                row.findViewById<TextView>(R.id.playlistEntryTitle).text =
                    getString(R.string.playlist_entry_title, index + 1, entry.title)
                val duration = row.findViewById<TextView>(R.id.playlistEntryDuration)
                duration.text = entry.durationLabel
                duration.isVisible = entry.durationLabel.isNotBlank()
                val check = row.findViewById<com.google.android.material.checkbox.MaterialCheckBox>(
                    R.id.playlistEntryCheck
                )
                check.setOnCheckedChangeListener { _, checked ->
                    if (!suppressPlaylist) viewModel.setPlaylistEntry(entry.url, checked)
                }
                row.setOnClickListener { check.isChecked = !check.isChecked }
                binding.playlistList.addView(row)
            }
        }

        suppressPlaylist = true
        for (index in 0 until binding.playlistList.childCount) {
            val entry = listing.entries.getOrNull(index) ?: continue
            val row = binding.playlistList.getChildAt(index)
            val check = row.findViewById<com.google.android.material.checkbox.MaterialCheckBox>(
                R.id.playlistEntryCheck
            )
            check.isChecked = entry.url in selected
        }
        suppressPlaylist = false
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
        // Green means the saved key was just proved usable with a real
        // request. Grey means no key, amber means busy/offline, rose means
        // the key was rejected. The video tab never shows it: subtitles come
        // from YouTube, not Groq.
        val showAi = selectedTab == TAB_AUDIO
        binding.aiStatusLed.isVisible = showAi
        binding.aiStatusText.isVisible = showAi
        if (state.groqStatus != lastGroqStatus) {
            lastGroqStatus = state.groqStatus
            binding.aiStatusText.text = getString(
                when (state.groqStatus) {
                    Lyrics.KeyStatus.READY -> R.string.ai_status_ready
                    Lyrics.KeyStatus.MISSING -> R.string.ai_status_missing
                    Lyrics.KeyStatus.INVALID -> R.string.ai_status_invalid
                    Lyrics.KeyStatus.RATE_LIMIT -> R.string.ai_status_busy
                    Lyrics.KeyStatus.NETWORK -> R.string.ai_status_offline
                    Lyrics.KeyStatus.CHECKING -> R.string.ai_status_checking
                }
            )
            binding.aiStatusLed.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(
                    this,
                    when (state.groqStatus) {
                        Lyrics.KeyStatus.READY -> R.color.rr_green
                        Lyrics.KeyStatus.INVALID -> R.color.rr_rose
                        Lyrics.KeyStatus.RATE_LIMIT,
                        Lyrics.KeyStatus.NETWORK,
                        -> R.color.rr_amber
                        else -> R.color.rr_idle
                    },
                )
            )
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

        // Inline result tags beside the labels: found/not found for lyrics and
        // the names of the tag fields Fill Tags would actually change.
        if (state.lyricsStatus != lastLyricsStatus) {
            lastLyricsStatus = state.lyricsStatus
            val tag = when (state.lyricsStatus) {
                LyricsLookupStatus.CHECKING -> StatusTagSpec(
                    getString(R.string.lyrics_checking),
                    StatusTagKind.CHECKING,
                )
                LyricsLookupStatus.FOUND -> StatusTagSpec(
                    getString(R.string.lyrics_found),
                    StatusTagKind.FOUND,
                )
                LyricsLookupStatus.NOT_FOUND -> StatusTagSpec(
                    getString(R.string.lyrics_not_found),
                    StatusTagKind.MISSING,
                )
                LyricsLookupStatus.IDLE -> null
            }
            binding.saveLyricsSwitch.text = switchLabelWithTags(
                this,
                getString(R.string.lyrics_toggle),
                listOfNotNull(tag),
            )
        }
        if (state.filledTagFields != lastFilledTagFields) {
            lastFilledTagFields = state.filledTagFields
            binding.fillTagsSwitch.text = switchLabelWithTags(
                this,
                getString(R.string.ai_tags_toggle),
                state.filledTagFields.map { StatusTagSpec(it, StatusTagKind.FIELD) },
            )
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
            applyPreviewShape(
                row.findViewById(R.id.imageThumb),
                image,
                state.imageShape,
                rowThumbWidthPx(),
            )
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
        // just the caption, shows what the crop will look like. Slides are
        // sized from the real screen width and the photo's own ratio.
        sizeCarouselSlides(images, state.imageShape)
    }

    /**
     * Applies the slide width and each photo's real ratio.
     *
     * Called again when the Images tab becomes visible: a GONE tab has no
     * measured width, so the first pass falls back to the display size.
     */
    private fun sizeCarouselSlides(images: List<ImageChoice>, shape: String) {
        val slideWidth = slideWidthPx()
        for (index in 0 until binding.imageCarousel.childCount) {
            val image = images.getOrNull(index) ?: continue
            applyPreviewShape(
                binding.imageCarousel.getChildAt(index),
                image,
                shape,
                slideWidth,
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
     * Resizes a thumbnail to [width] and the aspect ratio of the file [shape]
     * will save, so changing Auto/Landscape/Portrait/Square reshapes the
     * picture itself like an editor's live crop preview. Coil's centre-crop then
     * paints the same centre area [ImageCropper] writes.
     */
    private fun applyPreviewShape(view: View, image: ImageChoice, shape: String, width: Int) {
        val params = view.layoutParams ?: return
        val height = previewHeightPx(width, image.previewAspect(shape))
        if (params.width == width && params.height == height) return
        params.width = width
        params.height = height
        view.layoutParams = params
    }

    /** Width of one carousel slide from the measured strip and the setting. */
    private fun slideWidthPx(): Int {
        val available = binding.imageCarouselScroll.width
            .takeIf { it > 0 }
            ?: (resources.displayMetrics.widthPixels - dp(48))
        return carouselSlideWidthPx(available, carouselWidthSetting)
    }

    /** Row thumbnails stay small but follow the screen and the real ratio. */
    private fun rowThumbWidthPx(): Int =
        (resources.displayMetrics.widthPixels * 0.26f).toInt().coerceIn(dp(64), dp(112))

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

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
        val completed = !state.downloading && state.completedKeys.isNotEmpty() && state.error == null
        val showProgress = (state.downloading || state.progress >= 100) && !completed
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

        val completedCount = state.completedKeys.size
        val justSaved = completed && lastCompletedCount >= 0 && completedCount > lastCompletedCount
        lastCompletedCount = completedCount
        if (completed) {
            binding.dockCheck.isVisible = true
            if (justSaved) celebrateSave()
        } else {
            binding.dockCheck.animate().cancel()
            binding.dockCheck.alpha = 1f
            binding.dockCheck.scaleX = 1f
            binding.dockCheck.scaleY = 1f
            binding.dockCheck.isVisible = false
        }

        val status = state.status.ifBlank {
            when {
                state.downloading -> getString(R.string.downloading)
                state.info != null -> getString(R.string.dock_ready)
                else -> getString(R.string.dock_start)
            }
        }
        if (status != lastStatusText) {
            lastStatusText = status
            binding.statusText.text = status
        }
        val failed = state.error != null
        binding.statusText.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    failed -> R.color.rr_rose
                    completed -> R.color.rr_green
                    else -> R.color.rr_text_soft
                },
            )
        )
        binding.panelLed.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(
                this,
                when {
                    failed -> R.color.rr_rose
                    state.downloading -> R.color.rr_cyan
                    completed -> R.color.rr_green
                    state.engineReady -> R.color.rr_green
                    else -> R.color.rr_idle
                },
            )
        )
        binding.progressPercent.setTextColor(
            ContextCompat.getColor(this, if (completed) R.color.rr_green else R.color.rr_white)
        )

        val guidance = guidanceFor(state)
        if (guidance != lastGuidance) {
            lastGuidance = guidance
            binding.guidanceText.text = guidance
        }
        binding.cancelButton.isVisible = state.downloading
        binding.dockSettingsButton.isVisible =
            !state.downloading && (completed || state.engineError != null)
        binding.urlLayout.isEnabled = !state.downloading
    }

    /** A small check pop and a confirmation tick when a save finishes. */
    private fun celebrateSave() {
        binding.dockCheck.animate().cancel()
        binding.dockCheck.alpha = 0f
        binding.dockCheck.scaleX = 0.6f
        binding.dockCheck.scaleY = 0.6f
        binding.dockCheck.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(240L)
            .setInterpolator(OvershootInterpolator(1.6f))
            .start()
        val feedback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.VIRTUAL_KEY
        }
        binding.actionBar.performHapticFeedback(feedback)
    }

    /** Fixed, state-driven guidance. No network or model call is involved. */
    private fun guidanceFor(state: MainUiState): String = when {
        state.downloading -> getString(R.string.dock_guidance_downloading)
        state.engineError != null -> getString(R.string.dock_guidance_engine)
        state.loadingInfo -> getString(R.string.dock_guidance_loading)
        state.info == null -> getString(R.string.dock_guidance_start)
        state.error != null -> getString(R.string.dock_guidance_error)
        state.completedKeys.isNotEmpty() ->
            getString(R.string.dock_guidance_saved, MediaPublisher.folderLabel(this))
        state.choices.isEmpty() -> getString(R.string.dock_guidance_empty)
        else -> getString(R.string.dock_guidance_choose)
    }

    /** Brings the format list into view when a download starts. */
    private fun scrollToProgress() {
        binding.scroll.smoothScrollTo(0, binding.downloadCard.top)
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
        // Settings can add a session, change the height cap or resize the
        // carousel. Apply them in place so the user never restarts the app.
        viewModel.refreshSession()
        viewModel.refreshSettings()
        carouselWidthSetting = SettingsStore.load(this).carouselWidth
        viewModel.checkGroq(force = true)
        render(viewModel.state.value)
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

/** The canonical link for a loaded preview, falling back to what was typed. */
internal fun shareUrlFor(info: MediaSummary?, typedUrl: String): String =
    info?.webpageUrl?.trim().orEmpty().ifBlank { typedUrl.trim() }

/** Title line, with a star for the suggested row. */
internal fun FormatChoice.displayTitle(): String = if (recommended) "★ $label" else label
