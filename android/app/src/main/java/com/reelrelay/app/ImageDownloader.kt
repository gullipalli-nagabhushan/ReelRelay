package com.reelrelay.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Saves one photo at its original resolution.
 *
 * The bytes are written untouched: Instagram and Facebook already serve the
 * largest JPEG/WebP, and re-encoding would lose detail or turn a transparent
 * PNG black. A generous size cap keeps a malicious or accidental HTML error
 * page from filling the phone.
 */
object ImageDownloader {

    private const val MAX_BYTES = 80L * 1024 * 1024

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(180, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    @OptIn(InternalCoroutinesApi::class)
    suspend fun download(
        image: ImageChoice,
        destination: File,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): File = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(image.url)
            .apply {
                image.headers.forEach { (key, value) -> header(key, value) }
                header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
            }
            .build()

        destination.parentFile?.mkdirs()
        destination.delete()
        val call = client.newCall(request)
        // Blocking socket reads do not observe coroutine cancellation, so
        // cancel the OkHttp call as soon as the download job is cancelled.
        currentCoroutineContext()[Job]?.invokeOnCompletion(onCancelling = true) {
            call.cancel()
        }
        call.execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("The image host returned HTTP ${response.code}")
            }
            val body = response.body ?: throw IOException("The image response was empty")
            val length = body.contentLength()
            if (length > MAX_BYTES) {
                throw IOException("That image is larger than the ${MAX_BYTES / 1024 / 1024} MB limit")
            }
            val type = response.header("Content-Type").orEmpty().lowercase(Locale.US)
            body.byteStream().use { input ->
                destination.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        done += read
                        if (done > MAX_BYTES) {
                            throw IOException("That image is larger than the size limit")
                        }
                        output.write(buffer, 0, read)
                        if (length > 0L) onProgress(done, length)
                    }
                }
            }
            val detected = detectedExtension(destination)
            if (!type.startsWith("image/") && detected == null) {
                destination.delete()
                throw IOException("That link did not return an image")
            }
            if (!destination.isFile || destination.length() <= 0L) {
                throw IOException("The image download produced no file")
            }
            // Instagram can serve WebP even when the URL has no extension. The
            // bytes are never re-encoded, so rename to the real container or
            // MediaStore would advertise a JPEG that players cannot decode.
            val actual = detected ?: extensionForType(type)
            val finished = if (actual != null && !destination.name.lowercase(Locale.US)
                    .endsWith(".$actual")
            ) {
                val renamed = File(destination.parentFile, "${destination.nameWithoutExtension}.$actual")
                if (destination.renameTo(renamed)) renamed else destination
            } else {
                destination
            }
            onProgress(finished.length(), finished.length())
            finished
        }
    }

    private fun detectedExtension(file: File): String? {
        if (!file.isFile || file.length() < 12) return null
        val head = ByteArray(12)
        file.inputStream().use { it.read(head) }
        val jpeg = head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte()
        val png = head[0] == 0x89.toByte() && head[1] == 0x50.toByte()
        val webp = head[0] == 0x52.toByte() && head[1] == 0x49.toByte() &&
            head[8] == 0x57.toByte() && head[9] == 0x45.toByte() &&
            head[10] == 0x42.toByte() && head[11] == 0x50.toByte()
        val gif = head[0] == 0x47.toByte() && head[1] == 0x49.toByte()
        return when {
            jpeg -> "jpg"
            png -> "png"
            webp -> "webp"
            gif -> "gif"
            else -> null
        }
    }

    private fun extensionForType(type: String): String? = when {
        type.contains("image/jpeg") || type.contains("image/jpg") -> "jpg"
        type.contains("image/png") -> "png"
        type.contains("image/webp") -> "webp"
        type.contains("image/gif") -> "gif"
        else -> null
    }
}
