package com.reelrelay.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageCropperTest {

    @Test
    fun `auto keeps the original photo`() {
        assertFalse(ImageCropper.isShape("auto"))
    }

    @Test
    fun `concrete shapes are cropped`() {
        assertTrue(ImageCropper.isShape("landscape"))
        assertTrue(ImageCropper.isShape("portrait"))
        assertTrue(ImageCropper.isShape("square"))
    }

    @Test
    fun `unknown shapes are ignored`() {
        assertFalse(ImageCropper.isShape("panorama"))
    }
}
