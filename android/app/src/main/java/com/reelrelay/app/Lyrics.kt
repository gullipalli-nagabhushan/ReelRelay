package com.reelrelay.app

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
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
    private const val GROQ_AUDIO_URL = "https://api.groq.com/openai/v1/audio/transcriptions"
    private const val GROQ_MODELS_URL = "https://api.groq.com/openai/v1/models"
    private const val GROQ_TEXT_MODEL = "openai/gpt-oss-20b"
    private const val GROQ_WHISPER_MODEL = "whisper-large-v3"
    // gpt-oss is a reasoning model: reasoning tokens count against the
    // completion budget, and the default budget can run out before the JSON
    // answer is written. A generous budget plus small batches keeps every
    // line in the response.
    private const val GROQ_MAX_COMPLETION_TOKENS = 8192
    private const val GROQ_MAX_LINES_PER_REQUEST = 40
    private const val ROMANIZE_SYSTEM =
        "You convert song lyrics into Latin letters (the English alphabet) " +
            "exactly as they sound when sung. This is transliteration, not " +
            "translation: every word keeps its original language and meaning, " +
            "only its spelling changes. Never replace a word with its English " +
            "meaning, never explain, and never add, drop or reorder words. " +
            "Word-by-word examples: Tamil \"காதல்\" becomes \"kaadhal\" (never " +
            "\"love\"); Malayalam \"പുസ്തകം\" becomes \"pusthakam\" (never " +
            "\"book\"); Telugu \"పుస్తకం\" becomes \"pusthakam\" (never " +
            "\"book\"); Hindi \"दिल\" becomes \"dil\" (never \"heart\"); Tamil " +
            "\"காதல் என்பது ஒரு பூ\" becomes \"kaadhal enbadhu oru poo\", never " +
            "\"love is a flower\". If a word has an obvious English meaning, " +
            "still write how it sounds, not the meaning. Keep English or " +
            "already Latin-script words unchanged, and keep [unclear] markers. " +
            "Return one JSON object with a \"lines\" array that has exactly one " +
            "string for every input line, in the same order. Keep blank lines " +
            "blank. Never merge or split lines. If a word cannot be romanized, " +
            "keep it as written."
    private val ENGLISH_STOPWORDS = setOf(
        "the", "a", "an", "and", "or", "but", "is", "are", "was", "were",
        "be", "been", "being", "to", "of", "in", "on", "at", "for", "with",
        "from", "by", "as", "into", "about", "you", "your", "yours", "i",
        "me", "my", "mine", "we", "our", "ours", "he", "him", "his", "she",
        "her", "hers", "they", "them", "their", "theirs", "it", "its",
        "this", "that", "these", "those", "not", "no", "do", "does", "did",
        "have", "has", "had", "will", "would", "can", "could", "should",
        "never", "all", "so", "just", "like", "when", "what", "who", "how",
        "why", "if", "then", "than", "love", "heart", "life", "come", "go",
        "don't", "can't", "won't", "isn't", "aren't",
    )
    // Concrete English words a translation reaches for. One hit is only
    // suspicious on a very short line; two or more mean the meaning was
    // written instead of the sound.
    private val ENGLISH_MEANINGS = setOf(
        "book", "books", "love", "heart", "hearts", "flower", "flowers",
        "soul", "dream", "dreams", "heaven", "angel", "angels", "destiny",
        "forever", "together", "beautiful", "beauty", "memory", "memories",
        "scent", "fragrance", "moonlight", "sunshine", "sunlight", "starlight",
        "butterfly", "nightingale", "beloved", "darling", "sweetheart",
        "lonely", "loneliness", "happiness", "sorrow", "tears", "rainbow",
        "firefly", "mountain", "river", "garden", "village", "motherland",
    )
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    enum class Source { DESCRIPTION, LRCLIB, NONE, ERROR }

    /**
     * Outcome of the lightweight key check. The UI only shows green for
     * [READY], and only after a real request has succeeded.
     */
    enum class KeyStatus { MISSING, CHECKING, READY, INVALID, RATE_LIMIT, NETWORK }

    /** Outcome of the optional Whisper timing pass. */
    enum class TimingStatus {
        SAVED,
        NO_KEY,
        KEY_REJECTED,
        RATE_LIMITED,
        NETWORK,
        EMPTY,
        FAILED,
    }

    data class TimingOutcome(
        val lrc: String = "",
        val status: TimingStatus,
    )

    /**
     * Checks a saved key with a tiny models request. This proves the key can
     * actually make requests instead of merely existing on disk.
     */
    fun validateKey(
        key: String?,
        endpoint: String = GROQ_MODELS_URL,
    ): KeyStatus {
        if (key.isNullOrBlank()) return KeyStatus.MISSING
        val client = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()
        return try {
            val request = Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer $key")
                .header("Accept", "application/json")
                .header("User-Agent", "ReelRelay/Android")
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                when {
                    response.isSuccessful -> KeyStatus.READY
                    response.code == 401 || response.code == 403 -> KeyStatus.INVALID
                    response.code == 429 -> KeyStatus.RATE_LIMIT
                    response.code >= 500 -> KeyStatus.NETWORK
                    else -> KeyStatus.INVALID
                }
            }
        } catch (_: Exception) {
            KeyStatus.NETWORK
        }
    }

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
    // Descriptions often label each block, for example
    // "Kaadhal Kaditham Lyrics in Tamil :" followed later by the same title
    // with "in English". The first label is skipped; a later one ends the
    // block so a translation never lands in the sidecar.
    private val LANGUAGE_LABEL = Regex(
        "^\\s*.*\\b(?:lyrics?|பாடல்\\s+வரிகள்)\\b\\s*(?:in\\s+[\\p{L}]+)?\\s*[-–—:：]\\s*$",
        RegexOption.IGNORE_CASE,
    )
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

    /** Conservative description parser: heading, language label or section marker. */
    internal fun fromDescription(description: String): String {
        if (description.isBlank()) return ""
        val lines = description.replace("\r\n", "\n").replace("\r", "\n")
            .split("\n").map { STAMP.replace(it.trimEnd(), "") }

        val starts = ArrayList<Int>()
        lines.forEachIndexed { index, line ->
            when {
                heading(line) -> starts += index + 1
                SECTION.matches(line) -> starts += index
                languageLabel(line) -> starts += index + 1
            }
        }
        val blocks = LinkedHashSet<String>()
        for (start in starts) {
            val text = blockFrom(lines, start)
            if (text.isNotBlank()) blocks += text
        }
        if (blocks.isEmpty()) return ""
        // Descriptions often carry an English translation and the original
        // script. Prefer the non-Latin block: a translation is not sung.
        return blocks.firstOrNull { scriptRatio(it) >= 0.2 } ?: blocks.first()
    }

    private fun blockFrom(lines: List<String>, start: Int): String {
        // A block is often introduced by a language label such as
        // "Kaadhal Kaditham Lyrics in Tamil :". Skip that one label; any
        // later label marks a translation or a second language.
        var first = start
        while (first < lines.size && lines[first].isBlank()) first += 1
        if (first < lines.size && languageLabel(lines[first])) first += 1

        val block = ArrayList<String>()
        var blankRun = 0
        for (line in lines.drop(first)) {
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

    private fun scriptRatio(text: String): Double {
        val letters = text.filter { it.isLetter() }
        if (letters.isEmpty()) return 0.0
        val nonLatin = letters.count {
            !Character.UnicodeScript.of(it.code)
                .name.equals("LATIN", ignoreCase = true)
        }
        return nonLatin.toDouble() / letters.length
    }

    private fun heading(line: String): Boolean {
        val cleaned = line.trim().replace(Regex("^[^\\p{L}]+|[^\\p{L}]+$"), "")
        return HEADING.matches(cleaned)
    }

    private fun languageLabel(line: String): Boolean = LANGUAGE_LABEL.matches(line)

    private fun shouldStop(line: String): Boolean {
        if (URL_ONLY.matches(line)) return true
        if (MARK.find(line) != null || CREDIT.find(line) != null) return true
        if (TRANSLATION.matches(line) || TRANSLATION_CREDIT.find(line) != null) return true
        if (languageLabel(line)) return true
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

    // -------------------------------------------------------- Groq tag fill --

    /**
     * Read song facts from the description with Groq.
     *
     * Only values that appear in the description are returned, so a tag is
     * never invented. The title is the song's own name, never the video title.
     * A blank key or any failure returns an empty map and the download keeps
     * the tags it already had.
     */
    internal fun tagsFromDescription(
        key: String,
        videoTitle: String,
        channel: String,
        description: String,
        endpoint: String = GROQ_URL,
    ): Map<String, String> {
        if (key.isBlank() || description.isBlank()) return emptyMap()
        val system =
            "You read a video description for a music download. Return one JSON " +
                "object with exactly these keys: title, artist, album, composer, " +
                "year, publisher, copyright, genre. Copy a value only when the " +
                "description states it; never guess. title is the song's own " +
                "name, never the video title. album is the movie or album name. " +
                "composer is the music director or songwriter. artist is the " +
                "singer or performers. publisher and copyright are the label or " +
                "rights line. year is the release year. genre may be inferred " +
                "only when obvious. Use an empty string when unknown. Return " +
                "only the JSON object."
        val user = buildString {
            append("Video title: ").append(videoTitle).append('\n')
            append("Channel: ").append(channel).append("\n\n")
            append("Description:\n")
            append(description.take(12_000))
        }
        val body = MAPPER.createObjectNode().apply {
            put("model", GROQ_TEXT_MODEL)
            put("temperature", 0)
            put("max_completion_tokens", 2048)
            put("reasoning_effort", "low")
            putObject("response_format").put("type", "json_object")
            putArray("messages").apply {
                addObject().put("role", "system").put("content", system)
                addObject().put("role", "user").put("content", user)
            }
        }
        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(90, TimeUnit.SECONDS)
            .build()
        var reply = groqRequest(client, endpoint, key, body)
        if (reply.status == 400 && body.has("response_format")) {
            body.remove("response_format")
            reply = groqRequest(client, endpoint, key, body)
        }
        val data = parseObject(reply.content ?: return emptyMap()) ?: return emptyMap()
        val normalized = normalizeForMatch(description)
        val fields = listOf(
            "title", "artist", "album", "composer", "year", "publisher",
            "copyright", "genre",
        )
        val result = LinkedHashMap<String, String>()
        for (field in fields) {
            val value = data.path(field).asText("").trim().take(200)
            if (value.isBlank()) continue
            if (field == "year") {
                if (!Regex("\\b(?:19|20)\\d{2}\\b").containsMatchIn(description)) continue
                val year = Regex("\\b(?:19|20)\\d{2}\\b").find(value)?.value ?: continue
                result[field] = year
                continue
            }
            // genre is the only inferred field; everything else must be
            // written in the description.
            if (field != "genre" && !normalized.contains(normalizeForMatch(value))) {
                continue
            }
            result[field] = value
        }
        return result
    }

    private fun parseObject(content: String): JsonNode? {
        var text = content.trim()
        if (text.startsWith("```")) {
            text = text.removePrefix("```json").removePrefix("```")
                .removeSuffix("```").trim()
        }
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { MAPPER.readTree(text.substring(start, end + 1)) }.getOrNull()
    }

    private fun normalizeForMatch(value: String): String = value
        .lowercase(Locale.ROOT)
        .replace('\u2019', '\'')
        .replace(Regex("[^\\p{L}\\p{N}']+"), " ")
        .trim()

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

        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(90, TimeUnit.SECONDS)
            .build()
        // Only non-blank lines are sent. A model tends to drop blank lines when
        // it counts, which used to look like a short answer and forced the
        // original text to be kept. The blanks are restored from the input, so
        // one blank line can never fail a whole song.
        val wanted = lines.indices.filter { lines[it].isNotBlank() }
        val converted = ArrayList<String>(wanted.size)
        for (indexes in wanted.chunked(GROQ_MAX_LINES_PER_REQUEST)) {
            val chunk = indexes.map { lines[it] }
            val batch = romanizeChunk(client, endpoint, key, chunk) ?: return text
            converted.addAll(batch)
        }
        var next = 0
        val romanized = lines.map { line ->
            if (line.isBlank()) "" else converted[next++]
        }
        // A translation is worse than the original script: a listener cannot
        // sing it. Reject an English-meaning answer, and reject an answer that
        // still contains the original non-Latin script.
        if (looksTranslated(lines, romanized) ||
            needsRomanization(romanized.joinToString("\n"))
        ) {
            return text
        }
        return prefixes.indices.joinToString("\n") { index ->
            prefixes[index] + romanized[index]
        }
    }

    private fun hasNonLatin(text: String): Boolean =
        text.any { char ->
            char.isLetter() && !Character.UnicodeScript.of(char.code)
                .name.equals("LATIN", ignoreCase = true)
        }

    /** True when the answer explains the meaning instead of spelling the sound. */
    private fun looksTranslated(
        original: List<String>,
        output: List<String>,
    ): Boolean {
        var checked = 0
        var flagged = 0
        for (index in original.indices) {
            val source = original[index]
            if (!hasNonLatin(source)) continue
            checked += 1
            val words = Regex("[a-zA-Z']+").findAll(
                output.getOrElse(index) { "" }.lowercase(Locale.ROOT)
            ).map { it.value }.toList()
            if (words.isEmpty()) continue
            val stopHits = words.count { it in ENGLISH_STOPWORDS }
            // A word the source already spells in Latin is a real loanword,
            // not a translation, so it never counts against the answer.
            val sourceText = source.lowercase(Locale.ROOT)
            val meaningHits = words.count {
                it in ENGLISH_MEANINGS && it !in sourceText
            }
            if (
                stopHits >= 2 ||
                meaningHits >= 2 ||
                (meaningHits == 1 && words.size <= 2)
            ) {
                flagged += 1
            }
        }
        if (checked == 0 || flagged == 0) return false
        if (checked <= 4) return true
        return flagged >= 2 && flagged.toDouble() / checked >= 0.15
    }

    /**
     * Romanize one small batch. JSON mode is preferred, but some Groq models
     * reject it (HTTP 400); the prompt already asks for JSON, so a plain retry
     * is safe and the same strict line-count check still applies.
     */
    private fun romanizeChunk(
        client: OkHttpClient,
        endpoint: String,
        key: String,
        lines: List<String>,
    ): List<String>? {
        val body = MAPPER.createObjectNode().apply {
            put("model", GROQ_TEXT_MODEL)
            put("temperature", 0)
            put("max_completion_tokens", GROQ_MAX_COMPLETION_TOKENS)
            // gpt-oss is a reasoning model. Low effort keeps its reasoning
            // tokens small enough for the free per-minute limit, which a whole
            // song otherwise hits after two batches.
            put("reasoning_effort", "low")
            putObject("response_format").put("type", "json_object")
            putArray("messages").apply {
                addObject().put("role", "system").put("content", ROMANIZE_SYSTEM)
                addObject().put("role", "user").put(
                    "content",
                    MAPPER.writeValueAsString(
                        mapOf(
                            "instruction" to
                                "Spell each line in English letters without translating. " +
                                "Keep the original language, words and order.",
                            "lines" to lines,
                        )
                    ),
                )
            }
        }
        var reply = groqRequest(client, endpoint, key, body)
        if (reply.status == 400 && body.has("response_format")) {
            body.remove("response_format")
            reply = groqRequest(client, endpoint, key, body)
        }
        val returned = parseLines(reply.content ?: return null) ?: return null
        if (returned.size != lines.size) return null
        return lines.indices.map { index ->
            val source = lines[index]
            val value = returned[index].trim()
            when {
                source.isBlank() -> ""
                value.isBlank() -> return null
                else -> value
            }
        }
    }

    private data class GroqReply(val status: Int, val content: String?)

    private fun groqRequest(
        client: OkHttpClient,
        endpoint: String,
        key: String,
        body: JsonNode,
    ): GroqReply {
        var reply = GroqReply(-1, null)
        for (attempt in 0..2) {
            reply = try {
                val request = Request.Builder()
                    .url(endpoint)
                    .header("Authorization", "Bearer $key")
                    .header("Accept", "application/json")
                    .header("User-Agent", "ReelRelay/Android")
                    .post(MAPPER.writeValueAsBytes(body).toRequestBody(JSON_MEDIA))
                    .build()
                client.newCall(request).execute().use { response ->
                    val content = if (response.isSuccessful) {
                        MAPPER.readTree(response.body?.string().orEmpty())
                            .path("choices").path(0).path("message").path("content")
                            .asText("")
                            .takeIf { it.isNotBlank() }
                    } else {
                        null
                    }
                    GroqReply(response.code, content)
                }
            } catch (_: Exception) {
                GroqReply(-1, null)
            }
            val busy = reply.status == 429 || reply.status >= 500
            if (!busy || attempt == 2) return reply
            // Groq's free tier reports a per-minute token limit as 429. A
            // short pause lets the next batch through instead of losing the
            // whole sidecar.
            runCatching { Thread.sleep(1_500L * (attempt + 1)) }
        }
        return reply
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

    // ------------------------------------------------------- Groq Whisper --

    /**
     * Transcribe a short audio sample into timed LRC lines.
     *
     * This runs only from the explicit Save Lyrics path. Whisper supplies the
     * timings; the caller keeps the description text when transcription fails.
     * A blank key, an unsupported answer or a failed request returns ``""`` so
     * a sidecar never loses the lyrics it already has.
     */
    internal fun transcribeToLrc(
        key: String,
        audio: File,
        endpoint: String = GROQ_AUDIO_URL,
        preferredText: String = "",
        durationSeconds: Int = 0,
    ): String = transcribeForSidecar(
        key,
        audio,
        endpoint,
        preferredText,
        durationSeconds,
    ).lrc

    /**
     * Same transcription with a plain-language outcome so the download can say
     * exactly why a timed `.lrc` was not produced.
     */
    internal fun transcribeForSidecar(
        key: String,
        audio: File,
        endpoint: String = GROQ_AUDIO_URL,
        preferredText: String = "",
        durationSeconds: Int = 0,
    ): TimingOutcome {
        if (key.isBlank()) return TimingOutcome(status = TimingStatus.NO_KEY)
        if (!audio.isFile || audio.length() == 0L) {
            return TimingOutcome(status = TimingStatus.FAILED)
        }
        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .callTimeout(180, TimeUnit.SECONDS)
            .build()
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", GROQ_WHISPER_MODEL)
            .addFormDataPart("response_format", "verbose_json")
            .addFormDataPart("temperature", "0")
            .addFormDataPart("timestamp_granularities[]", "segment")
            .addFormDataPart(
                "file",
                audio.name,
                audio.asRequestBody("audio/mpeg".toMediaType()),
            )
            .build()
        var reply = groqAudioRequest(client, endpoint, key, body)
        if (reply.status == 429 || reply.status >= 500) {
            // Whisper uploads are expensive; one short pause usually clears a
            // per-minute limit without making the user wait for a full retry.
            runCatching { Thread.sleep(1_500L) }
            reply = groqAudioRequest(client, endpoint, key, body)
        }
        when {
            reply.status == 401 || reply.status == 403 ->
                return TimingOutcome(status = TimingStatus.KEY_REJECTED)
            reply.status == 429 -> return TimingOutcome(status = TimingStatus.RATE_LIMITED)
            reply.status < 0 || reply.status >= 500 ->
                return TimingOutcome(status = TimingStatus.NETWORK)
            reply.status !in 200..299 -> return TimingOutcome(status = TimingStatus.FAILED)
        }
        val root = reply.root ?: return TimingOutcome(status = TimingStatus.FAILED)
        val segments = root.path("segments")
        if (!segments.isArray) return TimingOutcome(status = TimingStatus.EMPTY)
        val starts = ArrayList<Double>()
        val spoken = ArrayList<Pair<Double, String>>()
        for (segment in segments) {
            val text = segment.path("text").asText("").trim()
            val start = segment.path("start").asDouble(-1.0)
            if (start < 0) continue
            starts += start
            if (text.isNotEmpty()) spoken += start to text
        }
        if (starts.isEmpty()) return TimingOutcome(status = TimingStatus.EMPTY)
        // Save Lyrics keeps the description's words and borrows only the
        // clock. A different line count is spread across the timed segments;
        // on a song in another language the transcript's own words are often
        // wrong, while the description is the published lyric text.
        val lrc = if (preferredText.isNotBlank()) {
            timedDescription(preferredText, starts, durationSeconds)
        } else {
            spoken.joinToString("\n") { (start, text) ->
                "[" + lrcTime(start) + "]" + text
            }
        }
        return TimingOutcome(
            lrc = lrc,
            status = if (lrc.isBlank()) TimingStatus.EMPTY else TimingStatus.SAVED,
        )
    }

    private fun timedDescription(
        plain: String,
        starts: List<Double>,
        durationSeconds: Int,
    ): String {
        val lines = plain.replace("\r\n", "\n").split("\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (lines.isEmpty() || starts.isEmpty()) return ""
        val anchors = starts.sorted()
        val times = DoubleArray(lines.size)
        when {
            lines.size == 1 -> times[0] = anchors[0]
            anchors.size == 1 -> {
                val end = maxOf(
                    anchors[0] + 1.0,
                    if (durationSeconds > 0) durationSeconds.toDouble() else anchors[0] + lines.size * 4.0,
                )
                val step = maxOf(0.05, (end - anchors[0]) / lines.size)
                for (index in lines.indices) times[index] = anchors[0] + step * index
            }
            else -> {
                val last = anchors.size - 1
                for (index in lines.indices) {
                    val position = index.toDouble() * last / (lines.size - 1)
                    val lower = position.toInt()
                    val upper = minOf(last, lower + 1)
                    val fraction = position - lower
                    times[index] =
                        anchors[lower] + (anchors[upper] - anchors[lower]) * fraction
                }
            }
        }
        return lines.indices.joinToString("\n") { index ->
            "[" + lrcTime(times[index]) + "]" + lines[index]
        }
    }

    private fun lrcTime(seconds: Double): String {
        val safe = seconds.coerceAtLeast(0.0)
        val minutes = (safe / 60).toInt()
        val rest = safe - minutes * 60
        return String.format(Locale.ROOT, "%02d:%05.2f", minutes, rest)
    }

    private data class AudioReply(val status: Int, val root: JsonNode?)

    private fun groqAudioRequest(
        client: OkHttpClient,
        endpoint: String,
        key: String,
        body: MultipartBody,
    ): AudioReply {
        return try {
            val request = Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer $key")
                .header("Accept", "application/json")
                .header("User-Agent", "ReelRelay/Android")
                .post(body)
                .build()
            client.newCall(request).execute().use { response ->
                val root = if (response.isSuccessful) {
                    runCatching {
                        MAPPER.readTree(response.body?.string().orEmpty())
                    }.getOrNull()
                } else {
                    null
                }
                AudioReply(response.code, root)
            }
        } catch (_: Exception) {
            AudioReply(-1, null)
        }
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
