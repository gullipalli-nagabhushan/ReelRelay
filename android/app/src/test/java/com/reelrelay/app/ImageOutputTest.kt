package com.reelrelay.app

import org.junit.Assert.assertEquals
import org.junit.Test

class ImageOutputTest {

    private fun photo(
        width: Int = 1280,
        height: Int = 720,
        ext: String = "webp",
    ) = ImageChoice(
        index = 0,
        label = "Photo",
        quality = "Photo",
        detail = "Source image",
        url = "https://cdn.example/photo.webp",
        headers = emptyMap(),
        ext = ext,
        mime = "image/webp",
        width = width,
        height = height,
        sizeLabel = "$width×$height",
    )

    @Test
    fun `auto reports the untouched upload`() {
        assertEquals("1280×720 WEBP · original", photo().outputLabel("auto"))
    }

    @Test
    fun `square reports the cropped square`() {
        assertEquals("720×720 JPG · cropped", photo().outputLabel("square"))
    }

    @Test
    fun `portrait reports the cropped 9 by 16 size`() {
        assertEquals("405×720 JPG · cropped", photo().outputLabel("portrait"))
    }

    @Test
    fun `landscape keeps a wide source untouched inside the box`() {
        assertEquals("1280×720 JPG · cropped", photo().outputLabel("landscape"))
    }

    @Test
    fun `a tall source becomes a landscape box`() {
        assertEquals("720×405 JPG · cropped", photo(720, 1280).outputLabel("landscape"))
    }

    @Test
    fun `detail includes the quality and the output size`() {
        assertEquals("Photo · 720×720 JPG · cropped", photo().detailFor("square"))
    }

    @Test
    fun `preview follows the ratio the file will have`() {
        assertEquals(720.0 / 1280.0, photo().previewAspect("auto"), 1e-9)
        assertEquals(1.0, photo().previewAspect("square"), 1e-9)
        assertEquals(16.0 / 9.0, photo().previewAspect("portrait"), 1e-9)
        assertEquals(9.0 / 16.0, photo(720, 1280).previewAspect("landscape"), 1e-9)
    }

    @Test
    fun `carousel slides scale with the screen width`() {
        assertEquals(561, carouselSlideWidthPx(1080, "compact"))
        assertEquals(756, carouselSlideWidthPx(1080, "comfortable"))
        assertEquals(928, carouselSlideWidthPx(1080, "wide"))
        assertEquals(8, carouselSlideWidthPx(10, "wide"))
    }

    @Test
    fun `preview height keeps the same aspect`() {
        assertEquals(1920, previewHeightPx(1080, 16.0 / 9.0))
        assertEquals(540, previewHeightPx(960, 9.0 / 16.0))
    }
}
