package com.reelrelay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ImageSizeTest {

    @Test
    fun `png dimensions are read from the IHDR chunk`() {
        assertEquals(1920 to 1080, ImageSize.parse(png(1920, 1080)))
    }

    @Test
    fun `jpeg dimensions are read from the SOF marker`() {
        assertEquals(1280 to 720, ImageSize.parse(jpeg(1280, 720)))
    }

    @Test
    fun `gif dimensions are read from the logical screen`() {
        assertEquals(640 to 480, ImageSize.parse(gif(640, 480)))
    }

    @Test
    fun `lossless webp dimensions are read from the payload`() {
        assertEquals(4000 to 3000, ImageSize.parse(webpLossless(4000, 3000)))
    }

    @Test
    fun `extended webp dimensions are read from the canvas`() {
        assertEquals(2048 to 1536, ImageSize.parse(webpExtended(2048, 1536)))
    }

    @Test
    fun `unknown bytes have no size`() {
        assertNull(ImageSize.parse("not an image".toByteArray()))
    }

    private fun png(width: Int, height: Int): ByteArray =
        byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        ) +
            be32(13) +
            "IHDR".toByteArray() +
            be32(width) +
            be32(height) +
            byteArrayOf(8, 2, 0, 0, 0)

    private fun jpeg(width: Int, height: Int): ByteArray {
        val app0 = byteArrayOf(0xFF.toByte(), 0xE0.toByte()) + be16(16) + ByteArray(14)
        val sof0 = byteArrayOf(0xFF.toByte(), 0xC0.toByte()) +
            be16(17) +
            byteArrayOf(8) +
            be16(height) +
            be16(width) +
            byteArrayOf(3, 1, 0x11, 0, 2, 0x11, 1, 3, 0x11, 1)
        return byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + app0 + sof0 +
            byteArrayOf(0xFF.toByte(), 0xD9.toByte())
    }

    private fun gif(width: Int, height: Int): ByteArray =
        "GIF89a".toByteArray() + le16(width) + le16(height)

    private fun webpLossless(width: Int, height: Int): ByteArray {
        val bits = (width - 1) or ((height - 1) shl 14)
        return "RIFF".toByteArray() +
            le32(22) +
            "WEBP".toByteArray() +
            "VP8L".toByteArray() +
            le32(5) +
            byteArrayOf(0x2F) +
            le32(bits)
    }

    private fun webpExtended(width: Int, height: Int): ByteArray =
        "RIFF".toByteArray() +
            le32(22) +
            "WEBP".toByteArray() +
            "VP8X".toByteArray() +
            le32(10) +
            ByteArray(4) +
            le24(width - 1) +
            le24(height - 1)

    private fun be16(value: Int): ByteArray =
        byteArrayOf((value ushr 8).toByte(), value.toByte())

    private fun be32(value: Int): ByteArray = byteArrayOf(
        (value ushr 24).toByte(),
        (value ushr 16).toByte(),
        (value ushr 8).toByte(),
        value.toByte(),
    )

    private fun le16(value: Int): ByteArray =
        byteArrayOf(value.toByte(), (value ushr 8).toByte())

    private fun le24(value: Int): ByteArray = byteArrayOf(
        value.toByte(),
        (value ushr 8).toByte(),
        (value ushr 16).toByte(),
    )

    private fun le32(value: Int): ByteArray = byteArrayOf(
        value.toByte(),
        (value ushr 8).toByte(),
        (value ushr 16).toByte(),
        (value ushr 24).toByte(),
    )
}
