"""Subtitle track selection and SRT conversion for sidecar downloads.

yt-dlp exposes captions as a map of language code to a list of formats. The
preview only needs to know *which* languages exist; a real download needs one
specific URL. This module keeps that selection in one place so the preview, the
confirmation dialog and the download endpoint all agree on the same track.

The text is converted to SubRip (``.srt``) when the source is WebVTT or
YouTube's JSON3, because SRT is the format every desktop player and most phones
understand. A source that is already SRT or VTT is passed through untouched.
"""

from __future__ import annotations

import html
import json
import re
from dataclasses import dataclass
from typing import Any

import httpx

from . import config
from .ytdlp import _SKIP_CAPTIONS, _caption_name

# Formats are preferred in this order. VTT is the most portable timed format
# and is what both YouTube's manual and automatic tracks expose.
_EXT_ORDER = ("vtt", "srt", "json3", "srv3", "srv2", "srv1", "ttml")

_VTT_TIME = re.compile(
    r"(?P<start>\d{1,2}:\d{2}:\d{2}[.,]\d{1,3}|\d{1,2}:\d{2}[.,]\d{1,3})"
    r"\s*-->\s*"
    r"(?P<end>\d{1,2}:\d{2}:\d{2}[.,]\d{1,3}|\d{1,2}:\d{2}[.,]\d{1,3})"
)
_TAG = re.compile(r"<[^>]*>")


@dataclass(frozen=True)
class Track:
    code: str
    name: str
    url: str
    ext: str
    automatic: bool = False


def _base_code(code: str) -> str:
    """Reduce ``en-orig``/``a.en``/``zh-Hans``/``hi_FB`` to a base language code."""
    value = str(code or "").strip().lower()
    base = value.split(".")[-1].split("-")[0]
    if base in _SKIP_CAPTIONS:
        return ""
    # Facebook appends the source to its codes (``hi_FB``).
    base = base.split("_")[0]
    return base if base and base not in _SKIP_CAPTIONS else ""


def _best_entry(entries: Any) -> dict[str, Any] | None:
    if not isinstance(entries, list):
        return None
    usable = [
        entry
        for entry in entries
        if isinstance(entry, dict) and str(entry.get("url") or "").strip()
    ]
    if not usable:
        return None
    by_ext = {str(entry.get("ext") or "").lower(): entry for entry in usable}
    for ext in _EXT_ORDER:
        if ext in by_ext:
            return by_ext[ext]
    return usable[0]


def available(info: dict[str, Any]) -> list[dict[str, Any]]:
    """Language codes and names, manual tracks first, English first."""
    manual = {_base_code(code) for code in (info.get("subtitles") or {})}
    automatic = {_base_code(code) for code in (info.get("automatic_captions") or {})}
    manual.discard("")
    automatic.discard("")
    automatic -= manual
    items = [
        {"code": code, "name": _caption_name(code), "automatic": False}
        for code in manual
    ] + [
        {"code": code, "name": _caption_name(code), "automatic": True}
        for code in automatic
    ]
    return sorted(
        items,
        key=lambda item: (
            item["automatic"],
            item["code"] != "en",
            item["name"],
        ),
    )


def find_track(info: dict[str, Any], code: str | None = None) -> Track | None:
    """Pick one caption track. Manual subtitles win over automatic captions.

    With no ``code`` the first available language (English when present) is
    used, which matches the default option shown in the preview.
    """
    wanted = _base_code(code or "")
    for automatic, key in ((False, "subtitles"), (True, "automatic_captions")):
        block = info.get(key)
        if not isinstance(block, dict):
            continue
        # With no explicit language, English wins and the rest stay in a
        # stable alphabetical order so the picker's first option is honoured.
        entries_by_code = sorted(
            block.items(),
            key=lambda item: (_base_code(str(item[0])) != "en", _base_code(str(item[0]))),
        )
        for raw_code, entries in entries_by_code:
            base = _base_code(str(raw_code))
            if wanted and base != wanted:
                continue
            chosen = _best_entry(entries)
            if chosen is None:
                continue
            return Track(
                code=base,
                name=_caption_name(base),
                url=str(chosen["url"]),
                ext=str(chosen.get("ext") or "vtt").lower(),
                automatic=automatic,
            )
    return None


def _headers(info: dict[str, Any]) -> dict[str, str]:
    source = {
        str(key).lower(): str(value)
        for key, value in (info.get("http_headers") or {}).items()
    }
    headers = {
        "User-Agent": source.get("user-agent")
        or f"{config.APP_NAME}/{config.APP_VERSION}",
        "Accept": "text/vtt, application/x-subrip, */*",
    }
    if source.get("cookie"):
        headers["Cookie"] = source["cookie"]
    return headers


def fetch(track: Track, info: dict[str, Any]) -> bytes:
    """Download one caption file. Small enough to keep in memory."""
    with httpx.Client(
        timeout=httpx.Timeout(20.0, connect=8.0),
        follow_redirects=True,
    ) as client:
        response = client.get(track.url, headers=_headers(info))
        response.raise_for_status()
        return response.content


def _clock(value: str, *, comma: bool = True) -> str:
    value = value.strip().replace(",", ".")
    parts = value.split(":")
    if len(parts) == 2:
        hours = 0
        minutes, seconds = parts
    else:
        hours, minutes, seconds = parts[-3:]
    if "." in seconds:
        whole, fraction = seconds.split(".", 1)
    else:
        whole, fraction = seconds, "0"
    fraction = fraction[:3].ljust(3, "0")
    sep = "," if comma else "."
    return f"{int(hours):02d}:{int(minutes):02d}:{int(whole):02d}{sep}{fraction}"


def _cue_text(lines: list[str]) -> str:
    cleaned: list[str] = []
    for line in lines:
        value = html.unescape(_TAG.sub("", line)).strip()
        if not value:
            continue
        # Automatic captions repeat the previous line as a rolling caption.
        if cleaned and cleaned[-1] == value:
            continue
        cleaned.append(value)
    return "\n".join(cleaned)


def srt_from_vtt(text: str) -> str:
    """Convert WebVTT to SubRip, dropping headers, notes and markup."""
    blocks = re.split(r"\r?\n\s*\r?\n", str(text or "").strip())
    cues: list[tuple[str, str, str]] = []
    previous = ""
    for block in blocks:
        lines = [line for line in block.splitlines() if line.strip()]
        if not lines:
            continue
        if lines[0].strip().upper().startswith("WEBVTT"):
            lines = lines[1:]
        if lines and lines[0].strip().upper().startswith(("NOTE", "STYLE", "REGION")):
            continue
        timing_index = next(
            (index for index, line in enumerate(lines) if _VTT_TIME.search(line)),
            None,
        )
        if timing_index is None:
            continue
        match = _VTT_TIME.search(lines[timing_index])
        if match is None:
            continue
        body = _cue_text(lines[timing_index + 1 :])
        if not body or body == previous:
            continue
        previous = body
        cues.append(
            (
                _clock(match.group("start")),
                _clock(match.group("end")),
                body,
            )
        )
    return _render_srt(cues)


def _render_srt(cues: list[tuple[str, str, str]]) -> str:
    out: list[str] = []
    for index, (start, end, body) in enumerate(cues, start=1):
        out.append(str(index))
        out.append(f"{start} --> {end}")
        out.append(body)
        out.append("")
    return "\n".join(out).strip() + ("\n" if out else "")


def srt_from_json3(text: str) -> str:
    """Convert YouTube's ``json3`` caption payload to SubRip."""
    try:
        payload = json.loads(text)
    except ValueError:
        return ""
    events = payload.get("events") if isinstance(payload, dict) else None
    if not isinstance(events, list):
        return ""
    raw: list[tuple[int, int, str]] = []
    for event in events:
        if not isinstance(event, dict) or event.get("tStartMs") is None:
            continue
        segments = event.get("segs") or []
        body = "".join(
            str(segment.get("utf8") or "")
            for segment in segments
            if isinstance(segment, dict)
        )
        body = "\n".join(
            line.strip() for line in body.splitlines() if line.strip()
        )
        if not body:
            continue
        start = max(0, int(event.get("tStartMs") or 0))
        duration = max(0, int(event.get("dDurationMs") or 0))
        raw.append((start, start + duration, body))
    if not raw:
        return ""
    raw.sort(key=lambda item: item[0])
    cues: list[tuple[str, str, str]] = []
    for index, (start, end, body) in enumerate(raw):
        if end <= start:
            next_start = raw[index + 1][0] if index + 1 < len(raw) else start + 2000
            end = max(start + 500, next_start)
        cues.append((_ms_clock(start), _ms_clock(end), body))
    return _render_srt(cues)


def _ms_clock(millis: int) -> str:
    total = max(0, int(millis))
    hours, rest = divmod(total, 3_600_000)
    minutes, rest = divmod(rest, 60_000)
    seconds, millis = divmod(rest, 1_000)
    return f"{hours:02d}:{minutes:02d}:{seconds:02d},{millis:03d}"


def to_srt(content: bytes, ext: str) -> str:
    """Best-effort conversion of one caption file to SubRip."""
    text = content.decode("utf-8-sig", errors="replace")
    ext = (ext or "").lower()
    if ext == "json3":
        return srt_from_json3(text)
    if ext in ("vtt", "webvtt"):
        return srt_from_vtt(text)
    if ext == "srt":
        return text if text.strip() else ""
    # Unknown timed format: the raw payload is better than an empty file.
    return text if text.strip() else ""


def _srt_to_vtt(text: str) -> str:
    """Add the WebVTT header and switch SubRip commas to decimal points."""
    body = str(text or "").replace("\r\n", "\n").strip()
    if not body:
        return ""
    body = re.sub(
        r"(?m)^(\d{2}:\d{2}:\d{2}),(\d{3})(\s*-->)",
        r"\1.\2\3",
        body,
    )
    body = re.sub(
        r"(?m)(--> \d{2}:\d{2}:\d{2}),(\d{3})",
        r"\1.\2",
        body,
    )
    return f"WEBVTT\n\n{body}\n"


def to_vtt(content: bytes, ext: str) -> str:
    """Best-effort conversion of one caption file to WebVTT."""
    text = content.decode("utf-8-sig", errors="replace")
    source = (ext or "").lower()
    if source in ("vtt", "webvtt"):
        body = text.replace("\r\n", "\n").strip()
        if not body:
            return ""
        if body.startswith("WEBVTT"):
            return body + "\n"
        return f"WEBVTT\n\n{body}\n"
    return _srt_to_vtt(to_srt(content, ext))
