package com.reelrelay.app

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
 * lyrics. A saved `.lrc` may also be transliterated phonetically through the
 * public Aksharamukha web API (never Groq); the words are never translated.
 */
object Lyrics {

    private const val MAX_LYRICS = 15_000
    private const val SEARCH_URL = "https://lrclib.net/api/search"
    private const val AKSHARAMUKHA_URL = "https://www.aksharamukha.com/api/public"
    private const val AKSHARAMUKHA_TARGET = "RomanColloquial"
    private const val ROMANIZE_CHUNK = 40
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

    enum class Source { DESCRIPTION, LRCLIB, CAPTIONS, NONE, ERROR }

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
    private val LRC_META = Regex(
        "^\\s*\\[(?:ar|ti|al|by|offset|re|ve|length|au):[^\\]]*]\\s*$",
        RegexOption.IGNORE_CASE,
    )
    private val SRT_TIME = Regex(
        "(\\d{1,2}):(\\d{2}):(\\d{2})[.,](\\d{1,3})" +
            "\\s*-->\\s*(\\d{1,2}):(\\d{2}):(\\d{2})[.,](\\d{1,3})",
    )
    private val HTML_TAG = Regex("<[^>]*>")
    private val NON_SPEECH = Regex(
        "^\\s*[\\[\\(♪♫]?\\s*(?:music|applause|laughter|chuckle|cheering|singing|" +
            "instrumental|inaudible|silence|sound effect|sfx|foreign|speaking)" +
            "\\b.*?[\\]\\)♪♫]?\\s*$",
        RegexOption.IGNORE_CASE,
    )
    private val BRACKETS = Regex("[\\[(\\{][^)\\]}]*[)\\]}]")
    private val NOISE = Regex(
        "\\b(instrumental|karaoke|tribute|cover|remix|reprise|acoustic|live|" +
            "sped\\s+up|slowed|nightcore)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val TITLE_BRACKETS = Regex(
        """[\(\[\{][^\)\]\}]{0,80}[\)\]\}]""",
    )
    private val TITLE_NOISE = Regex(
        """official|lyrics?\b|\baudio\b|\bvideo\b|visuali[sz]er|\bm/v\b|\bmv\b|""" +
            """remaster|\bhd\b|\bhq\b|\b4k\b|\b8k\b|explicit|clean|color.?coded|""" +
            """behind the scenes|performance""",
        RegexOption.IGNORE_CASE,
    )
    private val DESC_FIELD = Regex(
        """^\s*(artist|artists|singer|singers|singer\(s\)|vocal|vocals|""" +
            """composer|composers|music director|movie|film|album|song|song name|""" +
            """song title|track name|track|title)\s*[:：\-–—]\s*(.+?)\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val UNKNOWN_ARTISTS = setOf("unknown artist", "unknown creator", "unknown", "na", "n/a")
    private val UNKNOWN_TITLES = setOf("unknown title", "untitled", "unknown", "na", "n/a")
    private val DESC_KEYS = mapOf(
        "artist" to "artist",
        "artists" to "artist",
        "singer" to "artist",
        "singers" to "artist",
        "singer(s)" to "artist",
        "vocal" to "artist",
        "vocals" to "artist",
        "composer" to "composer",
        "composers" to "composer",
        "music director" to "composer",
        "movie" to "album",
        "film" to "album",
        "album" to "album",
        "song" to "title",
        "song name" to "title",
        "song title" to "title",
        "track name" to "title",
        "track" to "title",
        "title" to "title",
    )

    /**
     * Resolve lyrics for one track. Call from a background dispatcher only.
     *
     * Order: an explicit lyrics block in the description, then LRCLIB searched
     * with metadata gathered from the tags, title, uploader and description,
     * then the video's own captions (manual tracks over automatic ones, never
     * an English translation of a non-Latin song).
     */
    fun resolve(
        title: String,
        artist: String,
        album: String,
        duration: Int,
        description: String,
        captions: List<MediaCaption> = emptyList(),
        httpHeaders: Map<String, String> = emptyMap(),
        uploader: String = artist,
        composer: String = "",
        tags: Map<String, String> = emptyMap(),
    ): Result {
        val fromDescription = fromDescription(description)
        if (fromDescription.isNotBlank()) {
            return Result(Source.DESCRIPTION, fromDescription)
        }

        val effectiveTags = LinkedHashMap<String, String>()
        for ((key, value) in tags) {
            if (value.isNotBlank()) effectiveTags[key] = value.trim()
        }
        if (artist.isNotBlank() && effectiveTags["artist"].isNullOrBlank()) {
            effectiveTags["artist"] = artist.trim()
        }
        if (album.isNotBlank() && effectiveTags["album"].isNullOrBlank()) {
            effectiveTags["album"] = album.trim()
        }
        if (composer.isNotBlank() && effectiveTags["composer"].isNullOrBlank()) {
            effectiveTags["composer"] = composer.trim()
        }

        val candidates = metadataCandidates(
            title = title,
            uploader = uploader,
            tags = effectiveTags,
            description = description,
            metadata = effectiveTags,
        )
        var lrclibFailed = false
        if (candidates.isNotEmpty()) {
            val primary = candidates.first()
            val alternatives = candidates.drop(1)
            try {
                val result = fromLrclibResult(
                    primary.first,
                    primary.second,
                    primary.third,
                    duration,
                    alternatives,
                )
                if (result != null && result.available) return result
            } catch (_: Throwable) {
                lrclibFailed = true
            }
        }

        val captionResult = fromCaptions(captions, title, description, httpHeaders)
        if (captionResult != null && captionResult.available) return captionResult

        if (lrclibFailed) return Result(Source.ERROR)
        return Result(Source.NONE)
    }

    /** Use the video's own caption track as lyrics when one is usable. */
    internal fun fromCaptions(
        captions: List<MediaCaption>,
        title: String,
        description: String,
        httpHeaders: Map<String, String> = emptyMap(),
    ): Result? {
        if (captions.isEmpty()) return null
        val hint = scriptRatio("$title $description".take(4000)) >= 0.2
        val ordered = if (hint) {
            captions.sortedWith(
                compareBy({ it.automatic }, { it.code == "en" })
            )
        } else {
            captions
        }
        for (caption in ordered.take(8)) {
            if (hint && caption.code == "en") continue
            val srt = runCatching {
                SubtitleFetch.fetch(caption, httpHeaders, "srt")
            }.getOrNull().orEmpty()
            if (srt.isBlank()) continue
            val (plain, synced) = lyricsFromSrt(srt)
            if (plain.length < 20) continue
            if (hint && scriptRatio(plain) < 0.2) continue
            return Result(
                source = Source.CAPTIONS,
                plain = plain,
                synced = if (hasTimestamps(synced)) synced else "",
            )
        }
        return null
    }

    private data class CaptionCue(val start: Double, val body: String)

    private fun lyricsFromSrt(srt: String): Pair<String, String> {
        val plainLines = ArrayList<String>()
        val syncedLines = ArrayList<String>()
        val seen = HashSet<Pair<Int, String>>()
        for (cue in cuesFromSrt(srt)) {
            for (part in cue.body.replace("\n", " ").split("  ")) {
                val text = part.trim()
                if (text.isEmpty()) continue
                val key = Math.round(cue.start * 2.0).toInt() to text
                if (!seen.add(key)) continue
                plainLines += text
                syncedLines += lrcStamp(cue.start) + text
            }
        }
        return cleanLyrics(plainLines.joinToString("\n")) to syncedLines.joinToString("\n")
    }

    private fun cuesFromSrt(srt: String): List<CaptionCue> {
        val cues = ArrayList<CaptionCue>()
        var previous = ""
        val blocks = srt.replace("\r\n", "\n").split(Regex("\\r?\\n\\s*\\r?\\n"))
        for (block in blocks) {
            val lines = block.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue
            var timingIndex = -1
            var timing: MatchResult? = null
            for ((index, line) in lines.withIndex()) {
                val found = SRT_TIME.find(line)
                if (found != null) {
                    timing = found
                    timingIndex = index
                    break
                }
            }
            val match = timing ?: continue
            val bodyParts = ArrayList<String>()
            for (line in lines.drop(timingIndex + 1)) {
                var cleaned = HTML_TAG.replace(htmlUnescape(line), "").trim()
                cleaned = cleaned.trimStart('>').trim()
                if (cleaned.isEmpty()) continue
                if (NON_SPEECH.matches(cleaned)) continue
                bodyParts += cleaned
            }
            if (bodyParts.isEmpty()) continue
            val body = bodyParts.joinToString(" ")
            if (body == previous) continue
            previous = body
            val start = srtSeconds(
                match.groupValues[1],
                match.groupValues[2],
                match.groupValues[3],
                match.groupValues[4],
            )
            cues += CaptionCue(start, body)
        }
        return cues
    }

    private fun srtSeconds(hours: String, minutes: String, seconds: String, millis: String): Double {
        val ms = millis.padEnd(3, '0').take(3).toIntOrNull() ?: 0
        return (hours.toIntOrNull() ?: 0) * 3600.0 +
            (minutes.toIntOrNull() ?: 0) * 60.0 +
            (seconds.toIntOrNull() ?: 0) +
            ms / 1000.0
    }

    private fun lrcStamp(seconds: Double): String {
        val centiseconds = Math.round(seconds.coerceAtLeast(0.0) * 100.0).toInt()
        val minutes = centiseconds / 6000
        val rest = centiseconds % 6000
        return String.format(Locale.ROOT, "[%02d:%05.2f]", minutes, rest / 100.0)
    }

    private fun hasTimestamps(text: String): Boolean =
        text.lineSequence().any { LRC_STAMP.containsMatchIn(it) }

    private fun htmlUnescape(value: String): String = value
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&nbsp;", " ")

    /** Facts a description states explicitly, before any lyrics block. */
    internal fun descriptionMetadata(description: String): Map<String, String> {
        if (description.isBlank()) return emptyMap()
        val values = LinkedHashMap<String, String>()
        for (line in description.take(6000).replace("\r\n", "\n").replace("\r", "\n").split("\n")) {
            val stripped = line.trim()
            if (heading(stripped) || SECTION.matches(stripped)) {
                if (values.isNotEmpty()) break
                continue
            }
            val match = DESC_FIELD.matchEntire(stripped) ?: continue
            val target = DESC_KEYS[match.groupValues[1].lowercase(Locale.ROOT)] ?: continue
            val value = match.groupValues[2].trim(' ', '.', ',', '-', '–', '—', '|')
            if (value.isEmpty() || value.length > 120 || value.contains("http", ignoreCase = true)) {
                continue
            }
            val lowered = value.lowercase(Locale.ROOT)
            if (listOf("subscribe", "follow us", "download", "lyrics by", "©", "℗").any {
                    lowered.contains(it)
                }
            ) {
                continue
            }
            values.putIfAbsent(target, value)
        }
        return values
    }

    private fun joinMeta(value: String?, limit: Int = 160): String =
        value.orEmpty().trim().take(limit)

    private fun validArtist(value: String): Boolean {
        val text = value.trim()
        return text.isNotBlank() && text.lowercase(Locale.ROOT) !in UNKNOWN_ARTISTS
    }

    private fun validTitle(value: String): Boolean {
        val text = value.trim()
        return text.isNotBlank() && text.lowercase(Locale.ROOT) !in UNKNOWN_TITLES
    }

    private fun stripTitleNoise(title: String): String {
        var previous: String? = null
        var current = title
        while (previous != current) {
            previous = current
            current = TITLE_BRACKETS.replace(current) { match ->
                if (TITLE_NOISE.containsMatchIn(match.groupValues[1])) "" else match.value
            }
        }
        current = current.replace(Regex("""\s{2,}"""), " ")
        current = current.replace(Regex("""\s*[-–—]\s*$"""), "")
        return current.trim(' ', '.', '-', '–', '—')
    }

    /**
     * Ordered (artist, title, album) guesses for an LRCLIB search, mirroring
     * the web app: edited tags win, then title/uploader/description facts.
     */
    internal fun metadataCandidates(
        title: String,
        uploader: String,
        tags: Map<String, String>,
        description: String,
        metadata: Map<String, String> = emptyMap(),
    ): List<Triple<String, String, String>> {
        val rawUploader = uploader.trim()
        val topicChannel = rawUploader.lowercase(Locale.ROOT).endsWith("- topic")
        val cleanedUploader = if (topicChannel) {
            rawUploader.dropLast("- topic".length).trim()
        } else {
            rawUploader
        }

        val rawArtist = joinMeta(
            metadata["artist"] ?: metadata["artists"] ?: metadata["creator"],
        )
        val rawTitle = joinMeta(metadata["track"] ?: metadata["song_title"] ?: title, 240)
        var cleanTitle = stripTitleNoise(rawTitle).ifBlank { rawTitle }
        var guessedArtist = ""
        if (cleanTitle.isNotBlank() && cleanTitle.contains(" - ") &&
            (topicChannel || rawArtist.isBlank())
        ) {
            val parts = cleanTitle.split(" - ", limit = 2)
            if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                guessedArtist = parts[0].trim()
                cleanTitle = parts[1].trim()
            }
        }
        if (rawArtist.isNotBlank() &&
            cleanTitle.lowercase(Locale.ROOT).startsWith(rawArtist.lowercase(Locale.ROOT) + " - ")
        ) {
            cleanTitle = cleanTitle.substring(rawArtist.length + 3).trim()
        }

        val infoArtist = rawArtist
            .ifBlank { guessedArtist }
            .ifBlank { if (topicChannel) cleanedUploader else "" }
            .ifBlank { cleanedUploader }
        val facts = descriptionMetadata(description)

        val baseArtist = tags["artist"].orEmpty().ifBlank { infoArtist }
            .ifBlank { facts["artist"].orEmpty() }
            .trim()
        val baseTitle = tags["title"].orEmpty().ifBlank { cleanTitle }.trim()
        val baseAlbum = tags["album"].orEmpty()
            .ifBlank { metadata["album"].orEmpty() }
            .ifBlank { facts["album"].orEmpty() }
            .trim()
        val composer = tags["composer"].orEmpty()
            .ifBlank { metadata["composer"].orEmpty() }
            .ifBlank { facts["composer"].orEmpty() }
            .trim()

        val candidates = ArrayList<Triple<String, String, String>>()
        val seen = HashSet<Triple<String, String, String>>()

        fun add(artist: String, songTitle: String, album: String = "") {
            val cleanArtist = artist.trim()
            val cleanSong = songTitle.trim()
            val cleanAlbum = album.trim()
            if (!validArtist(cleanArtist) || !validTitle(cleanSong)) return
            val key = Triple(
                cleanArtist.lowercase(Locale.ROOT),
                cleanSong.lowercase(Locale.ROOT),
                cleanAlbum.lowercase(Locale.ROOT),
            )
            if (!seen.add(key)) return
            candidates += Triple(cleanArtist, cleanSong, cleanAlbum)
        }

        add(baseArtist, baseTitle, baseAlbum)
        add(baseArtist, baseTitle, "")
        if (facts["artist"].orEmpty().isNotBlank() ||
            facts["title"].orEmpty().isNotBlank() ||
            facts["album"].orEmpty().isNotBlank()
        ) {
            add(
                facts["artist"].orEmpty().ifBlank { baseArtist },
                facts["title"].orEmpty().ifBlank { baseTitle },
                facts["album"].orEmpty().ifBlank { baseAlbum },
            )
        }
        if (facts["artist"].orEmpty().isNotBlank()) {
            add(
                facts["artist"].orEmpty(),
                baseTitle,
                facts["album"].orEmpty().ifBlank { baseAlbum },
            )
        }
        if (facts["title"].orEmpty().isNotBlank()) {
            add(
                baseArtist,
                facts["title"].orEmpty(),
                facts["album"].orEmpty().ifBlank { baseAlbum },
            )
        }
        if (facts["album"].orEmpty().isNotBlank()) {
            add(baseArtist, baseTitle, facts["album"].orEmpty())
        }
        if (composer.isNotBlank() && !composer.equals(baseArtist, ignoreCase = true)) {
            add(composer, baseTitle, baseAlbum)
        }
        val firstArtist = baseArtist.split(",")[0].trim()
        if (firstArtist.isNotBlank() && !firstArtist.equals(baseArtist, ignoreCase = true)) {
            add(firstArtist, baseTitle, baseAlbum)
        }
        return candidates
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

    // ----------------------------------------- Aksharamukha transliteration --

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
     * This uses Aksharamukha (RomanColloquial target), not Groq. It is
     * transliteration, not translation: words and their order stay the same,
     * LRC timestamps stay in place, and Latin-script lines are untouched. A
     * failed request or an unexpected line count returns [text] unchanged, so
     * a sidecar never loses lyrics.
     */
    internal fun romanize(
        text: String,
        endpoint: String = AKSHARAMUKHA_URL,
    ): String {
        if (text.isBlank() || !needsRomanization(text)) return text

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
        // Only non-blank lines are sent. Blank lines are restored from the
        // input, so one blank line can never fail a whole song.
        val wanted = lines.indices.filter { lines[it].isNotBlank() }
        val converted = ArrayList<String>(wanted.size)
        for (indexes in wanted.chunked(ROMANIZE_CHUNK)) {
            val chunk = indexes.map { lines[it] }
            val batch = transliterateChunk(client, endpoint, chunk) ?: return text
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

    private fun hasNonLatin(text: String): Boolean {
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            if (Character.isLetter(codePoint)) {
                val script = Character.UnicodeScript.of(codePoint)
                if (script != Character.UnicodeScript.LATIN &&
                    script != Character.UnicodeScript.COMMON &&
                    script != Character.UnicodeScript.INHERITED
                ) {
                    return true
                }
            }
            index += Character.charCount(codePoint)
        }
        return false
    }

    /** True when one line explains the meaning instead of spelling the sound. */
    private fun lineLooksTranslated(source: String, output: String): Boolean {
        if (!hasNonLatin(source)) return false
        val words = Regex("[a-zA-Z']+").findAll(output.lowercase(Locale.ROOT))
            .map { it.value }.toList()
        if (words.isEmpty()) return false
        val sourceLatin = Regex("[a-zA-Z']+")
            .findAll(source.lowercase(Locale.ROOT))
            .map { it.value }
            .toSet()
        val stopHits = words.count { it in ENGLISH_STOPWORDS && it !in sourceLatin }
        val meaningHits = words.count { it in ENGLISH_MEANINGS && it !in sourceLatin }
        if (stopHits >= 2 || meaningHits >= 2) return true
        if (meaningHits == 1 && words.size <= 2) return true
        // "I love you" has only two stopwords but is clearly English prose.
        return words.size >= 2 && stopHits.toDouble() / words.size >= 0.5
    }

    private fun lineNeedsRepair(source: String, output: String): Boolean {
        if (source.isBlank()) return false
        val text = output.trim()
        if (text.isEmpty()) return true
        if (hasNonLatin(text)) return true
        return lineLooksTranslated(source, text)
    }

    /** True when the whole answer looks like an English translation. */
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
            if (lineLooksTranslated(source, output.getOrElse(index) { "" })) {
                flagged += 1
            }
        }
        if (checked == 0 || flagged == 0) return false
        if (checked <= 4) return flagged >= 1
        return flagged >= 2 && flagged.toDouble() / checked >= 0.15
    }

    /** Aksharamukha source script for the dominant non-Latin script. */
    private fun sourceScriptFor(text: String): String? {
        val counts = HashMap<String, Int>()
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            if (Character.isLetter(codePoint)) {
                val source = when (Character.UnicodeScript.of(codePoint)) {
                    Character.UnicodeScript.DEVANAGARI -> "Devanagari"
                    Character.UnicodeScript.BENGALI -> "Bengali"
                    Character.UnicodeScript.GURMUKHI -> "Gurmukhi"
                    Character.UnicodeScript.GUJARATI -> "Gujarati"
                    Character.UnicodeScript.ORIYA -> "Oriya"
                    Character.UnicodeScript.TAMIL -> "Tamil"
                    Character.UnicodeScript.TELUGU -> "Telugu"
                    Character.UnicodeScript.KANNADA -> "Kannada"
                    Character.UnicodeScript.MALAYALAM -> "Malayalam"
                    Character.UnicodeScript.SINHALA -> "Sinhala"
                    Character.UnicodeScript.ARABIC -> "Arabic"
                    Character.UnicodeScript.HEBREW -> "Hebrew"
                    Character.UnicodeScript.THAI -> "Thai"
                    Character.UnicodeScript.LAO -> "Lao"
                    Character.UnicodeScript.TIBETAN -> "Tibetan"
                    Character.UnicodeScript.KHMER -> "Khmer (Cambodian)"
                    Character.UnicodeScript.MYANMAR -> "Burmese (Myanmar)"
                    Character.UnicodeScript.CYRILLIC -> "Cyrillic (Russian)"
                    else -> null
                }
                if (source != null) counts[source] = (counts[source] ?: 0) + 1
            }
            index += Character.charCount(codePoint)
        }
        return counts.maxByOrNull { it.value }?.key
    }

    /**
     * Transliterate one small batch, then retry any line left in the original
     * script or translated into English. If it still fails after two retries
     * the whole answer is rejected rather than saving a mixed or partial
     * transliteration.
     */
    private fun transliterateChunk(
        client: OkHttpClient,
        endpoint: String,
        lines: List<String>,
    ): List<String>? {
        val mapped = requestTransliteration(client, endpoint, lines)
            ?.toMutableList() ?: return null
        var attempts = 0
        while (true) {
            val bad = lines.indices.filter { lineNeedsRepair(lines[it], mapped[it]) }
            if (bad.isEmpty()) break
            if (attempts >= 2) return null
            attempts += 1
            val repairSources = bad.map { lines[it] }
            val repaired = requestTransliteration(client, endpoint, repairSources)
                ?: return null
            for ((offset, position) in bad.withIndex()) {
                mapped[position] = repaired[offset]
            }
        }
        return mapped
    }

    /**
     * Call Aksharamukha once per run of lines that share a source script.
     * Latin-only lines and scripts without a source mapping stay untouched.
     * The reply must keep the exact line count, otherwise the batch fails.
     */
    private fun requestTransliteration(
        client: OkHttpClient,
        endpoint: String,
        lines: List<String>,
    ): List<String>? {
        val output = ArrayList<String>(lines.size)
        var index = 0
        while (index < lines.size) {
            val source = sourceScriptFor(lines[index])
            var end = index + 1
            while (end < lines.size && sourceScriptFor(lines[end]) == source) end++
            val run = lines.subList(index, end)
            if (source == null) {
                output.addAll(run)
            } else {
                val text = aksharamukhaRequest(client, endpoint, source, run)
                    ?: return null
                val converted = text.replace("\r\n", "\n").replace('\r', '\n')
                    .split("\n")
                if (converted.size != run.size) return null
                for (position in run.indices) {
                    val value = converted[position].trim()
                    if (run[position].isNotBlank() && value.isEmpty()) return null
                    output.add(value)
                }
            }
            index = end
        }
        return if (output.size == lines.size) output else null
    }

    /** GET the public Aksharamukha web API with transient-failure retries. */
    private fun aksharamukhaRequest(
        client: OkHttpClient,
        endpoint: String,
        source: String,
        lines: List<String>,
    ): String? {
        val base = endpoint.toHttpUrlOrNull() ?: return null
        val url = base.newBuilder()
            .addQueryParameter("source", source)
            .addQueryParameter("target", AKSHARAMUKHA_TARGET)
            .addQueryParameter("text", lines.joinToString("\n"))
            .build()
        for (attempt in 0..2) {
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("Accept", "text/plain")
                    .header("User-Agent", "ReelRelay/Android")
                    .get()
                    .build()
                client.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        return response.body?.string()
                    }
                    if (response.code != 429 && response.code < 500) return null
                }
            } catch (_: Exception) {
                // Network failure: retry below.
            }
            if (attempt < 2) {
                runCatching { Thread.sleep(1_000L * (attempt + 1)) }
            }
        }
        return null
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

    private data class LrclibQuery(
        val params: Map<String, String>,
        val artist: String,
        val title: String,
    )

    private fun fromLrclibResult(
        artist: String,
        title: String,
        album: String,
        duration: Int,
        alternatives: List<Triple<String, String, String>> = emptyList(),
    ): Result? {
        for (query in lrclibQueries(artist, title, album, alternatives)) {
            val records = search(query.params) ?: return null
            if (records.isEmpty()) continue
            val result = pick(records, query.artist, query.title, duration)
            if (result != null && result.available) return result
        }
        return null
    }

    /** Searches from broadest to narrowest, without duplicate requests. */
    private fun lrclibQueries(
        artist: String,
        title: String,
        album: String,
        alternatives: List<Triple<String, String, String>>,
    ): List<LrclibQuery> {
        val queries = ArrayList<LrclibQuery>()
        val seen = HashSet<List<Pair<String, String>>>()

        fun add(params: Map<String, String>, targetArtist: String, targetTitle: String) {
            val cleaned = LinkedHashMap<String, String>()
            for ((key, value) in params) {
                if (value.isNotBlank()) cleaned[key] = value.trim()
            }
            if (cleaned.isEmpty()) return
            val signature = cleaned.entries.sortedBy { it.key }.map { it.key to it.value }
            if (!seen.add(signature)) return
            queries += LrclibQuery(cleaned, targetArtist, targetTitle)
        }

        fun addPair(targetArtist: String, targetTitle: String, targetAlbum: String) {
            val structured = linkedMapOf(
                "track_name" to targetTitle,
                "artist_name" to targetArtist,
            )
            if (targetAlbum.isNotBlank()) structured["album_name"] = targetAlbum
            add(structured, targetArtist, targetTitle)
            add(linkedMapOf("q" to "$targetArtist $targetTitle"), targetArtist, targetTitle)
        }

        val baseAlbum = album.trim()
        addPair(artist, title, baseAlbum)
        if (baseAlbum.isNotBlank()) {
            add(
                linkedMapOf("track_name" to title, "artist_name" to artist),
                artist,
                title,
            )
        }
        for ((altArtist, altTitle, altAlbum) in alternatives) {
            if (!validArtist(altArtist) || !validTitle(altTitle)) continue
            addPair(altArtist, altTitle, altAlbum)
        }
        val cleanTitle = stripTitleNoise(title)
        if (cleanTitle.isNotBlank() && !cleanTitle.equals(title, ignoreCase = true)) {
            add(
                linkedMapOf("track_name" to cleanTitle, "artist_name" to artist),
                artist,
                cleanTitle,
            )
            add(linkedMapOf("q" to "$artist $cleanTitle"), artist, cleanTitle)
        }
        val fallback = cleanTitle.ifBlank { title }
        add(linkedMapOf("q" to fallback), artist, fallback)
        return queries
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
            val recordDuration = record.path("duration").asDouble(0.0).toInt()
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
            if (!hasTimestamps(synced)) synced = ""

            val score = titleScore * 3 + artistScore * 2 + durationScore(duration, recordDuration)
            if (score > bestScore) {
                bestScore = score
                best = Result(Source.LRCLIB, plain, synced)
            }
        }
        return best
    }

    private fun plainFromSynced(synced: String): String = synced
        .replace("\r\n", "\n")
        .split("\n")
        .filter { !LRC_META.matches(it) }
        .joinToString("\n") { LRC_STAMP.replace(it, "").trimEnd() }
        .trim()

    private fun cleanSynced(value: String): String = value
        .replace("\r\n", "\n")
        .split("\n")
        .filter { line -> !LRC_META.matches(line) && LRC_STAMP.containsMatchIn(line) }
        .joinToString("\n") { it.trimEnd() }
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
        var score = sequenceRatio(left, right)
        if (left.contains(right) || right.contains(left)) score = maxOf(score, 0.92)
        return score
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
        val overlap = (leftWords intersect rightWords).size.toDouble() / leftWords.size
        return maxOf(overlap, sequenceRatio(left, right) * 0.9)
    }

    private fun sequenceRatio(left: String, right: String): Double {
        if (left.isEmpty() && right.isEmpty()) return 1.0
        if (left.isEmpty() || right.isEmpty()) return 0.0
        var previous = IntArray(right.length + 1)
        var current = IntArray(right.length + 1)
        for (i in 1..left.length) {
            for (j in 1..right.length) {
                current[j] = if (left[i - 1] == right[j - 1]) {
                    previous[j - 1] + 1
                } else {
                    maxOf(previous[j], current[j - 1])
                }
            }
            val swap = previous
            previous = current
            current = swap
            current.fill(0)
        }
        return 2.0 * previous[right.length] / (left.length + right.length)
    }

    private fun core(value: String): String = normalize(BRACKETS.replace(value, " "))

    private fun normalize(value: String): String {
        val decomposed = java.text.Normalizer.normalize(
            value,
            java.text.Normalizer.Form.NFKD,
        )
        val plain = decomposed.replace(Regex("\\p{M}+"), "")
        return plain
            .lowercase(Locale.US)
            .replace("&", " and ")
            .replace("’", "'")
            .replace(Regex("[^\\p{L}\\p{N}']+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
