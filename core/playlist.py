"""Playlist URL recognition, listing and batch quality rules.

This module is the web counterpart of the Android ``Playlist.kt`` helpers so a
playlist link behaves the same in both apps: the same links count as
playlists, flat ``yt-dlp`` output is parsed into ordered entries, the picker
offers one quality rule per video, and the selected entries keep playlist
order.

Nothing here touches the network. ``core.ytdlp`` performs extraction and feeds
its output into :func:`parse_playlist`.
"""

from __future__ import annotations

import json
import math
import re
from dataclasses import dataclass, field
from decimal import Decimal, InvalidOperation
from typing import Any
from urllib.parse import urlsplit

from . import cover

MAX_PLAYLIST_ITEMS = 100

# Height ladder used when a sample video cannot be read.
PLAYLIST_HEIGHTS = (2160, 1440, 1080, 720, 480, 360)

_STANDARD_HEIGHTS = (144, 240, 360, 480, 720, 1080, 1440, 2160, 4320)


@dataclass
class PlaylistEntry:
    """One video inside a playlist, resolved to a downloadable page URL."""

    url: str
    title: str
    duration_label: str = ""
    # Thumbnail URLs used when tagging audio downloaded from this entry.
    cover_candidates: list[str] = field(default_factory=list)


@dataclass
class PlaylistListing:
    """A flat playlist listing, capped so a huge channel list stays manageable."""

    title: str
    uploader: str
    entries: list[PlaylistEntry]
    total: int
    url: str

    @property
    def truncated(self) -> bool:
        return self.total > len(self.entries)


@dataclass(frozen=True)
class PlaylistChoice:
    """One quality rule offered for a playlist.

    Each row is applied to every selected video, mirroring Android's
    ``FormatChoice`` rules rather than a resolved single-video stream.
    """

    label: str
    detail: str
    format_selector: str
    merge_to: str | None = None
    extract_audio_format: str | None = None
    extract_audio_bitrate: int = 0
    height: int = 0
    recommended: bool = False

    @property
    def is_audio(self) -> bool:
        return self.extract_audio_format is not None or (
            self.merge_to is None and self.height == 0
        )

    @property
    def kind(self) -> str:
        return "audio" if self.is_audio else "video"

    @property
    def profile(self) -> str | None:
        if not self.is_audio:
            return None
        if self.extract_audio_format is None:
            return "original"
        fmt = self.extract_audio_format.lower()
        if fmt == "flac":
            return "flac"
        if fmt == "wav":
            return "wav"
        if fmt == "m4a":
            return "m4a_256"
        if fmt == "mp3":
            return "mp3_192" if self.extract_audio_bitrate == 192 else "mp3_320"
        return fmt


@dataclass
class PlaylistSummary:
    """Everything the preview card needs for a playlist."""

    title: str
    uploader: str
    duration_label: str
    thumbnail: str | None
    webpage_url: str
    preview: None
    choices: list[PlaylistChoice]
    cover_candidates: list[str] = field(default_factory=list)


def is_playlist_url(raw: str | None) -> bool:
    """True when a link points at a playlist rather than a single video.

    ``youtube.com/playlist?list=…``, any URL carrying a ``list`` query
    parameter and ``facebook.com/…/playlist`` links all qualify. A
    ``watch?v=…&list=…`` link is a playlist too, which matches what yt-dlp does
    by default.
    """
    url = str(raw or "").strip()
    if not url.startswith(("http://", "https://")):
        return False
    try:
        parsed = urlsplit(url)
        path = (parsed.path or "").lower()
        if "/playlist" in path:
            return True
        query = parsed.query or ""
    except ValueError:
        return False
    for pair in query.split("&"):
        if "=" not in pair:
            continue
        key, value = pair.split("=", 1)
        if key.lower() == "list" and value.strip():
            return True
    return False


def _text(value: Any) -> str:
    if value is None:
        return ""
    if isinstance(value, str):
        return value
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, (int, float)):
        return str(value)
    return ""


_INT_TEXT = re.compile(
    r"^[+-]?(?:(?:\d+(?:\.\d*)?)|(?:\.\d+))(?:[eE][+-]?\d+)?$"
)


def _as_int(value: Any) -> int:
    """Mirror Jackson's ``JsonNode.asInt(0)`` for the values yt-dlp emits."""
    if isinstance(value, bool):
        return 1 if value else 0
    if isinstance(value, int):
        return value
    if isinstance(value, float):
        if math.isnan(value) or math.isinf(value):
            return 0
        return int(value)
    if isinstance(value, str):
        text = value.strip()
        if not text or "_" in text or not _INT_TEXT.match(text):
            return 0
        try:
            number = Decimal(text)
        except InvalidOperation:
            return 0
        if number.is_nan() or number.is_infinite():
            return 0
        return int(number)
    return 0


def _is_youtube_host(host: str) -> bool:
    value = str(host or "").lower()
    return "youtube" in value or "youtu.be" in value


def _youtube_video_id(url: str) -> str | None:
    try:
        parsed = urlsplit(url)
    except ValueError:
        return None
    query = parsed.query or ""
    # Android compares the key exactly ("v") and takes the first match, even
    # when that pair has no value; it never rescans later ``v`` pairs.
    first_pair = next(
        (pair for pair in query.split("&") if pair.split("=", 1)[0] == "v"),
        None,
    )
    if first_pair is not None:
        value = first_pair.split("=", 1)[1] if "=" in first_pair else ""
        if value.strip():
            return value
    parts = [part for part in (parsed.path or "").split("/") if part.strip()]
    host = parsed.hostname or ""
    if "youtu.be" in host:
        return parts[0] if parts else None
    if len(parts) >= 2 and parts[0] in {"shorts", "embed", "live", "v"}:
        return parts[1]
    return None


def _cover_candidates(node: dict[str, Any], host: str, page_url: str) -> list[str]:
    urls: list[str] = []
    seen: set[str] = set()

    def add(value: Any) -> None:
        url = _text(value)
        if url.strip() and url not in seen:
            seen.add(url)
            urls.append(url)

    if _is_youtube_host(host):
        video_id = _youtube_video_id(page_url)
        if not video_id:
            candidate = _text(node.get("id"))
            video_id = candidate if candidate.strip() else None
        if video_id:
            add(f"https://i.ytimg.com/vi/{video_id}/maxresdefault.jpg")
            add(f"https://i.ytimg.com/vi/{video_id}/sddefault.jpg")
            add(f"https://i.ytimg.com/vi/{video_id}/hqdefault.jpg")
    thumbnails = node.get("thumbnails")
    if isinstance(thumbnails, list):
        for thumbnail in thumbnails:
            if isinstance(thumbnail, dict):
                add(thumbnail.get("url"))
    add(node.get("thumbnail"))
    return urls


def _clock(seconds: int) -> str:
    if seconds <= 0:
        return ""
    hours = seconds // 3600
    minutes = (seconds % 3600) // 60
    rest = seconds % 60
    if hours > 0:
        return f"{hours}:{minutes:02d}:{rest:02d}"
    return f"{minutes}:{rest:02d}"


def _parse_entry(node: Any, host: str) -> PlaylistEntry | None:
    if not isinstance(node, dict):
        return None
    webpage = _text(node.get("webpage_url"))
    direct = _text(node.get("url"))
    entry_id = _text(node.get("id"))

    if webpage.startswith("http"):
        url = webpage
    elif direct.startswith("http"):
        url = direct
    elif not entry_id.strip():
        return None
    elif _is_youtube_host(host):
        url = f"https://www.youtube.com/watch?v={entry_id}"
    else:
        return None

    title = _text(node.get("title"))
    if not title.strip():
        title = _text(node.get("fulltitle"))
    if not title.strip():
        title = "Untitled video"
    return PlaylistEntry(
        url=url,
        title=title,
        duration_label=_clock(_as_int(node.get("duration"))),
        cover_candidates=_cover_candidates(node, host, url),
    )


def parse_playlist(
    payload: str,
    requested_url: str,
    limit: int = MAX_PLAYLIST_ITEMS,
) -> PlaylistListing | None:
    """Read playlist listing output.

    Accepts either the line-delimited JSON produced by ``--dump-json
    --flat-playlist`` (what the app uses) or a ``--dump-single-json`` document.
    Returns ``None`` when the payload is not a playlist so the caller can fall
    back to normal single-video extraction.
    """
    trimmed = str(payload or "").strip()
    if not trimmed:
        return None
    try:
        host = urlsplit(requested_url).hostname or ""
    except ValueError:
        host = ""

    entries: list[PlaylistEntry] = []
    title = ""
    uploader = ""

    single: Any = None
    if trimmed.startswith("{"):
        try:
            parsed = json.loads(trimmed)
        except (ValueError, TypeError):
            parsed = None
        if isinstance(parsed, dict):
            single = parsed

    if single is not None and isinstance(single.get("entries"), list):
        for node in single["entries"]:
            entry = _parse_entry(node, host)
            if entry is not None:
                entries.append(entry)
        title = _text(single.get("title"))
        uploader = _text(single.get("uploader"))
        if not uploader.strip():
            uploader = _text(single.get("channel"))
    else:
        nodes: list[dict[str, Any]] = []
        for line in trimmed.splitlines():
            candidate = line.strip()
            if not candidate.startswith("{"):
                continue
            try:
                node = json.loads(candidate)
            except (ValueError, TypeError):
                continue
            if isinstance(node, dict):
                nodes.append(node)

        looks_like_playlist = any(
            _text(node.get("playlist_id")).strip()
            or _text(node.get("playlist_title")).strip()
            or _text(node.get("_type")) == "url"
            for node in nodes
        )
        if not looks_like_playlist:
            return None

        for node in nodes:
            entry = _parse_entry(node, host)
            if entry is not None:
                entries.append(entry)
            if not title.strip():
                playlist_title = _text(node.get("playlist_title"))
                title = playlist_title if playlist_title.strip() else _text(node.get("title"))
            if not uploader.strip():
                for key in ("playlist_uploader", "playlist_channel", "uploader", "channel"):
                    value = _text(node.get(key))
                    if value.strip():
                        uploader = value
                        break

    if not entries:
        return None
    cap = max(0, int(limit))
    return PlaylistListing(
        title=title if title.strip() else "Playlist",
        uploader=uploader,
        entries=entries[:cap],
        total=len(entries),
        url=requested_url,
    )


def standard_height(height: int) -> int:
    """Snap an unusual source height to the quality tier viewers expect."""
    if height <= 0:
        return height
    nearest = min(_STANDARD_HEIGHTS, key=lambda tier: abs(tier - height))
    tolerance = max(8, height * 8 // 100)
    return nearest if abs(nearest - height) <= tolerance else height


def quality_name(height: int) -> str:
    label = standard_height(height)
    return {
        4320: "8K",
        2160: "4K",
        1440: "2K",
        1080: "Full HD",
        720: "HD",
        480: "SD",
        360: "SD",
        240: "Low",
        144: "Low",
    }.get(label, f"{label}p")


def _sample_heights(sample: Any) -> list[int]:
    if isinstance(sample, dict):
        heights: list[int] = []
        for option in sample.get("video_options") or []:
            if isinstance(option, dict):
                height = _as_int(option.get("height"))
                if height > 0:
                    heights.append(height)
        for option in sample.get("choices") or []:
            if isinstance(option, dict):
                height = _as_int(option.get("height"))
                if height > 0:
                    heights.append(height)
        return sorted(set(heights), reverse=True)
    heights = []
    for option in getattr(sample, "choices", None) or []:
        height = _as_int(getattr(option, "height", 0))
        if height > 0:
            heights.append(height)
    return sorted(set(heights), reverse=True)


def _sample_has_audio_only(sample: Any) -> bool:
    if isinstance(sample, dict):
        for option in sample.get("audio_options") or []:
            if isinstance(option, dict) and str(option.get("profile") or "") == "original":
                return True
        for option in sample.get("choices") or []:
            if isinstance(option, dict) and str(option.get("label") or "").startswith("Original audio"):
                return True
            if isinstance(option, dict) and option.get("extract_audio_format") is None:
                if str(option.get("label") or "").startswith("Original audio"):
                    return True
            if isinstance(option, dict) and str(option.get("profile") or "") == "original":
                return True
        return False
    for option in getattr(sample, "choices", None) or []:
        if str(getattr(option, "label", "")).startswith("Original audio"):
            return True
    return False


def build_playlist_choices(
    sample: Any,
    max_height: int = 4320,
) -> list[PlaylistChoice]:
    """Playlist picker: every row describes a rule applied to each video."""
    cap = max(0, int(max_height))
    sampled = _sample_heights(sample)
    base = sampled if sampled else list(PLAYLIST_HEIGHTS)
    heights = [height for height in base if 144 <= height <= cap][:6]
    if not heights:
        heights = [height for height in PLAYLIST_HEIGHTS if height <= cap]

    has_audio_only = _sample_has_audio_only(sample)

    rows: list[PlaylistChoice] = [
        PlaylistChoice(
            label="Best available · MP4",
            detail="Highest quality every video offers · video + audio",
            format_selector="bv*+ba/b",
            merge_to="mp4",
        )
    ]
    for height in heights:
        rows.append(
            PlaylistChoice(
                label=f"{standard_height(height)}p · {quality_name(height)} · MP4",
                detail="Applied to every video · falls back to a lower quality",
                format_selector=f"bv*[height<={height}]+ba/b[height<={height}]/b",
                merge_to="mp4",
                height=height,
            )
        )
    if has_audio_only:
        rows.append(
            PlaylistChoice(
                label="Original audio · best",
                detail="No re-encoding · audio only",
                format_selector="ba/b",
            )
        )
    for label, detail, ext, bitrate in (
        ("MP3 · 320 kbps", "Audio only · converted per video", "mp3", 320),
        ("MP3 · 192 kbps", "Audio only · converted per video", "mp3", 192),
        ("M4A · AAC 256 kbps", "Audio only · converted per video", "m4a", 256),
        ("FLAC · Lossless", "Audio only · lossless per video", "flac", 0),
        ("WAV · PCM 16-bit", "Audio only · lossless per video", "wav", 0),
    ):
        rows.append(
            PlaylistChoice(
                label=label,
                detail=detail,
                format_selector="ba/b",
                extract_audio_format=ext,
                extract_audio_bitrate=bitrate,
            )
        )

    suggested = next(
        (row for row in rows if standard_height(row.height) == 1080),
        None,
    )
    if suggested is None:
        suggested = next((row for row in rows if row.height > 0), rows[0])
    return [
        PlaylistChoice(
            label=row.label,
            detail=row.detail,
            format_selector=row.format_selector,
            merge_to=row.merge_to,
            extract_audio_format=row.extract_audio_format,
            extract_audio_bitrate=row.extract_audio_bitrate,
            height=row.height,
            recommended=row is suggested,
        )
        for row in rows
    ]


def build_playlist_summary(
    listing: PlaylistListing,
    sample: Any,
    max_height: int = 4320,
) -> PlaylistSummary:
    if listing.truncated:
        count = f"{len(listing.entries)} of {listing.total} videos (first {len(listing.entries)})"
    else:
        count = f"{len(listing.entries)} videos"

    thumbnail = None
    cover_candidates: list[str] = []
    if isinstance(sample, dict):
        thumbnail = sample.get("thumbnail") or None
        if "cover_candidates" in sample:
            cover_candidates = [
                str(url) for url in (sample.get("cover_candidates") or []) if str(url)
            ]
        else:
            cover_candidates = cover.cover_candidates(
                {
                    "_video_id": sample.get("_video_id")
                    or sample.get("video_id")
                    or sample.get("id")
                    or "",
                    "_platform": sample.get("_platform")
                    or sample.get("platform")
                    or "youtube",
                    "thumbnails": sample.get("thumbnails") or [],
                    "thumbnail": sample.get("thumbnail") or "",
                }
            )
    else:
        thumbnail = getattr(sample, "thumbnail", None) or None
        cover_candidates = [
            str(url) for url in (getattr(sample, "cover_candidates", None) or []) if str(url)
        ]

    return PlaylistSummary(
        title=listing.title,
        uploader=listing.uploader,
        duration_label=f"{count} · downloads one by one",
        thumbnail=thumbnail,
        webpage_url=listing.url,
        preview=None,
        choices=build_playlist_choices(sample, max_height),
        cover_candidates=cover_candidates,
    )


def default_playlist_selection(listing: PlaylistListing, select_all: bool) -> set[str]:
    """URLs ticked when a listing is first shown."""
    if not select_all:
        return set()
    return {entry.url for entry in listing.entries}


def selected_playlist_entries(
    listing: PlaylistListing,
    selection: set[str],
) -> list[PlaylistEntry]:
    """Entries the user ticked, in playlist order."""
    return [entry for entry in listing.entries if entry.url in selection]


def playlist_numbered_entries(listing: PlaylistListing) -> list[dict[str, Any]]:
    """Template/JSON friendly entries preserving one-based playlist positions."""
    return [
        {
            "index": index,
            "position": index + 1,
            "url": entry.url,
            "title": entry.title,
            "duration_label": entry.duration_label,
            "cover_candidates": list(entry.cover_candidates),
        }
        for index, entry in enumerate(listing.entries)
    ]
