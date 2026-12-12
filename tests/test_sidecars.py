"""Sidecar endpoints (``/api/lrc`` and ``/api/subtitles``) with no network."""

from __future__ import annotations

import pytest
from fastapi.testclient import TestClient

import main
from core import config, lyrics, subtitles
from core.ytdlp import get_info  # noqa: F401  (re-exported for clarity)

URL = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"


@pytest.fixture()
def client(monkeypatch: pytest.MonkeyPatch, sample_info: dict) -> TestClient:
    monkeypatch.setattr(config, "FFMPEG_OK", True)
    monkeypatch.setattr(config, "FFMPEG", "ffmpeg")
    monkeypatch.setattr(main, "get_info", lambda url: sample_info)
    with TestClient(main.app) as test_client:
        yield test_client


def test_lrc_sidecar_returns_a_download(
    client: TestClient, monkeypatch: pytest.MonkeyPatch
) -> None:
    result = lyrics.Result(
        source=lyrics.SOURCE_LRCLIB,
        plain="First line\nSecond line",
        synced="[00:01.00]First line\n[00:05.00]Second line",
    )
    monkeypatch.setattr(main, "resolve_lyrics", lambda *args, **kwargs: result)

    response = client.get(
        "/api/lrc",
        params={"url": URL, "filename": "My Song.lrc"},
    )

    assert response.status_code == 200
    assert response.text == result.synced
    # A generic binary type stops browsers and download managers from adding
    # ".txt" to a filename that already ends in ".lrc".
    assert response.headers["content-type"].startswith("application/octet-stream")
    assert 'filename="My Song.lrc"' in response.headers["content-disposition"]
    assert response.headers["x-reelrelay-sidecar"] == "lyrics"
    assert response.headers["cache-control"] == "no-store, no-transform"


def test_lrc_sidecar_uses_phonetic_english_letters(
    client: TestClient, monkeypatch: pytest.MonkeyPatch
) -> None:
    result = lyrics.Result(
        source=lyrics.SOURCE_LRCLIB,
        plain="காதல் என்பது ஒரு பூ",
        synced="[00:01.00]காதல் என்பது ஒரு பூ",
        language="ta",
    )
    monkeypatch.setattr(main, "resolve_lyrics", lambda *args, **kwargs: result)
    monkeypatch.setattr(
        main.ai_lyrics,
        "romanize",
        lambda current: lyrics.Result(
            source=current.source,
            plain="kaadhal enbadhu oru poo",
            synced="[00:01.00]kaadhal enbadhu oru poo",
            language=current.language,
        ),
    )

    response = client.get(
        "/api/lrc",
        params={"url": URL, "filename": "Tamil Song.lrc"},
    )

    assert response.status_code == 200
    assert response.text == "[00:01.00]kaadhal enbadhu oru poo"
    assert response.headers["content-type"].startswith("application/octet-stream")


def test_lrc_sidecar_adds_timings_when_ai_is_requested(
    client: TestClient, monkeypatch: pytest.MonkeyPatch
) -> None:
    result = lyrics.Result(
        source=lyrics.SOURCE_DESCRIPTION,
        plain="First line\nSecond line",
    )
    monkeypatch.setattr(main, "resolve_lyrics", lambda *args, **kwargs: result)
    monkeypatch.setattr(
        main.ai_lyrics,
        "synchronize",
        lambda current, info, duration: lyrics.Result(
            source=current.source,
            plain=current.plain,
            synced="[00:01.00]First line\n[00:05.00]Second line",
        ),
    )

    response = client.get(
        "/api/lrc",
        params={"url": URL, "ai": "1", "filename": "Timed.lrc"},
    )

    assert response.status_code == 200
    assert response.text == "[00:01.00]First line\n[00:05.00]Second line"


def test_lrc_sidecar_explains_missing_lyrics(
    client: TestClient, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(
        main,
        "resolve_lyrics",
        lambda *args, **kwargs: lyrics.Result(source=lyrics.SOURCE_NONE),
    )

    response = client.get("/api/lrc", params={"url": URL})

    assert response.status_code == 404
    assert response.json()["ok"] is False
    assert "lyrics" in response.json()["error"].lower()


def test_lrc_sidecar_rejects_unsupported_urls(client: TestClient) -> None:
    response = client.get("/api/lrc", params={"url": "https://example.com/nope"})

    assert response.status_code == 400
    assert response.json()["ok"] is False


def test_lrc_sidecar_falls_back_to_the_title(
    client: TestClient, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(
        main,
        "resolve_lyrics",
        lambda *args, **kwargs: lyrics.Result(
            source=lyrics.SOURCE_DESCRIPTION, plain="Only plain lyrics"
        ),
    )

    response = client.get("/api/lrc", params={"url": URL})

    assert response.status_code == 200
    assert response.text == "Only plain lyrics"
    assert ".lrc" in response.headers["content-disposition"]


def test_subtitle_sidecar_converts_to_srt(
    client: TestClient, monkeypatch: pytest.MonkeyPatch
) -> None:
    sample_info = {
        "subtitles": {
            "en": [{"ext": "vtt", "url": "https://example.test/en.vtt"}]
        }
    }
    monkeypatch.setattr(main, "get_info", lambda url: sample_info)
    monkeypatch.setattr(
        subtitles,
        "fetch",
        lambda track, info: (
            b"WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHello\n"
        ),
    )

    response = client.get(
        "/api/subtitles",
        params={"url": URL, "lang": "en", "format": "srt", "filename": "Clip.en.srt"},
    )

    assert response.status_code == 200
    assert response.text.startswith("1\n00:00:01,000 --> 00:00:02,000\nHello")
    assert response.headers["content-type"].startswith("application/x-subrip")
    assert 'filename="Clip.en.srt"' in response.headers["content-disposition"]
    assert response.headers["x-reelrelay-sidecar"] == "subtitle"
    assert response.headers["x-reelrelay-subtitle-language"] == "en"


def test_subtitle_sidecar_can_return_vtt(
    client: TestClient, monkeypatch: pytest.MonkeyPatch
) -> None:
    sample_info = {
        "subtitles": {
            "en": [{"ext": "vtt", "url": "https://example.test/en.vtt"}]
        }
    }
    monkeypatch.setattr(main, "get_info", lambda url: sample_info)
    monkeypatch.setattr(
        subtitles,
        "fetch",
        lambda track, info: b"WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHello\n",
    )

    response = client.get(
        "/api/subtitles", params={"url": URL, "lang": "en", "format": "vtt"}
    )

    assert response.status_code == 200
    assert response.text.startswith("WEBVTT")
    assert response.headers["content-type"].startswith("text/vtt")
    assert response.text.count("WEBVTT") == 1


def test_subtitle_sidecar_reports_a_missing_language(
    client: TestClient, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(
        main, "get_info", lambda url: {"subtitles": {"en": []}}
    )

    response = client.get(
        "/api/subtitles", params={"url": URL, "lang": "ja", "format": "srt"}
    )

    assert response.status_code == 404
    assert response.json()["ok"] is False


def test_preview_page_offers_companion_files(client: TestClient, sample_info: dict) -> None:
    sample_info["subtitles"] = {
        "en": [{"ext": "vtt", "url": "https://example.test/en.vtt"}]
    }

    body = client.post("/preview", data={"media_url": URL}).text

    assert 'id="lyricsSidecar"' in body
    assert 'id="saveSubtitles"' in body
    assert 'id="subtitleLanguage"' in body
    assert 'id="subtitleFormat"' in body
    assert "Save lyrics as" in body
    assert "English" in body
