package com.reelrelay.app

import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsTagsTest {

    private val mapper = ObjectMapper()

    private fun groqResponse(json: String): MockResponse {
        val body = mapper.writeValueAsString(
            mapOf(
                "choices" to listOf(
                    mapOf("message" to mapOf("content" to json))
                )
            )
        )
        return MockResponse().setResponseCode(200).setBody(body)
    }

    @Test
    fun `song facts are read from the description`() {
        val server = MockWebServer()
        server.enqueue(
            groqResponse(
                mapper.writeValueAsString(
                    mapOf(
                        "title" to "Kaadhal Kaditham",
                        "artist" to "Unni Menon",
                        "album" to "Jodi",
                        "composer" to "A.R. Rahman",
                        "year" to "1999",
                        "publisher" to "Sony Music",
                        "copyright" to "1999 Sony Music",
                        "genre" to "Film",
                    )
                )
            )
        )
        server.start()
        try {
            val description = """
                Kaadhal Kaditham Theetave Song (Lyrics) | Jodi | A.R. Rahman
                Singer : Unni Menon
                Music Composed by : A.R. Rahman
                Movie/Album Name : Jodi 1999
                Publisher: Sony Music
                Copyright: 1999 Sony Music
            """.trimIndent()

            val tags = Lyrics.tagsFromDescription(
                "gsk-test",
                "Kaadhal Kaditham Theetave Song (Lyrics)",
                "Tune Isai",
                description,
                server.url("/chat").toString(),
            )

            assertEquals("Kaadhal Kaditham", tags["title"])
            assertEquals("Unni Menon", tags["artist"])
            assertEquals("Jodi", tags["album"])
            assertEquals("A.R. Rahman", tags["composer"])
            assertEquals("1999", tags["year"])
            assertEquals("Sony Music", tags["publisher"])
            assertEquals("1999 Sony Music", tags["copyright"])
            assertEquals("Film", tags["genre"])
            val body = server.takeRequest().body.readUtf8()
            assertTrue(body.contains("never the video title"))
            assertTrue(body.contains("max_completion_tokens"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `values not written in the description are dropped`() {
        val server = MockWebServer()
        server.enqueue(
            groqResponse(
                mapper.writeValueAsString(
                    mapOf(
                        "title" to "Invented Song",
                        "album" to "Invented Album",
                        "year" to "1999",
                    )
                )
            )
        )
        server.start()
        try {
            val tags = Lyrics.tagsFromDescription(
                "gsk-test",
                "Some video",
                "Channel",
                "A short description with no song facts.",
                server.url("/chat").toString(),
            )

            assertTrue(tags.isEmpty())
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
                mapper.writeValueAsString(mapOf("title" to "Jodi Song"))
            )
        )
        server.start()
        try {
            val tags = Lyrics.tagsFromDescription(
                "gsk-test",
                "Jodi Song",
                "Channel",
                "Jodi Song is the title track.",
                server.url("/chat").toString(),
            )

            assertEquals("Jodi Song", tags["title"])
            assertEquals(2, server.requestCount)
            assertTrue(server.takeRequest().body.readUtf8().contains("response_format"))
            assertTrue(!server.takeRequest().body.readUtf8().contains("response_format"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a blank key never calls groq`() {
        assertTrue(
            Lyrics.tagsFromDescription("", "title", "channel", "description").isEmpty()
        )
    }
}
