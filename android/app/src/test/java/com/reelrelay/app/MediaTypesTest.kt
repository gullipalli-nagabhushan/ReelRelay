package com.reelrelay.app

import org.junit.Assert.assertEquals
import org.junit.Test

class MediaTypesTest {

    @Test
    fun `lrc is not published as plain text`() {
        // MediaStore appends ".txt" when a display name ending in ".lrc" is
        // stored with text/plain, which produced "Song.lrc.txt" in Downloads.
        assertEquals("application/octet-stream", mediaMimeType("Song.lrc"))
    }

    @Test
    fun `subtitle sidecars keep their exact extension`() {
        assertEquals("application/x-subrip", mediaMimeType("Song.srt"))
        assertEquals("text/vtt", mediaMimeType("Song.vtt"))
    }

    @Test
    fun `audio, video and images keep their usual types`() {
        assertEquals("audio/mpeg", mediaMimeType("Song.mp3"))
        assertEquals("video/mp4", mediaMimeType("Clip.mp4"))
        assertEquals("image/jpeg", mediaMimeType("Cover.JPG"))
    }

    @Test
    fun `unknown and extensionless files use a generic type`() {
        assertEquals("application/octet-stream", mediaMimeType("notes"))
        assertEquals("application/octet-stream", mediaMimeType("archive.bin"))
    }
}
