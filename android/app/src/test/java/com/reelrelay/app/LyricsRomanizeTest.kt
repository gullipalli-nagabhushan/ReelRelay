package com.reelrelay.app

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LyricsRomanizeTest {

    private fun aksharamukhaResponse(lines: List<String>): MockResponse =
        MockResponse().setResponseCode(200).setBody(lines.joinToString("\n"))

    @Test
    fun `tamil lrc is spelled phonetically and keeps its timings`() {
        val server = MockWebServer()
        server.enqueue(
            aksharamukhaResponse(
                listOf(
                    "kathal enpathu oru pu",
                    "athu vadinalum manam visum",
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
                text,
                server.url("/api/public").toString(),
            )

            assertEquals(
                "[00:01.00]kathal enpathu oru pu\n" +
                    "[00:05.00]athu vadinalum manam visum",
                romanized,
            )
            val request = server.takeRequest()
            assertEquals("GET", request.method)
            assertNull(request.getHeader("Authorization"))
            val url = request.requestUrl!!
            assertEquals("Tamil", url.queryParameter("source"))
            assertEquals("RomanColloquial", url.queryParameter("target"))
            assertEquals(
                "காதல் என்பது ஒரு பூ\nஅது வாடினாலும் மணம் வீசும்",
                url.queryParameter("text"),
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `telugu uses the telugu source script`() {
        val server = MockWebServer()
        server.enqueue(aksharamukhaResponse(listOf("pustakam na hridayam")))
        server.start()
        try {
            val text = "పుస్తకం నా హృదయం"

            val romanized = Lyrics.romanize(
                text,
                server.url("/api/public").toString(),
            )

            assertEquals("pustakam na hridayam", romanized)
            val url = server.takeRequest().requestUrl!!
            assertEquals("Telugu", url.queryParameter("source"))
            assertEquals(text, url.queryParameter("text"))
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
                text,
                server.url("/api/public").toString(),
            )

            assertEquals(text, result)
            assertEquals(0, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `long lyrics are romanized in batches`() {
        val server = MockWebServer()
        server.enqueue(aksharamukhaResponse((1..40).map { "line $it" }))
        server.enqueue(aksharamukhaResponse(listOf("line 41")))
        server.start()
        try {
            val text = (1..41).joinToString("\n") { "காதல் வரி $it" }

            val result = Lyrics.romanize(
                text,
                server.url("/api/public").toString(),
            )

            assertEquals(
                (1..41).joinToString("\n") { "line $it" },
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
            aksharamukhaResponse(
                listOf(
                    "kathal enpathu oru pu",
                    "athu vadinalum manam visum",
                    "un ninaivugal en uyiril",
                )
            )
        )
        server.start()
        try {
            val text = "காதல் என்பது ஒரு பூ\n\nஅது வாடினாலும் மணம் வீசும்\n\nஉன் நினைவுகள் என் உயிரில்"

            val result = Lyrics.romanize(
                text,
                server.url("/api/public").toString(),
            )

            assertEquals(
                "kathal enpathu oru pu\n\nathu vadinalum manam visum\n\n" +
                    "un ninaivugal en uyiril",
                result,
            )
            val sent = server.takeRequest().requestUrl!!.queryParameter("text")
            assertEquals(
                "காதல் என்பது ஒரு பூ\nஅது வாடினாலும் மணம் வீசும்\nஉன் நினைவுகள் என் உயிரில்",
                sent,
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a failed request keeps the original script`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(400))
        server.start()
        try {
            val text = "[00:01.00]காதல் என்பது ஒரு பூ\n[00:05.00]அது வாடினாலும் மணம் வீசும்"

            val result = Lyrics.romanize(
                text,
                server.url("/api/public").toString(),
            )

            assertEquals(text, result)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a mismatched line count keeps the original script`() {
        val server = MockWebServer()
        server.enqueue(aksharamukhaResponse(listOf("kathal enpathu oru pu")))
        server.start()
        try {
            val text = "[00:01.00]காதல் என்பது ஒரு பூ\n[00:05.00]அது வாடினாலும் மணம் வீசும்"

            val result = Lyrics.romanize(
                text,
                server.url("/api/public").toString(),
            )

            assertEquals(text, result)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `an english translation is rejected`() {
        val server = MockWebServer()
        repeat(3) {
            server.enqueue(
                aksharamukhaResponse(
                    listOf(
                        "Love is a flower",
                        "Even when it wilts the scent is in the air",
                    )
                )
            )
        }
        server.start()
        try {
            val text = "[00:01.00]காதல் என்பது ஒரு பூ\n[00:05.00]அது வாடினாலும் மணம் வீசும்"

            val result = Lyrics.romanize(
                text,
                server.url("/api/public").toString(),
            )

            assertEquals(text, result)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a lone translated word is rejected`() {
        val server = MockWebServer()
        repeat(3) {
            server.enqueue(
                aksharamukhaResponse(
                    listOf(
                        "my book",
                        "your book",
                    )
                )
            )
        }
        server.start()
        try {
            val text = "എന്റെ പുസ്തകം\nനിന്റെ പുസ്തകം"

            val result = Lyrics.romanize(
                text,
                server.url("/api/public").toString(),
            )

            assertEquals(text, result)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `an answer that keeps the tamil script is rejected`() {
        val server = MockWebServer()
        repeat(3) {
            server.enqueue(
                aksharamukhaResponse(
                    listOf(
                        "காதல் என்பது ஒரு பூ",
                        "அது வாடினாலும் மணம் வீசும்",
                    )
                )
            )
        }
        server.start()
        try {
            val text = "[00:01.00]காதல் என்பது ஒரு பூ\n[00:05.00]அது வாடினாலும் மணம் வீசும்"

            val result = Lyrics.romanize(
                text,
                server.url("/api/public").toString(),
            )

            assertEquals(text, result)
        } finally {
            server.shutdown()
        }
    }
}
