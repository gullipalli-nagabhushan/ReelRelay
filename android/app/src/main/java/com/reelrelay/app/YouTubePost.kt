package com.reelrelay.app

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Reads a YouTube community post (`youtube.com/post/…`).
 *
 * yt-dlp treats `/post/<id>` as a channel tab and fails before it can see the
 * attachment, so posts are resolved here instead: the page's `ytInitialData`
 * holds either a photo carousel or an attached video. Photos become an image
 * catalogue just like an Instagram carousel; videos are handed back to yt-dlp
 * as an ordinary watch URL.
 */
internal sealed class YouTubePostResult {
    data class Images(val info: MediaInfo) : YouTubePostResult()
    data class Video(val watchUrl: String) : YouTubePostResult()
}

internal data class PostImage(
    val url: String,
    val width: Int = 0,
    val height: Int = 0,
)

internal data class PostData(
    val id: String,
    val author: String,
    val text: String,
    val images: List<PostImage>,
    val videoId: String?,
)

internal object YouTubePost {

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0 Safari/537.36"

    private val POST_PATH = Regex("^/post/([A-Za-z0-9_-]{10,})/?$")
    private val MAPPER = ObjectMapper()

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /** The post id when [raw] is a YouTube community-post link. */
    fun postId(raw: String): String? = runCatching {
        val uri = URI(raw.trim())
        val host = uri.host.orEmpty().lowercase(Locale.US)
        if (host != "youtube.com" && !host.endsWith(".youtube.com")) {
            return@runCatching null
        }
        POST_PATH.matchEntire(uri.path.orEmpty())?.groupValues?.get(1)
    }.getOrNull()

    /** Resolve [url] when it is a post; `null` means it is not a post link. */
    fun extract(url: String): YouTubePostResult? {
        val id = postId(url) ?: return null
        val canonical = "https://www.youtube.com/post/$id"
        val post = parse(fetch(canonical), id)
            ?: throw IllegalStateException(
                "This YouTube post could not be read. It may be private or deleted."
            )

        post.videoId?.let { videoId ->
            return YouTubePostResult.Video("https://www.youtube.com/watch?v=$videoId")
        }
        if (post.images.isEmpty()) {
            throw IllegalStateException("This YouTube post has no photo or video to download.")
        }
        return YouTubePostResult.Images(buildInfo(post, canonical))
    }

    private fun fetch(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("YouTube returned HTTP ${response.code} for this post.")
            }
            return response.body?.string()
                ?: throw IllegalStateException("This YouTube post returned no page.")
        }
    }

    /** Parse the post body. Exposed for unit tests; no network access. */
    internal fun parse(html: String, fallbackId: String): PostData? {
        val data = initialData(html) ?: return null
        val post = find(data, "backstagePostRenderer") ?: return null
        if (!post.isObject) return null

        val attachment = post.get("backstageAttachment")
        return PostData(
            id = post.path("postId").asText("").ifBlank { fallbackId },
            author = runsText(post.get("authorText")),
            text = runsText(post.get("contentText")),
            images = postImages(attachment),
            videoId = postVideoId(attachment),
        )
    }

    private fun initialData(html: String): JsonNode? {
        val marker = html.indexOf("ytInitialData")
        if (marker < 0) return null
        val start = html.indexOf('{', marker)
        if (start < 0) return null

        // Scan to the matching brace so the trailing "</script>" and the rest
        // of the page never reach the JSON parser.
        var depth = 0
        var inString = false
        var escaped = false
        var end = -1
        for (index in start until html.length) {
            val char = html[index]
            if (inString) {
                when {
                    escaped -> escaped = false
                    char == '\\' -> escaped = true
                    char == '"' -> inString = false
                }
            } else {
                when (char) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            end = index + 1
                            break
                        }
                    }
                }
            }
        }
        if (end < 0) return null
        return runCatching { MAPPER.readTree(html.substring(start, end)) }.getOrNull()
    }

    private fun find(node: JsonNode?, key: String): JsonNode? {
        if (node == null) return null
        if (node.isObject) {
            node.get(key)?.let { return it }
            val fields = node.fields()
            while (fields.hasNext()) {
                find(fields.next().value, key)?.let { return it }
            }
        } else if (node.isArray) {
            for (child in node) {
                find(child, key)?.let { return it }
            }
        }
        return null
    }

    private fun runsText(node: JsonNode?): String {
        val runs = node?.get("runs") ?: return ""
        if (!runs.isArray) return ""
        return runs.joinToString("") { it.path("text").asText("") }.trim()
    }

    private fun postImages(attachment: JsonNode?): List<PostImage> {
        if (attachment == null || !attachment.isObject) return emptyList()

        val candidates = mutableListOf<JsonNode>()
        attachment.get("postMultiImageRenderer")?.get("images")?.let { images ->
            if (images.isArray) images.forEach(candidates::add)
        }
        attachment.get("backstageImageRenderer")?.let(candidates::add)
        if (candidates.isEmpty()) {
            find(attachment, "backstageImageRenderer")?.let(candidates::add)
        }

        val images = mutableListOf<PostImage>()
        val seen = HashSet<String>()
        for (candidate in candidates) {
            val renderer = candidate.get("backstageImageRenderer") ?: candidate
            val image = renderer.get("image") ?: continue
            val thumbnail = bestThumbnail(image) ?: continue
            if (seen.add(thumbnail.url)) images.add(thumbnail)
        }
        return images
    }

    private fun bestThumbnail(image: JsonNode): PostImage? {
        val thumbnails = image.get("thumbnails") ?: return null
        if (!thumbnails.isArray) return null

        var best: PostImage? = null
        var bestArea = -1L
        for (thumbnail in thumbnails) {
            val url = thumbnail.path("url").asText("")
            if (url.isBlank()) continue
            val width = thumbnail.path("width").asInt(0)
            val height = thumbnail.path("height").asInt(0)
            val area = width.toLong() * height
            if (best == null || area > bestArea) {
                best = PostImage(originalUrl(url), width, height)
                bestArea = area
            }
        }
        return best
    }

    /** Google's CDN serves the uploaded file at "=s0" instead of a crop. */
    private fun originalUrl(url: String): String {
        val absolute = if (url.startsWith("//")) "https:$url" else url
        val host = runCatching { URI(absolute).host.orEmpty().lowercase(Locale.US) }
            .getOrDefault("")
        if (!host.endsWith("ggpht.com") && !host.endsWith("googleusercontent.com")) {
            return absolute
        }
        val marker = absolute.lastIndexOf("=s")
        return if (marker > absolute.lastIndexOf('/')) {
            absolute.substring(0, marker) + "=s0"
        } else {
            absolute
        }
    }

    private fun postVideoId(attachment: JsonNode?): String? {
        if (attachment == null || !attachment.isObject) return null

        for (key in listOf("videoRenderer", "compactVideoRenderer", "gridVideoRenderer")) {
            val id = attachment.get(key)?.path("videoId")?.asText("").orEmpty()
            if (id.isNotBlank()) return id
        }
        find(attachment, "videoRenderer")?.path("videoId")?.asText("")
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        return find(attachment, "watchEndpoint")?.path("videoId")?.asText("")
            ?.takeIf { it.isNotBlank() }
    }

    internal fun buildInfo(post: PostData, url: String): MediaInfo {
        val title = post.text.replace(Regex("\\s+"), " ").trim().take(200)
            .ifBlank {
                if (post.author.isNotBlank()) "Post by ${post.author}" else "YouTube post"
            }
        val headers = mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to url,
            "Origin" to "https://www.youtube.com",
        )
        val entries = post.images.mapIndexed { index, image ->
            MediaInfo(
                id = "${post.id}-${index + 1}",
                title = title,
                uploader = post.author,
                description = post.text,
                thumbnail = image.url,
                // The page only exposes square crops; "=s0" is the uncropped
                // upload, so the crop dimensions would be misleading.
                thumbnails = listOf(MediaThumbnail(image.url)),
                extractor = "youtube",
                extractorKey = "Youtube",
                webpageUrl = url,
                httpHeaders = headers,
            )
        }
        return MediaInfo(
            id = post.id,
            title = title,
            uploader = post.author,
            description = post.text,
            thumbnail = entries.firstOrNull()?.thumbnail,
            thumbnails = entries.flatMap { it.thumbnails },
            extractor = "youtube",
            extractorKey = "Youtube",
            webpageUrl = url,
            httpHeaders = headers,
            entries = entries,
        )
    }
}
