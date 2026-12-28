"""Multi-platform extraction, metadata normalisation and format discovery.

`yt-dlp` is the only component that talks to YouTube, Instagram or Facebook.
Everything else in the app consumes the plain dictionaries produced here, which
keeps the download pipeline easy to reason about (and easy to unit test).
"""

from __future__ import annotations

import http.cookiejar
import json
import logging
import re
import threading
import time
from dataclasses import dataclass
from typing import Any
from urllib.parse import parse_qs, parse_qsl, urlencode, urlparse, urlunparse

import httpx
import yt_dlp

from . import ai_lyrics, config, cover, imagesize, lyrics
from .playlist import PlaylistListing, is_playlist_url, parse_playlist
from .utils import clean_text, compact_number, human_duration, human_size

logger = logging.getLogger(__name__)

PLATFORM_LABELS = {
    "youtube": "YouTube",
    "instagram": "Instagram",
    "facebook": "Facebook",
}
SUPPORTED_PLATFORMS = tuple(PLATFORM_LABELS)


class ExtractionError(Exception):
    """The URL could not be turned into media metadata."""


class UnavailableError(Exception):
    """A requested quality/profile is not available for this video."""


# --------------------------------------------------------------------------- #
# URL validation
# --------------------------------------------------------------------------- #

_BARE_ID = re.compile(r"^[A-Za-z0-9_-]{11}$")
_VIDEO_ID = re.compile(r"^[A-Za-z0-9_-]{11}$")
_YOUTUBE_POST_PATH = re.compile(r"^/post/([A-Za-z0-9_-]{10,})/?$")
_YOUTUBE_HOSTS = {
    "youtube.com",
    "m.youtube.com",
    "music.youtube.com",
    "www.youtube.com",
    "youtube-nocookie.com",
    "www.youtube-nocookie.com",
    "youtu.be",
    "www.youtu.be",
}
_INSTAGRAM_HOSTS = {
    "instagram.com",
    "www.instagram.com",
    "m.instagram.com",
    "instagr.am",
    "www.instagr.am",
}
_FACEBOOK_HOSTS = {
    "facebook.com",
    "www.facebook.com",
    "m.facebook.com",
    "web.facebook.com",
    "mbasic.facebook.com",
    "fb.watch",
    "www.fb.watch",
}
_SHORT_PATH_PREFIXES = ("/embed/", "/v/", "/shorts/", "/live/")
_INSTAGRAM_PREFIXES = ("/p/", "/reel/", "/reels/", "/tv/", "/stories/")
_FACEBOOK_VIDEO_PATHS = (
    "/watch",
    "/video.php",
    "/videos/",
    "/reel/",
    "/reels/",
    "/share/",
    "/stories/",
)
_TRACKING_PARAMS = {
    "igsh",
    "igshid",
    "fbclid",
    "mibextid",
    "ref",
    "refsrc",
    "__cft__",
    "__tn__",
    "_rdr",
    "extid",
    "si",
    "feature",
    "app",
    "utm_source",
    "utm_medium",
    "utm_campaign",
}


@dataclass(frozen=True)
class Source:
    """A validated, normalised media link."""

    platform: str
    key: str
    url: str
    video_id: str | None = None
    post_id: str | None = None
    playlist: bool = False

    @property
    def label(self) -> str:
        return platform_label(self.platform)


def platform_label(platform: str | None) -> str:
    return PLATFORM_LABELS.get(str(platform or "").lower(), "this platform")


def _with_scheme(raw_url: str) -> str:
    raw = str(raw_url or "").strip()
    if raw and not re.match(r"^https?://", raw, flags=re.IGNORECASE):
        raw = "https://" + raw
    return raw


def _parse(raw_url: str | None):
    raw = _with_scheme(raw_url) if raw_url else ""
    if not raw:
        return None
    try:
        parsed = urlparse(raw)
    except ValueError:
        return None
    if parsed.scheme not in ("http", "https"):
        return None
    if not parsed.hostname:
        return None
    return parsed


def extract_video_id(raw_url: str | None) -> str | None:
    """Return the 11 character YouTube id, or None when this is not YouTube."""
    if not raw_url:
        return None

    raw = str(raw_url).strip()
    if not raw:
        return None

    # Allow users to paste just the id.
    if _BARE_ID.match(raw):
        return raw

    parsed = _parse(raw)
    if parsed is None:
        return None

    host = (parsed.hostname or "").lower()
    if host not in _YOUTUBE_HOSTS:
        return None

    candidate: str | None = None
    path = parsed.path or "/"

    if host.endswith("youtu.be"):
        candidate = path.strip("/").split("/")[0]
    elif path in ("/watch", "/watch/"):
        values = parse_qs(parsed.query).get("v") or []
        candidate = values[0] if values else None
    elif path.startswith(_SHORT_PATH_PREFIXES):
        parts = [part for part in path.split("/") if part]
        if len(parts) >= 2:
            candidate = parts[1]
    elif path.startswith("/playlist"):
        return None  # playlists are intentionally unsupported
    else:
        # e.g. /watch/VIDEOID or /attribution_link?...
        values = parse_qs(parsed.query).get("v") or []
        if values:
            candidate = values[0]
        else:
            parts = [part for part in path.split("/") if part]
            if len(parts) == 2 and parts[0] in ("shorts", "embed", "live", "v"):
                candidate = parts[1]

    if candidate and _VIDEO_ID.match(candidate):
        return candidate
    return None


def extract_post_id(raw_url: str | None) -> str | None:
    """Return the id of a YouTube community post, or None for other links."""
    if not raw_url:
        return None

    parsed = _parse(str(raw_url).strip())
    if parsed is None:
        return None
    if (parsed.hostname or "").lower() not in _YOUTUBE_HOSTS:
        return None

    match = _YOUTUBE_POST_PATH.match(parsed.path or "")
    return match.group(1) if match else None


def detect_platform(raw_url: str | None) -> str | None:
    """Return ``youtube``/``instagram``/``facebook`` for a supported link."""
    if not raw_url:
        return None
    raw = str(raw_url).strip()
    if _BARE_ID.match(raw):
        return "youtube"

    parsed = _parse(raw)
    if parsed is None:
        return None

    host = (parsed.hostname or "").lower()
    path = (parsed.path or "/").lower()

    if is_playlist_url(raw):
        if host in _YOUTUBE_HOSTS:
            return "youtube"
        if host in _INSTAGRAM_HOSTS:
            return "instagram"
        if host in _FACEBOOK_HOSTS:
            return "facebook"
        return None

    if host in _YOUTUBE_HOSTS and (extract_video_id(raw) or extract_post_id(raw)):
        return "youtube"

    if host in _INSTAGRAM_HOSTS:
        if any(path.startswith(prefix) for prefix in _INSTAGRAM_PREFIXES):
            parts = [part for part in path.split("/") if part]
            if len(parts) >= 2:
                return "instagram"
        return None

    if host in _FACEBOOK_HOSTS:
        if host.endswith("fb.watch"):
            return "facebook" if path.strip("/") else None
        if any(hint in path for hint in _FACEBOOK_VIDEO_PATHS):
            return "facebook"
        if parse_qs(parsed.query).get("v"):
            return "facebook"
        return None

    return None


def _share_url(parsed) -> str:
    """Drop tracking parameters while keeping the parameters that identify media."""
    query = [
        (key, value)
        for key, value in parse_qsl(parsed.query, keep_blank_values=True)
        if key.lower() not in _TRACKING_PARAMS
    ]
    return urlunparse(
        (parsed.scheme, parsed.netloc, parsed.path, parsed.params, urlencode(query), "")
    )


def resolve_source(raw_url: str | None) -> Source:
    """Validate a link and return a canonical form plus a cache key."""
    platform = detect_platform(raw_url)
    if platform is None:
        raise ExtractionError(
            "That link is not supported. Paste a YouTube, Instagram or Facebook video or photo-post link."
        )

    parsed = _parse(raw_url)
    assert parsed is not None
    url = _share_url(parsed)
    if is_playlist_url(raw_url):
        # A playlist link (including watch?v=…&list=…) queues the whole list,
        # matching yt-dlp's default and the Android app.
        return Source(
            platform=platform,
            key=f"{platform}:playlist:{url}",
            url=url,
            playlist=True,
        )

    if platform == "youtube":
        video_id = extract_video_id(raw_url)
        if video_id:
            return Source(
                platform="youtube",
                key=f"youtube:{video_id}",
                url=f"https://www.youtube.com/watch?v={video_id}",
                video_id=video_id,
            )

        post_id = extract_post_id(raw_url)
        if post_id:
            # Community posts are not videos, so yt-dlp cannot read them as a
            # watch URL. Keep the canonical post URL and resolve its attachment
            # during extraction.
            return Source(
                platform="youtube",
                key=f"youtube:post:{post_id}",
                url=f"https://www.youtube.com/post/{post_id}",
                post_id=post_id,
            )

        raise ExtractionError(
            "That YouTube link is not a video or community post. Paste a watch, Shorts, live or /post/ link."
        )

    return Source(platform=platform, key=f"{platform}:{url}", url=url)


def is_supported_url(raw_url: str | None) -> bool:
    return detect_platform(raw_url) is not None


def is_valid_url(raw_url: str | None) -> bool:
    """Backwards-compatible name used by the routes and tests."""
    return is_supported_url(raw_url)


def canonical_url(video_id: str) -> str:
    return f"https://www.youtube.com/watch?v={video_id}"


# --------------------------------------------------------------------------- #
# Extraction cache (single-flight per video)
# --------------------------------------------------------------------------- #


class _InfoCache:
    def __init__(self, ttl: int, max_size: int) -> None:
        self.ttl = ttl
        self.max_size = max_size
        self._data: dict[str, tuple[float, dict]] = {}
        self._inflight: dict[str, threading.Event] = {}
        self._lock = threading.Lock()

    def get(self, key: str) -> dict | None:
        with self._lock:
            entry = self._data.get(key)
            if not entry:
                return None
            stored_at, value = entry
            if time.time() - stored_at > self.ttl:
                self._data.pop(key, None)
                return None
            return value

    def put(self, key: str, value: dict) -> None:
        with self._lock:
            if len(self._data) >= self.max_size:
                oldest = min(self._data, key=lambda k: self._data[k][0])
                self._data.pop(oldest, None)
            self._data[key] = (time.time(), value)

    def begin(self, key: str) -> bool:
        """Return True when the caller is responsible for extracting.

        If another request is already extracting the same video we wait for it
        (so the source is hit once), then return True as a safe fallback.
        """
        with self._lock:
            event = self._inflight.get(key)
            if event is None:
                self._inflight[key] = threading.Event()
                return True
        event.wait(timeout=120)
        with self._lock:
            if self._inflight.get(key) is event:
                self._inflight.pop(key, None)
        return True

    def finish(self, key: str) -> None:
        with self._lock:
            event = self._inflight.pop(key, None)
        if event:
            event.set()

    def clear(self) -> None:
        with self._lock:
            self._data.clear()


_info_cache = _InfoCache(config.INFO_CACHE_TTL, config.INFO_CACHE_SIZE)


def _ydl_options() -> dict[str, Any]:
    options: dict[str, Any] = {
        "quiet": True,
        "no_warnings": True,
        "skip_download": True,
        "noplaylist": True,
        "cachedir": False,
        "no_color": True,
        "nocheckcertificate": False,
        "socket_timeout": 30,
        "extractor_retries": 3,
        "geo_bypass": True,
        "windowsfilenames": True,
        "ignoreerrors": False,
        # Instagram photo posts have no video/audio formats at all. Without
        # this flag yt-dlp would raise "There is no video in this post" before
        # returning the image thumbnails, which are the photos themselves.
        "ignore_no_formats_error": True,
    }
    if config.COOKIES_FILE:
        options["cookiefile"] = config.COOKIES_FILE
    if config.PROXY:
        options["proxy"] = config.PROXY
    return options


_COOKIE_HINT = (
    "If you own the account, export a Netscape cookies.txt and point "
    "YTDLP_COOKIES_FILE at it (see the FAQ in the README)."
)

_FRIENDLY_ERRORS = (
    ("private", "This post is private, so the platform will not let us read it."),
    ("login required", f"This platform is asking for a sign-in. {_COOKIE_HINT}"),
    ("sign in", f"This platform is asking for a sign-in. {_COOKIE_HINT}"),
    ("rate-limit", "The platform is rate-limiting this connection. Wait a minute and try again."),
    ("age", f"This media is age-restricted. {_COOKIE_HINT}"),
    ("members", "This media is for members only."),
    ("not available in your country", "This media is blocked in your region."),
    ("unavailable", "This media is unavailable, removed, or region-locked."),
    ("unsupported url", "That link is not a supported video page."),
    ("live event", "Live streams are not supported — try again after the stream ends."),
    ("ffmpeg", "ffmpeg is required for this operation but was not found on this computer."),
)


def _friendly_error(message: str, platform: str | None = None) -> str:
    lowered = message.lower()
    for needle, friendly in _FRIENDLY_ERRORS:
        if needle in lowered:
            return friendly
    return clean_text(message, 400) or f"{platform_label(platform)} did not return any media information."


def _has_image(info: dict[str, Any]) -> bool:
    """True when a post, or any carousel entry, exposes a usable image URL."""
    if info.get("thumbnail"):
        return True
    if any(thumb.get("url") for thumb in (info.get("thumbnails") or [])):
        return True
    return any(_has_image(entry) for entry in (info.get("_entries") or []))


# --------------------------------------------------------------------------- #
# YouTube community posts
# --------------------------------------------------------------------------- #

_POST_USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/124.0 Safari/537.36"
)


@dataclass(frozen=True)
class _PostImage:
    url: str
    width: int = 0
    height: int = 0


@dataclass(frozen=True)
class _YouTubePost:
    post_id: str
    author: str
    text: str
    images: tuple[_PostImage, ...]
    video_id: str | None = None


def _find_json(node: Any, key: str) -> Any:
    """Depth-first search for a key inside the page's ``ytInitialData`` tree."""
    if isinstance(node, dict):
        if key in node:
            return node[key]
        for value in node.values():
            found = _find_json(value, key)
            if found is not None:
                return found
    elif isinstance(node, list):
        for value in node:
            found = _find_json(value, key)
            if found is not None:
                return found
    return None


def _initial_data(html: str) -> dict[str, Any] | None:
    """Parse the JSON object assigned to ``ytInitialData`` in a YouTube page."""
    marker = html.find("ytInitialData")
    if marker < 0:
        return None
    start = html.find("{", marker)
    if start < 0:
        return None
    try:
        data, _ = json.JSONDecoder().raw_decode(html, start)
    except ValueError:
        return None
    return data if isinstance(data, dict) else None


def _runs_text(value: Any) -> str:
    """Join YouTube's ``{"runs": [{"text": ...}]}`` rich-text nodes."""
    if not isinstance(value, dict):
        return ""
    runs = value.get("runs")
    if not isinstance(runs, list):
        return ""
    return "".join(
        str(run.get("text") or "") for run in runs if isinstance(run, dict)
    ).strip()


def _largest_thumbnail(thumbnails: Any) -> dict[str, Any] | None:
    if not isinstance(thumbnails, list):
        return None
    valid = [
        thumb
        for thumb in thumbnails
        if isinstance(thumb, dict) and str(thumb.get("url") or "")
    ]
    if not valid:
        return None
    return max(valid, key=lambda thumb: (thumb.get("width") or 0) * (thumb.get("height") or 0))


def _original_youtube_image(url: str) -> str:
    """Ask Google's CDN for the uploaded image instead of a cropped preview."""
    raw = str(url or "").strip()
    if raw.startswith("//"):
        raw = "https:" + raw
    if not raw:
        return ""
    host = (urlparse(raw).hostname or "").lower()
    if not (host.endswith("ggpht.com") or host.endswith("googleusercontent.com")):
        return raw
    # Thumbnail URLs end in "=s1080-c-fcrop64=..."; replacing everything from
    # the size parameter with "=s0" returns the original upload.
    marker = raw.rfind("=s")
    if marker > raw.rfind("/"):
        return raw[:marker] + "=s0"
    return raw


def _post_images(attachment: Any) -> list[_PostImage]:
    if not isinstance(attachment, dict):
        return []

    candidates: list[Any] = []
    multi = attachment.get("postMultiImageRenderer")
    if isinstance(multi, dict):
        candidates.extend(multi.get("images") or [])
    single = attachment.get("backstageImageRenderer")
    if isinstance(single, dict):
        candidates.append({"backstageImageRenderer": single})
    if not candidates:
        renderer = _find_json(attachment, "backstageImageRenderer")
        if isinstance(renderer, dict):
            candidates.append({"backstageImageRenderer": renderer})

    images: list[_PostImage] = []
    seen: set[str] = set()
    for candidate in candidates:
        renderer = (
            candidate.get("backstageImageRenderer")
            if isinstance(candidate, dict)
            else None
        )
        if not isinstance(renderer, dict):
            continue
        image = renderer.get("image") or {}
        thumb = _largest_thumbnail(image.get("thumbnails") or [])
        if not thumb:
            continue
        url = _original_youtube_image(str(thumb.get("url") or ""))
        if not url or url in seen:
            continue
        seen.add(url)
        images.append(
            _PostImage(
                url=url,
                width=int(thumb.get("width") or 0),
                height=int(thumb.get("height") or 0),
            )
        )
    return images


def _post_video_id(attachment: Any) -> str | None:
    if not isinstance(attachment, dict):
        return None
    for key in ("videoRenderer", "compactVideoRenderer", "gridVideoRenderer"):
        renderer = attachment.get(key)
        if isinstance(renderer, dict):
            video_id = str(renderer.get("videoId") or "")
            if video_id:
                return video_id

    renderer = _find_json(attachment, "videoRenderer")
    if isinstance(renderer, dict):
        video_id = str(renderer.get("videoId") or "")
        if video_id:
            return video_id

    endpoint = _find_json(attachment, "watchEndpoint")
    if isinstance(endpoint, dict):
        video_id = str(endpoint.get("videoId") or "")
        if video_id:
            return video_id
    return None


def parse_youtube_post(html: str, source_url: str) -> _YouTubePost | None:
    """Read the post body and attachment from a rendered YouTube post page."""
    data = _initial_data(html)
    if data is None:
        return None
    post = _find_json(data, "backstagePostRenderer")
    if not isinstance(post, dict):
        return None

    post_id = str(post.get("postId") or extract_post_id(source_url) or "")
    if not post_id:
        return None
    attachment = post.get("backstageAttachment") or {}
    return _YouTubePost(
        post_id=post_id,
        author=_runs_text(post.get("authorText")),
        text=_runs_text(post.get("contentText")),
        images=tuple(_post_images(attachment)),
        video_id=_post_video_id(attachment),
    )


def _cookie_jar() -> httpx.Cookies | None:
    path = config.COOKIES_FILE
    if not path:
        return None
    try:
        jar = http.cookiejar.MozillaCookieJar(path)
        jar.load(ignore_discard=True, ignore_expires=True)
    except (OSError, http.cookiejar.LoadError):
        return None
    return httpx.Cookies(jar)


def _fetch_youtube_post_html(url: str) -> str:
    headers = {
        "User-Agent": _POST_USER_AGENT,
        "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language": "en-US,en;q=0.9",
    }
    try:
        with httpx.Client(
            timeout=httpx.Timeout(20.0, connect=10.0),
            follow_redirects=True,
            cookies=_cookie_jar(),
        ) as client:
            response = client.get(url, headers=headers)
            response.raise_for_status()
            return response.text
    except httpx.HTTPError as exc:
        logger.warning("YouTube post fetch failed for %s: %s", url, exc)
        raise ExtractionError(
            "Could not read this YouTube post. It may be private, deleted, or region-locked."
        ) from exc


def _post_title(text: str, author: str) -> str:
    compact = " ".join(str(text or "").split())
    if compact:
        return compact[:200]
    if author:
        return f"Post by {author}"
    return "YouTube post"


def _post_image_info(source: Source, post: _YouTubePost) -> dict[str, Any]:
    title = _post_title(post.text, post.author)
    headers = {
        "User-Agent": _POST_USER_AGENT,
        "Referer": source.url,
        "Origin": "https://www.youtube.com",
    }
    entries: list[dict[str, Any]] = []
    for index, image in enumerate(post.images, start=1):
        entries.append(
            {
                "id": f"{post.post_id}-{index}",
                "title": title,
                "uploader": post.author,
                "channel": post.author,
                "description": post.text,
                "thumbnail": image.url,
                # The page only exposes square crops; the "=s0" URL above is
                # the uncropped upload, so its preview dimensions would be
                # misleading. Report it as "Original size" instead.
                "thumbnails": [{"url": image.url}],
                "webpage_url": source.url,
                "extractor": "youtube",
                "extractor_key": "Youtube",
                "http_headers": headers,
            }
        )

    return {
        "id": post.post_id,
        "title": title,
        "uploader": post.author,
        "channel": post.author,
        "description": post.text,
        "thumbnail": entries[0]["thumbnail"],
        "thumbnails": [{"url": image.url} for image in post.images],
        "webpage_url": source.url,
        "extractor": "youtube",
        "extractor_key": "Youtube",
        "http_headers": headers,
        "_entries": entries,
        "_media_kind": "image",
    }


def _youtube_post_info(source: Source) -> dict[str, Any]:
    assert source.post_id is not None
    post = parse_youtube_post(_fetch_youtube_post_html(source.url), source.url)
    if post is None:
        raise ExtractionError(
            "This YouTube post could not be read. It may be private or deleted."
        )
    if post.video_id:
        # The post is a wrapper around an ordinary video; reuse the full video
        # extractor so formats, captions and metadata stay identical.
        return dict(get_info(canonical_url(post.video_id)))
    if not post.images:
        raise ExtractionError("This YouTube post has no photo or video to download.")
    return _post_image_info(source, post)


def get_info(raw_url: str, *, use_cache: bool = True) -> dict[str, Any]:
    """Extract raw yt-dlp information for one video on a supported platform."""
    source = resolve_source(raw_url)

    if use_cache:
        cached = _info_cache.get(source.key)
        if cached is not None:
            return cached

    if use_cache and not _info_cache.begin(source.key):
        cached = _info_cache.get(source.key)
        if cached is not None:
            return cached

    try:
        if source.post_id:
            info = _youtube_post_info(source)
        else:
            with yt_dlp.YoutubeDL(_ydl_options()) as ydl:
                info = ydl.extract_info(source.url, download=False)
    except ExtractionError:
        raise
    except yt_dlp.utils.DownloadError as exc:
        logger.warning("yt-dlp failed for %s: %s", source.url, exc)
        raise ExtractionError(_friendly_error(str(exc), source.platform)) from exc
    except Exception as exc:  # noqa: BLE001 - surface a readable message
        logger.exception("Unexpected extraction failure for %s", source.url)
        raise ExtractionError(
            f"Could not reach {source.label}. Please try again."
        ) from exc
    finally:
        if use_cache:
            _info_cache.finish(source.key)

    if not info:
        raise ExtractionError(f"{source.label} did not return any information for this link.")

    if source.post_id:
        # Post metadata is already shaped like a media entry (or is the
        # attached video's info). Keep the post URL as the user-facing source
        # while leaving the watch URL intact for video attachments.
        info = dict(info)
        info["_platform"] = "youtube"
        info["_source_url"] = source.url
        info.setdefault("webpage_url", source.url)
        info.setdefault("_media_kind", "image")
        info.setdefault("_video_id", source.post_id)
        if use_cache:
            _info_cache.put(source.key, info)
        return info

    if info.get("_type") == "playlist":
        entries = [entry for entry in (info.get("entries") or []) if entry]
        if not entries:
            raise ExtractionError("This link does not contain a playable video.")
        # Instagram carousels can mix photos and videos. Keep every entry so
        # the image catalogue can list each photo, while the first video (or
        # the first entry) supplies the primary metadata and formats.
        primary = next((entry for entry in entries if entry.get("formats")), entries[0])
        info = {**info, **primary, "_entries": entries}

    if info.get("live_status") in ("is_live", "is_upcoming"):
        raise ExtractionError("Live streams are not supported. Try again once the stream is published.")

    if not info.get("formats"):
        if source.platform != "instagram" or not _has_image(info):
            raise ExtractionError("No downloadable formats were found for this link.")
        info["_media_kind"] = "image"
    else:
        info["_media_kind"] = "video"

    info["_video_id"] = source.video_id or str(info.get("id") or "")
    info["_platform"] = source.platform
    info["_source_url"] = source.url
    if use_cache:
        _info_cache.put(source.key, info)
    return info


def _playlist_ydl_options() -> dict[str, Any]:
    """yt-dlp options equivalent to ``--flat-playlist --dump-json``."""
    options = _ydl_options()
    # A watch?v=…&list=… link is intentionally treated as the full playlist.
    options["noplaylist"] = False
    options["extract_flat"] = True
    options["ignoreerrors"] = True
    return options


def list_playlist(raw_url: str, *, limit: int = 100) -> PlaylistListing | None:
    """List a playlist's entries without resolving every video's formats.

    The flat extraction output is fed through :func:`parse_playlist`, the same
    parser the Android app uses on ``--flat-playlist --dump-json`` output.
    """
    source = resolve_source(raw_url)
    if not source.playlist:
        return None

    try:
        with yt_dlp.YoutubeDL(_playlist_ydl_options()) as ydl:
            info = ydl.extract_info(source.url, download=False)
    except ExtractionError:
        raise
    except yt_dlp.utils.DownloadError as exc:
        logger.warning("yt-dlp playlist listing failed for %s: %s", source.url, exc)
        raise ExtractionError(_friendly_error(str(exc), source.platform)) from exc
    except Exception as exc:  # noqa: BLE001 - surface a readable message
        logger.exception("Unexpected playlist listing failure for %s", source.url)
        raise ExtractionError(
            f"Could not reach {source.label}. Please try again."
        ) from exc

    if not info:
        return None
    if isinstance(info, str):
        payload = info
    else:
        try:
            payload = json.dumps(info, default=str)
        except (TypeError, ValueError):
            payload = json.dumps(info, default=str)
    return parse_playlist(payload, source.url, limit=limit)


# --------------------------------------------------------------------------- #
# Metadata normalisation
# --------------------------------------------------------------------------- #

_BRACKET_GROUP = re.compile(r"[\(\[\{]([^\)\]\}]{0,80})[\)\]\}]")
_NOISE_WORDS = re.compile(
    r"official|lyrics?\b|\baudio\b|\bvideo\b|visuali[sz]er|\bm/v\b|\bmv\b|"
    r"remaster|\bhd\b|\bhq\b|\b4k\b|\b8k\b|explicit|clean|color.?coded|"
    r"behind the scenes|performance",
    re.IGNORECASE,
)
_COMPOSER_LINE = re.compile(
    r"^\s*(?:composer(?:s)?|songwriter(?:s)?|written\s+by|music\s+(?:and\s+lyrics\s+)?by|"
    r"lyrics?\s+by|produced\s+by)\s*[:\-–]\s*(.+)$",
    re.IGNORECASE | re.MULTILINE,
)


def _join_meta(value: Any, limit: int = 160) -> str:
    """Join yt-dlp's list-valued metadata (``artists``, ``composers``...)."""
    if isinstance(value, (list, tuple)):
        parts = [clean_text(str(item), 120) for item in value if item]
        return clean_text(", ".join(part for part in parts if part), limit)
    return clean_text(str(value or ""), limit)


def _strip_title_noise(title: str) -> str:
    """Remove (Official Video), [4K Remaster], etc. without touching real words."""

    def replace(match: re.Match[str]) -> str:
        return "" if _NOISE_WORDS.search(match.group(1)) else match.group(0)

    previous = None
    current = title
    while previous != current:
        previous = current
        current = _BRACKET_GROUP.sub(replace, current)
    current = re.sub(r"\s{2,}", " ", current)
    current = re.sub(r"\s*[-–—]\s*$", "", current)
    return current.strip(" .-–—")


def _derive_artist_and_song(info: dict[str, Any]) -> tuple[str, str]:
    uploader = clean_text(info.get("uploader") or info.get("channel") or "", 120)
    artist = _join_meta(info.get("artist") or info.get("artists") or info.get("creator"), 120)
    topic_channel = uploader.lower().endswith("- topic")
    if topic_channel:
        uploader = uploader[: -len("- topic")].strip()

    raw_title = clean_text(info.get("title") or "Unknown Title", 240)
    song = clean_text(info.get("track") or "", 240)
    guessed_artist = ""

    base = _strip_title_noise(raw_title) or raw_title
    if not song:
        if " - " in base and (topic_channel or not artist):
            left, right = base.split(" - ", 1)
            guessed_artist = left.strip()
            song = right.strip()
        else:
            song = base

    if artist and song.lower().startswith(artist.lower() + " - "):
        song = song[len(artist) + 3 :].strip()

    if not artist:
        artist = guessed_artist or (uploader if topic_channel else "")

    if not artist:
        artist = uploader

    return (artist or "Unknown Artist"), (song or base or raw_title)


def _derive_composer(info: dict[str, Any], artist: str) -> tuple[str, str]:
    """Return (composer, source). Most sources rarely expose composer, so fall back
    to a composer/songwriter credit found in the description."""
    direct = _join_meta(info.get("composer") or info.get("composers"))
    if direct:
        return direct, "youtube"

    description = info.get("description") or ""
    for match in _COMPOSER_LINE.finditer(description[:6000]):
        candidate = clean_text(match.group(1), 160)
        candidate = re.split(r"[|•·;]", candidate)[0].strip(" .,-–—")
        if 2 <= len(candidate) <= 120 and candidate.lower() != artist.lower():
            return candidate, "description"

    return "", "none"


def normalize_metadata(info: dict[str, Any]) -> dict[str, Any]:
    """Turn a raw yt-dlp dict into the values used by templates and tags."""
    platform = str(info.get("_platform") or "youtube").lower()
    media_kind = str(info.get("_media_kind") or ("video" if info.get("formats") else "image"))
    is_image_post = media_kind == "image"
    artist, song_title = _derive_artist_and_song(info)
    title = clean_text(info.get("title") or "Unknown Title", 240)
    if is_image_post and platform == "instagram" and title.lower().startswith("video by "):
        # yt-dlp labels every Instagram post "Video by …", including photos.
        prefix = "Post by " if len(info.get("_entries") or []) > 1 else "Photo by "
        title = prefix + title[9:]
    if platform != "youtube":
        creator = clean_text(
            info.get("uploader")
            or info.get("channel")
            or info.get("creator")
            or "Unknown creator",
            120,
        )
        artist = creator
        song_title = title if is_image_post else clean_text(info.get("title") or "Untitled", 240)

    composer, composer_source = _derive_composer(info, artist)

    categories = [str(c) for c in (info.get("categories") or []) if c]
    genre = _join_meta(info.get("genres") or info.get("genre"), 80)
    if not genre:
        # "Music" or "Film & Animation" are still useful tag values.
        genre = categories[0] if categories else ""

    year = ""
    release_year = info.get("release_year")
    release_date = str(info.get("release_date") or "")
    if release_year:
        year = str(release_year)
    elif len(release_date) >= 4 and release_date[:4].isdigit():
        year = release_date[:4]
    elif info.get("upload_date") and str(info["upload_date"])[:4].isdigit():
        year = str(info["upload_date"])[:4]

    duration = int(info.get("duration") or 0)
    video_id = info.get("_video_id") or info.get("id") or ""

    thumbnails = [t for t in (info.get("thumbnails") or []) if t.get("url")]
    best_thumb = max(
        thumbnails,
        key=lambda t: (t.get("width") or 0) * (t.get("height") or 0),
        default=None,
    )
    thumbnail = (best_thumb or {}).get("url") or info.get("thumbnail") or ""
    # Browsers render webp fine, but prefer jpg for metadata/social previews.
    jpg_thumb = next(
        (t["url"] for t in reversed(thumbnails) if t["url"].lower().split("?")[0].endswith((".jpg", ".jpeg"))),
        "",
    )

    webpage_url = (
        info.get("webpage_url")
        or info.get("_source_url")
        or (canonical_url(video_id) if platform == "youtube" else "")
    )
    source_url = info.get("_source_url") or webpage_url
    description = clean_text(info.get("description") or "", 2000)

    is_music = bool(
        info.get("artist")
        or info.get("artists")
        or info.get("track")
        or info.get("album")
        or info.get("album_artists")
        or "music" in [c.lower() for c in categories]
    )
    channel_label = {
        "youtube": "Channel",
        "instagram": "Creator",
        "facebook": "Page",
    }.get(platform, "Creator")

    return {
        "video_id": video_id,
        "platform": platform,
        "platform_label": platform_label(platform),
        "is_youtube": platform == "youtube",
        "channel_label": channel_label,
        "url": webpage_url,
        "input_url": source_url,
        "title": title,
        "song_title": song_title,
        "artist": artist,
        "media_kind": media_kind,
        "is_image_post": is_image_post,
        "album": clean_text(info.get("album") or "", 160),
        "album_artist": _join_meta(
            info.get("album_artist") or info.get("album_artists") or artist, 160
        ),
        "composer": composer,
        "composer_source": composer_source,
        "genre": genre,
        "year": year,
        "release_date": _format_release_date(info.get("release_date")),
        "copyright": _join_meta(info.get("copyright"), 200),
        "isrc": _join_meta(info.get("isrc"), 20),
        "publisher": _join_meta(info.get("publisher"), 160),
        "track_number": str(info.get("track_number") or ""),
        "track_total": str(info.get("track_total") or ""),
        "disc_number": str(info.get("disc_number") or ""),
        "disc_total": str(info.get("disc_total") or ""),
        "duration": duration,
        "duration_formatted": human_duration(duration),
        "channel": clean_text(
            info.get("channel") or info.get("uploader") or "Unknown creator", 120
        ),
        "channel_url": info.get("channel_url") or info.get("uploader_url") or "",
        "view_count": int(info.get("view_count") or 0),
        "view_count_formatted": compact_number(info.get("view_count")),
        "like_count": int(info.get("like_count") or 0),
        "like_count_formatted": compact_number(info.get("like_count")),
        "upload_date": str(info.get("upload_date") or ""),
        "upload_date_formatted": _format_upload_date(str(info.get("upload_date") or "")),
        "thumbnail": thumbnail,
        "thumbnail_jpg": jpg_thumb,
        "description": description,
        "categories": categories,
        "is_music": is_music,
        "webpage_url": webpage_url,
    }


def _format_upload_date(raw: str) -> str:
    if len(raw) == 8 and raw.isdigit():
        return f"{raw[0:4]}-{raw[4:6]}-{raw[6:8]}"
    return raw


def _format_release_date(raw: Any) -> str:
    """yt-dlp reports ``release_date`` as YYYYMMDD; tags want YYYY-MM-DD."""
    text = str(raw or "").strip()
    if len(text) == 8 and text.isdigit():
        return f"{text[0:4]}-{text[4:6]}-{text[6:8]}"
    if re.fullmatch(r"\d{4}-\d{2}-\d{2}", text):
        return text
    return ""


def _tag_index(number: str, total: str) -> str:
    """ID3/MP4 style ``3/12`` when a total is known, else just ``3``."""
    number = str(number or "").strip()
    total = str(total or "").strip()
    if not number:
        return ""
    if total and "/" not in number:
        return f"{number}/{total}"
    return number


# --------------------------------------------------------------------------- #
# Subtitle / caption availability
# --------------------------------------------------------------------------- #

# Caption keys that are not spoken subtitles and would only confuse the UI.
_SKIP_CAPTIONS = {
    "live_chat",
    "live_chat_replay",
    "rechat",
    "danmaku",
    "comments",
    "storyboard",
}

_CAPTION_NAMES = {
    "af": "Afrikaans",
    "ar": "Arabic",
    "bg": "Bulgarian",
    "bn": "Bengali",
    "cs": "Czech",
    "da": "Danish",
    "de": "German",
    "el": "Greek",
    "en": "English",
    "es": "Spanish",
    "et": "Estonian",
    "fa": "Persian",
    "fi": "Finnish",
    "fil": "Filipino",
    "fr": "French",
    "gu": "Gujarati",
    "he": "Hebrew",
    "hi": "Hindi",
    "hr": "Croatian",
    "hu": "Hungarian",
    "id": "Indonesian",
    "it": "Italian",
    "ja": "Japanese",
    "kn": "Kannada",
    "ko": "Korean",
    "lt": "Lithuanian",
    "lv": "Latvian",
    "ml": "Malayalam",
    "mr": "Marathi",
    "ms": "Malay",
    "nl": "Dutch",
    "no": "Norwegian",
    "pa": "Punjabi",
    "pl": "Polish",
    "pt": "Portuguese",
    "ro": "Romanian",
    "ru": "Russian",
    "sk": "Slovak",
    "sl": "Slovenian",
    "sr": "Serbian",
    "sv": "Swedish",
    "sw": "Swahili",
    "ta": "Tamil",
    "te": "Telugu",
    "th": "Thai",
    "tr": "Turkish",
    "uk": "Ukrainian",
    "ur": "Urdu",
    "vi": "Vietnamese",
    "zh": "Chinese",
}


def _caption_name(code: str) -> str:
    return _CAPTION_NAMES.get(code, code.upper())


def _caption_codes(block: Any) -> list[str]:
    """Base language codes from a yt-dlp ``subtitles``/``automatic_captions`` map.

    Keys look like ``en``, ``en-orig``, ``a.en`` or ``zh-Hans``. They are
    reduced to a base code so the UI does not list the same language four
    times, and machine-readable tracks (live chat, storyboards) are dropped.
    """
    if not isinstance(block, dict):
        return []
    codes: list[str] = []
    for raw in block:
        code = str(raw or "").strip().lower()
        if not code:
            continue
        base = code.split(".")[-1].split("-")[0]
        if base in _SKIP_CAPTIONS:
            continue
        # Facebook appends the source to its codes (``hi_FB``); the base
        # language is still Hindi.
        base = base.split("_")[0]
        if not base or base in _SKIP_CAPTIONS or base in codes:
            continue
        codes.append(base)
    # Put English first, then alphabetical, so a long auto-caption list has a
    # useful summary instead of a random sample.
    return sorted(codes, key=lambda code: (code != "en", _caption_name(code)))


def _caption_items(codes: list[str], limit: int = 8) -> list[dict[str, str]]:
    return [{"code": code, "name": _caption_name(code)} for code in codes[:limit]]


def _caption_phrase(codes: list[str], limit: int = 4) -> str:
    names = [_caption_name(code) for code in codes[:limit]]
    extra = len(codes) - len(names)
    phrase = ", ".join(names)
    if extra > 0:
        phrase += f" (+{extra} more)"
    return phrase


def caption_summary(info: dict[str, Any]) -> dict[str, Any]:
    """Summarise manual subtitles and auto-generated captions for confirmation."""
    manual = _caption_codes(info.get("subtitles"))
    automatic = [
        code for code in _caption_codes(info.get("automatic_captions")) if code not in manual
    ]

    if manual:
        label = f"Manual subtitles: {_caption_phrase(manual)}."
        if automatic:
            label += f" Auto-generated captions: {_caption_phrase(automatic)}."
    elif automatic:
        label = f"Auto-generated captions: {_caption_phrase(automatic)}."
    else:
        label = "No subtitles or captions found."

    return {
        "manual": _caption_items(manual),
        "automatic": _caption_items(automatic),
        "manual_count": len(manual),
        "automatic_count": len(automatic),
        "has_any": bool(manual or automatic),
        "label": label,
    }


# --------------------------------------------------------------------------- #
# Format catalog
# --------------------------------------------------------------------------- #

_HDR_MARKERS = ("hdr", "hlg", "pq")


def _usable_format(fmt: dict[str, Any]) -> bool:
    if not fmt.get("url"):
        return False
    if fmt.get("has_drm"):
        return False
    if (fmt.get("protocol") or "").startswith("mhtml"):
        return False
    note = (fmt.get("format_note") or "").lower()
    if "storyboard" in note or "drm" in note:
        return False
    return True


def _unknown_progressive(fmt: dict[str, Any]) -> bool:
    """Recognise Facebook's muxed ``hd``/``sd`` MP4s without codec metadata.

    Some Facebook reels are exposed as direct MP4 files whose ``vcodec``,
    ``acodec`` and dimensions are all missing. They are still playable files
    with audio, so hiding them would leave the link with no download rows.
    """
    return (
        fmt.get("vcodec") in (None, "none")
        and fmt.get("acodec") in (None, "none")
        and str(fmt.get("format_id") or "").strip().lower() in ("hd", "sd")
        and str(fmt.get("ext") or "").strip().lower() in ("mp4", "m4v", "mov")
    )


def is_muxed_video(fmt: dict[str, Any]) -> bool:
    """True when ``fmt`` is a video file that already carries its own audio."""
    return fmt.get("vcodec") not in (None, "none") or _unknown_progressive(fmt)


def _is_video(fmt: dict[str, Any]) -> bool:
    if not _usable_format(fmt):
        return False
    if _unknown_progressive(fmt):
        return True
    return fmt.get("vcodec") not in (None, "none") and bool(fmt.get("height"))


def _display_height(fmt: dict[str, Any]) -> int:
    """Portrait reels are 1080×1920 — people call that 1080p, not 1920p."""
    height = int(fmt.get("height") or 0)
    width = int(fmt.get("width") or 0)
    if height and width:
        return min(height, width)
    if height:
        return height
    if _unknown_progressive(fmt):
        return 720 if str(fmt.get("format_id") or "").lower() == "hd" else 360
    return 0


def _is_vertical(fmt: dict[str, Any]) -> bool:
    width = int(fmt.get("width") or 0)
    height = int(fmt.get("height") or 0)
    return bool(width and height and height > width)


def _is_direct(fmt: dict[str, Any]) -> bool:
    return str(fmt.get("protocol") or "").startswith(("http", "https"))


def _is_audio(fmt: dict[str, Any]) -> bool:
    return (
        _usable_format(fmt)
        and fmt.get("vcodec") in (None, "none")
        and fmt.get("acodec") not in (None, "none")
        and (fmt.get("abr") or fmt.get("tbr"))
    )


def _codec_family(fmt: dict[str, Any]) -> str:
    codec = (fmt.get("vcodec") or "").lower()
    if codec.startswith(("avc", "h264")):
        return "h264"
    if codec.startswith(("av01", "av1")):
        return "av1"
    if codec.startswith(("vp9", "vp09", "vp8")):
        return "vp9"
    if codec.startswith(("hev", "hvc", "h265")):
        return "h265"
    return "other"


def _candidate_rank(fmt: dict[str, Any], family: str) -> tuple:
    """Lower is better: direct HTTP first, then a sensible container, then bitrate."""
    direct = 0 if str(fmt.get("protocol") or "").startswith(("http", "https")) else 1
    ext = str(fmt.get("ext") or "")
    if family == "vp9":
        container = 0 if ext == "webm" else 1
    else:
        container = 0 if ext in ("mp4", "m4a") else 1
    return (direct, container, -(fmt.get("tbr") or 0))


_FAMILY_INFO = {
    "h264": ("H.264", "mp4", 0),
    "h265": ("H.265", "mp4", 1),
    "av1": ("AV1", "mp4", 2),
    "vp9": ("VP9", "webm", 3),
}


def _is_hdr(fmt: dict[str, Any]) -> bool:
    text = " ".join(
        str(fmt.get(key) or "") for key in ("format_note", "dynamic_range", "format")
    ).lower()
    return any(marker in text for marker in _HDR_MARKERS)


def _estimate_size(fmt: dict[str, Any], duration: int) -> int | None:
    size = fmt.get("filesize") or fmt.get("filesize_approx")
    if size:
        return int(size)
    tbr = fmt.get("tbr") or fmt.get("vbr") or fmt.get("abr")
    if tbr and duration:
        return int(float(tbr) * 1000 / 8 * duration)
    return None


def _best_audio(info: dict[str, Any], prefer_ext: str | None = None) -> dict[str, Any] | None:
    candidates = [fmt for fmt in (info.get("formats") or []) if _is_audio(fmt)]
    if not candidates:
        return None
    if prefer_ext:
        preferred = [fmt for fmt in candidates if fmt.get("ext") == prefer_ext]
        if preferred:
            candidates = preferred
    return max(candidates, key=lambda f: (f.get("abr") or f.get("tbr") or 0))


def _best_progressive_video(info: dict[str, Any]) -> dict[str, Any] | None:
    """Best single-file video that already contains audio (Instagram/Facebook)."""
    candidates = [
        fmt
        for fmt in (info.get("formats") or [])
        if _is_video(fmt)
        and (
            fmt.get("acodec") not in (None, "none")
            or _unknown_progressive(fmt)
        )
    ]
    if not candidates:
        return None
    return max(
        candidates,
        key=lambda f: (_display_height(f), f.get("tbr") or f.get("vbr") or 0),
    )


def _audio_for_container(info: dict[str, Any], container: str) -> dict[str, Any] | None:
    preferred = "m4a" if container == "mp4" else "webm"
    audio = _best_audio(info, preferred)
    if audio is None:
        audio = _best_audio(info)
    return audio


_STANDARD_HEIGHTS = (144, 240, 360, 480, 720, 1080, 1440, 2160, 4320)


def _label_height(height: int) -> int:
    """Snap an unusual source height to the quality tier viewers expect.

    Some uploads are encoded at, for example, 3600x2026. YouTube then serves a
    "4K" rendition that really is 2026 pixels high, and a 1012-pixel 1080p
    rendition. The raw height still identifies the stream, but labels should
    read 2160p/1080p instead of inventing 2026p. Distances larger than 8% are
    left alone so cinematic crops keep their real short side.
    """
    if height <= 0:
        return height
    nearest = min(_STANDARD_HEIGHTS, key=lambda tier: abs(tier - height))
    tolerance = max(8, height * 8 // 100)
    return nearest if abs(nearest - height) <= tolerance else height


def _quality_name(height: int) -> str:
    label = _label_height(height)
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


def _size_label(size: int | None) -> str:
    return f"~{human_size(size)}" if size else "size varies"


def build_video_options(info: dict[str, Any]) -> list[dict[str, Any]]:
    """Return the video qualities that can actually be delivered."""
    duration = int(info.get("duration") or 0)
    usable = [
        fmt
        for fmt in (info.get("formats") or [])
        if _is_video(fmt) and 0 < _display_height(fmt) <= config.MAX_VIDEO_HEIGHT
    ]
    if not usable:
        return []

    by_height: dict[int, list[dict[str, Any]]] = {}
    for fmt in usable:
        by_height.setdefault(_display_height(fmt), []).append(fmt)

    options: list[dict[str, Any]] = []

    for height in sorted(by_height, reverse=True):
        group = by_height[height]
        vertical = any(_is_vertical(fmt) for fmt in group)
        candidates: dict[str, dict[str, Any]] = {}

        if config.FFMPEG_OK:
            for fmt in group:
                if fmt.get("acodec") not in (None, "none") or _unknown_progressive(fmt):
                    continue
                family = _codec_family(fmt)
                if family == "other":
                    continue
                current = candidates.get(family)
                if current is None or _candidate_rank(fmt, family) < _candidate_rank(current, family):
                    candidates[family] = fmt

        made_for_height = 0
        for family in ("h264", "h265", "av1", "vp9"):
            fmt = candidates.get(family)
            if not fmt or made_for_height >= 3:
                continue
            label, container, _ = _FAMILY_INFO[family]
            if family == "vp9" and fmt.get("ext") != "webm":
                container = "mp4"
            audio = _audio_for_container(info, container)
            if audio is None:
                continue
            fps = round(float(fmt.get("fps") or 0))
            video_size = _estimate_size(fmt, duration) or 0
            audio_size = _estimate_size(audio, duration) or 0
            estimated = int((video_size + audio_size) * 1.02) if video_size else None
            hdr = _is_hdr(fmt)
            badges = [_quality_name(height), label, container.upper()]
            if vertical:
                badges.append("Portrait")
            if fps >= 50:
                badges.append(f"{fps} fps")
            if hdr:
                badges.append("HDR")
            options.append(
                {
                    "id": f"v{height}-{family}-{container}",
                    "kind": "video",
                    "height": height,
                    "quality": f"{_label_height(height)}p",
                    "tier": _quality_name(height),
                    "fps": fps,
                    "container": container,
                    "codec": label,
                    "codec_family": family,
                    "format_id": str(fmt.get("format_id") or ""),
                    "audio_format_id": str(audio.get("format_id") or ""),
                    "needs_merge": True,
                    "has_audio": False,
                    "direct": True,
                    "vertical": vertical,
                    "hdr": hdr,
                    "badges": badges,
                    "estimated_size": estimated,
                    "size_label": _size_label(estimated),
                    "recommended": False,
                    "note": f"{label} video + {str(audio.get('acodec') or 'audio').split('.')[0].upper()} audio",
                }
            )
            made_for_height += 1

        # Progressive (video+audio in one file) is the usual shape of an
        # Instagram or Facebook link. It is also the fallback when ffmpeg is
        # missing, because no muxing is needed.
        if made_for_height == 0:
            progressive = [
                fmt
                for fmt in group
                if (
                    fmt.get("acodec") not in (None, "none")
                    or _unknown_progressive(fmt)
                )
                and (config.FFMPEG_OK or _is_direct(fmt))
            ]
            if progressive:
                fmt = max(progressive, key=lambda f: (f.get("tbr") or 0))
                fps = round(float(fmt.get("fps") or 0))
                size = _estimate_size(fmt, duration)
                ext = str(fmt.get("ext") or "mp4")
                container = "mp4" if ext in ("mp4", "m4a") else ext
                family = _codec_family(fmt)
                label = _FAMILY_INFO.get(family, ("Video", container, 0))[0]
                badges = [_quality_name(height), label, container.upper(), "Ready to play"]
                if vertical:
                    badges.append("Portrait")
                if fps >= 50:
                    badges.append(f"{fps} fps")
                options.append(
                    {
                        "id": f"v{height}-progressive-{container}",
                        "kind": "video",
                        "height": height,
                        "quality": f"{_label_height(height)}p",
                        "tier": _quality_name(height),
                        "fps": fps,
                        "container": container,
                        "codec": label,
                        "codec_family": family,
                        "format_id": str(fmt.get("format_id") or ""),
                        "audio_format_id": "",
                        "needs_merge": False,
                        "has_audio": True,
                        "direct": _is_direct(fmt),
                        "vertical": vertical,
                        "hdr": _is_hdr(fmt),
                        "badges": badges,
                        "estimated_size": size,
                        "size_label": _size_label(size),
                        "recommended": False,
                        "note": "Single file with audio · ready to play",
                    }
                )

    # Mark one recommendation: 1080p H.264 MP4 when possible, else best ≤1080p.
    if options:
        def score(option: dict[str, Any]) -> tuple:
            height = _label_height(option["height"])
            return (
                0 if height == 1080 else 1 if height < 1080 else 2,
                0 if option["container"] == "mp4" else 1,
                0 if option.get("codec_family") == "h264" else 1,
                -height,
            )

        best = sorted(options, key=score)[0]
        best["recommended"] = True

    return options


# Containers a browser <video> element can usually play without plugins.
PREVIEW_CONTAINERS = ("mp4", "m4v", "webm", "mov")


def pick_preview_option(
    info: dict[str, Any], options: list[dict[str, Any]] | None = None
) -> dict[str, Any] | None:
    """Choose the cheapest browser-playable rendition for the inline player.

    The preview is deliberately small: a 360p progressive stream is enough to
    confirm the right video and starts almost instantly, while a 4K merge would
    burn CPU before the first byte reaches the player. Progressive streams
    (audio already inside the file) win over ffmpeg merges at the same height.
    """
    catalog = options if options is not None else build_video_options(info)
    playable = [
        option
        for option in catalog
        if str(option.get("container")) in PREVIEW_CONTAINERS
    ]
    if not playable:
        return None

    def rank(option: dict[str, Any]) -> tuple:
        return (
            int(option.get("height") or 0),
            0 if not option.get("needs_merge") else 1,
            0 if option.get("container") == "mp4" else 1,
            int(option.get("estimated_size") or 0),
        )

    ordered = sorted(playable, key=rank)
    # 360p is the sweet spot: readable on a laptop and cheap enough to start
    # almost instantly. When a link only offers smaller renditions, the largest
    # one below 360p is still better than nothing.
    return next(
        (option for option in ordered if int(option.get("height") or 0) >= 360),
        ordered[-1],
    )


# Audio profiles that require ffmpeg. Order is the order shown in the UI.
AUDIO_PROFILES: dict[str, dict[str, Any]] = {
    "mp3_320": {
        "label": "MP3",
        "detail": "320 kbps",
        "ext": "mp3",
        "bitrate": 320,
        "tags": True,
        "cover": True,
        "lossless": False,
        "badges": ["Cover art", "Artist & composer"],
        "description": "Highest quality MP3 with full ID3 tags, lyrics when available, and the video cover art.",
    },
    "mp3_192": {
        "label": "MP3",
        "detail": "192 kbps",
        "ext": "mp3",
        "bitrate": 192,
        "tags": True,
        "cover": True,
        "lossless": False,
        "badges": ["Cover art", "Artist & composer"],
        "description": "Balanced MP3 for phones and older players, with the same tags as 320 kbps.",
    },
    "m4a_256": {
        "label": "M4A",
        "detail": "AAC 256 kbps",
        "ext": "m4a",
        "bitrate": 256,
        "tags": True,
        "cover": False,
        "lossless": False,
        "badges": ["AAC audio", "Artist & composer"],
        "description": "AAC in an MP4 container — ideal for iPhone, iPad and macOS, with lyrics when available.",
    },
    "flac": {
        "label": "FLAC",
        "detail": "Lossless",
        "ext": "flac",
        "bitrate": 0,
        "tags": True,
        "cover": True,
        "lossless": True,
        "badges": ["Lossless", "Cover art"],
        "description": "Lossless FLAC with cover art, full tags and lyrics when available. Large, but pristine.",
    },
    "wav": {
        "label": "WAV",
        "detail": "PCM 16-bit",
        "ext": "wav",
        "bitrate": 1411,
        "tags": True,
        "cover": False,
        "lossless": True,
        "badges": ["Uncompressed", "Editing ready"],
        "description": (
            "Uncompressed WAV for editing. Basic title/artist/album/date/genre/track "
            "tags are included; WAV has no cover-art, composer or lyrics slot."
        ),
    },
}

_AUDIO_MIME = {
    "mp3": "audio/mpeg",
    "m4a": "audio/mp4",
    "mp4": "audio/mp4",
    "flac": "audio/flac",
    "wav": "audio/wav",
    "opus": "audio/ogg",
    "webm": "audio/webm",
    "ogg": "audio/ogg",
}


def build_audio_options(info: dict[str, Any]) -> list[dict[str, Any]]:
    """Return audio options, including the untouched original when one exists.

    Instagram and Facebook usually expose a single progressive video file with
    no standalone audio stream. In that case converted formats are still offered
    and ffmpeg extracts the audio track, but "original stream" is hidden because
    it would really be a video download.
    """
    duration = int(info.get("duration") or 0)
    options: list[dict[str, Any]] = []

    source = _best_audio(info)
    progressive = None if source else _best_progressive_video(info)

    if source:
        ext = str(source.get("ext") or "m4a")
        abr = int(round(float(source.get("abr") or source.get("tbr") or 0)))
        size = _estimate_size(source, duration)
        options.append(
            {
                "id": f"a-original-{source.get('format_id')}",
                "kind": "audio",
                "profile": "original",
                "format_id": str(source.get("format_id") or ""),
                "label": "Original stream",
                "detail": f"{ext.upper()} · {abr or '?'} kbps",
                "ext": ext,
                "bitrate": abr,
                "estimated_size": size,
                "size_label": _size_label(size),
                "tags": False,
                "cover": False,
                "lossless": False,
                "badges": ["No re-encoding", "Fastest"],
                "description": (
                    "Downloads the exact audio stream the platform serves, with zero "
                    "quality loss and no embedded tags."
                ),
                "recommended": False,
            }
        )

    if config.FFMPEG_OK and (source or progressive):
        for key, profile in AUDIO_PROFILES.items():
            bitrate = profile["bitrate"]
            if profile["lossless"]:
                if key == "wav":
                    estimated = int(duration * 44100 * 2 * 2) if duration else None
                else:
                    estimated = int(duration * 200_000) if duration else None
            else:
                estimated = int(duration * bitrate * 1000 / 8) if duration and bitrate else None
            description = profile["description"]
            if progressive:
                description = "Extracted from the video, then " + description[0].lower() + description[1:]
            options.append(
                {
                    "id": f"a-{key}",
                    "kind": "audio",
                    "profile": key,
                    "format_id": "",
                    "label": profile["label"],
                    "detail": profile["detail"],
                    "ext": profile["ext"],
                    "bitrate": bitrate,
                    "estimated_size": estimated,
                    "size_label": _size_label(estimated),
                    "tags": profile["tags"],
                    "cover": profile["cover"],
                    "lossless": profile["lossless"],
                    "badges": profile["badges"],
                    "description": description,
                    "recommended": key == "mp3_320",
                    "from_video": bool(progressive),
                }
            )

    return options


_IMAGE_EXTS = (".jpg", ".jpeg", ".png", ".webp")


def _image_extension(url: str) -> str:
    path = urlparse(url).path.lower()
    for suffix in _IMAGE_EXTS:
        if path.endswith(suffix):
            return "jpg" if suffix in (".jpg", ".jpeg") else suffix[1:]
    return "jpg"


def _image_media_type(ext: str) -> str:
    return {
        "jpg": "image/jpeg",
        "jpeg": "image/jpeg",
        "png": "image/png",
        "webp": "image/webp",
    }.get(ext, "image/jpeg")


def _best_image(info: dict[str, Any]) -> dict[str, Any] | None:
    thumbnails = [thumb for thumb in (info.get("thumbnails") or []) if thumb.get("url")]
    if not thumbnails and info.get("thumbnail"):
        thumbnails = [{"url": info["thumbnail"]}]
    if not thumbnails:
        return None
    # yt-dlp lists the full-size Instagram image last. When dimensions are
    # known the largest area wins, with JPEG preferred at the same size because
    # every tag reader understands it. Unsized Instagram candidates are ordered
    # smallest to largest, so the last one is the original upload.
    def rank(pair: tuple[int, dict[str, Any]]) -> tuple[int, ...]:
        index, thumb = pair
        area = (thumb.get("width") or 0) * (thumb.get("height") or 0)
        if not area:
            return (0, index)
        path = str(thumb.get("url") or "").lower().split("?")[0]
        jpeg = 1 if path.endswith((".jpg", ".jpeg")) else 0
        return (area, jpeg, index)

    return max(enumerate(thumbnails), key=rank)[1]


def _image_key(url: str) -> str:
    return urlparse(url).path.rsplit("/", 1)[-1].lower()


def _image_thumbnail_url(info: dict[str, Any], fallback: str) -> str:
    """Pick the smallest usable candidate for the row thumbnail.

    The full-size image is what gets downloaded, but drawing a 112px tile from
    a 20-megapixel original wastes bandwidth and memory. Sized candidates are
    ranked by area; unsized Instagram candidates are ordered smallest first, so
    the first entry is the lightest preview.
    """
    thumbnails = [thumb for thumb in (info.get("thumbnails") or []) if thumb.get("url")]
    if not thumbnails:
        return fallback
    sized = [
        (int(thumb.get("width") or 0) * int(thumb.get("height") or 0), index, thumb)
        for index, thumb in enumerate(thumbnails)
        if thumb.get("width") and thumb.get("height")
    ]
    if sized:
        smallest = min(sized, key=lambda pair: (pair[0], pair[1]))[2]
    else:
        smallest = thumbnails[0]
    return str(smallest.get("url") or fallback)


def build_image_options(info: dict[str, Any]) -> list[dict[str, Any]]:
    """Return downloadable photos, including a cover image for video posts.

    Instagram photo posts have no ``formats``; their photos are the
    ``thumbnails`` yt-dlp returns. Carousels keep every entry in ``_entries``.
    A normal video/audio link still gets one ``Cover image`` option built from
    its best thumbnail, which is what users mean by the post's cover page.
    """
    entries = info.get("_entries") or [info]
    total_entries = len(entries)
    options: list[dict[str, Any]] = []
    seen: set[str] = set()

    for entry in entries:
        image = _best_image(entry)
        if not image:
            continue
        url = str(image.get("url") or "")
        key = _image_key(url)
        if not url or key in seen:
            continue
        seen.add(key)

        headers = entry.get("http_headers") or info.get("http_headers") or {}
        width = int(image.get("width") or 0)
        height = int(image.get("height") or 0)
        # Some CDNs serve a smaller file than the metadata advertises (YouTube
        # is the usual offender), which would make the Images tab promise the
        # wrong cropped size. Read the real header once and fall back quietly.
        actual = imagesize.probe(url, headers)
        if actual:
            width, height = actual
        ext = _image_extension(url)
        cover = bool(entry.get("formats")) or (total_entries == 1 and bool(info.get("formats")))
        index = len(options)
        if cover:
            label = "Cover image"
            quality = "Cover"
        elif total_entries > 1:
            label = f"Image {index + 1}"
            quality = f"Photo {index + 1} of {total_entries}"
        else:
            label = "Photo"
            quality = "Photo"

        dimensions = f"{width}×{height}" if width and height else ""
        detail = f"{dimensions} {ext.upper()}".strip() if dimensions else f"{ext.upper()} image"
        badges = [ext.upper()]
        if dimensions:
            badges.append(dimensions)
        options.append(
            {
                "id": f"image-{index}",
                "kind": "image",
                "label": label,
                "quality": quality,
                "detail": detail,
                "ext": ext,
                "media_type": _image_media_type(ext),
                "width": width,
                "height": height,
                "index": index,
                "size_label": dimensions or "Original size",
                "badges": badges,
                # Private keys: build_view strips them before JSON/templates.
                "_url": url,
                # A small candidate for the row thumbnail and carousel, so a
                # 20-megapixel original is not decoded to draw a 112px tile.
                "_thumbnail": _image_thumbnail_url(entry, url),
                "_headers": headers,
            }
        )

    return options


def _image_outputs(option: dict[str, Any]) -> dict[str, dict[str, Any]]:
    """Source and per-shape download details for one photo.

    The Images tab needs to show what a click will actually produce: ``auto``
    keeps the upload untouched, while landscape/portrait/square centre-crop to
    a JPEG. Keeping this on the server means the browser and the real download
    agree on the reported resolution and extension.
    """
    width = int(option.get("width") or 0)
    height = int(option.get("height") or 0)
    ext = str(option.get("ext") or "jpg")
    outputs: dict[str, dict[str, Any]] = {}
    for shape in cover.COVER_SHAPES:
        if shape == "auto":
            out_width, out_height, out_ext, suffix = width, height, ext, "original"
        else:
            out_width, out_height = cover.cropped_size(width, height, shape)
            out_ext, suffix = "jpg", "cropped"
        dimensions = (
            f"{out_width} × {out_height}" if out_width and out_height else ""
        )
        label = " ".join(
            part
            for part in (dimensions, out_ext.upper(), f"· {suffix}")
            if part
        )
        outputs[shape] = {
            "width": out_width,
            "height": out_height,
            "ext": out_ext,
            "dimensions": dimensions,
            "label": label,
        }
    return outputs


def build_view(info: dict[str, Any]) -> dict[str, Any]:
    """Everything the preview page and JSON API need."""
    metadata = normalize_metadata(info)
    video_options = build_video_options(info)
    audio_options = build_audio_options(info)
    image_options = build_image_options(info)
    source = _best_audio(info)
    progressive = None if source else _best_progressive_video(info)

    max_height = max((option["height"] for option in video_options), default=0)
    has_hdr = any(option.get("hdr") for option in video_options)
    has_60fps = any(option.get("fps", 0) >= 50 for option in video_options)
    vertical = any(option.get("vertical") for option in video_options)
    preview_option = pick_preview_option(info, video_options)

    if source:
        audio_source = (
            f"{str(source.get('ext') or '').upper()} · "
            f"{int(round(float(source.get('abr') or 0)))} kbps"
        )
    elif progressive:
        audio_source = "Extracted from video"
    else:
        audio_source = "—"

    tags = {
        "title": metadata["song_title"],
        "artist": metadata["artist"],
        "album": metadata["album"],
        "composer": metadata["composer"],
        "year": metadata["year"],
        "genre": metadata["genre"],
        "track": _tag_index(metadata["track_number"], metadata["track_total"]),
        "disc": _tag_index(metadata["disc_number"], metadata["disc_total"]),
        "copyright": metadata["copyright"],
        "publisher": metadata["publisher"],
        "isrc": metadata["isrc"],
    }
    # The format cards need to know whether lyrics exist before the user
    # downloads. LRCLIB results are cached, so the later /api/prepare call is
    # free; non-music links never hit the network.
    try:
        lyrics_result = lyrics.probe_result(
            info, tags, int(metadata["duration"] or 0)
        )
    except Exception:  # noqa: BLE001 - lyrics are optional
        logger.exception("Lyrics probe failed for %s", metadata.get("url"))
        lyrics_result = lyrics.Result(source=lyrics.SOURCE_ERROR)
    lyrics_status = lyrics.describe(
        lyrics_result.source,
        text=lyrics_result.plain,
        synchronized=lyrics_result.synchronized,
    )
    captions_status = caption_summary(info)
    manual_codes = _caption_codes(info.get("subtitles"))
    automatic_codes = [
        code for code in _caption_codes(info.get("automatic_captions"))
        if code not in manual_codes
    ]
    captions_status["options"] = ([
        {"code": code, "name": _caption_name(code), "automatic": False}
        for code in manual_codes
    ] + [
        {"code": code, "name": _caption_name(code), "automatic": True}
        for code in automatic_codes
    ])[:80]
    try:
        ai_status = ai_lyrics.availability(info)
    except Exception:  # noqa: BLE001 - availability is informational
        logger.exception("AI availability check failed for %s", metadata.get("url"))
        ai_status = {"enabled": False, "lyrics_enabled": False, "tags_enabled": False}

    # Signed image URLs and request headers stay server-side; the page only
    # needs a URL to render the preview. A fresh signed URL is resolved again
    # when the user actually confirms the download.
    public_images = [
        {
            **{key: value for key, value in option.items() if not key.startswith("_")},
            # The browser needs a URL to render the row thumbnail and the
            # carousel. Signed CDN links expire, but the preview is immediate
            # and the download re-resolves the option from fresh extraction.
            "thumbnail": option.get("_thumbnail") or option.get("_url") or "",
            "preview": option.get("_url") or option.get("_thumbnail") or "",
            # What each shape will actually save: resolution, extension and a
            # ready-to-show label. The rows update as the user picks a shape.
            "outputs": _image_outputs(option),
        }
        for option in image_options
    ]
    max_quality = (
        _quality_name(max_height)
        if max_height
        else ("Photo" if metadata["is_image_post"] else "-")
    )

    metadata.update(
        {
            "video_options": video_options,
            "audio_options": audio_options,
            "image_options": public_images,
            "image_count": len(public_images),
            "has_images": bool(public_images),
            "cover_candidates": cover.cover_candidates(info),
            "max_height": max_height,
            "max_quality": max_quality,
            "has_4k": _label_height(max_height) >= 2160,
            "has_hdr": has_hdr,
            "has_60fps": has_60fps,
            "vertical": vertical,
            "has_original_audio": bool(source),
            "audio_source": audio_source,
            "preview_available": preview_option is not None,
            "preview_quality": preview_option["quality"] if preview_option else "",
            "preview_container": preview_option["container"] if preview_option else "",
            "preview_height": preview_option["height"] if preview_option else 0,
            "ffmpeg_ok": config.FFMPEG_OK,
            "tags": tags,
            "lyrics": lyrics_status,
            "captions": captions_status,
            "ai_lyrics": ai_status,
            # The Audio tab preselects this shape; the server resolves "auto"
            # again when the user actually downloads.
            "cover_shape_default": cover.resolve_shape("auto", info),
        }
    )
    return metadata


def find_video_format(info: dict[str, Any], option_id: str) -> tuple[dict[str, Any], dict[str, Any]]:
    """Resolve an option id from the preview page into (video, audio) formats."""
    options = build_video_options(info)
    option = next((item for item in options if item["id"] == option_id), None)
    if option is None:
        raise UnavailableError(
            "That video quality is no longer available. Refresh the preview and pick a quality again."
        )

    formats = {str(fmt.get("format_id")): fmt for fmt in (info.get("formats") or [])}
    video = formats.get(option["format_id"])
    if video is None:
        raise UnavailableError("The available streams changed. Refresh the preview and try again.")

    audio = None
    if option["needs_merge"]:
        audio = formats.get(option["audio_format_id"])
        if audio is None:
            audio = _audio_for_container(info, option["container"])
        if audio is None:
            raise UnavailableError("No matching audio stream was found for this quality.")
    return video, audio


def find_audio_format(
    info: dict[str, Any],
    format_id: str | None,
    prefer_abr: bool = True,
    allow_progressive: bool = False,
) -> dict[str, Any]:
    """Find an audio source by id, falling back to the best available stream.

    ``allow_progressive`` lets converted-audio downloads use a video file whose
    audio track ffmpeg can extract (common on Instagram and Facebook).
    """
    formats = [fmt for fmt in (info.get("formats") or []) if _is_audio(fmt)]
    if format_id:
        match = next((fmt for fmt in formats if str(fmt.get("format_id")) == str(format_id)), None)
        if match is not None:
            return match
    source = _best_audio(info) if prefer_abr else None
    if source is not None:
        return source
    if allow_progressive:
        progressive = _best_progressive_video(info)
        if progressive is not None:
            return progressive
    raise UnavailableError("This link does not expose a usable audio stream.")


def audio_mime(ext: str) -> str:
    return _AUDIO_MIME.get(ext.lower(), "application/octet-stream")


def clear_cache() -> None:
    _info_cache.clear()
