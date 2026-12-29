package com.reelrelay.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.RequiresApi
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * Extra companion files requested with a download.
 *
 * Lyrics are only looked up when [saveLyrics] is true, so a normal download
 * never makes a lyrics request. A caption is only fetched when the user picked
 * one in the extras card.
 */
data class DownloadExtras(
    val saveLyrics: Boolean = false,
    val subtitle: MediaCaption? = null,
    val subtitleRequested: Boolean = false,
    val subtitleFormat: String = "srt",
    val subtitleHeaders: Map<String, String> = emptyMap(),
)

/** Message shown when Get lyrics is ticked but no lyrics exist for the audio. */
internal const val LYRICS_UNAVAILABLE_MESSAGE =
    "No lyrics were found, so the audio was not downloaded. " +
        "Untick Get lyrics to download it without a .lrc file."

/** Look up lyrics for one audio track, with no media download involved. */
internal fun resolveAudioLyrics(meta: AudioMeta): Lyrics.Result? = runCatching {
    Lyrics.resolve(
        title = meta.title,
        artist = meta.artist,
        album = meta.album,
        duration = meta.durationSeconds,
        description = meta.description,
        captions = meta.captions,
        httpHeaders = meta.httpHeaders,
        uploader = meta.uploader.ifBlank { meta.artist },
        composer = meta.composer,
        tags = linkedMapOf(
            "artist" to meta.artist,
            "album" to meta.album,
            "composer" to meta.composer,
            "genre" to meta.genre,
            "year" to meta.year,
            "track" to meta.track,
            "disc" to meta.disc,
            "copyright" to meta.copyright,
            "publisher" to meta.publisher,
            "isrc" to meta.isrc,
        ).filterValues { it.isNotBlank() },
    )
}.getOrNull()

/** How the optional lyrics lookup ended, for a clear message after a save. */
enum class LyricsOutcome {
    NOT_REQUESTED,
    SAVED_TIMED,
    SAVED_PLAIN,
    NONE,
    LOOKUP_FAILED,
    SAVE_FAILED,
    NO_KEY,
    KEY_REJECTED,
    RATE_LIMITED,
    NETWORK,
    TIMING_FAILED,
}

/** How the optional YouTube caption save ended, for a clear message. */
enum class SubtitleOutcome {
    NOT_REQUESTED,
    SAVED,
    NOT_FOUND,
    SAVE_FAILED,
}

/** Finished media plus any `.lrc`/subtitle files produced beside it. */
data class DownloadResult(
    val media: File,
    val sidecars: List<File> = emptyList(),
    val lyrics: LyricsOutcome = LyricsOutcome.NOT_REQUESTED,
    val subtitles: SubtitleOutcome = SubtitleOutcome.NOT_REQUESTED,
)

/**
 * Runs yt-dlp on the device and returns the produced file.
 *
 * The download is written to app-private cache first, then [MediaPublisher]
 * copies it into the public Downloads collection. A dedicated work directory
 * per job keeps concurrent or cancelled downloads from mixing files.
 */
class DownloadRepository(private val context: Context) {

    suspend fun download(
        url: String,
        title: String,
        choice: FormatChoice,
        processId: String,
        cookiesPath: String? = null,
        meta: AudioMeta? = null,
        settings: DownloadSettings = DownloadSettings(),
        fileName: String? = null,
        extras: DownloadExtras = DownloadExtras(),
        verifiedLyrics: Lyrics.Result? = null,
        onProgress: (Float, Long, String) -> Unit,
    ): DownloadResult = withContext(Dispatchers.IO) {
        val workDir = File(context.cacheDir, "reelrelay-$processId")
        if (!workDir.exists() && !workDir.mkdirs()) {
            throw IllegalStateException("Could not create a temporary download folder.")
        }
        // The confirmation dialog can rename the file; otherwise the media
        // title is used exactly as before.
        val baseName = sanitizeFileName(fileName?.takeIf { it.isNotBlank() } ?: title)
        // One monotonic reporter for both paths: the bar never walks backwards,
        // even when the accelerated attempt fails and yt-dlp takes over.
        val progress = ProgressSink(onProgress)
        // Resolve lyrics before tagging, so MP3/FLAC/M4A receive the text in the
        // same rewrite as the rest of the tags. "Get lyrics" verifies the text
        // before the download starts; this is the same check when the
        // repository is called directly. A missing lyrics block rejects the
        // audio download instead of silently dropping the requested `.lrc`.
        // The `.lrc` copy may be romanized for singing along; embedded tags
        // keep the original script.
        var sidecarLyrics = ""
        var lyricsResult: Lyrics.Result? = null
        var lyricsOutcome = LyricsOutcome.NOT_REQUESTED
        val effectiveMeta = if (meta != null && extras.saveLyrics) {
            progress.report(0f, 0L, "Looking up lyrics…")
            val result = verifiedLyrics ?: resolveAudioLyrics(meta)
            if (result == null || !result.available) {
                workDir.deleteRecursively()
                throw IllegalStateException(LYRICS_UNAVAILABLE_MESSAGE)
            }
            lyricsResult = result
            lyricsOutcome = LyricsOutcome.SAVED_PLAIN
            val sidecarSource = result.synced.ifBlank { result.plain }
            sidecarLyrics = romanizedSidecar(sidecarSource)
            meta.copy(
                lyrics = result.plain,
                syncedLyrics = result.synced,
            )
        } else {
            meta
        }
        try {
            val media = try {
                val accelerated = if (!settings.parallelDownloads) {
                    null
                } else {
                    try {
                        ParallelDownload.download(
                            context,
                            baseName,
                            choice,
                            workDir,
                            settings,
                            progress::report,
                        )
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (t: Throwable) {
                        Log.i(TAG, "Parallel download unavailable, falling back to yt-dlp", t)
                        null
                    }
                }
                if (accelerated != null && accelerated.isFile && accelerated.length() > 0L) {
                    // Tags and artwork are always added here, never by the path
                    // that produced the file: an accelerated download and a
                    // yt-dlp download of the same song must be byte-compatible
                    // in metadata.
                    if (effectiveMeta != null && isAudioFile(accelerated)) {
                        finalizeAudio(effectiveMeta, workDir, accelerated, progress)
                    } else {
                        accelerated
                    }
                } else {
                    accelerated?.delete()
                    workDir.listFiles()?.forEach { it.delete() }
                    progress.beginFallback()
                    runYtDlp(
                        url, choice, workDir, processId, cookiesPath,
                        effectiveMeta, baseName, progress,
                    )
                }
            } catch (t: Throwable) {
                workDir.deleteRecursively()
                throw t
            }
            // Save Lyrics is the only flow that calls Whisper. The description
            // (or LRCLIB) still supplies the text; a timed transcript replaces
            // the sidecar only when it succeeded, so the fallback never loses
            // lyrics.
            val timed = if (meta != null && extras.saveLyrics &&
                lyricsResult?.synced.isNullOrBlank()
            ) {
                timedSidecar(
                    media,
                    workDir,
                    progress,
                    plain = lyricsResult?.plain.orEmpty(),
                    durationSeconds = meta.durationSeconds,
                )
            } else {
                Lyrics.TimingOutcome(status = Lyrics.TimingStatus.NO_KEY)
            }
            if (timed.lrc.isNotBlank()) sidecarLyrics = romanizedSidecar(timed.lrc)
            lyricsOutcome = when {
                lyricsResult == null || !lyricsResult!!.available -> lyricsOutcome
                lyricsResult?.synced.orEmpty().isNotBlank() -> LyricsOutcome.SAVED_TIMED
                timed.status == Lyrics.TimingStatus.SAVED -> LyricsOutcome.SAVED_TIMED
                timed.status == Lyrics.TimingStatus.NO_KEY -> LyricsOutcome.NO_KEY
                timed.status == Lyrics.TimingStatus.KEY_REJECTED -> LyricsOutcome.KEY_REJECTED
                timed.status == Lyrics.TimingStatus.RATE_LIMITED -> LyricsOutcome.RATE_LIMITED
                timed.status == Lyrics.TimingStatus.NETWORK -> LyricsOutcome.NETWORK
                else -> LyricsOutcome.TIMING_FAILED
            }
            val (sidecars, subtitleOutcome) = writeSidecars(
                media, effectiveMeta, extras, progress, sidecarLyrics
            )
            if (extras.saveLyrics && sidecars.none { it.extension == "lrc" }) {
                if (lyricsOutcome == LyricsOutcome.SAVED_TIMED ||
                    lyricsOutcome == LyricsOutcome.SAVED_PLAIN ||
                    lyricsOutcome == LyricsOutcome.NO_KEY ||
                    lyricsOutcome == LyricsOutcome.KEY_REJECTED ||
                    lyricsOutcome == LyricsOutcome.RATE_LIMITED ||
                    lyricsOutcome == LyricsOutcome.NETWORK ||
                    lyricsOutcome == LyricsOutcome.TIMING_FAILED
                ) {
                    // A readable lyrics source existed but the sidecar did not
                    // land on disk. Say that instead of claiming success.
                    lyricsOutcome = LyricsOutcome.SAVE_FAILED
                }
            }
            progress.report(99f, 0L, "Finishing ${media.name}…")
            DownloadResult(media, sidecars, lyricsOutcome, subtitleOutcome)
        } catch (t: Throwable) {
            workDir.deleteRecursively()
            throw t
        }
    }

    /**
     * Spell non-Latin lyrics phonetically in the `.lrc` copy with Aksharamukha.
     * This is transliteration, not translation, and any failure keeps the
     * original text. No Groq key is needed.
     */
    private fun romanizedSidecar(text: String): String {
        if (text.isBlank()) return text
        val romanized = runCatching { Lyrics.romanize(text) }.getOrDefault(text)
        if (romanized == text) {
            Log.i(TAG, "Aksharamukha transliteration kept the original .lrc text")
        } else {
            Log.i(TAG, "Aksharamukha transliterated the .lrc text into Latin letters")
        }
        return romanized
    }

    /**
     * Add Whisper timings for a sidecar that has none.
     *
     * The sample is extracted from the just-downloaded file with the bundled
     * ffmpeg, then uploaded to Groq. Any failure returns ``""`` and the caller
     * keeps the description's text. This runs only for Save Lyrics.
     */
    private suspend fun timedSidecar(
        media: File,
        workDir: File,
        progress: ProgressSink,
        plain: String,
        durationSeconds: Int,
    ): Lyrics.TimingOutcome {
        val key = runCatching { SettingsStore.groqKey(context) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: return Lyrics.TimingOutcome(status = Lyrics.TimingStatus.NO_KEY)
        val sample = File(workDir, "lyrics-sample.mp3")
        return runCatching {
            progress.report(98f, 0L, "Adding lyric timings…")
            try {
                FfmpegRunner.extractAudioSample(context, media, sample)
                val outcome = Lyrics.transcribeForSidecar(
                    key,
                    sample,
                    preferredText = plain,
                    durationSeconds = durationSeconds,
                )
                if (outcome.lrc.isBlank()) {
                    Log.i(TAG, "Groq transcription produced no timed lyrics: ${outcome.status}")
                } else {
                    Log.i(TAG, "Groq added timings to the .lrc lyrics")
                }
                outcome
            } finally {
                sample.delete()
            }
        }.getOrElse {
            Lyrics.TimingOutcome(status = Lyrics.TimingStatus.FAILED)
        }
    }

    /**
     * Writes the optional `.lrc` and subtitle files next to [media].
     *
     * Nothing is invented: a sidecar appears only when the user asked for it
     * and a real lyrics/caption source produced text. Subtitles come from the
     * YouTube caption the user picked, never from an AI service.
     */
    private fun writeSidecars(
        media: File,
        meta: AudioMeta?,
        extras: DownloadExtras,
        progress: ProgressSink,
        sidecarLyrics: String = "",
    ): Pair<List<File>, SubtitleOutcome> {
        val files = ArrayList<File>()
        var subtitles = SubtitleOutcome.NOT_REQUESTED
        val workDir = media.parentFile ?: return files to subtitles
        val stem = media.nameWithoutExtension
        if (extras.saveLyrics && meta != null) {
            val lrc = sidecarLyrics.ifBlank {
                meta.syncedLyrics.ifBlank { meta.lyrics }
            }
            if (lrc.isNotBlank()) {
                progress.report(99f, 0L, "Saving lyrics…")
                val file = File(workDir, "$stem.lrc")
                runCatching { file.writeText(lrc, Charsets.UTF_8) }
                    .onSuccess { files += file }
            }
        }
        val caption = extras.subtitle
        if (caption == null && extras.subtitleRequested) {
            subtitles = SubtitleOutcome.NOT_FOUND
        }
        if (caption != null) {
            progress.report(99f, 0L, "Saving subtitles…")
            val format = if (extras.subtitleFormat == "vtt") "vtt" else "srt"
            val text = runCatching {
                SubtitleFetch.fetch(caption, extras.subtitleHeaders, format)
            }.getOrNull().orEmpty()
            if (text.isNotBlank()) {
                val file = File(workDir, "$stem.${caption.code}.$format")
                val written = runCatching { file.writeText(text, Charsets.UTF_8) }
                if (written.isSuccess) {
                    files += file
                    subtitles = SubtitleOutcome.SAVED
                } else {
                    subtitles = SubtitleOutcome.SAVE_FAILED
                }
            } else {
                subtitles = SubtitleOutcome.NOT_FOUND
            }
        }
        return files to subtitles
    }


    /**
     * Enumerates a playlist without downloading anything.
     *
     * `--flat-playlist --dump-json` emits one JSON object per entry and keeps
     * this to a single network round trip per page of entries. `null` means the
     * link is not a readable playlist.
     */
    suspend fun listPlaylist(
        url: String,
        cookiesPath: String?,
    ): PlaylistListing? = withContext(Dispatchers.IO) {
        val request = YoutubeDLRequest(url).apply {
            addOption("--flat-playlist")
            // One JSON object per entry. `--dump-json` also lets the library
            // tolerate a partially unavailable playlist, which `-J` cannot.
            addOption("--dump-json")
            addOption("--no-warnings")
            addOption("--ignore-errors")
            if (!cookiesPath.isNullOrBlank()) addOption("--cookies", cookiesPath)
        }
        // An empty id tells youtubedl-android to return output even when a few
        // entries failed; the listing is still useful.
        val response = YoutubeDL.getInstance().execute(request, "")
        parsePlaylist(response.out, url)
    }

    /**
     * Reads yt-dlp's raw JSON so carousels and thumbnail dimensions survive.
     *
     * `--ignore-no-formats-error` is what lets an Instagram photo post finish
     * extraction: without it yt-dlp treats "no video formats" as a failure even
     * though the image URLs are present.
     */
    suspend fun extractInfo(
        url: String,
        cookiesPath: String?,
        processId: String = "",
    ): MediaInfo = withContext(Dispatchers.IO) {
        // yt-dlp sees /post/<id> as a channel tab and fails. Resolve the post
        // ourselves: photos become an image catalogue, while an attached video
        // is passed back to yt-dlp as a normal watch URL.
        val post = YouTubePost.extract(url)
        if (post is YouTubePostResult.Images) return@withContext post.info
        val target = if (post is YouTubePostResult.Video) post.watchUrl else url

        var firstError: Throwable? = null
        var first: MediaInfo? = null
        try {
            first = extractInfoOnce(target, cookiesPath, processId)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (t: Throwable) {
            firstError = t
        }
        // With a signed-in cookie jar yt-dlp forces cookie-capable player
        // clients, which can return only storyboards when their JS challenge
        // is unavailable on the phone. Public videos still work with the
        // cookie-less visionOS client, so retry there before giving up.
        val needsPublicFallback = first == null || !first.hasDownloadableFormats()
        if (isYouTubeVideoUrl(target) && needsPublicFallback) {
            val fallback = try {
                extractInfoOnce(target, null, processId, youtubeClient = "visionos")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                null
            }
            if (fallback != null &&
                (fallback.hasDownloadableFormats() || firstError == null)
            ) {
                return@withContext fallback
            }
        }
        first?.let { return@withContext it }
        throw firstError ?: IllegalStateException("This link did not return any media information.")
    }

    private fun extractInfoOnce(
        target: String,
        cookiesPath: String?,
        processId: String,
        youtubeClient: String? = null,
    ): MediaInfo {
        val request = YoutubeDLRequest(target).apply {
            addOption("--dump-single-json")
            addOption("--no-warnings")
            addOption("--ignore-no-formats-error")
            if (!cookiesPath.isNullOrBlank()) addOption("--cookies", cookiesPath)
            if (!youtubeClient.isNullOrBlank()) {
                addOption("--extractor-args", "youtube:player_client=$youtubeClient")
            }
        }
        val response = YoutubeDL.getInstance().execute(request, processId)
        return parseMediaInfo(response.out)
            ?: throw IllegalStateException("This link did not return any media information.")
    }

    /** A YouTube watch/short/live link, excluding community posts of images. */
    private fun isYouTubeVideoUrl(raw: String): Boolean {
        val uri = runCatching { java.net.URI(raw.trim()) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.US) ?: return false
        val youtube = host == "youtu.be" || host == "youtube.com" ||
            host.endsWith(".youtube.com") || host == "youtube-nocookie.com" ||
            host.endsWith(".youtube-nocookie.com")
        if (!youtube) return false
        val path = uri.path.orEmpty().lowercase(Locale.US)
        return !path.startsWith("/post/")
    }

    /** Saves one photo and returns the private file to publish. */
    suspend fun downloadImage(
        image: ImageChoice,
        fileName: String,
        processId: String,
        shape: String = "auto",
        onProgress: (Float, Long, String) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val workDir = File(context.cacheDir, "reelrelay-$processId")
        if (!workDir.exists() && !workDir.mkdirs()) {
            throw IllegalStateException("Could not create a temporary download folder.")
        }
        try {
            val original = ImageDownloader.download(image, File(workDir, fileName)) { done, total ->
                val percent = if (total > 0L) {
                    (done * 100 / total).toInt().coerceIn(0, 99)
                } else {
                    0
                }
                onProgress(percent.toFloat(), 0L, "Downloading ${image.label}…")
            }
            if (!ImageCropper.isShape(shape)) return@withContext original

            // Auto keeps the original bytes. A concrete shape is centre-cropped
            // to JPEG, so the saved file gets a .jpg name.
            onProgress(99f, 0L, "Cropping ${image.label}…")
            val cropped = File(workDir, "cropped.jpg")
            val result = ImageCropper.crop(original, cropped, shape)
            if (result == null) {
                Log.w(TAG, "Photo crop failed; keeping the original image")
                return@withContext original
            }
            val finalFile = File(workDir, "${original.nameWithoutExtension}.jpg")
            original.delete()
            if (result == finalFile) {
                finalFile
            } else {
                if (finalFile.exists()) finalFile.delete()
                if (result.renameTo(finalFile)) finalFile else result
            }
        } catch (t: Throwable) {
            workDir.deleteRecursively()
            throw t
        }
    }

    /** Original single-connection path, kept as the universal fallback. */
    private suspend fun runYtDlp(
        url: String,
        choice: FormatChoice,
        workDir: File,
        processId: String,
        cookiesPath: String?,
        meta: AudioMeta?,
        baseName: String,
        progress: ProgressSink,
        youtubeClient: String? = null,
        allowFallback: Boolean = true,
    ): File {
        val request = YoutubeDLRequest(url)
        request.addOption("--no-playlist")
        request.addOption("--no-mtime")
        request.addOption("--newline")
        request.addOption("--no-part")
        // Use the name confirmed by the user instead of yt-dlp's own title.
        // A literal percent must be doubled so it is not read as a template.
        val template = "${baseName.replace("%", "%%")}.%(ext)s"
        request.addOption("-o", File(workDir, template).absolutePath)
        request.addOption("-f", choice.formatSelector)
        if (!cookiesPath.isNullOrBlank()) {
            request.addOption("--cookies", cookiesPath)
        }
        if (!youtubeClient.isNullOrBlank()) {
            request.addOption("--extractor-args", "youtube:player_client=$youtubeClient")
        }

        choice.mergeTo?.let { container ->
            request.addOption("--merge-output-format", container)
        }
        choice.extractAudioFormat?.let { format ->
            request.addOption("--extract-audio")
            request.addOption("--audio-format", format)
            when {
                choice.extractAudioBitrate > 0 ->
                    request.addOption("--audio-quality", "${choice.extractAudioBitrate}K")
                format == "flac" || format == "wav" -> Unit
                else -> request.addOption("--audio-quality", "0")
            }
        }

        val audioOnly = choice.extractAudioFormat != null ||
            (choice.video == null && choice.mergeTo == null && choice.height == 0)
        // The Kotlin writer below adds tags (and artwork) without re-encoding.
        // Letting yt-dlp run its own metadata pass as well meant a second
        // ffmpeg remux at the end of every download, which is slow and can
        // silently drop the picture on some device builds.
        val targetFormat = (choice.extractAudioFormat ?: choice.audio?.ext ?: "m4a")
            .lowercase(Locale.US)
        val localTagger = meta != null && AudioTagger.supports(targetFormat)
        if (meta != null && audioOnly) {
            if (!localTagger) request.addOption("--add-metadata")
            // Keep a copy of the thumbnail beside the audio: it is a reliable
            // cover source even when the phone cannot reach the image CDN.
            request.addOption("--write-thumbnail")
        }

        // yt-dlp sweeps 0→100 for every stream it fetches, which made the bar
        // fill once for video and again for audio. Map each stream into its own
        // slice of the overall bar instead.
        val stages = if (choice.mergeTo != null) 2 else 1
        var stage = 0
        var lastRaw = 0f
        val execute = runCatching {
            YoutubeDL.getInstance().execute(request, processId) { value, eta, line ->
                val raw = value.coerceIn(0f, 100f)
                if (raw + 20f < lastRaw) {
                    stage = (stage + 1).coerceAtMost(stages - 1)
                }
                lastRaw = raw
                val span = 92f / stages
                progress.report(stage * span + raw / 100f * span, eta, line ?: "")
            }
        }

        val produced = newestMediaFile(workDir)
        execute.exceptionOrNull()?.let { failure ->
            currentCoroutineContext().ensureActive()
            // Post-processing (metadata, cover art) can fail after a good file
            // was written; keep the audio instead of discarding the download.
            val recoverable = failure.message.orEmpty()
                .contains("postprocessing", ignoreCase = true)
            if (produced == null || !recoverable) {
                if (failure is CancellationException ||
                    failure is YoutubeDL.CanceledException
                ) {
                    throw failure
                }
                // A signed-in cookie jar can leave YouTube extraction with
                // only storyboard formats. Retry public videos cookie-less
                // with the visionOS client instead of failing the download.
                if (allowFallback && isYouTubeVideoUrl(url)) {
                    workDir.listFiles()?.forEach { it.deleteRecursively() }
                    progress.beginFallback()
                    return runYtDlp(
                        url, choice, workDir, processId, null, meta, baseName, progress,
                        youtubeClient = "visionos", allowFallback = false,
                    )
                }
                throw failure
            }
            Log.w(TAG, "yt-dlp post-processing failed; using the downloaded file", failure)
        }
        if (produced == null) {
            throw IllegalStateException("The download finished but no file was produced.")
        }
        val finished = if (meta != null && audioOnly) {
            finalizeAudio(meta, workDir, produced, progress)
        } else {
            produced
        }
        progress.report(99f, 0L, "Finishing ${finished.name}…")
        return finished
    }

    /**
     * Adds our tags and cover art to an audio file yt-dlp produced.
     *
     * MP3/FLAC/M4A are rewritten in place by [AudioTagger], which needs no
     * ffmpeg and never touches the audio frames. Only formats it cannot write
     * (WAV) go through an ffmpeg remux, and even then a failed remux keeps the
     * downloaded file.
     */
    private suspend fun finalizeAudio(
        meta: AudioMeta,
        workDir: File,
        produced: File,
        progress: ProgressSink,
    ): File {
        val format = produced.extension.lowercase(Locale.US)
        if (format !in TAGGED_CONTAINERS) return produced
        progress.report(98f, 0L, "Fetching cover art…")

        val cover = if (format in COVER_CONTAINERS) {
            CoverArt.fetchFor(context, meta, workDir, "tagged")
        } else {
            null
        }
        try {
            if (AudioTagger.supports(format)) {
                progress.report(99f, 0L, "Adding tags and cover art…")
                val written = AudioTagger.embed(produced, meta, cover)
                Log.i(
                    TAG,
                    "Tagged ${produced.name}: written=$written " +
                        "cover=${if (cover != null) "${cover.length()} bytes" else "none"}",
                )
                if (written) return produced
            }

            // WAV, or a file the writer could not parse: let ffmpeg rebuild the
            // tag block, and keep the downloaded original if even that fails.
            progress.report(99f, 0L, "Adding tags and cover art…")
            val tagged = File(workDir, "${produced.nameWithoutExtension}.tagged.${produced.extension}")
            return try {
                var embedded = runCatching {
                    FfmpegRunner.convertAudio(
                        context = context,
                        source = produced,
                        output = tagged,
                        format = format,
                        codec = null,
                        copyAudio = true,
                        tags = meta.tags(),
                        cover = cover,
                    )
                }.isSuccess
                if (!embedded && cover != null) {
                    currentCoroutineContext().ensureActive()
                    tagged.delete()
                    embedded = runCatching {
                        FfmpegRunner.convertAudio(
                            context = context,
                            source = produced,
                            output = tagged,
                            format = format,
                            codec = null,
                            copyAudio = true,
                            tags = meta.tags(),
                            cover = null,
                        )
                    }.isSuccess
                }
                if (embedded && tagged.isFile && tagged.length() > 0L) {
                    AudioTagger.embed(tagged, meta, cover)
                    val finalFile = File(workDir, produced.name)
                    produced.delete()
                    if (tagged.renameTo(finalFile)) finalFile else tagged
                } else {
                    tagged.delete()
                    produced
                }
            } catch (t: Throwable) {
                tagged.delete()
                throw t
            }
        } finally {
            cover?.delete()
        }
    }

    /** True for containers our tag writer (or the ffmpeg fallback) handles. */
    private fun isAudioFile(file: File): Boolean =
        file.extension.lowercase(Locale.US) in TAGGED_CONTAINERS

    /** Newest complete media file in a work directory. */
    private fun newestMediaFile(workDir: File): File? =
        workDir.listFiles()
            ?.filter { file ->
                file.isFile &&
                    file.length() > 0L &&
                    !file.name.endsWith(".part") &&
                    !file.name.endsWith(".ytdl") &&
                    file.extension.lowercase(Locale.US) in MEDIA_EXTENSIONS
            }
            ?.maxByOrNull { it.lastModified() }

    private companion object {
        const val TAG = "ReelRelayDownload"
        val MEDIA_EXTENSIONS = setOf(
            "mp4", "m4v", "webm", "mkv", "mov",
            "m4a", "mp3", "flac", "wav", "opus", "ogg",
        )
    }
}

/**
 * Turns many progress callbacks into one monotonic value.
 *
 * A failed parallel attempt is followed by a fresh yt-dlp run that starts at
 * 0%. [beginFallback] remembers where the bar stopped and maps the fallback's
 * 0–100% onto the remaining range, so the bar continues forwards instead of
 * restarting or freezing.
 */
internal class ProgressSink(
    private val emit: (Float, Long, String) -> Unit,
) {
    private var last = 0f
    private var fallback = false
    private var fallbackBase = 0f

    val progress: Float get() = last

    fun report(value: Float, eta: Long = 0L, line: String = "") {
        val raw = value.coerceIn(0f, 100f)
        val mapped = if (fallback) {
            fallbackBase + (99f - fallbackBase) * raw / 100f
        } else {
            raw
        }
        val shown = maxOf(last, mapped).coerceAtMost(99f)
        val advanced = shown > last
        last = shown
        if (advanced || line.isNotBlank()) emit(shown, eta, line)
    }

    fun beginFallback() {
        fallback = true
        fallbackBase = (last - 4f).coerceIn(0f, 90f)
    }
}

/** Copies a finished file into Downloads/ReelRelay so it survives app removal. */
object MediaPublisher {

    private const val TAG = "ReelRelayPublish"
    private const val COPY_BUFFER_BYTES = 1024 * 1024

    fun publish(context: Context, file: File): Uri? {
        val tree = SettingsStore.downloadsTree(context)
        if (tree != null) {
            val saved = runCatching { publishToTree(context, tree, file) }.getOrNull()
            if (saved != null) return saved
            Log.i(TAG, "The chosen folder is unavailable; using Downloads/ReelRelay")
        }
        val mime = mimeType(file)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            publishModern(context, file, mime)
        } else {
            publishLegacy(context, file, mime)
        }
    }

    /** Plain-language name of the folder downloads currently go to. */
    fun folderLabel(context: Context): String =
        SettingsStore.downloadsLabel(context) ?: "Downloads/ReelRelay"

    /**
     * Writes into a folder the user picked with the system picker. The
     * persistable permission survives restarts, so no storage permission is
     * needed on modern Android.
     */
    private fun publishToTree(context: Context, tree: Uri, file: File): Uri? {
        val resolver = context.contentResolver
        val docId = DocumentsContract.getTreeDocumentId(tree)
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
        val mime = mimeType(file)
        var uri = DocumentsContract.createDocument(resolver, parent, mime, file.name)
        if (uri == null) {
            val stem = file.name.substringBeforeLast('.', file.name)
            val suffix = file.name.substringAfterLast('.', "")
            for (index in 1..50) {
                val candidate =
                    if (suffix.isEmpty()) "$stem ($index)" else "$stem ($index).$suffix"
                uri = DocumentsContract.createDocument(resolver, parent, mime, candidate)
                if (uri != null) break
            }
        }
        if (uri == null) return null
        return try {
            val output = resolver.openOutputStream(uri)
                ?: throw IllegalStateException("Could not open the chosen folder.")
            output.use { stream ->
                file.inputStream().use { input -> input.copyTo(stream, COPY_BUFFER_BYTES) }
            }
            Log.i(TAG, "Saved ${file.name} in ${folderLabel(context)}")
            uri
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            throw t
        }
    }

    private fun mimeType(file: File): String = mediaMimeType(file.name)

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun publishModern(context: Context, file: File, mime: String): Uri? {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                "${Environment.DIRECTORY_DOWNLOADS}/ReelRelay",
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: return null
        return try {
            val output = resolver.openOutputStream(uri)
                ?: throw IllegalStateException("Could not open the Downloads collection.")
            output.use { stream ->
                // A 1 MiB buffer halves the syscalls of the default 8 KiB copy;
                // this is the only step between 99% and the green Downloaded row.
                file.inputStream().use { input -> input.copyTo(stream, COPY_BUFFER_BYTES) }
            }
            val done = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, done, null, null)
            Log.i(TAG, "Saved ${locationOf(context, uri)} (${file.length()} bytes)")
            uri
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            throw t
        }
    }

    /**
     * Human-readable path of a published file, as MediaStore actually stored
     * it. Some OEMs ignore `RELATIVE_PATH`, so the UI reports the real place
     * instead of assuming `Downloads/ReelRelay`.
     */
    fun locationOf(context: Context, uri: Uri): String? {
        if (uri.scheme != "content") return uri.path
        val projection = arrayOf(
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.DISPLAY_NAME,
        )
        val mediaPath = runCatching {
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val path = cursor.getString(0).orEmpty()
                val name = cursor.getString(1).orEmpty()
                when {
                    path.isBlank() && name.isBlank() -> null
                    path.isBlank() -> name
                    else -> path + name
                }
            }
        }.getOrNull()
        if (mediaPath != null) return mediaPath
        // A file created in a SAF folder is not indexed by MediaStore. Report
        // the chosen folder plus the document name instead.
        val chosenName = runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
        return chosenName?.let { "${folderLabel(context)}/$it" }
    }

    @Suppress("DEPRECATION")
    private fun publishLegacy(context: Context, file: File, mime: String): Uri? {
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val targetDir = File(downloads, "ReelRelay")
        if (!targetDir.exists() && !targetDir.mkdirs()) return null
        val target = uniqueTarget(targetDir, file.name)
        file.copyTo(target, overwrite = false)
        MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(mime), null)
        return Uri.fromFile(target)
    }

    private fun uniqueTarget(directory: File, name: String): File {
        var target = File(directory, name)
        if (!target.exists()) return target
        val stem = name.substringBeforeLast('.', name)
        val suffix = name.substringAfterLast('.', "")
        var index = 1
        while (target.exists()) {
            val candidate = if (suffix.isEmpty()) "$stem ($index)" else "$stem ($index).$suffix"
            target = File(directory, candidate)
            index++
        }
        return target
    }
}
