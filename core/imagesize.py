"""Read image dimensions from the first bytes a CDN serves.

yt-dlp's thumbnail metadata occasionally disagrees with the actual file:
YouTube reports a 1920x1080 ``maxresdefault`` thumbnail while the CDN serves a
1280x720 image. The Images tab promises the exact resolution a shape will save,
so the server reads the real header once per URL and falls back to the reported
size when the request fails or the format is unknown.
"""

from __future__ import annotations

import logging
import threading
from typing import Any

import httpx

logger = logging.getLogger(__name__)

# Every supported format stores its dimensions in the first few hundred bytes.
# 64 KiB is generous enough for a JPEG with large metadata blocks and small
# enough that probing a carousel of originals stays cheap.
_PROBE_LIMIT = 64 * 1024

_CACHE: dict[str, tuple[int, int] | None] = {}
_CACHE_LOCK = threading.Lock()

_SOF_MARKERS = {
    0xC0,
    0xC1,
    0xC2,
    0xC3,
    0xC5,
    0xC6,
    0xC7,
    0xC9,
    0xCA,
    0xCB,
    0xCD,
    0xCE,
    0xCF,
}


def _jpeg_size(data: bytes) -> tuple[int, int] | None:
    index = 2
    while index + 4 <= len(data):
        if data[index] != 0xFF:
            index += 1
            continue
        marker = data[index + 1]
        # Markers without a length field.
        if marker in (0xD8, 0xD9, 0x01) or 0xD0 <= marker <= 0xD7:
            index += 2
            continue
        length = int.from_bytes(data[index + 2 : index + 4], "big")
        if length < 2:
            return None
        # SOFn carries precision, height and width right after its length.
        if marker in _SOF_MARKERS and index + 9 <= len(data):
            height = int.from_bytes(data[index + 5 : index + 7], "big")
            width = int.from_bytes(data[index + 7 : index + 9], "big")
            if width and height:
                return width, height
        index += 2 + length
    return None


def _png_size(data: bytes) -> tuple[int, int] | None:
    if len(data) < 24 or data[:8] != b"\x89PNG\r\n\x1a\n":
        return None
    if data[12:16] != b"IHDR":
        return None
    return (
        int.from_bytes(data[16:20], "big"),
        int.from_bytes(data[20:24], "big"),
    )


def _gif_size(data: bytes) -> tuple[int, int] | None:
    if len(data) < 10 or data[:4] not in (b"GIF8",):
        return None
    return (
        int.from_bytes(data[6:8], "little"),
        int.from_bytes(data[8:10], "little"),
    )


def _webp_size(data: bytes) -> tuple[int, int] | None:
    if len(data) < 20 or data[:4] != b"RIFF" or data[8:12] != b"WEBP":
        return None
    chunk = data[12:16]
    if chunk == b"VP8 ":
        if len(data) < 30:
            return None
        # Lossy frame: 3-byte tag, 6-byte start code, then 14-bit dimensions.
        if data[23:26] != b"\x9d\x01\x2a":
            return None
        width = int.from_bytes(data[26:28], "little") & 0x3FFF
        height = int.from_bytes(data[28:30], "little") & 0x3FFF
        return (width, height) if width and height else None
    if chunk == b"VP8L":
        if len(data) < 25:
            return None
        # Lossless: signature 0x2f, then width-1 and height-1 in 14 bits each.
        if data[20] != 0x2F:
            return None
        bits = int.from_bytes(data[21:25], "little")
        width = (bits & 0x3FFF) + 1
        height = ((bits >> 14) & 0x3FFF) + 1
        return width, height
    if chunk == b"VP8X":
        if len(data) < 30:
            return None
        # Extended: 4 bytes of flags, then 24-bit canvas width/height minus one.
        width = int.from_bytes(data[24:27], "little") + 1
        height = int.from_bytes(data[27:30], "little") + 1
        return width, height
    return None


def parse(data: bytes) -> tuple[int, int] | None:
    """Return ``(width, height)`` from image bytes, or ``None``."""
    for reader in (_png_size, _gif_size, _webp_size, _jpeg_size):
        try:
            size = reader(data)
        except (ValueError, IndexError):
            size = None
        if size and size[0] > 0 and size[1] > 0:
            return size
    return None


def probe(url: str, headers: dict[str, Any] | None = None) -> tuple[int, int] | None:
    """Fetch just enough of [url] to read its dimensions.

    A ranged request keeps a 20-megapixel photo from being downloaded twice;
    servers that ignore ``Range`` still stop after [_PROBE_LIMIT] bytes because
    the response is streamed and closed early. Results (including failures) are
    cached per URL for the life of the process.
    """
    if not url:
        return None
    with _CACHE_LOCK:
        if url in _CACHE:
            return _CACHE[url]

    size: tuple[int, int] | None = None
    request_headers = dict(headers or {})
    request_headers.setdefault("Range", f"bytes=0-{_PROBE_LIMIT - 1}")
    try:
        with httpx.stream(
            "GET",
            url,
            headers=request_headers,
            follow_redirects=True,
            timeout=httpx.Timeout(5.0, connect=3.0),
        ) as response:
            if response.status_code < 400:
                data = bytearray()
                for chunk in response.iter_bytes():
                    data.extend(chunk)
                    size = parse(bytes(data))
                    if size is not None or len(data) >= _PROBE_LIMIT:
                        break
    except Exception:
        logger.debug("Could not probe image size for %s", url, exc_info=True)
        size = None

    with _CACHE_LOCK:
        _CACHE[url] = size
    return size
