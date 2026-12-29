package com.reelrelay.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Guards blocking network/disk/MediaStore work off the Android main thread. */
class AsyncBoundaryTest {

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

    private fun mainFiles(): List<File> =
        mainSourceDir().listFiles { file -> file.isFile && file.extension == "kt" }
            ?.sortedBy { it.name }
            .orEmpty()

    @Test
    fun `network and disk work runs on Dispatchers IO`() {
        for (name in listOf(
            "DownloadRepository.kt",
            "MainViewModel.kt",
            "CoverArt.kt",
            "ImageDownloader.kt",
            "ImageSize.kt",
            "LoginActivity.kt",
            "SettingsActivity.kt",
        )) {
            assertTrue(name, source(name).contains("withContext(Dispatchers.IO)"))
        }
    }

    @Test
    fun `view model launches long work in a coroutine scope`() {
        val viewModel = source("MainViewModel.kt")

        assertTrue(viewModel.contains("viewModelScope.launch"))
        assertTrue(viewModel.contains("downloadJob = viewModelScope.launch"))
        assertTrue(viewModel.contains("groqJob = viewModelScope.launch"))
        assertTrue(viewModel.contains("withContext(Dispatchers.IO)"))
        assertTrue(viewModel.contains("Lyrics.tagsFromDescription("))
        assertTrue(viewModel.contains("MediaPublisher.publish(app, file)"))
        assertTrue(viewModel.contains("repository.download("))
    }

    @Test
    fun `lyrics downloads images and playback helpers are off the main thread`() {
        val repository = source("DownloadRepository.kt")
        assertTrue(repository.contains("suspend fun download("))
        assertTrue(repository.contains("): DownloadResult = withContext(Dispatchers.IO)"))
        assertTrue(repository.contains("suspend fun extractInfo("))
        assertTrue(repository.contains("suspend fun listPlaylist("))
        assertTrue(repository.contains("withContext(Dispatchers.IO)"))

        val imageDownloader = source("ImageDownloader.kt")
        assertTrue(imageDownloader.contains("withContext(Dispatchers.IO)"))

        val coverArt = source("CoverArt.kt")
        assertTrue(coverArt.contains("withContext(Dispatchers.IO)"))

        val login = source("LoginActivity.kt")
        assertTrue(login.contains("withContext(Dispatchers.IO)"))
    }

    @Test
    fun `main sources never block the main thread with runBlocking`() {
        val files = mainFiles()
        assertTrue(files.isNotEmpty())
        for (file in files) {
            assertFalse(file.name, file.readText().contains("runBlocking"))
        }
    }
}
