package com.reelrelay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Platform detection, story/format links and preview copy/share URL selection. */
class PlatformsTest {

    private fun summary(json: String): MediaSummary =
        buildSummary(requireNotNull(parseMediaInfo(json)))

    @Test
    fun `instagram and facebook stories resolve to their platforms`() {
        val instagram = parseMediaInfo(
            """
            {
              "title": "Story by creator",
              "duration": 15,
              "webpage_url": "https://www.instagram.com/stories/creator/1234567890/",
              "extractor": "instagram",
              "formats": [{"format_id": "hd", "ext": "mp4", "vcodec": "avc1",
                "acodec": "mp4a", "width": 1080, "height": 1920,
                "url": "https://m/story.mp4"}]
            }
            """.trimIndent(),
        )!!
        assertEquals("instagram", instagram.platform())
        assertTrue(instagram.hasDownloadableFormats())

        val instagramSummary = summary(
            """
            {
              "title": "Story by creator",
              "duration": 15,
              "webpage_url": "https://www.instagram.com/stories/creator/1234567890/",
              "extractor": "instagram",
              "formats": [{"format_id": "hd", "ext": "mp4", "vcodec": "avc1",
                "acodec": "mp4a", "width": 1080, "height": 1920,
                "url": "https://m/story.mp4"}]
            }
            """.trimIndent(),
        )
        assertEquals("Story by creator", instagramSummary.audioMeta().title)
        assertEquals(
            "https://www.instagram.com/stories/creator/1234567890/",
            instagramSummary.audioMeta().sourceUrl,
        )

        val facebook = parseMediaInfo(
            """
            {
              "title": "Story",
              "webpage_url": "https://www.facebook.com/stories/1234567890/",
              "extractor": "facebook",
              "formats": [{"format_id": "hd", "ext": "mp4", "vcodec": "avc1",
                "acodec": "mp4a", "width": 720, "height": 1280,
                "url": "https://m/fb-story.mp4"}]
            }
            """.trimIndent(),
        )!!
        assertEquals("facebook", facebook.platform())
        assertTrue(facebook.hasDownloadableFormats())
    }

    @Test
    fun `youtube shorts and live links are not image-only posts`() {
        for (url in listOf(
            "https://www.youtube.com/shorts/dQw4w9WgXcQ",
            "https://www.youtube.com/live/dQw4w9WgXcQ",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
        )) {
            val info = parseMediaInfo(
                """
                {
                  "title": "Video",
                  "duration": 60,
                  "webpage_url": "$url",
                  "extractor": "youtube",
                  "formats": [{"format_id": "18", "ext": "mp4", "vcodec": "avc1",
                    "acodec": "mp4a", "width": 640, "height": 360,
                    "url": "https://m/18.mp4"}]
                }
                """.trimIndent(),
            )!!
            val built = buildSummary(info)
            assertEquals("youtube", info.platform())
            assertTrue(info.hasDownloadableFormats())
            assertFalse(built.isImagePost)
            assertTrue(built.choices.any { it.kind == "video" })
            assertTrue(built.choices.any { it.kind == "audio" })
        }
    }

    @Test
    fun `share url prefers the loaded preview and falls back to the field`() {
        val built = summary(
            """
            {
              "title": "Story",
              "webpage_url": "https://www.instagram.com/reel/CxYz123/",
              "extractor": "instagram",
              "formats": [{"format_id": "hd", "ext": "mp4", "vcodec": "avc1",
                "acodec": "mp4a", "width": 720, "height": 1280,
                "url": "https://m/reel.mp4"}]
            }
            """.trimIndent(),
        )

        assertEquals(
            "https://www.instagram.com/reel/CxYz123/",
            shareUrlFor(built, "https://www.instagram.com/stories/creator/123/"),
        )
        assertEquals("https://youtu.be/abc", shareUrlFor(null, "  https://youtu.be/abc  "))
        assertNull(parseMediaInfo("""{"title": "No URL"}""")?.platform())
    }
}
