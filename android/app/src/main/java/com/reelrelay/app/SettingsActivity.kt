package com.reelrelay.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.reelrelay.app.databinding.ActivitySettingsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * On-device equivalent of the desktop `.env`, plus session capture.
 *
 * Every option applies to the next preview or download; values are persisted
 * immediately so backing out never loses a choice.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private var settings = DownloadSettings()

    private val heightOptions = listOf(
        "8K · 4320p" to 4320,
        "4K · 2160p" to 2160,
        "2K · 1440p" to 1440,
        "Full HD · 1080p" to 1080,
        "HD · 720p" to 720,
        "SD · 480p" to 480,
        "360p" to 360,
        "240p" to 240,
        "144p" to 144,
    )
    private val parallelOptions = listOf(
        "On · parallel ranged download" to true,
        "Off · single yt-dlp connection" to false,
    )
    private val connectionOptions = listOf(1, 2, 4, 6, 8, 12, 16, 24, 32)
        .map { "$it connections" to it }
    private val segmentMinOptions = listOf(1, 2, 3, 4, 5, 8)
        .map { "$it MiB" to it }
    private val segmentMaxOptions = listOf(2, 4, 6, 8, 10, 12, 16)
        .map { "$it MiB" to it }

    private val openCookies =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importCookies(uri)
        }

    private val login =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                refreshCookies()
                toast(getString(R.string.login_saved))
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.settingsRoot) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        settings = SettingsStore.load(this)
        bindDropdowns()
        bindGroq()
        bindSession()

        binding.backButton.setOnClickListener { finish() }
        binding.doneButton.setOnClickListener { finish() }
    }

    private fun bindDropdowns() {
        setup(binding.heightInput, heightOptions, settings.maxHeight) { value ->
            update(settings.copy(maxHeight = value))
        }
        setup(binding.parallelInput, parallelOptions, settings.parallelDownloads) { value ->
            update(settings.copy(parallelDownloads = value))
        }
        setup(binding.connectionsInput, connectionOptions, settings.connections) { value ->
            update(settings.copy(connections = value))
        }
        setup(binding.segmentMinInput, segmentMinOptions, settings.segmentMinMb) { value ->
            update(settings.copy(segmentMinMb = value))
        }
        setup(binding.segmentMaxInput, segmentMaxOptions, settings.segmentMaxMb) { value ->
            update(settings.copy(segmentMaxMb = value))
        }
        refreshTexts()
    }

    /**
     * Persists a pick and re-renders every dropdown, because sanitising may
     * raise the largest segment to the new floor.
     */
    private fun update(next: DownloadSettings) {
        settings = next.sanitized()
        SettingsStore.save(this, settings)
        refreshTexts()
        showStatus(getString(R.string.settings_saved))
    }

    private fun refreshTexts() {
        setText(binding.heightInput, heightOptions, settings.maxHeight)
        setText(binding.parallelInput, parallelOptions, settings.parallelDownloads)
        setText(binding.connectionsInput, connectionOptions, settings.connections)
        setText(binding.segmentMinInput, segmentMinOptions, settings.segmentMinMb)
        setText(binding.segmentMaxInput, segmentMaxOptions, settings.segmentMaxMb)
    }

    private fun <T> setup(
        input: MaterialAutoCompleteTextView,
        options: List<Pair<String, T>>,
        selected: T,
        onPick: (T) -> Unit,
    ) {
        input.setAdapter(
            ArrayAdapter(this, android.R.layout.simple_list_item_1, options.map { it.first })
        )
        setText(input, options, selected)
        input.setOnItemClickListener { _, _, position, _ ->
            options.getOrNull(position)?.let { onPick(it.second) }
        }
    }

    private fun <T> setText(
        input: MaterialAutoCompleteTextView,
        options: List<Pair<String, T>>,
        selected: T,
    ) {
        val label = (options.firstOrNull { it.second == selected } ?: options.first()).first
        if (input.text?.toString() != label) input.setText(label, false)
    }

    private fun bindGroq() {
        val saved = SettingsStore.groqKey(this)
        if (!saved.isNullOrBlank()) {
            binding.groqInput.setText(saved)
            showGroqStatus("A key is saved on this device.")
        }
        binding.groqSave.setOnClickListener {
            val key = binding.groqInput.text?.toString().orEmpty().trim()
            if (key.isBlank()) {
                showGroqStatus(getString(R.string.settings_groq_missing))
                return@setOnClickListener
            }
            SettingsStore.saveGroqKey(this, key)
            showGroqStatus(getString(R.string.settings_groq_saved))
        }
        binding.groqClear.setOnClickListener {
            SettingsStore.clearGroqKey(this)
            binding.groqInput.setText("")
            showGroqStatus(getString(R.string.settings_groq_cleared))
        }
    }

    private fun showGroqStatus(message: String) {
        binding.groqStatus.text = message
        binding.groqStatus.isVisible = message.isNotBlank()
    }

    private fun bindSession() {
        refreshCookies()
        binding.loginInstagram.setOnClickListener {
            startLogin(LoginActivity.PLATFORM_INSTAGRAM)
        }
        binding.loginFacebook.setOnClickListener {
            startLogin(LoginActivity.PLATFORM_FACEBOOK)
        }
        binding.cookiesImport.setOnClickListener {
            openCookies.launch(arrayOf("text/plain", "text/*", "application/octet-stream", "*/*"))
        }
        binding.cookiesClear.setOnClickListener {
            CookieStore.clear(this)
            refreshCookies()
            toast(getString(R.string.settings_cookies_cleared))
        }
    }

    private fun startLogin(platform: String) {
        login.launch(
            Intent(this, LoginActivity::class.java)
                .putExtra(LoginActivity.EXTRA_PLATFORM, platform)
        )
    }

    private fun refreshCookies() {
        val has = CookieStore.hasCookies(this)
        // Once a session exists, signing in again is unnecessary. Keep the
        // screen calm: show what was added and a single Clear action.
        binding.loginInstagram.isVisible = !has
        binding.loginFacebook.isVisible = !has
        binding.sessionNote.isVisible = !has
        binding.cookiesImport.isVisible = !has
        binding.cookiesClear.isVisible = has

        if (has) {
            val summary = CookieStore.summary(this)
            binding.cookiesStatus.text = if (summary.isBlank()) {
                getString(R.string.settings_cookies_added_plain)
            } else {
                getString(R.string.settings_cookies_added, summary)
            }
            binding.cookiesStatus.setTextColor(ContextCompat.getColor(this, R.color.rr_green))
        } else {
            binding.cookiesStatus.text = getString(R.string.settings_cookies_none)
            binding.cookiesStatus.setTextColor(ContextCompat.getColor(this, R.color.rr_text_soft))
        }
    }

    private fun importCookies(uri: Uri) {
        lifecycleScope.launch {
            val count = withContext(Dispatchers.IO) {
                runCatching { CookieStore.import(this@SettingsActivity, uri) }.getOrNull()
            }
            if (count == null) {
                toast("That file is not a Netscape cookies.txt.")
            } else {
                refreshCookies()
                toast(getString(R.string.settings_cookies_imported, count))
            }
        }
    }

    private fun showStatus(message: String) {
        binding.settingsStatus.text = message
        binding.settingsStatus.isVisible = message.isNotBlank()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
