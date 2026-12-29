"""Offline tests for the optional Groq lyrics and tag assistance."""

from __future__ import annotations

import json

import pytest

from core import ai_lyrics, config, lyrics

KEY = "gsk-test-key"


@pytest.fixture()
def groq_ready(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(config, "GROQ_API_KEY", KEY)
    monkeypatch.setattr(config, "AI_LYRICS_ENABLED", True)
    monkeypatch.setattr(config, "FFMPEG_OK", True)
    monkeypatch.setattr(config, "FFMPEG", "ffmpeg")
    ai_lyrics.clear_cache()


def test_availability_needs_a_key(monkeypatch: pytest.MonkeyPatch, sample_info: dict) -> None:
    monkeypatch.setattr(config, "GROQ_API_KEY", "")
    status = ai_lyrics.availability(sample_info)

    assert status["lyrics_enabled"] is False
    assert status["tags_enabled"] is False
    assert "GROQ_API_KEY" in status["note"]


def test_availability_rejects_over_ten_minutes(
    groq_ready: None, sample_info: dict
) -> None:
    sample_info["duration"] = 900
    status = ai_lyrics.availability(sample_info)

    assert status["lyrics_enabled"] is False
    assert status["too_long"] is True
    assert status["tags_enabled"] is True


def test_availability_accepts_a_short_music_video(
    groq_ready: None, sample_info: dict
) -> None:
    status = ai_lyrics.availability(sample_info)

    assert status["lyrics_enabled"] is True
    assert status["tags_enabled"] is True
    assert status["max_seconds"] == 600


def test_free_lyrics_skip_groq(
    groq_ready: None, monkeypatch: pytest.MonkeyPatch, sample_info: dict
) -> None:
    sample_info["description"] = (
        "Lyrics:\n"
        "[Verse 1]\n"
        "We're no strangers to love\n"
        "You know the rules and so do I\n"
        "A full commitment's what I'm thinking of\n"
    )

    def fail(*args, **kwargs):
        raise AssertionError("Groq must not be called when the description has lyrics")

    monkeypatch.setattr(ai_lyrics, "_transcribe", fail)
    result, cached = ai_lyrics.resolve(sample_info, {}, 213)

    assert result.source == lyrics.SOURCE_DESCRIPTION
    assert "We're no strangers to love" in result.plain
    assert cached is False
    again, cached = ai_lyrics.resolve(sample_info, {}, 213)
    assert again is result
    assert cached is True


def test_no_ai_outcome_is_not_cached_for_later_ai_use(
    groq_ready: None, sample_info: dict
) -> None:
    first, cached = ai_lyrics.resolve(sample_info, {}, 213, use_ai=False)
    assert first.available is False
    assert cached is False
    assert ai_lyrics.peek(sample_info) is None


def test_resolution_cache_never_keeps_stale_timings(
    groq_ready: None, monkeypatch: pytest.MonkeyPatch, sample_info: dict
) -> None:
    """A cached result must never pin an old, compressed .lrc timeline."""
    timed = lyrics.Result(
        source=lyrics.SOURCE_DESCRIPTION,
        plain="one\ntwo",
        synced="[00:00.00]one\n[00:00.90]two",
    )
    monkeypatch.setattr(ai_lyrics, "_extract", lambda info, tags, duration: timed)

    _first, _cached = ai_lyrics.resolve(sample_info, {}, 213)
    second, cached = ai_lyrics.resolve(sample_info, {}, 213)

    assert cached is True
    assert second.synced == ""
    assert ai_lyrics.peek(sample_info).synced == ""


def test_transcription_becomes_plain_and_timed_lyrics(
    groq_ready: None, monkeypatch: pytest.MonkeyPatch, sample_info: dict
) -> None:
    sample_info["description"] = ""
    segments = [
        {"start": 1.0, "text": "we are no strangers to love"},
        {"start": 4.5, "text": "you know the rules and so do i"},
    ]
    raw = "we are no strangers to love you know the rules and so do i"
    monkeypatch.setattr(
        ai_lyrics, "_transcribe", lambda info, duration: (raw, "en", segments)
    )
    monkeypatch.setattr(
        ai_lyrics,
        "_chat",
        lambda messages: (
            '{"segments": ['
            '{"index": 0, "text": "We are no strangers to love."},'
            '{"index": 1, "text": "You know the rules and so do I."}'
            '], "has_lyrics": true, "language": "en", "warnings": []}'
        ),
    )

    result, _cached = ai_lyrics.resolve(sample_info, {}, 213)

    assert result.source == lyrics.SOURCE_AI_AUDIO
    assert result.plain == "We are no strangers to love.\nYou know the rules and so do I."
    assert result.synced.splitlines()[0] == "[00:01.00]We are no strangers to love."
    assert result.raw == raw
    assert result.formatted == result.plain


def test_formatter_cannot_invent_words(
    groq_ready: None, monkeypatch: pytest.MonkeyPatch, sample_info: dict
) -> None:
    sample_info["description"] = ""
    segments = [{"start": 0.0, "text": "hello darkness my old friend"}]
    raw = "hello darkness my old friend"
    monkeypatch.setattr(
        ai_lyrics, "_transcribe", lambda info, duration: (raw, "en", segments)
    )
    monkeypatch.setattr(
        ai_lyrics,
        "_chat",
        lambda messages: (
            '{"segments": [{"index": 0, "text": '
            '"Hello darkness my old friend, I have come to talk with you again."}], '
            '"has_lyrics": true, "warnings": []}'
        ),
    )

    result, _cached = ai_lyrics.resolve(sample_info, {}, 213)

    assert result.plain == raw
    assert "I have come to talk" not in result.plain


def test_formatter_cannot_drop_words(
    groq_ready: None, monkeypatch: pytest.MonkeyPatch, sample_info: dict
) -> None:
    sample_info["description"] = ""
    segments = [{"start": 0.0, "text": "hello darkness my old friend"}]
    raw = "hello darkness my old friend"
    monkeypatch.setattr(
        ai_lyrics, "_transcribe", lambda info, duration: (raw, "en", segments)
    )
    monkeypatch.setattr(
        ai_lyrics,
        "_chat",
        lambda messages: (
            '{"segments": [{"index": 0, "text": '
            '"Hello darkness, old friend."}], "has_lyrics": true, "warnings": []}'
        ),
    )

    result, _cached = ai_lyrics.resolve(sample_info, {}, 213)

    assert result.plain == raw
    assert "my" in result.plain


def test_description_lyrics_drop_an_english_translation() -> None:
    original = (
        "காதல் என்பது ஒரு பூ\n"
        "அது வாடினாலும் மணம் வீசும்\n"
        "உன் நினைவுகள் என் உயிரில்\n"
        "நீங்காத மழையாகப் பொழியும்"
    )
    translation = (
        "Love is a flower\n"
        "Even when it wilts, its scent lingers\n"
        "Your memories in my life\n"
        "Fall as a rain that never leaves"
    )
    description = f"Lyrics:\n{original}\n\nEnglish Translation:\n{translation}"
    candidate = f"{original}\nEnglish Translation:\n{translation}"

    text = ai_lyrics._verbatim_lyrics(candidate, description)

    assert "காதல்" in text
    assert "Love is a flower" not in text
    assert "English Translation" not in text


def test_verbatim_lyrics_reject_an_english_block_when_original_exists() -> None:
    original = (
        "காதல் என்பது ஒரு பூ\n"
        "அது வாடினாலும் மணம் வீசும்\n"
        "உன் நினைவுகள் என் உயிரில்"
    )
    translation = (
        "Love is a flower\n"
        "Even when it wilts, its scent lingers\n"
        "Your memories in my life"
    )
    description = f"பாடல் வரிகள்:\n{original}\n\nEnglish meaning:\n{translation}"

    assert ai_lyrics._verbatim_lyrics(translation, description) == ""


def test_formatter_cannot_translate_a_line(
    groq_ready: None, monkeypatch: pytest.MonkeyPatch, sample_info: dict
) -> None:
    sample_info["description"] = ""
    segment = "nous ne sommes pas des étrangers à l'amour"
    segments = [{"start": 0.0, "text": segment}]
    monkeypatch.setattr(
        ai_lyrics, "_transcribe", lambda info, duration: (segment, "fr", segments)
    )
    monkeypatch.setattr(
        ai_lyrics,
        "_chat",
        lambda messages: (
            '{"segments": [{"index": 0, "text": '
            '"we are not strangers to love"}], "has_lyrics": true, '
            '"language": "en", "warnings": []}'
        ),
    )

    result, _cached = ai_lyrics.resolve(sample_info, {}, 213)

    assert result.plain == segment
    assert "strangers to love" not in result.plain


def test_non_latin_lyrics_are_romanized_for_a_sidecar(
    groq_ready: None, monkeypatch: pytest.MonkeyPatch
) -> None:
    original = "காதல் என்பது ஒரு பூ\nஅது வாடினாலும் மணம் வீசும்"
    result = lyrics.Result(
        source=lyrics.SOURCE_LRCLIB,
        plain=original,
        synced=(
            "[00:01.00]காதல் என்பது ஒரு பூ\n"
            "[00:05.00]அது வாடினாலும் மணம் வீசும்"
        ),
        language="ta",
    )
    calls: list[tuple[str, str]] = []
    mapping = {
        "காதல் என்பது ஒரு பூ": "kaadhal enbadhu oru poo",
        "அது வாடினாலும் மணம் வீசும்": "athu vaadinaalum manam veesum",
    }

    def aksharamukha(source: str, text: str) -> str:
        calls.append((source, text))
        return "\n".join(mapping[line] for line in text.split("\n"))

    monkeypatch.setattr(ai_lyrics, "_aksharamukha", aksharamukha)
    monkeypatch.setattr(
        ai_lyrics,
        "_chat",
        lambda *args, **kwargs: (_ for _ in ()).throw(
            AssertionError("Groq must not be called for transliteration")
        ),
    )

    romanized = ai_lyrics.romanize(result)

    assert romanized.plain == (
        "kaadhal enbadhu oru poo\nathu vaadinaalum manam veesum"
    )
    assert romanized.synced.splitlines() == [
        "[00:01.00]kaadhal enbadhu oru poo",
        "[00:05.00]athu vaadinaalum manam veesum",
    ]
    # The words are read, not translated, and the shared cache keeps the
    # original script so an embedded copy is unaffected.
    assert result.plain == original
    # Each lyric line is transliterated on its own. The timed lines were built
    # from the same text, so the plain answer also serves the synced copy.
    assert calls == [
        ("Tamil", "காதல் என்பது ஒரு பூ"),
        ("Tamil", "அது வாடினாலும் மணம் வீசும்"),
    ]


def test_mixed_lyrics_romanize_even_when_non_latin_share_is_low(
    groq_ready: None, monkeypatch: pytest.MonkeyPatch
) -> None:
    english = [
        "You're my hangova",
        "Just one more look and I'll lose my soul",
        "Every little move got me off beat",
        "One touch baby and I ain't the same",
        "Slow hands warm in the backseat heat",
        "Dancing in the moonlight till the morning comes",
    ]
    tamil = [
        "மெளன ராகங்கள் பேசுதே, உனது சுவாசங்கள் சேருதே",
        "நிலவின் சாரலில் இரவு நீளுதே",
    ]
    romanized_tamil = [
        "melana rakankal pechuthe, unathu chuvachankal cheruthe",
        "nilavin charalil iravu niluthe",
    ]
    lines = english + tamil
    result = lyrics.Result(
        source=lyrics.SOURCE_LRCLIB,
        plain="\n".join(lines),
        synced="\n".join(
            f"[00:{index:02d}.00]{line}" for index, line in enumerate(lines, 1)
        ),
    )
    calls: list[tuple[str, str]] = []

    def aksharamukha(source: str, text: str) -> str:
        calls.append((source, text))
        mapping = dict(zip(tamil, romanized_tamil))
        return "\n".join(mapping[line] for line in text.split("\n"))

    monkeypatch.setattr(ai_lyrics, "_aksharamukha", aksharamukha)

    romanized = ai_lyrics.romanize(result)

    assert romanized.plain == "\n".join(english + romanized_tamil)
    expected_synced = english + romanized_tamil
    assert romanized.synced.splitlines() == [
        f"[00:{index:02d}.00]{line}"
        for index, line in enumerate(expected_synced, 1)
    ]
    assert calls == [("Tamil", tamil[0]), ("Tamil", tamil[1])]


def test_latin_lyrics_are_never_sent_to_aksharamukha(
    groq_ready: None, monkeypatch: pytest.MonkeyPatch
) -> None:
    result = lyrics.Result(
        source=lyrics.SOURCE_LRCLIB,
        plain="nous ne sommes pas des étrangers à l'amour",
    )

    def fail(*args, **kwargs):
        raise AssertionError("Latin-script lyrics must not be transliterated")

    monkeypatch.setattr(ai_lyrics, "_transliterate_lines", fail)

    assert ai_lyrics.romanize(result) is result


def test_failed_romanization_keeps_the_original_script(
    groq_ready: None, monkeypatch: pytest.MonkeyPatch
) -> None:
    result = lyrics.Result(
        source=lyrics.SOURCE_LRCLIB,
        plain="காதல் என்பது ஒரு பூ\nஅது வாடினாலும் மணம் வீசும்",
        synced="[00:01.00]காதல் என்பது ஒரு பூ",
    )

    monkeypatch.setattr(ai_lyrics, "_aksharamukha", lambda source, text: None)

    assert ai_lyrics.romanize(result) is result


def test_romanization_works_without_a_groq_key(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setattr(config, "GROQ_API_KEY", "")
    monkeypatch.setattr(config, "AI_LYRICS_ENABLED", False)
    result = lyrics.Result(
        source=lyrics.SOURCE_LRCLIB,
        plain="காதல் என்பது ஒரு பூ\nஅது வாடினாலும் மணம் வீசும்",
    )
    mapping = {
        "காதல் என்பது ஒரு பூ": "kaadhal enbadhu oru poo",
        "அது வாடினாலும் மணம் வீசும்": "athu vaadinaalum manam veesum",
    }
    monkeypatch.setattr(
        ai_lyrics,
        "_aksharamukha",
        lambda source, text: "\n".join(mapping[line] for line in text.split("\n")),
    )

    romanized = ai_lyrics.romanize(result)

    assert romanized.plain == (
        "kaadhal enbadhu oru poo\nathu vaadinaalum manam veesum"
    )


def test_romanization_rejects_a_mismatched_line_count(
    groq_ready: None, monkeypatch: pytest.MonkeyPatch
) -> None:
    result = lyrics.Result(
        source=lyrics.SOURCE_LRCLIB,
        plain="காதல் என்பது ஒரு பூ\nஅது வாடினாலும் மணம் வீசும்",
    )
    monkeypatch.setattr(
        ai_lyrics,
        "_aksharamukha",
        lambda source, text: "kaadhal enbadhu oru poo\nathu vaadinaalum manam veesum",
    )

    assert ai_lyrics.romanize(result) is result


def test_romanization_rejects_an_english_translation(
    groq_ready: None, monkeypatch: pytest.MonkeyPatch
) -> None:
    result = lyrics.Result(
        source=lyrics.SOURCE_LRCLIB,
        plain=(
            "காதல் என்பது ஒரு பூ\n"
            "அது வாடினாலும் மணம் வீசும்\n"
            "உன் நினைவுகள் என் உயிரில்\n"
            "நீங்காத மழையாகப் பொழியும்"
        ),
    )
    translation = [
        "Love is a flower",
        "Even when it wilts the scent is in the air",
        "Your memories are in my life",
        "They fall like a rain that never leaves",
    ]
    mapping = dict(zip(result.plain.splitlines(), translation))
    monkeypatch.setattr(
        ai_lyrics,
        "_aksharamukha",
        lambda source, text: mapping[text],
    )

    assert ai_lyrics.romanize(result) is result


def test_romanization_rejects_a_lone_translated_word(
    groq_ready: None, monkeypatch: pytest.MonkeyPatch
) -> None:
    # A one-word line used to slip past the function-word check: "book" has no
    # stopwords, but it is still the meaning of പുസ്തകം instead of its sound.
    result = lyrics.Result(
        source=lyrics.SOURCE_LRCLIB,
        plain="എന്റെ പുസ്തകം\nനിന്റെ പുസ്തകം",
    )
    mapping = {
        "എന്റെ പുസ്തകം": "my book",
        "നിന്റെ പുസ്തകം": "your book",
    }
    monkeypatch.setattr(
        ai_lyrics,
        "_aksharamukha",
        lambda source, text: mapping[text],
    )

    assert ai_lyrics.romanize(result) is result


def test_long_lyrics_are_romanized_line_by_line(
    groq_ready: None, monkeypatch: pytest.MonkeyPatch
) -> None:
    result = lyrics.Result(
        source=lyrics.SOURCE_LRCLIB,
        plain="\n".join(f"காதல் வரி {index}" for index in range(1, 46)),
    )
    calls: list[str] = []

    def aksharamukha(source: str, text: str) -> str:
        calls.append(text)
        index = text.rsplit(" ", 1)[1]
        return f"kaadhal vari {index}"

    monkeypatch.setattr(ai_lyrics, "_aksharamukha", aksharamukha)

    romanized = ai_lyrics.romanize(result)

    assert len(calls) == 45
    assert calls[0] == "காதல் வரி 1"
    assert calls[-1] == "காதல் வரி 45"
    assert romanized.plain.splitlines()[-1] == "kaadhal vari 45"


def test_bad_synced_romanization_falls_back_to_untimed_phonetics(
    groq_ready: None, monkeypatch: pytest.MonkeyPatch
) -> None:
    result = lyrics.Result(
        source=lyrics.SOURCE_LRCLIB,
        plain="காதல் என்பது ஒரு பூ\nஅது வாடினாலும் மணம் வீசும்",
        synced="[00:01.00]முதல் வரி\n[00:05.00]இரண்டாம் வரி",
    )
    mapping = {
        "காதல் என்பது ஒரு பூ": "kaadhal enbadhu oru poo",
        "அது வாடினாலும் மணம் வீசும்": "athu vaadinaalum manam veesum",
        # The timed block is different text; make the service translate it.
        "முதல் வரி": "The first line",
        "இரண்டாம் வரி": "And the second line",
    }

    def aksharamukha(source: str, text: str) -> str:
        return mapping[text]

    monkeypatch.setattr(ai_lyrics, "_aksharamukha", aksharamukha)

    romanized = ai_lyrics.romanize(result)

    assert romanized.plain == (
        "kaadhal enbadhu oru poo\nathu vaadinaalum manam veesum"
    )
    assert romanized.synced == ""


def test_blank_lines_are_not_sent_to_aksharamukha(
    groq_ready: None, monkeypatch: pytest.MonkeyPatch
) -> None:
    result = lyrics.Result(
        source=lyrics.SOURCE_DESCRIPTION,
        plain=(
            "காதல் என்பது ஒரு பூ\n"
            "\n"
            "அது வாடினாலும் மணம் வீசும்\n"
            "\n"
            "உன் நினைவுகள் என் உயிரில்"
        ),
    )
    seen: list[str] = []
    mapping = {
        "காதல் என்பது ஒரு பூ": "kaadhal enbadhu oru poo",
        "அது வாடினாலும் மணம் வீசும்": "athu vaadinaalum manam veesum",
        "உன் நினைவுகள் என் உயிரில்": "un ninaivugal en uyiril",
    }

    def aksharamukha(source: str, text: str) -> str:
        seen.append(text)
        return mapping[text]

    monkeypatch.setattr(ai_lyrics, "_aksharamukha", aksharamukha)

    romanized = ai_lyrics.romanize(result)

    assert seen == [
        "காதல் என்பது ஒரு பூ",
        "அது வாடினாலும் மணம் வீசும்",
        "உன் நினைவுகள் என் உயிரில்",
    ]
    assert romanized.plain.splitlines() == [
        "kaadhal enbadhu oru poo",
        "",
        "athu vaadinaalum manam veesum",
        "",
        "un ninaivugal en uyiril",
    ]


def test_description_prompt_asks_for_original_language_only(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    captured: list[dict[str, str]] = []

    def chat(messages: list[dict[str, str]]) -> str:
        captured.extend(messages)
        return "{}"

    monkeypatch.setattr(ai_lyrics, "_chat", chat)

    ai_lyrics._interpret_description(
        "Lyrics:\nகாதல் என்பது ஒரு பூ",
        title="Hangova",
        artist="Sun TV",
    )

    system = captured[0]["content"]
    assert "Keep lyrics in their original language." in system
    assert "romanization" not in system.lower()
    assert "transliteration" not in system.lower()
    assert "translation" not in system.lower()


def test_script_detection_maps_indic_languages() -> None:
    assert ai_lyrics._dominant_script_source("పుస్తకం") == "Telugu"
    assert ai_lyrics._dominant_script_source("காதல்") == "Tamil"
    assert ai_lyrics._dominant_script_source("हिंदी") == "Devanagari"
    assert ai_lyrics._dominant_script_source("മലയാളം") == "Malayalam"
    assert ai_lyrics._dominant_script_source("ಕನ್ನಡ") == "Kannada"
    assert ai_lyrics._dominant_script_source("বাংলা") == "Bengali"
    assert ai_lyrics._dominant_script_source("Latin text only") is None


def test_synchronize_borrows_whisper_timings_for_the_same_lines(
    groq_ready: None, monkeypatch: pytest.MonkeyPatch, sample_info: dict
) -> None:
    result = lyrics.Result(
        source=lyrics.SOURCE_DESCRIPTION,
        plain="காதல் என்பது ஒரு பூ\nஅது வாடினாலும் மணம் வீசும்",
    )
    segments = [
        {"start": 1.0, "text": "காதல் என்பது ஒரு பூ"},
        {"start": 5.0, "text": "அது வாடினாலும் மணம் வீசும்"},
    ]
    monkeypatch.setattr(
        ai_lyrics, "_transcribe", lambda info, duration: ("raw", "ta", segments)
    )

    synced = ai_lyrics.synchronize(result, sample_info, 213)

    assert synced.plain == result.plain
    assert synced.synced.splitlines() == [
        "[00:01.00]காதல் என்பது ஒரு பூ",
        "[00:05.00]அது வாடினாலும் மணம் வீசும்",
    ]


def test_synchronize_keeps_description_text_when_line_counts_differ(
    groq_ready: None, monkeypatch: pytest.MonkeyPatch, sample_info: dict
) -> None:
    result = lyrics.Result(
        source=lyrics.SOURCE_DESCRIPTION,
        plain="line one\nline two\nline three\nline four",
    )
    segments = [
        {"start": 1.0, "text": "something whispered"},
        {"start": 5.0, "text": "another phrase"},
    ]
    monkeypatch.setattr(
        ai_lyrics, "_transcribe", lambda info, duration: ("raw", "en", segments)
    )

    synced = ai_lyrics.synchronize(result, sample_info, 213)

    assert synced.plain == result.plain
    assert "something whispered" not in synced.synced
    assert synced.synced.splitlines() == [
        "[00:01.00]line one",
        "[00:02.33]line two",
        "[00:03.67]line three",
        "[00:05.00]line four",
    ]


def test_synchronize_keeps_timed_lyrics_untouched(
    groq_ready: None, monkeypatch: pytest.MonkeyPatch, sample_info: dict
) -> None:
    result = lyrics.Result(
        source=lyrics.SOURCE_LRCLIB,
        plain="one\ntwo",
        synced="[00:01.00]one\n[00:05.00]two",
    )

    def fail(*args, **kwargs):
        raise AssertionError("timed lyrics must not be transcribed again")

    monkeypatch.setattr(ai_lyrics, "_transcribe", fail)

    assert ai_lyrics.synchronize(result, sample_info, 213) is result


def test_no_vocals_is_cached_as_a_negative_result(
    groq_ready: None, monkeypatch: pytest.MonkeyPatch, sample_info: dict
) -> None:
    sample_info["description"] = ""
    calls = {"count": 0}

    def transcribe(info, duration):
        calls["count"] += 1
        return "", "en", []

    monkeypatch.setattr(ai_lyrics, "_transcribe", transcribe)

    first, _cached = ai_lyrics.resolve(sample_info, {}, 213)
    second, cached = ai_lyrics.resolve(sample_info, {}, 213)

    assert first.source == lyrics.SOURCE_AI_NO_VOCALS
    assert second.source == lyrics.SOURCE_AI_NO_VOCALS
    assert cached is True
    assert calls["count"] == 1


def test_too_long_never_calls_transcription(
    groq_ready: None, monkeypatch: pytest.MonkeyPatch, sample_info: dict
) -> None:
    sample_info["description"] = ""
    sample_info["duration"] = 601

    def fail(*args, **kwargs):
        raise AssertionError("transcription must not start for a long video")

    monkeypatch.setattr(ai_lyrics, "_transcribe", fail)
    result, _cached = ai_lyrics.resolve(sample_info, {}, 601)

    assert result.source == lyrics.SOURCE_AI_TOO_LONG


def test_verbatim_lyrics_are_checked_against_the_description() -> None:
    description = (
        "Verse one line\nVerse two line\nVerse three line\nVerse four line"
    )

    assert ai_lyrics._verbatim_lyrics(
        "Verse one line\nVerse two line\nVerse three line\nVerse four line",
        description,
    )
    assert (
        ai_lyrics._verbatim_lyrics(
            "Verse one line\nInvented line that is not there", description
        )
        == ""
    )
    # Even one invented line out of five is rejected.
    assert (
        ai_lyrics._verbatim_lyrics(
            "Verse one line\nVerse two line\nVerse three line\nVerse four line\n"
            "One more invented line",
            description,
        )
        == ""
    )


def test_supported_tags_require_description_evidence() -> None:
    description = (
        "Album: Whenever You Need Somebody\n"
        "Released in 1987\n"
        "Track: 3\n"
        "Synth-pop anthem\n"
        "ISRC: USABC1234567\n"
    )
    values = {
        "album": "Whenever You Need Somebody",
        "year": "1987",
        "genre": "Synth-pop",
        "track": "3",
        "publisher": "Definitely Real Records",
        "isrc": "USABC1234567",
    }

    tags = ai_lyrics._supported_tags(
        values, description, {"genre"}
    )

    assert tags["album"] == "Whenever You Need Somebody"
    assert tags["year"] == "1987"
    assert tags["genre"] == "Synth-pop"
    assert tags["track"] == "3"
    assert tags["isrc"] == "USABC1234567"
    assert "publisher" not in tags


def test_enrich_tags_returns_every_supported_description_fact(
    groq_ready: None, monkeypatch: pytest.MonkeyPatch, sample_info: dict
) -> None:
    monkeypatch.setattr(
        ai_lyrics,
        "_description_data",
        lambda info: {
            "tags": {
                "title": "Kaadhal Kaditham",
                "artist": "Unni Menon",
                "album": "Jodi",
                "composer": "A.R. Rahman",
                "year": "1999",
                "publisher": "Sony Music",
                "copyright": "1999 Sony Music",
                "genre": "Film",
            },
            "inferred_tags": ["genre"],
            "warnings": [],
        },
    )

    values, details, warnings = ai_lyrics.enrich_tags(
        sample_info, {"album": "User album", "title": "Video title"}
    )

    # The description is authoritative: a stale video title and album are
    # replaced by the song name and movie/album.
    assert values["title"] == "Kaadhal Kaditham"
    assert values["album"] == "Jodi"
    assert values["composer"] == "A.R. Rahman"
    assert values["artist"] == "Unni Menon"
    assert values["year"] == "1999"
    assert values["publisher"] == "Sony Music"
    assert values["copyright"] == "1999 Sony Music"
    assert values["genre"] == "Film"
    assert details["genre"]["inferred"] is True
    assert warnings == []


def test_tag_fields_include_the_song_name_and_artist() -> None:
    assert "title" in ai_lyrics._TAG_FIELDS
    assert "artist" in ai_lyrics._TAG_FIELDS
    assert "album" in ai_lyrics._TAG_FIELDS
    assert "composer" in ai_lyrics._TAG_FIELDS
    assert "publisher" in ai_lyrics._TAG_FIELDS
    assert "copyright" in ai_lyrics._TAG_FIELDS
    assert "year" in ai_lyrics._TAG_FIELDS


def test_lrc_timestamp_uses_two_centisecond_digits() -> None:
    assert ai_lyrics._lrc_timestamp(0) == "[00:00.00]"
    assert ai_lyrics._lrc_timestamp(61.234) == "[01:01.23]"


def test_payload_keeps_raw_and_formatted_transcripts() -> None:
    result = lyrics.Result(
        source=lyrics.SOURCE_AI_AUDIO,
        plain="Formatted line",
        synced="[00:01.00]Formatted line",
        raw="formatted line",
        formatted="Formatted line",
        language="en",
        warnings=("Check the spelling.",),
    )

    data = ai_lyrics.payload(result, cached=True)

    assert data["available"] is True
    assert data["synchronized"] is True
    assert data["raw_transcript"] == "formatted line"
    assert data["formatted_transcript"] == "Formatted line"
    assert data["cached"] is True
    assert data["warnings"] == ["Check the spelling."]
