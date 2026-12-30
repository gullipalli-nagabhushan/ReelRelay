package com.reelrelay.app

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Result of the inline lyrics lookup shown beside Get lyrics. */
enum class LyricsLookupStatus { IDLE, CHECKING, FOUND, NOT_FOUND }

data class MainUiState(
    val engineReady: Boolean = false,
    val engineError: String? = null,
    val loadingInfo: Boolean = false,
    val info: MediaSummary? = null,
    val choices: List<FormatChoice> = emptyList(),
    val playlist: PlaylistListing? = null,
    val downloading: Boolean = false,
    val progress: Int = 0,
    val indeterminate: Boolean = true,
    val status: String = "",
    val error: String? = null,
    val savedName: String? = null,
    val cookiesLoaded: Boolean = false,
    /** Keys of formats or images already saved during this preview. */
    val completedKeys: Set<String> = emptySet(),
    /** The format or image currently downloading, for per-row feedback. */
    val activeKey: String? = null,
    /** Audio cover crop: "auto", "landscape", "portrait" or "square". */
    val coverShape: String = "auto",
    /** Images-tab crop: "auto" keeps the original photo; others centre-crop it. */
    val imageShape: String = "auto",
    /** Look up and attach lyrics (tags + a `.lrc` sidecar). */
    val saveLyrics: Boolean = false,
    /** Fill title/artist/album/credits from the description with Groq. */
    val fillTagsAi: Boolean = false,
    /** Save one caption track as a separate subtitle file. */
    val saveSubtitles: Boolean = false,
    val subtitleCode: String = "",
    val subtitleFormat: String = "srt",
    /** URLs of playlist entries the next batch should download. */
    val playlistSelection: Set<String> = emptySet(),
    /** Result of the real Groq key check that drives the status LED. */
    val groqStatus: Lyrics.KeyStatus = Lyrics.KeyStatus.CHECKING,
    /** Preview lookup beside Get lyrics: found, not found or still checking. */
    val lyricsStatus: LyricsLookupStatus = LyricsLookupStatus.IDLE,
    /** Tag field names the preview lookup beside Fill Tags will fill. */
    val filledTagFields: List<String> = emptyList(),
)

/** Get lyrics was ticked but the audio has no usable lyrics to save. */
private class LyricsUnavailableException(message: String) : Exception(message)

/** Per-entry metadata built from that entry's own extraction, like a single request. */
private data class PreparedPlaylistEntry(
    val title: String,
    val meta: AudioMeta,
    val extras: DownloadExtras,
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as ReelRelayApp
    private val repository = DownloadRepository(application)
    private val _state = MutableStateFlow(
        MainUiState(cookiesLoaded = CookieStore.hasCookies(application)),
    )
    val state: StateFlow<MainUiState> = _state.asStateFlow()

    private var downloadJob: Job? = null
    private var currentProcessId: String? = null
    private var groqJob: Job? = null
    private var lyricsLookupJob: Job? = null
    private var tagsLookupJob: Job? = null
    private var lyricsLookupRequest = 0
    private var tagsLookupRequest = 0
    private var previewTagValues: Map<String, String> = emptyMap()

    /** Raw extraction kept so a Settings change can rebuild the rows at once. */
    private var rawInfo: MediaInfo? = null
    private var playlistSample: MediaSummary? = null
    private var appliedMaxHeight: Int? = null

    init {
        viewModelScope.launch {
            val result = app.awaitEngine()
            _state.update {
                it.copy(
                    engineReady = result.isSuccess,
                    engineError = result.exceptionOrNull()?.let { error ->
                        friendlyError(error.message, CookieStore.hasCookies(app))
                    },
                )
            }
        }
        checkGroq()
    }

    /**
     * Probe the saved Groq key with a tiny models request. The LED stays grey
     * until that request really succeeds, so an expired key never looks ready.
     */
    fun checkGroq(force: Boolean = false) {
        if (!force && groqJob?.isActive == true) return
        val key = runCatching { SettingsStore.groqKey(app) }.getOrNull()
        _state.update {
            it.copy(
                groqStatus = if (key.isNullOrBlank()) {
                    Lyrics.KeyStatus.MISSING
                } else {
                    Lyrics.KeyStatus.CHECKING
                },
            )
        }
        if (key.isNullOrBlank()) {
            groqJob?.cancel()
            return
        }
        groqJob = viewModelScope.launch {
            val status = withContext(Dispatchers.IO) { Lyrics.validateKey(key) }
            _state.update { it.copy(groqStatus = status) }
        }
    }

    /** Cancel inline preview lookups so stale answers cannot update the next link. */
    private fun resetPreviewLookup() {
        lyricsLookupJob?.cancel()
        tagsLookupJob?.cancel()
        lyricsLookupJob = null
        tagsLookupJob = null
        lyricsLookupRequest += 1
        tagsLookupRequest += 1
        previewTagValues = emptyMap()
    }

    private fun previewAudioMeta(info: MediaSummary, state: MainUiState): AudioMeta {
        val meta = info.audioMeta(state.coverShape)
        return if (state.fillTagsAi && previewTagValues.isNotEmpty()) {
            meta.withTagValues(previewTagValues)
        } else {
            meta
        }
    }

    /**
     * Resolve lyrics for the current single audio item in the background so
     * the tag beside Get lyrics says found or not found before any download.
     */
    private fun refreshLyricsStatus() {
        lyricsLookupJob?.cancel()
        val requestId = ++lyricsLookupRequest
        val snapshot = _state.value
        val info = snapshot.info
        if (!snapshot.saveLyrics || info == null || snapshot.playlist != null) {
            if (snapshot.lyricsStatus != LyricsLookupStatus.IDLE) {
                _state.update { it.copy(lyricsStatus = LyricsLookupStatus.IDLE) }
            }
            return
        }
        _state.update { it.copy(lyricsStatus = LyricsLookupStatus.CHECKING) }
        val meta = previewAudioMeta(info, snapshot)
        lyricsLookupJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { resolveAudioLyrics(meta) }
            if (requestId != lyricsLookupRequest || !_state.value.saveLyrics) return@launch
            _state.update {
                it.copy(
                    lyricsStatus = if (result?.available == true) {
                        LyricsLookupStatus.FOUND
                    } else {
                        LyricsLookupStatus.NOT_FOUND
                    },
                )
            }
        }
    }

    /**
     * Run the same description read as the download and list the tag fields
     * that would actually change, so Fill Tags can show them beside its label.
     */
    private fun refreshFilledTags() {
        tagsLookupJob?.cancel()
        val requestId = ++tagsLookupRequest
        val snapshot = _state.value
        val info = snapshot.info
        if (!snapshot.fillTagsAi || info == null || snapshot.playlist != null) {
            previewTagValues = emptyMap()
            if (snapshot.filledTagFields.isNotEmpty()) {
                _state.update { it.copy(filledTagFields = emptyList()) }
            }
            refreshLyricsStatus()
            return
        }
        if (snapshot.filledTagFields.isNotEmpty()) {
            _state.update { it.copy(filledTagFields = emptyList()) }
        }
        val key = runCatching { SettingsStore.groqKey(app) }.getOrNull().orEmpty()
        if (key.isBlank() || info.description.isBlank()) {
            previewTagValues = emptyMap()
            refreshLyricsStatus()
            return
        }
        val meta = info.audioMeta(snapshot.coverShape)
        tagsLookupJob = viewModelScope.launch {
            val tags = withContext(Dispatchers.IO) {
                runCatching {
                    Lyrics.tagsFromDescription(
                        key,
                        meta.title,
                        meta.artist,
                        meta.description,
                    )
                }.getOrDefault(emptyMap())
            }
            if (requestId != tagsLookupRequest || !_state.value.fillTagsAi) return@launch
            previewTagValues = tags
            val fields = meta.filledTagFields(tags)
            _state.update { it.copy(filledTagFields = fields) }
            refreshLyricsStatus()
        }
    }

    fun extract(rawUrl: String) {
        val url = rawUrl.trim()
        if (url.isBlank()) {
            _state.update { it.copy(error = string(R.string.empty_url)) }
            return
        }
        resetPreviewLookup()
        viewModelScope.launch {
            rawInfo = null
            playlistSample = null
            appliedMaxHeight = null
            _state.update {
                it.copy(
                    loadingInfo = true,
                    error = null,
                    info = null,
                    choices = emptyList(),
                    playlist = null,
                    status = "",
                    savedName = null,
                    progress = 0,
                    indeterminate = false,
                    completedKeys = emptySet(),
                    activeKey = null,
                    lyricsStatus = LyricsLookupStatus.IDLE,
                    filledTagFields = emptyList(),
                )
            }
            try {
                app.awaitEngine().getOrThrow()
                val cookies = CookieStore.pathFor(app, url)
                if (isPlaylistUrl(url)) {
                    loadPlaylist(url, cookies)
                } else {
                    loadVideo(url, cookies)
                }
            } catch (t: Throwable) {
                _state.update {
                    it.copy(
                        loadingInfo = false,
                        error = friendlyError(t.message, CookieStore.hasCookies(app))
                            ?: "The link could not be read.",
                    )
                }
            }
        }
    }

    /** Drops the current preview when the user clears the link field. */
    fun clearLink() {
        if (_state.value.downloading) return
        resetPreviewLookup()
        rawInfo = null
        playlistSample = null
        appliedMaxHeight = null
        _state.update {
            it.copy(
                loadingInfo = false,
                info = null,
                choices = emptyList(),
                playlist = null,
                playlistSelection = emptySet(),
                progress = 0,
                indeterminate = true,
                status = "",
                error = null,
                savedName = null,
                completedKeys = emptySet(),
                activeKey = null,
                lyricsStatus = LyricsLookupStatus.IDLE,
                filledTagFields = emptyList(),
            )
        }
    }

    private suspend fun loadVideo(url: String, cookies: String?) {
        val settings = SettingsStore.load(app)
        val maxHeight = settings.maxHeight
        val info = withContext(Dispatchers.IO) {
            repository.extractInfo(url, cookies)
        }
        val summary = buildSummary(info, maxHeight)
        // yt-dlp's thumbnail dimensions can be a little optimistic; read the
        // real image header so the Images tab shows the size that will be
        // saved. Probe failures keep the metadata size.
        val measured = summary.copy(
            images = summary.images.map { image ->
                val actual = ImageSize.measure(image.url, image.headers)
                if (actual == null || actual.first <= 0 || actual.second <= 0) {
                    image
                } else {
                    image.copy(width = actual.first, height = actual.second)
                }
            }
        )
        rawInfo = info
        appliedMaxHeight = maxHeight
        _state.update {
            it.copy(
                loadingInfo = false,
                info = measured,
                choices = measured.choices,
                playlist = null,
                playlistSelection = emptySet(),
                error = if (measured.choices.isEmpty() && measured.images.isEmpty()) {
                    "No downloadable formats were found for this link."
                } else {
                    null
                },
                lyricsStatus = LyricsLookupStatus.IDLE,
                filledTagFields = emptyList(),
            )
        }
        refreshFilledTags()
    }

    private suspend fun loadPlaylist(url: String, cookies: String?) {
        val listing = withContext(Dispatchers.IO) {
            repository.listPlaylist(url, cookies)
        } ?: throw IllegalStateException(
            "This playlist could not be read. It may be private, empty or unavailable.",
        )

        // One short extract tells us which heights the playlist really offers.
        val settings = SettingsStore.load(app)
        val maxHeight = settings.maxHeight
        val sample = withContext(Dispatchers.IO) {
            readPlaylistSample(listing, cookies, maxHeight)
        }
        val summary = buildPlaylistSummary(listing, sample, maxHeight)
        rawInfo = null
        playlistSample = sample
        appliedMaxHeight = maxHeight
        _state.update {
            it.copy(
                loadingInfo = false,
                info = summary,
                choices = summary.choices,
                playlist = listing,
                playlistSelection = defaultPlaylistSelection(
                    listing,
                    settings.playlistSelectAll,
                ),
                error = null,
                lyricsStatus = LyricsLookupStatus.IDLE,
                filledTagFields = emptyList(),
            )
        }
        refreshFilledTags()
    }

    /** Tries the first few entries so an unavailable opener does not break it. */
    private suspend fun readPlaylistSample(
        listing: PlaylistListing,
        cookies: String?,
        maxHeight: Int,
    ): MediaSummary? {
        for (entry in listing.entries.take(3)) {
            currentCoroutineContext().ensureActive()
            val summary = runCatching {
                val info = repository.extractInfo(entry.url, cookies)
                buildSummary(info, maxHeight)
            }.getOrNull()
            if (summary != null && summary.choices.any { it.height > 0 }) return summary
        }
        return null
    }

    /** Reflects a session captured by the in-app login screen. */
    fun refreshSession() {
        _state.update { it.copy(cookiesLoaded = CookieStore.hasCookies(app)) }
    }

    /** Audio-tab cover crop, chosen before pressing a download button. */
    fun setCoverShape(shape: String) {
        if (shape == _state.value.coverShape) return
        _state.update { it.copy(coverShape = shape) }
    }

    /** Images-tab crop, chosen before pressing an image's download button. */
    fun setImageShape(shape: String) {
        if (shape == _state.value.imageShape) return
        _state.update { it.copy(imageShape = shape) }
    }

    /** Companion-file toggles, applied to the next video/audio download. */
    fun setSaveLyrics(enabled: Boolean) {
        if (enabled == _state.value.saveLyrics) return
        _state.update { it.copy(saveLyrics = enabled) }
        refreshLyricsStatus()
    }

    /** Fill song tags from the description with the saved Groq key. */
    fun setFillTagsAi(enabled: Boolean) {
        if (enabled == _state.value.fillTagsAi) return
        _state.update { it.copy(fillTagsAi = enabled) }
        refreshFilledTags()
    }

    fun setSaveSubtitles(enabled: Boolean) {
        if (enabled == _state.value.saveSubtitles) return
        _state.update { it.copy(saveSubtitles = enabled) }
    }

    fun setSubtitleLanguage(code: String) {
        if (code == _state.value.subtitleCode) return
        _state.update { it.copy(subtitleCode = code) }
    }

    fun setSubtitleFormat(format: String) {
        val normalised = if (format == "vtt") "vtt" else "srt"
        if (normalised == _state.value.subtitleFormat) return
        _state.update { it.copy(subtitleFormat = normalised) }
    }

    /** Tick or untick one playlist video before the batch starts. */
    fun setPlaylistEntry(url: String, selected: Boolean) {
        if (url.isBlank()) return
        _state.update {
            val next = if (selected) {
                it.playlistSelection + url
            } else {
                it.playlistSelection - url
            }
            if (next == it.playlistSelection) it else it.copy(playlistSelection = next)
        }
    }

    /** Select-all / clear-all for the current playlist listing. */
    fun selectAllPlaylist(selectAll: Boolean) {
        val listing = _state.value.playlist ?: return
        val next = defaultPlaylistSelection(listing, selectAll)
        _state.update {
            if (next == it.playlistSelection) it else it.copy(playlistSelection = next)
        }
    }

    /**
     * Re-reads Settings and rebuilds the current rows when the height cap
     * changed, so an option picked in Settings applies without pasting the
     * link again. Appearance settings are read by the activity on resume.
     */
    fun refreshSettings() {
        checkGroq()
        val settings = SettingsStore.load(app)
        val current = _state.value
        val info = current.info ?: return
        if (settings.maxHeight == appliedMaxHeight) return
        appliedMaxHeight = settings.maxHeight
        val rebuilt = when {
            current.playlist != null -> buildPlaylistSummary(
                current.playlist,
                playlistSample,
                settings.maxHeight,
            )
            rawInfo != null -> buildSummary(rawInfo!!, settings.maxHeight)
            else -> null
        } ?: return
        val merged = if (rebuilt.images.isEmpty() && info.images.isNotEmpty()) {
            rebuilt.copy(images = info.images)
        } else {
            rebuilt
        }
        _state.update { it.copy(info = merged, choices = merged.choices) }
    }

    /**
     * Starts one format chosen from a Video or Audio row.
     *
     * Keeping the choice explicit means every row can download its own format
     * without a shared dropdown, and [activeKey] lets the UI show progress on
     * exactly that row.
     */
    fun startDownload(choice: FormatChoice, fileName: String? = null) {
        val snapshot = _state.value
        val info = snapshot.info ?: return
        val url = info.webpageUrl.ifBlank { return }
        if (snapshot.downloading) return

        val key = choice.downloadKey()
        // A green "Downloaded" row is a finished job, not a button to run
        // again. Tapping it used to start a second copy.
        if (key in snapshot.completedKeys) return
        val playlist = snapshot.playlist
        val entries = playlist?.let {
            selectedPlaylistEntries(it, snapshot.playlistSelection)
        }
        if (playlist != null && entries.isNullOrEmpty()) {
            _state.update {
                it.copy(error = "Select at least one video in the playlist first.")
            }
            return
        }
        val processId = "reelrelay-${System.currentTimeMillis()}"
        currentProcessId = processId
        val settings = SettingsStore.load(app)
        downloadJob = viewModelScope.launch {
            _state.update {
                it.copy(
                    downloading = true,
                    progress = 0,
                    // Determinate from the first frame: an indeterminate bar
                    // restarting its animation looked like a second download.
                    indeterminate = false,
                    status = string(R.string.downloading),
                    error = null,
                    savedName = null,
                    activeKey = key,
                )
            }
            try {
                val customName = fileName?.takeIf { it.isNotBlank() }
                if (playlist != null) {
                    downloadPlaylist(
                        entries.orEmpty(),
                        choice,
                        processId,
                        settings,
                        key,
                        snapshot,
                    )
                } else {
                    downloadSingle(
                        url,
                        info.title,
                        choice,
                        processId,
                        info.audioMeta(snapshot.coverShape),
                        settings,
                        key,
                        customName,
                        extrasFor(snapshot, info, choice),
                    )
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (missing: LyricsUnavailableException) {
                _state.update {
                    it.copy(
                        downloading = false,
                        indeterminate = false,
                        progress = 0,
                        status = "",
                        error = missing.message,
                        activeKey = null,
                    )
                }
            } catch (t: Throwable) {
                // Cancel is reported by cancelDownload(); do not overwrite that
                // message with a socket/ffmpeg error from the cancelled job.
                currentCoroutineContext().ensureActive()
                val message = if (t is YoutubeDL.CanceledException) {
                    "Download cancelled."
                } else {
                    friendlyError(t.message, CookieStore.hasCookies(app))
                        ?: "The download failed."
                }
                _state.update {
                    it.copy(
                        downloading = false,
                        indeterminate = false,
                        status = "",
                        error = message,
                        activeKey = null,
                    )
                }
            } finally {
                // A cancel followed immediately by a new download must not let
                // the old job clear the new job's process id. Playlist entries
                // use "$processId-$index".
                if (currentProcessId == processId ||
                    currentProcessId?.startsWith("$processId-") == true
                ) {
                    currentProcessId = null
                }
            }
        }
    }

    /**
     * Downloads one photo from the Images list.
     *
     * The same progress/status state as a video download drives the pinned bar,
     * so the Images card does not need its own progress widget. Carousel slides
     * are numbered to keep the original order in the Downloads folder.
     */
    fun downloadImage(image: ImageChoice, fileName: String? = null) {
        val snapshot = _state.value
        val info = snapshot.info ?: return
        if (snapshot.downloading) return

        val processId = "reelrelay-image-${System.currentTimeMillis()}"
        val key = image.downloadKey()
        if (key in snapshot.completedKeys) return
        currentProcessId = processId
        downloadJob = viewModelScope.launch {
            _state.update {
                it.copy(
                    downloading = true,
                    progress = 0,
                    indeterminate = false,
                    status = "Downloading ${image.label}…",
                    error = null,
                    savedName = null,
                    activeKey = key,
                )
            }
            var produced: File? = null
            try {
                val supplied = fileName?.takeIf { it.isNotBlank() }
                val savedName = if (supplied != null) {
                    "${sanitizeFileName(supplied)}.${image.ext}"
                } else {
                    val base = sanitizeFileName(info.title)
                    if (info.images.size > 1) {
                        "$base ${image.index + 1}.${image.ext}"
                    } else {
                        "$base.${image.ext}"
                    }
                }
                var lastPercent = -1
                var lastStatusAt = 0L
                val file = withContext(Dispatchers.IO) {
                    repository.downloadImage(
                        image,
                        savedName,
                        processId,
                        snapshot.imageShape
                    ) { p, _, line ->
                        val percent = p.coerceIn(0f, 100f).toInt()
                        val now = System.currentTimeMillis()
                        if (percent == lastPercent && now - lastStatusAt < 400L) {
                            return@downloadImage
                        }
                        lastPercent = percent
                        lastStatusAt = now
                        _state.update {
                            it.copy(
                                progress = percent,
                                indeterminate = false,
                                status = line.ifBlank { "Downloading ${image.label}…" },
                            )
                        }
                    }
                }
                produced = file
                val folder = MediaPublisher.folderLabel(app)
                _state.update {
                    it.copy(
                        progress = 99,
                        // The final copy into MediaStore has no byte-level
                        // progress; animate the bar instead of freezing at 99%.
                        indeterminate = true,
                        status = "Saving to $folder…",
                    )
                }
                val uri = withContext(Dispatchers.IO) { MediaPublisher.publish(app, file) }
                val location = uri?.let { MediaPublisher.locationOf(app, it) }
                _state.update {
                    it.copy(
                        downloading = false,
                        progress = 100,
                        indeterminate = false,
                        status = if (uri != null) {
                            "Downloaded · ${location ?: folder}"
                        } else {
                            "The image could not be saved."
                        },
                        savedName = if (uri != null) file.name else null,
                        completedKeys = if (uri != null) it.completedKeys + key else it.completedKeys,
                        activeKey = null,
                    )
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                // A cancelled image fetch throws IOException from the closed
                // socket; keep the "Download cancelled." message.
                currentCoroutineContext().ensureActive()
                _state.update {
                    it.copy(
                        downloading = false,
                        indeterminate = false,
                        status = "",
                        error = friendlyError(t.message, CookieStore.hasCookies(app))
                            ?: "The image download failed.",
                        activeKey = null,
                    )
                }
            } finally {
                produced?.parentFile?.deleteRecursively()
                if (currentProcessId == processId) currentProcessId = null
            }
        }
    }

    private fun playlistLyricsMessage(outcomes: List<LyricsOutcome>): String? {
        if (outcomes.isEmpty()) return null
        val clean = outcomes.count {
            it == LyricsOutcome.SAVED_TIMED || it == LyricsOutcome.SAVED_PLAIN
        }
        val missing = outcomes.count { it == LyricsOutcome.NONE }
        val problems = outcomes.count {
            it != LyricsOutcome.NOT_REQUESTED &&
                it != LyricsOutcome.SAVED_TIMED &&
                it != LyricsOutcome.SAVED_PLAIN &&
                it != LyricsOutcome.NONE
        }
        if (clean == 0 && missing == 0 && problems == 0) return null
        val parts = mutableListOf<String>()
        if (clean > 0) parts += "$clean saved"
        if (missing > 0) parts += "$missing not found"
        if (problems > 0) parts += "$problems need attention"
        return "Lyrics: " + parts.joinToString(", ") + "."
    }

    /** Plain-language result of the optional lyric save. */
    private fun lyricsMessage(outcome: LyricsOutcome): String? = when (outcome) {
        LyricsOutcome.NOT_REQUESTED -> null
        LyricsOutcome.SAVED_TIMED -> "Lyrics saved with timings."
        LyricsOutcome.SAVED_PLAIN -> "Lyrics saved."
        LyricsOutcome.NONE -> "No lyrics found for this song."
        LyricsOutcome.LOOKUP_FAILED -> "Lyrics could not be looked up."
        LyricsOutcome.SAVE_FAILED -> "Lyrics were found but could not be saved."
        LyricsOutcome.NO_KEY -> "Lyrics saved, but timings need a Groq key."
        LyricsOutcome.KEY_REJECTED -> "Lyrics saved, but the Groq key was rejected."
        LyricsOutcome.RATE_LIMITED -> "Lyrics saved, but Groq is busy. Try again later."
        LyricsOutcome.NETWORK -> "Lyrics saved, but Groq could not be reached."
        LyricsOutcome.TIMING_FAILED -> "Lyrics saved, but timings could not be added."
    }

    /** Plain-language result of the optional YouTube subtitle save. */
    private fun subtitleMessage(outcome: SubtitleOutcome): String? = when (outcome) {
        SubtitleOutcome.NOT_REQUESTED -> null
        SubtitleOutcome.SAVED -> "YouTube subtitles saved."
        SubtitleOutcome.NOT_FOUND -> "No YouTube subtitles found for this video."
        SubtitleOutcome.SAVE_FAILED -> "Subtitles were found but could not be saved."
    }

    private fun playlistSubtitleMessage(outcomes: List<SubtitleOutcome>): String? {
        if (outcomes.isEmpty()) return null
        val saved = outcomes.count { it == SubtitleOutcome.SAVED }
        val missing = outcomes.count { it == SubtitleOutcome.NOT_FOUND }
        val failed = outcomes.count { it == SubtitleOutcome.SAVE_FAILED }
        if (saved == 0 && missing == 0 && failed == 0) return null
        val parts = mutableListOf<String>()
        if (saved > 0) parts += "$saved saved"
        if (missing > 0) parts += "$missing not found"
        if (failed > 0) parts += "$failed could not be saved"
        return "Subtitles: " + parts.joinToString(", ") + "."
    }

    /**
     * Replace video-derived tags with song facts from the description when the
     * AI tag switch is on. A failure keeps the original tags.
     */
    private suspend fun withAiTags(
        meta: AudioMeta,
        enabled: Boolean = _state.value.fillTagsAi,
    ): AudioMeta {
        if (!enabled) return meta
        val key = runCatching { SettingsStore.groqKey(app) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: return meta
        val tags = withContext(Dispatchers.IO) {
            runCatching {
                Lyrics.tagsFromDescription(
                    key,
                    meta.title,
                    meta.artist,
                    meta.description,
                )
            }.getOrDefault(emptyMap())
        }
        if (tags.isEmpty()) return meta
        return meta.withTagValues(tags)
    }

    private suspend fun downloadSingle(
        url: String,
        title: String,
        choice: FormatChoice,
        processId: String,
        meta: AudioMeta?,
        settings: DownloadSettings,
        key: String,
        fileName: String? = null,
        extras: DownloadExtras = DownloadExtras(),
    ) {
        var produced: File? = null
        var lastPercent = -1
        var lastStatusAt = 0L
        try {
            val cookies = cookiesPath(url)
            val effectiveMeta = meta?.let { withAiTags(it) }
            // "Get lyrics" proves lyrics exist before any audio is fetched, so
            // a missing lyrics block rejects the download instead of silently
            // producing an audio file without the requested `.lrc`.
            var verifiedLyrics: Lyrics.Result? = null
            if (extras.saveLyrics && effectiveMeta != null) {
                _state.update { it.copy(status = "Checking lyrics…") }
                val result = withContext(Dispatchers.IO) { resolveAudioLyrics(effectiveMeta) }
                if (result == null || !result.available) {
                    throw LyricsUnavailableException(LYRICS_UNAVAILABLE_MESSAGE)
                }
                verifiedLyrics = result
            }
            // With AI tags on, the description's song name is authoritative;
            // fall back to the video title when the description did not state
            // one. A name typed in the dialog still wins.
            val effectiveTitle = if (fileName.isNullOrBlank()) {
                effectiveMeta?.title ?: title
            } else {
                title
            }
            val result = withContext(Dispatchers.IO) {
                repository.download(
                    url,
                    effectiveTitle,
                    choice,
                    processId,
                    cookies,
                    effectiveMeta,
                    settings,
                    fileName,
                    extras,
                    verifiedLyrics,
                ) { progress, eta, line ->
                    // Segment workers report every few kilobytes; rendering a
                    // whole screen for each one is what made the UI stutter.
                    val percent = progress.coerceIn(0f, 100f).toInt()
                    val now = System.currentTimeMillis()
                    if (percent == lastPercent && now - lastStatusAt < 450L) return@download
                    lastPercent = percent
                    lastStatusAt = now
                    _state.update {
                        it.copy(
                            progress = percent,
                            indeterminate = false,
                            status = progressLine(progress, eta, line),
                        )
                    }
                }
            }
            val file = result.media
            produced = file
            val folder = MediaPublisher.folderLabel(app)
            _state.update {
                it.copy(
                    progress = 99,
                    // MediaStore's copy is opaque; animate instead of freezing.
                    indeterminate = true,
                    status = "Saving to $folder…",
                )
            }
            val uri = withContext(Dispatchers.IO) { MediaPublisher.publish(app, file) }
            val companions = withContext(Dispatchers.IO) {
                result.sidecars.count { sidecar -> MediaPublisher.publish(app, sidecar) != null }
            }
            val location = uri?.let { MediaPublisher.locationOf(app, it) }
            val lyricsNote = lyricsMessage(result.lyrics)
            val subtitleNote = subtitleMessage(result.subtitles)
            _state.update {
                it.copy(
                    downloading = false,
                    progress = 100,
                    indeterminate = false,
                    status = if (uri != null) {
                        buildString {
                            append("Downloaded · ${location ?: folder}")
                            if (companions > 0) append(" · +$companions companion file(s)")
                            if (lyricsNote != null) append(" · $lyricsNote")
                            if (subtitleNote != null) append(" · $subtitleNote")
                        }
                    } else {
                        "The file could not be saved."
                    },
                    savedName = if (uri != null) file.name else null,
                    completedKeys = if (uri != null) it.completedKeys + key else it.completedKeys,
                    activeKey = null,
                )
            }
        } finally {
            produced?.parentFile?.deleteRecursively()
        }
    }

    /** Companion files requested in the extras card for the next download. */
    private fun extrasFor(
        state: MainUiState,
        info: MediaSummary,
        choice: FormatChoice,
    ): DownloadExtras {
        val audio = choice.kind == "audio"
        val wantsSubtitles = !audio && state.saveSubtitles
        val caption = if (wantsSubtitles) {
            info.caption(state.subtitleCode)
        } else {
            null
        }
        return DownloadExtras(
            saveLyrics = audio && state.saveLyrics,
            subtitle = caption,
            subtitleRequested = wantsSubtitles,
            subtitleFormat = state.subtitleFormat,
            subtitleHeaders = info.httpHeaders,
        )
    }

    /**
     * Extracts one playlist entry on its own and builds the same summary,
     * AudioMeta and DownloadExtras a single-video download would use: its own
     * title, channel, description, duration, tags, captions and headers.
     */
    private suspend fun preparePlaylistEntry(
        entry: PlaylistEntry,
        choice: FormatChoice,
        processId: String,
        settings: DownloadSettings,
        state: MainUiState,
    ): PreparedPlaylistEntry {
        val info = repository.extractInfo(
            entry.url,
            cookiesPath(entry.url),
            processId,
        )
        val summary = buildSummary(info, settings.maxHeight)
        val meta = withAiTags(summary.audioMeta(state.coverShape), state.fillTagsAi)
        return PreparedPlaylistEntry(
            title = summary.title.ifBlank { meta.title },
            meta = meta,
            extras = extrasFor(state, summary, choice),
        )
    }

    /**
     * Downloads each playlist entry in order with the same quality rule, so a
     * phone never runs several ffmpeg muxes at once. Every entry is extracted
     * and tagged individually, and its file is named from that entry's own
     * title. A failing entry is reported and skipped instead of aborting the
     * whole playlist.
     */
    private suspend fun downloadPlaylist(
        selectedEntries: List<PlaylistEntry>,
        choice: FormatChoice,
        processId: String,
        settings: DownloadSettings,
        key: String,
        state: MainUiState,
    ) {
        val total = selectedEntries.size
        val wantsLyrics = choice.kind == "audio" && state.saveLyrics
        val verifiedLyrics = HashMap<String, Lyrics.Result>()
        val preparedEntries = HashMap<String, PreparedPlaylistEntry>()
        val failed = mutableListOf<String>()
        val failedUrls = HashSet<String>()
        // Get lyrics verifies every selected audio entry before the batch
        // starts, so a missing song never downloads audio without its `.lrc`.
        if (wantsLyrics) {
            for ((index, entry) in selectedEntries.withIndex()) {
                currentCoroutineContext().ensureActive()
                val position = index + 1
                _state.update {
                    it.copy(
                        progress = ((index * 100) / total).coerceIn(0, 99),
                        indeterminate = false,
                        status = "Checking lyrics · Item $position of $total · ${entry.title}",
                    )
                }
                val prepId = "$processId-prep-$index"
                currentProcessId = prepId
                val prepared = try {
                    preparePlaylistEntry(entry, choice, prepId, settings, state)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (t: Throwable) {
                    failed += entry.title
                    failedUrls += entry.url
                    continue
                }
                preparedEntries[entry.url] = prepared
                val result = withContext(Dispatchers.IO) {
                    resolveAudioLyrics(prepared.meta)
                }
                if (result == null || !result.available) {
                    throw LyricsUnavailableException(
                        "${entry.title}: no lyrics were found, so the playlist was not " +
                            "downloaded. Untick Get lyrics to download it without .lrc files."
                    )
                }
                verifiedLyrics[entry.url] = result
            }
        }
        var saved = 0
        var overall = 0
        var companions = 0
        val lyricsOutcomes = mutableListOf<LyricsOutcome>()
        val subtitleOutcomes = mutableListOf<SubtitleOutcome>()

        for ((index, entry) in selectedEntries.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (entry.url in failedUrls) continue
            currentProcessId = "$processId-$index"
            val position = index + 1
            overall = maxOf(overall, (index * 100) / total)
            _state.update {
                it.copy(
                    progress = overall,
                    indeterminate = false,
                    status = "Item $position of $total · ${entry.title}",
                )
            }
            var produced: File? = null
            var lastPercent = -1
            var lastStatusAt = 0L
            try {
                val prepared = preparedEntries[entry.url] ?: run {
                    val prepId = "$processId-prep-$index"
                    currentProcessId = prepId
                    preparePlaylistEntry(entry, choice, prepId, settings, state)
                }
                currentProcessId = "$processId-$index"
                val meta = prepared.meta
                val result = withContext(Dispatchers.IO) {
                    repository.download(
                        entry.url,
                        prepared.title,
                        choice,
                        "$processId-$index",
                        cookiesPath(entry.url),
                        meta,
                        settings,
                        null,
                        prepared.extras,
                        verifiedLyrics[entry.url],
                    ) { p, _, _ ->
                        val percent = p.coerceIn(0f, 100f).toInt()
                        val now = System.currentTimeMillis()
                        if (percent == lastPercent && now - lastStatusAt < 450L) return@download
                        lastPercent = percent
                        lastStatusAt = now
                        val within = p.coerceIn(0f, 100f) / 100f
                        val mapped = (((index + within) / total) * 100f).toInt()
                        overall = maxOf(overall, mapped.coerceIn(0, 99))
                        _state.update {
                            it.copy(
                                progress = overall,
                                indeterminate = false,
                                status = "$position/$total · $percent% · " +
                                    entry.title.take(60),
                            )
                        }
                    }
                }
                val file = result.media
                produced = file
                lyricsOutcomes += result.lyrics
                subtitleOutcomes += result.subtitles
                _state.update {
                    it.copy(
                        progress = overall,
                        indeterminate = true,
                        status = "Saving $position/$total to ${MediaPublisher.folderLabel(app)}…",
                    )
                }
                val uri = withContext(Dispatchers.IO) { MediaPublisher.publish(app, file) }
                companions += withContext(Dispatchers.IO) {
                    result.sidecars.count { sidecar -> MediaPublisher.publish(app, sidecar) != null }
                }
                if (uri != null) saved++ else failed += entry.title
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                if (t is YoutubeDL.CanceledException) throw CancellationException("Download cancelled.")
                failed += entry.title
                failedUrls += entry.url
            } finally {
                produced?.parentFile?.deleteRecursively()
            }
        }

        val audioOnly = choice.extractAudioFormat != null ||
            (choice.video == null && choice.mergeTo == null && choice.height == 0)
        val kind = if (audioOnly) "audio files" else "files"
        val folder = MediaPublisher.folderLabel(app)
        val lyricsSummary = playlistLyricsMessage(lyricsOutcomes)
        val subtitleSummary = playlistSubtitleMessage(subtitleOutcomes)
        val message = buildString {
            append("Downloaded $saved of $total $kind to $folder")
            if (companions > 0) append(" · +$companions companion file(s)")
            if (lyricsSummary != null) append(" · $lyricsSummary")
            if (subtitleSummary != null) append(" · $subtitleSummary")
            if (failed.isNotEmpty()) {
                append(". Skipped ")
                append(failed.take(3).joinToString(", "))
                if (failed.size > 3) append(" and ${failed.size - 3} more")
            }
        }
        _state.update {
            it.copy(
                downloading = false,
                progress = 100,
                indeterminate = false,
                status = message,
                savedName = if (saved > 0) "$saved $kind" else null,
                completedKeys = if (saved > 0) it.completedKeys + key else it.completedKeys,
                activeKey = null,
            )
        }
    }

    fun cancelDownload() {
        // Two engines can be running: the bundled yt-dlp process and the
        // parallel OkHttp downloader. Killing the process id stops yt-dlp;
        // cancelling the job makes [SegmentDownloader] cancel its live sockets.
        currentProcessId?.let { processId ->
            runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
        }
        downloadJob?.cancel()
        downloadJob = null
        _state.update {
            it.copy(
                downloading = false,
                progress = 0,
                indeterminate = false,
                status = "",
                savedName = null,
                error = "Download cancelled.",
                activeKey = null,
            )
        }
    }

    private fun cookiesPath(url: String? = null): String? =
        CookieStore.pathFor(app, url)

    private fun progressLine(progress: Float, eta: Long, line: String): String {
        val percent = progress.coerceIn(0f, 100f).toInt()
        val etaText = when {
            eta <= 0 -> ""
            eta >= 60 -> " · ${eta / 60}m ${eta % 60}s left"
            else -> " · ${eta}s left"
        }
        val detail = line.lineSequence().lastOrNull { it.isNotBlank() }?.take(160).orEmpty()
        return if (percent > 0) {
            "Downloading $percent%$etaText"
        } else {
            detail.ifBlank { "Contacting the source…" }
        }
    }

    private fun string(id: Int): String = getApplication<Application>().getString(id)
}
