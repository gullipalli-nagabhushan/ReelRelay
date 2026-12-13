package com.reelrelay.app

import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsRomanizeTest {

    private val mapper = ObjectMapper()

    private fun groqResponse(lines: List<String>): MockResponse {
        val content = mapper.writeValueAsString(mapOf("lines" to lines))
        val body = mapper.writeValueAsString(
            mapOf(
                "choices" to listOf(
                    mapOf("message" to mapOf("content" to content))
                )
            )
        )
        return MockResponse().setResponseCode(200).setBody(body)
    }

    @Test
    fun `tamil lrc is spelled phonetically and keeps its timings`() {
        val server = MockWebServer()
        server.enqueue(
            groqResponse(
                listOf(
                    "kaadhal enbadhu oru poo",
                    "athu vaadinaalum manam veesum",
                )
            )
        )
        server.start()
        try {
            val text = (
                "[00:01.00]காதல் என்பது ஒரு பூ\n" +
                    "[00:05.00]அது வாடினாலும் மணம் வீசும்"
                )

            val romanized = Lyrics.romanize(
                "gsk-test",
                text,
                server.url("/chat").toString(),
            )

            assertEquals(
                "[00:01.00]kaadhal enbadhu oru poo\n" +
                    "[00:05.00]athu vaadinaalum manam veesum",
                romanized,
            )
            val request = server.takeRequest()
            assertEquals("Bearer gsk-test", request.getHeader("Authorization"))
            val body = request.body.readUtf8()
            assertTrue(body.contains("transliteration, not"))
            assertTrue(body.contains("openai/gpt-oss-20b"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `latin lyrics are returned without a request`() {
        val server = MockWebServer()
        server.start()
        try {
            val text = "We're no strangers to love"

            val result = Lyrics.romanize(
                "gsk-test",
                text,
                server.url("/chat").toString(),
            )

            assertEquals(text, result)
            assertEquals(0, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `json mode is retried without response_format on a 400`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(400))
        server.enqueue(
            groqResponse(
                listOf(
                    "kaadhal enbadhu oru poo",
                    "athu vaadinaalum manam veesum",
                )
            )
        )
        server.start()
        try {
            val text = "காதல் என்பது ஒரு பூ\nஅது வாடினாலும் மணம் வீசும்"

            val result = Lyrics.romanize(
                "gsk-test",
                text,
                server.url("/chat").toString(),
            )

            assertEquals(
                "kaadhal enbadhu oru poo\nathu vaadinaalum manam veesum",
                result,
            )
            assertEquals(2, server.requestCount)
            assertTrue(server.takeRequest().body.readUtf8().contains("response_format"))
            val retry = server.takeRequest().body.readUtf8()
            assertTrue(!retry.contains("response_format"))
            assertTrue(retry.contains("max_completion_tokens"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `long lyrics are romanized in batches`() {
        val server = MockWebServer()
        server.enqueue(groqResponse((1..40).map { "line $it" }))
        server.enqueue(groqResponse(listOf("line 41")))
        server.start()
        try {
            val text = (1..41).joinToString("\n") { "காதல் வரி $it" }

            val result = Lyrics.romanize(
                "gsk-test",
                text,
                server.url("/chat").toString(),
            )

            assertEquals(
                (1..41).map { "line $it" }.joinToString("\n"),
                result,
            )
            assertEquals(2, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `blank lines are restored without being sent`() {
        val server = MockWebServer()
        server.enqueue(
            groqResponse(
                listOf(
                    "kaadhal enbadhu oru poo",
                    "athu vaadinaalum manam veesum",
                    "un ninaivugal en uyiril",
                )
            )
        )
        server.start()
        try {
            val text = "காதல் என்பது ஒரு பூ\n\nஅது வாடினாலும் மணம் வீசும்\n\nஉன் நினைவுகள் என் உயிரில்"

            val result = Lyrics.romanize(
                "gsk-test",
                text,
                server.url("/chat").toString(),
            )

            assertEquals(
                "kaadhal enbadhu oru poo\n\nathu vaadinaalum manam veesum\n\n" +
                    "un ninaivugal en uyiril",
                result,
            )
            val body = server.takeRequest().body.readUtf8()
            assertTrue(body.contains("\"reasoning_effort\":\"low\""))
            assertTrue(!body.contains("\\n\\n"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a failed request keeps the original script`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(500))
        server.start()
        try {
            val text = "[00:01.00]காதல் என்பது ஒரு பூ\n[00:05.00]அது வாடினாலும் மணம் வீசும்"

            val result = Lyrics.romanize(
                "gsk-test",
                text,
                server.url("/chat").toString(),
            )

            assertEquals(text, result)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a mismatched line count keeps the original script`() {
        val server = MockWebServer()
        server.enqueue(groqResponse(listOf("kaadhal enbadhu oru poo")))
        server.start()
        try {
            val text = "[00:01.00]காதல் என்பது ஒரு பூ\n[00:05.00]அது வாடினாலும் மணம் வீசும்"

            val result = Lyrics.romanize(
                "gsk-test",
                text,
                server.url("/chat").toString(),
            )

            assertEquals(text, result)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a blank groq key never changes the lyrics`() {
        val text = "காதல் என்பது ஒரு பூ\nஅது வாடினாலும் மணம் வீசும்"

        assertEquals(text, Lyrics.romanize("", text))
    }

    @Test
    fun `an english translation is rejected`() {
        val server = MockWebServer()
        server.enqueue(
            groqResponse(
                listOf(
                    "Love is a flower",
                    "Even when it wilts the scent is in the air",
                )
            )
        )
        server.start()
        try {
            val text = "[00:01.00]காதல் என்பது ஒரு பூ\n[00:05.00]அது வாடினாலும் மணம் வீசும்"

            val result = Lyrics.romanize(
                "gsk-test",
                text,
                server.url("/chat").toString(),
            )

            assertEquals(text, result)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a lone translated word is rejected`() {
        val server = MockWebServer()
        server.enqueue(
            groqResponse(
                listOf(
                    "my book",
                    "your book",
                )
            )
        )
        server.start()
        try {
            val text = "എന്റെ പുസ്തകം\nനിന്റെ പുസ്തകം"

            val result = Lyrics.romanize(
                "gsk-test",
                text,
                server.url("/chat").toString(),
            )

            assertEquals(text, result)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `an answer that keeps the tamil script is rejected`() {
        val server = MockWebServer()
        server.enqueue(
            groqResponse(
                listOf(
                    "காதல் என்பது ஒரு பூ",
                    "அது வாடினாலும் மணம் வீசும்",
                )
            )
        )
        server.start()
        try {
            val text = "[00:01.00]காதல் என்பது ஒரு பூ\n[00:05.00]அது வாடினாலும் மணம் வீசும்"

            val result = Lyrics.romanize(
                "gsk-test",
                text,
                server.url("/chat").toString(),
            )

            assertEquals(text, result)
        } finally {
            server.shutdown()
        }
    }
}
