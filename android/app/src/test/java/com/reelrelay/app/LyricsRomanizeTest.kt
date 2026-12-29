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
        server.enqueue(aksharamukhaResponse(listOf("kathal enpathu oru pu")))
        server.enqueue(aksharamukhaResponse(listOf("athu vadinalum manam visum")))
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
            val first = request.requestUrl!!
            assertEquals("Tamil", first.queryParameter("source"))
            assertEquals("RomanColloquial", first.queryParameter("target"))
            assertEquals(
                "காதல் என்பது ஒரு பூ",
                first.queryParameter("text"),
            )
            val second = server.takeRequest().requestUrl!!
            assertEquals("Tamil", second.queryParameter("source"))
            assertEquals(
                "அது வாடினாலும் மணம் வீசும்",
                second.queryParameter("text"),
            )
            assertEquals(2, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `mixed english and tamil lrc romanizes the tamil lines`() {
        val server = MockWebServer()
        val romanizedTamil = listOf(
            "melana rakankal pechuthe, unathu chuvachankal cheruthe",
            "nilavin charalil iravu niluthe",
        )
        server.enqueue(aksharamukhaResponse(listOf(romanizedTamil[0])))
        server.enqueue(aksharamukhaResponse(listOf(romanizedTamil[1])))
        server.start()
        try {
            val english = listOf(
                "You're my hangova",
                "Just one more look and I'll lose my soul",
                "Every little move got me off beat",
                "One touch baby and I ain't the same",
                "Slow hands warm in the backseat heat",
                "Dancing in the moonlight till the morning comes",
            )
            val tamil = listOf(
                "மெளன ராகங்கள் பேசுதே, உனது சுவாசங்கள் சேருதே",
                "நிலவின் சாரலில் இரவு நீளுதே",
            )
            val lines = english + tamil
            val text = lines.mapIndexed { index, line ->
                "[00:${(index + 1).toString().padStart(2, '0')}.00]$line"
            }.joinToString("\n")

            val result = Lyrics.romanize(
                text,
                server.url("/api/public").toString(),
            )

            val expected = (english + romanizedTamil).mapIndexed { index, line ->
                "[00:${(index + 1).toString().padStart(2, '0')}.00]$line"
            }.joinToString("\n")
            assertEquals(expected, result)
            val first = server.takeRequest().requestUrl!!
            assertEquals("Tamil", first.queryParameter("source"))
            assertEquals(tamil[0], first.queryParameter("text"))
            val second = server.takeRequest().requestUrl!!
            assertEquals("Tamil", second.queryParameter("source"))
            assertEquals(tamil[1], second.queryParameter("text"))
            assertEquals(2, server.requestCount)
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
    fun `long lyrics are romanized line by line`() {
        val server = MockWebServer()
        repeat(41) { index ->
            server.enqueue(aksharamukhaResponse(listOf("line ${index + 1}")))
        }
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
            assertEquals(41, server.requestCount)
            repeat(41) { index ->
                val sent = server.takeRequest().requestUrl!!
                    .queryParameter("text")
                assertEquals("காதல் வரி ${index + 1}", sent)
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `blank lines are restored without being sent`() {
        val server = MockWebServer()
        server.enqueue(aksharamukhaResponse(listOf("kathal enpathu oru pu")))
        server.enqueue(aksharamukhaResponse(listOf("athu vadinalum manam visum")))
        server.enqueue(aksharamukhaResponse(listOf("un ninaivugal en uyiril")))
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
            assertEquals(
                "காதல் என்பது ஒரு பூ",
                server.takeRequest().requestUrl!!.queryParameter("text"),
            )
            assertEquals(
                "அது வாடினாலும் மணம் வீசும்",
                server.takeRequest().requestUrl!!.queryParameter("text"),
            )
            assertEquals(
                "உன் நினைவுகள் என் உயிரில்",
                server.takeRequest().requestUrl!!.queryParameter("text"),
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
    fun `a multi-line reply for one lyric keeps the original script`() {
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
                    listOf("Love is a flower")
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
            server.enqueue(aksharamukhaResponse(listOf("my book")))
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
                    listOf("காதல் என்பது ஒரு பூ")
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
