package com.reelrelay.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.edit
import java.io.File
import java.net.URI
import java.util.Locale

/** One browser cookie captured by the in-app login screen. */
data class SessionCookie(
    val domain: String,
    val name: String,
    val value: String,
)

/**
 * Keeps imported and captured cookies inside the app's private storage.
 *
 * Instagram and Facebook serve many Reels/Videos only to a logged-in session,
 * so yt-dlp is handed the browser cookie jar the desktop app accepts. The two
 * platforms are kept in separate jars: signing in to Instagram no longer
 * touches the Facebook session, either one can be cleared on its own, and a
 * request only receives the jar for its own site. A legacy `cookies.txt` from
 * an older install is split into the platform jars the first time it is read.
 */
object CookieStore {

    const val PLATFORM_INSTAGRAM = "instagram"
    const val PLATFORM_FACEBOOK = "facebook"

    internal val PLATFORMS = listOf(PLATFORM_INSTAGRAM, PLATFORM_FACEBOOK)

    private const val MASTER_FILE = "cookies.txt"
    private const val HEADER = "# Netscape HTTP Cookie File"
    private const val PREFS = "reelrelay-cookie-jars"
    private const val KEY_SPLIT = "split-legacy-jar"

    /** Jar for one platform, or the mixed jar when [platform] is null. */
    fun file(context: Context, platform: String? = null): File =
        File(
            context.filesDir,
            if (platform in PLATFORMS) "cookies-$platform.txt" else MASTER_FILE,
        )

    /** True when any session (platform or mixed jar) is stored. */
    fun hasCookies(context: Context): Boolean {
        migrateLegacy(context)
        return PLATFORMS.any { usable(file(context, it)) } || usable(file(context))
    }

    fun hasPlatform(context: Context, platform: String): Boolean {
        migrateLegacy(context)
        return usable(file(context, platform))
    }

    /**
     * Path handed to yt-dlp for [url].
     *
     * A link to one of the two sites gets that site's jar, so a Facebook
     * session is never sent to Instagram. Anything else (YouTube, direct
     * links) uses the mixed jar, which keeps imported YouTube cookies working.
     */
    fun pathFor(context: Context, url: String?): String? {
        migrateLegacy(context)
        val platform = url?.let(::cookiePlatformForUrl)
        if (platform != null) {
            val jar = file(context, platform)
            if (usable(jar)) return jar.absolutePath
        }
        return file(context).takeIf(::usable)?.absolutePath
    }

    /** Number of stored cookies for one platform. */
    fun count(context: Context, platform: String): Int {
        migrateLegacy(context)
        return readCookies(file(context, platform)).size
    }

    /**
     * Copies the document the user picked into the app jars and returns the
     * number of cookie lines, or `null` when the pick is not a usable jar.
     *
     * Lines are routed by domain: Instagram lines go to the Instagram jar,
     * Facebook lines to the Facebook jar and anything else stays in the mixed
     * jar used for other sites.
     */
    fun import(context: Context, uri: Uri): Int? {
        migrateLegacy(context)
        val temporary = File(context.cacheDir, "$MASTER_FILE.import")
        val copied = context.contentResolver.openInputStream(uri)?.use { input ->
            temporary.outputStream().use { output -> input.copyTo(output) }
        } ?: return null
        if (copied <= 0L) {
            temporary.delete()
            return null
        }
        val entries = temporary.bufferedReader().useLines { lines ->
            lines.mapNotNull(::parseLine).toList()
        }
        temporary.delete()
        if (entries.isEmpty()) return null

        val grouped = entries.groupBy { cookiePlatformForDomain(it.domain).orEmpty() }
        for (platform in PLATFORMS) {
            val list = grouped[platform].orEmpty()
            if (list.isEmpty()) continue
            val target = file(context, platform)
            writeJar(target, merge(readCookies(target), list))
        }
        val other = grouped[""].orEmpty()
        if (other.isNotEmpty()) {
            val target = file(context)
            writeJar(target, merge(readCookies(target), other))
        }
        return entries.size
    }

    /**
     * Merges cookies captured from the in-app login WebView into one platform's
     * jar.
     *
     * Every line is written as `#HttpOnly_` because the WebView does not tell
     * us which cookies are HttpOnly, and marking one that is not is harmless:
     * yt-dlp still sends it. Domain cookies use a leading dot so they apply to
     * `www.instagram.com` and `i.instagram.com` as well.
     */
    fun saveCookies(
        context: Context,
        platform: String,
        cookies: Collection<SessionCookie>,
    ): Int {
        migrateLegacy(context)
        if (platform !in PLATFORMS) return 0
        val target = file(context, platform)
        val merged = merge(readCookies(target), cookies)
        if (merged.isEmpty()) return 0
        writeJar(target, merged)
        return merged.size
    }

    /** Human label for every stored jar, e.g. "Instagram 12 · Facebook 9". */
    fun summary(context: Context): String {
        migrateLegacy(context)
        return buildList {
            for (platform in PLATFORMS) {
                val count = readCookies(file(context, platform)).size
                if (count > 0) add("${platform.replaceFirstChar { it.uppercase() }} $count")
            }
            val other = readCookies(file(context)).size
            if (other > 0) add("Other $other")
        }.joinToString(" · ")
    }

    fun clear(context: Context, platform: String) {
        migrateLegacy(context)
        file(context, platform).delete()
    }

    fun clearAll(context: Context) {
        PLATFORMS.forEach { file(context, it).delete() }
        file(context).delete()
    }

    fun displayName(context: Context, uri: Uri): String {
        val name = context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
        }
        return name ?: "cookies.txt"
    }

    private fun merge(
        existing: List<SessionCookie>,
        incoming: Collection<SessionCookie>,
    ): List<SessionCookie> {
        val merged = LinkedHashMap<String, SessionCookie>()
        existing.forEach { merged["${it.domain}\t${it.name}"] = it }
        incoming.forEach { cookie ->
            val domain = normalizeDomain(cookie.domain)
            val name = cookie.name.trim()
            if (domain.isBlank() || name.isBlank() || name.any { it == '\t' || it == '\n' }) {
                return@forEach
            }
            val value = cookie.value.replace('\t', ' ').replace('\n', ' ').trim()
            merged["$domain\t$name"] = SessionCookie(domain, name, value)
        }
        return merged.values.sortedWith(compareBy({ it.domain }, { it.name }))
    }

    private fun writeJar(target: File, cookies: List<SessionCookie>) {
        if (cookies.isEmpty()) {
            target.delete()
            return
        }
        val temporary = File(target.parentFile ?: target, "${target.name}.session")
        val expiry = System.currentTimeMillis() / 1000L + 365L * 24L * 60L * 60L
        temporary.bufferedWriter().use { writer ->
            writer.appendLine(HEADER)
            writer.appendLine("# Generated by ReelRelay on this device.")
            cookies.forEach { cookie ->
                writer.append("#HttpOnly_")
                writer.append(cookie.domain)
                writer.append('\t')
                writer.append("TRUE")
                writer.append('\t')
                writer.append('/')
                writer.append('\t')
                writer.append("TRUE")
                writer.append('\t')
                writer.append(expiry.toString())
                writer.append('\t')
                writer.append(cookie.name)
                writer.append('\t')
                writer.append(cookie.value)
                writer.append('\n')
            }
        }
        temporary.copyTo(target, overwrite = true)
        temporary.delete()
    }

    /**
     * Splits a `cookies.txt` written by an older build into the per-site jars.
     * Runs once; a jarless install is marked as split immediately.
     */
    private fun migrateLegacy(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_SPLIT, false)) return
        val master = file(context)
        if (usable(master)) {
            val entries = readCookies(master)
            val grouped = entries.groupBy { cookiePlatformForDomain(it.domain).orEmpty() }
            for (platform in PLATFORMS) {
                val list = grouped[platform].orEmpty()
                if (list.isEmpty()) continue
                val target = file(context, platform)
                writeJar(target, merge(readCookies(target), list))
            }
            val other = grouped[""].orEmpty()
            if (other.isNotEmpty()) {
                writeJar(master, merge(emptyList(), other))
            } else {
                master.delete()
            }
        }
        prefs.edit { putBoolean(KEY_SPLIT, true) }
    }

    private fun usable(file: File): Boolean = file.isFile && file.length() > 0L

    private fun readCookies(source: File): List<SessionCookie> {
        if (!source.isFile) return emptyList()
        return source.bufferedReader().useLines { lines ->
            lines.mapNotNull(::parseLine).toList()
        }
    }

    private fun parseLine(raw: String): SessionCookie? {
        if (raw.isBlank() || !raw.contains('\t')) return null
        val line = raw.removePrefix("#HttpOnly_")
        if (line.startsWith("#")) return null
        val fields = line.split('\t')
        if (fields.size < 7) return null
        val domain = fields[0].trim()
        val name = fields[5].trim()
        val value = fields.subList(6, fields.size).joinToString("\t")
        if (domain.isBlank() || name.isBlank()) return null
        return SessionCookie(domain, name, value)
    }

    private fun normalizeDomain(raw: String): String {
        val host = raw.trim().lowercase(Locale.US).removePrefix(".")
        return when {
            host.isBlank() -> ""
            host.endsWith("instagram.com") -> ".instagram.com"
            host.endsWith("facebook.com") || host == "fb.watch" -> ".facebook.com"
            else -> ".$host"
        }
    }
}

/**
 * The site a cookie domain belongs to, or `null` for a mixed jar entry.
 *
 * Only Instagram and Facebook get a dedicated jar because they are the two
 * sites whose private media needs a login.
 */
internal fun cookiePlatformForDomain(raw: String): String? {
    val host = raw.trim()
        .lowercase(Locale.US)
        .removePrefix("#httponly_")
        .removePrefix(".")
    return when {
        host == "instagram.com" || host.endsWith(".instagram.com") ->
            CookieStore.PLATFORM_INSTAGRAM
        host == "facebook.com" || host.endsWith(".facebook.com") ||
            host == "fb.watch" || host.endsWith(".fb.watch") ->
            CookieStore.PLATFORM_FACEBOOK
        else -> null
    }
}

/** Jar chosen for a page URL: the site's own jar when the host matches. */
internal fun cookiePlatformForUrl(raw: String): String? = runCatching {
    val uri = URI(raw.trim())
    uri.host?.let(::cookiePlatformForDomain)
}.getOrNull()

/** Platform of one Netscape jar line, ignoring headers and comments. */
internal fun cookieLinePlatform(raw: String): String? {
    if (raw.isBlank() || !raw.contains('\t')) return null
    val line = raw.removePrefix("#HttpOnly_")
    if (line.startsWith("#")) return null
    return cookiePlatformForDomain(line.substringBefore('\t'))
}
