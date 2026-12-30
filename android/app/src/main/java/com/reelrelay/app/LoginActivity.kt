package com.reelrelay.app

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.reelrelay.app.databinding.ActivityLoginBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * In-app browser for Instagram, Facebook and YouTube sign-in.
 *
 * WebView cookies are captured after the user taps Save, converted to the
 * Netscape jar yt-dlp expects and stored in app-private storage. Saving keeps
 * the page open and only switches the button to "Saved"; closing the page then
 * returns RESULT_OK so Settings can refresh its session status. No password is
 * ever read by the app; only the resulting session cookies leave the WebView.
 */
class LoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLoginBinding
    private lateinit var platform: String
    private var saved = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        platform = intent.getStringExtra(EXTRA_PLATFORM) ?: PLATFORM_INSTAGRAM
        binding.loginTitle.setText(
            when (platform) {
                PLATFORM_FACEBOOK -> R.string.login_title_facebook
                PLATFORM_YOUTUBE -> R.string.login_title_youtube
                else -> R.string.login_title_instagram
            }
        )
        val start = when (platform) {
            PLATFORM_FACEBOOK -> "https://www.facebook.com/login/"
            PLATFORM_YOUTUBE ->
                "https://accounts.google.com/ServiceLogin?service=youtube" +
                    "&continue=https%3A%2F%2Fwww.youtube.com%2F"
            else -> "https://www.instagram.com/accounts/login/"
        }

        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(binding.loginWebView, true)

        binding.loginWebView.apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.userAgentString = DEFAULT_USER_AGENT
            settings.setSupportMultipleWindows(false)
            addJavascriptInterface(LoginShareBridge(), "ReelRelayLogin")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    installShareBridge()
                }
            }
            loadUrl(start)
        }

        binding.backLogin.setOnClickListener { finish() }
        binding.saveCookies.setOnClickListener { saveCookies() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.loginWebView.canGoBack()) {
                    binding.loginWebView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun saveCookies() {
        if (saved) return
        val manager = CookieManager.getInstance()
        manager.flush()
        val captured = LinkedHashMap<String, SessionCookie>()
        for (url in cookieUrls()) {
            val header = runCatching { manager.getCookie(url) }.getOrNull().orEmpty()
            if (header.isBlank()) continue
            val domain = runCatching { Uri.parse(url).host }.getOrNull().orEmpty()
            if (domain.isBlank()) continue
            header.split(';').forEach { pair ->
                val trimmed = pair.trim()
                val separator = trimmed.indexOf('=')
                if (separator <= 0) return@forEach
                val name = trimmed.substring(0, separator).trim()
                val value = trimmed.substring(separator + 1).trim()
                if (name.isBlank()) return@forEach
                captured["$domain\t$name"] = SessionCookie(domain, name, value)
            }
        }
        if (captured.isEmpty()) {
            Toast.makeText(this, R.string.login_no_cookies, Toast.LENGTH_LONG).show()
            return
        }

        binding.saveCookies.isEnabled = false
        lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    CookieStore.saveCookies(this@LoginActivity, platform, captured.values)
                }.getOrDefault(0)
            }
            if (saved <= 0) {
                binding.saveCookies.isEnabled = true
                Toast.makeText(this@LoginActivity, R.string.login_no_cookies, Toast.LENGTH_LONG)
                    .show()
                return@launch
            }
            this@LoginActivity.saved = true
            binding.saveCookies.text = getString(R.string.login_saved_button)
            setResult(RESULT_OK)
        }
    }

    /**
     * Lets a site's own share action (including YouTube's in the login page)
     * offer **Copy link** and the Android share sheet, and makes clipboard
     * writes work when the WebView rejects the Clipboard API. The site's page
     * layout and cookies are untouched.
     */
    private fun installShareBridge() {
        val script = """
            (function() {
              if (window.__reelRelayShareBridge) return;
              window.__reelRelayShareBridge = true;
              var bridge = window.ReelRelayLogin;
              if (!bridge) return;
              function payload(data) {
                data = data || {};
                return {
                  title: String(data.title || ''),
                  text: String(data.text || ''),
                  url: String(data.url || '')
                };
              }
              try {
                Object.defineProperty(Navigator.prototype, 'share', {
                  configurable: true,
                  value: function(data) {
                    var p = payload(data);
                    try { bridge.share(p.title, p.text, p.url); } catch (e) {}
                    return Promise.resolve();
                  }
                });
              } catch (e) {}
              try {
                Object.defineProperty(Navigator.prototype, 'canShare', {
                  configurable: true,
                  value: function() { return true; }
                });
              } catch (e) {}
              try {
                var clipboard = navigator.clipboard;
                if (!clipboard) {
                  Object.defineProperty(Navigator.prototype, 'clipboard', {
                    configurable: true,
                    get: function() {
                      return {
                        writeText: function(text) {
                          bridge.copy(String(text || ''));
                          return Promise.resolve();
                        }
                      };
                    }
                  });
                } else if (clipboard.writeText) {
                  var original = clipboard.writeText.bind(clipboard);
                  clipboard.writeText = function(text) {
                    var value = String(text || '');
                    return original(value).catch(function() { bridge.copy(value); });
                  };
                }
              } catch (e) {}
            })();
        """.trimIndent()
        binding.loginWebView.evaluateJavascript(script, null)
    }

    /** Bridge methods arrive off the UI thread; all UI runs on the main thread. */
    private inner class LoginShareBridge {
        @JavascriptInterface
        fun copy(text: String?) {
            val value = text?.trim().orEmpty()
            if (value.isEmpty()) return
            runOnUiThread { copyLink(value) }
        }

        @JavascriptInterface
        fun share(title: String?, text: String?, url: String?) {
            val cleanTitle = title?.trim().orEmpty()
            val cleanText = text?.trim().orEmpty()
            val cleanUrl = url?.trim().orEmpty()
            if (cleanTitle.isEmpty() && cleanText.isEmpty() && cleanUrl.isEmpty()) return
            runOnUiThread { showShareOptions(cleanTitle, cleanText, cleanUrl) }
        }
    }

    private fun copyLink(value: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(
            ClipData.newPlainText(getString(R.string.share_link_label), value)
        )
        Toast.makeText(this, R.string.link_copied, Toast.LENGTH_SHORT).show()
    }

    private fun showShareOptions(title: String, text: String, url: String) {
        val primary = url.ifBlank { text }
        if (primary.isBlank()) return
        val shareText = when {
            url.isNotBlank() && text.isNotBlank() && text != url -> "$text\n$url"
            else -> primary
        }
        val options = arrayOf(getString(R.string.copy_link), getString(R.string.share))
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.share_link_chooser)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> copyLink(primary)
                    else -> {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, shareText)
                            if (title.isNotBlank()) putExtra(Intent.EXTRA_SUBJECT, title)
                        }
                        startActivity(
                            Intent.createChooser(send, getString(R.string.share_link_chooser))
                        )
                    }
                }
            }
            .show()
    }

    /** Domains that actually serve media for the chosen platform. */
    private fun cookieUrls(): List<String> = when (platform) {
        PLATFORM_FACEBOOK -> listOf(
            "https://www.facebook.com/",
            "https://web.facebook.com/",
            "https://m.facebook.com/",
            "https://mbasic.facebook.com/",
            "https://fb.watch/",
        )
        PLATFORM_YOUTUBE -> listOf(
            "https://www.youtube.com/",
            "https://m.youtube.com/",
            "https://music.youtube.com/",
            "https://youtu.be/",
            "https://accounts.google.com/",
            "https://www.google.com/",
        )
        else -> listOf(
            "https://www.instagram.com/",
            "https://i.instagram.com/",
            "https://graph.instagram.com/",
        )
    }

    override fun onPause() {
        binding.loginWebView.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        binding.loginWebView.onResume()
    }

    override fun onDestroy() {
        binding.loginWebView.apply {
            loadUrl("about:blank")
            stopLoading()
            (parent as? ViewGroup)?.removeView(this)
            destroy()
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PLATFORM = "platform"
        const val PLATFORM_INSTAGRAM = "instagram"
        const val PLATFORM_FACEBOOK = "facebook"
        const val PLATFORM_YOUTUBE = "youtube"
    }
}
