package com.reelrelay.app

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

class ImageDownloaderTest {

    @Test
    fun `webp bytes keep their real extension`() {
        val body = byteArrayOf(
            'R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(),
            0x20, 0x00, 0x00, 0x00,
            'W'.code.toByte(), 'E'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte(),
            0x56, 0x50, 0x38, 0x20,
        )
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "image/webp")
                .setBody(Buffer().write(body)),
        )
        server.start()
        val dir = Files.createTempDirectory("rr-image").toFile()
        try {
            val requested = File(dir, "Photo by someone.jpg")
            val saved = runBlocking {
                ImageDownloader.download(
                    ImageChoice(
                        index = 0,
                        label = "Photo",
                        quality = "Photo",
                        detail = "WebP image",
                        url = server.url("/photo").toString(),
                        headers = emptyMap(),
                        ext = "jpg",
                        mime = "image/jpeg",
                    ),
                    requested,
                )
            }

            assertEquals("Photo by someone.webp", saved.name)
            assertArrayEquals(body, saved.readBytes())
        } finally {
            dir.deleteRecursively()
            server.shutdown()
        }
    }

    @Test
    fun `an html error page is rejected`() {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/html")
                .setBody("<html>not an image</html>"),
        )
        server.start()
        val dir = Files.createTempDirectory("rr-image").toFile()
        try {
            assertThrows(IOException::class.java) {
                runBlocking {
                    ImageDownloader.download(
                        ImageChoice(
                            index = 0,
                            label = "Photo",
                            quality = "Photo",
                            detail = "JPG image",
                            url = server.url("/photo").toString(),
                            headers = emptyMap(),
                            ext = "jpg",
                            mime = "image/jpeg",
                        ),
                        File(dir, "photo.jpg"),
                    )
                }
            }
        } finally {
            dir.deleteRecursively()
            server.shutdown()
        }
    }
}
