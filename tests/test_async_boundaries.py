"""Async route and event-loop boundary checks for the web app."""

from __future__ import annotations

import asyncio
import inspect
import json
import re
import threading

import pytest

import main
from core import config, lyrics, subtitles
from core.download import build_plan as real_build_plan
from core.streaming import PreparedStream
from core.ytdlp import build_view as real_build_view

URL = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
LYRICS_DESCRIPTION = (
    "Lyrics:\n"
    "[Verse 1]\n"
    "We're no strangers to love\n"
    "You know the rules and so do I\n"
    "A full commitment's what I'm thinking of\n"
    "You wouldn't get this from any other guy\n"
)


@pytest.fixture()
def ffmpeg_enabled(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(config, "FFMPEG_OK", True)
    monkeypatch.setattr(config, "FFMPEG", "ffmpeg")


def _route_kwargs_prepare(**overrides: object) -> dict[str, object]:
    values: dict[str, object] = {
        "request": None,
        "url": URL,
        "kind": "audio",
        "token": None,
        "option": None,
        "height": None,
        "container": None,
        "profile": "mp3_320",
        "format_id": None,
        "format_selector": None,
        "merge_to": None,
        "extract_audio_format": None,
        "extract_audio_bitrate": 0,
        "embed_tags": True,
        "embed_cover": True,
        "cover_shape": "auto",
        "ai_lyrics": False,
        "ai_tags": False,
        "lyrics_sidecar": False,
        "subtitle": None,
        "subtitle_lang": None,
        "title": None,
        "artist": None,
        "album": None,
        "composer": None,
        "genre": None,
        "year": None,
        "track": None,
        "disc": None,
        "copyright": None,
        "publisher": None,
        "isrc": None,
        "filename": None,
    }
    values.update(overrides)
    return values


def _tag_kwargs(**overrides: object) -> dict[str, object]:
    values: dict[str, object] = {
        "request": None,
        "url": URL,
        "title": None,
        "artist": None,
        "album": None,
        "composer": None,
        "genre": None,
        "year": None,
        "track": None,
        "disc": None,
        "copyright": None,
        "publisher": None,
        "isrc": None,
    }
    values.update(overrides)
    return values


def _download_kwargs(**overrides: object) -> dict[str, object]:
    values: dict[str, object] = {
        "request": None,
        "url": URL,
        "kind": "video",
        "token": None,
        "option": "v360-progressive-mp4",
        "height": None,
        "container": None,
        "profile": None,
        "format_id": None,
        "format_selector": None,
        "merge_to": None,
        "extract_audio_format": None,
        "extract_audio_bitrate": 0,
        "embed_tags": True,
        "embed_cover": True,
        "cover_shape": "auto",
        "ai_lyrics": False,
        "ai_tags": False,
        "lyrics_sidecar": False,
        "subtitle": None,
        "subtitle_lang": None,
        "title": None,
        "artist": None,
        "album": None,
        "composer": None,
        "genre": None,
        "year": None,
        "track": None,
        "disc": None,
        "copyright": None,
        "publisher": None,
        "isrc": None,
        "filename": None,
    }
    values.update(overrides)
    return values


@pytest.mark.parametrize(
    "name",
    [
        "home",
        "preview",
        "preview_stream",
        "api_info",
        "api_prepare",
        "api_lyrics",
        "api_tags",
        "api_lrc",
        "api_subtitles",
        "download",
        "api_progress",
        "health",
    ],
)
def test_routes_are_async_coroutines(name: str) -> None:
    assert inspect.iscoroutinefunction(getattr(main, name))


def test_prepare_offloads_extraction_and_planning_off_the_event_loop(
    monkeypatch: pytest.MonkeyPatch, sample_info: dict, ffmpeg_enabled: None
) -> None:
    sample_info["description"] = LYRICS_DESCRIPTION
    seen: dict[str, int] = {}

    def wrapped_info(url: str) -> dict:
        assert url == URL
        seen["get_info"] = threading.get_ident()
        return sample_info

    def wrapped_plan(*args: object, **kwargs: object):
        seen["build_plan"] = threading.get_ident()
        return real_build_plan(*args, **kwargs)

    monkeypatch.setattr(main, "get_info", wrapped_info)
    monkeypatch.setattr(main, "build_plan", wrapped_plan)

    async def call():
        loop_thread = threading.get_ident()
        response = await main.api_prepare(
            **_route_kwargs_prepare(lyrics_sidecar=True)
        )
        return response, loop_thread

    response, loop_thread = asyncio.run(call())
    payload = json.loads(response.body)

    assert response.status_code == 200
    assert payload["ok"] is True
    assert payload["plan"]["lyrics_sidecar"] is True
    assert payload["lrc_url"].startswith("/api/lrc?")
    assert seen["get_info"] != loop_thread
    assert seen["build_plan"] != loop_thread
    assert seen["get_info"] == seen["build_plan"]


def test_info_route_offloads_extraction_and_view_building(
    monkeypatch: pytest.MonkeyPatch, sample_info: dict
) -> None:
    seen: dict[str, int] = {}

    def wrapped_info(url: str) -> dict:
        seen["get_info"] = threading.get_ident()
        return sample_info

    def wrapped_view(info: dict) -> dict:
        seen["build_view"] = threading.get_ident()
        return real_build_view(info)

    monkeypatch.setattr(main, "get_info", wrapped_info)
    monkeypatch.setattr(main, "build_view", wrapped_view)

    async def call():
        loop_thread = threading.get_ident()
        response = await main.api_info(None, url=URL)
        return response, loop_thread

    response, loop_thread = asyncio.run(call())
    payload = json.loads(response.body)

    assert response.status_code == 200
    assert payload["ok"] is True
    assert payload["data"]["platform"] == "youtube"
    assert seen["get_info"] != loop_thread
    assert seen["build_view"] != loop_thread


def test_lyrics_route_offloads_lookup_and_ai_resolution(
    monkeypatch: pytest.MonkeyPatch, sample_info: dict
) -> None:
    sample_info["description"] = LYRICS_DESCRIPTION
    seen: dict[str, int] = {}
    real_resolve = main.ai_lyrics.resolve

    def wrapped_info(url: str) -> dict:
        seen["get_info"] = threading.get_ident()
        return sample_info

    def wrapped_resolve(*args: object, **kwargs: object):
        seen["resolve"] = threading.get_ident()
        return real_resolve(*args, **kwargs)

    monkeypatch.setattr(main, "get_info", wrapped_info)
    monkeypatch.setattr(main.ai_lyrics, "resolve", wrapped_resolve)

    async def call():
        loop_thread = threading.get_ident()
        response = await main.api_lyrics(
            None,
            url=URL,
            ai=True,
            duration=None,
            title=None,
            artist=None,
            album=None,
            composer=None,
            genre=None,
            year=None,
            track=None,
            disc=None,
            copyright=None,
            publisher=None,
            isrc=None,
        )
        return response, loop_thread

    response, loop_thread = asyncio.run(call())
    payload = json.loads(response.body)

    assert response.status_code == 200
    assert payload["ok"] is True
    assert payload["lyrics"]["available"] is True
    assert "We're no strangers to love" in payload["lyrics"]["text"]
    assert seen["get_info"] != loop_thread
    assert seen["resolve"] != loop_thread


def test_tags_route_offloads_extraction_and_tag_extraction(
    monkeypatch: pytest.MonkeyPatch, sample_info: dict
) -> None:
    seen: dict[str, int] = {}
    real_enrich = main.ai_lyrics.enrich_tags

    def wrapped_info(url: str) -> dict:
        seen["get_info"] = threading.get_ident()
        return sample_info

    def wrapped_enrich(info: dict, existing: dict) -> tuple:
        seen["enrich_tags"] = threading.get_ident()
        return (
            {"title": "Kaadhal Kaditham", "composer": "A.R. Rahman"},
            {
                "title": {"value": "Kaadhal Kaditham", "inferred": False},
                "composer": {"value": "A.R. Rahman", "inferred": False},
            },
            [],
        )

    monkeypatch.setattr(main, "get_info", wrapped_info)
    monkeypatch.setattr(main.ai_lyrics, "enrich_tags", wrapped_enrich)

    async def call():
        loop_thread = threading.get_ident()
        response = await main.api_tags(**_tag_kwargs())
        return response, loop_thread

    response, loop_thread = asyncio.run(call())
    payload = json.loads(response.body)

    assert response.status_code == 200
    assert payload["ok"] is True
    assert payload["tags"]["composer"] == "A.R. Rahman"
    assert real_enrich is not wrapped_enrich
    assert seen["get_info"] != loop_thread
    assert seen["enrich_tags"] != loop_thread


def test_lrc_route_offloads_lookup_sync_and_romanization(
    monkeypatch: pytest.MonkeyPatch, sample_info: dict
) -> None:
    sample_info["description"] = LYRICS_DESCRIPTION
    seen: dict[str, int] = {}
    real_resolve_lyrics = main.resolve_lyrics
    real_romanize = main.ai_lyrics.romanize

    def wrapped_info(url: str) -> dict:
        seen["get_info"] = threading.get_ident()
        return sample_info

    def wrapped_resolve(*args: object, **kwargs: object):
        seen["resolve_lyrics"] = threading.get_ident()
        return real_resolve_lyrics(*args, **kwargs)

    def wrapped_romanize(result):
        seen["romanize"] = threading.get_ident()
        return real_romanize(result)

    monkeypatch.setattr(main, "get_info", wrapped_info)
    monkeypatch.setattr(main, "resolve_lyrics", wrapped_resolve)
    monkeypatch.setattr(main.ai_lyrics, "romanize", wrapped_romanize)

    async def call():
        loop_thread = threading.get_ident()
        response = await main.api_lrc(
            None,
            url=URL,
            ai=False,
            filename="Track.lrc",
            title=None,
            artist=None,
            album=None,
            composer=None,
            genre=None,
            year=None,
            track=None,
            disc=None,
            copyright=None,
            publisher=None,
            isrc=None,
        )
        return response, loop_thread

    response, loop_thread = asyncio.run(call())

    assert response.status_code == 200
    assert b"We're no strangers to love" in response.body
    assert "Track.lrc" in response.headers["content-disposition"]
    assert seen["get_info"] != loop_thread
    assert seen["resolve_lyrics"] != loop_thread
    assert seen["romanize"] != loop_thread


def test_subtitle_route_offloads_lookup_fetch_and_conversion(
    monkeypatch: pytest.MonkeyPatch, sample_info: dict
) -> None:
    sample_info["subtitles"] = {
        "en": [{"ext": "vtt", "url": "https://example.test/en.vtt"}]
    }
    seen: dict[str, int] = {}
    real_find = subtitles.find_track
    real_to_srt = subtitles.to_srt

    def wrapped_info(url: str) -> dict:
        seen["get_info"] = threading.get_ident()
        return sample_info

    def wrapped_find(info: dict, code: str | None = None):
        seen["find_track"] = threading.get_ident()
        return real_find(info, code)

    def wrapped_fetch(track: subtitles.Track, info: dict) -> bytes:
        seen["fetch"] = threading.get_ident()
        return b"WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHello\n"

    def wrapped_to_srt(content: bytes, ext: str) -> str:
        seen["to_srt"] = threading.get_ident()
        return real_to_srt(content, ext)

    monkeypatch.setattr(main, "get_info", wrapped_info)
    monkeypatch.setattr(main.subtitles, "find_track", wrapped_find)
    monkeypatch.setattr(main.subtitles, "fetch", wrapped_fetch)
    monkeypatch.setattr(main.subtitles, "to_srt", wrapped_to_srt)

    async def call():
        loop_thread = threading.get_ident()
        response = await main.api_subtitles(
            None,
            url=URL,
            lang="en",
            format="srt",
            filename="Captions.srt",
        )
        return response, loop_thread

    response, loop_thread = asyncio.run(call())

    assert response.status_code == 200
    assert "Hello" in response.body.decode("utf-8")
    assert "Captions.srt" in response.headers["content-disposition"]
    assert seen["get_info"] != loop_thread
    assert seen["find_track"] != loop_thread
    assert seen["fetch"] != loop_thread
    assert seen["to_srt"] != loop_thread


def test_download_route_offloads_prepare_and_chunk_iteration(
    monkeypatch: pytest.MonkeyPatch, sample_info: dict
) -> None:
    seen: dict[str, int] = {}

    def wrapped_info(url: str) -> dict:
        seen["get_info"] = threading.get_ident()
        return sample_info

    def wrapped_plan(*args: object, **kwargs: object):
        seen["build_plan"] = threading.get_ident()
        return real_build_plan(*args, **kwargs)

    def chunks():
        seen["chunks"] = threading.get_ident()
        yield b"fake-video-bytes"

    def fake_prepare(plan):
        seen["prepare_stream"] = threading.get_ident()
        return PreparedStream(chunks=chunks(), close=lambda: None, content_length=18_000_000)

    monkeypatch.setattr(main, "get_info", wrapped_info)
    monkeypatch.setattr(main, "build_plan", wrapped_plan)
    monkeypatch.setattr(main, "prepare_stream", fake_prepare)

    async def call():
        loop_thread = threading.get_ident()
        response = await main.download(**_download_kwargs())
        body = [chunk async for chunk in response.body_iterator]
        return response, body, loop_thread

    response, body, loop_thread = asyncio.run(call())

    assert response.status_code == 200
    assert response.media_type == "video/mp4"
    assert response.headers["x-download-mode"] == "relay"
    assert b"".join(body) == b"fake-video-bytes"
    for key in ("get_info", "build_plan", "prepare_stream", "chunks"):
        assert seen[key] != loop_thread


def test_preview_script_fetches_lyrics_prepare_and_progress_asynchronously() -> None:
    template = (main.BASE_DIR / "templates" / "preview.html").read_text(
        encoding="utf-8"
    )

    for marker in (
        "async function requestAiLyrics",
        "async function requestAiTags",
        "async function checkLyricsAvailability",
        "async function pollProgress",
        "async function verifyLyricsForDownload",
        "async function startDownload",
        "async function verifyPlaylistLyrics",
        "async function trackPlaylistEntry",
    ):
        assert marker in template

    for endpoint in ("/api/lyrics?", "/api/tags?", "/api/progress/", "/api/prepare?"):
        assert f"await fetch('{endpoint}" in template

    assert "XMLHttpRequest" not in template
    assert re.search(r"async\s*:\s*false", template) is None
