package com.reelrelay.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import java.util.concurrent.TimeUnit

/**
 * Reads the real pixel size of a remote photo from its header bytes.
 *
 * yt-dlp metadata sometimes disagrees with the file a CDN serves (a YouTube
 * `maxresdefault` thumbnail is listed as 1920x1080 but is often 1280x720).
 * The Images tab promises the exact resolution a shape will save, so the first
 * 64 KiB are fetched with a `Range` request and decoded here. Failures return
 * `null` and the caller keeps the metadata size.
 */
object ImageSize {

    private const val LIMIT = 64 * 1024
    private const val READ_CHUNK = 8192L

    private val pngSignature = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )
    private val sofMarkers = setOf(
        0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7,
        0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF,
    )

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /** Returns the real `(width, height)` of [url], or `null` on any failure. */
    suspend fun measure(
        url: String,
        headers: Map<String, String> = emptyMap(),
    ): Pair<Int, Int>? = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext null
        runCatching {
            val builder = Request.Builder()
                .url(url)
                .header("User-Agent", DEFAULT_USER_AGENT)
                .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
            headers.forEach { (key, value) ->
                if (key.isNotBlank() && value.isNotBlank()) builder.header(key, value)
            }
            // Set last so a copied page header cannot turn the probe into a
            // full multi-megabyte download.
            builder.header("Range", "bytes=0-${LIMIT - 1}")
            client.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val source = response.body?.source() ?: return@use null
                val buffer = Buffer()
                var size: Pair<Int, Int>? = null
                while (buffer.size < LIMIT) {
                    val read = source.read(buffer, minOf(READ_CHUNK, LIMIT - buffer.size))
                    if (read == -1L) break
                    size = parse(buffer.copy().readByteArray())
                    if (size != null) break
                }
                size
            }
        }.getOrNull()
    }

    /** Dimension parser for PNG, GIF, WebP and JPEG header bytes. */
    internal fun parse(data: ByteArray): Pair<Int, Int>? =
        png(data) ?: gif(data) ?: webp(data) ?: jpeg(data)

    private fun png(data: ByteArray): Pair<Int, Int>? {
        if (data.size < 24) return null
        if (!data.copyOfRange(0, 8).contentEquals(pngSignature)) return null
        val type = String(data, 12, 4, Charsets.US_ASCII)
        if (type != "IHDR") return null
        return be32(data, 16) to be32(data, 20)
    }

    private fun gif(data: ByteArray): Pair<Int, Int>? {
        if (data.size < 10) return null
        if (String(data, 0, 4, Charsets.US_ASCII) != "GIF8") return null
        return le16(data, 6) to le16(data, 8)
    }

    private fun webp(data: ByteArray): Pair<Int, Int>? {
        if (data.size < 20) return null
        if (String(data, 0, 4, Charsets.US_ASCII) != "RIFF") return null
        if (String(data, 8, 4, Charsets.US_ASCII) != "WEBP") return null
        val chunk = String(data, 12, 4, Charsets.US_ASCII)
        return when (chunk) {
            "VP8 " -> {
                if (data.size < 30) return null
                if (u8(data, 23) != 0x9D || u8(data, 24) != 0x01 || u8(data, 25) != 0x2A) {
                    return null
                }
                (le16(data, 26) and 0x3FFF) to (le16(data, 28) and 0x3FFF)
            }
            "VP8L" -> {
                if (data.size < 25 || u8(data, 20) != 0x2F) return null
                val bits = le32(data, 21)
                ((bits and 0x3FFF) + 1) to (((bits ushr 14) and 0x3FFF) + 1)
            }
            "VP8X" -> {
                if (data.size < 30) return null
                (le24(data, 24) + 1) to (le24(data, 27) + 1)
            }
            else -> null
        }
    }

    private fun jpeg(data: ByteArray): Pair<Int, Int>? {
        var index = 2
        while (index + 4 <= data.size) {
            if (u8(data, index) != 0xFF) {
                index += 1
                continue
            }
            val marker = u8(data, index + 1)
            if (marker == 0xD8 || marker == 0xD9 || marker == 0x01 ||
                marker in 0xD0..0xD7
            ) {
                index += 2
                continue
            }
            val length = be16(data, index + 2)
            if (length < 2) return null
            if (marker in sofMarkers && index + 9 <= data.size) {
                val height = be16(data, index + 5)
                val width = be16(data, index + 7)
                if (width > 0 && height > 0) return width to height
            }
            index += 2 + length
        }
        return null
    }

    private fun u8(data: ByteArray, index: Int): Int =
        if (index in data.indices) data[index].toInt() and 0xFF else -1

    private fun be16(data: ByteArray, index: Int): Int =
        (u8(data, index) shl 8) or u8(data, index + 1)

    private fun le16(data: ByteArray, index: Int): Int =
        u8(data, index) or (u8(data, index + 1) shl 8)

    private fun be32(data: ByteArray, index: Int): Int =
        (u8(data, index) shl 24) or
            (u8(data, index + 1) shl 16) or
            (u8(data, index + 2) shl 8) or
            u8(data, index + 3)

    private fun le24(data: ByteArray, index: Int): Int =
        u8(data, index) or (u8(data, index + 1) shl 8) or (u8(data, index + 2) shl 16)

    private fun le32(data: ByteArray, index: Int): Int =
        u8(data, index) or
            (u8(data, index + 1) shl 8) or
            (u8(data, index + 2) shl 16) or
            (u8(data, index + 3) shl 24)
}
