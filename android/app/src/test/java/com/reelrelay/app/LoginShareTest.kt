package com.reelrelay.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The in-app login WebView keeps YouTube's share action usable with Copy link. */
class LoginShareTest {

    private fun mainSourceDir(): File {
        val candidates = listOf(
            File("src/main/java/com/reelrelay/app"),
            File("app/src/main/java/com/reelrelay/app"),
            File("android/app/src/main/java/com/reelrelay/app"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Android main sources not found from ${File(".").absolutePath}")
    }

    private fun loginSource(): String =
        File(mainSourceDir(), "LoginActivity.kt").readText()

    private fun loginLayout(): File {
        val candidates = listOf(
            File("src/main/res/layout/activity_login.xml"),
            File("app/src/main/res/layout/activity_login.xml"),
            File("android/app/src/main/res/layout/activity_login.xml"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Android login layout not found from ${File(".").absolutePath}")
    }

    @Test
    fun `login webview share action offers copy link and share`() {
        val source = loginSource()

        assertTrue(source.contains("addJavascriptInterface(LoginShareBridge(), \"ReelRelayLogin\")"))
        assertTrue(source.contains("installShareBridge()"))
        assertTrue(source.contains("override fun onPageFinished("))
        assertTrue(source.contains("@JavascriptInterface"))
        assertTrue(source.contains("Navigator.prototype, 'share'"))
        assertTrue(source.contains("Navigator.prototype, 'canShare'"))
        assertTrue(source.contains("clipboard.writeText"))
        assertTrue(source.contains("bridge.share(p.title, p.text, p.url)"))
        assertTrue(source.contains("MaterialAlertDialogBuilder(this)"))
        assertTrue(source.contains("R.string.copy_link"))
        assertTrue(source.contains("R.string.share_link_chooser"))
        assertTrue(source.contains("ClipData.newPlainText"))
        assertTrue(source.contains("Intent.ACTION_SEND"))
        assertTrue(source.contains("setItems(options)"))
    }

    @Test
    fun `login header stays compact with save top-right and back as close`() {
        val source = loginSource()
        val layout = loginLayout().readText()

        assertTrue(source.contains("binding.backLogin.setOnClickListener { finish() }"))
        assertTrue(source.contains("binding.saveCookies.text = getString(R.string.login_saved_button)"))
        assertTrue(source.contains("setResult(RESULT_OK)"))
        assertTrue(layout.contains("android:id=\"@+id/backLogin\""))
        assertTrue(layout.contains("android:id=\"@+id/loginTitle\""))
        assertTrue(layout.contains("android:id=\"@+id/saveCookies\""))
        assertFalse(layout.contains("closeLogin"))
        assertFalse(layout.contains("loginHelp"))
        assertFalse(layout.contains("loginFooter"))
    }
}
