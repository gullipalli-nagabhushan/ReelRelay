package com.reelrelay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FormatsTest {

    private val payload = """
        {
          "title": "Test video",
          "uploader": "Someone",
          "duration": 213,
          "thumbnail": "https://cdn.example/thumb.jpg",
          "webpage_url": "https://youtu.be/abc123",
          "extractor": "youtube",
          "formats": [
            {"format_id": "137", "ext": "mp4", "vcodec": "avc1.640028", "acodec": "none",
             "width": 1920, "height": 1080, "tbr": 4000, "url": "https://media.example/137.mp4"},
            {"format_id": "140", "ext": "m4a", "vcodec": "none", "acodec": "mp4a.40.2",
             "abr": 128, "url": "https://media.example/140.m4a"},
            {"format_id": "18", "ext": "mp4", "vcodec": "avc1.42001E", "acodec": "mp4a.40.2",
             "width": 640, "height": 360, "tbr": 700, "url": "https://media.example/18.mp4"},
            {"format_id": "hls-720", "ext": "mp4", "vcodec": "avc1.4d401f", "acodec": "none",
             "width": 1280, "height": 720, "tbr": 2500,
             "url": "https://media.example/master.m3u8",
             "manifest_url": "https://media.example/master.m3u8"}
          ]
        }
    """.trimIndent()

    private fun summary(json: String = payload): MediaSummary =
        buildSummary(requireNotNull(parseMediaInfo(json)))

    @Test
    fun `preview uses a browser-playable progressive stream`() {
        val preview = summary().preview

        assertNotNull(preview)
        assertEquals("360p MP4", preview?.label)
        assertEquals("https://media.example/18.mp4", preview?.url)
        assertTrue(preview?.headers?.containsKey("User-Agent") == true)
    }

    @Test
    fun `unusual source heights keep standard quality labels`() {
        val json = """
            {
              "title": "Unusual source",
              "extractor": "youtube",
              "formats": [
                {"format_id": "400", "ext": "mp4", "vcodec": "avc1.640033", "acodec": "none",
                 "width": 3600, "height": 2026, "tbr": 40000, "url": "https://media.example/400.mp4"},
                {"format_id": "401", "ext": "mp4", "vcodec": "avc1.640028", "acodec": "none",
                 "width": 1800, "height": 1012, "tbr": 8000, "url": "https://media.example/401.mp4"},
                {"format_id": "140", "ext": "m4a", "vcodec": "none", "acodec": "mp4a.40.2",
                 "abr": 128, "url": "https://media.example/140.m4a"}
              ]
            }
        """.trimIndent()

        val choices = summary(json).choices

        val uhd = choices.first { it.height == 2026 }
        assertEquals("2160p · H.264 · MP4", uhd.label)
        assertTrue(uhd.detail.contains("4K"))

        val fullHd = choices.first { it.height == 1012 }
        assertEquals("1080p · H.264 · MP4", fullHd.label)
        assertTrue(fullHd.detail.contains("Full HD"))

        assertEquals(1440, standardHeight(1350))
        assertEquals(800, standardHeight(800))
    }

    @Test
    fun `square youtube video exposes standard tiers without a portrait badge`() {
        val json = """
            {
              "title": "Baththa Lacrimosa",
              "duration": 147,
              "webpage_url": "https://youtu.be/HrEL8OU0Euo",
              "extractor": "youtube",
              "formats": [
                {"format_id": "602", "ext": "mp4", "vcodec": "vp09.00.10.08", "acodec": "none",
                 "width": 144, "height": 144, "tbr": 200, "url": "https://m/602.mp4"},
                {"format_id": "160", "ext": "mp4", "vcodec": "avc1.4D400B", "acodec": "none",
                 "width": 144, "height": 144, "tbr": 150, "url": "https://m/160.mp4"},
                {"format_id": "269", "ext": "mp4", "vcodec": "avc1.4D400B", "acodec": "none",
                 "width": 144, "height": 144, "tbr": 180, "url": "https://m/269.mp4",
                 "manifest_url": "https://m/269.m3u8"},
                {"format_id": "604", "ext": "mp4", "vcodec": "vp09.00.20.08", "acodec": "none",
                 "width": 240, "height": 240, "tbr": 400, "url": "https://m/604.mp4"},
                {"format_id": "243", "ext": "webm", "vcodec": "vp9", "acodec": "none",
                 "width": 360, "height": 360, "tbr": 700, "url": "https://m/243.webm"},
                {"format_id": "270", "ext": "mp4", "vcodec": "avc1.640020", "acodec": "none",
                 "width": 1080, "height": 1080, "tbr": 4000, "url": "https://m/270.mp4"},
                {"format_id": "616", "ext": "mp4", "vcodec": "vp09.00.40.08", "acodec": "none",
                 "width": 1080, "height": 1080, "tbr": 4500, "format_note": "Premium",
                 "url": "https://m/616.mp4"},
                {"format_id": "140", "ext": "m4a", "vcodec": "none", "acodec": "mp4a.40.2",
                 "abr": 129, "url": "https://m/140.m4a"},
                {"format_id": "251", "ext": "webm", "vcodec": "none", "acodec": "opus",
                 "abr": 140, "url": "https://m/251.webm"},
                {"format_id": "sb0", "ext": "mhtml", "vcodec": "none", "acodec": "none",
                 "width": 180, "height": 180, "url": "https://m/sb0.jpg",
                 "format_note": "storyboard"}
              ]
            }
        """.trimIndent()

        val choices = summary(json).choices
        val video = choices.filter { it.kind == "video" }
        val audio = choices.filter { it.kind == "audio" }

        assertEquals(listOf(1080, 360, 240, 144), video.map { it.height }.distinct())
        assertTrue(video.first().label.startsWith("1080p"))
        assertTrue(video.any { it.label.startsWith("144p") })
        assertTrue(video.none { it.detail.contains("Portrait") })
        assertTrue(video.all { it.label.endsWith("MP4") || it.label.endsWith("WEBM") })

        assertTrue(audio.any { it.label.startsWith("Original audio") })
        assertEquals(6, audio.size)
        assertTrue(choices.none { it.label.contains("storyboard") || it.height == 180 })
    }

    @Test
    fun `1080p H264 is recommended and merges with audio`() {
        val choices = summary().choices

        assertEquals("1080p · H.264 · MP4", choices.first().label)
        assertTrue(choices.first().recommended)
        assertEquals("video", choices.first().kind)
        assertEquals("137+140", choices.first().formatSelector)
        assertEquals("mp4", choices.first().mergeTo)
        assertTrue(choices.first().detail.contains("Full HD"))
        assertTrue(choices.first().detail.contains("H.264 video + AAC audio"))
    }

    @Test
    fun `merged choices carry direct stream sources and sizes`() {
        val merged = summary().choices.first { it.label.startsWith("1080p") }

        assertEquals("137", merged.video?.formatId)
        assertEquals("https://media.example/137.mp4", merged.video?.url)
        assertEquals("140", merged.audio?.formatId)
        assertEquals("https://media.example/140.m4a", merged.audio?.url)
        assertTrue(merged.video?.headers?.containsKey("User-Agent") == true)
        assertTrue(merged.video!!.size > 0L)
    }

    @Test
    fun `progressive choices carry only a video source and keep their file`() {
        val progressive = summary().choices.first { it.label.startsWith("360p") }

        assertEquals("18", progressive.formatSelector)
        assertEquals("https://media.example/18.mp4", progressive.video?.url)
        assertNull(progressive.audio)
        assertNull(progressive.mergeTo)
        assertTrue(progressive.detail.contains("Single file with audio"))
    }

    @Test
    fun `manifest formats remain selectable but fall back to yt-dlp`() {
        val manifest = summary().choices.first { it.label.startsWith("720p") }

        assertEquals("hls-720+140", manifest.formatSelector)
        assertEquals("mp4", manifest.mergeTo)
        assertNull(manifest.video)
    }

    @Test
    fun `audio choices mirror the desktop profiles`() {
        val audio = summary().choices.filter { it.extractAudioFormat != null || it.label.startsWith("Original audio") }

        assertTrue(audio.any { it.label == "Original audio · M4A" })
        assertEquals(
            listOf("MP3 · 320 kbps", "MP3 · 192 kbps", "M4A · AAC 256 kbps", "FLAC · Lossless", "WAV · PCM 16-bit"),
            audio.map { it.label }.filter { it != "Original audio · M4A" },
        )
        assertEquals(listOf(320, 192, 256, 0, 0), audio.filter { it.extractAudioFormat != null }.map { it.extractAudioBitrate })
        assertEquals(listOf("mp3", "mp3", "m4a", "flac", "wav"), audio.filter { it.extractAudioFormat != null }.map { it.extractAudioFormat })
        audio.forEach { assertEquals("https://media.example/140.m4a", it.audio?.url) }
        audio.forEach { assertEquals("audio", it.kind) }
    }

    @Test
    fun `download keys are unique so each row keeps its own badge`() {
        val keys = summary().choices.map { it.downloadKey() }

        assertEquals(keys.size, keys.toSet().size)
    }

    @Test
    fun `up to three codec families are offered per height`() {
        val json = """
            {
              "title": "4K",
              "duration": 60,
              "webpage_url": "https://youtu.be/abc",
              "extractor": "youtube",
              "formats": [
                {"format_id": "v1", "ext": "mp4", "vcodec": "avc1.640033", "acodec": "none", "height": 2160, "width": 3840, "tbr": 20000, "url": "https://m/1.mp4"},
                {"format_id": "v2", "ext": "mp4", "vcodec": "hev1.1.6.L150", "acodec": "none", "height": 2160, "width": 3840, "tbr": 15000, "url": "https://m/2.mp4"},
                {"format_id": "v3", "ext": "mp4", "vcodec": "av01.0.12M.08", "acodec": "none", "height": 2160, "width": 3840, "tbr": 12000, "url": "https://m/3.mp4"},
                {"format_id": "v4", "ext": "webm", "vcodec": "vp9", "acodec": "none", "height": 2160, "width": 3840, "tbr": 10000, "url": "https://m/4.webm"},
                {"format_id": "a1", "ext": "m4a", "vcodec": "none", "acodec": "mp4a.40.2", "abr": 128, "url": "https://m/a1.m4a"},
                {"format_id": "a2", "ext": "webm", "vcodec": "none", "acodec": "opus", "abr": 160, "url": "https://m/a2.webm"}
              ]
            }
        """.trimIndent()

        val labels = summary(json).choices.map { it.label }.filter { it.contains("p · ") }

        assertEquals(3, labels.size)
        assertTrue(labels[0].contains("H.264"))
        assertTrue(labels[1].contains("H.265"))
        assertTrue(labels[2].contains("AV1"))
        assertTrue(labels.none { it.contains("VP9") })
        assertTrue(labels.all { it.contains("4K") || it.startsWith("2160p") })
    }

    @Test
    fun `fps HDR and portrait badges describe the stream`() {
        val json = """
            {
              "title": "Short",
              "duration": 15,
              "webpage_url": "https://www.youtube.com/shorts/abc",
              "extractor": "youtube",
              "formats": [
                {"format_id": "v", "ext": "mp4", "vcodec": "avc1.640028", "acodec": "none",
                 "width": 1080, "height": 1920, "fps": 60, "format_note": "HDR",
                 "tbr": 6000, "url": "https://m/v.mp4"},
                {"format_id": "a", "ext": "m4a", "vcodec": "none", "acodec": "mp4a.40.2",
                 "abr": 128, "url": "https://m/a.m4a"}
              ]
            }
        """.trimIndent()

        val choice = summary(json).choices.first { it.label.startsWith("1080p") }

        assertTrue(choice.detail.contains("HDR"))
        assertTrue(choice.detail.contains("60 fps"))
        assertTrue(choice.detail.contains("Portrait"))
        assertNotNull(choice.video)
    }

    @Test
    fun `instagram reels expose a progressive video and extracted audio`() {
        val json = """
            {
              "title": "Reel",
              "duration": 30,
              "webpage_url": "https://www.instagram.com/reel/ABC/",
              "extractor": "instagram",
              "formats": [
                {"format_id": "http-720", "ext": "mp4", "vcodec": "avc1.4d401f", "acodec": "mp4a.40.2",
                 "width": 720, "height": 1280, "tbr": 1800, "url": "https://scontent.example/reel.mp4",
                 "http_headers": {"Referer": "https://www.instagram.com/", "Cookie": "sessionid=1"}}
              ]
            }
        """.trimIndent()

        val summary = summary(json)
        val video = summary.choices.filter { it.video != null }
        val audio = summary.choices.filter { it.extractAudioFormat != null }

        assertEquals(1, video.size)
        assertEquals("720p · H.264 · MP4", video.first().label)
        assertTrue(video.first().recommended)
        assertNull(video.first().mergeTo)
        assertEquals("http-720", video.first().formatSelector)
        assertTrue(video.first().detail.contains("Portrait"))

        assertEquals(5, audio.size)
        assertTrue(audio.all { it.audio?.url == "https://scontent.example/reel.mp4" })
        assertTrue(audio.all { it.detail.contains("Extracted from the video") })

        val headers = video.first().video!!.headers
        assertEquals("https://www.instagram.com/", headers["Referer"])
        assertEquals("https://www.instagram.com", headers["Origin"])
        assertEquals("sessionid=1", headers["Cookie"])
    }

    @Test
    fun `facebook videos send the platform headers the CDN expects`() {
        val json = """
            {
              "title": "FB video",
              "duration": 42,
              "webpage_url": "https://www.facebook.com/watch/?v=123",
              "extractor": "facebook",
              "formats": [
                {"format_id": "sd", "ext": "mp4", "vcodec": "avc1.4d401e", "acodec": "mp4a.40.2",
                 "width": 640, "height": 360, "tbr": 800, "url": "https://video.example/fb.mp4"}
              ]
            }
        """.trimIndent()

        val summary = summary(json)
        val preview = summary.preview

        assertNotNull(preview)
        assertEquals("https://www.facebook.com/", preview?.headers?.get("Referer"))
        assertEquals("https://www.facebook.com", preview?.headers?.get("Origin"))
        assertEquals("en-US,en;q=0.9", preview?.headers?.get("Accept-Language"))
    }

    @Test
    fun `unknown extractors still get a user agent but no platform referer`() {
        val json = """
            {
              "title": "Site",
              "duration": 10,
              "webpage_url": "https://example.com/v/1",
              "extractor": "generic",
              "formats": [
                {"format_id": "1", "ext": "mp4", "vcodec": "avc1", "acodec": "mp4a",
                 "width": 640, "height": 360, "tbr": 500, "url": "https://example.com/v.mp4"}
              ]
            }
        """.trimIndent()

        val source = summary(json).choices.first { it.video != null }.video!!

        assertTrue(source.headers["User-Agent"]!!.contains("Mozilla"))
        assertFalse(source.headers.containsKey("Referer"))
        assertEquals("https://example.com/v.mp4", source.url)
    }

    @Test
    fun `audio metadata carries the desktop tags`() {
        val meta = summary().audioMeta()

        assertEquals("Test video", meta.title)
        assertEquals("Someone", meta.artist)
        assertEquals("https://youtu.be/abc123", meta.sourceUrl)
        assertEquals(
            mapOf(
                "title" to "Test video",
                "artist" to "Someone",
                "album_artist" to "Someone",
                "comment" to "Source: https://youtu.be/abc123",
                "encoder" to "ReelRelay",
            ),
            meta.tags(),
        )
    }

    @Test
    fun `audio tags drop blank values and flatten whitespace`() {
        val meta = AudioMeta(
            title = "  Line one\n\nLine two  ",
            artist = "   ",
            sourceUrl = "https://example.com/v/1",
        )

        assertEquals("Line one Line two", meta.tags()["title"])
        assertFalse(meta.tags().containsKey("artist"))
        assertFalse(meta.tags().containsKey("album_artist"))
        assertEquals("Source: https://example.com/v/1", meta.tags()["comment"])
    }

    @Test
    fun `youtube cover candidates prefer the large jpeg`() {
        val json = """
            {
              "id": "abc123",
              "title": "Cover",
              "webpage_url": "https://www.youtube.com/watch?v=abc123",
              "extractor": "youtube",
              "thumbnail": "https://i.ytimg.com/vi/abc123/hqdefault.webp",
              "formats": [
                {"format_id": "18", "ext": "mp4", "vcodec": "avc1", "acodec": "mp4a",
                 "width": 640, "height": 360, "tbr": 700, "url": "https://m/18.mp4"}
              ]
            }
        """.trimIndent()

        val summary = summary(json)

        assertEquals("https://i.ytimg.com/vi/abc123/maxresdefault.jpg", summary.coverUrl)
        assertEquals("https://i.ytimg.com/vi/abc123/maxresdefault.jpg", summary.audioMeta().coverUrl)
        assertTrue(summary.coverCandidates.contains("https://i.ytimg.com/vi/abc123/sddefault.jpg"))
        assertEquals("https://i.ytimg.com/vi/abc123/hqdefault.webp", summary.coverCandidates.last())
    }

    @Test
    fun `non-youtube cover candidates use the extractor thumbnail`() {
        val summary = summary(
            """
                {
                  "id": "ABC",
                  "title": "Reel",
                  "webpage_url": "https://www.instagram.com/reel/ABC/",
                  "extractor": "instagram",
                  "thumbnail": "https://scontent.example/cover.jpg",
                  "formats": [
                    {"format_id": "1", "ext": "mp4", "vcodec": "avc1", "acodec": "mp4a",
                     "width": 720, "height": 1280, "tbr": 1800, "url": "https://scontent.example/reel.mp4"}
                  ]
                }
            """.trimIndent(),
        )

        assertEquals(listOf("https://scontent.example/cover.jpg"), summary.coverCandidates)
    }

    @Test
    fun `instagram photo posts expose their original image`() {
        val summary = summary(
            """
                {
                  "id": "DfiCSKZscRa",
                  "title": "Video by baneshwar.mahadev.talegaon",
                  "webpage_url": "https://www.instagram.com/p/DfiCSKZscRa/",
                  "extractor": "instagram",
                  "thumbnails": [
                    {"url": "https://scontent.example/small.jpg", "width": 640, "height": 853},
                    {"url": "https://scontent.example/full.jpg", "width": 3072, "height": 4096}
                  ]
                }
            """.trimIndent(),
        )

        assertTrue(summary.isImagePost)
        assertEquals("Photo by baneshwar.mahadev.talegaon", summary.title)
        assertEquals(1, summary.images.size)
        assertEquals("Photo", summary.images.first().label)
        assertEquals("https://scontent.example/full.jpg", summary.images.first().url)
        assertEquals("3072×4096 JPG", summary.images.first().detail)
        assertEquals("image/jpeg", summary.images.first().mime)
    }

    @Test
    fun `carousel entries become numbered images and video covers`() {
        val summary = summary(
            """
                {
                  "id": "carousel",
                  "title": "Post by creator",
                  "webpage_url": "https://www.instagram.com/p/abc/",
                  "extractor": "instagram",
                  "entries": [
                    {"id": "a", "thumbnail": "https://scontent.example/a.jpg",
                     "thumbnails": [{"url": "https://scontent.example/a.jpg", "width": 1080, "height": 1350}]},
                    {"id": "b", "thumbnail": "https://scontent.example/b.jpg",
                     "thumbnails": [{"url": "https://scontent.example/b.jpg", "width": 1080, "height": 1350}]},
                    {"id": "c", "formats": [
                      {"format_id": "1", "ext": "mp4", "vcodec": "avc1", "acodec": "mp4a",
                       "width": 720, "height": 1280, "tbr": 1800, "url": "https://scontent.example/c.mp4"}],
                     "thumbnail": "https://scontent.example/c.jpg",
                     "thumbnails": [{"url": "https://scontent.example/c.jpg", "width": 720, "height": 1280}]}
                  ]
                }
            """.trimIndent(),
        )

        assertEquals(3, summary.images.size)
        assertEquals(listOf("Image 1", "Image 2", "Cover image"), summary.images.map { it.label })
        assertEquals(listOf("Photo 1 of 3", "Photo 2 of 3", "Cover"), summary.images.map { it.quality })
    }

    @Test
    fun `youtube video with only storyboard formats is not an image post`() {
        val summary = summary(
            """
                {
                  "id": "abc123",
                  "title": "Only storyboards",
                  "webpage_url": "https://youtu.be/abc123?si=test",
                  "extractor": "youtube",
                  "thumbnail": "https://i.ytimg.com/vi/abc123/maxresdefault.jpg",
                  "formats": [
                    {"format_id": "sb0", "ext": "mhtml", "format_note": "storyboard",
                     "url": "https://i.ytimg.com/sb/abc123/storyboard3_L0/M0.jpg"}
                  ]
                }
            """.trimIndent(),
        )

        assertFalse(summary.isImagePost)
        assertTrue(summary.choices.isEmpty())
        assertTrue(summary.images.isEmpty())
        assertFalse(
            parseMediaInfo(
                """
                    {"webpage_url": "https://youtu.be/abc123", "extractor": "youtube",
                     "formats": [{"format_note": "storyboard", "url": "https://i.ytimg.com/sb.jpg"}]}
                """.trimIndent(),
            )!!.hasDownloadableFormats(),
        )
    }

    @Test
    fun `youtube video with real formats still exposes its cover image`() {
        val summary = summary(
            """
                {
                  "id": "abc123",
                  "title": "Cover",
                  "webpage_url": "https://youtu.be/abc123",
                  "extractor": "youtube",
                  "thumbnail": "https://i.ytimg.com/vi/abc123/hqdefault.webp",
                  "formats": [
                    {"format_id": "18", "ext": "mp4", "vcodec": "avc1", "acodec": "mp4a",
                     "width": 640, "height": 360, "tbr": 700, "url": "https://m/18.mp4"}
                  ]
                }
            """.trimIndent(),
        )

        assertFalse(summary.isImagePost)
        assertTrue(summary.choices.isNotEmpty())
        assertEquals(listOf("Cover image"), summary.images.map { it.label })
        assertTrue(
            parseMediaInfo(
                """
                    {"webpage_url": "https://youtu.be/abc123", "extractor": "youtube",
                     "formats": [{"format_id": "18", "ext": "mp4", "vcodec": "avc1",
                      "acodec": "mp4a", "url": "https://m/18.mp4"}]}
                """.trimIndent(),
            )!!.hasDownloadableFormats(),
        )
    }

    @Test
    fun `max height hides larger rows but keeps audio`() {
        val json = """
            {
              "title": "Capped",
              "duration": 60,
              "webpage_url": "https://youtu.be/abc",
              "extractor": "youtube",
              "formats": [
                {"format_id": "v4k", "ext": "mp4", "vcodec": "avc1.640033", "acodec": "none",
                 "height": 2160, "width": 3840, "tbr": 20000, "url": "https://m/4k.mp4"},
                {"format_id": "v1080", "ext": "mp4", "vcodec": "avc1.640028", "acodec": "none",
                 "height": 1080, "width": 1920, "tbr": 4000, "url": "https://m/1080.mp4"},
                {"format_id": "a", "ext": "m4a", "vcodec": "none", "acodec": "mp4a.40.2",
                 "abr": 128, "url": "https://m/a.m4a"}
              ]
            }
        """.trimIndent()

        val capped = buildSummary(requireNotNull(parseMediaInfo(json)), maxHeight = 1080)
        val heights = capped.choices.map { it.height }.filter { it > 0 }

        assertEquals(listOf(1080), heights)
        assertTrue(capped.choices.any { it.extractAudioFormat != null })
    }

    @Test
    fun `unsized thumbnails keep the last candidate as the original`() {
        val summary = summary(
            """
                {
                  "title": "Photo by someone",
                  "webpage_url": "https://www.instagram.com/p/x/",
                  "extractor": "instagram",
                  "thumbnails": [
                    {"url": "https://scontent.example/1.jpg"},
                    {"url": "https://scontent.example/2.jpg"},
                    {"url": "https://scontent.example/3.jpg"}
                  ]
                }
            """.trimIndent(),
        )

        assertEquals("https://scontent.example/3.jpg", summary.images.single().url)
    }

    @Test
    fun `friendly errors explain login-locked posts`() {
        val login = friendlyError("ERROR: [Instagram] ABC: Login required", hasCookies = false)
        assertTrue(login!!.contains("logged-in"))
        assertTrue(login.contains("cookies.txt"))

        val expired = friendlyError("ERROR: Requested content is not available", hasCookies = true)
        assertEquals("ERROR: Requested content is not available", expired)
    }

    @Test
    fun `friendly errors cover rate limits and private posts`() {
        assertTrue(
            friendlyError("HTTP Error 429: Too Many Requests", false)!!.contains("rate limiting"),
        )
        assertTrue(
            friendlyError("This account is private", false)!!.contains("private"),
        )
        assertTrue(
            friendlyError("ERROR: Unsupported URL: https://example.com", false)!!.contains("not supported"),
        )
        assertTrue(
            friendlyError("This live event will begin in 2 hours", false)!!.contains("Live"),
        )
        assertNull(friendlyError("   ", false))
    }

    @Test
    fun `captions prefer manual tracks and expose one entry per language`() {
        val json = """
            {
              "title": "Talk",
              "duration": 120,
              "webpage_url": "https://youtu.be/talk",
              "extractor": "youtube",
              "subtitles": {
                "de": [{"ext": "vtt", "url": "https://c/de.vtt"}],
                "en": [{"ext": "srv1", "url": "https://c/en.srv1"},
                       {"ext": "vtt", "url": "https://c/en.vtt"}]
              },
              "automatic_captions": {
                "en": [{"ext": "json3", "url": "https://c/auto-en.json3"}],
                "fr": [{"ext": "vtt", "url": "https://c/fr.vtt"}],
                "live_chat": [{"ext": "json3", "url": "https://c/chat.json3"}]
              },
              "formats": [
                {"format_id": "18", "ext": "mp4", "vcodec": "avc1", "acodec": "mp4a",
                 "width": 640, "height": 360, "tbr": 700, "url": "https://m/18.mp4"}
              ]
            }
        """.trimIndent()

        val summary = summary(json)
        val codes = summary.captions.map { it.code }

        assertEquals(listOf("en", "de", "fr"), codes)
        assertFalse(summary.captions.first().automatic)
        assertEquals("https://c/en.vtt", summary.captions.first().url)
        assertTrue(summary.captions.last().automatic)
        assertEquals("English", summary.captions.first().name)
        assertEquals("English", summary.caption("en")?.name)
        assertEquals("French", summary.caption("fr")?.name)
    }

    @Test
    fun `base language duplicates collapse to one caption option`() {
        val json = """
            {
              "title": "Talk",
              "duration": 120,
              "webpage_url": "https://youtu.be/talk",
              "extractor": "youtube",
              "subtitles": {
                "en": [{"ext": "vtt", "url": "https://c/en.vtt"}],
                "en-orig": [{"ext": "vtt", "url": "https://c/en-orig.vtt"}],
                "zh-Hans": [{"ext": "vtt", "url": "https://c/zh.vtt"}]
              },
              "automatic_captions": {
                "en": [{"ext": "json3", "url": "https://c/auto-en.json3"}],
                "en-orig": [{"ext": "json3", "url": "https://c/auto-en-orig.json3"}]
              },
              "formats": [
                {"format_id": "18", "ext": "mp4", "vcodec": "avc1", "acodec": "mp4a",
                 "width": 640, "height": 360, "tbr": 700, "url": "https://m/18.mp4"}
              ]
            }
        """.trimIndent()

        val summary = summary(json)

        assertEquals(listOf("en", "zh"), summary.captions.map { it.code })
        assertEquals("https://c/en.vtt", summary.caption("en")?.url)
        assertFalse(summary.caption("en")!!.automatic)
    }

    @Test
    fun `facebook source suffix keeps the base language`() {
        val json = """
            {
              "title": "Reel",
              "duration": 30,
              "webpage_url": "https://www.facebook.com/reel/1",
              "extractor": "facebook",
              "automatic_captions": {
                "hi_FB": [{"ext": "srt", "url": "https://c/hi.srt"}]
              },
              "formats": [
                {"format_id": "hd", "ext": "mp4", "url": "https://m/hd.mp4"}
              ]
            }
        """.trimIndent()

        val summary = summary(json)

        assertEquals(listOf("hi"), summary.captions.map { it.code })
        assertEquals("Hindi", summary.caption("hi")?.name)
        assertEquals("https://c/hi.srt", summary.caption("hi")?.url)
    }

    @Test
    fun `caption selection falls back to the first available track`() {
        val json = """
            {
              "title": "Talk",
              "duration": 120,
              "webpage_url": "https://youtu.be/talk",
              "extractor": "youtube",
              "automatic_captions": {
                "de": [{"ext": "vtt", "url": "https://c/de.vtt"}]
              },
              "formats": [
                {"format_id": "18", "ext": "mp4", "vcodec": "avc1", "acodec": "mp4a",
                 "width": 640, "height": 360, "tbr": 700, "url": "https://m/18.mp4"}
              ]
            }
        """.trimIndent()

        val summary = summary(json)

        assertEquals("de", summary.caption("")?.code)
        assertEquals("de", summary.caption("pt")?.code)
    }

    @Test
    fun `music metadata fills every writable audio tag`() {
        val json = """
            {
              "title": "Song",
              "uploader": "Channel",
              "duration": 200,
              "webpage_url": "https://youtu.be/song",
              "extractor": "youtube",
              "artist": "Real Artist",
              "album": "Record",
              "composer": "Writer",
              "genre": "Pop",
              "release_year": "2023",
              "track_number": "4",
              "disc_number": "1",
              "copyright": "© Label",
              "publisher": "Label",
              "isrc": "USABC1234567",
              "formats": [
                {"format_id": "18", "ext": "mp4", "vcodec": "avc1", "acodec": "mp4a",
                 "width": 640, "height": 360, "tbr": 700, "url": "https://m/18.mp4"}
              ]
            }
        """.trimIndent()

        val meta = summary(json).audioMeta()

        assertEquals("Real Artist", meta.artist)
        assertEquals("Record", meta.tags()["album"])
        assertEquals("Writer", meta.tags()["composer"])
        assertEquals("Pop", meta.tags()["genre"])
        assertEquals("2023", meta.tags()["date"])
        assertEquals("4", meta.tags()["track"])
        assertEquals("1", meta.tags()["disc"])
        assertEquals("© Label", meta.tags()["copyright"])
        assertEquals("Label", meta.tags()["publisher"])
        assertEquals("USABC1234567", meta.tags()["isrc"])
        assertEquals(200, meta.durationSeconds)
    }

    @Test
    fun `audio meta carries lyrics only when the user asked for them`() {
        val meta = summary().audioMeta()

        assertFalse(meta.tags().containsKey("lyrics"))
        assertEquals("", meta.lyrics)
        assertEquals("", meta.syncedLyrics)
    }
}
