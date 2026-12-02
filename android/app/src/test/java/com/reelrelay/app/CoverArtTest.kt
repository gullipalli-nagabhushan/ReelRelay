package com.reelrelay.app

import org.junit.Assert.assertEquals
import org.junit.Test

class CoverArtTest {

    @Test
    fun `landscape thumbnail is cropped to its centre square`() {
        // A 1280x720 YouTube thumbnail with pillarboxed vertical artwork.
        assertEquals(Triple(280, 0, 720), centreSquare(1280, 720))
    }

    @Test
    fun `portrait image is cropped to its centre square`() {
        assertEquals(Triple(0, 280, 720), centreSquare(720, 1280))
    }

    @Test
    fun `square image is left whole`() {
        assertEquals(Triple(0, 0, 720), centreSquare(720, 720))
    }

    @Test
    fun `auto follows a wide source`() {
        assertEquals("landscape", resolveCoverShape("auto", 1280, 720))
    }

    @Test
    fun `auto follows a tall source`() {
        assertEquals("portrait", resolveCoverShape("auto", 720, 1280))
    }

    @Test
    fun `auto keeps nearly square artwork square`() {
        assertEquals("square", resolveCoverShape("auto", 1000, 1000))
    }

    @Test
    fun `landscape crop keeps the whole wide image`() {
        assertEquals(CropRect(0, 0, 1280, 720), centreCrop(1280, 720, "landscape"))
    }

    @Test
    fun `portrait crop of a wide image keeps a centred vertical slice`() {
        assertEquals(CropRect(437, 0, 405, 720), centreCrop(1280, 720, "portrait"))
    }

    @Test
    fun `landscape crop of a tall image keeps a centred horizontal band`() {
        assertEquals(CropRect(0, 437, 720, 405), centreCrop(720, 1280, "landscape"))
    }

    @Test
    fun `square crop still centres the short side`() {
        assertEquals(CropRect(280, 0, 720, 720), centreCrop(1280, 720, "square"))
    }
}
