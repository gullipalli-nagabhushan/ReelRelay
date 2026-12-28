"""Lyrics lookup for audio downloads.

Two free sources are tried, in this order:

1. A lyrics block in the video description. Many music uploads put the full
   text there, so it travels with the source and costs no extra request.
2. LRCLIB, but only when the description has no block and the link looks like
   music. The best record is chosen by title, artist and duration instead of
   trusting the first search hit.

Both plain and timed (LRC) text are kept when the source provides timestamps.
``Result.plain`` is what most players show; ``Result.synced`` is the LRC text
used for the synchronised tags (MP3 ``SYLT``/``TXXX``, FLAC ``LYRICS`` and the
MP4 lyrics atom). A source without timestamps still produces plain lyrics.
"""

from __future__ import annotations

import logging
import re
import unicodedata
from dataclasses import dataclass, field
from difflib import SequenceMatcher
from functools import lru_cache
from typing import Any

import httpx

from . import config
from .utils import clean_lyrics

logger = logging.getLogger(__name__)

MAX_LYRICS = 15_000
SEARCH_URL = "https://lrclib.net/api/search"

# Sources returned by ``probe``. The UI uses these instead of guessing why a
# download has no lyrics.
SOURCE_DESCRIPTION = "description"
SOURCE_LRCLIB = "lrclib"
SOURCE_CAPTIONS = "captions"
SOURCE_NONE = "none"
SOURCE_DISABLED = "disabled"
SOURCE_NOT_MUSIC = "not-music"
SOURCE_UNKNOWN = "unknown"
SOURCE_NOT_EMBEDDED = "not-embedded"
SOURCE_UNSUPPORTED = "unsupported"
SOURCE_VIDEO = "video"
SOURCE_ERROR = "error"
# AI lyrics (Groq). The source is kept separate so the UI can explain that a
# transcript is a best-effort result rather than an official lyrics file.
SOURCE_AI_AUDIO = "ai-audio"
SOURCE_AI_DESCRIPTION = "ai-description"
SOURCE_AI_TOO_LONG = "ai-too-long"
SOURCE_AI_UNAVAILABLE = "ai-unavailable"
SOURCE_AI_NO_VOCALS = "ai-no-vocals"
SOURCE_AI_ERROR = "ai-error"

_LABELS = {
    SOURCE_DESCRIPTION: "Lyrics found in the video description.",
    SOURCE_LRCLIB: "Lyrics matched on LRCLIB.",
    SOURCE_CAPTIONS: "Lyrics taken from the video's own captions.",
    SOURCE_NONE: "No lyrics found for this track.",
    SOURCE_DISABLED: "Lyrics lookup is turned off.",
    SOURCE_NOT_MUSIC: "Lyrics are only looked up for music videos.",
    SOURCE_UNKNOWN: "Lyrics were not looked up because the artist or title is unknown.",
    SOURCE_NOT_EMBEDDED: "No tags or lyrics will be added.",
    SOURCE_UNSUPPORTED: "This format cannot store lyrics.",
    SOURCE_VIDEO: "Video downloads do not embed lyrics.",
    SOURCE_ERROR: "Lyrics lookup failed; the download will continue without lyrics.",
    SOURCE_AI_AUDIO: "Lyrics transcribed from the audio with Groq Whisper.",
    SOURCE_AI_DESCRIPTION: "Lyrics extracted from the description with Groq.",
    SOURCE_AI_TOO_LONG: "AI lyrics are only available for audio under 10 minutes.",
    SOURCE_AI_UNAVAILABLE: "AI lyrics need a Groq API key and ffmpeg.",
    SOURCE_AI_NO_VOCALS: "No recognizable lyrics were found in the audio.",
    SOURCE_AI_ERROR: "AI lyrics extraction failed; the download will continue without lyrics.",
}

# Sources whose text can be written into a file's lyrics field.
_EMBEDDABLE = {
    SOURCE_DESCRIPTION,
    SOURCE_LRCLIB,
    SOURCE_CAPTIONS,
    SOURCE_AI_AUDIO,
    SOURCE_AI_DESCRIPTION,
}


@dataclass(frozen=True)
class Result:
    """One lyrics lookup outcome.

    ``plain`` is a human-readable block with no timestamps. ``synced`` is LRC
    text (``[mm:ss.xx]line``) and is empty when the source had no timing data.
    Raw and formatted AI transcripts are kept separate so the two can be
    inspected independently.
    """

    source: str
    plain: str = ""
    synced: str = ""
    language: str = ""
    warnings: tuple[str, ...] = ()
    raw: str = ""
    formatted: str = ""
    label: str = ""
    tags: dict[str, Any] = field(default_factory=dict)
    description: dict[str, Any] = field(default_factory=dict)
    retryable: bool = False

    @property
    def available(self) -> bool:
        return bool(self.plain)

    @property
    def synchronized(self) -> bool:
        return bool(self.synced)

# A heading is a line that is only "Lyrics", "Official Lyrics", "Lyrics:".
_HEADING = re.compile(
    r"^\s*(?:official\s+)?(?:song\s+)?lyrics?\s*[-–—:：]?\s*$", re.IGNORECASE
)
_SECTION = re.compile(
    r"^\s*\[(?:verse|chorus|bridge|intro|outro|hook|pre-?chorus|refrain|interlude)\b[^\]]*\]\s*$",
    re.IGNORECASE,
)
# Credits almost always follow the lyrics block.
_CREDIT = re.compile(
    r"^\s*(?:written\s+by|produced\s+by|composed\s+by|composer|songwriters?|"
    r"lyrics?\s+by|directed\s+by|starring|label|record\s+label|publisher|"
    r"credits?)\b",
    re.IGNORECASE,
)
# Promo lines only stop the block when they look like a CTA, so a lyric such as
# "Listen to the rhythm" is not mistaken for "Listen on Spotify:".
_PROMO = re.compile(
    r"^\s*(?:follow|subscribe|listen|stream|download|connect|shop|merch)\b",
    re.IGNORECASE,
)
_MARK = re.compile(r"^\s*(?:©|℗|#)")
# Descriptions sometimes list the original lyrics and then an English
# translation or a romanized version. Those are not the words that are sung,
# so the parser stops before them instead of writing a translation into the
# sidecar.
_TRANSLATION = re.compile(
    r"^\s*(?:\[\s*|\s*\()?"
    r"(?:(?:english|hindi|tamil|telugu|malayalam|kannada|marathi|bengali|"
    r"punjabi|spanish|french|german|portuguese|italian|latin|japanese|"
    r"korean|chinese|arabic|russian|dutch|turkish|thai|vietnamese)\s+)?"
    r"(?:translation|transliteration|transliterated|romanization|"
    r"romanized(?:\s+lyrics)?|english\s+(?:version|lyrics|meaning))"
    r"(?:\s*]\s*|\s*\))?\s*(?:[-–—:：].*)?$",
    re.IGNORECASE,
)
_TRANSLATION_CREDIT = re.compile(r"^\s*translated\s+by\b", re.IGNORECASE)
# Descriptions often label each block, for example
# "Kaadhal Kaditham Lyrics in Tamil :" followed later by the same title
# with "in English". The first label is skipped; a later one ends the block
# so a translation never lands in the sidecar.
_LANGUAGE_LABEL = re.compile(
    r"^\s*.*\b(?:lyrics?|பாடல்\s+வரிகள்)\b\s*(?:in\s+\w+)?\s*[-–—:：]\s*$",
    re.IGNORECASE,
)
_STAMP = re.compile(r"^\s*\[\d{1,2}:\d{2}(?:[.,]\d{1,3})?\]\s*")
_LRC_META = re.compile(
    r"^\s*\[(?:ar|ti|al|by|offset|re|ve|length|au):[^\]]*\]\s*$", re.IGNORECASE
)
_URL_ONLY = re.compile(r"^\s*(?:https?://|www\.)\S+\s*$", re.IGNORECASE)
_BRACKETS = re.compile(r"[\(\[\{][^\)\]\}]*[\)\]\}]")
_NOISE = re.compile(
    r"\b(instrumental|karaoke|tribute|cover|remix|reprise|acoustic|live|"
    r"sped\s+up|slowed|nightcore)\b",
    re.IGNORECASE,
)

_USER_AGENT = (
    f"{config.APP_NAME}/{config.APP_VERSION} "
    "(https://github.com/gullipalli-nagabhushan/ReelRelay)"
)


def _heading(line: str) -> bool:
    """True for a line that is only a lyrics heading, ignoring decoration."""
    cleaned = re.sub(r"^[\W\d_]+|[\W\d_]+$", "", line.strip())
    return bool(_HEADING.match(cleaned))


def _language_label(line: str) -> bool:
    """True for a label such as ``Song Lyrics in Tamil :``."""
    return bool(_LANGUAGE_LABEL.match(line))


def _script_ratio(text: str) -> float:
    """Share of alphabetic characters that use a non-Latin script."""
    letters = [char for char in text if char.isalpha()]
    if not letters:
        return 0.0
    non_latin = sum(
        1
        for char in letters
        if not unicodedata.name(char, "").startswith("LATIN")
    )
    return non_latin / len(letters)


def _plain_from_synced(synced: str) -> str:
    """Strip LRC timestamps and metadata lines, keeping one line per lyric."""
    lines = [
        _STAMP.sub("", line).rstrip()
        for line in synced.splitlines()
        if not _LRC_META.match(line)
    ]
    return "\n".join(lines).strip()


def _has_timestamps(text: str) -> bool:
    return any(_STAMP.match(line) for line in str(text or "").splitlines())


def _clean_lrc(synced: str) -> str:
    """Keep timecoded lines and drop LRC metadata such as ``[ar:]``."""
    lines = []
    for line in str(synced or "").replace("\r\n", "\n").split("\n"):
        if _LRC_META.match(line):
            continue
        if _STAMP.match(line):
            lines.append(line.rstrip())
    return clean_lyrics("\n".join(lines), MAX_LYRICS)


def _should_stop(line: str) -> bool:
    """True for a credit, link or call-to-action that ends a lyrics block."""
    if (
        _CREDIT.match(line)
        or _MARK.match(line)
        or _URL_ONLY.match(line)
        or _TRANSLATION.match(line)
        or _TRANSLATION_CREDIT.match(line)
        or _language_label(line)
    ):
        return True
    if _PROMO.match(line):
        lowered = line.casefold()
        return any(marker in lowered for marker in (":", "：", "@", "http", "www."))
    return False


def strip_translation_sections(text: str) -> str:
    """Keep the sung lyrics and drop a trailing translation or romanization.

    Used for AI-extracted description lyrics too: the text model may copy the
    whole "Lyrics" block, including a later "English translation" or
    "Romanized" section. A sidecar must contain the words as sung, never a
    translated version.
    """
    kept: list[str] = []
    for line in str(text or "").replace("\r\n", "\n").replace("\r", "\n").split("\n"):
        if _TRANSLATION.match(line.strip()) or _TRANSLATION_CREDIT.match(line.strip()):
            break
        kept.append(line)
    return "\n".join(kept).strip()


def from_description(info: dict[str, Any]) -> str:
    """Return the lyrics block in a video description, or ``""``.

    The parser is deliberately conservative. It accepts a block only after an
    explicit "Lyrics" heading, a language label such as "Tamil Lyrics :", or an
    explicit ``[Verse]`` / ``[Chorus]`` marker. This avoids embedding a
    description's promo text or credits as if it were a song.

    Descriptions often carry the original-language lyrics and an English
    translation side by side. When both are present, the non-Latin block wins,
    because a translation is not what the singer actually sings.
    """
    description = str(info.get("description") or "")
    if not description:
        return ""

    lines = [
        _STAMP.sub("", line.rstrip())
        for line in description.replace("\r\n", "\n").replace("\r", "\n").split("\n")
    ]

    starts: list[int] = []
    for index, line in enumerate(lines):
        if _heading(line):
            starts.append(index + 1)
        elif _SECTION.match(line):
            starts.append(index)
        elif _language_label(line):
            starts.append(index + 1)

    blocks: list[str] = []
    seen: set[str] = set()
    for start in starts:
        text = _block_from(lines, start)
        if text and text not in seen:
            seen.add(text)
            blocks.append(text)
    if not blocks:
        return ""

    # Prefer the original script when the description also carries a
    # translation or a romanized version in Latin letters.
    for text in blocks:
        if _script_ratio(text) >= 0.2:
            return text
    return blocks[0]


def _block_from(lines: list[str], start: int) -> str:
    """Extract one candidate lyrics block starting at ``start``."""
    # A block is often introduced by a language label such as
    # "Kaadhal Kaditham Lyrics in Tamil :". Skip that one label; any later
    # label marks a translation or a second language and ends the block.
    first = start
    while first < len(lines) and not lines[first].strip():
        first += 1
    if first < len(lines) and _language_label(lines[first]):
        first += 1

    block: list[str] = []
    blank_run = 0
    for line in lines[first:]:
        stripped = line.strip()
        if not stripped:
            blank_run += 1
            if block and blank_run <= 2:
                block.append("")
            continue
        blank_run = 0
        if _should_stop(stripped):
            break
        block.append(line.rstrip())
        if len(block) >= 140:
            break

    while block and not block[-1].strip():
        block.pop()

    text = "\n".join(block).strip()
    plain_lines = [
        line for line in text.splitlines() if line.strip() and not _SECTION.match(line)
    ]
    if len(plain_lines) < 3 or len(text) < 80:
        return ""
    return clean_lyrics(text, MAX_LYRICS)


def _norm(value: str) -> str:
    """Casefold, de-accent and reduce to words, keeping non-Latin scripts."""
    text = unicodedata.normalize("NFKD", str(value))
    text = "".join(char for char in text if not unicodedata.combining(char))
    text = text.casefold().replace("&", " and ").replace("’", "'")
    text = re.sub(r"[^\w']+", " ", text, flags=re.UNICODE)
    return re.sub(r"\s+", " ", text).strip()


def _core(value: str) -> str:
    """Title without parenthesised qualifiers: "(Official Video)", "(From ...)"."""
    return _norm(_BRACKETS.sub(" ", str(value)))


def _title_score(query: str, candidate: str, artist: str) -> float:
    left = _core(query)
    right = _core(candidate)
    if not left or not right:
        return 0.0
    # LRCLIB often stores "Artist - Title" in trackName.
    prefix = _norm(artist)
    if prefix and right.startswith(prefix + " "):
        right = right[len(prefix) :].strip()
    if left == right:
        return 1.0
    score = SequenceMatcher(None, left, right).ratio()
    if left in right or right in left:
        score = max(score, 0.92)
    return score


def _artist_score(query: str, candidate: str) -> float:
    left = _norm(query)
    right = _norm(candidate)
    if not left or not right:
        return 0.0
    if left == right:
        return 1.0
    if left in right or right in left:
        return 0.95
    ignored = {"feat", "ft", "and", "the", "with"}
    left_words = set(left.split()) - ignored
    right_words = set(right.split()) - ignored
    if not left_words:
        return 0.0
    overlap = len(left_words & right_words) / len(left_words)
    ratio = SequenceMatcher(None, left, right).ratio()
    return max(overlap, ratio * 0.9)


def _duration_score(query: int, candidate: Any) -> float:
    try:
        other = int(float(candidate))
    except (TypeError, ValueError):
        return 0.4
    if query <= 0 or other <= 0:
        return 0.4
    difference = abs(query - other)
    if difference <= 4:
        return 1.0
    if difference <= 10:
        return 0.7
    if difference <= 25:
        return 0.4
    return 0.0


def _pick_result(
    records: list[dict[str, Any]], artist: str, title: str, duration: int
) -> Result | None:
    """Choose the best LRCLIB record, rejecting instrumentals and wrong songs."""
    best: Result | None = None
    best_score = -1.0
    wanted_noise = bool(_NOISE.search(title))

    for record in records:
        if not isinstance(record, dict) or record.get("instrumental"):
            continue
        track = str(record.get("trackName") or "")
        if _NOISE.search(track) and not wanted_noise:
            continue
        if duration and record.get("duration"):
            try:
                if abs(duration - int(float(record["duration"]))) > 45:
                    continue
            except (TypeError, ValueError):
                pass

        title_score = _title_score(title, track, artist)
        if title_score < 0.72:
            continue
        artist_score = _artist_score(artist, str(record.get("artistName") or ""))
        if artist_score < 0.45:
            continue

        synced = _clean_lrc(str(record.get("syncedLyrics") or ""))
        plain = str(record.get("plainLyrics") or "")
        if not plain:
            plain = _plain_from_synced(synced) if synced else ""
        plain = clean_lyrics(plain, MAX_LYRICS)
        if len(plain) < 20:
            continue
        if not _has_timestamps(synced):
            synced = ""

        score = (
            title_score * 3
            + artist_score * 2
            + _duration_score(duration, record.get("duration"))
        )
        if score > best_score:
            best_score = score
            best = Result(source=SOURCE_LRCLIB, plain=plain, synced=synced)

    return best


def _pick(records: list[dict[str, Any]], artist: str, title: str, duration: int) -> str:
    """Backward-compatible plain-text wrapper around :func:`_pick_result`."""
    result = _pick_result(records, artist, title, duration)
    return result.plain if result else ""


def _search(params: dict[str, str]) -> list[dict[str, Any]] | None:
    """One LRCLIB search.

    ``None`` means the lookup could not be completed (network error, rate
    limit), while an empty list means LRCLIB genuinely had no match. The
    distinction stops the caller from immediately retrying a rate-limited or
    unreachable server with a second query.
    """
    try:
        with httpx.Client(
            timeout=httpx.Timeout(4.0, connect=3.0),
            follow_redirects=True,
        ) as client:
            response = client.get(
                SEARCH_URL,
                params=params,
                headers={"User-Agent": _USER_AGENT, "Accept": "application/json"},
            )
    except httpx.HTTPError as exc:
        logger.info("Lyrics lookup skipped: %s", exc)
        return None

    if response.status_code == 429:
        logger.info("Lyrics lookup was rate limited; continuing without lyrics")
        return None
    if response.status_code != 200:
        logger.info("Lyrics lookup returned HTTP %s", response.status_code)
        return None
    try:
        payload = response.json()
    except ValueError:
        return None
    if not isinstance(payload, list):
        return None
    return [record for record in payload if isinstance(record, dict)]


# --------------------------------------------------------------------------- #
# Smart metadata and query building
# --------------------------------------------------------------------------- #


_TITLE_BRACKETS = re.compile(r"[\(\[\{][^\)\]\}]{0,80}[\)\]\}]")
_TITLE_NOISE = re.compile(
    r"official|lyrics?\b|\baudio\b|\bvideo\b|visuali[sz]er|\bm/v\b|\bmv\b|"
    r"remaster|\bhd\b|\bhq\b|\b4k\b|\b8k\b|explicit|clean|color.?coded|"
    r"behind the scenes|performance",
    re.IGNORECASE,
)
_DESC_FIELD = re.compile(
    r"^\s*(?P<key>artist|artists|singer|singers|singer\(s\)|vocals?|"
    r"composer|composers|music director|movie|film|album|song|song name|"
    r"song title|track name|track|title)\s*[:：\-–—]\s*(?P<value>.+?)\s*$",
    re.IGNORECASE,
)
_UNKNOWN_ARTISTS = {"unknown artist", "unknown creator", "unknown", "na", "n/a"}
_UNKNOWN_TITLES = {"unknown title", "untitled", "unknown", "na", "n/a"}
_NON_LATIN_LANGS = {
    "te", "ta", "hi", "ml", "kn", "bn", "mr", "pa", "gu", "or", "as", "ur",
    "si", "ne", "zh", "ja", "ko", "ar", "fa", "he", "ru", "uk", "th", "el",
}


def _strip_title_noise(title: str) -> str:
    def replace(match: re.Match[str]) -> str:
        return "" if _TITLE_NOISE.search(match.group(1)) else match.group(0)

    previous = None
    current = str(title or "")
    while previous != current:
        previous = current
        current = _TITLE_BRACKETS.sub(replace, current)
    current = re.sub(r"\s{2,}", " ", current)
    current = re.sub(r"\s*[-–—]\s*$", "", current)
    return current.strip(" .-–—")


def _join_meta(value: Any, limit: int = 160) -> str:
    if isinstance(value, (list, tuple)):
        parts = [str(item).strip() for item in value if str(item or "").strip()]
        return ", ".join(parts)[:limit].strip()
    return str(value or "").strip()[:limit]


def _valid_artist(value: str) -> bool:
    text = str(value or "").strip()
    return bool(text) and text.casefold() not in _UNKNOWN_ARTISTS


def _valid_title(value: str) -> bool:
    text = str(value or "").strip()
    return bool(text) and text.casefold() not in _UNKNOWN_TITLES


def description_metadata(info: dict[str, Any]) -> dict[str, str]:
    """Facts a video description states explicitly (artist, song, album...).

    This is a deliberately conservative line-based reader, not a language
    model: it only accepts short ``Label: value`` lines such as
    ``Composer: A.R. Rahman`` or ``Movie: Jodi`` before any lyric block.
    """
    description = str(info.get("description") or "")
    if not description:
        return {}
    values: dict[str, str] = {}
    keys = {
        "artist": "artist",
        "artists": "artist",
        "singer": "artist",
        "singers": "artist",
        "singer(s)": "artist",
        "vocal": "artist",
        "vocals": "artist",
        "composer": "composer",
        "composers": "composer",
        "music director": "composer",
        "movie": "album",
        "film": "album",
        "album": "album",
        "song": "title",
        "song name": "title",
        "song title": "title",
        "track name": "title",
        "track": "title",
        "title": "title",
    }
    for line in description[:6000].replace("\r\n", "\n").split("\n"):
        stripped = line.strip()
        if _heading(stripped) or _SECTION.match(stripped):
            # Credits normally precede the lyrics; once the block starts, stop
            # so a lyric line like "Title: ..." is never read as metadata.
            if values:
                break
            continue
        match = _DESC_FIELD.match(stripped)
        if match is None:
            continue
        target = keys[match.group("key").casefold()]
        value = match.group("value").strip(" .,-–—|")
        if not value or len(value) > 120 or "http" in value.lower():
            continue
        lowered = value.casefold()
        if any(
            word in lowered
            for word in ("subscribe", "follow us", "download", "lyrics by", "©", "℗")
        ):
            continue
        values.setdefault(target, value)
    return values


def metadata_candidates(
    info: dict[str, Any], tags: dict[str, str]
) -> list[tuple[str, str, str]]:
    """Ordered (artist, title, album) guesses for an LRCLIB search.

    The edited tags win; otherwise values are derived from the video title,
    channel and explicit credit lines in the description. Unknown placeholders
    are dropped so a normal video never reaches LRCLIB.
    """
    uploader = _join_meta(info.get("uploader") or info.get("channel"))
    topic_channel = uploader.lower().endswith("- topic")
    if topic_channel:
        uploader = uploader[: -len("- topic")].strip()

    raw_artist = _join_meta(
        info.get("artist") or info.get("artists") or info.get("creator")
    )
    raw_title = _join_meta(info.get("track") or info.get("song_title") or info.get("title"), 240)
    clean_title = _strip_title_noise(raw_title) or raw_title
    guessed_artist = ""
    if clean_title and " - " in clean_title and (topic_channel or not raw_artist):
        left, right = clean_title.split(" - ", 1)
        if left.strip() and right.strip():
            guessed_artist, clean_title = left.strip(), right.strip()
    if raw_artist and clean_title.lower().startswith(raw_artist.lower() + " - "):
        clean_title = clean_title[len(raw_artist) + 3 :].strip()

    info_artist = raw_artist or guessed_artist or (uploader if topic_channel else "") or uploader
    facts = description_metadata(info)

    base_artist = str(tags.get("artist") or info_artist or facts.get("artist") or "").strip()
    base_title = str(tags.get("title") or clean_title or "").strip()
    base_album = str(
        tags.get("album") or info.get("album") or facts.get("album") or ""
    ).strip()
    composer = str(tags.get("composer") or info.get("composer") or facts.get("composer") or "").strip()

    candidates: list[tuple[str, str, str]] = []

    def add(artist: str, title: str, album: str = "") -> None:
        artist = str(artist or "").strip()
        title = str(title or "").strip()
        album = str(album or "").strip()
        if not _valid_artist(artist) or not _valid_title(title):
            return
        key = (artist.casefold(), title.casefold(), album.casefold())
        if key in {(a.casefold(), t.casefold(), al.casefold()) for a, t, al in candidates}:
            return
        candidates.append((artist, title, album))

    add(base_artist, base_title, base_album)
    add(base_artist, base_title, "")
    if facts.get("artist") or facts.get("title") or facts.get("album"):
        add(
            facts.get("artist") or base_artist,
            facts.get("title") or base_title,
            facts.get("album") or base_album,
        )
    if facts.get("artist"):
        add(facts["artist"], base_title, facts.get("album") or base_album)
    if facts.get("title"):
        add(base_artist, facts["title"], facts.get("album") or base_album)
    if facts.get("album"):
        add(base_artist, base_title, facts["album"])
    if composer and composer.casefold() != base_artist.casefold():
        add(composer, base_title, base_album)
    first_artist = base_artist.split(",")[0].strip()
    if first_artist and first_artist.casefold() != base_artist.casefold():
        add(first_artist, base_title, base_album)
    # A credit can also be written as several names joined by "&" or "and";
    # LRCLIB indexes the full credit, so the complete value stays first.
    return candidates


def _lrclib_queries(
    artist: str,
    title: str,
    album: str,
    duration: int,
    alternatives: tuple[tuple[str, str, str], ...] = (),
) -> list[tuple[dict[str, str], str, str]]:
    """LRCLIB searches from broadest to narrowest, without duplicate calls."""
    queries: list[tuple[dict[str, str], str, str]] = []
    seen: set[tuple[tuple[str, str], ...]] = set()

    def add(params: dict[str, str], target_artist: str, target_title: str) -> None:
        cleaned = {key: str(value).strip() for key, value in params.items() if str(value or "").strip()}
        if not cleaned:
            return
        signature = tuple(sorted(cleaned.items()))
        if signature in seen:
            return
        seen.add(signature)
        queries.append((cleaned, target_artist, target_title))

    def add_pair(target_artist: str, target_title: str, target_album: str) -> None:
        structured = {"track_name": target_title, "artist_name": target_artist}
        if target_album:
            structured["album_name"] = target_album
        add(structured, target_artist, target_title)
        add({"q": f"{target_artist} {target_title}"}, target_artist, target_title)

    base_album = str(album or "").strip()
    add_pair(artist, title, base_album)
    if base_album:
        add({"track_name": title, "artist_name": artist}, artist, title)
    for alt_artist, alt_title, alt_album in alternatives:
        if not _valid_artist(alt_artist) or not _valid_title(alt_title):
            continue
        add_pair(alt_artist, alt_title, alt_album)

    # A title stripped of "(Official Video)" still names the same song.
    clean_title = _strip_title_noise(title)
    if clean_title and clean_title.casefold() != title.casefold():
        add(
            {"track_name": clean_title, "artist_name": artist},
            artist,
            clean_title,
        )
        add({"q": f"{artist} {clean_title}"}, artist, clean_title)
    add({"q": clean_title or title}, artist, clean_title or title)
    return queries


@lru_cache(maxsize=256)
def _from_lrclib_extended(
    artist: str,
    title: str,
    album: str,
    duration: int,
    alternatives: tuple[tuple[str, str, str], ...] = (),
) -> Result | None:
    for params, target_artist, target_title in _lrclib_queries(
        artist, title, album, duration, tuple(alternatives)
    ):
        records = _search(params)
        if records is None:
            # Rate limited or offline: do not hammer the server with the next
            # query just because the first one could not complete.
            return None
        if not records:
            continue
        result = _pick_result(records, target_artist, target_title, duration)
        if result is not None and result.available:
            return result
    return None


def from_lrclib_result(
    artist: str, title: str, album: str, duration: int
) -> Result | None:
    """Look up LRCLIB and return the best record with plain and LRC text."""
    return _from_lrclib_extended(
        str(artist or "").strip(),
        str(title or "").strip(),
        str(album or "").strip(),
        max(0, int(duration or 0)),
        (),
    )


def from_lrclib(artist: str, title: str, album: str, duration: int) -> str:
    """Backward-compatible plain-text wrapper around :func:`from_lrclib_result`."""
    result = from_lrclib_result(artist, title, album, duration)
    return result.plain if result else ""


_SRT_TIME = re.compile(
    r"(?P<h>\d{1,2}):(?P<m>\d{2}):(?P<s>\d{2})[.,](?P<ms>\d{1,3})"
    r"\s*-->\s*(?P<h2>\d{1,2}):(?P<m2>\d{2}):(?P<s2>\d{2})[.,](?P<ms2>\d{1,3})"
)
_HTML_TAG = re.compile(r"<[^>]*>")
_NON_SPEECH = re.compile(
    r"^\s*[\[\(♪♫]?\s*(?:music|applause|laughter|chuckle|cheering|singing|"
    r"instrumental|inaudible|silence|sound effect|sfx|foreign|speaking)\b.*?[\]\)♪♫]?\s*$",
    re.IGNORECASE,
)


def _srt_seconds(hours: str, minutes: str, seconds: str, millis: str) -> float:
    return (
        int(hours) * 3600
        + int(minutes) * 60
        + int(seconds)
        + int(millis.ljust(3, "0")[:3]) / 1000.0
    )


def _lrc_stamp(seconds: float) -> str:
    centiseconds = max(0, int(round(float(seconds) * 100)))
    minutes, rest = divmod(centiseconds, 6000)
    return f"[{minutes:02d}:{rest / 100:05.2f}]"


def _cues_from_srt(srt: str) -> list[tuple[float, str]]:
    import html

    cues: list[tuple[float, str]] = []
    previous = ""
    for block in re.split(r"\r?\n\s*\r?\n", str(srt or "").replace("\r\n", "\n")):
        lines = [line.strip() for line in block.split("\n") if line.strip()]
        if not lines:
            continue
        timing_index = None
        timing = None
        for index, line in enumerate(lines):
            timing = _SRT_TIME.search(line)
            if timing is not None:
                timing_index = index
                break
        if timing is None or timing_index is None:
            continue
        body_parts: list[str] = []
        for line in lines[timing_index + 1 :]:
            cleaned = html.unescape(_HTML_TAG.sub("", line)).strip()
            cleaned = cleaned.lstrip(">").strip()
            if not cleaned:
                continue
            if _NON_SPEECH.match(cleaned):
                continue
            body_parts.append(cleaned)
        if not body_parts:
            continue
        body = " ".join(body_parts)
        if body == previous:
            continue
        previous = body
        start = _srt_seconds(
            timing.group("h"), timing.group("m"), timing.group("s"), timing.group("ms")
        )
        cues.append((start, body))
    return cues


def _lyrics_from_srt(srt: str) -> tuple[str, str]:
    """Turn converted SubRip cues into plain lines and a timed LRC block."""
    plain_lines: list[str] = []
    synced_lines: list[str] = []
    seen: set[tuple[int, str]] = set()
    for start, body in _cues_from_srt(srt):
        for line in body.replace("\n", " ").split("  "):
            text = line.strip()
            if not text:
                continue
            # Automatic captions sometimes repeat the same cue across ticks.
            key = (int(round(start * 2)), text)
            if key in seen:
                continue
            seen.add(key)
            plain_lines.append(text)
            synced_lines.append(f"{_lrc_stamp(start)}{text}")
    plain = clean_lyrics("\n".join(plain_lines), MAX_LYRICS)
    return plain, "\n".join(synced_lines)


def _caption_source_hint(info: dict[str, Any]) -> bool:
    text = f"{info.get('title') or ''} {info.get('description') or ''}"
    return _script_ratio(text[:4000]) >= 0.2


def from_captions(info: dict[str, Any]) -> Result | None:
    """Use the video's own caption track as lyrics when one is available.

    Manual tracks win over automatic ones. When the title or description is
    written in a non-Latin script, non-English tracks are tried first and a
    Latin-only transcript is rejected because it is likely a translation, not
    the words that are sung.
    """
    try:
        from . import subtitles
    except Exception:  # pragma: no cover - import cycle guard
        return None
    try:
        tracks = subtitles.available(info)
    except Exception:  # noqa: BLE001 - captions are optional
        return None
    if not tracks:
        return None

    hint = _caption_source_hint(info)
    ordered = list(tracks)
    if hint:
        ordered.sort(
            key=lambda item: (
                bool(item.get("automatic")),
                str(item.get("code") or "") == "en",
            )
        )
    for item in ordered[:8]:
        code = str(item.get("code") or "")
        if hint and code == "en":
            # Only an English transcript exists. On a non-Latin song that is
            # almost always a translation, so keep looking for the original.
            continue
        try:
            track = subtitles.find_track(info, code)
            if track is None:
                continue
            raw = subtitles.fetch(track, info)
            srt = subtitles.to_srt(raw, track.ext)
        except Exception as exc:  # noqa: BLE001 - captions are best effort
            logger.info("Caption lyrics lookup skipped %s: %s", code, exc)
            continue
        plain, synced = _lyrics_from_srt(srt)
        if len(plain) < 20:
            continue
        if hint and _script_ratio(plain) < 0.2:
            logger.info("Caption track %s looked translated; skipping it", code)
            continue
        if not _has_timestamps(synced):
            synced = ""
        logger.info(
            "Lyrics taken from video captions (%s, %d characters%s)",
            code,
            len(plain),
            ", synchronized" if synced else "",
        )
        return Result(
            source=SOURCE_CAPTIONS,
            plain=plain,
            synced=synced,
            language=code,
            label=_LABELS[SOURCE_CAPTIONS],
        )
    return None


def _is_music(info: dict[str, Any], tags: dict[str, str]) -> bool:
    categories = {str(category).lower() for category in info.get("categories") or []}
    return bool(
        info.get("artist")
        or info.get("artists")
        or info.get("album_artists")
        or info.get("track")
        or "music" in categories
        or tags.get("genre", "").lower() == "music"
    )


def lookup(info: dict[str, Any], tags: dict[str, str], duration: int) -> str:
    """Lyrics for a download: description first, then LRCLIB when enabled."""
    return probe_result(info, tags, duration).plain


def probe_result(
    info: dict[str, Any], tags: dict[str, str], duration: int
) -> Result:
    """Return a :class:`Result` with plain and, when available, LRC lyrics.

    Order: a lyrics block in the description (free), then LRCLIB searched with
    metadata gathered from the tags, title and description, then the video's
    own captions when the original source exposes a usable track. The
    ``source`` field explains what happened. An empty ``plain`` is paired with
    a reason such as ``disabled``, ``not-music``, ``unknown`` or ``none``.
    """
    text = from_description(info)
    if text:
        logger.info("Lyrics taken from the description (%d characters)", len(text))
        return Result(source=SOURCE_DESCRIPTION, plain=text)

    if not config.LYRICS_LOOKUP:
        return Result(source=SOURCE_DISABLED)
    if not _is_music(info, tags):
        return Result(source=SOURCE_NOT_MUSIC)

    candidates = metadata_candidates(info, tags)
    if candidates:
        artist, title, album = candidates[0]
        alternatives = tuple(candidates[1:])
        result = _from_lrclib_extended(
            artist, title, album, max(0, int(duration)), alternatives
        )
        if result is not None and result.available:
            logger.info(
                "Lyrics matched on LRCLIB (%d characters%s)",
                len(result.plain),
                ", synchronized" if result.synced else "",
            )
            return result

    caption_result = from_captions(info)
    if caption_result is not None and caption_result.available:
        return caption_result

    if not candidates:
        return Result(source=SOURCE_UNKNOWN)
    return Result(source=SOURCE_NONE)


def probe(
    info: dict[str, Any], tags: dict[str, str], duration: int
) -> tuple[str, str]:
    """Backward-compatible ``(plain, source)`` wrapper around :func:`probe_result`."""
    result = probe_result(info, tags, duration)
    return result.plain, result.source


def describe(
    source: str,
    *,
    text: str = "",
    embedded: bool | None = None,
    detail: str = "",
    synchronized: bool = False,
    sidecar: bool = False,
) -> dict[str, Any]:
    """Turn a lookup result into a small, UI-friendly status object.

    ``text`` is only used for length and availability; the lyrics themselves
    never go into the confirmation response. ``embedded`` is ``None`` when the
    caller only wants to show availability (the format cards), ``True`` when the
    lyrics will be written into the file, and ``False`` when the chosen format
    cannot store them. ``synchronized`` says whether timed LRC lines exist.
    ``sidecar`` says a separate ``.lrc`` file will be saved next to the audio.
    """
    available = bool(text)
    label = detail or _LABELS.get(source, "Lyrics status is unknown.")
    if available and source in _EMBEDDABLE:
        if not detail:
            label = _LABELS[source]
        if embedded is True:
            label += " They will be embedded in this file."
        elif embedded is False:
            label += " This file cannot store them."
        if sidecar:
            label += " A .lrc file will be saved next to the download."
    return {
        "status": source,
        "available": available,
        "embedded": bool(available and embedded is True),
        "synchronized": bool(available and synchronized),
        "sidecar": bool(available and sidecar),
        "characters": len(text),
        "label": label,
    }


def clear_cache() -> None:
    """Forget cached lookups (used by tests and after a config change)."""
    _from_lrclib_extended.cache_clear()
