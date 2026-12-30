"""Inline preview page and stream route (offline, synthetic yt-dlp payload)."""

from __future__ import annotations

from urllib.parse import parse_qs, urlparse

import pytest
from fastapi.testclient import TestClient

import main
from core import config
from core.streaming import PreparedStream

URL = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"


def _prepared() -> PreparedStream:
    def chunks():
        yield b"fake-video-bytes"

    return PreparedStream(chunks=chunks(), close=lambda: None, content_length=None)


@pytest.fixture()
def client(monkeypatch: pytest.MonkeyPatch, sample_info: dict) -> TestClient:
    monkeypatch.setattr(config, "FFMPEG_OK", True)
    monkeypatch.setattr(config, "FFMPEG", "ffmpeg")
    monkeypatch.setattr(main, "get_info", lambda url: sample_info)
    monkeypatch.setattr(main, "prepare_stream", lambda plan: _prepared())
    with TestClient(main.app) as test_client:
        yield test_client


def test_preview_page_renders_inline_player(client: TestClient) -> None:
    response = client.post("/preview", data={"media_url": URL})

    assert response.status_code == 200
    body = response.text
    assert 'id="inlinePreview"' in body
    assert 'preload="none"' in body
    assert "/preview/stream?url=" in body
    assert "Play before you download" in body


def test_preview_has_copy_link_and_share_actions(client: TestClient) -> None:
    body = client.post("/preview", data={"media_url": URL}).text

    assert 'class="media-actions"' in body
    assert body.count("js-copy-link") >= 2
    assert body.count("js-share-link") >= 2
    assert "Copy link" in body
    assert ">Share</button>" in body or "Share\n" in body
    assert "Open original" in body
    assert f'data-url="{URL}"' in body

    fallback = body.split('class="player-fallback"', 1)[1].split(
        'class="player-fallback-actions"', 1
    )[1]
    assert "js-copy-link" in fallback
    assert "js-share-link" in fallback
    assert "Open original" in fallback
    assert f'data-url="{URL}"' in fallback


def test_preview_audio_tab_has_the_cover_shape_control(client: TestClient) -> None:
    body = client.post("/preview", data={"media_url": URL}).text

    for marker in (
        'id="coverShapeAuto"',
        'id="coverShapeLandscape"',
        'id="coverShapePortrait"',
        'id="coverShapeSquare"',
        'name="coverShape"',
        "Cover shape",
        "16:9",
        "9:16",
        "1:1",
    ):
        assert marker in body


def test_preview_images_tab_has_thumbnails_and_a_carousel(client: TestClient) -> None:
    body = client.post("/preview", data={"media_url": URL}).text

    assert 'id="imageCarousel"' in body
    assert "image-thumb-wrap" in body
    assert 'class="image-thumb"' in body
    # The row thumbnail and carousel must get a URL, not an empty src.
    assert "https://i.ytimg.com/" in body


def test_preview_images_tab_has_a_shape_control(client: TestClient) -> None:
    body = client.post("/preview", data={"media_url": URL}).text

    for marker in (
        'id="imageShapePicker"',
        'id="imageShapeAuto"',
        'id="imageShapeLandscape"',
        'id="imageShapePortrait"',
        'id="imageShapeSquare"',
        'name="imageShape"',
        "original photo",
        "data-image-outputs",
        "data-image-frame",
        "image-frame",
        "aspectRatio",
        "Downloads as",
        "1280 × 720 JPG · original",
    ):
        assert marker in body


def test_preview_carousel_shows_side_arrows(
    client: TestClient, sample_info: dict
) -> None:
    sample_info.update(
        {
            "_platform": "instagram",
            "_media_kind": "image",
            "formats": [],
            "thumbnails": [{"url": "https://cdn.example/photo1.jpg"}],
            "_entries": [
                {
                    "id": "photo1",
                    "formats": [],
                    "thumbnails": [{"url": "https://cdn.example/photo1.jpg"}],
                },
                {
                    "id": "photo2",
                    "formats": [],
                    "thumbnails": [{"url": "https://cdn.example/photo2.jpg"}],
                },
            ],
        }
    )

    body = client.post("/preview", data={"media_url": URL}).text

    assert "carousel-control-prev" in body
    assert "carousel-control-next" in body
    # The web preview follows the Android "Image carousel size" setting.
    assert 'id="imageSizePicker"' in body
    assert 'name="imageSize"' in body
    assert 'value="compact"' in body
    assert 'value="wide"' in body


def test_preview_tag_editor_lists_the_extra_fields(
    client: TestClient, sample_info: dict
) -> None:
    sample_info.update(
        {
            "track_number": 3,
            "track_total": 12,
            "copyright": "© 1987 Sony Music",
            "publisher": "RCA Records",
            "isrc": "GBARL9300135",
        }
    )

    body = client.post("/preview", data={"media_url": URL}).text

    for field in ("tagDisc", "tagCopyright", "tagPublisher", "tagIsrc"):
        assert f'id="{field}"' in body
    assert 'value="3/12"' in body
    assert 'value="© 1987 Sony Music"' in body
    assert "LRCLIB" in body


def test_preview_audio_cards_show_a_lyrics_chip(
    client: TestClient, sample_info: dict
) -> None:
    sample_info["description"] = (
        "Lyrics:\n"
        "[Verse 1]\n"
        "We're no strangers to love\n"
        "You know the rules and so do I\n"
        "A full commitment's what I'm thinking of\n"
    )

    body = client.post("/preview", data={"media_url": URL}).text

    assert 'data-lyrics-chip="1"' in body
    assert ">Lyrics</span>" in body
    assert "Lyrics when available" not in body


def test_preview_audio_cards_show_no_lyrics(client: TestClient) -> None:
    body = client.post("/preview", data={"media_url": URL}).text

    assert ">No lyrics</span>" in body
    assert ">Lyrics</span>" not in body
    assert "chip-lyrics" in body


def test_preview_has_a_download_confirmation_step(client: TestClient) -> None:
    body = client.post("/preview", data={"media_url": URL}).text

    for marker in (
        'id="downloadConfirm"',
        'id="confirmStart"',
        'id="confirmCancel"',
        'id="confirmLyricsRow"',
        'id="confirmCaptionsRow"',
        'id="confirmFilename"',
        "File name",
        "Confirm download",
    ):
        assert marker in body


def test_api_prepare_accepts_a_filename_override(client: TestClient) -> None:
    payload = client.get(
        "/api/prepare",
        params={
            "url": URL,
            "kind": "audio",
            "profile": "mp3_320",
            "filename": "My custom name",
        },
    ).json()

    assert payload["ok"] is True
    assert payload["plan"]["filename"] == "My custom name.mp3"
    assert "filename=My+custom+name" in payload["download_url"]


def test_api_prepare_reports_lyrics_and_captions(
    client: TestClient, sample_info: dict
) -> None:
    sample_info["description"] = (
        "Lyrics:\n"
        "[Verse 1]\n"
        "We're no strangers to love\n"
        "You know the rules and so do I\n"
        "A full commitment's what I'm thinking of\n"
    )
    sample_info["subtitles"] = {"en": [{"ext": "vtt"}]}

    payload = client.get(
        "/api/prepare",
        params={"url": URL, "kind": "audio", "profile": "flac"},
    ).json()

    plan = payload["plan"]
    assert plan["lyrics"]["available"] is True
    assert plan["lyrics"]["status"] == "description"
    assert plan["captions"]["manual_count"] == 1
    assert plan["captions"]["manual"][0]["name"] == "English"


def test_preview_stream_is_inline_and_uncached(client: TestClient) -> None:
    response = client.get("/preview/stream", params={"url": URL})

    assert response.status_code == 200
    assert response.headers["content-disposition"].startswith("inline;")
    assert response.headers["cache-control"].startswith("no-store")
    assert response.headers["accept-ranges"] == "none"
    assert response.headers["content-type"] == "video/mp4"
    assert response.content == b"fake-video-bytes"


def test_preview_stream_rejects_unsupported_url(client: TestClient) -> None:
    response = client.get("/preview/stream", params={"url": "https://example.com/video"})

    assert response.status_code == 400


def test_api_prepare_forwards_extra_tags(client: TestClient) -> None:
    response = client.get(
        "/api/prepare",
        params={
            "url": URL,
            "kind": "audio",
            "profile": "flac",
            "copyright": "© 1987 Sony Music",
            "publisher": "RCA Records",
            "isrc": "GBARL9300135",
            "disc": "1/2",
        },
    )

    assert response.status_code == 200
    payload = response.json()
    assert payload["ok"] is True

    query = parse_qs(urlparse(payload["download_url"]).query)
    assert query["copyright"] == ["© 1987 Sony Music"]
    assert query["publisher"] == ["RCA Records"]
    assert query["isrc"] == ["GBARL9300135"]
    assert query["disc"] == ["1/2"]


def test_api_prepare_accepts_an_image_option(client: TestClient) -> None:
    payload = client.get(
        "/api/prepare",
        params={"url": URL, "kind": "image", "option": "image-0"},
    ).json()

    assert payload["ok"] is True
    assert payload["plan"]["kind"] == "image"
    assert payload["plan"]["mode"] == "image"

    query = parse_qs(urlparse(payload["download_url"]).query)
    assert query["kind"] == ["image"]
    assert query["option"] == ["image-0"]


def test_download_streams_an_image(client: TestClient) -> None:
    response = client.get(
        "/download",
        params={"url": URL, "kind": "image", "option": "image-0", "embed_tags": "0"},
    )

    assert response.status_code == 200
    assert response.headers["content-disposition"].startswith("attachment;")
    assert response.headers["content-type"] == "image/jpeg"
    assert response.content == b"fake-video-bytes"


def test_preview_audio_tab_has_ai_controls(client: TestClient) -> None:
    body = client.post("/preview", data={"media_url": URL}).text

    for marker in ('id="aiLyrics"', 'id="aiTags"', 'id="aiNote"', 'id="aiStatus"'):
        assert marker in body
    # No GROQ_API_KEY in the test environment, so both opt-ins stay disabled.
    assert 'id="aiLyrics" disabled' in body
    assert 'id="aiTags" disabled' in body


def test_preview_audio_tab_shows_inline_lyrics_and_filled_tag_status(
    client: TestClient,
) -> None:
    body = client.post("/preview", data={"media_url": URL}).text

    for marker in (
        'id="lyricsFoundTag"',
        'id="filledTags"',
        'class="field-tag"',
        'class="filled-tags"',
        "Get lyrics as a phonetic",
        "Fill missing tags with AI",
        "setLyricsFoundTag",
        "setFilledTags",
        "checkLyricsAvailability",
        "lyricsCacheKey",
        "'checking...'",
        "'found'",
        "'not found'",
    ):
        assert marker in body
    # Both switches keep their original labels and ids.
    assert 'id="lyricsSidecar"' in body
    assert 'id="aiTags"' in body


def test_api_lyrics_returns_free_description_lyrics(
    client: TestClient, sample_info: dict
) -> None:
    sample_info["description"] = (
        "Lyrics:\n"
        "[Verse 1]\n"
        "We're no strangers to love\n"
        "You know the rules and so do I\n"
        "A full commitment's what I'm thinking of\n"
    )

    payload = client.get(
        "/api/lyrics", params={"url": URL, "ai": "1"}
    ).json()

    assert payload["ok"] is True
    assert payload["lyrics"]["status"] == "description"
    assert payload["lyrics"]["available"] is True
    assert "We're no strangers to love" in payload["lyrics"]["text"]


def test_api_prepare_rejects_audio_with_missing_lyrics(
    client: TestClient, sample_info: dict
) -> None:
    sample_info["description"] = ""
    response = client.get(
        "/api/prepare",
        params={
            "url": URL,
            "kind": "audio",
            "profile": "mp3_320",
            "lyrics_sidecar": "1",
        },
    )

    assert response.status_code == 422
    payload = response.json()
    assert payload["ok"] is False
    assert (
        "Untick Get lyrics to download the audio without a .lrc file."
        in payload["error"]
    )
    assert payload["lyrics"]["available"] is False


def test_api_prepare_returns_the_lrc_sidecar_url_when_lyrics_exist(
    client: TestClient, sample_info: dict
) -> None:
    sample_info["description"] = (
        "Lyrics:\n"
        "[Verse 1]\n"
        "We're no strangers to love\n"
        "You know the rules and so do I\n"
        "A full commitment's what I'm thinking of\n"
    )
    payload = client.get(
        "/api/prepare",
        params={
            "url": URL,
            "kind": "audio",
            "profile": "mp3_320",
            "lyrics_sidecar": "1",
        },
    ).json()

    assert payload["ok"] is True
    assert payload["plan"]["lyrics_sidecar"] is True
    assert payload["lrc_url"].startswith("/api/lrc?")
    query = parse_qs(urlparse(payload["download_url"]).query)
    assert query["lyrics_sidecar"] == ["1"]


def test_preview_includes_the_get_lyrics_playlist_script(
    client: TestClient,
) -> None:
    body = client.post("/preview", data={"media_url": URL}).text

    for marker in (
        "verifyLyricsForDownload",
        "runPlaylistBatch",
        "Select at least one video in the playlist first.",
        "No videos selected",
        "Untick Get lyrics",
        "Get lyrics",
    ):
        assert marker in body


def test_api_prepare_forwards_ai_flags(client: TestClient, sample_info: dict) -> None:
    sample_info["description"] = (
        "Lyrics:\n"
        "[Verse 1]\n"
        "We're no strangers to love\n"
        "You know the rules and so do I\n"
        "A full commitment's what I'm thinking of\n"
    )

    payload = client.get(
        "/api/prepare",
        params={
            "url": URL,
            "kind": "audio",
            "profile": "mp3_320",
            "ai_lyrics": "1",
            "ai_tags": "1",
        },
    ).json()

    query = parse_qs(urlparse(payload["download_url"]).query)
    assert query["ai_lyrics"] == ["1"]
    assert query["ai_tags"] == ["1"]
