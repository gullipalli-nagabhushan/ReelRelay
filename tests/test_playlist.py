"""Playlist URL recognition, parsing and picker rules.

These mirror Android's ``PlaylistTest.kt`` so a playlist link behaves the
same on the web app.
"""

from __future__ import annotations

import json
from urllib.parse import parse_qs, urlparse

import pytest
from fastapi.testclient import TestClient

import main
from core import config
from core.download import build_plan, plan_playlist_rule
from core.playlist import (
    build_playlist_choices,
    build_playlist_summary,
    default_playlist_selection,
    is_playlist_url,
    parse_playlist,
    selected_playlist_entries,
)
from core.ytdlp import ExtractionError, build_view

PLAYLIST_URL = "https://www.youtube.com/playlist?list=PL123"


@pytest.fixture()
def ffmpeg_enabled(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(config, "FFMPEG_OK", True)
    monkeypatch.setattr(config, "FFMPEG", "ffmpeg")


YT_PAYLOAD = {
    "title": "Sample",
    "duration": 200,
    "thumbnail": "https://i.example/sample.jpg",
    "webpage_url": "https://www.youtube.com/watch?v=abc",
    "extractor": "youtube",
    "formats": [
        {
            "format_id": "137",
            "ext": "mp4",
            "vcodec": "avc1.640028",
            "acodec": "none",
            "width": 1920,
            "height": 1080,
            "tbr": 4000,
            "url": "https://m/137.mp4",
        },
        {
            "format_id": "136",
            "ext": "mp4",
            "vcodec": "avc1.4d401f",
            "acodec": "none",
            "width": 1280,
            "height": 720,
            "tbr": 2500,
            "url": "https://m/136.mp4",
        },
        {
            "format_id": "18",
            "ext": "mp4",
            "vcodec": "avc1.42001E",
            "acodec": "mp4a.40.2",
            "width": 640,
            "height": 360,
            "tbr": 700,
            "url": "https://m/18.mp4",
        },
        {
            "format_id": "140",
            "ext": "m4a",
            "vcodec": "none",
            "acodec": "mp4a.40.2",
            "abr": 128,
            "url": "https://m/140.m4a",
        },
    ],
}

FLAT_PLAYLIST = json.dumps(
    {
        "_type": "playlist",
        "title": "Road trip",
        "uploader": "Someone",
        "entries": [
            {
                "id": "a1",
                "title": "First",
                "duration": 61,
                "url": "a1",
                "webpage_url": "https://www.youtube.com/watch?v=a1",
                "thumbnail": "https://i.ytimg.com/vi/a1/hqdefault.jpg",
            },
            {
                "id": "a2",
                "title": "Second",
                "duration": 3725,
                "url": "a2",
                "webpage_url": "https://www.youtube.com/watch?v=a2",
            },
            {"id": "a3", "title": "Third", "url": "a3"},
        ],
    }
)


def sample(ffmpeg_enabled: None) -> dict:
    payload = {**YT_PAYLOAD, "_platform": "youtube", "_video_id": "abc"}
    return build_view(payload)


def test_playlist_links_are_recognised() -> None:
    assert is_playlist_url("https://www.youtube.com/playlist?list=PL123")
    assert is_playlist_url("https://www.youtube.com/watch?v=abc&list=PL123")
    assert is_playlist_url("https://youtu.be/abc?list=PL123")
    assert is_playlist_url("https://www.facebook.com/watch/playlist/123")
    assert not is_playlist_url("https://www.youtube.com/watch?v=abc")
    assert not is_playlist_url("https://youtu.be/abc")
    assert not is_playlist_url("https://www.instagram.com/reel/ABC/")
    assert not is_playlist_url("not a url")
    assert not is_playlist_url("https://www.youtube.com/watch?v=abc&list=")


def test_flat_ytdlp_output_becomes_ordered_entries() -> None:
    listing = parse_playlist(FLAT_PLAYLIST, "https://www.youtube.com/playlist?list=PL123")

    assert listing is not None
    assert listing.title == "Road trip"
    assert listing.uploader == "Someone"
    assert len(listing.entries) == 3
    first = listing.entries[0]
    assert first.title == "First"
    assert first.url == "https://www.youtube.com/watch?v=a1"
    assert first.duration_label == "1:01"
    assert first.cover_candidates[0] == "https://i.ytimg.com/vi/a1/maxresdefault.jpg"
    assert "https://i.ytimg.com/vi/a1/hqdefault.jpg" in first.cover_candidates
    assert listing.entries[1].duration_label == "1:02:05"
    assert listing.entries[-1].url == "https://www.youtube.com/watch?v=a3"
    assert listing.truncated is False


def test_playlist_listings_are_capped_but_keep_the_true_total() -> None:
    listing = parse_playlist(
        FLAT_PLAYLIST,
        "https://www.youtube.com/playlist?list=PL123",
        limit=2,
    )

    assert listing is not None
    assert len(listing.entries) == 2
    assert listing.total == 3
    assert listing.truncated is True


def test_line_delimited_flat_output_is_parsed() -> None:
    jsonl = "\n".join(
        [
            '{"_type":"url","id":"x1","title":"One","duration":61,"url":"x1",'
            '"webpage_url":"https://www.youtube.com/watch?v=x1",'
            '"playlist_title":"Mix","playlist_uploader":"Chan"}',
            '{"_type":"url","id":"x2","title":"Two","url":"x2",'
            '"webpage_url":"https://www.youtube.com/watch?v=x2",'
            '"playlist_title":"Mix","playlist_uploader":"Chan"}',
        ]
    )

    listing = parse_playlist(jsonl, "https://www.youtube.com/playlist?list=PL1")

    assert listing is not None
    assert listing.title == "Mix"
    assert listing.uploader == "Chan"
    assert [entry.url.split("v=")[-1] for entry in listing.entries] == ["x1", "x2"]
    assert listing.total == 2


def test_a_single_video_payload_is_not_a_playlist() -> None:
    single = '{"title": "Just a video", "formats": []}'
    assert parse_playlist(single, "https://www.youtube.com/watch?v=abc") is None
    assert parse_playlist("", "https://www.youtube.com/watch?v=abc") is None
    assert parse_playlist("not json", "https://www.youtube.com/watch?v=abc") is None


def test_entries_without_a_usable_link_are_skipped() -> None:
    payload = json.dumps(
        {
            "title": "Mixed",
            "entries": [
                {"id": "1", "title": "No link"},
                {
                    "id": "2",
                    "title": "Has link",
                    "webpage_url": "https://example.com/v/2",
                    "thumbnail": "https://cdn.example/2.jpg",
                },
                None,
            ],
        }
    )

    listing = parse_playlist(payload, "https://example.com/playlist?list=1")

    assert listing is not None
    assert len(listing.entries) == 1
    assert listing.entries[0].url == "https://example.com/v/2"


def test_playlist_rows_describe_one_quality_rule_per_video(ffmpeg_enabled: None) -> None:
    choices = build_playlist_choices(sample(ffmpeg_enabled))
    video = [choice for choice in choices if choice.merge_to is not None]

    assert video[0].label == "Best available · MP4"
    assert video[0].format_selector == "bv*+ba/b"
    assert [choice.height for choice in video[1:]] == [1080, 720, 360]
    assert [choice.format_selector for choice in video[1:]] == [
        "bv*[height<=1080]+ba/b[height<=1080]/b",
        "bv*[height<=720]+ba/b[height<=720]/b",
        "bv*[height<=360]+ba/b[height<=360]/b",
    ]
    assert video[1].label == "1080p · Full HD · MP4"
    assert video[1].recommended is True
    assert video[0].recommended is False


def test_playlist_audio_rows_convert_every_video(ffmpeg_enabled: None) -> None:
    choices = build_playlist_choices(sample(ffmpeg_enabled))

    original = next(choice for choice in choices if choice.label == "Original audio · best")
    assert original.format_selector == "ba/b"
    assert original.extract_audio_format is None

    profiles = [choice for choice in choices if choice.extract_audio_format is not None]
    assert [choice.label for choice in profiles] == [
        "MP3 · 320 kbps",
        "MP3 · 192 kbps",
        "M4A · AAC 256 kbps",
        "FLAC · Lossless",
        "WAV · PCM 16-bit",
    ]
    assert [choice.extract_audio_bitrate for choice in profiles] == [320, 192, 256, 0, 0]
    assert [choice.extract_audio_format for choice in profiles] == [
        "mp3",
        "mp3",
        "m4a",
        "flac",
        "wav",
    ]
    assert all(choice.format_selector == "ba/b" for choice in profiles)

    # With no sample, "original" is hidden because it cannot be verified.
    without_sample = build_playlist_choices(None)
    assert not any(choice.label == "Original audio · best" for choice in without_sample)
    assert any(choice.height == 1080 and choice.recommended for choice in without_sample)


def test_playlist_summary_explains_the_queue(ffmpeg_enabled: None) -> None:
    listing = parse_playlist(FLAT_PLAYLIST, "https://www.youtube.com/playlist?list=PL123")
    assert listing is not None
    summary = build_playlist_summary(listing, sample(ffmpeg_enabled))

    assert summary.title == "Road trip"
    assert summary.duration_label == "3 videos · downloads one by one"
    assert summary.preview is None
    assert summary.webpage_url == "https://www.youtube.com/playlist?list=PL123"
    assert summary.thumbnail is not None
    assert summary.choices


def test_truncated_playlists_say_how_many_are_queued() -> None:
    listing = parse_playlist(
        FLAT_PLAYLIST,
        "https://www.youtube.com/playlist?list=PL123",
        limit=2,
    )
    assert listing is not None

    assert (
        build_playlist_summary(listing, None).duration_label
        == "2 of 3 videos (first 2) · downloads one by one"
    )


def test_select_all_ticks_every_entry_only_when_asked() -> None:
    listing = parse_playlist(FLAT_PLAYLIST, "https://www.youtube.com/playlist?list=PL123")
    assert listing is not None

    assert default_playlist_selection(listing, True) == {
        entry.url for entry in listing.entries
    }
    assert default_playlist_selection(listing, False) == set()


def test_selected_entries_keep_the_playlist_order() -> None:
    listing = parse_playlist(FLAT_PLAYLIST, "https://www.youtube.com/playlist?list=PL123")
    assert listing is not None
    chosen = {listing.entries[2].url, listing.entries[0].url}

    assert [entry.url for entry in selected_playlist_entries(listing, chosen)] == [
        listing.entries[0].url,
        listing.entries[2].url,
    ]
    assert selected_playlist_entries(listing, set()) == []


def _listing():
    listing = parse_playlist(FLAT_PLAYLIST, PLAYLIST_URL)
    assert listing is not None
    return listing


def test_playlist_preview_renders_picker_with_every_entry_selected(
    ffmpeg_enabled: None,
    monkeypatch: pytest.MonkeyPatch,
    sample_info: dict,
) -> None:
    monkeypatch.setattr(main, "list_playlist", lambda url: _listing())
    monkeypatch.setattr(main, "get_info", lambda url: sample_info)

    with TestClient(main.app) as client:
        response = client.post("/preview", data={"media_url": PLAYLIST_URL})

    assert response.status_code == 200
    body = response.text
    assert 'id="playlistPicker"' in body
    assert f'data-url="{PLAYLIST_URL}"' in body
    assert 'data-total="3"' in body
    assert "1. First" in body
    assert "2. Second" in body
    assert "3. Third" in body
    assert "1:02:05" in body
    assert 'id="playlistSelectAll" checked' in body
    assert body.count("checked>") >= 4
    assert "All 3 videos selected" in body
    # The picker sends the same rule parameters the server resolves per entry.
    assert 'data-format-selector="bv*+ba/b"' in body
    assert 'data-merge-to="mp4"' in body
    assert 'data-extract-audio-format="mp3"' in body
    assert 'data-extract-audio-bitrate="320"' in body
    assert 'data-profile="original"' in body
    # Single-video-only actions are hidden for playlists.
    assert 'id="playlistVideoRules"' in body
    assert 'id="playlistAudioRules"' in body
    assert "Get lyrics as" in body
    # Playlist entries keep their own tags, so the shared tag grid is hidden
    # and the confirmation dialog explains per-video naming instead of showing
    # one playlist-level file name field.
    assert 'class="tag-grid" hidden' in body
    assert "Each video keeps its own tags" in body
    assert 'id="confirmFilenameWrap"' in body
    assert 'id="confirmPlaylistNaming" hidden' in body
    assert "Each video downloads with its own title, tags and lyrics." in body


def test_playlist_preview_probes_at_most_the_first_three_entries(
    ffmpeg_enabled: None,
    monkeypatch: pytest.MonkeyPatch,
    sample_info: dict,
) -> None:
    audio_only = {
        "id": "a2",
        "title": "Audio only",
        "duration": 61,
        "webpage_url": "https://www.youtube.com/watch?v=a2",
        "formats": [
            {
                "format_id": "140",
                "ext": "m4a",
                "vcodec": "none",
                "acodec": "mp4a.40.2",
                "abr": 128,
                "url": "https://m.example/a2.m4a",
            }
        ],
    }
    calls: list[str] = []

    def info(url: str) -> dict:
        calls.append(url)
        if url.endswith("a1"):
            raise ExtractionError("private")
        if url.endswith("a2"):
            return audio_only
        return sample_info

    monkeypatch.setattr(main, "list_playlist", lambda url: _listing())
    monkeypatch.setattr(main, "get_info", info)

    with TestClient(main.app) as client:
        response = client.post("/preview", data={"media_url": PLAYLIST_URL})

    assert response.status_code == 200
    # The first entry failed, the second exposed no video stream, the third
    # provided the sample heights, and the first three cap stops the probe.
    assert calls == [
        "https://www.youtube.com/watch?v=a1",
        "https://www.youtube.com/watch?v=a2",
        "https://www.youtube.com/watch?v=a3",
    ]
    # The third entry supplied the sample heights; the default 1440p fallback
    # is not offered because a sample was found.
    assert "2160p" in response.text
    assert "1080p" in response.text
    assert "1440p" not in response.text


def test_playlist_preview_falls_back_to_the_standard_heights(
    ffmpeg_enabled: None, monkeypatch: pytest.MonkeyPatch
) -> None:
    def unavailable(url: str) -> dict:
        raise ExtractionError("unavailable")

    monkeypatch.setattr(main, "list_playlist", lambda url: _listing())
    monkeypatch.setattr(main, "get_info", unavailable)

    with TestClient(main.app) as client:
        response = client.post("/preview", data={"media_url": PLAYLIST_URL})

    assert response.status_code == 200
    assert "2160p" in response.text
    assert "1440p" in response.text
    assert "1080p" in response.text
    assert "480p" in response.text


def test_playlist_preview_reports_an_unreadable_listing(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setattr(main, "list_playlist", lambda url: None)

    with TestClient(main.app) as client:
        response = client.post("/preview", data={"media_url": PLAYLIST_URL})

    assert response.status_code == 422
    assert main.PLAYLIST_READ_ERROR in response.text


@pytest.mark.parametrize(
    ("method", "path"),
    [
        ("get", "/preview/stream"),
        ("get", "/api/info"),
        ("get", "/api/prepare"),
        ("get", "/api/lyrics"),
        ("get", "/api/tags"),
        ("get", "/api/lrc"),
        ("get", "/api/subtitles"),
        ("get", "/download"),
    ],
)
def test_single_video_routes_reject_playlist_links(
    method: str,
    path: str,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    def fail(*args, **kwargs):
        raise AssertionError("Single-video extraction must not run for a playlist")

    monkeypatch.setattr(main, "get_info", fail)

    with TestClient(main.app) as client:
        response = client.request(method, path, params={"url": PLAYLIST_URL})

    assert response.status_code == 400
    if path.startswith("/api/"):
        assert response.json()["ok"] is False
        assert response.json()["error"] == main.PLAYLIST_SINGLE_ROUTE_ERROR


def test_api_prepare_accepts_playlist_rule_parameters(
    ffmpeg_enabled: None,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    info = {**YT_PAYLOAD, "id": "dQw4w9WgXcQ", "_platform": "youtube", "description": ""}
    monkeypatch.setattr(main, "get_info", lambda url: info)

    with TestClient(main.app) as client:
        video = client.get(
            "/api/prepare",
            params={
                "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                "kind": "video",
                "format_selector": "bv*[height<=720]+ba/b[height<=720]/b",
                "merge_to": "mp4",
                "filename": "Second video",
            },
        )
    assert video.status_code == 200
    payload = video.json()
    assert payload["ok"] is True
    assert payload["plan"]["kind"] == "video"
    assert payload["plan"]["filename"] == "Second video.mp4"
    assert "720p" in payload["plan"]["quality"]
    # The download URL must carry the rule so a later fetch resolves the same
    # stream instead of falling back to a default selector.
    query = parse_qs(urlparse(payload["download_url"]).query)
    assert query["format_selector"] == ["bv*[height<=720]+ba/b[height<=720]/b"]
    assert query["merge_to"] == ["mp4"]


@pytest.mark.parametrize(
    ("selector", "merge", "extract", "bitrate", "kind", "suffix", "mode"),
    [
        ("bv*+ba/b", "mp4", None, 0, "video", ".mp4", "video"),
        ("bv*[height<=720]+ba/b[height<=720]/b", "mp4", None, 0, "video", ".mp4", "video"),
        ("ba/b", None, "mp3", 320, "audio", ".mp3", "audio"),
        ("ba/b", None, "mp3", 192, "audio", ".mp3", "audio"),
        ("ba/b", None, "m4a", 256, "audio", ".m4a", "audio"),
        ("ba/b", None, "flac", 0, "audio", ".flac", "audio"),
        ("ba/b", None, "wav", 0, "audio", ".wav", "audio"),
        ("ba/b", None, None, 0, "audio", ".m4a", "relay"),
    ],
)
def test_playlist_rules_become_one_download_plan(
    selector: str,
    merge: str | None,
    extract: str | None,
    bitrate: int,
    kind: str,
    suffix: str,
    mode: str,
    ffmpeg_enabled: None,
) -> None:
    info = {**YT_PAYLOAD, "id": "abc", "_platform": "youtube"}

    plan = plan_playlist_rule(
        info,
        format_selector=selector,
        merge_to=merge,
        extract_audio_format=extract,
        extract_audio_bitrate=bitrate,
        tags_override={"title": "Entry", "artist": "Uploader"},
    )

    assert plan.kind == kind
    assert plan.filename.endswith(suffix)
    assert plan.mode == mode
    if kind == "audio" and extract is not None:
        # Converted audio carries the per-entry title and channel supplied by
        # the playlist picker.
        assert plan.tags["title"] == "Entry"
        assert plan.tags["artist"] == "Uploader"
    # Playlist video rules never request lyrics sidecars, matching Android
    # extras (lyrics belong to audio rows only).
    assert plan.lyrics_sidecar is False


def test_playlist_rule_without_overrides_uses_entry_metadata(
    ffmpeg_enabled: None,
) -> None:
    info = {
        **YT_PAYLOAD,
        "id": "abc",
        "_platform": "youtube",
        "title": "Entry song title",
        "uploader": "Entry channel",
        "channel": "Entry channel",
        "webpage_url": "https://www.youtube.com/watch?v=abc",
        "description": (
            "Lyrics:\n"
            "[Verse 1]\n"
            "First line of this entry\n"
            "Second line of this entry\n"
            "Third line of this entry\n"
        ),
    }

    plan = plan_playlist_rule(
        info,
        format_selector="ba/b",
        extract_audio_format="mp3",
        extract_audio_bitrate=320,
        lyrics_sidecar=True,
    )

    assert plan.kind == "audio"
    assert plan.tags["title"] == "Entry song title"
    assert plan.tags["artist"] == "Entry channel"
    assert plan.tags["album_artist"] == "Entry channel"
    assert plan.tags["comment"] == "Source: https://www.youtube.com/watch?v=abc"
    assert "Entry song title" in plan.filename
    assert "Road trip" not in plan.filename
    assert plan.lyrics_sidecar is True
    assert "First line of this entry" in plan.lrc_text


def test_api_prepare_playlist_entry_uses_own_metadata(
    ffmpeg_enabled: None,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    entry_url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
    info = {
        **YT_PAYLOAD,
        "id": "dQw4w9WgXcQ",
        "_platform": "youtube",
        "title": "Entry song title",
        "uploader": "Entry channel",
        "channel": "Entry channel",
        "webpage_url": entry_url,
        "description": (
            "Lyrics:\n"
            "[Verse 1]\n"
            "First line of this entry\n"
            "Second line of this entry\n"
            "Third line of this entry\n"
        ),
    }
    monkeypatch.setattr(main, "get_info", lambda url: info)

    with TestClient(main.app) as client:
        response = client.get(
            "/api/prepare",
            params={
                "url": entry_url,
                "kind": "audio",
                "format_selector": "ba/b",
                "extract_audio_format": "mp3",
                "extract_audio_bitrate": "320",
                "lyrics_sidecar": "1",
            },
        )

    assert response.status_code == 200
    payload = response.json()
    assert payload["ok"] is True
    assert "Entry song title" in payload["plan"]["filename"]
    assert payload["plan"]["lyrics_sidecar"] is True
    query = parse_qs(urlparse(payload["download_url"]).query)
    assert "title" not in query
    assert "artist" not in query
    assert "filename" not in query
    lrc_query = parse_qs(urlparse(payload["lrc_url"]).query)
    assert "title" not in lrc_query
    assert "artist" not in lrc_query


def test_playlist_rule_audio_with_lyrics_sidecar_uses_description(
    ffmpeg_enabled: None,
) -> None:
    info = {
        **YT_PAYLOAD,
        "id": "abc",
        "_platform": "youtube",
        "description": (
            "Lyrics:\n"
            "[Verse 1]\n"
            "We're no strangers to love\n"
            "You know the rules and so do I\n"
            "A full commitment's what I'm thinking of\n"
        ),
    }

    plan = plan_playlist_rule(
        info,
        format_selector="ba/b",
        extract_audio_format="mp3",
        extract_audio_bitrate=320,
        lyrics_sidecar=True,
        tags_override={"title": "Entry", "artist": "Uploader"},
    )

    assert plan.kind == "audio"
    assert plan.lyrics_sidecar is True
    assert plan.lrc_text.startswith("[Verse 1]")
    assert plan.summary()["lyrics_sidecar"] is True


def test_playlist_rule_video_caps_at_the_requested_height(
    ffmpeg_enabled: None,
) -> None:
    info = {**YT_PAYLOAD, "id": "abc", "_platform": "youtube"}

    plan = build_plan(
        info,
        kind="video",
        format_selector="bv*[height<=720]+ba/b[height<=720]/b",
        merge_to="mp4",
        format_id="v1080-h264-mp4",
        profile="mp3_320",
    )

    assert plan.kind == "video"
    assert "720p" in plan.quality
    assert "720p" in plan.filename


def test_playlist_rule_audio_ignores_video_kind_parameter(
    ffmpeg_enabled: None,
) -> None:
    info = {**YT_PAYLOAD, "id": "abc", "_platform": "youtube"}

    plan = build_plan(
        info,
        kind="video",
        option_id="v1080-h264-mp4",
        format_selector="ba/b",
        extract_audio_format="mp3",
        extract_audio_bitrate=192,
    )

    assert plan.kind == "audio"
    assert plan.filename.endswith(".mp3")
    assert "192" in plan.quality
