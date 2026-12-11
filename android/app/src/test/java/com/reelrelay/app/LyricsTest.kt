package com.reelrelay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsTest {

    @Test
    fun `explicit lyrics heading starts the block`() {
        val description = """
            A song about the coast.

            Lyrics:
            [Verse]
            Waves are calling out my name
            Every morning feels the same
            I keep walking toward the light
            Till the harbour comes in sight

            Follow me on Instagram: @someone
        """.trimIndent()

        val lyrics = Lyrics.fromDescription(description)

        assertTrue(lyrics.contains("Waves are calling out my name"))
        assertTrue(lyrics.contains("Till the harbour comes in sight"))
        assertTrue(lyrics.contains("[Verse]"))
        assertTrue(!lyrics.contains("Follow me"))
    }

    @Test
    fun `section marker alone starts the block`() {
        val description = """
            Official audio for the new single.

            [Chorus]
            Hold the line until the morning
            Hold the line and don't let go
            We are older now but wiser
            And the river still runs slow
        """.trimIndent()

        val lyrics = Lyrics.fromDescription(description)

        assertTrue(lyrics.startsWith("[Chorus]"))
        assertTrue(lyrics.contains("Hold the line until the morning"))
    }

    @Test
    fun `promo text without a heading is not treated as lyrics`() {
        val description = """
            New merch available now
            Listen on Spotify: https://example.com/album
            Follow the artist for updates
        """.trimIndent()

        assertEquals("", Lyrics.fromDescription(description))
    }

    @Test
    fun `very short blocks are rejected`() {
        val description = "Lyrics:\nOne line only"

        assertEquals("", Lyrics.fromDescription(description))
    }

    @Test
    fun `clean lyrics keeps line breaks and caps blank runs`() {
        val result = Lyrics.cleanLyrics("one\n\n\n\n\ntwo\r\n\r\nthree")

        assertEquals("one\n\ntwo\n\nthree", result)
    }
}
