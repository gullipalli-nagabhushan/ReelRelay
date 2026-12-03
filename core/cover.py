"""Cover-art retrieval.

The video thumbnail is fetched through the local app (so the user's browser
never needs to talk to Google) and normalised to a JPEG cropped to the shape
the Audio tab asked for: square, 16:9 landscape or 9:16 portrait. The image is
kept in memory; nothing is written to disk unless ffmpeg explicitly needs a
file input (FLAC cover embedding), in which case a short-lived temp file is
created and deleted immediately.
"""

from __future__ import annotations

import logging
import subprocess
from typing import Any

import httpx

from . import config

logger = logging.getLogger(__name__)

_MAX_COVER_BYTES = 12 * 1024 * 1024

# The shapes a caller may request. "auto" is resolved from the source aspect
# ratio: wide artwork stays landscape, tall artwork stays portrait and nearly
# square artwork keeps the safe square tile every player understands.
COVER_SHAPES = ("auto", "landscape", "portrait", "square")


def _source_dimensions(info: dict[str, Any]) -> tuple[int, int]:
    """Best guess at the source image/video aspect, in pixels."""
    width = int(info.get("width") or 0)
    height = int(info.get("height") or 0)
    if width > 0 and height > 0:
        return width, height
    best: tuple[int, int] | None = None
    for thumb in info.get("thumbnails") or []:
        thumb_width = int(thumb.get("width") or 0)
        thumb_height = int(thumb.get("height") or 0)
        if thumb_width <= 0 or thumb_height <= 0:
            continue
        if best is None or thumb_width * thumb_height > best[0] * best[1]:
            best = (thumb_width, thumb_height)
    return best or (0, 0)


def resolve_shape(shape: str | None, info: dict[str, Any]) -> str:
    """Turn ``auto`` into the most suitable concrete cover shape."""
    normalized = str(shape or "auto").strip().lower()
    if normalized in ("landscape", "portrait", "square"):
        return normalized
    width, height = _source_dimensions(info)
    if width and height:
        ratio = width / height
        if ratio >= 1.2:
            return "landscape"
        if ratio <= (1 / 1.2):
            return "portrait"
    return "square"


def cropped_size(width: int, height: int, shape: str) -> tuple[int, int]:
    """Largest centred rectangle of [shape] inside a width×height source.

    This mirrors the ffmpeg filter used by [_to_jpeg] and the Android
    ``centreCrop`` helper, so the Images tab can display the exact resolution
    a download will have before the user starts it. ``auto`` keeps the source
    size, and an unknown shape or missing dimensions returns ``(0, 0)``.
    """
    if width <= 0 or height <= 0:
        return 0, 0
    normalized = str(shape or "auto").strip().lower()
    if normalized == "landscape":
        aspect = 16 / 9
    elif normalized == "portrait":
        aspect = 9 / 16
    elif normalized == "square":
        aspect = 1.0
    else:
        return width, height
    if width / height > aspect:
        out_width, out_height = int(height * aspect), height
    else:
        out_width, out_height = width, int(width / aspect)
    # The MJPEG encoder uses 4:2:0, so ffmpeg rounds a crop down to even
    # dimensions. Matching that keeps the advertised size pixel-exact.
    out_width = max(1, out_width - out_width % 2)
    out_height = max(1, out_height - out_height % 2)
    return out_width, out_height


def cover_candidates(info: dict[str, Any]) -> list[str]:
    """High-resolution JPEG candidates first, then whatever yt-dlp found."""
    video_id = info.get("_video_id") or info.get("id") or ""
    urls: list[str] = []
    # Community-post ids are much longer than YouTube's 11-character video id;
    # inventing i.ytimg.com URLs for them only produces 404s.
    if len(str(video_id)) == 11 and str(info.get("_platform") or "youtube").lower() == "youtube":
        urls.extend(
            [
                f"https://i.ytimg.com/vi/{video_id}/maxresdefault.jpg",
                f"https://i.ytimg.com/vi/{video_id}/sddefault.jpg",
                f"https://i.ytimg.com/vi/{video_id}/hqdefault.jpg",
            ]
        )

    thumbnails = [t for t in (info.get("thumbnails") or []) if t.get("url")]
    thumbnails.sort(key=lambda t: (t.get("width") or 0) * (t.get("height") or 0), reverse=True)
    for thumb in thumbnails:
        url = thumb["url"]
        if url not in urls:
            urls.append(url)
    if info.get("thumbnail") and info["thumbnail"] not in urls:
        urls.append(info["thumbnail"])
    return urls


def _to_jpeg(data: bytes, shape: str = "square") -> bytes | None:
    """Convert any image bytes to a JPEG of the requested shape using ffmpeg.

    Phone players draw album art in a tile. A 16:9 thumbnail handed to them
    uncropped is stretched (a vertical poster becomes tall and thin), so the
    image is centre-cropped to the chosen aspect: square (the safe default),
    16:9 landscape or 9:16 portrait. Commas inside ``min()`` must be escaped
    for ffmpeg's filter parser. Without ffmpeg a JPEG is still usable as-is;
    other formats cannot be converted.
    """
    if not config.FFMPEG:
        return data if data[:2] == b"\xff\xd8" else None
    filters = {
        "square": "crop=min(iw\\,ih):min(iw\\,ih)",
        "landscape": "crop=min(iw\\,ih*16/9):min(ih\\,iw*9/16)",
        "portrait": "crop=min(iw\\,ih*9/16):min(ih\\,iw*16/9)",
    }
    try:
        result = subprocess.run(
            [
                config.FFMPEG,
                "-hide_banner",
                "-loglevel",
                "error",
                "-i",
                "pipe:0",
                "-frames:v",
                "1",
                "-vf",
                filters.get(shape, filters["square"]),
                "-c:v",
                "mjpeg",
                "-q:v",
                "2",
                "-f",
                "image2pipe",
                "pipe:1",
            ],
            input=data,
            capture_output=True,
            timeout=30,
        )
    except Exception:  # noqa: BLE001
        logger.exception("Cover conversion failed")
        return data if data[:2] == b"\xff\xd8" else None
    if result.returncode != 0 or not result.stdout:
        logger.warning("Cover conversion failed: %s", result.stderr[-300:])
        # Keep something rather than losing the art to a broken ffmpeg build.
        return data if data[:2] == b"\xff\xd8" else None
    return result.stdout


def crop_jpeg(data: bytes, shape: str) -> bytes | None:
    """Centre-crop raw image bytes to [shape] and return JPEG bytes.

    Used by the Images tab when a concrete shape is requested. Unlike
    [fetch_cover] this never picks a different source: the caller already has
    the exact photo the user chose.
    """
    return _to_jpeg(data, shape)


def fetch_cover(info: dict[str, Any], shape: str = "square") -> bytes | None:
    """Download the best available cover art as JPEG bytes of [shape]."""
    shape = resolve_shape(shape, info)
    platform = str(info.get("_platform") or "youtube").lower()
    referer = {
        "youtube": config.YOUTUBE_REFERER,
        "instagram": "https://www.instagram.com/",
        "facebook": "https://www.facebook.com/",
    }.get(platform, config.YOUTUBE_REFERER)
    headers = {
        "User-Agent": config.DEFAULT_USER_AGENT,
        "Referer": referer,
        "Accept": "image/avif,image/webp,image/apng,image/*,*/*;q=0.8",
    }
    try:
        with httpx.Client(timeout=httpx.Timeout(20.0), follow_redirects=True) as client:
            for url in cover_candidates(info):
                try:
                    response = client.get(url, headers=headers)
                except httpx.HTTPError as exc:
                    logger.debug("Cover fetch failed for %s: %s", url, exc)
                    continue
                if response.status_code != 200:
                    continue
                data = response.content
                if len(data) < 2048 or len(data) > _MAX_COVER_BYTES:
                    continue
                content_type = response.headers.get("content-type", "").lower()
                if not content_type.startswith("image/") and not data[:4].startswith(b"\x89PNG"):
                    continue
                jpeg = _to_jpeg(data, shape)
                if jpeg:
                    return jpeg
    except Exception:  # noqa: BLE001 - cover art is optional
        logger.exception("Unexpected error while fetching cover art")
    return None
