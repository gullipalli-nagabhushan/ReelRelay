package com.reelrelay.app

import android.app.Application
import android.net.Uri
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

data class MainUiState(
    val engineReady: Boolean = false,
    val engineError: String? = null,
    val loadingInfo: Boolean = false,
    val info: MediaSummary? = null,
    val choices: List<FormatChoice> = emptyList(),
    val selectedIndex: Int = 0,
    val playlist: PlaylistListing? = null,
    val downloading: Boolean = false,
    val progress: Int = 0,
    val indeterminate: Boolean = true,
    val status: String = "",
    val error: String? = null,
    val savedName: String? = null,
    val cookiesLoaded: Boolean = false,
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
    }

    fun extract(rawUrl: String) {
        val url = rawUrl.trim()
        if (url.isBlank()) {
            _state.update { it.copy(error = string(R.string.empty_url)) }
            return
        }
        viewModelScope.launch {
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
                )
            }
            try {
                app.awaitEngine().getOrThrow()
                val cookies = cookiesPath()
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

    private suspend fun loadVideo(url: String, cookies: String?) {
        val maxHeight = SettingsStore.load(app).maxHeight
        val info = withContext(Dispatchers.IO) {
            repository.extractInfo(url, cookies)
        }
        val summary = buildSummary(info, maxHeight)
        _state.update {
            it.copy(
                loadingInfo = false,
                info = summary,
                choices = summary.choices,
                playlist = null,
                selectedIndex = 0,
                error = if (summary.choices.isEmpty() && summary.images.isEmpty()) {
                    "No downloadable formats were found for this link."
                } else {
                    null
                },
            )
        }
    }

    private suspend fun loadPlaylist(url: String, cookies: String?) {
        val listing = withContext(Dispatchers.IO) {
            repository.listPlaylist(url, cookies)
        } ?: throw IllegalStateException(
            "This playlist could not be read. It may be private, empty or unavailable.",
        )

        // One short extract tells us which heights the playlist really offers.
        val maxHeight = SettingsStore.load(app).maxHeight
        val sample = withContext(Dispatchers.IO) {
            readPlaylistSample(listing, cookies, maxHeight)
        }
        val summary = buildPlaylistSummary(listing, sample, maxHeight)
        _state.update {
            it.copy(
                loadingInfo = false,
                info = summary,
                choices = summary.choices,
                playlist = listing,
                selectedIndex = 0,
                error = null,
            )
        }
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

    fun select(index: Int) {
        _state.update { it.copy(selectedIndex = index) }
    }

    fun importCookies(uri: Uri) {
        viewModelScope.launch {
            val count = withContext(Dispatchers.IO) {
                runCatching { CookieStore.import(app, uri) }.getOrNull()
            }
            if (count == null) {
                _state.update {
                    it.copy(
                        error = "That file is not a Netscape cookies.txt. Export cookies from a " +
                            "logged-in browser (for example with the \"Get cookies.txt\" extension).",
                    )
                }
            } else {
                _state.update {
                    it.copy(
                        cookiesLoaded = true,
                        error = null,
                        status = "Cookies imported — $count entries. Instagram and Facebook links " +
                            "can now use your session.",
                    )
                }
            }
        }
    }

    fun clearCookies() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { CookieStore.clear(app) }
            _state.update {
                it.copy(cookiesLoaded = false, status = "Cookies removed.", error = null)
            }
        }
    }

    fun dismissMessage() {
        _state.update { it.copy(error = null, status = "") }
    }

    /** Reflects a session captured by the in-app login screen. */
    fun refreshSession() {
        _state.update { it.copy(cookiesLoaded = CookieStore.hasCookies(app)) }
    }

    fun startDownload() {
        val snapshot = _state.value
        val info = snapshot.info ?: return
        val url = info.webpageUrl.ifBlank { return }
        val choice = snapshot.choices.getOrNull(snapshot.selectedIndex) ?: return
        if (snapshot.downloading) return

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
                )
            }
            try {
                val playlist = snapshot.playlist
                if (playlist != null) {
                    downloadPlaylist(playlist, choice, processId, settings)
                } else {
                    downloadSingle(url, info.title, choice, processId, info.audioMeta(), settings)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                val message = if (t is YoutubeDL.CanceledException) {
                    "Download cancelled."
                } else {
                    friendlyError(t.message, CookieStore.hasCookies(app))
                        ?: "The download failed."
                }
                _state.update {
                    it.copy(downloading = false, indeterminate = false, status = "", error = message)
                }
            } finally {
                currentProcessId = null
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
    fun downloadImage(image: ImageChoice) {
        val snapshot = _state.value
        val info = snapshot.info ?: return
        if (snapshot.downloading) return

        val processId = "reelrelay-image-${System.currentTimeMillis()}"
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
                )
            }
            var produced: File? = null
            try {
                val base = sanitizeFileName(info.title)
                val fileName = if (info.images.size > 1) {
                    "$base ${image.index + 1}.${image.ext}"
                } else {
                    "$base.${image.ext}"
                }
                var lastPercent = -1
                var lastStatusAt = 0L
                val file = withContext(Dispatchers.IO) {
                    repository.downloadImage(image, fileName, processId) { p, _, line ->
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
                _state.update {
                    it.copy(
                        progress = 99,
                        indeterminate = false,
                        status = "Saving to Downloads/ReelRelay…",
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
                            "Saved · ${location ?: "Downloads/ReelRelay"}"
                        } else {
                            "The image could not be saved."
                        },
                        savedName = if (uri != null) file.name else null,
                    )
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                _state.update {
                    it.copy(
                        downloading = false,
                        indeterminate = false,
                        status = "",
                        error = friendlyError(t.message, CookieStore.hasCookies(app))
                            ?: "The image download failed.",
                    )
                }
            } finally {
                produced?.parentFile?.deleteRecursively()
                currentProcessId = null
            }
        }
    }

    private suspend fun downloadSingle(
        url: String,
        title: String,
        choice: FormatChoice,
        processId: String,
        meta: AudioMeta?,
        settings: DownloadSettings,
    ) {
        var produced: File? = null
        var lastPercent = -1
        var lastStatusAt = 0L
        try {
            val cookies = cookiesPath()
            val file = withContext(Dispatchers.IO) {
                repository.download(url, title, choice, processId, cookies, meta, settings) { progress, eta, line ->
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
            produced = file
            _state.update {
                it.copy(
                    progress = 99,
                    indeterminate = false,
                    status = "Saving to Downloads/ReelRelay…",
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
                        "Saved · ${location ?: "Downloads/ReelRelay"}"
                    } else {
                        "The file could not be saved."
                    },
                    savedName = if (uri != null) file.name else null,
                )
            }
        } finally {
            produced?.parentFile?.deleteRecursively()
        }
    }

    /**
     * Downloads each playlist entry in order with the same quality rule, so a
     * phone never runs several ffmpeg muxes at once. A failing entry is
     * reported and skipped instead of aborting the whole playlist.
     */
    private suspend fun downloadPlaylist(
        listing: PlaylistListing,
        choice: FormatChoice,
        processId: String,
        settings: DownloadSettings,
    ) {
        val total = listing.entries.size
        val cookies = cookiesPath()
        var saved = 0
        var overall = 0
        val failed = mutableListOf<String>()

        for ((index, entry) in listing.entries.withIndex()) {
            currentCoroutineContext().ensureActive()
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
                val meta = AudioMeta(
                    title = entry.title,
                    artist = listing.uploader,
                    sourceUrl = entry.url,
                    coverCandidates = entry.coverCandidates,
                )
                val file = withContext(Dispatchers.IO) {
                    repository.download(
                        entry.url,
                        entry.title,
                        choice,
                        "$processId-$index",
                        cookies,
                        meta,
                        settings,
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
                produced = file
                _state.update {
                    it.copy(
                        progress = overall,
                        indeterminate = false,
                        status = "Saving $position/$total to Downloads/ReelRelay…",
                    )
                }
                val uri = withContext(Dispatchers.IO) { MediaPublisher.publish(app, file) }
                if (uri != null) saved++ else failed += entry.title
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                if (t is YoutubeDL.CanceledException) throw CancellationException("Download cancelled.")
                failed += entry.title
            } finally {
                produced?.parentFile?.deleteRecursively()
            }
        }

        val audioOnly = choice.extractAudioFormat != null ||
            (choice.video == null && choice.mergeTo == null && choice.height == 0)
        val kind = if (audioOnly) "audio files" else "files"
        val message = buildString {
            append("Saved $saved of $total $kind to Downloads/ReelRelay")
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
            )
        }
    }

    fun cancelDownload() {
        currentProcessId?.let { YoutubeDL.getInstance().destroyProcessById(it) }
        downloadJob?.cancel()
        _state.update {
            it.copy(
                downloading = false,
                indeterminate = false,
                status = "",
                error = "Download cancelled.",
            )
        }
    }

    private fun cookiesPath(): String? =
        if (CookieStore.hasCookies(app)) CookieStore.file(app).absolutePath else null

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
