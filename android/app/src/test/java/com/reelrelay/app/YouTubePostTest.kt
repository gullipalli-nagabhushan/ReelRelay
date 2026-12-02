package com.reelrelay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YouTubePostTest {

    private val postId = "UgkTest1234567890"
    private val postUrl = "https://www.youtube.com/post/$postId"

    private val multiImageHtml = """
        <html><script>
        var ytInitialData = {
          "contents": {
            "backstagePostRenderer": {
              "postId": "$postId",
              "authorText": {"runs": [{"text": "Test channel"}]},
              "contentText": {"runs": [{"text": "Hello post"}]},
              "backstageAttachment": {
                "postMultiImageRenderer": {
                  "images": [
                    {"backstageImageRenderer": {"image": {"thumbnails": [
                      {"url": "https://yt3.ggpht.com/first=s640-c-fcrop64=1,abc-rw", "width": 640, "height": 640},
                      {"url": "https://yt3.ggpht.com/first=s1080-c-fcrop64=1,abc-rw", "width": 1080, "height": 1080}
                    ]}}},
                    {"backstageImageRenderer": {"image": {"thumbnails": [
                      {"url": "//yt3.ggpht.com/second=s512", "width": 512, "height": 512}
                    ]}}}
                  ]
                }
              }
            }
          }
        };
        </script></html>
    """.trimIndent()

    @Test
    fun `recognizes post links but not watch links`() {
        assertEquals(
            "UgkxW21ZwTK2dcyqloP11ljVXGBCLnHW4I5g",
            YouTubePost.postId(
                "https://youtube.com/post/UgkxW21ZwTK2dcyqloP11ljVXGBCLnHW4I5g?si=abc"
            ),
        )
        assertNull(YouTubePost.postId("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertNull(YouTubePost.postId("https://www.youtube.com/@someone"))
    }

    @Test
    fun `parses a multi image post and keeps the original upload`() {
        val post = YouTubePost.parse(multiImageHtml, "fallback")

        assertNotNull(post)
        assertEquals(postId, post!!.id)
        assertEquals("Test channel", post.author)
        assertEquals("Hello post", post.text)
        assertEquals(2, post.images.size)
        assertEquals("https://yt3.ggpht.com/first=s0", post.images[0].url)
        assertEquals(1080, post.images[0].width)
        assertEquals("https://yt3.ggpht.com/second=s0", post.images[1].url)
    }

    @Test
    fun `turns a post into the same image catalogue as a carousel`() {
        val post = YouTubePost.parse(multiImageHtml, "fallback")!!
        val info = YouTubePost.buildInfo(post, postUrl)
        val summary = buildSummary(info)

        assertTrue(summary.isImagePost)
        assertEquals("Hello post", summary.title)
        assertEquals("Test channel", summary.uploader)
        assertEquals(2, summary.images.size)
        assertEquals("Image 1", summary.images[0].label)
        assertEquals("Image 2", summary.images[1].label)
        assertEquals("https://yt3.ggpht.com/first=s0", summary.images[0].url)
        assertEquals(0, summary.images[0].width)
        assertEquals("Original size", summary.images[0].sizeLabel)
    }

    @Test
    fun `finds an attached video id`() {
        val html = """
            <html><script>
            var ytInitialData = {
              "contents": {
                "backstagePostRenderer": {
                  "postId": "$postId",
                  "authorText": {"runs": [{"text": "Test channel"}]},
                  "contentText": {"runs": [{"text": "A video post"}]},
                  "backstageAttachment": {"videoRenderer": {"videoId": "dQw4w9WgXcQ"}}
                }
              }
            };
            </script></html>
        """.trimIndent()

        val post = YouTubePost.parse(html, "fallback")

        assertNotNull(post)
        assertEquals("dQw4w9WgXcQ", post!!.videoId)
        assertTrue(post.images.isEmpty())
    }
}
