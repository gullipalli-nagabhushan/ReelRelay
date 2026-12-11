"""Subtitle track selection and caption conversion (offline)."""

from __future__ import annotations

import json

from core import subtitles


VTT = """WEBVTT
Kind: captions
Language: en

NOTE this is ignored

00:00:01.000 --> 00:00:03.500
Hello &amp; welcome

00:00:04.000 --> 00:00:06.250 align:start
<v Speaker>Second <b>line</b></v>

00:00:07.000 --> 00:00:09.000
Second line
"""

SRT = """1
00:00:01,000 --> 00:00:03,500
Hello

2
00:00:04,000 --> 00:00:06,250
World
"""


def _info() -> dict:
    return {
        "subtitles": {
            "de": [{"ext": "vtt", "url": "https://example.test/de.vtt"}],
            "en": [
                {"ext": "json3", "url": "https://example.test/en.json3"},
                {"ext": "vtt", "url": "https://example.test/en.vtt"},
            ],
        },
        "automatic_captions": {
            "en": [{"ext": "vtt", "url": "https://example.test/en-auto.vtt"}],
            "fr": [{"ext": "vtt", "url": "https://example.test/fr-auto.vtt"}],
            "live_chat": [{"ext": "json", "url": "https://example.test/chat.json"}],
        },
        "http_headers": {"User-Agent": "test-agent"},
    }


def test_available_prefers_manual_and_drops_duplicates() -> None:
    options = subtitles.available(_info())

    codes = [option["code"] for option in options]
    assert codes[0] == "en"
    assert "de" in codes
    assert "fr" in codes
    assert "live_chat" not in codes
    assert len(codes) == len(set(codes))

    english = [option for option in options if option["code"] == "en"]
    assert english == [{"code": "en", "name": "English", "automatic": False}]
    french = next(option for option in options if option["code"] == "fr")
    assert french["automatic"] is True


def test_find_track_prefers_manual_vtt_and_honours_language() -> None:
    track = subtitles.find_track(_info())
    assert track is not None
    assert track.code == "en"
    assert track.ext == "vtt"
    assert track.url == "https://example.test/en.vtt"
    assert track.automatic is False

    german = subtitles.find_track(_info(), "de")
    assert german is not None
    assert german.url == "https://example.test/de.vtt"

    # A regional code resolves to its base language.
    assert subtitles.find_track(_info(), "fr-CA") is not None


def test_find_track_returns_none_for_missing_language() -> None:
    assert subtitles.find_track(_info(), "ja") is None
    assert subtitles.find_track({}, "en") is None


def test_facebook_caption_codes_reduce_to_the_language() -> None:
    info = {
        "automatic_captions": {
            "hi_FB": [{"ext": "srt", "url": "https://example.test/hi.srt"}],
        }
    }

    options = subtitles.available(info)
    assert options == [{"code": "hi", "name": "Hindi", "automatic": True}]

    track = subtitles.find_track(info, "hi")
    assert track is not None
    assert track.code == "hi"
    assert track.name == "Hindi"
    assert track.ext == "srt"
    assert track.automatic is True


def test_srt_from_vtt_strips_markup_and_duplicate_rollups() -> None:
    srt = subtitles.srt_from_vtt(VTT)

    assert srt.startswith("1\n00:00:01,000 --> 00:00:03,500\nHello & welcome\n")
    assert "Second line" in srt
    assert "<v" not in srt
    assert "<b>" not in srt
    # The rolling repeat of "Second line" is dropped.
    assert srt.count("Second line") == 1
    assert srt.endswith("\n")


def test_srt_from_json3_converts_events() -> None:
    payload = {
        "events": [
            {"tStartMs": 0, "dDurationMs": 1500, "segs": [{"utf8": "Hi"}]},
            {
                "tStartMs": 2000,
                "segs": [{"utf8": "There\n"}, {"utf8": "friend"}],
            },
            {"tStartMs": 5000, "segs": [{"utf8": "\n"}]},
        ]
    }

    srt = subtitles.srt_from_json3(json.dumps(payload))

    assert "00:00:00,000 --> 00:00:01,500\nHi" in srt
    assert "00:00:02,000 --> 00:00:04,000\nThere\nfriend" in srt
    assert srt.count("-->") == 2


def test_srt_from_json3_ignores_broken_payloads() -> None:
    assert subtitles.srt_from_json3("not json") == ""
    assert subtitles.srt_from_json3("{") == ""
    assert subtitles.srt_from_json3('{"events": []}') == ""


def test_to_srt_passes_srt_through_and_converts_vtt() -> None:
    assert subtitles.to_srt(SRT.encode(), "srt") == SRT
    converted = subtitles.to_srt(VTT.encode(), "vtt")
    assert "00:00:01,000 --> 00:00:03,500" in converted


def test_to_vtt_from_srt_and_vtt_passthrough() -> None:
    from_srt = subtitles.to_vtt(SRT.encode(), "srt")
    assert from_srt.startswith("WEBVTT\n\n")
    assert "00:00:01.000 --> 00:00:03.500" in from_srt
    assert "00:00:01,000" not in from_srt

    # A WebVTT source is relayed unchanged: its entities and cue tags are valid.
    passthrough = subtitles.to_vtt(VTT.encode(), "vtt")
    assert passthrough.startswith("WEBVTT")
    assert "Hello &amp; welcome" in passthrough
    assert passthrough.count("WEBVTT") == 1


def test_empty_payloads_stay_empty() -> None:
    assert subtitles.to_srt(b"   ", "vtt") == ""
    assert subtitles.to_vtt(b"", "srt") == ""
