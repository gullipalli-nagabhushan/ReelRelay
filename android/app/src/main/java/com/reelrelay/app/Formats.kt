package com.reelrelay.app

import java.util.Locale
import kotlin.math.abs
import kotlin.math.min

/** A direct media URL that can be fetched with parallel range requests. */
data class DownloadSource(
    val url: String,
    val headers: Map<String, String>,
    val formatId: String,
    val ext: String,
    val size: Long,
    val codec: String?,
)

/**
 * One row in the format picker.
 *
 * [label] is the bold first line ("1080p · H.264 · MP4") and [detail] is the
 * quieter second line ("Full HD · 60 fps · ~45 MB"). [mergeTo] is the container
 * ffmpeg should produce when a separate video and audio stream are muxed.
 */
data class FormatChoice(
    val label: String,
    val detail: String = "",
    val formatSelector: String,
    val mergeTo: String? = null,
    val extractAudioFormat: String? = null,
    val extractAudioBitrate: Int = 0,
    val video: DownloadSource? = null,
    val audio: DownloadSource? = null,
    val recommended: Boolean = false,
    /** Display height for video rows, `0` for audio. */
    val height: Int = 0,
    /** Source duration in seconds, used to report ffmpeg merge progress. */
    val durationSeconds: Int = 0,
    /** "video" or "audio"; companion files follow this, not the row text. */
    val kind: String = "video",
) {
    fun selectionLabel(): String = if (recommended) "★ $label" else label

    /** Stable identity for the "Downloaded" badge on a row. */
    fun downloadKey(): String = "$label|$formatSelector|${extractAudioFormat.orEmpty()}|$height"

    /**
     * `AutoCompleteTextView` writes `toString()` back into the field after a
     * tap, so it must be the readable title rather than the data-class dump.
     */
    override fun toString(): String = selectionLabel()
}

/** Everything the preview card needs, already flattened for the UI. */
data class MediaSummary(
    val title: String,
    val uploader: String,
    val durationLabel: String,
    val thumbnail: String?,
    val webpageUrl: String,
    val preview: PreviewSource?,
    val choices: List<FormatChoice>,
    /** Cover-art candidates, best (JPEG) first, used when tagging audio. */
    val coverCandidates: List<String> = emptyList(),
    /** Photos from a carousel, or the one cover image of a video link. */
    val images: List<ImageChoice> = emptyList(),
    /** True when the link is a photo post rather than a video. */
    val isImagePost: Boolean = false,
    /** Music/source tags, used for embedded metadata and lyrics lookup. */
    val tags: MediaTags = MediaTags(),
    val durationSeconds: Int = 0,
    val description: String = "",
    /** Manual caption tracks first, then automatic ones, one per language. */
    val captions: List<MediaCaption> = emptyList(),
    /** Page request headers, used when downloading a caption sidecar. */
    val httpHeaders: Map<String, String> = emptyMap(),
) {
    val coverUrl: String? get() = coverCandidates.firstOrNull()

    val imageCount: Int get() = images.size

    /** Tags the downloader writes into an audio file for this media. */
    fun audioMeta(coverShape: String = "auto"): AudioMeta = AudioMeta(
        title = title,
        artist = tags.artist.ifBlank { uploader },
        uploader = uploader,
        sourceUrl = webpageUrl,
        coverCandidates = coverCandidates,
        coverShape = coverShape,
        album = tags.album,
        composer = tags.composer,
        genre = tags.genre,
        year = tags.year,
        track = tags.track,
        disc = tags.disc,
        copyright = tags.copyright,
        publisher = tags.publisher,
        isrc = tags.isrc,
        description = description,
        durationSeconds = durationSeconds,
        captions = captions,
        httpHeaders = httpHeaders,
    )

    /** The first caption track for a language, preferring manual subtitles. */
    fun caption(code: String): MediaCaption? {
        if (captions.isEmpty()) return null
        val wanted = baseCaptionCode(code)
        return captions.firstOrNull { it.code == wanted && !it.automatic }
            ?: captions.firstOrNull { it.code == wanted }
            ?: captions.firstOrNull()
    }
}

/**
 * One downloadable photo: a carousel slide, a single photo post, or the cover
 * image of a video link. Mirrors the desktop Images tab, including the original
 * resolution and media type so the file is saved untouched.
 */
data class ImageChoice(
    val index: Int,
    val label: String,
    val quality: String,
    val detail: String,
    val url: String,
    val headers: Map<String, String>,
    val ext: String,
    val mime: String,
    val width: Int = 0,
    val height: Int = 0,
    val sizeLabel: String = "Original size",
    val cover: Boolean = false,
) {
    /** Stable identity for the "Downloaded" badge on an image row. */
    fun downloadKey(): String = "image|$index|$url"

    override fun toString(): String = label
}

/**
 * Resolution and format the Images tab will save for [shape].
 *
 * Auto keeps the uploaded photo untouched; landscape/portrait/square
 * centre-crop exactly like [ImageCropper] and become JPEG.
 */
/**
 * Pixel size the Images tab will save for [shape]. Auto reports the source
 * size; the concrete shapes use the same centre crop as [ImageCropper].
 */
internal fun ImageChoice.outputSize(shape: String): Pair<Int, Int> {
    if (width <= 0 || height <= 0) return 0 to 0
    val normalized = shape.lowercase(Locale.US)
    val concrete = normalized == "landscape" ||
        normalized == "portrait" ||
        normalized == "square"
    if (!concrete) return width to height
    val crop = centreCrop(width, height, normalized)
    return crop.width to crop.height
}

/**
 * Resolution and format the Images tab will save for [shape].
 *
 * Auto keeps the uploaded photo untouched; landscape/portrait/square
 * centre-crop exactly like [ImageCropper] and become JPEG.
 */
internal fun ImageChoice.outputLabel(shape: String): String {
    val normalized = shape.lowercase(Locale.US)
    val concrete = normalized == "landscape" ||
        normalized == "portrait" ||
        normalized == "square"
    val ext = if (concrete) "jpg" else this.ext
    val (outWidth, outHeight) = outputSize(shape)
    val dimensions = if (outWidth > 0 && outHeight > 0) {
        "${outWidth}×${outHeight}"
    } else {
        ""
    }
    val suffix = if (concrete) "· cropped" else "· original"
    return listOf(dimensions, ext.uppercase(Locale.US), suffix)
        .filter { it.isNotBlank() }
        .joinToString(" ")
}

/** Row subtitle: quality plus the exact file the current shape produces. */
internal fun ImageChoice.detailFor(shape: String): String =
    listOf(quality, outputLabel(shape))
        .filter { it.isNotBlank() }
        .joinToString(" · ")

/**
 * Width of one carousel slide, taken from the phone's screen width.
 *
 * Slides are sized from the display instead of a fixed 92dp thumbnail, so a
 * portrait Reel photo stays tall and a landscape frame stays wide. The three
 * settings map to a compact, comfortable or near-full-width card.
 */
internal fun carouselSlideWidthPx(screenWidthPx: Int, width: String): Int {
    val fraction = when (width) {
        "compact" -> 0.52
        "wide" -> 0.86
        else -> 0.70
    }
    val screen = screenWidthPx.coerceAtLeast(1)
    return (screen * fraction).toInt().coerceIn(1, screen)
}

/**
 * Height-to-width ratio a slide or row thumbnail should draw for [shape].
 *
 * A real photo keeps its own ratio (within a sane range for list layout) and a
 * cropped shape uses the crop's ratio, so the preview matches the saved file.
 */
internal fun ImageChoice.previewAspect(shape: String): Double {
    val (outWidth, outHeight) = outputSize(shape)
    if (outWidth <= 0 || outHeight <= 0) return 0.75
    return (outHeight.toDouble() / outWidth).coerceIn(0.4, 2.4)
}

/** Pixel height for a preview [widthPx] wide at [aspect] (height ÷ width). */
internal fun previewHeightPx(widthPx: Int, aspect: Double): Int =
    (widthPx.coerceAtLeast(1) * aspect).toInt().coerceAtLeast(1)

/** Music/source tags parsed from a yt-dlp payload. */
data class MediaTags(
    val artist: String = "",
    val album: String = "",
    val composer: String = "",
    val genre: String = "",
    val year: String = "",
    val track: String = "",
    val disc: String = "",
    val copyright: String = "",
    val publisher: String = "",
    val isrc: String = "",
)

/**
 * Everything written into an audio file, mirroring the desktop app: the video
 * title, the channel as artist/album artist and the source page as comment.
 * Lyrics are filled in at download time by [Lyrics] only when the user asked
 * for them, so they are never guessed.
 */
data class AudioMeta(
    val title: String,
    val artist: String,
    val sourceUrl: String,
    /** Channel name, kept separately from the possibly-edited artist tag. */
    val uploader: String = "",
    val coverCandidates: List<String> = emptyList(),
    /** "auto", "landscape", "portrait" or "square". */
    val coverShape: String = "auto",
    val album: String = "",
    val composer: String = "",
    val genre: String = "",
    val year: String = "",
    val track: String = "",
    val disc: String = "",
    val copyright: String = "",
    val publisher: String = "",
    val isrc: String = "",
    /** Plain lyrics, when the user asked for them. */
    val lyrics: String = "",
    /** Timed LRC text, when the source provides timestamps. */
    val syncedLyrics: String = "",
    /** Source description, used for the conservative lyrics-block parse. */
    val description: String = "",
    val durationSeconds: Int = 0,
    /** Caption tracks exposed by the source, tried as a lyrics source. */
    val captions: List<MediaCaption> = emptyList(),
    /** Page request headers used when fetching a caption track. */
    val httpHeaders: Map<String, String> = emptyMap(),
) {
    val coverUrl: String? get() = coverCandidates.firstOrNull()

    /** Filled-in, sanitised metadata; blank values are omitted. */
    fun tags(): Map<String, String> {
        val albumArtist = cleanTag(artist)
        return linkedMapOf(
            "title" to cleanTag(title),
            "artist" to albumArtist,
            "album_artist" to albumArtist,
            "album" to cleanTag(album),
            "composer" to cleanTag(composer),
            "genre" to cleanTag(genre),
            "date" to cleanTag(year, 10),
            "track" to cleanTag(track, 12),
            "disc" to cleanTag(disc, 12),
            "copyright" to cleanTag(copyright, 300),
            "publisher" to cleanTag(publisher, 300),
            "isrc" to cleanTag(isrc, 24),
            "lyrics" to lyrics.take(15_000),
            "comment" to cleanTag("Source: $sourceUrl", 300),
            "encoder" to "ReelRelay",
        ).filterValues { it.isNotBlank() }
    }
}

internal val AUDIO_TAG_FIELDS = listOf(
    "title", "artist", "album", "composer", "genre", "year",
    "track", "disc", "copyright", "publisher", "isrc",
)

/** Current value of one editable audio tag field. */
internal fun AudioMeta.tagValue(field: String): String = when (field) {
    "title" -> title
    "artist" -> artist
    "album" -> album
    "composer" -> composer
    "genre" -> genre
    "year" -> year
    "track" -> track
    "disc" -> disc
    "copyright" -> copyright
    "publisher" -> publisher
    "isrc" -> isrc
    else -> ""
}

/** Apply non-blank AI tag suggestions, keeping existing values when absent. */
internal fun AudioMeta.withTagValues(tags: Map<String, String>): AudioMeta = copy(
    title = tags["title"]?.takeIf { it.isNotBlank() } ?: title,
    artist = tags["artist"]?.takeIf { it.isNotBlank() } ?: artist,
    album = tags["album"]?.takeIf { it.isNotBlank() } ?: album,
    composer = tags["composer"]?.takeIf { it.isNotBlank() } ?: composer,
    genre = tags["genre"]?.takeIf { it.isNotBlank() } ?: genre,
    year = tags["year"]?.takeIf { it.isNotBlank() } ?: year,
    track = tags["track"]?.takeIf { it.isNotBlank() } ?: track,
    disc = tags["disc"]?.takeIf { it.isNotBlank() } ?: disc,
    copyright = tags["copyright"]?.takeIf { it.isNotBlank() } ?: copyright,
    publisher = tags["publisher"]?.takeIf { it.isNotBlank() } ?: publisher,
    isrc = tags["isrc"]?.takeIf { it.isNotBlank() } ?: isrc,
)

/** Tag names whose suggested value actually differs from the current metadata. */
internal fun AudioMeta.filledTagFields(tags: Map<String, String>): List<String> =
    AUDIO_TAG_FIELDS.filter { field ->
        val value = tags[field]?.trim().orEmpty()
        value.isNotEmpty() && value != tagValue(field)
    }

internal fun cleanTag(value: String, limit: Int = 240): String =
    value.replace(Regex("\\s+"), " ").trim().take(limit)

/** A progressive stream the phone can play directly with ExoPlayer. */
data class PreviewSource(
    val url: String,
    val headers: Map<String, String>,
    val label: String,
)

private val PLAYABLE_EXTENSIONS = setOf("mp4", "m4v", "webm", "mov")
internal val DEFAULT_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

private val PLATFORM_ORIGINS = mapOf(
    "youtube" to "https://www.youtube.com/",
    "instagram" to "https://www.instagram.com/",
    "facebook" to "https://www.facebook.com/",
)

private data class Family(val label: String, val container: String)

private val FAMILIES = linkedMapOf(
    "h264" to Family("H.264", "mp4"),
    "h265" to Family("H.265", "mp4"),
    "av1" to Family("AV1", "mp4"),
    "vp9" to Family("VP9", "webm"),
)

private fun isMissing(codec: String?): Boolean = codec.isNullOrBlank() || codec == "none"

private fun displayHeight(format: MediaFormat): Int {
    val width = format.width
    val height = format.height
    return if (width > 0 && height > 0) min(width, height) else height
}

private val STANDARD_HEIGHTS = intArrayOf(144, 240, 360, 480, 720, 1080, 1440, 2160, 4320)

/**
 * Snap an unusual source height to the quality tier viewers expect.
 *
 * Some uploads are encoded at, for example, 3600x2026. YouTube then serves a
 * "4K" rendition that really is 2026 pixels high. The raw height still selects
 * the stream, but labels should read 2160p instead of inventing 2026p. Only
 * values within 8% of a standard tier are snapped, so cinematic crops keep
 * their real short side.
 */
internal fun standardHeight(height: Int): Int {
    if (height <= 0) return height
    val nearest = STANDARD_HEIGHTS.minByOrNull { abs(it - height) } ?: return height
    val tolerance = maxOf(8, height * 8 / 100)
    return if (abs(nearest - height) <= tolerance) nearest else height
}

private fun isVertical(format: MediaFormat): Boolean =
    format.width > 0 && format.height > 0 && format.height > format.width

private fun bitrate(format: MediaFormat): Long =
    when {
        format.tbr > 0 -> format.tbr.toLong()
        format.abr > 0 -> format.abr.toLong()
        format.asr > 0 -> format.asr.toLong()
        else -> 0L
    }

private fun estimatedBytes(format: MediaFormat, durationSeconds: Int): Long {
    if (format.fileSize > 0) return format.fileSize
    if (format.fileSizeApproximate > 0) return format.fileSizeApproximate
    val rate = bitrate(format)
    return if (rate > 0 && durationSeconds > 0) rate * 1000 / 8 * durationSeconds else 0L
}

private fun humanSize(bytes: Long): String {
    if (bytes <= 0) return ""
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    return if (unit == 0) {
        "${value.toInt()} ${units[unit]}"
    } else {
        String.format(Locale.US, "%.1f %s", value, units[unit])
    }
}

private fun durationLabel(seconds: Int): String {
    if (seconds <= 0) return ""
    val hours = seconds / 3600
    val minutes = (seconds % 3600) / 60
    val rest = seconds % 60
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, rest)
    } else {
        String.format(Locale.US, "%d:%02d", minutes, rest)
    }
}

internal fun qualityName(height: Int): String = when (standardHeight(height)) {
    4320 -> "8K"
    2160 -> "4K"
    1440 -> "2K"
    1080 -> "Full HD"
    720 -> "HD"
    480 -> "SD"
    360 -> "SD"
    240 -> "Low"
    144 -> "Low"
    else -> "${standardHeight(height)}p"
}

private fun codecFamily(codec: String?): String {
    val value = codec?.lowercase(Locale.US).orEmpty()
    return when {
        value.startsWith("avc") || value.startsWith("h264") -> "h264"
        value.startsWith("hev") || value.startsWith("hvc") || value.startsWith("h265") -> "h265"
        value.startsWith("av01") || value.startsWith("av1") -> "av1"
        value.startsWith("vp9") || value.startsWith("vp09") || value.startsWith("vp8") -> "vp9"
        else -> "other"
    }
}

private fun isAudioOnly(format: MediaFormat): Boolean =
    isMissing(format.vcodec) && !isMissing(format.acodec) &&
        bitrate(format) > 0 && !format.url.isNullOrBlank()

private fun isProgressive(format: MediaFormat): Boolean =
    !isMissing(format.vcodec) && !isMissing(format.acodec) && displayHeight(format) > 0

private fun isUsable(format: MediaFormat): Boolean {
    val note = format.formatNote?.lowercase(Locale.US).orEmpty()
    if (note.contains("storyboard") || note.contains("drm")) return false
    return !format.url.isNullOrBlank() || !format.manifestUrl.isNullOrBlank()
}

/**
 * True when the payload exposes at least one real audio or video stream.
 *
 * YouTube storyboards and DRM-only entries are not downloadable media, so an
 * extraction that returns only those needs another player client.
 */
internal fun MediaInfo.hasDownloadableFormats(): Boolean =
    allEntries.any { entry ->
        entry.formats.any { format ->
            isUsable(format) && (!isMissing(format.vcodec) || !isMissing(format.acodec))
        }
    }

private fun isHdr(format: MediaFormat): Boolean {
    val text = listOfNotNull(format.formatNote, format.format)
        .joinToString(" ")
        .lowercase(Locale.US)
    return text.contains("hdr") || text.contains("hlg") || text.contains("pq")
}

private fun fpsOf(format: MediaFormat): Int = format.fps

private fun audioCodecName(format: MediaFormat): String {
    val codec = format.acodec?.lowercase(Locale.US).orEmpty()
    return when {
        codec.startsWith("mp4a") || codec.startsWith("aac") -> "AAC"
        codec.startsWith("opus") -> "Opus"
        codec.startsWith("vorbis") -> "Vorbis"
        codec.startsWith("mp3") -> "MP3"
        codec.startsWith("flac") -> "FLAC"
        else -> "audio"
    }
}

private class CandidateRank(val direct: Int, val container: Int, val bitrate: Long) :
    Comparable<CandidateRank> {
    override fun compareTo(other: CandidateRank): Int =
        compareValuesBy(this, other, { it.direct }, { it.container }, { it.bitrate })
}

private fun candidateRank(format: MediaFormat, family: String): CandidateRank {
    val direct = if (isDirect(format)) 0 else 1
    val ext = format.ext.orEmpty()
    val wanted = FAMILIES[family]?.container
    val container = if (wanted != null && ext == wanted) 0 else 1
    return CandidateRank(direct, container, -bitrate(format))
}

private fun isDirect(format: MediaFormat): Boolean =
    !format.url.isNullOrBlank() && !isManifestUrl(format.url.orEmpty()) &&
        format.manifestUrl.isNullOrBlank()

private fun bestAudioOnly(formats: List<MediaFormat>): MediaFormat? =
    formats.filter(::isAudioOnly).maxByOrNull { bitrate(it) }

private fun bestAudioFor(formats: List<MediaFormat>, container: String): MediaFormat? {
    val candidates = formats.filter(::isAudioOnly)
    if (candidates.isEmpty()) return null
    val preferredExt = if (container == "mp4") "m4a" else "webm"
    val preferred = candidates.filter { it.ext == preferredExt }
    return (preferred.ifEmpty { candidates }).maxByOrNull { bitrate(it) }
}

private fun bestProgressive(format: List<MediaFormat>): MediaFormat? =
    format.filter(::isProgressive).maxByOrNull { displayHeight(it) * 1_000_000L + bitrate(it) }

private fun bestProgressiveWatchable(formats: List<MediaFormat>): MediaFormat? {
    val candidates = formats.filter {
        isProgressive(it) && !it.url.isNullOrBlank() &&
            (it.ext ?: "mp4") in PLAYABLE_EXTENSIONS
    }
    if (candidates.isEmpty()) return null
    val sorted = candidates.sortedWith(
        compareBy<MediaFormat> { displayHeight(it) }.thenByDescending { it.ext == "mp4" }
    )
    return sorted.firstOrNull { displayHeight(it) >= 360 } ?: sorted.last()
}

/** Platform-specific headers, mirroring what the desktop app sends. */
internal fun streamHeaders(format: MediaFormat, info: MediaInfo): Map<String, String> {
    val source = LinkedHashMap<String, String>()
    info.httpHeaders.forEach { (key, value) -> source[key.lowercase(Locale.US)] = value }
    format.httpHeaders.forEach { (key, value) -> source[key.lowercase(Locale.US)] = value }
    return platformHeaders(source, platformOf(info))
}

/** Headers for an image fetched straight from the CDN. */
internal fun imageHeaders(entry: MediaInfo, info: MediaInfo): Map<String, String> {
    val source = LinkedHashMap<String, String>()
    info.httpHeaders.forEach { (key, value) -> source[key.lowercase(Locale.US)] = value }
    entry.httpHeaders.forEach { (key, value) -> source[key.lowercase(Locale.US)] = value }
    return platformHeaders(source, platformOf(entry) ?: platformOf(info))
}

private fun platformHeaders(
    source: Map<String, String>,
    platform: String?,
): Map<String, String> {
    val origin = PLATFORM_ORIGINS[platform]
    val merged = LinkedHashMap<String, String>()
    merged["User-Agent"] = source["user-agent"] ?: DEFAULT_USER_AGENT
    if (origin != null) {
        merged["Referer"] = source["referer"] ?: origin
        merged["Origin"] = origin.trimEnd('/')
    }
    merged["Accept-Language"] = source["accept-language"] ?: "en-US,en;q=0.9"
    source["cookie"]?.let { merged["Cookie"] = it }
    source.forEach { (key, value) ->
        if (merged.keys.none { it.equals(key, ignoreCase = true) }) {
            merged[key] = value
        }
    }
    return merged
}

private fun platformOf(info: MediaInfo): String? {
    val extractor = info.extractorKey ?: info.extractor
    val haystack = listOfNotNull(extractor, info.webpageUrl).joinToString(" ").lowercase(Locale.US)
    return when {
        haystack.contains("instagram") -> "instagram"
        haystack.contains("facebook") || haystack.contains("fb.watch") -> "facebook"
        haystack.contains("youtube") || haystack.contains("youtu.be") -> "youtube"
        else -> null
    }
}

/**
 * Cover-art URLs, highest quality first.
 *
 * YouTube thumbnails are well known, so the large JPEGs are tried before the
 * extractor's own list, which often points at `.webp`. [CoverArt] falls back to
 * the remaining candidates when one 404s.
 */
internal fun coverCandidates(info: MediaInfo): List<String> {
    val urls = LinkedHashSet<String>()
    val id = info.id.orEmpty()
    if (platformOf(info) == "youtube" && id.isNotBlank()) {
        urls += "https://i.ytimg.com/vi/$id/maxresdefault.jpg"
        urls += "https://i.ytimg.com/vi/$id/sddefault.jpg"
        urls += "https://i.ytimg.com/vi/$id/hqdefault.jpg"
    }
    info.thumbnails.forEach { thumbnail ->
        thumbnail.url.takeIf { it.isNotBlank() }?.let(urls::add)
    }
    info.thumbnail?.takeIf { it.isNotBlank() }?.let(urls::add)
    return urls.toList()
}

/**
 * A direct source for the parallel downloader, or `null` when yt-dlp must
 * handle the stream (manifests, missing URLs, unknown sizes).
 */
private fun downloadSource(
    format: MediaFormat,
    info: MediaInfo,
    duration: Int,
): DownloadSource? {
    val url = format.url
    if (url.isNullOrBlank() || isManifestUrl(url) || !format.manifestUrl.isNullOrBlank()) {
        return null
    }
    val codec = format.acodec?.takeIf { !isMissing(it) }
        ?: format.vcodec?.takeIf { !isMissing(it) }
    return DownloadSource(
        url = url,
        headers = streamHeaders(format, info),
        formatId = format.formatId.orEmpty(),
        ext = format.ext ?: "mp4",
        size = estimatedBytes(format, duration),
        codec = codec,
    )
}

private fun isManifestUrl(url: String): Boolean {
    val path = url.substringBefore('?').lowercase(Locale.US)
    return path.endsWith(".m3u8") || path.endsWith(".mpd") || path.endsWith(".ism")
}

private fun detailLine(vararg parts: String?): String =
    parts.filter { !it.isNullOrBlank() }.joinToString(" · ")

private fun sizeLabel(bytes: Long): String? =
    humanSize(bytes).takeIf { it.isNotEmpty() }?.let { "~$it" }

/** Turn a raw yt-dlp payload into the small model the UI renders. */
fun buildSummary(info: MediaInfo, maxHeight: Int = 4320): MediaSummary {
    val effective = primaryInfo(info)
    val formats = effective.formats
    val duration = effective.duration

    val usableVideo = formats.filter {
        isUsable(it) && !isMissing(it.vcodec) && displayHeight(it) in 1..maxHeight
    }
    val audioOnly = bestAudioOnly(formats)
    val progressive = bestProgressive(formats)

    val videoChoices = buildVideoChoices(effective, formats, usableVideo, duration)
    val audioChoices = buildAudioChoices(effective, formats, audioOnly, progressive, duration)
    val hasMediaChoices = videoChoices.isNotEmpty() || audioChoices.isNotEmpty()
    val youtubeVideo = platformOf(info) == "youtube" && !isYouTubePost(info)
    val allImages = buildImageChoices(info)
    // A YouTube watch/short link whose extraction yielded no playable stream
    // must not silently turn into an Images-only page showing its thumbnail.
    val images = if (youtubeVideo && !hasMediaChoices) emptyList() else allImages

    val recommendedIndex = videoChoices.indexOfFirst { it.recommended }
    val orderedVideo = if (recommendedIndex > 0) {
        listOf(videoChoices[recommendedIndex]) +
            videoChoices.filterIndexed { index, _ -> index != recommendedIndex }
    } else {
        videoChoices
    }

    val previewFormat = bestProgressiveWatchable(formats)
    val preview = previewFormat?.let {
        PreviewSource(
            url = it.url!!,
            headers = streamHeaders(it, effective),
            label = "${standardHeight(displayHeight(it))}p ${(it.ext ?: "mp4").uppercase(Locale.US)}",
        )
    }

    val isImagePost = !youtubeVideo && formats.isEmpty() && images.isNotEmpty()
    val metaBits = buildList {
        val durationText = durationLabel(duration)
        if (durationText.isNotEmpty()) add(durationText)
        val platform = effective.extractor?.replaceFirstChar { char -> char.uppercase() }
        if (!platform.isNullOrBlank()) add(platform)
        if (images.size > 1) add("${images.size} images")
        usableVideo.map(::displayHeight).maxOrNull()?.let { add("up to ${standardHeight(it)}p") }
    }

    return MediaSummary(
        title = displayTitle(info, effective, isImagePost),
        uploader = effective.uploader ?: effective.extractor ?: "",
        durationLabel = metaBits.joinToString(" · "),
        thumbnail = effective.thumbnail ?: effective.thumbnails.lastOrNull()?.url,
        webpageUrl = effective.webpageUrl ?: "",
        preview = preview,
        choices = orderedVideo + audioChoices,
        coverCandidates = coverCandidates(effective),
        images = images,
        isImagePost = isImagePost,
        tags = mediaTags(effective),
        durationSeconds = duration,
        description = effective.description.orEmpty(),
        captions = captionOptions(effective),
        httpHeaders = effective.httpHeaders,
    )
}

/** Merge parsed yt-dlp tags with the channel fallback used by the desktop app. */
private fun mediaTags(info: MediaInfo): MediaTags {
    val meta = info.metadata
    val facts = Lyrics.descriptionMetadata(info.description.orEmpty())
    return MediaTags(
        artist = meta["artist"] ?: meta["creator"] ?: facts["artist"] ?: info.uploader ?: "",
        album = meta["album"] ?: facts["album"].orEmpty(),
        composer = meta["composer"] ?: facts["composer"].orEmpty(),
        genre = meta["genre"].orEmpty(),
        year = meta["release_year"].orEmpty(),
        track = meta["track_number"].orEmpty(),
        disc = meta["disc_number"].orEmpty(),
        copyright = meta["copyright"].orEmpty(),
        publisher = meta["publisher"].orEmpty(),
        isrc = meta["isrc"].orEmpty(),
    )
}

/** Manual captions win over automatic ones, with one entry per language. */
private fun captionOptions(info: MediaInfo): List<MediaCaption> {
    if (info.captions.isEmpty()) return emptyList()
    val manual = info.captions.filter { !it.automatic }.distinctBy { it.code }
    val automatic = info.captions.filter { it.automatic }.distinctBy { it.code }
    val manualCodes = manual.map { it.code }.toSet()
    return (manual + automatic.filter { it.code !in manualCodes }).sortedWith(
        compareBy({ it.automatic }, { it.code != "en" }, { it.name }),
    )
}

/**
 * Primary video entry plus the carousel's shared metadata.
 *
 * A carousel is a yt-dlp playlist whose entries are the slides. The desktop
 * app merges the first playable entry over the playlist object; the same merge
 * here keeps formats, cookies and the page URL together.
 */
private fun primaryInfo(info: MediaInfo): MediaInfo {
    val entries = info.allEntries
    val primary = entries.firstOrNull { it.formats.isNotEmpty() } ?: entries.first()
    return primary.copy(
        id = primary.id ?: info.id,
        title = primary.title ?: info.title,
        fulltitle = primary.fulltitle ?: info.fulltitle,
        uploader = primary.uploader ?: info.uploader,
        duration = if (primary.duration > 0) primary.duration else info.duration,
        description = primary.description ?: info.description,
        thumbnail = primary.thumbnail ?: info.thumbnail,
        thumbnails = primary.thumbnails.ifEmpty { info.thumbnails },
        extractor = primary.extractor ?: info.extractor,
        extractorKey = primary.extractorKey ?: info.extractorKey,
        webpageUrl = primary.webpageUrl ?: info.webpageUrl,
        httpHeaders = if (primary.httpHeaders.isNotEmpty()) {
            primary.httpHeaders
        } else {
            info.httpHeaders
        },
        captions = primary.captions.ifEmpty { info.captions },
        metadata = if (primary.metadata.isNotEmpty()) primary.metadata else info.metadata,
    )
}

/** True for a YouTube community post (`youtube.com/post/…`) image catalogue. */
private fun isYouTubePost(info: MediaInfo): Boolean {
    if (info.platform() != "youtube") return false
    val url = info.webpageUrl.orEmpty().substringBefore('?').lowercase(Locale.US)
    return url.contains("/post/")
}

/** yt-dlp labels every Instagram post "Video by …", including photo posts. */
private fun displayTitle(info: MediaInfo, effective: MediaInfo, isImagePost: Boolean): String {
    val raw = effective.title ?: info.title ?: info.fulltitle ?: "Untitled"
    if (!isImagePost || effective.platform() != "instagram") return raw
    if (raw.startsWith("Video by ", ignoreCase = true)) {
        val prefix = if (info.allEntries.size > 1) "Post by " else "Photo by "
        return prefix + raw.substring("Video by ".length)
    }
    return raw
}

private fun buildVideoChoices(
    info: MediaInfo,
    formats: List<MediaFormat>,
    usableVideo: List<MediaFormat>,
    duration: Int,
): List<FormatChoice> {
    val choices = mutableListOf<FormatChoice>()
    val heights = usableVideo.map(::displayHeight).filter { it > 0 }.distinct().sortedDescending()

    for (height in heights) {
        val group = usableVideo.filter { displayHeight(it) == height }
        val vertical = group.any(::isVertical)

        val byFamily = LinkedHashMap<String, MediaFormat>()
        for (format in group) {
            if (!isMissing(format.acodec)) continue
            val family = codecFamily(format.vcodec)
            if (family !in FAMILIES) continue
            val current = byFamily[family]
            if (current == null ||
                candidateRank(format, family) < candidateRank(current, family)
            ) {
                byFamily[family] = format
            }
        }

        var madeForHeight = 0
        for ((family, meta) in FAMILIES) {
            if (madeForHeight >= 3) break
            val video = byFamily[family] ?: continue
            val container = if (family == "vp9" && video.ext != "webm") "mp4" else meta.container
            val audio = bestAudioFor(formats, container) ?: continue
            val videoId = video.formatId ?: continue
            val audioId = audio.formatId ?: continue

            val fps = fpsOf(video)
            val hdr = isHdr(video)
            val totalBytes = estimatedBytes(video, duration) + estimatedBytes(audio, duration)
            val detail = detailLine(
                qualityName(height),
                if (fps >= 50) "$fps fps" else null,
                if (hdr) "HDR" else null,
                if (vertical) "Portrait" else null,
                sizeLabel(totalBytes),
            )
            choices += FormatChoice(
                label = "${standardHeight(height)}p · ${meta.label} · ${container.uppercase(Locale.US)}",
                detail = detailLine(detail, "${meta.label} video + ${audioCodecName(audio)} audio"),
                formatSelector = "$videoId+$audioId",
                mergeTo = container,
                video = downloadSource(video, info, duration),
                audio = downloadSource(audio, info, duration),
                height = height,
                durationSeconds = duration,
            )
            madeForHeight++
        }

        if (madeForHeight > 0) continue

        // Instagram and Facebook usually expose one progressive file with audio.
        val prog = group.filter(::isProgressive)
            .maxByOrNull { bitrate(it) }
            ?: continue
        val id = prog.formatId ?: continue
        val ext = prog.ext ?: "mp4"
        val family = codecFamily(prog.vcodec)
        val codecLabel = FAMILIES[family]?.label ?: "Video"
        val fps = fpsOf(prog)
        val bytes = estimatedBytes(prog, duration)
        choices += FormatChoice(
            label = "${standardHeight(height)}p · $codecLabel · ${ext.uppercase(Locale.US)}",
            detail = detailLine(
                qualityName(height),
                if (fps >= 50) "$fps fps" else null,
                if (isHdr(prog)) "HDR" else null,
                if (vertical) "Portrait" else null,
                sizeLabel(bytes),
                "Single file with audio",
            ),
            formatSelector = id,
            video = downloadSource(prog, info, duration),
            height = height,
            durationSeconds = duration,
        )
    }

    if (choices.isEmpty()) return choices

    // Prefer 1080p H.264/MP4, the broadest-compatibility option. Sites that
    // only expose progressive files (Instagram, Facebook) keep their highest
    // quality row as the suggestion.
    val best = choices.firstOrNull { it.label.startsWith("1080p") && it.mergeTo == "mp4" }
        ?: choices.firstOrNull { it.mergeTo == "mp4" }
        ?: choices.first()

    return choices.map { choice ->
        if (choice === best) choice.copy(recommended = true) else choice
    }
}

private data class AudioProfile(
    val label: String,
    val ext: String,
    val bitrate: Int,
    val lossless: Boolean = false,
)

private val AUDIO_PROFILES = listOf(
    AudioProfile("MP3 · 320 kbps", "mp3", 320),
    AudioProfile("MP3 · 192 kbps", "mp3", 192),
    AudioProfile("M4A · AAC 256 kbps", "m4a", 256),
    AudioProfile("FLAC · Lossless", "flac", 0, lossless = true),
    AudioProfile("WAV · PCM 16-bit", "wav", 1411, lossless = true),
)

private fun buildAudioChoices(
    info: MediaInfo,
    formats: List<MediaFormat>,
    audioOnly: MediaFormat?,
    progressive: MediaFormat?,
    duration: Int,
): List<FormatChoice> {
    // Instagram/Facebook often have no audio-only stream, so conversion takes
    // the audio track out of the progressive video instead.
    val source = audioOnly ?: progressive ?: return emptyList()
    val fromVideo = audioOnly == null
    val sourceDownload = downloadSource(source, info, duration)
    val sourceExt = source.ext ?: if (fromVideo) "mp4" else "m4a"
    val sourceSelector = source.formatId ?: if (fromVideo) "best" else "bestaudio"

    val choices = mutableListOf<FormatChoice>()

    if (!fromVideo) {
        val kbps = bitrate(source)
        choices += FormatChoice(
            label = "Original audio · ${sourceExt.uppercase(Locale.US)}",
            detail = detailLine(
                if (kbps > 0) "$kbps kbps" else null,
                sizeLabel(estimatedBytes(source, duration)),
                "No re-encoding",
            ),
            formatSelector = sourceSelector,
            audio = sourceDownload,
            durationSeconds = duration,
            kind = "audio",
        )
    }

    for (profile in AUDIO_PROFILES) {
        val estimated = when {
            profile.ext == "wav" && duration > 0 -> duration.toLong() * 44100 * 2 * 2
            profile.lossless && duration > 0 -> duration.toLong() * 200_000
            profile.bitrate > 0 && duration > 0 -> duration.toLong() * profile.bitrate * 1000 / 8
            else -> 0L
        }
        choices += FormatChoice(
            label = profile.label,
            detail = detailLine(
                sizeLabel(estimated),
                if (fromVideo) "Extracted from the video" else "Converted on the phone",
            ),
            formatSelector = sourceSelector,
            extractAudioFormat = profile.ext,
            // Lossless targets ignore a bitrate; keep it zero so yt-dlp does
            // not receive a meaningless "-audio-quality".
            extractAudioBitrate = if (profile.lossless) 0 else profile.bitrate,
            audio = sourceDownload,
            durationSeconds = duration,
            kind = "audio",
        )
    }

    return choices
}

// --------------------------------------------------------------------------- //
// Images and carousel slides
// --------------------------------------------------------------------------- //

private val IMAGE_SUFFIXES = listOf(".jpg", ".jpeg", ".png", ".webp")

/**
 * Downloadable photos, mirroring the desktop Images tab.
 *
 * Instagram carousels keep every slide (photos and videos) in `entries`, while
 * a video link exposes its best thumbnail as a single "Cover image" — the same
 * picture used for audio artwork.
 */
internal fun buildImageChoices(info: MediaInfo): List<ImageChoice> {
    val entries = info.allEntries
    val totalEntries = entries.size
    val options = mutableListOf<ImageChoice>()
    val seen = HashSet<String>()

    for (entry in entries) {
        val image = bestImage(entry) ?: continue
        val key = imageKey(image.url)
        if (key.isBlank() || !seen.add(key)) continue

        val ext = imageExtension(image.url)
        val cover = entry.formats.isNotEmpty() ||
            (totalEntries == 1 && info.formats.isNotEmpty())
        val index = options.size
        val label = when {
            cover -> "Cover image"
            totalEntries > 1 -> "Image ${index + 1}"
            else -> "Photo"
        }
        val quality = when {
            cover -> "Cover"
            totalEntries > 1 -> "Photo ${index + 1} of $totalEntries"
            else -> "Photo"
        }
        val dimensions = if (image.width > 0 && image.height > 0) {
            "${image.width}×${image.height}"
        } else {
            ""
        }
        val detail = if (dimensions.isNotEmpty()) {
            "$dimensions ${ext.uppercase(Locale.US)}"
        } else {
            "${ext.uppercase(Locale.US)} image"
        }

        options += ImageChoice(
            index = index,
            label = label,
            quality = quality,
            detail = detail,
            url = image.url,
            headers = imageHeaders(entry, info),
            ext = ext,
            mime = imageMediaType(ext),
            width = image.width,
            height = image.height,
            sizeLabel = dimensions.ifEmpty { "Original size" },
            cover = cover,
        )
    }
    return options
}

/** Largest thumbnail; JPEG wins ties and the last unsized candidate is best. */
private fun bestImage(info: MediaInfo): MediaThumbnail? {
    val thumbnails = info.thumbnails.ifEmpty {
        listOfNotNull(info.thumbnail?.takeIf { it.isNotBlank() }?.let { MediaThumbnail(it) })
    }
    if (thumbnails.isEmpty()) return null
    return thumbnails.withIndex().maxWithOrNull(
        compareBy(
            { it.value.width.toLong() * it.value.height },
            { if (isJpegUrl(it.value.url)) 1 else 0 },
            { it.index },
        )
    )?.value
}

private fun imageExtension(url: String): String {
    val path = url.substringBefore('?').lowercase(Locale.US)
    for (suffix in IMAGE_SUFFIXES) {
        if (path.endsWith(suffix)) return if (suffix == ".jpeg") "jpg" else suffix.drop(1)
    }
    return "jpg"
}

private fun imageMediaType(ext: String): String = when (ext) {
    "png" -> "image/png"
    "webp" -> "image/webp"
    else -> "image/jpeg"
}

private fun imageKey(url: String): String =
    url.substringBefore('?').substringAfterLast('/').lowercase(Locale.US)

private fun isJpegUrl(url: String): Boolean {
    val path = url.substringBefore('?').lowercase(Locale.US)
    return path.endsWith(".jpg") || path.endsWith(".jpeg")
}
