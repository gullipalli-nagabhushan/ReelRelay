"""Download planning and execution.

A *plan* describes exactly what will be sent to the browser (filename, mime
type, stream URLs, ffmpeg arguments, tags).  Building a plan is cheap and
side-effect free, which lets ``/api/prepare`` validate a click before the
browser starts fetching.  Executing a plan returns a streaming iterator — the
server never writes the media to disk.
"""

from __future__ import annotations

import logging
import os
import re
import tempfile
from dataclasses import dataclass, field
from typing import Any, Callable, Iterator

from . import ai_lyrics, config, cover, id3, lyrics, subtitles
from .accelerator import open_accelerator
from .streaming import DownloadError, FFmpegStream, PreparedStream, RelayStream
from .utils import clean_lyrics, clean_text, human_size, sanitize_filename
from .ytdlp import (
    AUDIO_PROFILES,
    UnavailableError,
    audio_mime,
    build_audio_options,
    build_image_options,
    build_video_options,
    caption_summary,
    find_audio_format,
    find_video_format,
    is_muxed_video,
    normalize_metadata,
    pick_preview_option,
    platform_label,
)

logger = logging.getLogger(__name__)

_VIDEO_MIME = {
    "mp4": "video/mp4",
    "m4v": "video/mp4",
    "webm": "video/webm",
    "mkv": "video/x-matroska",
    "mov": "video/quicktime",
}

_PLATFORM_ORIGINS = {
    "youtube": "https://www.youtube.com/",
    "instagram": "https://www.instagram.com/",
    "facebook": "https://www.facebook.com/",
}

_TAG_KEYS = (
    "title",
    "artist",
    "album",
    "composer",
    "genre",
    "year",
    "track",
    "disc",
    "copyright",
    "publisher",
    "isrc",
)


@dataclass
class DownloadPlan:
    kind: str
    mode: str  # "relay" | "video" | "audio"
    filename: str
    media_type: str
    label: str
    quality: str
    size_label: str
    platform: str = "youtube"
    notes: list[str] = field(default_factory=list)
    content_length: int | None = None
    # ffmpeg output has no exact length up front. This is a best-effort size
    # used only for the progress bar/ETA, never for Content-Length.
    estimated_total: int | None = None

    # Streaming details
    stream_url: str | None = None
    headers: dict[str, str] = field(default_factory=dict)
    container: str = ""
    profile: str | None = None
    video_format: dict[str, Any] | None = None
    audio_format: dict[str, Any] | None = None
    copy_audio_from_video: bool = False

    # Tagging
    tags: dict[str, str] = field(default_factory=dict)
    embed_tags: bool = False
    embed_cover: bool = False
    cover_urls: list[str] = field(default_factory=list)
    # "square", "landscape" or "portrait"; resolved before the plan is built.
    cover_shape: str = "square"
    # Timed LRC text for SYLT/FLAC/MP4 synchronized lyrics, when available.
    synced_lyrics: str = ""
    # Plain or timed lyrics kept for the optional `.lrc` sidecar. The text is
    # never put in the JSON summary; /api/lrc regenerates it from the cache.
    lrc_text: str = ""
    lyrics_sidecar: bool = False
    # Subtitle sidecar chosen in the confirmation dialog ("srt" or "vtt").
    subtitle_format: str = ""
    subtitle_lang: str = ""
    subtitle_name: str = ""
    subtitle_automatic: bool = False
    # Tag fields filled from the description by AI, for the confirmation dialog.
    ai_tags: dict[str, Any] = field(default_factory=dict)

    # What the confirmation dialog should tell the user about extras.
    lyrics: dict[str, Any] = field(default_factory=dict)
    captions: dict[str, Any] = field(default_factory=dict)

    def sidecar_filename(self, extension: str, language: str = "") -> str:
        """Name a companion file after the media file, keeping its folder order."""
        stem = os.path.splitext(self.filename)[0]
        suffix = f".{language}" if language else ""
        return sanitize_filename(f"{stem}{suffix}.{extension}", 180)

    def summary(self) -> dict[str, Any]:
        return {
            "filename": self.filename,
            "media_type": self.media_type,
            "label": self.label,
            "quality": self.quality,
            "kind": self.kind,
            "size_label": self.size_label,
            "mode": self.mode,
            "notes": self.notes,
            "estimated_total": self.estimated_total,
            "lyrics": self.lyrics,
            "ai_tags": self.ai_tags,
            "captions": self.captions,
            "lyrics_sidecar": bool(self.lyrics_sidecar and self.lrc_text),
            "lrc_filename": (
                self.sidecar_filename("lrc")
                if self.lyrics_sidecar and self.lrc_text
                else ""
            ),
            "subtitle": bool(self.subtitle_format and self.subtitle_lang),
            "subtitle_filename": (
                self.sidecar_filename(self.subtitle_format, self.subtitle_lang)
                if self.subtitle_format and self.subtitle_lang
                else ""
            ),
            "subtitle_lang": self.subtitle_lang,
            "subtitle_format": self.subtitle_format,
        }


# --------------------------------------------------------------------------- #
# Helpers
# --------------------------------------------------------------------------- #


def _stream_headers(fmt: dict[str, Any], platform: str | None = None) -> dict[str, str]:
    source = {str(k).lower(): str(v) for k, v in (fmt.get("http_headers") or {}).items()}
    origin = _PLATFORM_ORIGINS.get(str(platform or "youtube").lower(), _PLATFORM_ORIGINS["youtube"])
    headers = {
        "User-Agent": source.get("user-agent") or config.DEFAULT_USER_AGENT,
        "Referer": source.get("referer") or origin,
        "Origin": origin.rstrip("/"),
        "Accept-Language": source.get("accept-language") or "en-US,en;q=0.9",
    }
    cookie = source.get("cookie")
    if cookie:
        headers["Cookie"] = cookie
    return headers


def _is_manifest(fmt: dict[str, Any]) -> bool:
    """Manifests must stay on the origin so relative segment URLs resolve."""
    protocol = str(fmt.get("protocol") or "").lower()
    if any(token in protocol for token in ("m3u8", "dash", "ism")):
        return True
    if fmt.get("manifest_url") or fmt.get("fragments"):
        return True
    path = str(fmt.get("url") or "").split("?", 1)[0].lower()
    return path.endswith((".m3u8", ".mpd", ".ism"))


def _input_url(
    fmt: dict[str, Any],
    platform: str | None,
    *,
    cleanups: list[Callable[[], None]] | None,
    content_type: str,
    label: str,
) -> str:
    """Return the URL ffmpeg should read, accelerating it when possible."""
    url = str(fmt.get("url") or "")
    if cleanups is None or not url or _is_manifest(fmt):
        return url
    try:
        accelerator = open_accelerator(
            url,
            _stream_headers(fmt, platform),
            content_type=content_type,
            label=label,
        )
    except Exception:  # noqa: BLE001 - acceleration is best-effort
        logger.exception("Download accelerator failed for %s; using the direct URL", label)
        return url
    if accelerator is None:
        return url
    cleanups.append(accelerator.close)
    return accelerator.url


def _ffmpeg_input(
    fmt: dict[str, Any],
    platform: str | None = None,
    *,
    cleanups: list[Callable[[], None]] | None = None,
    content_type: str = "video/mp4",
    label: str = "media",
) -> list[str]:
    headers = _stream_headers(fmt, platform)
    header_lines = [
        f"Referer: {headers['Referer']}\r\n",
        f"Origin: {headers['Origin']}\r\n",
        f"Accept-Language: {headers['Accept-Language']}\r\n",
    ]
    if headers.get("Cookie"):
        header_lines.append(f"Cookie: {headers['Cookie']}\r\n")
    return [
        "-user_agent",
        headers["User-Agent"],
        "-headers",
        "".join(header_lines),
        "-rw_timeout",
        "30000000",
        "-reconnect",
        "1",
        "-reconnect_streamed",
        "1",
        "-reconnect_at_eof",
        "1",
        "-reconnect_on_network_error",
        "1",
        "-reconnect_max_retries",
        "8",
        "-reconnect_delay_max",
        "5",
        "-i",
        _input_url(
            fmt,
            platform,
            cleanups=cleanups,
            content_type=content_type,
            label=label,
        ),
    ]


def _ffmpeg_base() -> list[str]:
    if not config.FFMPEG:
        raise UnavailableError(
            "ffmpeg is not installed on this computer, so this format cannot be generated."
        )
    return [
        config.FFMPEG,
        "-hide_banner",
        "-loglevel",
        "error",
        "-nostdin",
        "-y",
    ]


def _metadata_args(
    tags: dict[str, str],
    *,
    with_lyrics: bool = True,
    lyrics_value: str | None = None,
    unsynced_value: str | None = None,
) -> list[str]:
    pairs = [
        ("title", tags.get("title", "")),
        ("artist", tags.get("artist", "")),
        ("album_artist", tags.get("album_artist", "") or tags.get("artist", "")),
        ("album", tags.get("album", "")),
        ("composer", tags.get("composer", "")),
        ("date", tags.get("date", "") or tags.get("year", "")),
        ("genre", tags.get("genre", "")),
        ("track", tags.get("track", "")),
        ("disc", tags.get("disc", "")),
        ("comment", tags.get("comment", "")),
        ("copyright", tags.get("copyright", "")),
        ("isrc", tags.get("isrc", "")),
        ("publisher", tags.get("publisher", "")),
        ("encoder", "ReelRelay"),
    ]
    if with_lyrics:
        if lyrics_value is None:
            lyrics_value = tags.get("lyrics", "")
        pairs.append(("lyrics", lyrics_value))
        if unsynced_value:
            pairs.append(("unsyncedlyrics", unsynced_value))

    args: list[str] = ["-map_metadata", "-1"]
    for key, value in pairs:
        # Lyrics keep their line breaks and LRC timestamps; other values are
        # single-line text.
        value = clean_lyrics(value) if key in ("lyrics", "unsyncedlyrics") else clean_text(value, 240)
        if value:
            args.extend(["-metadata", f"{key}={value}"])
    return args


def _normalise_tags(info: dict[str, Any], overrides: dict[str, str] | None) -> dict[str, str]:
    # Raw yt-dlp data has no derived artist/song split, so normalise it here.
    meta = normalize_metadata(info) if "song_title" not in info else info

    track = str(meta.get("track_number") or "")
    track_total = str(meta.get("track_total") or "")
    if track and track_total and "/" not in track:
        track = f"{track}/{track_total}"

    disc = str(meta.get("disc_number") or "")
    disc_total = str(meta.get("disc_total") or "")
    if disc and disc_total and "/" not in disc:
        disc = f"{disc}/{disc_total}"

    source_year = str(meta.get("year") or "")

    defaults = {
        "title": meta.get("song_title") or meta.get("title") or "",
        "artist": meta.get("artist") or meta.get("channel") or "",
        "album_artist": meta.get("album_artist") or meta.get("artist") or "",
        "album": meta.get("album") or "",
        "composer": meta.get("composer") or "",
        "genre": meta.get("genre") or "",
        "year": meta.get("year") or "",
        "date": meta.get("release_date") or meta.get("year") or "",
        "track": track,
        "disc": disc,
        "comment": f"Source: {meta.get('webpage_url') or meta.get('url') or ''}",
        "copyright": meta.get("copyright") or "",
        "isrc": meta.get("isrc") or "",
        "publisher": meta.get("publisher") or "",
    }
    for key in _TAG_KEYS:
        value = (overrides or {}).get(key)
        if value is not None and str(value).strip():
            defaults[key] = clean_text(str(value), 200)
    album_artist_override = clean_text(
        str((overrides or {}).get("album_artist") or ""), 200
    )
    if album_artist_override:
        defaults["album_artist"] = album_artist_override
    elif clean_text(str((overrides or {}).get("artist") or ""), 200):
        # An edited artist is also the album artist unless one was supplied.
        defaults["album_artist"] = defaults["artist"]
    if "album_artist" in defaults and not defaults["album_artist"]:
        defaults["album_artist"] = defaults["artist"]
    # Keep the full release date unless the user actually changed the year.
    year_override = clean_text(str((overrides or {}).get("year") or ""), 200)
    if year_override and year_override != source_year:
        defaults["date"] = year_override
    return defaults


def _base_name(info: dict[str, Any], tags: dict[str, str]) -> str:
    artist = clean_text(tags.get("artist") or info.get("artist") or "", 90)
    title = clean_text(tags.get("title") or info.get("song_title") or info.get("title") or "", 120)
    categories = [str(category).lower() for category in (info.get("categories") or [])]
    is_music = bool(info.get("artist") or info.get("track") or "music" in categories)
    if is_music and artist and artist.lower() not in title.lower():
        return sanitize_filename(f"{artist} - {title}", 150)
    return sanitize_filename(title or artist or "download", 150)


_KNOWN_EXTENSIONS = {
    ".mp4",
    ".m4v",
    ".webm",
    ".mkv",
    ".mov",
    ".mp3",
    ".m4a",
    ".flac",
    ".wav",
    ".ogg",
    ".opus",
    ".jpg",
    ".jpeg",
    ".png",
    ".webp",
    ".gif",
}


def _with_filename_override(original: str, override: str | None) -> str:
    """Replace the base name while keeping the plan's real extension.

    The user edits the name in the confirmation dialog; the container is
    chosen by the plan (a FLAC download must stay ``.flac``), so any extension
    typed into the field is discarded before the plan's own suffix is added.
    """
    raw = str(override or "").strip()
    if not raw:
        return original
    cleaned = sanitize_filename(raw, 160)
    if not cleaned:
        return original
    extension = os.path.splitext(original)[1]
    stem, typed_ext = os.path.splitext(cleaned)
    if typed_ext.lower() in _KNOWN_EXTENSIONS:
        cleaned = stem.strip(" .")
    if not cleaned:
        return original
    return sanitize_filename(f"{cleaned}{extension}", 180)


def _size_from_formats(video: dict[str, Any] | None, audio: dict[str, Any] | None, duration: int) -> int | None:
    total = 0
    for fmt in (video, audio):
        if not fmt:
            continue
        size = fmt.get("filesize") or fmt.get("filesize_approx")
        if not size:
            tbr = fmt.get("tbr") or fmt.get("abr")
            if tbr and duration:
                size = int(float(tbr) * 1000 / 8 * duration)
        if not size:
            return None
        total += int(size)
    return total or None


def resolve_lyrics(
    info: dict[str, Any],
    tags: dict[str, str],
    duration: int = 0,
    use_ai: bool = False,
) -> lyrics.Result | None:
    """Return lyrics for embedding and/or an ``.lrc`` sidecar.

    Shared by the planner and ``/api/lrc`` so the audio file and its sidecar
    start from the same lookup. ``use_ai`` is the explicit Groq opt-in for
    transcription. A failure never blocks the download.
    """
    try:
        if use_ai:
            result, _cached = ai_lyrics.resolve(
                info, tags, max(0, int(duration))
            )
            return result
        return lyrics.probe_result(info, tags, max(0, int(duration)))
    except Exception:  # noqa: BLE001 - lyrics are optional
        logger.exception("Lyrics lookup failed; continuing without lyrics")
        return None


def _choose_subtitle(
    info: dict[str, Any], language: str | None, fmt: str | None
) -> tuple[str, str, str, bool]:
    """Resolve the requested subtitle sidecar to (lang, format, name, auto)."""
    chosen = str(fmt or "").strip().lower()
    if chosen not in ("srt", "vtt"):
        return "", "", "", False
    track = subtitles.find_track(info, language)
    if track is None:
        return "", "", "", False
    return chosen, track.code, track.name, track.automatic


# --------------------------------------------------------------------------- #
# Plan builders
# --------------------------------------------------------------------------- #


def plan_video(
    info: dict[str, Any],
    *,
    option_id: str | None,
    height: int | None,
    container: str | None,
    tags_override: dict[str, str] | None,
    merge_container: str | None = None,
) -> DownloadPlan:
    options = build_video_options(info)
    option = next((item for item in options if item["id"] == option_id), None)

    if option is None and height:
        # Fall back to a similar option if the page is a little stale.
        wanted_container = (container or "mp4").lower()
        option = next(
            (
                item
                for item in options
                if int(item["height"]) == int(height) and item["container"] == wanted_container
            ),
            None,
        )
    if option is None and height:
        option = next((item for item in options if int(item["height"]) == int(height)), None)
    if option is None:
        raise UnavailableError(
            "That video quality is not available. Refresh the preview and choose a quality again."
        )

    video_fmt, audio_fmt = find_video_format(info, option["id"])
    duration = int(info.get("duration") or 0)
    platform = str(info.get("_platform") or "youtube").lower()
    tags = _normalise_tags(info, tags_override)
    base = _base_name(info, tags)
    quality_suffix = option["quality"]
    container = option["container"]
    wanted_container = str(merge_container or "").strip().lower()
    if option["needs_merge"] and wanted_container in ("mp4", "webm", "mkv", "m4v"):
        container = wanted_container

    notes: list[str] = []
    if option["needs_merge"]:
        notes.append("Video and audio are muxed live while streaming — the first bytes take a few seconds.")

    if not option["needs_merge"] and not option.get("direct", True):
        # HLS / DASH manifests cannot be relayed byte-for-byte, so ffmpeg
        # remuxes the single stream (audio included) while it delivers it.
        ext = str(video_fmt.get("ext") or container)
        filename = f"{base} [{quality_suffix}].{ext}"
        size = _size_from_formats(video_fmt, None, duration)
        notes.append("This link uses a segmented stream, so ffmpeg remuxes it live.")
        return DownloadPlan(
            kind="video",
            mode="video",
            filename=sanitize_filename(filename, 180),
            media_type=_VIDEO_MIME.get(ext, "video/mp4"),
            label=option["codec"],
            quality=quality_suffix,
            size_label=option["size_label"],
            platform=platform,
            notes=notes,
            content_length=None,
            estimated_total=size,
            container=ext,
            video_format=video_fmt,
            headers=_stream_headers(video_fmt, platform),
            copy_audio_from_video=True,
        )

    if not option["needs_merge"]:
        ext = str(video_fmt.get("ext") or container)
        filename = f"{base} [{quality_suffix}].{ext}"
        size = _size_from_formats(video_fmt, None, duration)
        return DownloadPlan(
            kind="video",
            mode="relay",
            filename=sanitize_filename(filename, 180),
            media_type=_VIDEO_MIME.get(ext, "application/octet-stream"),
            label=option["codec"],
            quality=quality_suffix,
            size_label=option["size_label"],
            platform=platform,
            notes=notes,
            content_length=size,
            estimated_total=size,
            stream_url=str(video_fmt["url"]),
            headers=_stream_headers(video_fmt, platform),
            container=ext,
            video_format=video_fmt,
        )

    if audio_fmt is None:
        raise UnavailableError("This quality has no matching audio stream.")

    filename = f"{base} [{quality_suffix}].{container}"
    size = _size_from_formats(video_fmt, audio_fmt, duration)
    return DownloadPlan(
        kind="video",
        mode="video",
        filename=sanitize_filename(filename, 180),
        media_type=_VIDEO_MIME.get(container, "video/mp4"),
        label=option["codec"],
        quality=quality_suffix,
        size_label=human_size(size) if size else option["size_label"],
        platform=platform,
        notes=notes,
        content_length=None,  # live muxing: length is not known up front
        estimated_total=size,
        container=container,
        video_format=video_fmt,
        audio_format=audio_fmt,
        headers=_stream_headers(video_fmt, platform),
    )


def plan_image(
    info: dict[str, Any],
    *,
    option_id: str | None,
    tags_override: dict[str, str] | None,
    cover_shape: str = "auto",
) -> DownloadPlan:
    """Build a plan for one photo, carousel image or video cover image.

    ``auto`` keeps the photo at its original resolution and format. An explicit
    landscape/portrait/square choice centre-crops it to a JPEG, exactly like
    the audio cover control, so the Images tab can hand back a ready-to-use
    wallpaper or social tile.
    """
    options = build_image_options(info)
    option = next((item for item in options if item["id"] == option_id), None)
    if option is None:
        raise UnavailableError(
            "That image is no longer available. Refresh the preview and choose it again."
        )

    platform = str(info.get("_platform") or "youtube").lower()
    tags = _normalise_tags(info, tags_override)
    base = _base_name(info, tags)
    if len(options) > 1:
        base = f"{base} {int(option.get('index') or 0) + 1}"

    shape = str(cover_shape or "auto").strip().lower()
    crop = shape in ("landscape", "portrait", "square")
    extension = "jpg" if crop else str(option["ext"])
    filename = f"{base}.{extension}"
    output_label = str(option.get("size_label") or "Original size")
    if crop:
        out_width, out_height = cover.cropped_size(
            int(option.get("width") or 0),
            int(option.get("height") or 0),
            shape,
        )
        if out_width and out_height:
            output_label = f"{out_width}×{out_height}"

    headers = _stream_headers(
        {"http_headers": option.get("_headers") or {}},
        platform,
    )
    notes = (
        [
            f"The photo is centre-cropped to {shape} ({output_label}) and saved as a JPEG.",
            "The original photo is untouched on the source site.",
        ]
        if crop
        else ["The image is relayed as-is at its original resolution."]
    )
    return DownloadPlan(
        kind="image",
        mode="image_crop" if crop else "image",
        filename=sanitize_filename(filename, 180),
        media_type="image/jpeg" if crop else str(option.get("media_type") or "image/jpeg"),
        label=str(option.get("label") or "Image"),
        quality=str(option.get("quality") or "Photo"),
        size_label=output_label,
        platform=platform,
        notes=notes,
        content_length=None,
        estimated_total=None,
        stream_url=str(option["_url"]),
        headers=headers,
        container=extension,
        cover_shape=shape if crop else "auto",
        lyrics=lyrics.describe(
            lyrics.SOURCE_VIDEO,
            detail="Image downloads do not embed tags or lyrics.",
        ),
    )


def plan_preview(info: dict[str, Any]) -> DownloadPlan | None:
    """Build a small, browser-playable plan for the inline preview player.

    Returns ``None`` when the link exposes no rendition a ``<video>`` element
    can play, so the page can fall back to a thumbnail instead of a broken
    player.
    """
    option = pick_preview_option(info)
    if option is None:
        return None
    try:
        plan = plan_video(
            info,
            option_id=option["id"],
            height=None,
            container=None,
            tags_override=None,
        )
    except UnavailableError:
        return None
    if plan.media_type not in ("video/mp4", "video/webm", "video/x-matroska", "video/quicktime"):
        return None
    plan.notes.append("Preview stream — small and optimised for instant playback.")
    return plan


def plan_audio(
    info: dict[str, Any],
    *,
    profile: str,
    format_id: str | None,
    tags_override: dict[str, str] | None,
    embed_tags: bool,
    embed_cover: bool,
    use_ai_lyrics: bool = False,
    use_ai_tags: bool = False,
    cover_shape: str = "auto",
    lyrics_sidecar: bool = False,
) -> DownloadPlan:
    duration = int(info.get("duration") or 0)
    platform = str(info.get("_platform") or "youtube").lower()
    tags = _normalise_tags(info, tags_override)
    base = _base_name(info, tags)
    resolved_shape = cover.resolve_shape(cover_shape, info)

    if profile == "original":
        source = find_audio_format(info, format_id, allow_progressive=False)
        cover_urls = cover.cover_candidates(info)
        ext = str(source.get("ext") or "m4a")
        size = source.get("filesize") or source.get("filesize_approx")
        if not size and duration:
            tbr = source.get("abr") or source.get("tbr")
            size = int(float(tbr) * 1000 / 8 * duration) if tbr else None
        notes = [
            f"Sent byte-for-byte as {platform_label(platform)} encodes it — no re-encoding, no embedded tags."
        ]
        lrc_text = ""
        lyrics_status = lyrics.describe(
            lyrics.SOURCE_NOT_EMBEDDED,
            detail="The original stream is sent untouched, so no tags or lyrics are added.",
        )
        if lyrics_sidecar:
            result = resolve_lyrics(
                info, tags, duration, use_ai=use_ai_lyrics
            )
            if result is not None and result.available:
                lrc_text = result.synced or result.plain
                notes.append(
                    "Lyrics are saved as a .lrc file next to the audio; "
                    "the audio itself is not modified."
                )
                lyrics_status = lyrics.describe(
                    result.source,
                    text=result.plain,
                    embedded=False,
                    detail=result.label,
                    synchronized=result.synchronized,
                    sidecar=True,
                )
            elif result is not None:
                lyrics_status = lyrics.describe(result.source, detail=result.label)
        return DownloadPlan(
            kind="audio",
            mode="relay",
            filename=sanitize_filename(f"{base}.{ext}", 180),
            media_type=audio_mime(ext),
            label="Original audio",
            quality=f"{int(round(float(source.get('abr') or 0)))} kbps",
            size_label=human_size(size),
            platform=platform,
            notes=notes,
            content_length=int(size) if size else None,
            estimated_total=int(size) if size else None,
            stream_url=str(source["url"]),
            headers=_stream_headers(source, platform),
            container=ext,
            profile="original",
            audio_format=source,
            cover_urls=cover_urls,
            cover_shape=resolved_shape,
            lrc_text=lrc_text,
            lyrics_sidecar=bool(lyrics_sidecar and lrc_text),
            lyrics=lyrics_status,
        )

    # The original stream is relayed untouched, so asking Groq for tags there
    # would cost a request that could never be embedded. Every converted
    # profile (including WAV's basic fields) can use the suggestions.
    definition = AUDIO_PROFILES.get(profile)
    if definition is None:
        raise UnavailableError("Unknown audio format. Refresh the preview and pick a format again.")
    if not config.FFMPEG_OK:
        raise UnavailableError("ffmpeg is required for converted audio (MP3, FLAC, M4A, WAV).")

    ai_tag_info: dict[str, Any] = {}
    ai_tag_warnings: list[str] = []
    if use_ai_tags:
        suggestions, ai_tag_info, ai_tag_warnings = ai_lyrics.enrich_tags(info, tags)
        # The description is authoritative for a song: the title is the song
        # name (never the video title), the album is the movie/album, and the
        # credits name the composer, singers, label and year. Applying every
        # returned value is why this option exists.
        for field, value in suggestions.items():
            tags[field] = value
        if suggestions.get("artist"):
            tags["album_artist"] = suggestions.get("album_artist") or suggestions["artist"]
        if suggestions.get("year") and not suggestions.get("date"):
            tags["date"] = suggestions["year"]
        if suggestions:
            base = _base_name(info, tags)

    cover_urls = cover.cover_candidates(info)
    source = find_audio_format(info, None, allow_progressive=True)
    from_video = is_muxed_video(source)
    ext = definition["ext"]
    bitrate = definition["bitrate"]
    estimated = int(duration * bitrate * 1000 / 8) if duration and bitrate else None
    if profile == "wav":
        estimated = int(duration * 44100 * 2 * 2) if duration else None
    elif profile == "flac":
        estimated = int(duration * 200_000) if duration else None

    tags_supported = bool(definition["tags"])
    cover_supported = bool(definition["cover"])
    notes: list[str] = []
    if ai_tag_info:
        notes.append("Song tags were filled from the description with AI.")
    notes.extend(ai_tag_warnings)

    # Lyrics are looked up once and reused for embedding and for the optional
    # .lrc sidecar. WAV cannot embed them, but a sidecar still works there.
    embedding = bool(embed_tags and tags_supported and definition["ext"] != "wav")
    lyrics_status = lyrics.describe(
        lyrics.SOURCE_NOT_EMBEDDED,
        detail="Tag embedding is off, so no tags or lyrics are added.",
    )
    synced_lyrics = ""
    lrc_text = ""
    if definition["ext"] == "wav" and not lyrics_sidecar:
        lyrics_status = lyrics.describe(
            lyrics.SOURCE_UNSUPPORTED,
            detail="WAV has no lyrics field, so lyrics are not added.",
        )
    elif embedding or lyrics_sidecar:
        result = resolve_lyrics(
            info, tags, duration, use_ai=use_ai_lyrics
        )
        if result is None:
            lyrics_status = lyrics.describe(lyrics.SOURCE_ERROR)
        elif result.available:
            if embedding:
                tags["lyrics"] = result.plain
                synced_lyrics = result.synced
                notes.append(
                    "Synchronized lyrics are embedded."
                    if synced_lyrics
                    else "Lyrics are embedded."
                )
            if lyrics_sidecar:
                lrc_text = result.synced or result.plain
                notes.append("Lyrics are also saved as a .lrc file next to the audio.")
            lyrics_status = lyrics.describe(
                result.source,
                text=result.plain,
                embedded=(False if definition["ext"] == "wav" else embedding)
                if embed_tags
                else None,
                detail=result.label,
                synchronized=result.synchronized,
                sidecar=bool(lyrics_sidecar and lrc_text),
            )
        else:
            lyrics_status = lyrics.describe(
                result.source,
                text=result.plain,
                embedded=False,
                detail=result.label,
            )

    if from_video:
        notes.append("This link has no standalone audio stream, so the audio track is extracted from the video.")
    if profile == "mp3_320" or profile == "mp3_192":
        notes.append("Cover art and tags are injected into the stream as it is sent.")
    if profile == "m4a_256":
        notes.append(
            "Tags and lyrics are embedded; streamed M4A cannot carry cover art — use MP3 or FLAC for artwork."
        )
    if profile == "wav":
        notes.append("WAV supports basic title/artist/album/date/genre/track/copyright tags only — no cover art, lyrics or composer.")
    if definition["lossless"]:
        notes.append("Lossless output — expect a large file.")

    return DownloadPlan(
        kind="audio",
        mode="audio",
        filename=sanitize_filename(f"{base}.{ext}", 180),
        media_type=audio_mime(ext),
        label=f"{definition['label']} {definition['detail']}",
        quality=definition["detail"],
        size_label=human_size(estimated) if estimated else "size varies",
        platform=platform,
        notes=notes,
        content_length=None,
        estimated_total=estimated,
        container=ext,
        profile=profile,
        audio_format=source,
        tags=tags,
        embed_tags=bool(embed_tags and tags_supported),
        embed_cover=bool(embed_cover and cover_supported),
        cover_urls=cover_urls,
        cover_shape=resolved_shape,
        synced_lyrics=synced_lyrics,
        lrc_text=lrc_text,
        lyrics_sidecar=bool(lyrics_sidecar and lrc_text),
        ai_tags=ai_tag_info,
        lyrics=lyrics_status,
    )


_RULE_HEIGHT = re.compile(r"height\s*<=\s*(\d+)", re.IGNORECASE)
_RULE_CONTAINERS = ("mp4", "webm", "mkv", "m4v")


def _playlist_rule_profile(ext: str | None, bitrate: int) -> str:
    fmt = str(ext or "").strip().lower()
    if fmt == "flac":
        return "flac"
    if fmt == "wav":
        return "wav"
    if fmt == "m4a":
        return "m4a_256"
    if fmt == "mp3":
        return "mp3_192" if int(bitrate or 0) == 192 else "mp3_320"
    return "mp3_320"


def _choose_rule_video_option(
    info: dict[str, Any],
    *,
    cap: int,
    container: str | None,
) -> dict[str, Any]:
    options = build_video_options(info)
    if not options:
        raise UnavailableError(
            "This video in the playlist has no downloadable video stream."
        )
    eligible = options
    if cap > 0:
        within = [
            option
            for option in options
            if 0 < int(option.get("height") or 0) <= cap
        ]
        if within:
            eligible = within

    def rank(option: dict[str, Any]) -> tuple[int, int, int, int]:
        height = int(option.get("height") or 0)
        preferred = 1 if container and option.get("container") == container else 0
        recommended = 1 if option.get("recommended") else 0
        family = str(option.get("codec_family") or "")
        family_rank = {"h264": 4, "h265": 3, "av1": 2, "vp9": 1}.get(family, 0)
        return (height, preferred, recommended, family_rank)

    return max(eligible, key=rank)


def plan_playlist_rule(
    info: dict[str, Any],
    *,
    format_selector: str | None,
    merge_to: str | None = None,
    extract_audio_format: str | None = None,
    extract_audio_bitrate: int = 0,
    tags_override: dict[str, str] | None = None,
    embed_tags: bool = True,
    embed_cover: bool = True,
    cover_shape: str = "auto",
    use_ai_lyrics: bool = False,
    use_ai_tags: bool = False,
    lyrics_sidecar: bool = False,
) -> DownloadPlan:
    """Resolve a playlist quality rule against one entry's formats.

    The playlist picker does not resolve streams ahead of time: each row is a
    yt-dlp-style selector (``bv*+ba/b``, ``bv*[height<=1080]+ba/b[...]/b`` or
    ``ba/b`` with a conversion target).  The web planner translates that same
    rule into a :class:`DownloadPlan` for the entry being downloaded.
    """
    selector = str(format_selector or "").strip()
    lowered = selector.lower()
    merge = str(merge_to or "").strip().lower() or None
    if merge not in _RULE_CONTAINERS:
        merge = None
    extract = str(extract_audio_format or "").strip().lower() or None
    bitrate = max(0, int(extract_audio_bitrate or 0))

    audio_rule = extract is not None or (
        merge is None
        and (
            not lowered
            or lowered
            in ("ba/b", "ba", "bestaudio", "bestaudio/best", "bestaudio/b")
        )
    )
    if audio_rule:
        profile = (
            "original" if extract is None else _playlist_rule_profile(extract, bitrate)
        )
        if profile == "original":
            try:
                return plan_audio(
                    info,
                    profile="original",
                    format_id=None,
                    tags_override=tags_override,
                    embed_tags=embed_tags,
                    embed_cover=embed_cover,
                    use_ai_lyrics=use_ai_lyrics,
                    use_ai_tags=use_ai_tags,
                    cover_shape=cover_shape,
                    lyrics_sidecar=lyrics_sidecar,
                )
            except UnavailableError:
                # yt-dlp's `ba/b` falls back to the best combined stream. It is
                # not an audio-only file, so convert its soundtrack to MP3.
                profile = "mp3_320"
        return plan_audio(
            info,
            profile=profile,
            format_id=None,
            tags_override=tags_override,
            embed_tags=embed_tags,
            embed_cover=embed_cover,
            use_ai_lyrics=use_ai_lyrics,
            use_ai_tags=use_ai_tags,
            cover_shape=cover_shape,
            lyrics_sidecar=lyrics_sidecar,
        )

    match = _RULE_HEIGHT.search(selector)
    cap = int(match.group(1)) if match else 0
    option = _choose_rule_video_option(info, cap=cap, container=merge)
    plan = plan_video(
        info,
        option_id=option["id"],
        height=None,
        container=merge,
        tags_override=tags_override,
        merge_container=merge,
    )
    plan.lyrics = lyrics.describe(lyrics.SOURCE_VIDEO)
    return plan


# --------------------------------------------------------------------------- #
# Execution
# --------------------------------------------------------------------------- #


def _video_command(
    plan: DownloadPlan,
    cleanups: list[Callable[[], None]] | None = None,
) -> list[str]:
    assert plan.video_format is not None
    command = _ffmpeg_base()
    command += _ffmpeg_input(
        plan.video_format,
        plan.platform,
        cleanups=cleanups,
        content_type=plan.media_type,
        label="video",
    )
    if plan.audio_format is not None:
        audio_ext = str(plan.audio_format.get("ext") or "m4a")
        command += _ffmpeg_input(
            plan.audio_format,
            plan.platform,
            cleanups=cleanups,
            content_type=audio_mime(audio_ext),
            label="audio",
        )
        command += ["-map", "0:v:0", "-map", "1:a:0"]
    elif plan.copy_audio_from_video:
        command += ["-map", "0:v:0", "-map", "0:a:0?"]
    else:
        command += ["-map", "0:v:0"]
    command += ["-c", "copy", "-map_metadata", "-1", "-max_muxing_queue_size", "4096"]
    if plan.container == "mp4":
        command += [
            "-movflags",
            "frag_keyframe+empty_moov+default_base_moof",
            "-f",
            "mp4",
        ]
    elif plan.container == "webm":
        command += ["-f", "webm"]
    else:
        command += ["-f", "matroska"]
    command += ["pipe:1"]
    return command


def _audio_command(
    plan: DownloadPlan,
    cover_path: str | None,
    cleanups: list[Callable[[], None]] | None = None,
) -> list[str]:
    assert plan.audio_format is not None
    command = _ffmpeg_base()
    command += _ffmpeg_input(
        plan.audio_format,
        plan.platform,
        cleanups=cleanups,
        content_type=plan.media_type,
        label="audio",
    )
    if cover_path:
        command += ["-i", cover_path, "-map", "0:a:0", "-map", "1:v:0", "-c:v", "copy"]
        command += ["-disposition:v", "attached_pic"]
    else:
        command += ["-map", "0:a:0"]

    profile = plan.profile
    if profile in ("mp3_320", "mp3_192"):
        bitrate = "320k" if profile == "mp3_320" else "192k"
        # Tags are added by the Python ID3 writer so they survive a pipe.
        command += [
            "-c:a",
            "libmp3lame",
            "-b:a",
            bitrate,
            "-id3v2_version",
            "0",
            "-write_id3v1",
            "0",
            "-map_metadata",
            "-1",
        ]
        command += ["-f", "mp3", "pipe:1"]
        return command

    if profile == "flac":
        command += ["-c:a", "flac", "-compression_level", "5"]
        # Poweramp gives the LYRICS field priority and parses LRC timestamps;
        # UNSYNCEDLYRICS keeps a clean plain fallback for other players.
        timed = plan.synced_lyrics if config.LYRICS_SYNCED else ""
        command += _metadata_args(
            plan.tags,
            lyrics_value=timed or plan.tags.get("lyrics", ""),
            unsynced_value=plan.tags.get("lyrics", "") if timed else None,
        )
        command += ["-f", "flac", "pipe:1"]
        return command

    if profile == "m4a_256":
        command += [
            "-c:a",
            "aac",
            "-b:a",
            "256k",
            "-movflags",
            "frag_keyframe+empty_moov+default_base_moof",
        ]
        timed = plan.synced_lyrics if config.LYRICS_SYNCED else ""
        command += _metadata_args(
            plan.tags,
            lyrics_value=timed or plan.tags.get("lyrics", ""),
        )
        command += ["-f", "mp4", "pipe:1"]
        return command

    if profile == "wav":
        command += ["-c:a", "pcm_s16le"]
        command += _metadata_args(plan.tags, with_lyrics=False)
        command += ["-f", "wav", "pipe:1"]
        return command

    raise UnavailableError("This audio format is not supported.")


class _TempCover:
    """Tiny helper that guarantees the cover file is deleted."""

    def __init__(self, data: bytes) -> None:
        handle = tempfile.NamedTemporaryFile(prefix="reelrelay-cover-", suffix=".jpg", delete=False)
        try:
            handle.write(data)
            handle.flush()
        finally:
            handle.close()
        self.path = handle.name

    def cleanup(self) -> None:
        try:
            os.unlink(self.path)
        except OSError:
            pass


def _combine_cleanups(
    cleanups: list[Callable[[], None]],
) -> Callable[[], None] | None:
    """Run every cleanup, newest first, never letting one failure stop the rest."""
    if not cleanups:
        return None

    def run() -> None:
        for cleanup in reversed(cleanups):
            try:
                cleanup()
            except Exception:  # noqa: BLE001
                logger.warning("Cleanup step failed", exc_info=True)

    return run


def prepare_stream(plan: DownloadPlan) -> PreparedStream:
    """Open the underlying stream. Blocking; call from a worker thread."""
    if plan.mode == "image_crop":
        if not plan.stream_url:
            raise DownloadError("No image URL was resolved for this download.")
        relay = RelayStream(plan.stream_url, plan.headers).open()
        try:
            data = b"".join(relay.chunks)
        except Exception as exc:  # noqa: BLE001 - surface a friendly message
            raise DownloadError(
                "The photo could not be fetched from the source. Reload the preview and try again."
            ) from exc
        finally:
            relay.close()
        if not data:
            raise DownloadError("The source returned an empty photo. Reload the preview and try again.")
        cropped = cover.crop_jpeg(data, plan.cover_shape)
        if not cropped:
            raise DownloadError(
                "The photo could not be cropped. Choose Auto to keep the original instead."
            )
        return PreparedStream(
            chunks=iter([cropped]),
            close=lambda: None,
            content_length=len(cropped),
        )

    if plan.mode == "image":
        if not plan.stream_url:
            raise DownloadError("No image URL was resolved for this download.")
        # Images are small and normally served with a plain 200; relaying them
        # directly avoids the extra range probes the media proxy performs.
        return RelayStream(plan.stream_url, plan.headers).open()

    if plan.mode == "relay":
        if not plan.stream_url:
            raise DownloadError("No media URL was resolved for this download.")
        # Some origins reject an open-ended range (ffmpeg and the relay both
        # start that way), so relay through the bounded-range proxy too. It
        # returns None when the origin has no range support, leaving the
        # direct URL untouched.
        accelerator = open_accelerator(
            plan.stream_url,
            plan.headers,
            content_type=plan.media_type,
            label=f"relay {plan.quality}",
        )
        if accelerator is None:
            return RelayStream(plan.stream_url, plan.headers).open()
        try:
            prepared = RelayStream(accelerator.url, plan.headers).open()
        except Exception:
            accelerator.close()
            raise

        close_relay = prepared.close
        relay_chunks = prepared.chunks

        def chunks() -> Iterator[bytes]:
            try:
                yield from relay_chunks
            finally:
                accelerator.close()

        def close() -> None:
            try:
                close_relay()
            finally:
                accelerator.close()

        prepared.chunks = chunks()
        prepared.close = close
        return prepared

    if plan.mode == "video":
        cleanups: list[Callable[[], None]] = []
        try:
            command = _video_command(plan, cleanups)
        except Exception:
            cleanup = _combine_cleanups(cleanups)
            if cleanup is not None:
                cleanup()
            raise
        stream = FFmpegStream(
            command,
            label=f"video {plan.quality}",
            cleanup=_combine_cleanups(cleanups),
        )
        return stream.open()

    if plan.mode == "audio":
        temp_cover: _TempCover | None = None
        prefix = b""
        cover_bytes: bytes | None = None

        if plan.embed_cover and plan.mode == "audio":
            cover_bytes = _fetch_plan_cover(plan)

        if cover_bytes and plan.profile in ("mp3_320", "mp3_192"):
            if plan.embed_tags:
                prefix = id3.build_tag(
                    plan.tags,
                    cover_bytes,
                    synced_lyrics=plan.synced_lyrics,
                    prefer_synced=config.LYRICS_SYNCED,
                )
        elif cover_bytes and plan.profile == "flac":
            temp_cover = _TempCover(cover_bytes)

        if plan.profile in ("mp3_320", "mp3_192") and plan.embed_tags and not prefix:
            prefix = id3.build_tag(
                plan.tags,
                None,
                synced_lyrics=plan.synced_lyrics,
                prefer_synced=config.LYRICS_SYNCED,
            )

        cleanups: list[Callable[[], None]] = []
        if temp_cover is not None:
            cleanups.append(temp_cover.cleanup)
        try:
            command = _audio_command(
                plan,
                temp_cover.path if temp_cover else None,
                cleanups,
            )
        except Exception:
            cleanup = _combine_cleanups(cleanups)
            if cleanup is not None:
                cleanup()
            raise
        stream = FFmpegStream(
            command,
            prefix=prefix,
            label=f"audio {plan.profile}",
            cleanup=_combine_cleanups(cleanups),
        )
        return stream.open()

    raise DownloadError("Unsupported download mode.")


def _fetch_plan_cover(plan: DownloadPlan) -> bytes | None:
    """Fetch cover art for a plan without needing the full info dict."""
    fake_info = {
        "_video_id": "",
        "_platform": plan.platform,
        "thumbnails": [],
        "thumbnail": "",
    }
    # cover.cover_candidates accepts pre-built URLs through the thumbnail list.
    fake_info["thumbnails"] = [{"url": url, "width": 1280, "height": 720} for url in plan.cover_urls]
    try:
        return cover.fetch_cover(fake_info, plan.cover_shape)
    except Exception:  # noqa: BLE001 - album art is optional
        logger.exception("Cover art retrieval failed; continuing without it")
        return None


def build_plan(
    info: dict[str, Any],
    *,
    kind: str,
    option_id: str | None = None,
    height: int | None = None,
    container: str | None = None,
    profile: str | None = None,
    format_id: str | None = None,
    format_selector: str | None = None,
    merge_to: str | None = None,
    extract_audio_format: str | None = None,
    extract_audio_bitrate: int = 0,
    tags: dict[str, str] | None = None,
    embed_tags: bool = True,
    embed_cover: bool = True,
    cover_shape: str = "auto",
    use_ai_lyrics: bool = False,
    use_ai_tags: bool = False,
    filename: str | None = None,
    lyrics_sidecar: bool = False,
    subtitle_lang: str | None = None,
    subtitle_format: str | None = None,
) -> DownloadPlan:
    if format_selector:
        plan = plan_playlist_rule(
            info,
            format_selector=format_selector,
            merge_to=merge_to,
            extract_audio_format=extract_audio_format,
            extract_audio_bitrate=extract_audio_bitrate,
            tags_override=tags,
            embed_tags=embed_tags,
            embed_cover=embed_cover,
            cover_shape=cover_shape,
            use_ai_lyrics=use_ai_lyrics,
            use_ai_tags=use_ai_tags,
            lyrics_sidecar=lyrics_sidecar,
        )
        kind = plan.kind
    elif kind == "video":
        plan = plan_video(
            info,
            option_id=option_id,
            height=height,
            container=container,
            tags_override=tags,
        )
        plan.lyrics = lyrics.describe(lyrics.SOURCE_VIDEO)
        # Companion lyrics belong to audio downloads. A video download keeps
        # its own caption sidecar instead, so the two options stay distinct.
    elif kind == "image":
        plan = plan_image(
            info,
            option_id=option_id,
            tags_override=tags,
            cover_shape=cover_shape,
        )
    elif kind == "audio":
        if not profile:
            profile = "mp3_320"
        plan = plan_audio(
            info,
            profile=profile,
            format_id=format_id,
            tags_override=tags,
            embed_tags=embed_tags,
            embed_cover=embed_cover,
            use_ai_lyrics=use_ai_lyrics,
            use_ai_tags=use_ai_tags,
            cover_shape=cover_shape,
            lyrics_sidecar=lyrics_sidecar,
        )
    else:
        raise UnavailableError("Unknown download type.")

    # Subtitles are not burned into the output, but a caption sidecar can be
    # saved next to a video. Audio downloads keep the lyrics option instead,
    # so an audio request can never unexpectedly fetch a subtitle track.
    plan.captions = caption_summary(info)
    plan.captions["options"] = subtitles.available(info)[:80]
    if plan.kind == "video" and subtitle_format:
        fmt, code, name, automatic = _choose_subtitle(
            info, subtitle_lang, subtitle_format
        )
        if fmt:
            plan.subtitle_format = fmt
            plan.subtitle_lang = code
            plan.subtitle_name = name
            plan.subtitle_automatic = automatic
    plan.filename = _with_filename_override(plan.filename, filename)
    return plan
