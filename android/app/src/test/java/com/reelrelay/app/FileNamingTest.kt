package com.reelrelay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Saved filenames, companion sidecars and per-entry playlist naming. */
class FileNamingTest {

    private fun mainSourceDir(): File {
        val candidates = listOf(
            File("src/main/java/com/reelrelay/app"),
            File("app/src/main/java/com/reelrelay/app"),
            File("android/app/src/main/java/com/reelrelay/app"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Android main sources not found from ${File(".").absolutePath}")
    }

    private fun source(name: String): String = File(mainSourceDir(), name).readText()

    @Test
    fun `pipe credits are stripped from saved filenames`() {
        assertEquals("Song Name", sanitizeFileName("Song Name | Movie | Label"))
        assertEquals("Song Name", sanitizeFileName("  Song Name | Movie  "))
        assertEquals("ReelRelay", sanitizeFileName(" | Movie"))
        assertEquals("ReelRelay", sanitizeFileName("   "))
        assertEquals("ReelRelay", sanitizeFileName("..."))
    }

    @Test
    fun `invalid characters and trailing dots are cleaned`() {
        val cleaned = sanitizeFileName("A/B:C*D?\"E<F>G\\H")

        assertFalse(cleaned.contains("/"))
        assertFalse(cleaned.contains(":"))
        assertFalse(cleaned.contains("*"))
        assertFalse(cleaned.contains("?"))
        assertFalse(cleaned.contains("\""))
        assertFalse(cleaned.contains("<"))
        assertFalse(cleaned.contains(">"))
        assertFalse(cleaned.contains("\\"))
        assertEquals("A_B_C_D__E_F_G_H", cleaned)
        assertEquals("Song", sanitizeFileName("Song..."))
        assertEquals("ReelRelay", sanitizeFileName("Song | Movie".repeat(20).substringBefore("Song")))
    }

    @Test
    fun `long titles are capped and pipes never leak past the base`() {
        val long = sanitizeFileName("Title | " + "a".repeat(300))

        assertEquals("Title", long)
        assertEquals(150, sanitizeFileName("a".repeat(300)).length)
    }

    @Test
    fun `companion sidecars reuse the saved media base name`() {
        val repository = source("DownloadRepository.kt")

        assertTrue(
            repository.contains(
                "val baseName = sanitizeFileName(fileName?.takeIf { it.isNotBlank() } ?: title)"
            )
        )
        assertTrue(repository.contains("val stem = media.nameWithoutExtension"))
        assertTrue(repository.contains("File(workDir, \"${'$'}stem.lrc\")"))
        assertTrue(
            repository.contains(
                "File(workDir, \"${'$'}stem.${'$'}{caption.code}.${'$'}format\")"
            )
        )
        assertTrue(repository.contains("subtitleFormat"))
        assertTrue(repository.contains("if (extras.saveLyrics && meta != null)"))
    }

    @Test
    fun `playlist entries keep their own extracted title`() {
        val viewModel = source("MainViewModel.kt")

        // AI-filled tags can change the audio title, but playlist entries are
        // named from each entry's own extracted summary title.
        assertTrue(viewModel.contains("title = summary.title.ifBlank { meta.title }"))
        assertTrue(viewModel.contains("val summary = buildSummary(info, settings.maxHeight)"))
        assertTrue(viewModel.contains("withAiTags(summary.audioMeta(state.coverShape), state.fillTagsAi)"))
    }
}
