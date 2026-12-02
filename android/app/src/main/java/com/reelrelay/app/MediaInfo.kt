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
    )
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
