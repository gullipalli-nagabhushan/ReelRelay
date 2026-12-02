"""YouTube community posts: URL handling and attachment extraction."""

from __future__ import annotations

import json

import pytest

from core import ytdlp

POST_ID = "UgkxW21ZwTK2dcyqloP11ljVXGBCLnHW4I5g"
POST_URL = f"https://www.youtube.com/post/{POST_ID}"


def _post_html(
    *,
    images: list[dict] | None = None,
    video_id: str | None = None,
    text: str = "A post with photos",
    author: str = "Test channel",
) -> str:
    attachment: dict = {}
    if images:
        attachment["postMultiImageRenderer"] = {
            "images": [
                {"backstageImageRenderer": {"image": {"thumbnails": image}}}
                for image in images
            ]
        }
    elif video_id:
        attachment["videoRenderer"] = {"videoId": video_id}

    post = {
        "postId": POST_ID,
        "authorText": {"runs": [{"text": author}]},
        "contentText": {"runs": [{"text": text}]},
        "backstageAttachment": attachment,
    }
    data = {
        "contents": {
            "twoColumnBrowseResultsRenderer": {
                "tabs": [
                    {
                        "tabRenderer": {
                            "content": {
                                "sectionListRenderer": {
                                    "contents": [
                                        {
                                            "itemSectionRenderer": {
                                                "contents": [
                                                    {
                                                        "backstagePostThreadRenderer": {
                                                            "post": {
                                                                "backstagePostRenderer": post
                                                            }
                                                        }
                                                    }
                                                ]
                                            }
                                        }
                                    ]
                                }
                            }
                        }
                    }
                ]
            }
        }
    }
    return (
        "<html><script>var ytInitialData = "
        + json.dumps(data)
        + ";</script></html>"
    )


def test_youtube_post_urls_are_supported() -> None:
    assert ytdlp.detect_platform(POST_URL) == "youtube"
    assert ytdlp.detect_platform(POST_URL + "?si=tracking") == "youtube"
    assert ytdlp.is_valid_url(POST_URL) is True
    assert ytdlp.extract_video_id(POST_URL) is None

    source = ytdlp.resolve_source(POST_URL + "?si=tracking")
    assert source.platform == "youtube"
    assert source.post_id == POST_ID
    assert source.url == POST_URL
    assert source.video_id is None


def test_multi_image_post_becomes_an_image_catalogue(monkeypatch: pytest.MonkeyPatch) -> None:
    html = _post_html(
        images=[
            [
                {
                    "url": "https://yt3.ggpht.com/first=s640-c-fcrop64=1,abc-rw",
                    "width": 640,
                    "height": 640,
                },
                {
                    "url": "https://yt3.ggpht.com/first=s1080-c-fcrop64=1,abc-rw",
                    "width": 1080,
                    "height": 1080,
                },
            ],
            [
                {
                    "url": "//yt3.ggpht.com/second=s512",
                    "width": 512,
                    "height": 512,
                }
            ],
        ]
    )
    monkeypatch.setattr(ytdlp, "_fetch_youtube_post_html", lambda url: html)

    info = ytdlp.get_info(POST_URL, use_cache=False)

    assert info["_media_kind"] == "image"
    assert info["_platform"] == "youtube"
    assert info["_source_url"] == POST_URL
    assert len(info["_entries"]) == 2

    options = ytdlp.build_image_options(info)
    assert [option["label"] for option in options] == ["Image 1", "Image 2"]
    # The page only has square crops, so the original upload is reported as
    # "Original size" rather than the crop's dimensions.
    assert options[0]["width"] == 0
    assert options[0]["size_label"] == "Original size"
    assert options[0]["_url"] == "https://yt3.ggpht.com/first=s0"
    assert options[1]["_url"] == "https://yt3.ggpht.com/second=s0"

    view = ytdlp.build_view(info)
    assert view["image_count"] == 2
    assert view["is_image_post"] is True
    assert view["preview_available"] is False
    assert view["title"] == "A post with photos"


def test_video_post_reuses_the_video_extractor(monkeypatch: pytest.MonkeyPatch) -> None:
    html = _post_html(video_id="dQw4w9WgXcQ")
    monkeypatch.setattr(ytdlp, "_fetch_youtube_post_html", lambda url: html)

    calls: list[str] = []
    real_get_info = ytdlp.get_info

    def fake_get_info(url: str, *, use_cache: bool = True) -> dict:
        if url.startswith("https://www.youtube.com/watch"):
            calls.append(url)
            return {
                "id": "dQw4w9WgXcQ",
                "title": "Attached video",
                "formats": [{"format_id": "18"}],
                "webpage_url": url,
                "_video_id": "dQw4w9WgXcQ",
                "_platform": "youtube",
                "_source_url": url,
                "_media_kind": "video",
            }
        return real_get_info(url, use_cache=use_cache)

    monkeypatch.setattr(ytdlp, "get_info", fake_get_info)

    info = ytdlp.get_info(POST_URL, use_cache=False)

    assert calls == ["https://www.youtube.com/watch?v=dQw4w9WgXcQ"]
    assert info["_media_kind"] == "video"
    assert info["_source_url"] == POST_URL
    assert info["webpage_url"] == "https://www.youtube.com/watch?v=dQw4w9WgXcQ"


def test_post_without_media_has_a_clear_error(monkeypatch: pytest.MonkeyPatch) -> None:
    html = _post_html()
    monkeypatch.setattr(ytdlp, "_fetch_youtube_post_html", lambda url: html)

    with pytest.raises(ytdlp.ExtractionError, match="no photo or video"):
        ytdlp.get_info(POST_URL, use_cache=False)
