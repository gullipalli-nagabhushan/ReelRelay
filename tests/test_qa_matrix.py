"""End-to-end QA matrix for platforms, formats, lyrics, naming and tags.

Everything here is synthetic and offline: payloads mirror yt-dlp output for
YouTube, Instagram and Facebook and exercise the same planner the web and
Android apps share.
"""

from __future__ import annotations

import os

import pytest

from core import ai_lyrics, config, lyrics
from core.download import _metadata_args, build_plan
from core.utils import sanitize_filename
from core.ytdlp import (
    build_audio_options,
    build_image_options,
    build_video_options,
    build_view,
    detect_platform,
    resolve_source,
)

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


VIDEO_LINKS = [
    ("youtube", URL, URL),
    (
        "youtube",
        "https://www.youtube.com/shorts/dQw4w9WgXcQ",
        URL,
    ),
    (
        "youtube",
        "https://www.youtube.com/live/dQw4w9WgXcQ",
        URL,
    ),
    ("instagram", "https://www.instagram.com/p/CxYz123/", "https://www.instagram.com/p/CxYz123/"),
    (
        "instagram",
        "https://www.instagram.com/reel/CxYz123/?igsh=tracking",
        "https://www.instagram.com/reel/CxYz123/",
    ),
    (
        "instagram",
        "https://www.instagram.com/stories/creator/1234567890/?igsh=tracking",
        "https://www.instagram.com/stories/creator/1234567890/",
    ),
    ("instagram", "https://www.instagram.com/tv/CxYz123/", "https://www.instagram.com/tv/CxYz123/"),
    (
        "facebook",
        "https://www.facebook.com/watch/?v=123456&fbclid=tracking",
        "https://www.facebook.com/watch/?v=123456",
    ),
    ("facebook", "https://www.facebook.com/reel/123456", "https://www.facebook.com/reel/123456"),
    (
        "facebook",
        "https://www.facebook.com/stories/1234567890/?fbclid=tracking",
        "https://www.facebook.com/stories/1234567890/",
    ),
    ("facebook", "https://www.facebook.com/share/r/abcDEF/", "https://www.facebook.com/share/r/abcDEF/"),
]


def _video_info(
    platform: str,
    source_url: str,
    *,
    title: str = "Song Name | Movie | Label",
    duration: int = 213,
) -> dict:
    """A payload with a 1080p merged pair, a 720p progressive file and audio."""
    return {
        "id": "dQw4w9WgXcQ",
        "_video_id": "dQw4w9WgXcQ",
        "_platform": platform,
        "_source_url": source_url,
        "title": title,
        "channel": "Creator",
        "uploader": "Creator",
        "duration": duration,
        "description": "",
        "categories": [],
        "webpage_url": source_url,
        "thumbnail": "https://cdn.example/thumb.jpg",
        "thumbnails": [
            {"url": "https://cdn.example/thumb.jpg", "width": 1280, "height": 720}
        ],
        "formats": [
            {
                "format_id": "137",
                "ext": "mp4",
                "protocol": "https",
                "vcodec": "avc1.640028",
                "acodec": "none",
                "width": 1920,
                "height": 1080,
                "fps": 30,
                "tbr": 4000,
                "filesize": 80_000_000,
                "url": "https://media.example/137.mp4",
            },
            {
                "format_id": "140",
                "ext": "m4a",
                "protocol": "https",
                "vcodec": "none",
                "acodec": "mp4a.40.2",
                "abr": 128,
                "filesize": 3_400_000,
                "url": "https://media.example/140.m4a",
            },
            {
                "format_id": "18",
                "ext": "mp4",
                "protocol": "https",
                "vcodec": "avc1.42001E",
                "acodec": "mp4a.40.2",
                "width": 1280,
                "height": 720,
                "fps": 30,
                "tbr": 1500,
                "filesize": 40_000_000,
                "url": "https://media.example/18.mp4",
            },
        ],
        "http_headers": {
            "User-Agent": "Mozilla/5.0 test",
            "Accept-Language": "en-US,en;q=0.9",
        },
    }


def _image_info(platform: str, source_url: str, *, title: str = "Photo | Album") -> dict:
    return {
        "id": "photo1",
        "_video_id": "photo1",
        "_platform": platform,
        "_source_url": source_url,
        "title": title,
        "channel": "Creator",
        "uploader": "Creator",
        "duration": 0,
        "description": "A photo post.",
        "webpage_url": source_url,
        "thumbnail": "https://cdn.example/photo1.jpg",
        "thumbnails": [{"url": "https://cdn.example/photo1.jpg"}],
        "formats": [],
        "_media_kind": "image",
    }


@pytest.mark.parametrize("platform,url,canonical", VIDEO_LINKS)
def test_video_format_matrix_across_platforms(
    platform: str,
    url: str,
    canonical: str,
    ffmpeg_enabled: None,
) -> None:
    assert detect_platform(url) == platform
    source = resolve_source(url)
    assert source.platform == platform
    assert source.url == canonical

    info = _video_info(source.platform, source.url, title="Short clip | Channel")
    view = build_view(info)
    assert view["platform"] == platform
    assert view["media_kind"] == "video"
    assert view["video_options"]
    assert view["audio_options"]
    assert view["image_options"]

    video_options = build_video_options(info)
    video_ids = {option["id"] for option in video_options}
    assert "v1080-h264-mp4" in video_ids
    assert "v720-progressive-mp4" in video_ids

    audio_profiles = {option["profile"] for option in build_audio_options(info)}
    assert {"original", "mp3_320", "flac", "wav"} <= audio_profiles

    image_options = build_image_options(info)
    assert len(image_options) >= 1
    assert image_options[0]["_url"].startswith("https://")

    merged = build_plan(info, kind="video", option_id="v1080-h264-mp4")
    assert (merged.kind, merged.mode, merged.container) == ("video", "video", "mp4")
    assert merged.platform == platform
    assert merged.media_type == "video/mp4"
    assert merged.filename.endswith(".mp4")
    assert "|" not in merged.filename
    assert merged.filename.startswith("Short clip")
    assert merged.audio_format and merged.video_format

    progressive = build_plan(info, kind="video", option_id="v720-progressive-mp4")
    assert progressive.kind == "video"
    assert progressive.mode == "relay"
    assert progressive.platform == platform
    assert progressive.media_type == "video/mp4"
    assert progressive.stream_url == "https://media.example/18.mp4"

    mp3 = build_plan(info, kind="audio", profile="mp3_320")
    assert (mp3.kind, mp3.mode, mp3.container) == ("audio", "audio", "mp3")
    assert mp3.platform == platform
    assert mp3.media_type == "audio/mpeg"
    assert mp3.filename == "Short clip.mp3"

    original = build_plan(
        info, kind="audio", profile="original", format_id="140"
    )
    assert original.kind == "audio"
    assert original.mode == "relay"
    assert original.platform == platform
    assert original.media_type == "audio/mp4"
    assert original.filename.endswith(".m4a")
    assert original.tags == {}

    image = build_plan(info, kind="image", option_id="image-0")
    assert (image.kind, image.mode, image.container) == ("image", "image", "jpg")
    assert image.platform == platform
    assert image.media_type == "image/jpeg"
    assert image.filename.endswith(".jpg")
    assert image.filename == "Short clip.jpg"


IMAGE_LINKS = [
    ("instagram", "https://www.instagram.com/p/photo1/", "https://www.instagram.com/p/photo1/"),
    ("instagram", "https://www.instagram.com/stories/creator/1234567890/", "https://www.instagram.com/stories/creator/1234567890/"),
    ("facebook", "https://www.facebook.com/stories/1234567890/", "https://www.facebook.com/stories/1234567890/"),
    ("facebook", "https://www.facebook.com/share/r/abcDEF/", "https://www.facebook.com/share/r/abcDEF/"),
]


@pytest.mark.parametrize("platform,url,canonical", IMAGE_LINKS)
def test_image_only_posts_across_platforms(
    platform: str, url: str, canonical: str
) -> None:
    source = resolve_source(url)
    assert source.platform == platform
    assert source.url == canonical

    info = _image_info(platform, source.url)
    view = build_view(info)
    assert view["platform"] == platform
    assert view["media_kind"] == "image"
    assert view["is_image_post"] is True
    assert view["preview_available"] is False
    assert view["video_options"] == []
    assert view["audio_options"] == []
    assert len(view["image_options"]) == 1

    plan = build_plan(info, kind="image", option_id="image-0")
    assert plan.kind == "image"
    assert plan.platform == platform
    assert plan.filename == "Photo.jpg"
    assert plan.media_type == "image/jpeg"
    assert plan.stream_url == "https://cdn.example/photo1.jpg"


def test_youtube_community_post_resolves_as_an_image_or_video_link() -> None:
    url = "https://www.youtube.com/post/UgkxW21ZwTK2dcyqloP11ljVXGBCLnHW4I5g"
    source = resolve_source(url)
    assert source.platform == "youtube"
    assert source.post_id == "UgkxW21ZwTK2dcyqloP11ljVXGBCLnHW4I5g"
    assert source.url == url

    info = _image_info(source.platform, source.url, title="Community post")
    view = build_view(info)
    assert view["platform"] == "youtube"
    assert view["is_image_post"] is True
    assert view["image_options"][0]["preview"] == "https://cdn.example/photo1.jpg"


def test_short_audio_embeds_lyrics_and_saves_a_matching_lrc_sidecar(
    ffmpeg_enabled: None,
) -> None:
    info = _video_info("youtube", URL, duration=213)
    info["description"] = LYRICS_DESCRIPTION

    plan = build_plan(
        info,
        kind="audio",
        profile="mp3_320",
        lyrics_sidecar=True,
    )
    summary = plan.summary()
    stem = os.path.splitext(plan.filename)[0]

    assert info["duration"] < 300
    assert plan.tags["lyrics"].startswith("[Verse 1]")
    assert plan.lyrics["status"] == lyrics.SOURCE_DESCRIPTION
    assert plan.lyrics["available"] is True
    assert plan.lyrics["embedded"] is True
    assert summary["lyrics_sidecar"] is True
    assert summary["lrc_filename"] == f"{stem}.lrc"
    assert plan.lrc_text.startswith("[Verse 1]")
    assert "Lyrics are embedded." in plan.notes
    assert "saved as a .lrc" in " ".join(plan.notes)


def test_short_audio_without_lyrics_has_no_sidecar(
    ffmpeg_enabled: None,
) -> None:
    info = _video_info("youtube", URL, duration=213)
    info["description"] = ""

    plan = build_plan(
        info,
        kind="audio",
        profile="mp3_320",
        lyrics_sidecar=True,
    )
    summary = plan.summary()

    assert plan.lyrics["available"] is False
    assert plan.lyrics_sidecar is False
    assert plan.lrc_text == ""
    assert summary["lyrics_sidecar"] is False
    assert summary["lrc_filename"] == ""


def test_short_video_with_subtitles_and_captions_gets_matching_sidecars(
    ffmpeg_enabled: None,
) -> None:
    info = _video_info("youtube", URL, duration=213)
    info["subtitles"] = {"en": [{"ext": "vtt", "url": "https://example.test/en.vtt"}]}
    info["automatic_captions"] = {
        "hi": [{"ext": "vtt", "url": "https://example.test/hi.vtt"}]
    }

    manual = build_plan(
        info,
        kind="video",
        option_id="v1080-h264-mp4",
        subtitle_format="srt",
        subtitle_lang="en",
    )
    manual_summary = manual.summary()
    manual_stem = os.path.splitext(manual.filename)[0]
    assert manual_summary["subtitle"] is True
    assert manual_summary["subtitle_lang"] == "en"
    assert manual_summary["subtitle_format"] == "srt"
    assert manual_summary["subtitle_filename"] == f"{manual_stem}.en.srt"
    assert manual.subtitle_automatic is False
    assert manual_summary["lyrics_sidecar"] is False
    assert manual_summary["lrc_filename"] == ""
    assert "Manual subtitles: English" in manual_summary["captions"]["label"]

    automatic = build_plan(
        info,
        kind="video",
        option_id="v1080-h264-mp4",
        subtitle_format="vtt",
        subtitle_lang="hi",
    )
    automatic_summary = automatic.summary()
    automatic_stem = os.path.splitext(automatic.filename)[0]
    assert automatic_summary["subtitle"] is True
    assert automatic_summary["subtitle_lang"] == "hi"
    assert automatic_summary["subtitle_format"] == "vtt"
    assert automatic_summary["subtitle_filename"] == f"{automatic_stem}.hi.vtt"
    assert automatic.subtitle_automatic is True
    assert "Auto-generated captions: Hindi" in automatic_summary["captions"]["label"]


def test_short_video_without_subtitles_reports_none(
    ffmpeg_enabled: None,
) -> None:
    info = _video_info("youtube", URL, duration=213)

    plan = build_plan(
        info,
        kind="video",
        option_id="v1080-h264-mp4",
        subtitle_format="srt",
        subtitle_lang="en",
    )
    summary = plan.summary()

    assert plan.captions["has_any"] is False
    assert plan.captions["label"] == "No subtitles or captions found."
    assert summary["subtitle"] is False
    assert summary["subtitle_filename"] == ""
    assert summary["subtitle_lang"] == ""


def test_fill_tags_overrides_reach_plan_and_metadata_args(
    sample_info: dict, ffmpeg_enabled: None
) -> None:
    overrides = {
        "title": "Filled Song",
        "artist": "Filled Artist",
        "album": "Filled Album",
        "composer": "Filled Composer",
        "genre": "Film",
        "year": "1999",
        "track": "4",
        "disc": "2",
        "copyright": "1999 Filled Label",
        "publisher": "Filled Label",
        "isrc": "USABC1234567",
    }

    plan = build_plan(
        sample_info,
        kind="audio",
        profile="mp3_320",
        tags=overrides,
    )
    summary = plan.summary()

    for key, value in overrides.items():
        assert plan.tags[key] == value
    assert plan.tags["album_artist"] == "Filled Artist"
    assert plan.tags["date"] == "1999"
    assert plan.filename == "Filled Artist - Filled Song.mp3"
    assert summary["filename"] == plan.filename

    args = _metadata_args(plan.tags)
    assert "-map_metadata" in args
    for expected in (
        "title=Filled Song",
        "artist=Filled Artist",
        "album_artist=Filled Artist",
        "album=Filled Album",
        "composer=Filled Composer",
        "date=1999",
        "genre=Film",
        "track=4",
        "disc=2",
        "copyright=1999 Filled Label",
        "publisher=Filled Label",
        "isrc=USABC1234567",
        "encoder=ReelRelay",
    ):
        assert expected in args

    explicit_album_artist = build_plan(
        sample_info,
        kind="audio",
        profile="mp3_320",
        tags={**overrides, "album_artist": "Filled Album Artist"},
    )
    assert explicit_album_artist.tags["album_artist"] == "Filled Album Artist"
    assert explicit_album_artist.tags["artist"] == "Filled Artist"
    assert "album_artist=Filled Album Artist" in _metadata_args(
        explicit_album_artist.tags
    )


def test_ai_fill_tags_updates_title_artist_album_composer_and_filename(
    sample_info: dict,
    ffmpeg_enabled: None,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    suggestions = {
        "title": "Kaadhal Kaditham",
        "artist": "Unni Menon",
        "album": "Jodi",
        "composer": "A.R. Rahman",
        "year": "1999",
    }
    monkeypatch.setattr(
        ai_lyrics,
        "enrich_tags",
        lambda info, existing: (
            suggestions,
            {key: {"value": value, "inferred": False} for key, value in suggestions.items()},
            [],
        ),
    )

    plan = build_plan(
        sample_info,
        kind="audio",
        profile="mp3_320",
        use_ai_tags=True,
    )
    summary = plan.summary()

    for key, value in suggestions.items():
        assert plan.tags[key] == value
        assert summary["ai_tags"][key]["value"] == value
    assert plan.tags["album_artist"] == "Unni Menon"
    assert plan.tags["date"] == "1999"
    assert plan.filename == "Unni Menon - Kaadhal Kaditham.mp3"
    assert "Song tags were filled from the description with AI." in plan.notes

    args = _metadata_args(plan.tags)
    for expected in (
        "title=Kaadhal Kaditham",
        "artist=Unni Menon",
        "album_artist=Unni Menon",
        "album=Jodi",
        "composer=A.R. Rahman",
        "date=1999",
    ):
        assert expected in args


def test_pipe_in_titles_is_stripped_from_media_and_sidecar_names(
    ffmpeg_enabled: None,
) -> None:
    info = _video_info("youtube", URL, title="Song Name | Movie | Label")
    info["description"] = LYRICS_DESCRIPTION
    info["subtitles"] = {"en": [{"ext": "vtt", "url": "https://example.test/en.vtt"}]}

    video = build_plan(
        info,
        kind="video",
        option_id="v1080-h264-mp4",
        subtitle_format="srt",
        subtitle_lang="en",
    )
    audio = build_plan(
        info,
        kind="audio",
        profile="mp3_320",
        lyrics_sidecar=True,
    )
    image = build_plan(info, kind="image", option_id="image-0")
    renamed = build_plan(
        info,
        kind="video",
        option_id="v1080-h264-mp4",
        filename="Custom name | dropped.mp4",
    )

    assert video.filename == "Song Name [1080p].mp4"
    assert video.summary()["subtitle_filename"] == "Song Name [1080p].en.srt"
    assert audio.filename == "Song Name.mp3"
    assert audio.summary()["lrc_filename"] == "Song Name.lrc"
    assert image.filename == "Song Name.jpg"
    assert renamed.filename == "Custom name.mp4"

    for plan in (video, audio, image, renamed):
        assert "|" not in plan.filename
        stem = os.path.splitext(plan.filename)[0]
        assert plan.sidecar_filename("lrc") == f"{stem}.lrc"
        assert plan.sidecar_filename("srt", "en") == f"{stem}.en.srt"

    assert sanitize_filename("Song | Movie | Label.mp4") == "Song"
