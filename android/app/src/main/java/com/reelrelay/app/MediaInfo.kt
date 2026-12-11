package com.reelrelay.app

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.util.Locale

/**
 * Raw yt-dlp information, parsed with Jackson instead of the library mapper.
 *
 * youtubedl-android's `VideoInfo` drops two things this app needs: `entries`
 * (so an Instagram carousel collapses to nothing) and thumbnail dimensions (so
 * the largest photo cannot be picked). Reading `--dump-single-json` ourselves
 * keeps the carousel and the original upload, while the data classes below stay
 * shaped like `VideoInfo` so the existing format builder keeps working.
 */
data class MediaThumbnail(
    val url: String,
    val id: String = "",
    val width: Int = 0,
    val height: Int = 0,
)

/** One subtitle/caption track exposed by yt-dlp. */
data class MediaCaption(
    val code: String,
    val name: String,
    val url: String,
    val ext: String,
    val automatic: Boolean = false,
) {
    override fun toString(): String = if (automatic) "$name (auto)" else name
}

/** Caption entry, from a `subtitles`/`automatic_captions` map. */
private data class CaptionEntry(val url: String, val ext: String)

private val CAPTION_EXT_ORDER = listOf("vtt", "srt", "json3", "srv3", "srv2", "srv1", "ttml")

private val CAPTION_NAMES = mapOf(
    "en" to "English",
    "de" to "German",
    "es" to "Spanish",
    "fr" to "French",
    "hi" to "Hindi",
    "id" to "Indonesian",
    "it" to "Italian",
    "ja" to "Japanese",
    "ko" to "Korean",
    "nl" to "Dutch",
    "pl" to "Polish",
    "pt" to "Portuguese",
    "ru" to "Russian",
    "sv" to "Swedish",
    "tr" to "Turkish",
    "uk" to "Ukrainian",
    "vi" to "Vietnamese",
    "zh" to "Chinese",
    "ar" to "Arabic",
)

/** Languages that are not spoken subtitles, mirroring the desktop filter. */
private val SKIPPED_CAPTION_CODES = setOf(
    "live_chat", "live_chat_replay", "storyboard", "sb0", "sb1", "sb2",
)

data class MediaFormat(
    val formatId: String? = null,
    val ext: String? = null,
    val vcodec: String? = null,
    val acodec: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val fileSize: Long = 0L,
    val fileSizeApproximate: Long = 0L,
    val url: String? = null,
    val manifestUrl: String? = null,
    val httpHeaders: Map<String, String> = emptyMap(),
    val tbr: Int = 0,
    val abr: Int = 0,
    val asr: Int = 0,
    val fps: Int = 0,
    val formatNote: String? = null,
    val format: String? = null,
)

data class MediaInfo(
    val id: String? = null,
    val title: String? = null,
    val fulltitle: String? = null,
    val uploader: String? = null,
    val duration: Int = 0,
    val description: String? = null,
    val thumbnail: String? = null,
    val thumbnails: List<MediaThumbnail> = emptyList(),
    val extractor: String? = null,
    val extractorKey: String? = null,
    val webpageUrl: String? = null,
    val httpHeaders: Map<String, String> = emptyMap(),
    val formats: List<MediaFormat> = emptyList(),
    val entries: List<MediaInfo> = emptyList(),
    val playlistTitle: String? = null,
    /** Manual and automatic caption tracks, already flattened. */
    val captions: List<MediaCaption> = emptyList(),
    /** Music/source tags yt-dlp exposes on the payload. */
    val metadata: Map<String, String> = emptyMap(),
) {
    /** Carousel/playlist children, or this object for a normal link. */
    val allEntries: List<MediaInfo> get() = entries.ifEmpty { listOf(this) }
}

private val MAPPER = ObjectMapper()

/** Parse `--dump-single-json` output, returning `null` for unusable payloads. */
fun parseMediaInfo(payload: String): MediaInfo? {
    val trimmed = payload.trim()
    if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return null
    return runCatching {
        val root = MAPPER.readTree(trimmed)
        val node = if (root.isArray) root.firstOrNull { it.isObject } else root
        node?.let(::mediaInfo)
    }.getOrNull()
}

private fun mediaInfo(node: JsonNode): MediaInfo? {
    if (!node.isObject) return null
    return MediaInfo(
        id = node.text("id"),
        title = node.text("title"),
        fulltitle = node.text("fulltitle"),
        uploader = node.text("uploader") ?: node.text("channel") ?: node.text("creator"),
        duration = node.integer("duration"),
        description = node.text("description"),
        thumbnail = node.text("thumbnail"),
        thumbnails = node.array("thumbnails").mapNotNull(::thumbnail),
        extractor = node.text("extractor"),
        extractorKey = node.text("extractor_key"),
        webpageUrl = node.text("webpage_url"),
        httpHeaders = headers(node.path("http_headers")),
        formats = node.array("formats").mapNotNull(::format),
        entries = node.array("entries").mapNotNull { child ->
            if (child.isObject) mediaInfo(child) else null
        },
        playlistTitle = node.text("playlist_title"),
        captions = captions(node.path("subtitles"), automatic = false) +
            captions(node.path("automatic_captions"), automatic = true),
        metadata = metadata(node),
    )
}

/**
 * Flatten one caption map into tracks, reducing `en-orig`/`a.en`/`zh-Hans`
 * to a base language code and dropping non-spoken tracks.
 */
private fun captions(node: JsonNode, automatic: Boolean): List<MediaCaption> {
    if (!node.isObject) return emptyList()
    val out = mutableListOf<MediaCaption>()
    node.fields().forEach { (raw, entries) ->
        val code = baseCaptionCode(raw)
        if (code.isEmpty()) return@forEach
        val entry = bestCaptionEntry(entries) ?: return@forEach
        out += MediaCaption(
            code = code,
            name = CAPTION_NAMES[code] ?: code.uppercase(Locale.US),
            url = entry.url,
            ext = entry.ext,
            automatic = automatic,
        )
    }
    return out
}

internal fun baseCaptionCode(raw: String): String {
    val value = raw.trim().lowercase(Locale.US)
    val base = value.substringAfterLast('.').substringBefore('-')
    if (base in SKIPPED_CAPTION_CODES) return ""
    // Facebook appends the source to its codes (hi_FB); hi is the language.
    return base.substringBefore('_')
}

private fun bestCaptionEntry(node: JsonNode): CaptionEntry? {
    if (!node.isArray) return null
    val entries = node.mapNotNull { item ->
        if (!item.isObject) return@mapNotNull null
        val url = item.text("url") ?: return@mapNotNull null
        CaptionEntry(url, (item.text("ext") ?: "vtt").lowercase(Locale.US))
    }
    if (entries.isEmpty()) return null
    for (ext in CAPTION_EXT_ORDER) {
        entries.firstOrNull { it.ext == ext }?.let { return it }
    }
    return entries.first()
}

/** Common music/source tags, keeping only non-blank string values. */
private fun metadata(node: JsonNode): Map<String, String> {
    val keys = listOf(
        "artist",
        "creator",
        "track",
        "album",
        "release_year",
        "genre",
        "composer",
        "publisher",
        "copyright",
        "isrc",
        "track_number",
        "disc_number",
    )
    val map = LinkedHashMap<String, String>()
    for (key in keys) {
        val value = node.text(key)?.trim().orEmpty()
        if (value.isNotEmpty()) map[key] = value
    }
    return map
}

private fun thumbnail(node: JsonNode): MediaThumbnail? {
    val url = node.text("url") ?: return null
    return MediaThumbnail(
        url = url,
        id = node.text("id").orEmpty(),
        width = node.integer("width"),
        height = node.integer("height"),
    )
}

private fun format(node: JsonNode): MediaFormat? {
    if (!node.isObject) return null
    return MediaFormat(
        formatId = node.text("format_id"),
        ext = node.text("ext"),
        vcodec = node.text("vcodec"),
        acodec = node.text("acodec"),
        width = node.integer("width"),
        height = node.integer("height"),
        fileSize = node.long("filesize"),
        fileSizeApproximate = node.long("filesize_approx"),
        url = node.text("url"),
        manifestUrl = node.text("manifest_url"),
        httpHeaders = headers(node.path("http_headers")),
        tbr = node.integer("tbr"),
        abr = node.integer("abr"),
        asr = node.integer("asr"),
        fps = node.integer("fps"),
        formatNote = node.text("format_note"),
        format = node.text("format"),
    )
}

private fun headers(node: JsonNode): Map<String, String> {
    if (!node.isObject) return emptyMap()
    val map = LinkedHashMap<String, String>()
    node.fields().forEach { (key, value) ->
        val text = value.asText("")
        if (text.isNotBlank()) map[key] = text
    }
    return map
}

private fun JsonNode.text(name: String): String? =
    path(name).takeIf { it.isTextual || it.isNumber }?.asText()?.takeIf { it.isNotBlank() }

private fun JsonNode.integer(name: String): Int =
    path(name).takeIf { it.isNumber }?.asInt() ?: 0

private fun JsonNode.long(name: String): Long =
    path(name).takeIf { it.isNumber }?.asLong() ?: 0L

private fun JsonNode.array(name: String): List<JsonNode> {
    val node = path(name)
    return if (node.isArray) node.toList() else emptyList()
}

/** Normalized source platform used for headers and title tweaks. */
internal fun MediaInfo.platform(): String? {
    val haystack = listOfNotNull(extractorKey, extractor, webpageUrl)
        .joinToString(" ")
        .lowercase(Locale.US)
    return when {
        haystack.contains("instagram") -> "instagram"
        haystack.contains("facebook") || haystack.contains("fb.watch") -> "facebook"
        haystack.contains("youtube") || haystack.contains("youtu.be") -> "youtube"
        else -> null
    }
}
