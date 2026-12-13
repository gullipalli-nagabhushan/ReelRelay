package com.reelrelay.app

import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LyricsTranscribeTest {

    private val mapper = ObjectMapper()

    private fun response(segments: List<Map<String, Any>>): MockResponse {
        val body = mapper.writeValueAsString(mapOf("segments" to segments))
        return MockResponse().setResponseCode(200).setBody(body)
    }

    @Test
    fun `whisper segments become timed lrc lines`() {
        val server = MockWebServer()
        server.enqueue(
            response(
                listOf(
                    mapOf("start" to 1.0, "text" to "first line"),
                    mapOf("start" to 65.25, "text" to "second line"),
                )
            )
        )
        server.start()
        val audio = File.createTempFile("lyrics-sample", ".mp3")
        audio.writeBytes(ByteArray(256))
        try {
            val lrc = Lyrics.transcribeToLrc(
                "gsk-test",
                audio,
                server.url("/audio/transcriptions").toString(),
            )

            assertEquals("[00:01.00]first line\n[01:05.25]second line", lrc)
            val body = server.takeRequest().body.readUtf8()
            assertTrue(body.contains("whisper-large-v3"))
            assertTrue(body.contains("timestamp_granularities"))
            assertTrue(body.contains("name=\"file\""))
        } finally {
            audio.delete()
            server.shutdown()
        }
    }

    @Test
    fun `description text is kept and spread across whisper timings`() {
        val server = MockWebServer()
        server.enqueue(
            response(
                listOf(
                    mapOf("start" to 1.0, "text" to "something whispered"),
                    mapOf("start" to 5.0, "text" to "another phrase"),
                )
            )
        )
        server.start()
        val audio = File.createTempFile("lyrics-sample", ".mp3")
        audio.writeBytes(ByteArray(64))
        try {
            val lrc = Lyrics.transcribeToLrc(
                "gsk-test",
                audio,
                server.url("/audio/transcriptions").toString(),
                preferredText = "line one\nline two\nline three\nline four",
                durationSeconds = 213,
            )

            assertEquals(
                "[00:01.00]line one\n" +
                    "[00:02.33]line two\n" +
                    "[00:03.67]line three\n" +
                    "[00:05.00]line four",
                lrc,
            )
            assertTrue(!lrc.contains("whispered"))
        } finally {
            audio.delete()
            server.shutdown()
        }
    }

    @Test
    fun `a blank key never uploads audio`() {
        val audio = File.createTempFile("lyrics-sample", ".mp3")
        audio.writeBytes(ByteArray(32))
        try {
            assertEquals("", Lyrics.transcribeToLrc("", audio))
        } finally {
            audio.delete()
        }
    }

    @Test
    fun `a response without segments keeps the description text`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"text\":\"hello\"}"))
        server.start()
        val audio = File.createTempFile("lyrics-sample", ".mp3")
        audio.writeBytes(ByteArray(32))
        try {
            assertEquals(
                "",
                Lyrics.transcribeToLrc(
                    "gsk-test",
                    audio,
                    server.url("/audio/transcriptions").toString(),
                ),
            )
        } finally {
            audio.delete()
            server.shutdown()
        }
    }

    @Test
    fun `key validation only goes green after a real request`() {
        fun check(code: Int, expected: Lyrics.KeyStatus) {
            val server = MockWebServer()
            server.enqueue(MockResponse().setResponseCode(code).setBody("{}"))
            server.start()
            try {
                assertEquals(
                    expected,
                    Lyrics.validateKey("gsk-test", server.url("/models").toString()),
                )
            } finally {
                server.shutdown()
            }
        }
        check(200, Lyrics.KeyStatus.READY)
        check(401, Lyrics.KeyStatus.INVALID)
        check(429, Lyrics.KeyStatus.RATE_LIMIT)
        assertEquals(Lyrics.KeyStatus.MISSING, Lyrics.validateKey(""))
    }

    @Test
    fun `a rejected transcription key reports the reason and keeps no lrc`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(401).setBody("{}"))
        server.start()
        val audio = File.createTempFile("lyrics-sample", ".mp3")
        audio.writeBytes(ByteArray(32))
        try {
            val outcome = Lyrics.transcribeForSidecar(
                "gsk-bad",
                audio,
                server.url("/audio/transcriptions").toString(),
            )
            assertEquals("", outcome.lrc)
            assertEquals(Lyrics.TimingStatus.KEY_REJECTED, outcome.status)
        } finally {
            audio.delete()
            server.shutdown()
        }
    }
}
