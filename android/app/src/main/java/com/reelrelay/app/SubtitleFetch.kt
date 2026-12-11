package com.reelrelay.app

import com.fasterxml.jackson.databind.ObjectMapper
import java.net.HttpURLConnection
import java.net.URL

/**
 * Fetches one caption track and turns it into SubRip or WebVTT.
 *
 * yt-dlp exposes WebVTT, SubRip or YouTube's JSON3 depending on the platform.
 * Only the small caption file is held in memory; nothing is written until the
 * repository saves the chosen sidecar next to the media.
 */
object SubtitleFetch {

    private val MAPPER = ObjectMapper()
    private val VTT_TIME = Regex(
        "(\\d{1,2}:\\d{2}:\\d{2}[.,]\\d{1,3}|\\d{1,2}:\\d{2}[.,]\\d{1,3})" +
            "\\s*-->\\s*" +
            "(\\d{1,2}:\\d{2}:\\d{2}[.,]\\d{1,3}|\\d{1,2}:\\d{2}[.,]\\d{1,3})",
    )
    private val TAG = Regex("<[^>]*>")

    /** Download and convert [caption] to [format] ("srt" or "vtt"). */
    fun fetch(
        caption: MediaCaption,
        headers: Map<String, String>,
        format: String,
    ): String {
        val raw = download(caption.url, headers)
        return if (format.lowercase() == "vtt") toVtt(raw, caption.ext) else toSrt(raw, caption.ext)
    }

    private fun download(url: String, headers: Map<String, String>): ByteArray {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 20_000
            requestMethod = "GET"
            instanceFollowRedirects = true
            setRequestProperty(
                "User-Agent",
                headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value
                    ?: DEFAULT_USER_AGENT,
            )
            setRequestProperty("Accept", "text/vtt, application/x-subrip, */*")
            headers.entries.firstOrNull { it.key.equals("Cookie", true) }?.let {
                setRequestProperty("Cookie", it.value)
            }
        }
        return try {
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("Subtitle download failed (${connection.responseCode}).")
            }
            connection.inputStream.use { it.readBytes() }
        } finally {
            connection.disconnect()
        }
    }

    internal fun toSrt(raw: ByteArray, ext: String): String {
        val text = String(raw, Charsets.UTF_8).removePrefix("\uFEFF")
        return when (ext.lowercase()) {
            "json3" -> srtFromJson3(text)
            "vtt", "webvtt" -> srtFromVtt(text)
            else -> text.trim().let { if (it.isEmpty()) "" else it + "\n" }
        }
    }

    internal fun toVtt(raw: ByteArray, ext: String): String {
        val text = String(raw, Charsets.UTF_8).removePrefix("\uFEFF")
        return if (ext.lowercase() in setOf("vtt", "webvtt")) {
            val body = text.replace("\r\n", "\n").trim()
            when {
                body.isEmpty() -> ""
                body.startsWith("WEBVTT") -> body + "\n"
                else -> "WEBVTT\n\n$body\n"
            }
        } else {
            srtToVtt(toSrt(raw, ext))
        }
    }

    private fun srtFromVtt(text: String): String {
        val blocks = text.trim().split(Regex("\\r?\\n\\s*\\r?\\n"))
        val cues = ArrayList<Triple<String, String, String>>()
        var previous = ""
        for (block in blocks) {
            var lines = block.lines().filter { it.isNotBlank() }
            if (lines.isEmpty()) continue
            if (lines.first().trim().uppercase().startsWith("WEBVTT")) lines = lines.drop(1)
            if (lines.isEmpty()) continue
            if (lines.first().trim().uppercase().startsWith("NOTE") ||
                lines.first().trim().uppercase().startsWith("STYLE") ||
                lines.first().trim().uppercase().startsWith("REGION")
            ) {
                continue
            }
            val timingIndex = lines.indexOfFirst { VTT_TIME.containsMatchIn(it) }
            if (timingIndex < 0) continue
            val match = VTT_TIME.find(lines[timingIndex]) ?: continue
            val body = cueText(lines.drop(timingIndex + 1))
            if (body.isEmpty() || body == previous) continue
            previous = body
            cues += Triple(clock(match.groupValues[1]), clock(match.groupValues[2]), body)
        }
        return renderSrt(cues)
    }

    private fun srtFromJson3(text: String): String {
        val root = runCatching { MAPPER.readTree(text) }.getOrNull() ?: return ""
        val events = root.path("events")
        if (!events.isArray) return ""
        data class Event(val start: Long, val end: Long, val body: String)

        val raw = ArrayList<Event>()
        for (event in events) {
            if (!event.isObject || !event.has("tStartMs")) continue
            val body = event.path("segs").joinToString("") { segment ->
                segment.path("utf8").asText("")
            }.lines().joinToString("\n") { it.trim() }.trim()
            if (body.isEmpty()) continue
            val start = event.path("tStartMs").asLong(0).coerceAtLeast(0)
            val duration = event.path("dDurationMs").asLong(0).coerceAtLeast(0)
            raw += Event(start, start + duration, body)
        }
        raw.sortBy { it.start }
        val cues = ArrayList<Triple<String, String, String>>()
        raw.forEachIndexed { index, event ->
            val end = if (event.end <= event.start) {
                val next = raw.getOrNull(index + 1)?.start ?: (event.start + 2_000)
                maxOf(event.start + 500, next)
            } else {
                event.end
            }
            cues += Triple(msClock(event.start), msClock(end), event.body)
        }
        return renderSrt(cues)
    }

    private fun cueText(lines: List<String>): String {
        val cleaned = ArrayList<String>()
        for (line in lines) {
            val value = TAG.replace(htmlUnescape(line), "").trim()
            if (value.isEmpty()) continue
            if (cleaned.isNotEmpty() && cleaned.last() == value) continue
            cleaned += value
        }
        return cleaned.joinToString("\n")
    }

    private fun renderSrt(cues: List<Triple<String, String, String>>): String {
        if (cues.isEmpty()) return ""
        return cues.mapIndexed { index, (start, end, body) ->
            "${index + 1}\n$start --> $end\n$body"
        }.joinToString("\n\n") + "\n"
    }

    private fun srtToVtt(srt: String): String {
        val body = srt.replace("\r\n", "\n").trim()
        if (body.isEmpty()) return ""
        val converted = body
            .replace(Regex("(?m)^(\\d{2}:\\d{2}:\\d{2}),(\\d{3})(\\s*-->)"), "$1.$2$3")
            .replace(Regex("(?m)(--> \\d{2}:\\d{2}:\\d{2}),(\\d{3})"), "$1.$2")
            .replace(Regex("(?m)^\\d+$\\n"), "")
        return "WEBVTT\n\n$converted\n"
    }

    private fun clock(value: String): String {
        val clean = value.trim().replace(",", ".")
        val parts = clean.split(":")
        val hours: String
        val minutes: String
        val seconds: String
        if (parts.size == 2) {
            hours = "0"
            minutes = parts[0]
            seconds = parts[1]
        } else {
            hours = parts[parts.size - 3]
            minutes = parts[parts.size - 2]
            seconds = parts[parts.size - 1]
        }
        val whole = seconds.substringBefore('.')
        val fraction = seconds.substringAfter('.', "0").padEnd(3, '0').take(3)
        return "%02d:%02d:%02d,%s".format(
            hours.toIntOrNull() ?: 0,
            minutes.toIntOrNull() ?: 0,
            whole.toIntOrNull() ?: 0,
            fraction,
        )
    }

    private fun msClock(millis: Long): String {
        val total = millis.coerceAtLeast(0)
        val hours = total / 3_600_000
        val minutes = (total % 3_600_000) / 60_000
        val seconds = (total % 60_000) / 1_000
        val ms = total % 1_000
        return "%02d:%02d:%02d,%03d".format(hours, minutes, seconds, ms)
    }

    private fun htmlUnescape(value: String): String = value
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&nbsp;", " ")
}
