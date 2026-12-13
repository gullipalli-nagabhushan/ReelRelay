package com.reelrelay.app

import android.content.Context
import android.net.Uri
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Download and appearance tuning exposed on the in-app Settings page. */
data class DownloadSettings(
    val maxHeight: Int = 4320,
    val parallelDownloads: Boolean = true,
    val connections: Int = 12,
    val segmentMinMb: Int = 2,
    val segmentMaxMb: Int = 10,
    /** Image carousel slide size: "compact", "comfortable" or "wide". */
    val carouselWidth: String = "comfortable",
    /** Tick every playlist entry when a new listing is read. */
    val playlistSelectAll: Boolean = true,
) {
    fun sanitized(): DownloadSettings {
        val minimum = segmentMinMb.coerceIn(1, 16)
        return copy(
            maxHeight = maxHeight.coerceIn(144, 4320),
            connections = connections.coerceIn(1, 32),
            segmentMinMb = minimum,
            segmentMaxMb = segmentMaxMb.coerceIn(minimum, 64),
            carouselWidth = carouselWidth.takeIf { it in CAROUSEL_WIDTHS }
                ?: "comfortable",
        )
    }

    companion object {
        val CAROUSEL_WIDTHS = setOf("compact", "comfortable", "wide")
    }
}

/**
 * The Android equivalent of the desktop `.env` options.
 *
 * Only phone-relevant settings are exposed: the desktop memory window and
 * process-wide connection cap do not exist here because each stream writes
 * straight to a temporary file. Values live in private storage and are read
 * when a job starts, so a change applies to the next preview or download.
 */
object SettingsStore {

    private const val PREFS = "reelrelay-settings"
    private const val KEY_HEIGHT = "max-height"
    private const val KEY_PARALLEL = "parallel-downloads"
    private const val KEY_CONNECTIONS = "parallel-connections"
    private const val KEY_SEGMENT_MIN = "segment-min-mb"
    private const val KEY_SEGMENT_MAX = "segment-max-mb"
    private const val KEY_CAROUSEL = "carousel-width"
    private const val KEY_PLAYLIST_ALL = "playlist-select-all"
    private const val KEY_DOWNLOADS_TREE = "downloads-tree"
    private const val KEY_DOWNLOADS_LABEL = "downloads-label"
    private const val SECRET_PREFS = "reelrelay-secrets"
    private const val KEY_GROQ = "groq-key"

    fun load(context: Context): DownloadSettings {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return DownloadSettings(
            maxHeight = prefs.getInt(KEY_HEIGHT, 4320),
            parallelDownloads = prefs.getBoolean(KEY_PARALLEL, true),
            connections = prefs.getInt(KEY_CONNECTIONS, 12),
            segmentMinMb = prefs.getInt(KEY_SEGMENT_MIN, 2),
            segmentMaxMb = prefs.getInt(KEY_SEGMENT_MAX, 10),
            carouselWidth = prefs.getString(KEY_CAROUSEL, "comfortable").orEmpty(),
            playlistSelectAll = prefs.getBoolean(KEY_PLAYLIST_ALL, true),
        ).sanitized()
    }

    fun save(context: Context, settings: DownloadSettings) {
        val clean = settings.sanitized()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putInt(KEY_HEIGHT, clean.maxHeight)
            putBoolean(KEY_PARALLEL, clean.parallelDownloads)
            putInt(KEY_CONNECTIONS, clean.connections)
            putInt(KEY_SEGMENT_MIN, clean.segmentMinMb)
            putInt(KEY_SEGMENT_MAX, clean.segmentMaxMb)
            putString(KEY_CAROUSEL, clean.carouselWidth)
            putBoolean(KEY_PLAYLIST_ALL, clean.playlistSelectAll)
        }
    }

    fun groqKey(context: Context): String? = SecretStore.read(context, SECRET_PREFS, KEY_GROQ)

    fun saveGroqKey(context: Context, key: String) {
        SecretStore.write(context, SECRET_PREFS, KEY_GROQ, key.trim())
    }

    fun clearGroqKey(context: Context) {
        SecretStore.remove(context, SECRET_PREFS, KEY_GROQ)
    }

    fun hasGroqKey(context: Context): Boolean = !groqKey(context).isNullOrBlank()

    /** Folder chosen with the system picker, or `null` for Downloads/ReelRelay. */
    fun downloadsTree(context: Context): Uri? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_DOWNLOADS_TREE, null)
            ?.let { runCatching { Uri.parse(it) }.getOrNull() }

    fun downloadsLabel(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_DOWNLOADS_LABEL, null)
            ?.takeIf { it.isNotBlank() }

    fun saveDownloadsTree(context: Context, uri: Uri, label: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putString(KEY_DOWNLOADS_TREE, uri.toString())
            putString(KEY_DOWNLOADS_LABEL, label)
        }
    }

    fun clearDownloadsTree(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            remove(KEY_DOWNLOADS_TREE)
            remove(KEY_DOWNLOADS_LABEL)
        }
    }
}

/**
 * Small Android Keystore wrapper for the Groq API key.
 *
 * SharedPreferences alone are readable on a rooted device or in some backups;
 * this keeps the key encrypted with an AES-GCM key that never leaves the
 * keystore. The preference only stores the IV and ciphertext.
 */
private object SecretStore {

    private const val KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    fun write(context: Context, prefsName: String, key: String, value: String) {
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        if (value.isBlank()) {
            prefs.edit { remove(key) }
            return
        }
        runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey(key))
            val payload = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            prefs.edit { putString(key, Base64.encodeToString(payload, Base64.NO_WRAP)) }
        }.onFailure {
            // A keystore reset (factory reset, restored backup) must not crash
            // the settings screen; the user can simply enter the key again.
            prefs.edit { remove(key) }
        }
    }

    fun read(context: Context, prefsName: String, key: String): String? {
        val encoded = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .getString(key, null) ?: return null
        return runCatching {
            val payload = Base64.decode(encoded, Base64.NO_WRAP)
            if (payload.size <= IV_BYTES) return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                secretKey(key),
                GCMParameterSpec(TAG_BITS, payload, 0, IV_BYTES),
            )
            String(cipher.doFinal(payload, IV_BYTES, payload.size - IV_BYTES), Charsets.UTF_8)
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    fun remove(context: Context, prefsName: String, key: String) {
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit { remove(key) }
    }

    private fun secretKey(alias: String): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    setRandomizedEncryptionRequired(true)
                }
            }
            .build()
        generator.init(spec)
        return generator.generateKey()
    }
}
