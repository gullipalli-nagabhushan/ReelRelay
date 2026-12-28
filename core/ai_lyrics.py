"""Optional Groq-powered lyrics and tag assistance for audio downloads.

This feature is deliberately opt-in. ReelRelay first tries the free sources:
a lyrics block in the video description and, when enabled, LRCLIB. Only when
the user ticks an AI option does it call Groq:

* ``whisper-large-v3`` transcribes a short audio sample and returns timed
  segments, which become LRC lines for synchronized players.
* ``openai/gpt-oss-20b`` interprets the description (verbatim lyrics plus
  explicitly stated tags), formats the transcript, and can suggest a small
  number of missing tags.

The text model is never allowed to invent words. A formatted transcript is
accepted only when it preserves the words Whisper recognized; otherwise the
raw transcript is kept. Raw and formatted transcripts are returned separately.

Results, including "no lyrics", are cached in memory for the current server
session. Re-clicking the checkbox, opening the confirmation dialog and starting
the final download therefore reuse one Groq request instead of paying for the
same song repeatedly.

The API key stays on the server. Nothing is sent to Groq for video downloads,
and audio longer than ``GROQ_MAX_AUDIO_SECONDS`` (10 minutes by default) is
refused instead of being silently truncated. Phonetic transliteration does not
use Groq: it calls the public Aksharamukha web API instead.
"""

from __future__ import annotations

import hashlib
import json
import logging
import os
import random
import re
import shutil
import subprocess
import tempfile
import threading
import time
import unicodedata
from contextlib import contextmanager
from dataclasses import replace
from typing import Any, Iterator

import httpx

from . import config, lyrics
from .utils import clean_lyrics

logger = logging.getLogger(__name__)

_MAX_LYRICS = 15_000
_MIN_LYRICS = 20
_MAX_DESCRIPTION = 12_000
_ERROR_TTL = 60.0
_SEGMENT_CHUNK = 80
_NON_LATIN_MIN = 8
_NON_LATIN_RATIO = 0.2
_LRC_PREFIX = re.compile(r"^((?:\[\d{1,3}:\d{2}(?:[.,]\d{1,3})?\])+)(.*)$")
_ROMANIZE_CHUNK = 40
# Script name prefixes reported by unicodedata mapped to Aksharamukha's
# source script names.
_AKSHARAMUKHA_SOURCES = {
    "DEVANAGARI": "Devanagari",
    "BENGALI": "Bengali",
    "GURMUKHI": "Gurmukhi",
    "GUJARATI": "Gujarati",
    "ORIYA": "Oriya",
    "TAMIL": "Tamil",
    "TELUGU": "Telugu",
    "KANNADA": "Kannada",
    "MALAYALAM": "Malayalam",
    "SINHALA": "Sinhala",
    "ARABIC": "Arabic",
    "HEBREW": "Hebrew",
    "THAI": "Thai",
    "LAO": "Lao",
    "TIBETAN": "Tibetan",
    "KHMER": "Khmer (Cambodian)",
    "MYANMAR": "Burmese (Myanmar)",
    "CYRILLIC": "Cyrillic (Russian)",
}
# Function words that show a line was translated into English instead of
# spelled phonetically. Used only to reject a bad answer, never to edit it.
_ENGLISH_STOPWORDS = frozenset(
    {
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
    }
)
# Concrete English words a translation reaches for. A phonetic line may
# accidentally spell one of these, so a single hit is only suspicious on a very
# short line. Two or more hits mean the model wrote the meaning, not the sound.
_ENGLISH_MEANINGS = frozenset(
    {
        "book", "books", "love", "heart", "hearts", "flower", "flowers",
        "soul", "dream", "dreams", "heaven", "angel", "angels", "destiny",
        "forever", "together", "beautiful", "beauty", "memory", "memories",
        "scent", "fragrance", "moonlight", "sunshine", "sunlight", "starlight",
        "butterfly", "nightingale", "beloved", "darling", "sweetheart",
        "lonely", "loneliness", "happiness", "sorrow", "tears", "rainbow",
        "firefly", "mountain", "river", "garden", "village", "motherland",
    }
)
_TAG_FIELDS = (
    "title",
    "artist",
    "album",
    "year",
    "composer",
    "genre",
    "track",
    "disc",
    "copyright",
    "publisher",
    "isrc",
)


class GroqError(Exception):
    """A Groq request failed in a way the UI should explain."""


# --------------------------------------------------------------------------- #
# Small in-memory caches
# --------------------------------------------------------------------------- #


class _Cache:
    def __init__(self, ttl: float, size: int) -> None:
        self._ttl = ttl
        self._size = size
        self._lock = threading.Lock()
        self._entries: dict[str, tuple[float, lyrics.Result]] = {}

    def get(self, key: str) -> lyrics.Result | None:
        now = time.time()
        with self._lock:
            self._prune_locked(now)
            entry = self._entries.get(key)
            if entry is None:
                return None
            expires_at, result = entry
            if expires_at <= now:
                self._entries.pop(key, None)
                return None
            return result

    def put(self, key: str, result: lyrics.Result) -> None:
        ttl = _ERROR_TTL if result.retryable else self._ttl
        now = time.time()
        with self._lock:
            self._entries[key] = (now + ttl, result)
            self._prune_locked(now)
            while len(self._entries) > self._size:
                oldest = min(self._entries, key=lambda item: self._entries[item][0])
                self._entries.pop(oldest, None)

    def clear(self) -> None:
        with self._lock:
            self._entries.clear()

    def _prune_locked(self, now: float) -> None:
        expired = [key for key, (expires, _) in self._entries.items() if expires <= now]
        for key in expired:
            self._entries.pop(key, None)


_CACHE = _Cache(config.AI_LYRICS_CACHE_TTL, config.AI_LYRICS_CACHE_SIZE)
# Description interpretation is shared by the lyrics and tag paths, so both
# options cost one chat request when they are used together.
_DESC_CACHE: dict[str, tuple[float, dict[str, Any]]] = {}
_DESC_LOCK = threading.Lock()
# Groq free-tier limits are per account, not per song. Serialising extraction
# keeps several open tabs from firing the same request at once.
_EXTRACT_LOCK = threading.Lock()


# --------------------------------------------------------------------------- #
# Public status helpers
# --------------------------------------------------------------------------- #


def availability(info: dict[str, Any]) -> dict[str, Any]:
    """Describe whether the AI options can be used for this media."""
    duration = int(info.get("duration") or 0)
    max_seconds = config.GROQ_MAX_AUDIO_SECONDS
    configured = bool(config.AI_LYRICS_ENABLED and config.GROQ_API_KEY)
    ffmpeg_ok = bool(config.FFMPEG_OK)
    unknown_duration = duration <= 0
    too_long = duration >= max_seconds
    lyrics_enabled = configured and ffmpeg_ok and not too_long and not unknown_duration
    tags_enabled = configured and bool(str(info.get("description") or "").strip())

    if not config.AI_LYRICS_ENABLED:
        note = "AI assistance is turned off in this ReelRelay configuration."
    elif not config.GROQ_API_KEY:
        note = "Add GROQ_API_KEY to .env and restart to enable AI lyrics and tags."
    elif not ffmpeg_ok:
        note = "ffmpeg is required to prepare audio for AI lyrics; AI tags can still work."
    elif unknown_duration:
        note = "AI lyrics need a known duration so a safe audio sample can be prepared."
    elif too_long:
        minutes = max(1, max_seconds // 60)
        note = f"AI lyrics are only available for audio under {minutes} minutes."
    elif not tags_enabled:
        note = "This video has no description, so AI tags have nothing to read."
    else:
        minutes = max(1, max_seconds // 60)
        note = (
            f"Transcribes up to {minutes} minutes with Groq Whisper and formats the "
            "text without inventing missing words. AI tags only fill missing "
            "fields from facts stated in the description."
        )

    return {
        "enabled": lyrics_enabled,
        "lyrics_enabled": lyrics_enabled,
        "tags_enabled": tags_enabled,
        "configured": configured,
        "ffmpeg_ok": ffmpeg_ok,
        "too_long": too_long,
        "unknown_duration": unknown_duration,
        "duration": duration,
        "max_seconds": max_seconds,
        "note": note,
        "transcription_model": config.GROQ_WHISPER_MODEL,
        "text_model": config.GROQ_TEXT_MODEL,
    }


def cache_key(info: dict[str, Any], purpose: str = "lyrics") -> str:
    platform = str(info.get("_platform") or "youtube").lower()
    video_id = str(info.get("_video_id") or info.get("id") or "")
    url = str(info.get("_source_url") or info.get("webpage_url") or "")
    duration = int(info.get("duration") or 0)
    title = str(info.get("title") or "")[:160]
    # Bump this when the timing or extraction rules change. Without it an
    # in-process cache from the previous code can serve compressed timings
    # even though a fresh Whisper pass would span the whole song.
    version = "timings-2026-12"
    raw = f"{version}|{purpose}|{platform}|{video_id or url}|{duration}|{title}"
    return hashlib.sha1(raw.encode("utf-8", "replace")).hexdigest()


def payload(result: lyrics.Result, *, cached: bool = False) -> dict[str, Any]:
    """Turn a result into JSON for the browser (and for plan summaries)."""
    label = result.label or lyrics.describe(
        result.source, text=result.plain
    ).get("label", "")
    return {
        "status": result.source,
        "available": result.available,
        "synchronized": result.synchronized,
        "embedded": False,
        "characters": len(result.plain),
        "label": label,
        "language": result.language,
        "warnings": list(result.warnings),
        "cached": bool(cached),
        "text": result.plain,
        "synced": result.synced,
        "raw_transcript": result.raw,
        "formatted_transcript": result.formatted,
        "tags": result.tags,
        "description": result.description,
    }


def peek(info: dict[str, Any]) -> lyrics.Result | None:
    """Return a cached lyrics result without starting work."""
    return _CACHE.get(cache_key(info, "lyrics"))


def clear_cache() -> None:
    """Forget all cached AI results (tests and configuration changes)."""
    _CACHE.clear()
    with _DESC_LOCK:
        _DESC_CACHE.clear()


# --------------------------------------------------------------------------- #
# Resolution
# --------------------------------------------------------------------------- #


def resolve(
    info: dict[str, Any],
    tags: dict[str, str] | None = None,
    duration: int | None = None,
    *,
    use_ai: bool = True,
) -> tuple[lyrics.Result, bool]:
    """Return ``(result, cached)`` for one media item.

    Free lyrics are resolved before the lock. The remaining work is serialised
    so repeated clicks and parallel format cards share a single Groq request.
    ``use_ai=False`` returns the free result and never calls Groq.
    """
    tags = tags or {}
    if duration is None:
        duration = int(info.get("duration") or 0)
    key = cache_key(info, "lyrics")

    cached = _CACHE.get(key)
    if cached is not None:
        return cached, True

    free = lyrics.probe_result(info, tags, duration)
    if not use_ai:
        # Do not cache a free "no lyrics" outcome when AI was not requested:
        # the user may tick the AI box next and expect the transcription path.
        if free.available:
            # Timings are computed by synchronize() and must never be cached:
            # a stale copy could pin lines to an old, short sample.
            _CACHE.put(key, replace(free, synced="") if free.synced else free)
        return free, False

    # AI lyrics read the description first and transcribe only when it has no
    # lyrics block. LRCLIB is a last resort: a matching record can be a
    # translation in another language, which is not what the singer sings.
    with _EXTRACT_LOCK:
        cached = _CACHE.get(key)
        if cached is not None:
            return cached, True
        result = _extract(info, tags, duration)
        if not result.available and free.available:
            result = free
        # Cache the words only; a `.lrc` timing pass belongs to the caller.
        _CACHE.put(key, replace(result, synced="") if result.synced else result)
        return result, False


def _extract(
    info: dict[str, Any],
    tags: dict[str, str],
    duration: int,
) -> lyrics.Result:
    status = availability(info)
    if not status["lyrics_enabled"]:
        source = (
            lyrics.SOURCE_AI_TOO_LONG
            if status["too_long"]
            else lyrics.SOURCE_AI_UNAVAILABLE
        )
        return lyrics.Result(source=source, label=status["note"])

    warnings: list[str] = []
    description_data: dict[str, Any] = {}
    description = str(info.get("description") or "").strip()

    # The deterministic parser is free and precise when it matches, and it
    # now prefers the original-language block over an English translation.
    description_text = lyrics.from_description(info)
    if description_text:
        label = lyrics.describe(
            lyrics.SOURCE_DESCRIPTION, text=description_text
        )["label"]
        return lyrics.Result(
            source=lyrics.SOURCE_DESCRIPTION,
            plain=description_text,
            formatted=description_text,
            label=label,
        )

    if description:
        try:
            description_data = _description_data(info)
        except GroqError as exc:
            warnings.append(str(exc))
        else:
            warnings.extend(description_data.get("warnings") or [])
            candidate = _verbatim_lyrics(
                description_data.get("lyrics"), description
            )
            if candidate:
                label = lyrics.describe(
                    lyrics.SOURCE_AI_DESCRIPTION, text=candidate
                )["label"]
                return lyrics.Result(
                    source=lyrics.SOURCE_AI_DESCRIPTION,
                    plain=candidate,
                    formatted=candidate,
                    language=str(description_data.get("language") or ""),
                    warnings=tuple(warnings),
                    label=label,
                    tags=description_data.get("tags", {}),
                    description=description_data,
                )

    try:
        raw, language, segments = _transcribe(info, duration)
    except GroqError as exc:
        logger.info("AI lyrics transcription failed: %s", exc)
        return lyrics.Result(
            source=lyrics.SOURCE_AI_ERROR,
            label=str(exc),
            warnings=tuple(warnings),
            tags=description_data.get("tags", {}),
            description=description_data,
            retryable=True,
        )

    raw = clean_lyrics(raw, _MAX_LYRICS)
    if not _looks_like_vocals(raw):
        return lyrics.Result(
            source=lyrics.SOURCE_AI_NO_VOCALS,
            raw=raw,
            language=language,
            label=lyrics.describe(lyrics.SOURCE_AI_NO_VOCALS)["label"],
            warnings=tuple(warnings),
            tags=description_data.get("tags", {}),
            description=description_data,
        )

    try:
        plain, synced, has_lyrics, language, extra = _format_segments(
            segments, description_data=description_data, language=language
        )
    except GroqError as exc:
        warnings.append(str(exc))
        plain = "\n".join(
            segment["text"] for segment in segments if segment["text"].strip()
        )
        synced = _lrc_from_segments(segments, [segment["text"] for segment in segments])
        has_lyrics = True
    else:
        warnings.extend(extra)

    plain = clean_lyrics(plain, _MAX_LYRICS)
    synced = _clean_lrc(synced)
    if not has_lyrics or len(plain) < _MIN_LYRICS:
        return lyrics.Result(
            source=lyrics.SOURCE_AI_NO_VOCALS,
            raw=raw,
            formatted=plain,
            language=language,
            label=lyrics.describe(lyrics.SOURCE_AI_NO_VOCALS)["label"],
            warnings=tuple(warnings),
            tags=description_data.get("tags", {}),
            description=description_data,
        )

    if not _preserves_words(raw, plain):
        warnings.append(
            "The formatted transcript changed the recognized words, so the "
            "raw Whisper transcript was kept instead."
        )
        plain = raw
        synced = _lrc_from_segments(
            segments, [segment["text"] for segment in segments]
        )

    label = lyrics.describe(lyrics.SOURCE_AI_AUDIO, text=plain)["label"]
    if synced:
        label += " Timed LRC lines are included."
    return lyrics.Result(
        source=lyrics.SOURCE_AI_AUDIO,
        plain=plain,
        synced=synced,
        raw=raw,
        formatted=plain,
        language=language,
        label=label,
        warnings=tuple(warnings),
        tags=description_data.get("tags", {}),
        description=description_data,
    )


def synchronize(
    result: lyrics.Result,
    info: dict[str, Any],
    duration: int,
) -> lyrics.Result:
    """Add Whisper timings to a saved ``.lrc`` without losing its words.

    Save Lyrics is the only flow that calls Whisper. The description (or
    LRCLIB) still supplies the text; when the line counts match, those lines
    are paired with Whisper's timings. Otherwise Whisper's formatted transcript
    is used so the file is still synchronized. Any failure returns ``result``
    unchanged, so a sidecar never loses lyrics.
    """
    if not result.available or result.synced:
        return result
    status = availability(info)
    if not status["lyrics_enabled"]:
        return result

    try:
        _raw, language, segments = _transcribe(info, duration)
    except GroqError as exc:
        logger.info("Timed lyrics transcription failed: %s", exc)
        return result
    if not segments:
        return result

    # Keep the description's words and borrow only Whisper's clock. Replacing
    # them with the transcript loses the author's line breaks and, on songs in
    # another language, can keep a mistranscribed intro instead of the real
    # lyrics. If the line counts differ, spread the described lines across the
    # timed segments so the file is still synchronized.
    description_lines = [line for line in result.plain.splitlines() if line.strip()]
    if description_lines:
        synced = _timed_description(result.plain, segments, duration)
        if synced:
            return replace(result, synced=_clean_lrc(synced))
        return result

    try:
        description_data = (
            _description_data(info)
            if str(info.get("description") or "").strip()
            else {}
        )
    except GroqError:
        description_data = {}
    try:
        _plain, synced, _has, _language, _warnings = _format_segments(
            segments, description_data=description_data, language=language
        )
    except GroqError:
        synced = _lrc_from_segments(
            segments, [segment["text"] for segment in segments]
        )
    if not synced:
        return result
    return replace(result, synced=_clean_lrc(synced))


def _timed_description(
    plain: str,
    segments: list[dict[str, Any]],
    duration: int,
) -> str:
    """Put a description's lines on Whisper's timeline without changing them."""
    lines = [line.rstrip() for line in plain.replace("\r\n", "\n").split("\n")]
    used = [line for line in lines if line.strip()]
    if not used:
        return ""

    starts: list[float] = []
    for segment in segments:
        if not str(segment.get("text") or "").strip():
            continue
        try:
            starts.append(max(0.0, float(segment.get("start") or 0.0)))
        except (TypeError, ValueError):
            continue
    starts.sort()
    if not starts:
        return ""

    if len(used) == 1:
        times = [starts[0]]
    elif len(starts) == 1:
        end = max(starts[0] + 1.0, float(duration or 0))
        step = max(0.05, (end - starts[0]) / len(used))
        times = [starts[0] + step * index for index in range(len(used))]
    else:
        last = len(starts) - 1
        times = []
        for index in range(len(used)):
            position = index * last / (len(used) - 1)
            lower = int(position)
            upper = min(last, lower + 1)
            fraction = position - lower
            times.append(
                starts[lower] + (starts[upper] - starts[lower]) * fraction
            )

    timed = []
    next_time = 0
    for line in lines:
        if not line.strip():
            continue
        timed.append(f"{_lrc_timestamp(times[next_time])}{line.strip()}")
        next_time += 1
    return "\n".join(timed)


# --------------------------------------------------------------------------- #
# Description interpretation (GPT OSS 20B)
# --------------------------------------------------------------------------- #


def _description_data(info: dict[str, Any]) -> dict[str, Any]:
    """Interpret the description once per media item, with a short cache."""
    key = cache_key(info, "description")
    now = time.time()
    with _DESC_LOCK:
        entry = _DESC_CACHE.get(key)
        if entry and entry[0] > now:
            return entry[1]

    data = _interpret_description(
        str(info.get("description") or ""),
        title=str(info.get("title") or ""),
        artist=str(info.get("artist") or ""),
    )
    with _DESC_LOCK:
        _DESC_CACHE[key] = (now + config.AI_LYRICS_CACHE_TTL, data)
        while len(_DESC_CACHE) > config.AI_LYRICS_CACHE_SIZE:
            oldest = min(_DESC_CACHE, key=lambda item: _DESC_CACHE[item][0])
            _DESC_CACHE.pop(oldest, None)
    return data


def _interpret_description(description: str, *, title: str, artist: str) -> dict[str, Any]:
    """Extract only facts and verbatim lyrics from a written description."""
    system = (
        "You read a video description for a music download. Return one JSON "
        "object with exactly these keys: language, genre, mood, artist, title, "
        "album, year, composer, track, disc, copyright, publisher, isrc, "
        "has_lyrics, lyrics, inferred_tags, warnings. "
        "Copy a value only when the description states it; never guess artist, "
        "title, album, year, composer, track, disc, copyright, publisher or "
        "ISRC. Use an empty string for unknown values. "
        "title must be the song's own name, never the video title. album is the "
        "movie or album name. composer is the music director or songwriter. "
        "artist is the singer or performers. publisher and copyright are the "
        "label or rights line. year is the release year. These details are "
        "required whenever the description states them. "
        "genre and mood may be inferred; list those field names in inferred_tags. "
        "Set has_lyrics to true only when the description contains the actual "
        "lyric text, not a credit line such as 'Lyrics: Stock Aitken Waterman'. "
        "When has_lyrics is true, copy the complete lyric block verbatim into "
        "the lyrics field, preserving every word and line break. Keep lyrics in "
        "their original language and script; if the description puts a "
        "translation, transliteration or romanization next to the original, "
        "copy only the original-language block, never the English translation. "
        "Never invent, complete, translate, paraphrase or guess lyrics. "
        "warnings is an array of short strings; use [] when there are none."
    )
    user = (
        f"Video title: {title}\n"
        f"Channel / artist: {artist}\n\n"
        f"Description:\n{description[:_MAX_DESCRIPTION]}"
    )
    content = _chat(
        [{"role": "system", "content": system}, {"role": "user", "content": user}]
    )
    data = _json_object(content)

    values = {field: _clip(data.get(field), 200) for field in _TAG_FIELDS}
    values["year"] = _year(values["year"])
    values["isrc"] = _isrc(values["isrc"])
    inferred = {
        item
        for item in _string_list(data.get("inferred_tags"), limit=len(_TAG_FIELDS))
        if item in _TAG_FIELDS
    }
    tags = _supported_tags(values, description, inferred)

    return {
        "language": _clip(data.get("language"), 40),
        "genre": values["genre"],
        "mood": _clip(data.get("mood"), 80),
        "artist": _clip(data.get("artist"), 200),
        "title": _clip(data.get("title"), 200),
        "has_lyrics": bool(data.get("has_lyrics")),
        "lyrics": str(data.get("lyrics") or ""),
        "tags": tags,
        "inferred_tags": sorted(inferred),
        "warnings": _string_list(data.get("warnings")),
    }


def _supported_tags(
    values: dict[str, str], description: str, inferred: set[str]
) -> dict[str, str]:
    """Keep a tag only when the description actually supports it.

    Text fields must appear in the description. A year must appear as a
    four-digit number, track/disc must follow their label, and ISRC must be a
    valid-looking code. ``genre`` is the one field that may be inferred, and
    only when the model listed it in ``inferred_tags``.
    """
    supported: dict[str, str] = {}
    lowered = description.casefold()
    normalized = _match_text(description)
    for field, value in values.items():
        if not value:
            continue
        if field == "isrc":
            if value.casefold() not in lowered:
                continue
        elif field == "year":
            if not re.search(rf"\b{re.escape(value)}\b", description):
                continue
        elif field in ("track", "disc"):
            if not re.search(
                rf"\b{field}\b[^\n]{{0,16}}\b{re.escape(value)}\b", lowered
            ):
                continue
        elif field == "genre" and field in inferred:
            pass
        elif _match_text(value) not in normalized:
            continue
        supported[field] = value
    return supported


def enrich_tags(
    info: dict[str, Any], existing: dict[str, str]
) -> tuple[dict[str, str], dict[str, dict[str, Any]], list[str]]:
    """Suggest tags from facts stated in the description.

    Returns ``(values, details, warnings)``. Every value is either a fact stated
    in the description or an explicitly marked genre inference. The caller
    decides what to replace: the web AI-fill button applies all returned values
    because the description is authoritative for song name, movie/album,
    composer, artists, publisher, copyright and year. This function never
    raises; a failed description call simply returns no suggestions.
    """
    status = availability(info)
    if not status["configured"] or not status["tags_enabled"]:
        return {}, {}, []

    try:
        # Groq limits are per account, and a transcription can run for minutes.
        # Sharing the extraction lock keeps tag suggestions from racing it.
        with _EXTRACT_LOCK:
            data = _description_data(info)
    except GroqError as exc:
        return {}, {}, [str(exc)]

    inferred = set(data.get("inferred_tags") or [])
    values: dict[str, str] = {}
    details: dict[str, dict[str, Any]] = {}
    for field, value in (data.get("tags") or {}).items():
        if not value:
            continue
        values[field] = value
        details[field] = {
            "value": value,
            "inferred": field in inferred,
            "source": "description",
        }
    return values, details, list(data.get("warnings") or [])


def _verbatim_lyrics(candidate: Any, description: str) -> str:
    """Accept an AI lyrics block only when its lines exist in the description."""
    text = clean_lyrics(
        lyrics.strip_translation_sections(str(candidate or "")), _MAX_LYRICS
    )
    if len(text) < 40:
        return ""
    # A description may offer the original script plus an English translation.
    # The model is told to keep the original, but if it chooses the translation
    # while a real non-Latin block is present, refuse it: a translated line is
    # not what the singer sings.
    if _non_latin_ratio(text) < 0.2 and _has_non_latin_block(description):
        logger.info("Description lyrics looked translated; ignoring that block")
        return ""
    source = _match_text(description)
    lines = [line for line in text.splitlines() if len(_match_text(line)) >= 8]
    if len(lines) < 2:
        return ""
    hits = sum(1 for line in lines if _match_text(line) in source)
    if hits != len(lines):
        return ""
    return text


def _non_latin_ratio(text: str) -> float:
    """Share of alphabetic characters that use a non-Latin script."""
    letters = [char for char in str(text or "") if char.isalpha()]
    if not letters:
        return 0.0
    non_latin = sum(
        1
        for char in letters
        if not unicodedata.name(char, "").startswith("LATIN")
    )
    return non_latin / len(letters)


def _has_non_latin_block(description: str, minimum_lines: int = 2) -> bool:
    """True when the description has a run of real non-Latin lines.

    Two consecutive lines of 8+ letters are enough. Credits or a translated
    title rarely form that shape, while an original-language lyrics block does.
    """
    run = 0
    for line in str(description or "").splitlines():
        stripped = line.strip()
        if len(stripped) >= 8 and _non_latin_ratio(stripped) >= 0.2:
            run += 1
            if run >= minimum_lines:
                return True
        else:
            run = 0
    return False


def _match_text(value: str) -> str:
    text = value.casefold().replace("’", "'")
    text = re.sub(r"[^\w']+", " ", text, flags=re.UNICODE)
    return re.sub(r"\s+", " ", text).strip()


def _clip(value: Any, limit: int) -> str:
    return str(value or "").strip()[:limit]


def _year(value: str) -> str:
    match = re.search(r"\b(?:19|20)\d{2}\b", value)
    return match.group(0) if match else "" if value else ""


def _isrc(value: str) -> str:
    compact = re.sub(r"[^A-Za-z0-9]", "", value).upper()
    return compact if re.fullmatch(r"[A-Z]{2}[A-Z0-9]{3}\d{7}", compact) else ""


# --------------------------------------------------------------------------- #
# Audio transcription (Whisper Large v3)
# --------------------------------------------------------------------------- #


def _transcribe(
    info: dict[str, Any], duration: int
) -> tuple[str, str, list[dict[str, Any]]]:
    with _audio_sample(info, duration) as sample:
        size = os.path.getsize(sample)
        if size > config.GROQ_MAX_AUDIO_BYTES:
            raise GroqError(
                "The audio sample is larger than Groq's 25 MB upload limit."
            )
        with open(sample, "rb") as handle:
            data = handle.read()

    response = _request(
        "POST",
        "/audio/transcriptions",
        files={"file": (os.path.basename(sample), data, "audio/mpeg")},
        data={
            "model": config.GROQ_WHISPER_MODEL,
            "response_format": "verbose_json",
            "temperature": "0",
        },
        timeout=config.GROQ_TIMEOUT,
    )
    try:
        body = response.json()
    except ValueError as exc:
        raise GroqError("Groq returned an invalid transcription response.") from exc
    if not isinstance(body, dict):
        raise GroqError("Groq returned an invalid transcription response.")

    text = str(body.get("text") or "").strip()
    language = str(body.get("language") or "").strip()
    segments: list[dict[str, Any]] = []
    for item in body.get("segments") or []:
        if not isinstance(item, dict):
            continue
        segment_text = str(item.get("text") or "").strip()
        if not segment_text:
            continue
        try:
            start = float(item.get("start") or 0)
        except (TypeError, ValueError):
            start = 0.0
        segments.append({"start": max(0.0, start), "text": segment_text})
    if not segments and text:
        segments = [{"start": 0.0, "text": text}]
    if not text:
        text = " ".join(segment["text"] for segment in segments)
    return text, language, segments


@contextmanager
def _audio_sample(info: dict[str, Any], duration: int) -> Iterator[str]:
    """Write a short mono MP3 sample to a temporary directory."""
    if not config.FFMPEG:
        raise GroqError("ffmpeg is required to prepare audio for AI lyrics.")

    # Imported lazily: download.py imports this module, and ytdlp imports it
    # for availability metadata. Keeping the import local avoids a circular
    # import at start-up.
    from .download import _ffmpeg_base, _ffmpeg_input
    from .ytdlp import UnavailableError, find_audio_format

    try:
        source = find_audio_format(info, None, allow_progressive=True)
    except UnavailableError as exc:
        raise GroqError("This link did not expose an audio stream to transcribe.") from exc

    platform = str(info.get("_platform") or "youtube").lower()
    tempdir = tempfile.mkdtemp(prefix="reelrelay-ai-lyrics-")
    output = os.path.join(tempdir, "sample.mp3")
    cleanups: list[Any] = []
    seconds = max(1, min(duration or config.GROQ_MAX_AUDIO_SECONDS, config.GROQ_MAX_AUDIO_SECONDS))
    try:
        try:
            command = _ffmpeg_base() + _ffmpeg_input(
                source,
                platform,
                cleanups=cleanups,
                content_type="audio/mpeg",
                label="AI lyrics sample",
            )
        except Exception as exc:  # noqa: BLE001 - wrap into a friendly error
            raise GroqError("Could not prepare the audio sample with ffmpeg.") from exc
        command += [
            "-t",
            str(seconds),
            "-vn",
            "-ac",
            "1",
            "-ar",
            "16000",
            "-b:a",
            "48k",
            "-f",
            "mp3",
            output,
        ]
        creationflags = 0
        if os.name == "nt":
            creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        try:
            completed = subprocess.run(
                command,
                stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.PIPE,
                timeout=config.GROQ_AUDIO_TIMEOUT,
                creationflags=creationflags,
                check=False,
            )
        except subprocess.TimeoutExpired as exc:
            raise GroqError("Preparing the audio sample took too long.") from exc
        if completed.returncode != 0:
            detail = completed.stderr.decode("utf-8", "replace").strip().splitlines()
            logger.info("AI audio sample failed: %s", detail[-1] if detail else "")
            raise GroqError("Could not extract an audio sample for transcription.")
        if not os.path.isfile(output) or os.path.getsize(output) == 0:
            raise GroqError("The extracted audio sample was empty.")
        yield output
    finally:
        for cleanup in reversed(cleanups):
            try:
                cleanup()
            except Exception:  # noqa: BLE001 - best effort
                pass
        shutil.rmtree(tempdir, ignore_errors=True)


# --------------------------------------------------------------------------- #
# Transcript formatting (GPT OSS 20B)
# --------------------------------------------------------------------------- #


def _format_segments(
    segments: list[dict[str, Any]],
    *,
    description_data: dict[str, Any] | None = None,
    language: str = "",
) -> tuple[str, str, bool, str, list[str]]:
    """Return ``(plain, synced, has_lyrics, language, warnings)``.

    Whisper segments already carry timings. The text model is asked to add
    punctuation and capitalization to each numbered segment without merging,
    splitting or dropping lines. Any segment whose words changed is replaced
    with the raw Whisper text, so the LRC timings always describe the words
    that are actually written.
    """
    context = description_data or {}
    warnings: list[str] = []
    texts: list[str] = []
    has_lyrics = False
    detected_language = language

    hints = []
    if language:
        hints.append(f"Whisper language: {language}")
    if context.get("title"):
        hints.append(f"Song title hint: {context['title']}")
    if context.get("artist"):
        hints.append(f"Artist hint: {context['artist']}")
    prefix = "\n".join(hints)

    system = (
        "You format numbered transcript segments from a song. Return one JSON "
        "object with exactly these keys: segments, has_lyrics, language, "
        "warnings. "
        "segments must be an array of objects {\"index\": integer, \"text\": "
        "string}, one for every input index, in the same order. "
        "Improve punctuation and capitalization only. Keep every recognized "
        "word and never add, complete, merge, split, reorder, translate, "
        "transliterate, paraphrase or guess lyrics. Keep each segment in the "
        "original language and script Whisper used, including English words. "
        "If a word is unclear, keep the original word or mark it [unclear]. "
        "If the transcript is speech, noise, an "
        "instrumental, or has no sung words, set has_lyrics to false and use "
        "empty text for every segment. warnings is an array of short strings. "
        "Return only the JSON object."
    )

    for start_index in range(0, len(segments), _SEGMENT_CHUNK):
        chunk = segments[start_index : start_index + _SEGMENT_CHUNK]
        numbered = "\n".join(
            f"{start_index + offset}\t{segment['text']}"
            for offset, segment in enumerate(chunk)
        )
        user = (prefix + "\n\n" if prefix else "") + "Segments:\n" + numbered
        try:
            content = _chat(
                [
                    {"role": "system", "content": system},
                    {"role": "user", "content": user},
                ]
            )
            data = _json_object(content)
            returned = data.get("segments")
            formatted_map: dict[int, str] = {}
            if isinstance(returned, list):
                for item in returned:
                    if not isinstance(item, dict):
                        continue
                    try:
                        index = int(item.get("index"))
                    except (TypeError, ValueError):
                        continue
                    formatted_map[index] = str(item.get("text") or "")
            expected = set(range(start_index, start_index + len(chunk)))
            if set(formatted_map) != expected:
                raise GroqError("The formatter did not return the same segments.")
            if data.get("has_lyrics"):
                has_lyrics = True
            detected_language = str(data.get("language") or detected_language).strip()[:40]
            warnings.extend(_string_list(data.get("warnings")))
        except GroqError as exc:
            warnings.append(
                "The formatter response could not be used for one part of the "
                "transcript; raw Whisper text was kept there."
            )
            logger.info("Transcript formatting failed: %s", exc)
            formatted_map = {
                start_index + offset: segment["text"]
                for offset, segment in enumerate(chunk)
            }
            has_lyrics = has_lyrics or _looks_like_vocals(
                " ".join(segment["text"] for segment in chunk)
            )

        for offset, segment in enumerate(chunk):
            index = start_index + offset
            candidate = clean_lyrics(formatted_map.get(index, segment["text"]))
            if not _preserves_words(segment["text"], candidate, per_line=True):
                candidate = segment["text"]
            texts.append(candidate)

    plain = clean_lyrics("\n".join(text for text in texts if text.strip()), _MAX_LYRICS)
    synced = _lrc_from_segments(segments, texts)
    if not has_lyrics and plain:
        has_lyrics = _looks_like_vocals(plain)
    return plain, synced, has_lyrics, detected_language, warnings


def _lrc_from_segments(
    segments: list[dict[str, Any]], texts: list[str]
) -> str:
    lines = []
    for segment, text in zip(segments, texts):
        cleaned = clean_lyrics(text)
        if not cleaned:
            continue
        lines.append(f"{_lrc_timestamp(segment['start'])}{cleaned}")
    return "\n".join(lines)


def _lrc_timestamp(seconds: float) -> str:
    total_centiseconds = max(0, int(round(float(seconds) * 100)))
    minutes, remainder = divmod(total_centiseconds, 6000)
    return f"[{minutes:02d}:{remainder / 100:05.2f}]"


def _clean_lrc(value: str) -> str:
    return "\n".join(
        line.rstrip()
        for line in str(value or "").replace("\r\n", "\n").split("\n")
        if re.match(r"^\[\d{1,3}:\d{2}(?:[.,]\d{1,3})?\]", line)
    )


def _looks_like_vocals(text: str) -> bool:
    if len(text) < _MIN_LYRICS:
        return False
    words = re.findall(r"[^\W_]+", text, flags=re.UNICODE)
    return len(words) >= 4


def _word_tokens(text: str) -> list[str]:
    cleaned = re.sub(r"[\[\(][^\]\)]{0,40}[\]\)]", " ", text)
    return re.findall(r"[^\W_]+(?:'[^\W_]+)?", cleaned.casefold(), flags=re.UNICODE)


def _preserves_words(raw: str, formatted: str, *, per_line: bool = False) -> bool:
    """Reject a formatter response that invented or dropped text.

    Per line the token sequence must be identical: formatting may change
    punctuation and capitalization, but not add, drop or reorder a word.
    """
    raw_tokens = _word_tokens(raw)
    formatted_tokens = _word_tokens(formatted)
    if per_line:
        return raw_tokens == formatted_tokens
    if not raw_tokens:
        return not formatted_tokens
    minimum = max(4, int(len(raw_tokens) * 0.5))
    if len(formatted_tokens) < minimum:
        return False
    extra = set(formatted_tokens) - set(raw_tokens) - {"unclear"}
    allowed = max(3, int(len(set(formatted_tokens)) * 0.08))
    return len(extra) <= allowed


# --------------------------------------------------------------------------- #
# Phonetic transliteration (Aksharamukha)
# --------------------------------------------------------------------------- #


def _needs_romanization(text: str) -> bool:
    """True when the lyrics use a non-Latin script that should be romanized."""
    letters = [char for char in str(text or "") if char.isalpha()]
    if not letters:
        return False
    non_latin = sum(
        1
        for char in letters
        if not unicodedata.name(char, "").startswith("LATIN")
    )
    return (
        non_latin >= _NON_LATIN_MIN
        and non_latin / len(letters) >= _NON_LATIN_RATIO
    )


def _has_non_latin(text: str) -> bool:
    return any(
        not unicodedata.name(char, "").startswith("LATIN")
        for char in str(text or "")
        if char.isalpha()
    )


def _line_looks_translated(source: str, output: str) -> bool:
    """Per-line translation check.

    A whole-song check could accept a few translated lines as long as most of
    the answer was phonetic. A single translated line is still wrong, so each
    line is checked on its own before the answer is accepted.
    """
    if not _has_non_latin(source):
        return False
    text = str(output or "").casefold()
    words = re.findall(r"[a-zA-Z']+", text)
    if not words:
        return False
    source_latin = set(re.findall(r"[a-zA-Z']+", str(source).casefold()))
    stop_hits = sum(
        1 for word in words if word in _ENGLISH_STOPWORDS and word not in source_latin
    )
    meaning_hits = sum(
        1 for word in words if word in _ENGLISH_MEANINGS and word not in source_latin
    )
    if stop_hits >= 2 or meaning_hits >= 2:
        return True
    if meaning_hits == 1 and len(words) <= 2:
        return True
    # "I love you" has only two stopwords but is clearly English prose.
    if len(words) >= 2 and stop_hits / len(words) >= 0.5:
        return True
    return False


def _line_needs_repair(source: str, output: str) -> bool:
    """True when a romanized line kept its script or was translated."""
    if not str(source or "").strip():
        return False
    text = str(output or "").strip()
    if not text:
        return True
    if _has_non_latin(text):
        return True
    return _line_looks_translated(source, text)


def _looks_translated(original: list[str], output: list[str]) -> bool:
    """True when the answer looks like an English translation.

    A phonetic line may contain an English loanword, so a single common word
    is allowed. Several function words in most non-Latin lines mean the model
    explained the meaning instead of spelling the sound. A concrete meaning
    word ("book" for പുസ്തകം) is also rejected when it fills a short line or
    repeats across the song, which catches a lone translated word that the
    function-word check used to miss.
    """
    checked = 0
    flagged = 0
    for source, value in zip(original, output):
        if not _has_non_latin(source):
            continue
        checked += 1
        if _line_looks_translated(source, value):
            flagged += 1
    if not checked or not flagged:
        return False
    if checked <= 4:
        return flagged >= 1
    return flagged >= 2 and flagged / checked >= 0.15


def _dominant_script_source(text: str) -> str | None:
    """Aksharamukha source script for the dominant non-Latin script in [text]."""
    counts: dict[str, int] = {}
    for char in str(text or ""):
        if not char.isalpha():
            continue
        name = unicodedata.name(char, "")
        prefix = name.split(" ", 1)[0] if name else ""
        source = _AKSHARAMUKHA_SOURCES.get(prefix)
        if source:
            counts[source] = counts.get(source, 0) + 1
    if not counts:
        return None
    return max(counts, key=counts.get)


def _aksharamukha(source: str, text: str) -> str | None:
    """One Aksharamukha web API transliteration; ``None`` on failure."""
    params = {
        "source": source,
        "target": config.AKSHARAMUKHA_TARGET,
        "text": text,
    }
    headers = {"Accept": "text/plain", "User-Agent": "ReelRelay"}
    last_error: object = None
    for attempt in range(3):
        try:
            with httpx.Client(
                timeout=config.AKSHARAMUKHA_TIMEOUT,
                follow_redirects=True,
            ) as client:
                response = client.get(
                    config.AKSHARAMUKHA_API_URL, params=params, headers=headers
                )
        except httpx.HTTPError as exc:
            last_error = exc
            logger.info("Aksharamukha request failed: %s", exc)
        else:
            if response.status_code < 400:
                return response.text
            last_error = f"HTTP {response.status_code}"
            logger.info("Aksharamukha returned HTTP %s", response.status_code)
            if response.status_code not in (408, 429, 500, 502, 503, 504):
                return None
        if attempt < 2:
            time.sleep(1.0 * (attempt + 1))
    logger.info("Aksharamukha transliteration failed: %s", last_error)
    return None


def _transliterate_lines(lines: list[str]) -> list[str] | None:
    """Spell non-blank lines in Latin letters with Aksharamukha.

    Lines are grouped by their source script so one request handles the whole
    song in the usual case. The reply must keep the same line count; otherwise
    the whole answer is rejected and the caller keeps the original lyrics.
    """
    output: list[str] = []
    pending: list[str] = []
    pending_source: str | None = None

    def flush() -> bool:
        nonlocal pending, pending_source
        if not pending:
            return True
        source = pending_source
        if source is None:
            output.extend(pending)
            pending = []
            return True
        reply = _aksharamukha(source, "\n".join(pending))
        if reply is None:
            return False
        reply = reply.replace("\r\n", "\n").replace("\r", "\n")
        converted = reply.split("\n")
        if len(converted) != len(pending):
            logger.info("Aksharamukha returned an unexpected line count")
            return False
        output.extend(line.strip() for line in converted)
        pending = []
        return True

    for line in lines:
        if not str(line).strip():
            continue
        source = _dominant_script_source(line)
        if source != pending_source or len(pending) >= _ROMANIZE_CHUNK:
            if not flush():
                return None
            pending_source = source
        pending.append(line)
    if not flush():
        return None
    if len(output) != len(lines):
        return None
    return output


def _romanize_chunked(values: list[str]) -> list[str] | None:
    """Transliterate in small batches and keep blank lines untouched.

    Only non-blank lines are sent; the blanks are put back afterwards so one
    blank line can never fail a whole song. Every returned line is checked: a
    line left in the original script or shaped like an English translation is
    retried, and if it still fails the whole answer is rejected rather than
    saving a mixed or partial transliteration.
    """
    wanted = [index for index, line in enumerate(values) if line.strip()]
    if not wanted:
        return ["" for _ in values]

    converted: list[str] = []
    for start in range(0, len(wanted), _ROMANIZE_CHUNK):
        indexes = wanted[start : start + _ROMANIZE_CHUNK]
        chunk = [values[index] for index in indexes]
        mapped = _transliterate_lines(chunk)
        if mapped is None:
            return None
        attempts = 0
        while True:
            bad = [
                position
                for position, (source, value) in enumerate(zip(chunk, mapped))
                if _line_needs_repair(source, value)
            ]
            if not bad:
                break
            if attempts >= 2:
                logger.info(
                    "Lyrics transliteration still had translated or "
                    "original-script lines after retry; keeping the original "
                    "lyrics"
                )
                return None
            attempts += 1
            repaired_sources = [chunk[position] for position in bad]
            repaired = _transliterate_lines(repaired_sources)
            if repaired is None:
                return None
            for position, value in zip(bad, repaired):
                mapped[position] = value
        converted.extend(mapped)

    output: list[str] = []
    next_line = 0
    for line in values:
        if line.strip():
            output.append(converted[next_line])
            next_line += 1
        else:
            output.append("")
    return output


def romanize(result: lyrics.Result) -> lyrics.Result:
    """Turn non-Latin lyrics into phonetic Latin letters without translating.

    This is how the words are read, not what they mean: each line is spelled
    with English letters so a listener can sing along. Transliteration uses
    Aksharamukha, not Groq. A failed request, a translation-shaped answer or
    an unexpected line count keeps the original lyrics rather than losing text.
    The shared lyrics cache is never modified, so an embedded copy can stay in
    the original script.
    """
    if not result.available or not _needs_romanization(result.plain):
        return result

    plain_lines = result.plain.split("\n")
    synced_prefixes: list[str] = []
    synced_lines: list[str] = []
    if result.synced:
        for line in result.synced.split("\n"):
            match = _LRC_PREFIX.match(line)
            if match:
                synced_prefixes.append(match.group(1))
                synced_lines.append(match.group(2))
            else:
                synced_prefixes.append("")
                synced_lines.append(line)

    romanized = _romanize_chunked(plain_lines)
    if romanized is None:
        return result
    if _looks_translated(plain_lines, romanized) or _needs_romanization(
        "\n".join(romanized)
    ):
        logger.info(
            "Lyrics transliteration looked like a translation; keeping the original"
        )
        return result

    synced = ""
    if synced_lines:
        plain_used = [line.strip() for line in plain_lines if line.strip()]
        synced_used = [line.strip() for line in synced_lines if line.strip()]
        if synced_used == plain_used:
            # Save Lyrics builds the timed file from the same description
            # lines, so reuse the phonetic answer instead of sending another
            # request.
            roman_used = [line for line in romanized if line.strip()]
            mapped: list[str] = []
            next_used = 0
            for line in synced_lines:
                if line.strip():
                    mapped.append(roman_used[next_used])
                    next_used += 1
                else:
                    mapped.append("")
            synced = "\n".join(
                prefix + text for prefix, text in zip(synced_prefixes, mapped)
            )
        else:
            mapped = _romanize_chunked(synced_lines)
            if mapped is None:
                logger.info(
                    "Synced lyrics romanization failed; keeping the untimed "
                    "phonetic lyrics"
                )
                synced = ""
            elif _looks_translated(synced_lines, mapped) or _needs_romanization(
                "\n".join(mapped)
            ):
                logger.info(
                    "Synced lyrics romanization looked like a translation; "
                    "keeping the untimed phonetic lyrics"
                )
                synced = ""
            else:
                synced = "\n".join(
                    prefix + text for prefix, text in zip(synced_prefixes, mapped)
                )

    plain = "\n".join(romanized)
    label = result.label or lyrics.describe(
        result.source, text=result.plain
    ).get("label", "")
    label = (
        f"{label} Romanized into English letters without translation."
    ).strip()
    return replace(
        result,
        plain=plain,
        synced=synced,
        label=label,
    )


# --------------------------------------------------------------------------- #
# Groq HTTP helpers
# --------------------------------------------------------------------------- #


def _request(method: str, path: str, **kwargs: Any) -> httpx.Response:
    url = f"{config.GROQ_BASE_URL}{path}"
    timeout = kwargs.pop("timeout", config.GROQ_TIMEOUT)
    headers = {
        "Authorization": f"Bearer {config.GROQ_API_KEY}",
        "Accept": "application/json",
        **kwargs.pop("headers", {}),
    }
    last_error = "Groq request failed."
    for attempt in range(3):
        try:
            with httpx.Client(
                timeout=httpx.Timeout(timeout, connect=15.0),
                follow_redirects=True,
            ) as client:
                response = client.request(method, url, headers=headers, **kwargs)
        except httpx.HTTPError as exc:
            last_error = "Could not reach Groq. Check your connection and try again."
            logger.info("Groq request failed: %s", exc)
            if attempt < 2:
                time.sleep(_backoff(attempt))
                continue
            raise GroqError(last_error) from exc

        if response.status_code in (408, 429, 500, 502, 503, 504):
            last_error = "Groq is busy. Try again in a moment."
            if attempt < 2:
                time.sleep(_backoff(attempt, response))
                continue
        if response.status_code == 401:
            raise GroqError("Groq rejected the API key. Check GROQ_API_KEY.")
        if response.status_code == 413:
            raise GroqError("The audio sample is larger than Groq's upload limit.")
        if response.status_code == 400:
            raise GroqError("Groq rejected the request (HTTP 400).")
        if response.status_code >= 400:
            raise GroqError(f"Groq returned HTTP {response.status_code}.")
        return response

    raise GroqError(last_error)


def _backoff(attempt: int, response: httpx.Response | None = None) -> float:
    retry_after = 0.0
    if response is not None:
        try:
            retry_after = float(response.headers.get("retry-after") or 0)
        except (TypeError, ValueError):
            retry_after = 0.0
    return min(20.0, max(retry_after, 1.5 * (2**attempt))) + random.uniform(0, 0.5)


def _chat(
    messages: list[dict[str, str]],
    *,
    reasoning_effort: str | None = None,
    max_completion_tokens: int = 8192,
) -> str:
    body: dict[str, Any] = {
        "model": config.GROQ_TEXT_MODEL,
        "messages": messages,
        "temperature": 0,
        # gpt-oss is a reasoning model: its reasoning tokens count against the
        # completion budget. The default budget can run out before the JSON
        # lyrics are written, so ask for room for a whole song.
        "max_completion_tokens": max_completion_tokens,
        "response_format": {"type": "json_object"},
    }
    if reasoning_effort:
        body["reasoning_effort"] = reasoning_effort
    try:
        response = _request("POST", "/chat/completions", json=body)
    except GroqError as exc:
        # Some models reject response_format. Retry once in plain mode; the
        # prompts already ask for JSON, and the parser still validates it.
        if "HTTP 400" not in str(exc):
            raise
        body.pop("response_format", None)
        response = _request("POST", "/chat/completions", json=body)
    try:
        data = response.json()
    except ValueError as exc:
        raise GroqError("Groq returned an invalid response.") from exc
    try:
        content = data["choices"][0]["message"]["content"]
    except (KeyError, IndexError, TypeError) as exc:
        raise GroqError("Groq returned an empty response.") from exc
    if not isinstance(content, str) or not content.strip():
        raise GroqError("Groq returned an empty response.")
    return content.strip()


def _json_object(content: str) -> dict[str, Any]:
    text = content.strip()
    if text.startswith("```"):
        text = re.sub(r"^```(?:json)?\s*", "", text, flags=re.IGNORECASE)
        text = re.sub(r"\s*```$", "", text)
    start = text.find("{")
    end = text.rfind("}")
    if start == -1 or end <= start:
        raise GroqError("Groq returned text instead of JSON.")
    try:
        data = json.loads(text[start : end + 1])
    except ValueError as exc:
        raise GroqError("Groq returned invalid JSON.") from exc
    if not isinstance(data, dict):
        raise GroqError("Groq returned invalid JSON.")
    return data


def _string_list(value: Any, limit: int = 6) -> list[str]:
    if isinstance(value, str):
        value = [value]
    if not isinstance(value, list):
        return []
    return [str(item).strip()[:240] for item in value if str(item).strip()][:limit]
