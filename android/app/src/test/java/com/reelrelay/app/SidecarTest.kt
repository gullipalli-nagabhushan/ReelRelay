package com.reelrelay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SidecarTest {

    @Test
    fun `webvtt becomes numbered subrip cues`() {
        val vtt = """
            WEBVTT

            00:00:01.000 --> 00:00:03.500
            Hello <b>world</b>

            00:00:04.000 --> 00:00:06.000
            Second line
        """.trimIndent()

        val srt = SubtitleFetch.toSrt(vtt.toByteArray(), "vtt")

        assertTrue(srt.startsWith("1\n00:00:01,000 --> 00:00:03,500\nHello world"))
        assertTrue(srt.contains("2\n00:00:04,000 --> 00:00:06,000\nSecond line"))
    }

    @Test
    fun `subrip becomes webvtt with dotted timestamps`() {
        val srt = "1\n00:00:01,250 --> 00:00:02,500\nHi\n"

        val vtt = SubtitleFetch.toVtt(srt.toByteArray(), "srt")

        assertTrue(vtt.startsWith("WEBVTT"))
        assertTrue(vtt.contains("00:00:01.250 --> 00:00:02.500"))
    }

    @Test
    fun `youtube json3 events become subrip cues`() {
        val json = """
            {"events": [
              {"tStartMs": 1000, "dDurationMs": 2000,
               "segs": [{"utf8": "Hello "}, {"utf8": "there"}]},
              {"tStartMs": 4000, "dDurationMs": 1000, "segs": [{"utf8": "Again"}]}
            ]}
        """.trimIndent()

        val srt = SubtitleFetch.toSrt(json.toByteArray(), "json3")

        assertTrue(srt.contains("00:00:01,000 --> 00:00:03,000\nHello there"))
        assertTrue(srt.contains("00:00:04,000 --> 00:00:05,000\nAgain"))
    }

    @Test
    fun `empty caption input returns empty output`() {
        assertEquals("", SubtitleFetch.toSrt(ByteArray(0), "vtt"))
        assertEquals("", SubtitleFetch.toVtt(ByteArray(0), "srt"))
    }

    @Test
    fun `lrc timestamps are parsed, sorted and de-duplicated`() {
        val lrc = """
            [ar:Someone]
            [00:12.50]Second
            [00:01.05]First
            [00:12.500]Second
        """.trimIndent()

        val lines = AudioTagger.parseLrc(lrc)

        assertEquals(listOf(1_050L to "First", 12_500L to "Second"), lines)
    }

    @Test
    fun `lrc lines without timestamps are ignored`() {
        assertEquals(emptyList<Pair<Long, String>>(), AudioTagger.parseLrc("just a line"))
    }
}
