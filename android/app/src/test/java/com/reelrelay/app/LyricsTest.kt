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
    fun `an english translation block is not part of the lyrics`() {
        val description = """
            Lyrics:
            [Verse]
            காதல் என்பது ஒரு பூ
            அது வாடினாலும் மணம் வீசும்
            உன் நினைவுகள் என் உயிரில்
            நீங்காத மழையாகப் பொழியும்

            English Translation:
            Love is a flower
            Even when it wilts, its scent lingers
            Your memories in my life
            Fall as a rain that never leaves
        """.trimIndent()

        val lyrics = Lyrics.fromDescription(description)

        assertTrue(lyrics.contains("காதல்"))
        assertTrue(!lyrics.contains("Love is a flower"))
        assertTrue(!lyrics.contains("English Translation"))
    }

    @Test
    fun `a romanized block is not part of the lyrics`() {
        val description = """
            [Verse]
            ஒரு பூ வாடினாலும்
            மணம் வீசும் என்றும்
            உன் நினைவுகள் என்றும்
            என் உயிரில் வாழும்

            [Romanized]
            oru poo vaadinaalum
            manam veesum endrum
        """.trimIndent()

        val lyrics = Lyrics.fromDescription(description)

        assertTrue(lyrics.contains("மணம்"))
        assertTrue(!lyrics.contains("Romanized"))
        assertTrue(!lyrics.contains("oru poo"))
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

    @Test
    fun `decorated heading skips a language label and stops at a translation`() {
        val description = """
            ⏩⏩ Lyrics ⏪⏪

            Kaadhal Kaditham Lyrics in Tamil :
            காதல் கடிதம் தீட்டவே
            மேகம் எல்லாம் காகிதம் வானின்
            நீலம் கொண்டு வா பேனா மையோ
            தீர்ந்திடும் சந்திரனும் சூரியனும்

            Kaadhal Kaditham Lyrics in English :
            Kaadhal kaditham theettavae megam ellaam kaagitham
            Vaanin neelam konduvaa penaa maiyo theernthidum
            Chandhiranum sooriyanum anjal kaarargal
        """.trimIndent()

        val lyrics = Lyrics.fromDescription(description)

        assertTrue(lyrics.contains("காதல் கடிதம் தீட்டவே"))
        assertTrue(!lyrics.contains("Lyrics in Tamil"))
        assertTrue(!lyrics.contains("Lyrics in English"))
        assertTrue(!lyrics.contains("Vaanin neelam"))
    }

    @Test
    fun `the original script wins over an english block`() {
        val description = """
            English Lyrics:
            Love is a flower
            Even when it wilts its scent remains
            Your memories are in my life
            They fall like a rain that never leaves

            Tamil Lyrics:
            காதல் என்பது ஒரு பூ
            அது வாடினாலும் மணம் வீசும்
            உன் நினைவுகள் என் உயிரில்
            நீங்காத மழையாகப் பொழியும்
        """.trimIndent()

        val lyrics = Lyrics.fromDescription(description)

        assertTrue(lyrics.contains("காதல் என்பது ஒரு பூ"))
        assertTrue(!lyrics.contains("Love is a flower"))
        assertTrue(!lyrics.contains("Tamil Lyrics"))
    }
}
