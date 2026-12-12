"""Format discovery and planning (offline, synthetic yt-dlp payload)."""

from __future__ import annotations

import pytest

from core import ai_lyrics, config, lyrics
import core.ytdlp as ytdlp
from core.download import _ffmpeg_input, _metadata_args, build_plan, plan_preview
from core.ytdlp import (
    UnavailableError,
    build_audio_options,
    build_image_options,
    build_video_options,
    build_view,
    find_audio_format,
    find_video_format,
    get_info,
    pick_preview_option,
)


@pytest.fixture()
def ffmpeg_enabled(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(config, "FFMPEG_OK", True)
    monkeypatch.setattr(config, "FFMPEG", "ffmpeg")


def test_video_catalog_includes_4k_and_1080p(sample_info: dict, ffmpeg_enabled: None) -> None:
    options = build_video_options(sample_info)
    by_id = {option["id"]: option for option in options}

    assert "v2160-vp9-webm" in by_id
    assert by_id["v2160-vp9-webm"]["container"] == "webm"
    assert by_id["v2160-vp9-webm"]["needs_merge"] is True

    assert "v1080-h264-mp4" in by_id
    assert by_id["v1080-h264-mp4"]["codec"] == "H.264"
    assert by_id["v1080-h264-mp4"]["audio_format_id"] == "140"
    assert by_id["v1080-h264-mp4"]["recommended"] is True


def test_unusual_source_heights_keep_standard_quality_labels(
    ffmpeg_enabled: None,
) -> None:
    info = {
        "formats": [
            {
                "format_id": "400",
                "ext": "mp4",
                "vcodec": "avc1.640033",
                "acodec": "none",
                "width": 3600,
                "height": 2026,
                "tbr": 40000,
                "url": "https://cdn.example/4k.mp4",
            },
            {
                "format_id": "401",
                "ext": "mp4",
                "vcodec": "avc1.640028",
                "acodec": "none",
                "width": 1800,
                "height": 1012,
                "tbr": 8000,
                "url": "https://cdn.example/1080.mp4",
            },
            {
                "format_id": "140",
                "ext": "m4a",
                "vcodec": "none",
                "acodec": "mp4a.40.2",
                "abr": 128,
                "url": "https://cdn.example/audio.m4a",
            },
        ]
    }

    by_id = {option["id"]: option for option in build_video_options(info)}

    assert by_id["v2026-h264-mp4"]["height"] == 2026
    assert by_id["v2026-h264-mp4"]["quality"] == "2160p"
    assert by_id["v2026-h264-mp4"]["tier"] == "4K"
    assert by_id["v1012-h264-mp4"]["quality"] == "1080p"
    assert by_id["v1012-h264-mp4"]["tier"] == "Full HD"


def test_video_catalog_includes_8k_when_configured(
    sample_info: dict, monkeypatch: pytest.MonkeyPatch, ffmpeg_enabled: None
) -> None:
    monkeypatch.setattr(config, "MAX_VIDEO_HEIGHT", 4320)
    sample_info["formats"].insert(
        0,
        {
            "format_id": "571",
            "ext": "webm",
            "protocol": "https",
            "vcodec": "vp9",
            "acodec": "none",
            "width": 7680,
            "height": 4320,
            "fps": 60,
            "tbr": 50000,
            "filesize": 2_000_000_000,
            "url": "https://media.example/571.webm",
        },
    )

    options = build_video_options(sample_info)
    by_id = {option["id"]: option for option in options}

    assert "v4320-vp9-webm" in by_id
    assert by_id["v4320-vp9-webm"]["tier"] == "8K"
    assert by_id["v4320-vp9-webm"]["height"] == 4320


def test_video_catalog_without_ffmpeg_uses_progressive(
    sample_info: dict, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(config, "FFMPEG_OK", False)

    options = build_video_options(sample_info)

    assert {option["height"] for option in options} == {360}
    assert options[0]["needs_merge"] is False
    assert options[0]["container"] == "mp4"


def test_audio_catalog_original_and_converted(sample_info: dict, ffmpeg_enabled: None) -> None:
    options = build_audio_options(sample_info)
    profiles = {option["profile"]: option for option in options}

    original = profiles["original"]
    assert original["format_id"] == "140"
    assert original["tags"] is False
    assert original["cover"] is False

    assert "mp3_320" in profiles
    assert profiles["mp3_320"]["recommended"] is True
    assert profiles["flac"]["cover"] is True
    assert profiles["m4a_256"]["cover"] is False
    assert profiles["wav"]["tags"] is True


def test_find_video_format_pairs_audio(sample_info: dict, ffmpeg_enabled: None) -> None:
    video, audio = find_video_format(sample_info, "v1080-h264-mp4")

    assert video["format_id"] == "137"
    assert audio["format_id"] == "140"


def test_find_video_format_rejects_unknown(sample_info: dict, ffmpeg_enabled: None) -> None:
    with pytest.raises(UnavailableError):
        find_video_format(sample_info, "v9000-nope")


def test_find_audio_format_prefers_requested_id(sample_info: dict) -> None:
    assert find_audio_format(sample_info, "251")["ext"] == "webm"
    assert find_audio_format(sample_info, None)["format_id"] == "140"


def test_plan_video_merge(sample_info: dict, ffmpeg_enabled: None) -> None:
    plan = build_plan(sample_info, kind="video", option_id="v1080-h264-mp4")

    assert plan.mode == "video"
    assert plan.filename == "Rick Astley - Never Gonna Give You Up [1080p].mp4"
    assert plan.media_type == "video/mp4"
    assert plan.content_length is None
    assert plan.video_format is not None and plan.video_format["format_id"] == "137"
    assert plan.audio_format is not None and plan.audio_format["format_id"] == "140"
    assert plan.notes


def test_plan_video_progressive_is_relayed(sample_info: dict, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(config, "FFMPEG_OK", False)

    plan = build_plan(sample_info, kind="video", height=360, container="mp4")

    assert plan.mode == "relay"
    assert plan.stream_url == "https://media.example/18.mp4"
    assert plan.filename.endswith("[360p].mp4")
    assert plan.content_length == 18_000_000


def test_plan_video_unknown_quality(sample_info: dict, ffmpeg_enabled: None) -> None:
    with pytest.raises(UnavailableError):
        build_plan(sample_info, kind="video", option_id="does-not-exist")


def test_ffmpeg_input_uses_reconnect_flags(sample_info: dict) -> None:
    args = _ffmpeg_input(sample_info["formats"][0])

    for flag in (
        "-reconnect",
        "-reconnect_streamed",
        "-reconnect_at_eof",
        "-reconnect_on_network_error",
        "-reconnect_max_retries",
    ):
        assert flag in args
    assert args[args.index("-reconnect_at_eof") + 1] == "1"


def test_plan_audio_original(sample_info: dict) -> None:
    plan = build_plan(sample_info, kind="audio", profile="original", format_id="140")

    assert plan.mode == "relay"
    assert plan.filename == "Rick Astley - Never Gonna Give You Up.m4a"
    assert plan.media_type == "audio/mp4"
    assert plan.content_length == 3_400_000
    assert plan.quality == "128 kbps"


def test_plan_audio_mp3_embeds_tags(sample_info: dict, ffmpeg_enabled: None) -> None:
    plan = build_plan(
        sample_info,
        kind="audio",
        profile="mp3_320",
        tags={"composer": "Custom Composer", "year": "1999"},
    )

    assert plan.mode == "audio"
    assert plan.filename == "Rick Astley - Never Gonna Give You Up.mp3"
    assert plan.media_type == "audio/mpeg"
    assert plan.content_length is None
    assert plan.embed_tags is True
    assert plan.embed_cover is True
    assert plan.tags["composer"] == "Custom Composer"
    assert plan.tags["year"] == "1999"
    assert plan.tags["artist"] == "Rick Astley"


def test_plan_audio_flac_and_wav(sample_info: dict, ffmpeg_enabled: None) -> None:
    flac = build_plan(sample_info, kind="audio", profile="flac")
    wav = build_plan(sample_info, kind="audio", profile="wav")

    assert flac.media_type == "audio/flac"
    assert flac.embed_cover is True
    assert wav.media_type == "audio/wav"
    assert wav.embed_cover is False


def test_plan_audio_carries_source_identifiers(
    sample_info: dict, ffmpeg_enabled: None
) -> None:
    sample_info.update(
        {
            "track_number": 3,
            "track_total": 12,
            "disc_number": 1,
            "disc_total": 2,
            "release_date": "19871116",
            "copyright": "© 1987 Sony Music",
            "publisher": "RCA Records",
            "isrc": "GBARL9300135",
        }
    )

    tags = build_plan(sample_info, kind="audio", profile="flac").tags

    assert tags["track"] == "3/12"
    assert tags["disc"] == "1/2"
    assert tags["date"] == "1987-11-16"
    assert tags["copyright"] == "© 1987 Sony Music"
    assert tags["publisher"] == "RCA Records"
    assert tags["isrc"] == "GBARL9300135"


def test_plan_audio_embeds_lyrics_from_the_description(
    sample_info: dict, ffmpeg_enabled: None
) -> None:
    sample_info["description"] = (
        "Lyrics:\n"
        "[Verse 1]\n"
        "We're no strangers to love\n"
        "You know the rules and so do I\n"
        "A full commitment's what I'm thinking of\n"
    )

    plan = build_plan(sample_info, kind="audio", profile="mp3_320")

    assert plan.tags["lyrics"].startswith("[Verse 1]")
    assert "Lyrics are embedded." in plan.notes
    assert plan.lyrics["status"] == "description"
    assert plan.lyrics["available"] is True
    assert plan.lyrics["embedded"] is True
    assert plan.summary()["lyrics"]["embedded"] is True


def test_unchanged_year_keeps_the_full_release_date(
    sample_info: dict, ffmpeg_enabled: None
) -> None:
    sample_info["release_date"] = "19871116"

    same_year = build_plan(sample_info, kind="audio", profile="flac", tags={"year": "1987"})
    new_year = build_plan(sample_info, kind="audio", profile="flac", tags={"year": "1999"})

    assert same_year.tags["date"] == "1987-11-16"
    assert new_year.tags["date"] == "1999"


def test_wav_skips_lyrics(sample_info: dict, ffmpeg_enabled: None) -> None:
    sample_info["description"] = (
        "Lyrics:\n"
        "[Verse 1]\n"
        "We're no strangers to love\n"
        "You know the rules and so do I\n"
        "A full commitment's what I'm thinking of\n"
    )

    plan = build_plan(sample_info, kind="audio", profile="wav")

    assert "lyrics" not in plan.tags
    assert plan.lyrics["status"] == "unsupported"
    assert plan.lyrics["available"] is False


def test_plan_audio_original_reports_no_lyrics(sample_info: dict) -> None:
    plan = build_plan(sample_info, kind="audio", profile="original", format_id="140")

    assert plan.lyrics["status"] == "not-embedded"
    assert plan.lyrics["available"] is False
    assert "no tags or lyrics" in plan.lyrics["label"].lower()


def test_plan_audio_reports_when_tags_are_off(
    sample_info: dict, ffmpeg_enabled: None
) -> None:
    plan = build_plan(sample_info, kind="audio", profile="mp3_320", embed_tags=False)

    assert plan.lyrics["status"] == "not-embedded"
    assert "lyrics" not in plan.tags


def test_plan_video_can_save_a_subtitle_sidecar(
    sample_info: dict, ffmpeg_enabled: None
) -> None:
    sample_info["subtitles"] = {
        "en": [{"ext": "vtt", "url": "https://example.test/en.vtt"}]
    }
    sample_info["automatic_captions"] = {
        "hi": [{"ext": "vtt", "url": "https://example.test/hi.vtt"}]
    }

    plan = build_plan(
        sample_info,
        kind="video",
        option_id="v1080-h264-mp4",
        subtitle_format="vtt",
        subtitle_lang="hi",
    )

    summary = plan.summary()
    assert summary["subtitle"] is True
    assert summary["subtitle_lang"] == "hi"
    assert summary["subtitle_format"] == "vtt"
    assert summary["subtitle_filename"].endswith(".hi.vtt")
    assert plan.subtitle_automatic is True


def test_plan_ignores_an_unknown_subtitle_language(
    sample_info: dict, ffmpeg_enabled: None
) -> None:
    sample_info["subtitles"] = {
        "en": [{"ext": "vtt", "url": "https://example.test/en.vtt"}]
    }

    plan = build_plan(
        sample_info,
        kind="video",
        option_id="v1080-h264-mp4",
        subtitle_format="srt",
        subtitle_lang="ja",
    )

    assert plan.summary()["subtitle"] is False


def test_plan_video_leaves_lyrics_to_audio_downloads(
    sample_info: dict, ffmpeg_enabled: None
) -> None:
    sample_info["description"] = (
        "Lyrics:\n"
        "[Verse 1]\n"
        "We're no strangers to love\n"
        "You know the rules and so do I\n"
    )

    plan = build_plan(
        sample_info,
        kind="video",
        option_id="v1080-h264-mp4",
        lyrics_sidecar=True,
    )

    assert plan.lyrics_sidecar is False
    assert plan.summary()["lyrics_sidecar"] is False
    assert plan.lyrics["status"] == "video"


def test_plan_audio_leaves_subtitles_to_video_downloads(
    sample_info: dict, ffmpeg_enabled: None
) -> None:
    sample_info["subtitles"] = {
        "en": [{"ext": "vtt", "url": "https://example.test/en.vtt"}]
    }

    plan = build_plan(
        sample_info,
        kind="audio",
        profile="mp3_320",
        subtitle_format="srt",
        subtitle_lang="en",
    )

    assert plan.summary()["subtitle"] is False


def test_plan_audio_saves_lrc_next_to_the_audio(
    sample_info: dict, ffmpeg_enabled: None
) -> None:
    sample_info["description"] = (
        "Lyrics:\n"
        "[Verse 1]\n"
        "We're no strangers to love\n"
        "You know the rules and so do I\n"
        "A full commitment's what I'm thinking of\n"
    )

    plan = build_plan(
        sample_info, kind="audio", profile="mp3_320", lyrics_sidecar=True
    )

    summary = plan.summary()
    assert plan.lyrics_sidecar is True
    assert plan.lrc_text.startswith("[Verse 1]")
    assert summary["lyrics_sidecar"] is True
    assert summary["lrc_filename"].endswith(".lrc")
    assert "lrc file" in summary["lyrics"]["label"].lower()
    # The audio keeps its own embedded copy; the sidecar is additional.
    assert plan.tags["lyrics"].startswith("[Verse 1]")


def test_plan_original_audio_can_save_lrc_without_touching_the_stream(
    sample_info: dict,
) -> None:
    sample_info["description"] = (
        "Lyrics:\n"
        "[Verse 1]\n"
        "We're no strangers to love\n"
        "You know the rules and so do I\n"
        "A full commitment's what I'm thinking of\n"
    )

    plan = build_plan(
        sample_info,
        kind="audio",
        profile="original",
        format_id="140",
        lyrics_sidecar=True,
    )

    summary = plan.summary()
    assert summary["lyrics_sidecar"] is True
    assert summary["lrc_filename"].endswith(".lrc")
    assert plan.mode == "relay"
    assert plan.lyrics["embedded"] is False
    assert plan.lyrics["sidecar"] is True


def test_wav_can_save_lrc_even_though_it_cannot_embed_lyrics(
    sample_info: dict, ffmpeg_enabled: None
) -> None:
    sample_info["description"] = (
        "Lyrics:\n"
        "[Verse 1]\n"
        "We're no strangers to love\n"
        "You know the rules and so do I\n"
        "A full commitment's what I'm thinking of\n"
    )

    plan = build_plan(
        sample_info, kind="audio", profile="wav", lyrics_sidecar=True
    )

    assert "lyrics" not in plan.tags
    assert plan.summary()["lyrics_sidecar"] is True
    assert plan.lyrics["embedded"] is False


def test_plan_reports_subtitles_for_video(
    sample_info: dict, ffmpeg_enabled: None
) -> None:
    sample_info["subtitles"] = {"en": [{"ext": "vtt"}]}
    sample_info["automatic_captions"] = {"hi": [{"ext": "vtt"}], "live_chat": []}

    plan = build_plan(sample_info, kind="video", option_id="v1080-h264-mp4")

    assert plan.lyrics["status"] == "video"
    assert plan.captions["has_any"] is True
    assert plan.captions["manual_count"] == 1
    assert plan.captions["automatic_count"] == 1
    assert "Manual subtitles: English" in plan.summary()["captions"]["label"]


def test_plan_audio_can_use_a_cached_ai_transcript(
    sample_info: dict, ffmpeg_enabled: None, monkeypatch: pytest.MonkeyPatch
) -> None:
    sample_info["description"] = ""
    result = lyrics.Result(
        source=lyrics.SOURCE_AI_AUDIO,
        plain="First line\nSecond line",
        synced="[00:01.00]First line\n[00:05.00]Second line",
    )
    monkeypatch.setattr(ai_lyrics, "resolve", lambda *args, **kwargs: (result, True))

    plan = build_plan(
        sample_info, kind="audio", profile="flac", use_ai_lyrics=True
    )

    assert plan.tags["lyrics"] == result.plain
    assert plan.synced_lyrics == result.synced
    assert plan.lyrics["synchronized"] is True
    assert plan.lyrics["embedded"] is True
    assert "Synchronized lyrics are embedded." in plan.notes


def test_plan_audio_ai_tags_apply_song_facts(
    sample_info: dict, ffmpeg_enabled: None, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(
        ai_lyrics,
        "enrich_tags",
        lambda info, existing: (
            {
                "title": "Kaadhal Kaditham",
                "artist": "Unni Menon",
                "album": "Jodi",
                "publisher": "RCA Records",
            },
            {
                "title": {"value": "Kaadhal Kaditham", "inferred": False},
                "artist": {"value": "Unni Menon", "inferred": False},
                "album": {"value": "Jodi", "inferred": False},
                "publisher": {"value": "RCA Records", "inferred": False},
            },
            [],
        ),
    )

    plan = build_plan(
        sample_info,
        kind="audio",
        profile="mp3_320",
        tags={"album": "User album"},
        use_ai_tags=True,
    )

    # The description is authoritative for song facts, so a stale video title
    # and a user album are replaced by the song name and movie/album.
    assert plan.tags["title"] == "Kaadhal Kaditham"
    assert plan.tags["artist"] == "Unni Menon"
    assert plan.tags["album"] == "Jodi"
    assert plan.tags["publisher"] == "RCA Records"
    assert plan.tags["genre"] == "Music"
    assert plan.ai_tags["publisher"]["inferred"] is False
    assert "Song tags were filled from the description with AI." in plan.notes


def test_plan_audio_original_skips_ai_tag_lookup(
    sample_info: dict, monkeypatch: pytest.MonkeyPatch
) -> None:
    def fail(*args, **kwargs):
        raise AssertionError("the original stream cannot embed AI tags")

    monkeypatch.setattr(ai_lyrics, "enrich_tags", fail)
    plan = build_plan(
        sample_info,
        kind="audio",
        profile="original",
        format_id="140",
        use_ai_tags=True,
    )

    assert plan.ai_tags == {}


def test_metadata_args_keep_lyrics_and_bound_other_fields() -> None:
    lyrics = "line one\nline two\nline three"
    args = _metadata_args(
        {
            "title": "T" * 300,
            "lyrics": lyrics,
            "copyright": "© 2026",
            "publisher": "Label",
            "isrc": "USABC1234567",
            "disc": "1/2",
        }
    )

    assert "lyrics=" + lyrics in args
    assert "title=" + "T" * 240 in args
    assert "copyright=© 2026" in args
    assert "publisher=Label" in args
    assert "isrc=USABC1234567" in args
    assert "disc=1/2" in args


def test_metadata_args_can_omit_lyrics() -> None:
    args = _metadata_args({"title": "Song", "lyrics": "a\nb"}, with_lyrics=False)

    assert not any(value.startswith("lyrics=") for value in args)


def test_plan_audio_requires_ffmpeg(sample_info: dict, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(config, "FFMPEG_OK", False)

    with pytest.raises(UnavailableError):
        build_plan(sample_info, kind="audio", profile="mp3_320")


def test_preview_picks_smallest_progressive(sample_info: dict, ffmpeg_enabled: None) -> None:
    option = pick_preview_option(sample_info)

    assert option is not None
    assert option["height"] == 360
    assert option["needs_merge"] is False
    assert option["container"] == "mp4"


def _preview_option(height: int, *, container: str = "mp4", merge: bool = False) -> dict:
    return {
        "id": f"v{height}",
        "container": container,
        "height": height,
        "needs_merge": merge,
        "estimated_size": height * 10,
    }


def test_preview_skips_144p_when_360p_exists() -> None:
    catalog = [_preview_option(144), _preview_option(360), _preview_option(720)]

    option = pick_preview_option({}, catalog)

    assert option is not None and option["height"] == 360


def test_preview_falls_back_to_largest_small_rendition() -> None:
    catalog = [_preview_option(144), _preview_option(240)]

    option = pick_preview_option({}, catalog)

    assert option is not None and option["height"] == 240


def test_plan_preview_relays_a_playable_stream(
    sample_info: dict, ffmpeg_enabled: None
) -> None:
    plan = plan_preview(sample_info)

    assert plan is not None
    assert plan.mode == "relay"
    assert plan.media_type == "video/mp4"
    assert plan.stream_url == "https://media.example/18.mp4"


def test_preview_handles_portrait_progressive(progressive_info: dict, ffmpeg_enabled: None) -> None:
    option = pick_preview_option(progressive_info)
    plan = plan_preview(progressive_info)

    assert option is not None and option["height"] == 720
    assert plan is not None
    assert plan.mode == "relay"
    assert plan.media_type == "video/mp4"


def test_preview_returns_none_for_audio_only(sample_info: dict) -> None:
    audio_only = {
        **sample_info,
        "formats": [fmt for fmt in sample_info["formats"] if fmt["vcodec"] == "none"],
    }

    assert pick_preview_option(audio_only) is None
    assert plan_preview(audio_only) is None


def _photo_info(*, carousel: bool = False) -> dict:
    first = {
        "id": "photo1",
        "formats": [],
        "thumbnails": [
            {"url": "https://cdn.example/photo1_s150.jpg"},
            {"url": "https://cdn.example/photo1.jpg"},
        ],
    }
    info = {
        "id": "photo1",
        "_video_id": "photo1",
        "_platform": "instagram",
        "_source_url": "https://www.instagram.com/p/photo1/",
        "title": "Video by nasa",
        "channel": "nasa",
        "uploader": "nasa",
        "duration": 0,
        "description": "A photo from space.",
        "webpage_url": "https://www.instagram.com/p/photo1/",
        "thumbnail": "https://cdn.example/photo1.jpg",
        "thumbnails": first["thumbnails"],
        "formats": [],
        "_media_kind": "image",
    }
    if carousel:
        info["_entries"] = [
            first,
            {
                "id": "photo2",
                "formats": [],
                "thumbnails": [
                    {"url": "https://cdn.example/photo2_s150.jpg"},
                    {"url": "https://cdn.example/photo2.jpg"},
                ],
            },
        ]
    return info


def test_photo_posts_offer_the_full_size_image() -> None:
    info = _photo_info()

    options = build_image_options(info)

    assert len(options) == 1
    assert options[0]["label"] == "Photo"
    assert options[0]["ext"] == "jpg"
    assert options[0]["_url"] == "https://cdn.example/photo1.jpg"
    # Unsized Instagram candidates are ordered smallest first.
    assert options[0]["_thumbnail"] == "https://cdn.example/photo1_s150.jpg"


def test_sized_thumbnails_pick_the_smallest_preview() -> None:
    info = _photo_info()
    info["thumbnails"] = [
        {"url": "https://cdn.example/photo1_640.jpg", "width": 640, "height": 640},
        {"url": "https://cdn.example/photo1_150.jpg", "width": 150, "height": 150},
        {"url": "https://cdn.example/photo1.jpg", "width": 4000, "height": 4000},
    ]

    options = build_image_options(info)

    assert options[0]["_url"] == "https://cdn.example/photo1.jpg"
    assert options[0]["_thumbnail"] == "https://cdn.example/photo1_150.jpg"


def test_unsized_instagram_candidates_prefer_the_original_upload() -> None:
    info = _photo_info()
    info["thumbnails"] = [
        {"url": "https://cdn.example/photo1_s150.jpg"},
        {"url": "https://cdn.example/photo1_full.webp"},
    ]

    options = build_image_options(info)

    assert options[0]["_url"] == "https://cdn.example/photo1_full.webp"
    assert options[0]["ext"] == "webp"
    assert options[0]["_thumbnail"] == "https://cdn.example/photo1_s150.jpg"


def test_carousel_posts_list_every_photo() -> None:
    info = _photo_info(carousel=True)

    options = build_image_options(info)

    assert [option["label"] for option in options] == ["Image 1", "Image 2"]
    assert [option["_url"] for option in options] == [
        "https://cdn.example/photo1.jpg",
        "https://cdn.example/photo2.jpg",
    ]
    assert [option["_thumbnail"] for option in options] == [
        "https://cdn.example/photo1_s150.jpg",
        "https://cdn.example/photo2_s150.jpg",
    ]


def test_video_posts_expose_a_cover_image(sample_info: dict) -> None:
    options = build_image_options(sample_info)

    assert len(options) == 1
    assert options[0]["label"] == "Cover image"
    assert options[0]["_url"].startswith("https://i.ytimg.com/")


def test_image_post_view_has_photos_and_no_player(sample_info: dict, ffmpeg_enabled: None) -> None:
    view = build_view(_photo_info())

    assert view["media_kind"] == "image"
    assert view["is_image_post"] is True
    assert view["title"] == "Photo by nasa"
    assert view["max_quality"] == "Photo"
    assert view["preview_available"] is False
    assert len(view["image_options"]) == 1
    assert "_url" not in view["image_options"][0]
    # The web Images tab renders this URL in the row thumbnail and carousel.
    assert view["image_options"][0]["thumbnail"] == "https://cdn.example/photo1_s150.jpg"
    assert view["image_options"][0]["preview"] == "https://cdn.example/photo1.jpg"
    assert view["cover_shape_default"] == "square"


def test_cover_shape_auto_follows_the_source_aspect(
    sample_info: dict, progressive_info: dict
) -> None:
    from core import cover

    assert cover.resolve_shape("auto", sample_info) == "landscape"
    assert cover.resolve_shape("auto", progressive_info) == "portrait"
    assert cover.resolve_shape("landscape", progressive_info) == "landscape"
    assert cover.resolve_shape("square", sample_info) == "square"


def test_cover_shape_crops_with_the_expected_ffmpeg_filter(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    from core import config, cover

    seen: dict[str, list[str]] = {}

    class _Result:
        returncode = 0
        stdout = b"\xff\xd8jpeg"
        stderr = b""

    def fake_run(command: list[str], **_kwargs: object) -> _Result:
        seen["command"] = command
        return _Result()

    monkeypatch.setattr(config, "FFMPEG", "ffmpeg")
    monkeypatch.setattr(cover.subprocess, "run", fake_run)

    cover._to_jpeg(b"\xff\xd8source", "landscape")
    command = seen["command"]
    assert command[command.index("-vf") + 1] == "crop=min(iw\\,ih*16/9):min(ih\\,iw*9/16)"

    cover._to_jpeg(b"\xff\xd8source", "portrait")
    command = seen["command"]
    assert command[command.index("-vf") + 1] == "crop=min(iw\\,ih*9/16):min(ih\\,iw*16/9)"

    cover._to_jpeg(b"\xff\xd8source", "square")
    command = seen["command"]
    assert command[command.index("-vf") + 1] == "crop=min(iw\\,ih):min(iw\\,ih)"


def test_plan_audio_records_the_requested_cover_shape(
    sample_info: dict, ffmpeg_enabled: None
) -> None:
    chosen = build_plan(
        sample_info, kind="audio", profile="mp3_320", cover_shape="portrait"
    )
    automatic = build_plan(
        sample_info, kind="audio", profile="mp3_320", cover_shape="auto"
    )

    assert chosen.cover_shape == "portrait"
    assert automatic.cover_shape == "landscape"


def test_plan_image_relays_the_original_file() -> None:
    plan = build_plan(_photo_info(), kind="image", option_id="image-0")

    assert plan.kind == "image"
    assert plan.mode == "image"
    assert plan.filename == "Photo by nasa.jpg"
    assert plan.media_type == "image/jpeg"
    assert plan.stream_url == "https://cdn.example/photo1.jpg"


def test_carousel_plan_numbers_each_photo() -> None:
    plan = build_plan(_photo_info(carousel=True), kind="image", option_id="image-1")

    assert plan.filename == "Post by nasa 2.jpg"
    assert plan.stream_url == "https://cdn.example/photo2.jpg"


def test_plan_image_crops_when_a_shape_is_requested() -> None:
    plan = build_plan(
        _photo_info(), kind="image", option_id="image-0", cover_shape="square"
    )

    assert plan.mode == "image_crop"
    assert plan.cover_shape == "square"
    assert plan.media_type == "image/jpeg"
    assert plan.filename == "Photo by nasa.jpg"
    assert plan.container == "jpg"


def test_cropped_size_matches_the_crop_filters() -> None:
    from core import cover

    assert cover.cropped_size(1280, 720, "auto") == (1280, 720)
    assert cover.cropped_size(1280, 720, "landscape") == (1280, 720)
    assert cover.cropped_size(1280, 720, "portrait") == (404, 720)
    assert cover.cropped_size(1280, 720, "square") == (720, 720)
    assert cover.cropped_size(720, 1280, "landscape") == (720, 404)
    assert cover.cropped_size(0, 0, "square") == (0, 0)


def _sized_photo_info() -> dict:
    info = _photo_info()
    info["thumbnails"] = [
        {"url": "https://cdn.example/photo1_s150.jpg", "width": 150, "height": 150},
        {"url": "https://cdn.example/photo1.jpg", "width": 1600, "height": 900},
    ]
    return info


def test_plan_image_reports_the_cropped_size() -> None:
    plan = build_plan(
        _sized_photo_info(), kind="image", option_id="image-0", cover_shape="square"
    )

    assert plan.size_label == "900×900"
    assert "900×900" in plan.notes[0]


def test_view_lists_the_size_for_every_shape() -> None:
    view = build_view(_sized_photo_info())
    outputs = view["image_options"][0]["outputs"]

    assert outputs["auto"]["label"] == "1600 × 900 JPG · original"
    assert outputs["landscape"]["label"] == "1600 × 900 JPG · cropped"
    assert outputs["portrait"]["label"] == "506 × 900 JPG · cropped"
    assert outputs["square"]["label"] == "900 × 900 JPG · cropped"
    assert outputs["square"]["ext"] == "jpg"


def test_filename_override_keeps_the_planned_extension() -> None:
    image = build_plan(
        _photo_info(),
        kind="image",
        option_id="image-0",
        filename="My favourite photo.mp4",
    )
    assert image.filename == "My favourite photo.jpg"

    renamed = build_plan(
        _photo_info(),
        kind="image",
        option_id="image-0",
        filename="  Custom name.  ",
    )
    assert renamed.filename == "Custom name.jpg"

class _FakeYDL:
    payload: dict = {}
    seen_options: dict = {}

    def __init__(self, options: dict) -> None:
        self.seen_options = dict(options)
        _FakeYDL.seen_options = self.seen_options

    def __enter__(self) -> "_FakeYDL":
        return self

    def __exit__(self, *exc: object) -> bool:
        return False

    def extract_info(self, url: str, download: bool = False) -> dict:
        return self.payload


def test_get_info_accepts_an_image_only_post(monkeypatch: pytest.MonkeyPatch) -> None:
    _FakeYDL.payload = {
        "_type": "video",
        "id": "DBZvBLVppuY",
        "title": "Video by nasa",
        "uploader": "nasa",
        "thumbnails": [{"url": "https://cdn.example/photo1.jpg"}],
        "formats": [],
    }
    monkeypatch.setattr(ytdlp.yt_dlp, "YoutubeDL", _FakeYDL)

    info = get_info("https://www.instagram.com/p/DBZvBLVppuY/", use_cache=False)

    assert _FakeYDL.seen_options["ignore_no_formats_error"] is True
    assert info["_media_kind"] == "image"
    assert info["_platform"] == "instagram"


def test_get_info_keeps_every_carousel_entry(monkeypatch: pytest.MonkeyPatch) -> None:
    _FakeYDL.payload = {
        "_type": "playlist",
        "id": "DFN1xMfPHdK",
        "title": "Video by nasa",
        "entries": [
            {
                "id": "photo1",
                "formats": [],
                "thumbnails": [{"url": "https://cdn.example/photo1.jpg"}],
            },
            {
                "id": "video2",
                "formats": [{"format_id": "18", "ext": "mp4", "vcodec": "h264", "acodec": "aac"}],
                "thumbnails": [{"url": "https://cdn.example/video2.jpg"}],
            },
        ],
    }
    monkeypatch.setattr(ytdlp.yt_dlp, "YoutubeDL", _FakeYDL)

    info = get_info("https://www.instagram.com/p/DFN1xMfPHdK/", use_cache=False)

    assert [entry["id"] for entry in info["_entries"]] == ["photo1", "video2"]
    assert info["id"] == "video2"
    assert info["_media_kind"] == "video"
