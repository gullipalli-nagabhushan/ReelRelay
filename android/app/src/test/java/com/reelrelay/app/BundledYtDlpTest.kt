package com.reelrelay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

/**
 * Guards the zipapp in `res/raw/ytdlp` against the version constant that
 * decides whether an installed app replaces an older extracted copy.
 */
class BundledYtDlpTest {

    @Test
    fun `bundled yt-dlp matches the declared version`() {
        val file = bundledZip()
        val version = ZipFile(file).use { zip ->
            val entry = zip.getEntry("yt_dlp/version.py")
                ?: error("yt_dlp/version.py is missing from ${file.path}")
            zip.getInputStream(entry).bufferedReader().use { reader ->
                Regex("__version__\\s*=\\s*'([^']+)'")
                    .find(reader.readText())
                    ?.groupValues
                    ?.get(1)
            }
        }

        assertEquals(BUNDLED_YTDLP_VERSION, version)
    }

    @Test
    fun `bundled yt-dlp is a runnable zipapp`() {
        ZipFile(bundledZip()).use { zip ->
            assertTrue(zip.getEntry("__main__.py") != null)
            assertTrue(zip.getEntry("yt_dlp/YoutubeDL.py") != null)
        }
    }

    private fun bundledZip(): File {
        val candidates = listOf(
            File("src/main/res/raw/ytdlp"),
            File("app/src/main/res/raw/ytdlp"),
            File("android/app/src/main/res/raw/ytdlp"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Bundled yt-dlp not found from ${File(".").absolutePath}")
    }
}
