package com.reelrelay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Inline found/not-found and filled-field tags on the audio switches. */
class StatusTagsTest {

    private fun rootDir(): File {
        val candidates = listOf(
            File("src/main"),
            File("app/src/main"),
            File("android/app/src/main"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Android main sources not found from ${File(".").absolutePath}")
    }

    private fun source(name: String): String =
        File(rootDir(), "java/com/reelrelay/app/$name").readText()
            .replace("\r\n", "\n")

    private fun resource(path: String): String =
        File(rootDir(), "res/$path").readText().replace("\r\n", "\n")

    @Test
    fun `filled tag fields list only values that would change`() {
        val meta = AudioMeta(
            title = "Video title",
            artist = "Channel",
            sourceUrl = "https://youtu.be/song",
            album = "",
            composer = "",
        )
        val tags = mapOf(
            "title" to "Video title",
            "artist" to "Real Artist",
            "album" to "Jodi",
            "composer" to "A.R. Rahman",
            "year" to " ",
        )

        assertEquals(
            listOf("artist", "album", "composer"),
            meta.filledTagFields(tags),
        )

        val filled = meta.withTagValues(tags)
        assertEquals("Real Artist", filled.artist)
        assertEquals("Jodi", filled.album)
        assertEquals("A.R. Rahman", filled.composer)
        assertEquals("", filled.year)
    }

    @Test
    fun `view model looks up lyrics status and filled tags off the main thread`() {
        val viewModel = source("MainViewModel.kt")

        assertTrue(viewModel.contains("enum class LyricsLookupStatus"))
        assertTrue(viewModel.contains("val lyricsStatus: LyricsLookupStatus"))
        assertTrue(viewModel.contains("val filledTagFields: List<String>"))
        assertTrue(viewModel.contains("lyricsLookupJob = viewModelScope.launch"))
        assertTrue(viewModel.contains("tagsLookupJob = viewModelScope.launch"))
        assertTrue(
            viewModel.contains(
                "withContext(Dispatchers.IO) { resolveAudioLyrics(meta) }",
            ),
        )
        assertTrue(viewModel.contains("Lyrics.tagsFromDescription("))
        assertTrue(viewModel.contains("filledTagFields = fields"))
        assertTrue(
            viewModel.contains(
                "fun setSaveLyrics(enabled: Boolean) {\n" +
                    "        if (enabled == _state.value.saveLyrics) return\n" +
                    "        _state.update { it.copy(saveLyrics = enabled) }\n" +
                    "        refreshLyricsStatus()",
            ),
        )
        assertTrue(
            viewModel.contains(
                "fun setFillTagsAi(enabled: Boolean) {\n" +
                    "        if (enabled == _state.value.fillTagsAi) return\n" +
                    "        _state.update { it.copy(fillTagsAi = enabled) }\n" +
                    "        refreshFilledTags()",
            ),
        )
    }

    @Test
    fun `audio switches render inline status tags beside their labels`() {
        val activity = source("MainActivity.kt")
        val tagText = source("StatusTagText.kt")
        val strings = resource("values/strings.xml")
        val layout = resource("layout/activity_main.xml")

        assertTrue(activity.contains("switchLabelWithTags("))
        assertTrue(activity.contains("R.string.lyrics_toggle"))
        assertTrue(activity.contains("R.string.ai_tags_toggle"))
        assertTrue(activity.contains("state.lyricsStatus"))
        assertTrue(activity.contains("state.filledTagFields"))
        assertTrue(activity.contains("StatusTagSpec(it, StatusTagKind.FIELD)"))

        assertTrue(tagText.contains("ReplacementSpan"))
        assertTrue(tagText.contains("SpannableStringBuilder"))
        assertTrue(tagText.contains("StatusTagKind.FOUND"))
        assertTrue(tagText.contains("StatusTagKind.MISSING"))

        for (marker in listOf(
            "name=\"lyrics_toggle\">Get lyrics<",
            "name=\"ai_tags_toggle\">Fill Tags<",
            "name=\"lyrics_found\">found<",
            "name=\"lyrics_not_found\">not found<",
            "name=\"lyrics_checking\">checking...<",
        )) {
            assertTrue(marker, strings.contains(marker))
        }

        assertTrue(layout.contains("android:id=\"@+id/saveLyricsSwitch\""))
        assertTrue(layout.contains("android:id=\"@+id/fillTagsSwitch\""))
    }
}
