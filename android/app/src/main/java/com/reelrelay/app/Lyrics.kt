package com.reelrelay.app

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * On-device lyrics lookup, mirroring the desktop rules.
 *
 * Only explicit, factual sources are used: a conservative "Lyrics" block in the
 * description, then LRCLIB matched by title, artist and duration. Nothing is
 * invented, and the lookup only runs when the user asks to save or embed
 * lyrics. A saved `.lrc` may also be romanized phonetically with the Groq key
 * stored in Settings; the words are never translated.
 */
object Lyrics {

    private const val MAX_LYRICS = 15_000
    private const val SEARCH_URL = "https://lrclib.net/api/search"
    private const val GROQ_URL = "https://api.groq.com/openai/v1/chat/completions"
    private const val GROQ_TEXT_MODEL = "openai/gpt-oss-20b"
    private const val ROMANIZE_SYSTEM =
        "You romanize song lyrics into Latin letters (the English alphabet) " +
            "exactly as they sound when sung. This is transliteration, not " +
            "translation: do not translate the meaning, do not explain, and do " +
            "not add, drop or reorder words. Keep English or already Latin-script " +
            "words unchanged, and keep [unclear] markers. Return one JSON object " +
            "with a \"lines\" array that has exactly one string for every input " +
            "line, in the same order. Keep blank lines blank. Never merge or " +
            "split lines. If a word cannot be romanized, keep it as written."
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    enum class Source { DESCRIPTION, LRCLIB, NONE, ERROR }

    data class Result(
        val source: Source,
        val plain: String = "",
        val synced: String = "",
    ) {
        val available: Boolean get() = plain.isNotBlank()
    }

    private val MAPPER = ObjectMapper()

    private val HEADING = Regex(
        "^\\s*(?:official\\s+)?(?:song\\s+)?lyrics?\\s*[-–—:：]?\\s*$",
        RegexOption.IGNORE_CASE,
    )
    private val SECTION = Regex(
        "^\\s*\\[(?:verse|chorus|bridge|intro|outro|hook|pre-?chorus|refrain|interlude)\\b[^]]*]\\s*$",
        RegexOption.IGNORE_CASE,
    )
    private val CREDIT = Regex(
        "^\\s*(?:written\\s+by|produced\\s+by|composed\\s+by|composer|songwriters?|" +
            "lyrics?\\s+by|directed\\s+by|starring|label|record\\s+label|publisher|credits?)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val PROMO = Regex(
        "^\\s*(?:follow|subscribe|listen|stream|download|connect|shop|merch)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val MARK = Regex("^\\s*(?:©|℗|#)")
    // Descriptions often add an English translation or romanized block after
    // the original lyrics. Those are not the words that are sung, so the
    // sidecar keeps the original only.
    private val TRANSLATION = Regex(
        "^\\s*(?:\\[\\s*|\\s*\\()?" +
            "(?:(?:english|hindi|tamil|telugu|malayalam|kannada|marathi|bengali|" +
            "punjabi|spanish|french|german|portuguese|italian|latin|japanese|" +
            "korean|chinese|arabic|russian|dutch|turkish|thai|vietnamese)\\s+)?" +
            "(?:translation|transliteration|transliterated|romanization|" +
            "romanized(?:\\s+lyrics)?|english\\s+(?:version|lyrics|meaning))" +
            "(?:\\s*]\\s*|\\s*\\))?\\s*(?:[-–—:：].*)?$",
        RegexOption.IGNORE_CASE,
    )
    private val TRANSLATION_CREDIT = Regex("^\\s*translated\\s+by\\b", RegexOption.IGNORE_CASE)
    private val STAMP = Regex("^\\s*\\[\\d{1,2}:\\d{2}(?:[.,]\\d{1,3})?]\\s*")
    private val URL_ONLY = Regex("^\\s*(?:https?://|www\\.)\\S+\\s*$", RegexOption.IGNORE_CASE)
    private val LRC_STAMP = Regex("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?]")
    private val LRC_PREFIX = Regex(
        "^((?:\\[\\d{1,3}:\\d{2}(?:[.,]\\d{1,3})?])+)(.*)$"
    )
    private val BRACKETS = Regex("[\\[(\\{][^)\\]}]*[)\\]}]")
    private val NOISE = Regex(
        "\\b(instrumental|karaoke|tribute|cover|remix|reprise|acoustic|live|" +
            "sped\\s+up|slowed|nightcore)\\b",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Resolve lyrics for one track. Call from a background dispatcher only.
     */
    fun resolve(
        title: String,
        artist: String,
        album: String,
        duration: Int,
        description: String,
    ): Result {
        val fromDescription = fromDescription(description)
        if (fromDescription.isNotBlank()) {
            return Result(Source.DESCRIPTION, fromDescription)
        }
        if (artist.isBlank() || title.isBlank()) return Result(Source.NONE)
        return try {
            fromLrclib(artist, title, album, duration) ?: Result(Source.NONE)
        } catch (_: Throwable) {
            Result(Source.ERROR)
        }
    }

    /** Conservative description parser: heading or an explicit section marker. */
    internal fun fromDescription(description: String): String {
        if (description.isBlank()) return ""
        val lines = description.replace("\r\n", "\n").replace("\r", "\n")
            .split("\n").map { STAMP.replace(it.trimEnd(), "") }

        var start = lines.indexOfFirst { heading(it) }
        if (start >= 0) start += 1
        if (start < 0) start = lines.indexOfFirst { SECTION.matches(it) }
        if (start < 0) return ""

        val block = ArrayList<String>()
        var blankRun = 0
        for (line in lines.drop(start)) {
            val stripped = line.trim()
            if (stripped.isEmpty()) {
                blankRun += 1
                if (block.isNotEmpty() && blankRun <= 2) block += ""
                continue
            }
            blankRun = 0
            if (shouldStop(stripped)) break
            block += line.trimEnd()
            if (block.size >= 140) break
        }
        while (block.isNotEmpty() && block.last().isBlank()) block.removeAt(block.lastIndex)

        val text = block.joinToString("\n").trim()
        val plainLines = text.split("\n").filter { it.isNotBlank() && !SECTION.matches(it) }
        if (plainLines.size < 3 || text.length < 80) return ""
        return cleanLyrics(text)
    }

    private fun heading(line: String): Boolean {
        val cleaned = line.trim().replace(Regex("^[^\\p{L}]+|[^\\p{L}]+$"), "")
        return HEADING.matches(cleaned)
    }

    private fun shouldStop(line: String): Boolean {
        if (URL_ONLY.matches(line)) return true
        if (MARK.find(line) != null || CREDIT.find(line) != null) return true
        if (TRANSLATION.matches(line) || TRANSLATION_CREDIT.find(line) != null) return true
        return PROMO.find(line) != null &&
            listOf(":", "：", "@", "http", "www.").any { line.lowercase().contains(it) }
    }

    internal fun cleanLyrics(value: String): String {
        var text = value.replace("\r\n", "\n").replace("\r", "\n")
        text = text.filter { char -> char.code >= 32 || char == '\n' || char == '\t' }
        text = text.replace("\t", " ")
        text = text.lines().joinToString("\n") { it.trimEnd() }
        text = Regex("\n{3,}").replace(text, "\n\n").trim()
        if (text.length > MAX_LYRICS) {
            val cut = text.lastIndexOf('\n', MAX_LYRICS)
            text = text.substring(0, if (cut > MAX_LYRICS / 2) cut else MAX_LYRICS).trimEnd()
        }
        return text
    }

    // ---------------------------------------------------- Groq romanization --

    /**
     * True when the text uses a non-Latin script that is worth romanizing.
     *
     * Short Latin snippets, digits and punctuation do not trigger a request.
     */
    internal fun needsRomanization(text: String): Boolean {
        var letters = 0
        var nonLatin = 0
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            if (Character.isLetter(codePoint)) {
                letters += 1
                val script = Character.UnicodeScript.of(codePoint)
                if (
                    script != Character.UnicodeScript.LATIN &&
                    script != Character.UnicodeScript.INHERITED &&
                    script != Character.UnicodeScript.COMMON
                ) {
                    nonLatin += 1
                }
            }
            index += Character.charCount(codePoint)
        }
        return nonLatin >= 8 && letters > 0 && nonLatin.toDouble() / letters >= 0.2
    }

    /**
     * Spell non-Latin lyrics with English letters exactly as they sound.
     *
     * This is transliteration, not translation: words and their order stay the
     * same, LRC timestamps stay in place, and Latin-script lines are untouched.
     * A blank key, a failed request or an unexpected line count returns [text]
     * unchanged, so a sidecar never loses lyrics.
     */
    internal fun romanize(
        key: String,
        text: String,
        endpoint: String = GROQ_URL,
    ): String {
        if (key.isBlank() || text.isBlank() || !needsRomanization(text)) return text

        val prefixes = ArrayList<String>()
        val lines = ArrayList<String>()
        for (line in text.replace("\r\n", "\n").split("\n")) {
            val match = LRC_PREFIX.matchEntire(line)
            if (match != null) {
                prefixes += match.groupValues[1]
                lines += match.groupValues[2]
            } else {
                prefixes += ""
                lines += line
            }
        }

        return try {
            val body = MAPPER.createObjectNode().apply {
                put("model", GROQ_TEXT_MODEL)
                put("temperature", 0)
                putObject("response_format").put("type", "json_object")
                putArray("messages").apply {
                    addObject().put("role", "system").put("content", ROMANIZE_SYSTEM)
                    addObject().put("role", "user").put(
                        "content",
                        MAPPER.writeValueAsString(mapOf("lines" to lines)),
                    )
                }
            }
            val request = Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer $key")
                .header("Accept", "application/json")
                .post(MAPPER.writeValueAsBytes(body).toRequestBody(JSON_MEDIA))
                .build()
            val client = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .callTimeout(60, TimeUnit.SECONDS)
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return text
                val answer = MAPPER.readTree(response.body?.string().orEmpty())
                    .path("choices").path(0).path("message").path("content")
                    .asText("")
                val returned = parseLines(answer)
                if (returned == null || returned.size != lines.size) return text
                val romanized = lines.indices.map { index ->
                    val source = lines[index]
                    val value = returned[index].trim()
                    when {
                        source.isBlank() -> ""
                        value.isBlank() -> return text
                        else -> value
                    }
                }
                prefixes.indices.joinToString("\n") { index ->
                    prefixes[index] + romanized[index]
                }
            }
        } catch (_: Exception) {
            text
        }
    }

    /** Extract the ``lines`` array from a JSON object, tolerating code fences. */
    private fun parseLines(content: String): List<String>? {
        var text = content.trim()
        if (text.startsWith("```")) {
            text = text.removePrefix("```json").removePrefix("```")
                .removeSuffix("```").trim()
        }
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val node = runCatching { MAPPER.readTree(text.substring(start, end + 1)) }
            .getOrNull() ?: return null
        val array = node.path("lines")
        if (!array.isArray) return null
        return array.map { it.asText("") }
    }

    // ------------------------------------------------------------- LRCLIB --

    private fun fromLrclib(
        artist: String,
        title: String,
        album: String,
        duration: Int,
    ): Result? {
        val params = linkedMapOf("track_name" to title, "artist_name" to artist)
        if (album.isNotBlank()) params["album_name"] = album
        val records = search(params) ?: return null
        val candidates = if (records.isNotEmpty()) {
            records
        } else {
            search(linkedMapOf("q" to "$artist $title")).orEmpty()
        }
        return pick(candidates, artist, title, duration)
    }

    private fun search(params: Map<String, String>): List<JsonNode>? {
        val query = params.entries.joinToString("&") { (key, value) ->
            URLEncoder.encode(key, "UTF-8") + "=" + URLEncoder.encode(value, "UTF-8")
        }
        val connection = (URL("$SEARCH_URL?$query").openConnection() as HttpURLConnection)
            .apply {
                connectTimeout = 4_000
                readTimeout = 5_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "ReelRelay/Android")
                setRequestProperty("Accept", "application/json")
            }
        return try {
            if (connection.responseCode != 200) return null
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val root = MAPPER.readTree(body)
            if (!root.isArray) return null
            root.toList()
        } finally {
            connection.disconnect()
        }
    }

    private fun pick(
        records: List<JsonNode>,
        artist: String,
        title: String,
        duration: Int,
    ): Result? {
        var best: Result? = null
        var bestScore = -1.0
        val wantedNoise = NOISE.containsMatchIn(title)
        for (record in records) {
            if (!record.isObject) continue
            if (record.path("instrumental").asBoolean(false)) continue
            val track = record.path("trackName").asText("")
            if (NOISE.containsMatchIn(track) && !wantedNoise) continue
            val recordDuration = record.path("duration").asInt(0)
            if (duration > 0 && recordDuration > 0 && kotlin.math.abs(duration - recordDuration) > 45) {
                continue
            }
            val titleScore = titleScore(title, track, artist)
            if (titleScore < 0.72) continue
            val artistScore = artistScore(artist, record.path("artistName").asText(""))
            if (artistScore < 0.45) continue

            var synced = cleanSynced(record.path("syncedLyrics").asText(""))
            var plain = record.path("plainLyrics").asText("")
            if (plain.isBlank() && synced.isNotBlank()) plain = plainFromSynced(synced)
            plain = cleanLyrics(plain)
            if (plain.length < 20) continue
            if (!synced.contains(LRC_STAMP)) synced = ""

            val score = titleScore * 3 + artistScore * 2 + durationScore(duration, recordDuration)
            if (score > bestScore) {
                bestScore = score
                best = Result(Source.LRCLIB, plain, synced)
            }
        }
        return best
    }

    private fun plainFromSynced(synced: String): String = synced.lines()
        .filter { it.isNotBlank() }
        .joinToString("\n") { LRC_STAMP.replace(it, "").trim() }

    private fun cleanSynced(value: String): String = value
        .replace("\r\n", "\n")
        .lines()
        .filter { it.contains(LRC_STAMP) }
        .joinToString("\n")
        .trim()

    private fun durationScore(query: Int, candidate: Int): Double {
        if (query <= 0 || candidate <= 0) return 0.4
        val difference = kotlin.math.abs(query - candidate)
        return when {
            difference <= 4 -> 1.0
            difference <= 10 -> 0.7
            difference <= 25 -> 0.4
            else -> 0.0
        }
    }

    private fun titleScore(query: String, candidate: String, artist: String): Double {
        val left = core(query)
        var right = core(candidate)
        if (left.isEmpty() || right.isEmpty()) return 0.0
        val prefix = normalize(artist)
        if (prefix.isNotEmpty() && right.startsWith("$prefix ")) {
            right = right.removePrefix("$prefix ").trim()
        }
        if (left == right) return 1.0
        if (left.contains(right) || right.contains(left)) return 0.92
        return wordOverlap(left, right)
    }

    private fun artistScore(query: String, candidate: String): Double {
        val left = normalize(query)
        val right = normalize(candidate)
        if (left.isEmpty() || right.isEmpty()) return 0.0
        if (left == right) return 1.0
        if (left.contains(right) || right.contains(left)) return 0.95
        val ignored = setOf("feat", "ft", "and", "the", "with")
        val leftWords = left.split(" ").toSet() - ignored
        val rightWords = right.split(" ").toSet() - ignored
        if (leftWords.isEmpty()) return 0.0
        return (leftWords intersect rightWords).size.toDouble() / leftWords.size
    }

    private fun wordOverlap(left: String, right: String): Double {
        val a = left.split(" ").toSet()
        val b = right.split(" ").toSet()
        if (a.isEmpty() || b.isEmpty()) return 0.0
        return (a intersect b).size.toDouble() / maxOf(a.size, b.size)
    }

    private fun core(value: String): String = normalize(BRACKETS.replace(value, " "))

    private fun normalize(value: String): String = value
        .lowercase(Locale.US)
        .replace("&", " and ")
        .replace("’", "'")
        .replace(Regex("[^\\p{L}\\p{N}']+"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
}
