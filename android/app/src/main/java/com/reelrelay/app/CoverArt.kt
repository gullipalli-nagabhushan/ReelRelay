package com.reelrelay.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.graphics.scale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Fetches the video thumbnail and normalises it to JPEG so it can be embedded
 * as cover art.
 *
 * The image yt-dlp saved next to the audio is tried first, so cover art still
 * works when the phone cannot reach `i.ytimg.com`. Remaining candidates are
 * fetched in order. Conversion uses Android's own decoder first (which handles
 * WebP on every supported version) and only falls back to ffmpeg.
 *
 * The result is a JPEG cropped to the shape the Audio tab asks for: square,
 * 16:9 landscape or 9:16 portrait. `auto` follows the source aspect ratio, so
 * a wide thumbnail stays landscape instead of being forced into a square.
 * Music players draw artwork in a tile: handed a mismatched image they either
 * crop it or, worse, stretch it (which is what an Android player did to the
 * "Hunter Entry" cover).
 *
 * Cover art stays optional: every failure returns `null` and the audio is still
 * tagged.
 */
object CoverArt {

    private const val MIN_BYTES = 1024L
    private const val MAX_BYTES = 8L * 1024 * 1024
    private const val COVER_EDGE = 720
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            // A thumbnail is cosmetic: never let a slow CDN hold the finished
            // download hostage for long.
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /**
     * Cover for [meta], preferring a thumbnail file already in [workDir].
     *
     * @param baseName name of the JPEG to write inside [workDir].
     */
    suspend fun fetchFor(
        context: Context,
        meta: AudioMeta?,
        workDir: File,
        baseName: String,
    ): File? {
        val destination = File(workDir, "$baseName.cover.jpg")
        val shape = meta?.coverShape ?: "auto"
        localImage(workDir)?.let { local ->
            val converted = runCatching {
                normalise(context, local.readBytes(), destination, shape)
            }.getOrNull()
            if (converted != null) return converted
        }
        val candidates = meta?.coverCandidates.orEmpty()
        if (candidates.isEmpty()) return null
        return runCatching {
            fetch(context, candidates, meta?.sourceUrl.orEmpty(), destination, shape)
        }.getOrNull()
    }

    suspend fun fetch(
        context: Context,
        candidates: List<String>,
        referer: String,
        destination: File,
        shape: String = "auto",
    ): File? = withContext(Dispatchers.IO) {
        if (candidates.isEmpty()) return@withContext null
        val reference = refererFor(referer)
        for (url in expand(candidates)) {
            val bytes = download(url, reference) ?: continue
            val jpeg = normalise(context, bytes, destination, shape)
            if (jpeg != null) return@withContext jpeg
        }
        null
    }

    /** Newest image yt-dlp may have written beside the audio. */
    private fun localImage(workDir: File): File? =
        workDir.listFiles()
            ?.filter { file ->
                file.isFile &&
                    file.length() >= MIN_BYTES &&
                    file.length() <= MAX_BYTES &&
                    file.extension.lowercase(Locale.US) in IMAGE_EXTENSIONS
            }
            ?.maxByOrNull { it.lastModified() }

    private suspend fun normalise(
        context: Context,
        bytes: ByteArray,
        destination: File,
        shape: String,
    ): File? {
        if (bytes.size < MIN_BYTES || bytes.size > MAX_BYTES) return null
        val jpeg = shapedJpeg(bytes, shape) ?: ffmpegJpeg(context, bytes)?.let { shapedJpeg(it, shape) }
        if (jpeg == null || jpeg.size < MIN_BYTES) return null
        return runCatching {
            destination.writeBytes(jpeg)
            destination.takeIf { it.isFile && it.length() >= MIN_BYTES }
        }.getOrNull()
    }

    /**
     * Decodes any image Android understands and returns a JPEG cropped to
     * [shape]: square, 16:9 landscape or 9:16 portrait.
     *
     * `auto` follows the source image: wide artwork stays landscape, tall
     * artwork stays portrait and nearly square artwork keeps the safe square
     * tile. Images that already match and are small enough are returned
     * untouched so nothing is recompressed.
     */
    private fun shapedJpeg(bytes: ByteArray, shape: String): ByteArray? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val resolved = resolveCoverShape(shape, bounds.outWidth, bounds.outHeight)
        val crop = centreCrop(bounds.outWidth, bounds.outHeight, resolved)
        val shortSide = minOf(crop.width, crop.height)
        if (crop.width == bounds.outWidth &&
            crop.height == bounds.outHeight &&
            shortSide <= COVER_EDGE &&
            isJpeg(bytes)
        ) {
            return bytes
        }
        var sample = 1
        while (shortSide / (sample * 2) >= COVER_EDGE) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(
            bytes,
            0,
            bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return null

        // The sampled decode has the same aspect ratio, so re-scale the crop
        // rectangle proportionally instead of assuming it is unchanged.
        val scale = decoded.width.toDouble() / bounds.outWidth
        val left = (crop.left * scale).toInt().coerceIn(0, decoded.width - 1)
        val top = (crop.top * scale).toInt().coerceIn(0, decoded.height - 1)
        val width = (crop.width * scale).toInt().coerceIn(1, decoded.width - left)
        val height = (crop.height * scale).toInt().coerceIn(1, decoded.height - top)

        var shaped = if (width == decoded.width && height == decoded.height) {
            decoded
        } else {
            Bitmap.createBitmap(decoded, left, top, width, height).also {
                if (it !== decoded) decoded.recycle()
            }
        }
        val targetShort = minOf(shaped.width, shaped.height)
        if (targetShort > COVER_EDGE) {
            val factor = COVER_EDGE.toDouble() / targetShort
            val targetWidth = (shaped.width * factor).toInt().coerceAtLeast(1)
            val targetHeight = (shaped.height * factor).toInt().coerceAtLeast(1)
            val scaled = shaped.scale(targetWidth, targetHeight)
            if (scaled !== shaped) shaped.recycle()
            shaped = scaled
        }
        val out = ByteArrayOutputStream()
        try {
            if (!shaped.compress(Bitmap.CompressFormat.JPEG, 90, out)) return null
            out.toByteArray()
        } finally {
            shaped.recycle()
        }
    }.getOrNull()

    private suspend fun ffmpegJpeg(context: Context, bytes: ByteArray): ByteArray? = runCatching {
        val temp = File.createTempFile("reelrelay-cover-", ".img")
        val converted = File.createTempFile("reelrelay-cover-", ".jpg")
        try {
            temp.writeBytes(bytes)
            FfmpegRunner.toJpeg(context, temp, converted)
            if (converted.isFile && converted.length() > 0L) converted.readBytes() else null
        } finally {
            temp.delete()
            converted.delete()
        }
    }.getOrNull()

    private fun download(url: String, referer: String?): ByteArray? {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", DEFAULT_USER_AGENT)
            .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .apply { if (!referer.isNullOrBlank()) header("Referer", referer) }
            .build()
        return runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body ?: return@use null
                val length = body.contentLength()
                if (length > MAX_BYTES) return@use null
                val bytes = body.bytes()
                if (bytes.size < MIN_BYTES || bytes.size > MAX_BYTES) return@use null
                val type = response.header("Content-Type").orEmpty().lowercase(Locale.US)
                if (!type.startsWith("image/") && !looksLikeImage(bytes)) return@use null
                bytes
            }
        }.getOrNull()
    }

    /** Some CDNs answer webp only; retry the matching `.jpg` spelling. */
    private fun expand(candidates: List<String>): List<String> {
        val urls = LinkedHashSet<String>()
        for (url in candidates) {
            if (url.isBlank()) continue
            urls += url
            val host = runCatching { URI(url).host.orEmpty() }.getOrDefault("")
            val ytImage = host.contains("ytimg.com") || host.contains("ggpht.com")
            if (ytImage && url.endsWith(".webp", ignoreCase = true)) {
                urls += url.dropLast(5) + ".jpg"
            }
        }
        return urls.toList()
    }

    private fun refererFor(pageUrl: String): String? {
        val uri = runCatching { URI(pageUrl) }.getOrNull() ?: return null
        val host = uri.host ?: return null
        val scheme = uri.scheme ?: "https"
        return "$scheme://$host/"
    }

    private fun isJpeg(bytes: ByteArray): Boolean =
        bytes.size > 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()

    private fun looksLikeImage(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        val png = bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte()
        val riff = bytes[0] == 0x52.toByte() && bytes[1] == 0x49.toByte()
        val gif = bytes[0] == 0x47.toByte() && bytes[1] == 0x49.toByte()
        return png || riff || gif
    }
}

/**
 * Centre square of a [width]×[height] image, as (left, top, side).
 *
 * Album art is drawn in a square tile. A 16:9 video thumbnail that is not
 * cropped first gets stretched by players that scale to fill (the "Hunter
 * Entry" cover did). Cropping the short side keeps the centre intact, and for
 * pillarboxed vertical posters it removes exactly the side bars.
 */
internal fun centreSquare(width: Int, height: Int): Triple<Int, Int, Int> {
    val side = minOf(width, height)
    return Triple((width - side) / 2, (height - side) / 2, side)
}

/** A centred crop rectangle inside a source image. */
internal data class CropRect(val left: Int, val top: Int, val width: Int, val height: Int)

/** Concrete shape for [width]×[height]; `auto` follows the source aspect. */
internal fun resolveCoverShape(shape: String, width: Int, height: Int): String {
    val normalized = shape.lowercase(Locale.US)
    if (normalized == "landscape" || normalized == "portrait" || normalized == "square") {
        return normalized
    }
    if (width <= 0 || height <= 0) return "square"
    val ratio = width.toDouble() / height
    return when {
        ratio >= 1.2 -> "landscape"
        ratio <= 1 / 1.2 -> "portrait"
        else -> "square"
    }
}

/**
 * Largest centred rectangle of the requested shape that fits in the source.
 *
 * Landscape is 16:9, portrait is 9:16 and square is 1:1. Nothing is upscaled
 * or padded: the crop simply keeps the middle of the artwork.
 */
internal fun centreCrop(width: Int, height: Int, shape: String): CropRect {
    val target = when (resolveCoverShape(shape, width, height)) {
        "landscape" -> 16.0 / 9.0
        "portrait" -> 9.0 / 16.0
        else -> 1.0
    }
    val source = width.toDouble() / height
    val cropWidth: Int
    val cropHeight: Int
    if (source > target) {
        cropHeight = height
        cropWidth = (height * target).toInt().coerceIn(1, width)
    } else {
        cropWidth = width
        cropHeight = (width / target).toInt().coerceIn(1, height)
    }
    return CropRect(
        left = (width - cropWidth) / 2,
        top = (height - cropHeight) / 2,
        width = cropWidth,
        height = cropHeight,
    )
}
