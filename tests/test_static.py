"""Static asset caching: versioned URLs instead of conditional 304 round trips."""

from __future__ import annotations

import mimetypes
import re

import pytest
from fastapi.testclient import TestClient

import main
from core import config


@pytest.fixture()
def client() -> TestClient:
    with TestClient(main.app) as test_client:
        yield test_client


def test_home_page_links_versioned_assets(client: TestClient) -> None:
    response = client.get("/")

    assert response.status_code == 200
    assert response.headers["content-type"].startswith("text/html")
    assert response.headers["cache-control"] == "no-store"
    for name in ("css/style.css", "js/main.js", "img/reelrelay.svg", "img/reelrelay.ico"):
        assert re.search(
            rf"/static/{re.escape(name)}\?v=[0-9a-f]+",
            response.text,
        ), name


def test_versioned_asset_is_immutable(client: TestClient) -> None:
    response = client.get(main.static_url("/js/main.js"))

    assert response.status_code == 200
    assert response.headers["cache-control"] == "public, max-age=31536000, immutable"
    assert response.headers["content-type"].startswith("text/javascript")


def test_script_and_style_types_do_not_depend_on_the_host() -> None:
    # Windows reads .js from the registry, where it may be text/plain. With
    # nosniff that makes browsers block the file, so the app pins both types.
    assert mimetypes.types_map[".js"] == "text/javascript"
    assert mimetypes.types_map[".css"] == "text/css"


def test_unversioned_asset_still_revalidates(client: TestClient) -> None:
    response = client.get("/static/js/main.js")

    assert response.status_code == 200
    assert response.headers["cache-control"] == "no-cache"


def test_token_changes_when_the_content_changes(tmp_path, monkeypatch) -> None:
    asset = tmp_path / "static" / "css" / "style.css"
    asset.parent.mkdir(parents=True)
    asset.write_text("body { color: red; }", encoding="utf-8")
    monkeypatch.setattr(main, "BASE_DIR", tmp_path)

    before = main.static_url("/css/style.css")
    assert before.startswith("/static/css/style.css?v=")

    # Same length, so a size-based or coarse-timestamp token would miss it.
    asset.write_text("body { color: tan; }", encoding="utf-8")
    after = main.static_url("/css/style.css")

    assert before != after


def test_missing_asset_falls_back_to_the_app_version(monkeypatch) -> None:
    monkeypatch.setattr(main, "BASE_DIR", main.BASE_DIR / "does-not-exist")

    assert main.static_url("/js/gone.js").endswith(f"?v={config.APP_VERSION}")


def test_home_hint_mentions_playlists(client: TestClient) -> None:
    body = client.get("/").text

    assert "Video, Short, Reel or playlist link" in body


def test_inline_status_tag_styles_exist() -> None:
    source = (main.BASE_DIR / "static" / "css" / "style.css").read_text(
        encoding="utf-8"
    )

    for marker in (
        ".field-tag",
        ".field-tag.is-found",
        ".field-tag.is-missing",
        ".field-tag.is-checking",
        ".filled-tags",
    ):
        assert marker in source


def test_main_js_exports_playlist_detection() -> None:
    source = (main.BASE_DIR / "static" / "js" / "main.js").read_text(encoding="utf-8")

    assert "function isPlaylistUrl" in source
    assert "isPlaylistUrl," in source
    assert "rawQueryHasList" in source
    assert "if (isPlaylistUrl(value)) return 'playlist';" in source


def test_main_js_exports_copy_with_a_legacy_clipboard_fallback() -> None:
    source = (main.BASE_DIR / "static" / "js" / "main.js").read_text(encoding="utf-8")

    assert "async function copyText" in source
    assert "navigator.clipboard" in source
    assert "window.isSecureContext" in source
    assert "document.execCommand('copy')" in source
    # The temporary textarea must be removed even when execCommand throws.
    assert "let area = null;" in source
    assert "finally {" in source
    assert "removeChild(area)" in source
    assert "copyText" in source.split("window.ReelRelay = {", 1)[1]


def test_preview_share_actions_fall_back_cleanly() -> None:
    template = (main.BASE_DIR / "templates" / "preview.html").read_text(encoding="utf-8")

    assert 'class="media-actions"' in template
    assert 'class="player-fallback-actions"' in template
    assert "js-copy-link" in template
    assert "js-share-link" in template
    assert "navigator.share" in template
    assert "AbortError" in template
    assert "window.ReelRelay.copyText(url)" in template
    assert "Link copied to clipboard." in template
    assert "Link copied - paste it in any app to share." in template
    assert "Sharing is not available in this browser." in template
    # The player fallback offers the same copy/share/open actions as the header.
    fallback = template.split('class="player-fallback-actions"', 1)[1]
    fallback = fallback.split("</div>", 1)[0]
    for marker in ("js-copy-link", "js-share-link", "Open original"):
        assert marker in fallback


def test_preview_script_contains_playlist_batch_rules() -> None:
    template = (main.BASE_DIR / "templates" / "preview.html").read_text(encoding="utf-8")

    for marker in (
        "verifyPlaylistLyrics",
        "playlistEntryParams",
        "playlistOutcomeSummary",
        "Saving ${position}/${total}",
        "Select at least one video in the playlist first.",
    ):
        assert marker in template

    # Playlist entries must not receive playlist-level title, artist or
    # filename overrides; each /api/prepare derives that entry's own metadata.
    entry_params = template.split("function playlistEntryParams", 1)[1]
    entry_params = entry_params.split("async function verifyPlaylistLyrics", 1)[0]
    for forbidden in (
        "params.set('title'",
        "params.set('artist'",
        "params.set('filename'",
        "customBase",
    ):
        assert forbidden not in entry_params

    verify_lyrics = template.split("async function verifyPlaylistLyrics", 1)[1]
    verify_lyrics = verify_lyrics.split("async function trackPlaylistEntry", 1)[0]
    for forbidden in ("params.set('title'", "params.set('artist'"):
        assert forbidden not in verify_lyrics
