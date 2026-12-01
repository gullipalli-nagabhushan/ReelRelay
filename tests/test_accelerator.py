"""Parallel-range accelerator tests (offline, local origin)."""

from __future__ import annotations

import re
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Iterator

import httpx
import pytest

from core import accelerator, config


class _OriginHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args: object) -> None:
        return

    def do_GET(self) -> None:  # noqa: N802 - http.server API
        body: bytes = self.server.body  # type: ignore[attr-defined]
        supports_range: bool = self.server.supports_range  # type: ignore[attr-defined]
        max_span: int | None = self.server.max_span  # type: ignore[attr-defined]
        header = self.headers.get("Range")
        match = re.match(r"bytes=(\d+)-(\d*)", header or "")
        if supports_range and match:
            start = int(match.group(1))
            end = int(match.group(2)) if match.group(2) else len(body) - 1
            if max_span is not None and end - start + 1 > max_span:
                # Mimic googlevideo URLs that reject open-ended or oversized
                # ranges with a bodyless 403.
                self.send_response(403)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            chunk = body[start : end + 1]
            self.send_response(206)
            self.send_header("Content-Range", f"bytes {start}-{end}/{len(body)}")
        else:
            chunk = body
            self.send_response(200)
        self.send_header("Content-Type", "video/mp4")
        self.send_header("Accept-Ranges", "bytes" if supports_range else "none")
        self.send_header("Content-Length", str(len(chunk)))
        self.end_headers()
        try:
            self.wfile.write(chunk)
        except OSError:
            pass


@pytest.fixture()
def origin() -> Iterator[tuple[str, bytes, ThreadingHTTPServer]]:
    body = bytes(range(256)) * 8192 + b"tail" * 3081  # ~2.09 MB, not segment-aligned
    server = ThreadingHTTPServer(("127.0.0.1", 0), _OriginHandler)
    server.daemon_threads = True
    server.body = body  # type: ignore[attr-defined]
    server.supports_range = True  # type: ignore[attr-defined]
    server.max_span = None  # type: ignore[attr-defined]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield f"http://127.0.0.1:{server.server_address[1]}/media", body, server
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=2)


@pytest.fixture()
def tuned(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(config, "PARALLEL_ENABLED", True)
    monkeypatch.setattr(config, "PARALLEL_CONNECTIONS", 4)
    monkeypatch.setattr(config, "PARALLEL_SEGMENT_MIN_MB", 2)
    monkeypatch.setattr(config, "PARALLEL_SEGMENT_MAX_MB", 10)
    monkeypatch.setattr(config, "PARALLEL_WINDOW_MB", 8)
    monkeypatch.setattr(config, "PARALLEL_MAX_CONNECTIONS", 16)
    accelerator.reset_pool_state()
    yield
    accelerator.reset_pool_state()


def test_segment_size_grows_with_download_size(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(config, "PARALLEL_SEGMENT_MIN_MB", 2)
    monkeypatch.setattr(config, "PARALLEL_SEGMENT_MAX_MB", 10)
    mib = 1024 * 1024

    assert accelerator._segment_size_for(1 * mib, 12) == 1 * mib
    assert accelerator._segment_size_for(50 * mib, 12) == 2 * mib
    assert accelerator._segment_size_for(100 * mib, 12) == 2 * mib
    assert accelerator._segment_size_for(150 * mib, 12) == 3 * mib
    assert accelerator._segment_size_for(200 * mib, 12) == 4 * mib
    assert accelerator._segment_size_for(480 * mib, 12) == 10 * mib
    assert accelerator._segment_size_for(2 * 1024 * mib, 12) == 10 * mib
    # One connection still uses larger ranges to avoid request overhead.
    assert accelerator._segment_size_for(100 * mib, 1) == 10 * mib


def test_segment_fallbacks_cover_range_strict_origins(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(config, "PARALLEL_SEGMENT_MIN_MB", 2)
    monkeypatch.setattr(config, "PARALLEL_SEGMENT_MAX_MB", 10)

    sizes = accelerator._fallback_sizes(10 * 1024 * 1024)

    assert sizes == sorted(sizes, reverse=True)
    assert 512 * 1024 in sizes
    assert 256 * 1024 in sizes
    assert 64 * 1024 in sizes
    assert all(size < 10 * 1024 * 1024 for size in sizes)


def test_accelerator_picks_a_2_mib_segment_for_a_small_file(tuned: None, origin) -> None:
    url, _, _ = origin
    accel = accelerator.open_accelerator(url, {}, label="test")
    assert accel is not None
    try:
        assert accel.segment_size == 2 * 1024 * 1024
    finally:
        accel.close()


def test_accelerator_serves_the_whole_body(tuned: None, origin) -> None:
    url, body, _ = origin
    accel = accelerator.open_accelerator(url, {}, label="test")
    assert accel is not None
    try:
        with httpx.Client(timeout=30.0) as client:
            response = client.get(accel.url)
        assert response.status_code == 200
        assert response.content == body
        assert response.headers["accept-ranges"] == "bytes"
    finally:
        accel.close()


def test_accelerator_honours_range_requests(tuned: None, origin) -> None:
    url, body, _ = origin
    accel = accelerator.open_accelerator(url, {}, label="test")
    assert accel is not None
    try:
        with httpx.Client(timeout=30.0) as client:
            response = client.get(accel.url, headers={"Range": "bytes=1024-2047"})
        assert response.status_code == 206
        assert response.content == body[1024:2048]
        assert response.headers["content-range"] == f"bytes 1024-2047/{len(body)}"
    finally:
        accel.close()


def test_accelerator_handles_files_smaller_than_one_segment(
    tuned: None, origin
) -> None:
    """Small audio streams must still go through the bounded-range proxy."""
    url, body, server = origin
    small = body[:300_000]
    server.body = small  # type: ignore[attr-defined]

    accel = accelerator.open_accelerator(url, {}, label="test")
    assert accel is not None
    try:
        with httpx.Client(timeout=30.0) as client:
            response = client.get(accel.url)
        assert response.status_code == 200
        assert response.content == small
    finally:
        accel.close()


def test_accelerator_shrinks_segments_when_large_ranges_are_refused(
    tuned: None, origin
) -> None:
    url, body, server = origin
    # Like some googlevideo URLs: a bounded range is required, and spans over
    # 256 KiB are rejected outright.
    server.max_span = 256 * 1024  # type: ignore[attr-defined]

    accel = accelerator.open_accelerator(url, {}, label="test")
    assert accel is not None
    try:
        with httpx.Client(timeout=30.0) as client:
            response = client.get(accel.url)
        assert response.status_code == 200
        assert response.content == body
    finally:
        accel.close()


def test_accelerator_splits_a_refused_segment(tuned: None, origin) -> None:
    url, body, server = origin
    # The probe succeeds, then the origin starts refusing large spans.
    accel = accelerator.open_accelerator(url, {}, label="test")
    assert accel is not None
    server.max_span = 256 * 1024  # type: ignore[attr-defined]
    try:
        with httpx.Client(timeout=30.0) as client:
            response = client.get(accel.url)
        assert response.status_code == 200
        assert response.content == body
    finally:
        accel.close()


def test_accelerator_skips_origins_without_range_support(tuned: None, origin) -> None:
    url, _, server = origin
    server.supports_range = False  # type: ignore[attr-defined]

    assert accelerator.open_accelerator(url, {}, label="test") is None


def test_accelerator_skips_non_http_urls(tuned: None) -> None:
    assert accelerator.open_accelerator("file:///tmp/movie.mp4", {}, label="test") is None


def test_accelerator_uses_one_connection_when_parallel_is_disabled(
    monkeypatch: pytest.MonkeyPatch, origin
) -> None:
    url, body, _ = origin
    monkeypatch.setattr(config, "PARALLEL_ENABLED", False)

    accel = accelerator.open_accelerator(url, {}, label="test")
    assert accel is not None
    assert accel.connections == 1
    try:
        with httpx.Client(timeout=30.0) as client:
            response = client.get(accel.url)
        assert response.status_code == 200
        assert response.content == body
    finally:
        accel.close()


def test_ffmpeg_input_swaps_in_the_local_proxy(tuned: None, origin) -> None:
    from core.download import _ffmpeg_input

    url, _, _ = origin
    cleanups: list = []
    args = _ffmpeg_input({"url": url, "http_headers": {}}, cleanups=cleanups)

    assert args[args.index("-i") + 1].startswith("http://127.0.0.1:")
    assert cleanups
    for cleanup in cleanups:
        cleanup()


def test_relay_streams_through_the_local_proxy(tuned: None, origin) -> None:
    from core.download import DownloadPlan, prepare_stream

    url, body, _ = origin
    plan = DownloadPlan(
        kind="video",
        mode="relay",
        filename="preview.mp4",
        media_type="video/mp4",
        label="H.264",
        quality="360p",
        size_label="~2 MB",
        stream_url=url,
        headers={},
    )

    prepared = prepare_stream(plan)
    try:
        streamed = b"".join(prepared.chunks)
    finally:
        prepared.close()

    assert streamed == body
    assert prepared.content_length == len(body)


def test_ffmpeg_input_keeps_direct_url_when_the_origin_cannot_be_probed(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    from core.download import _ffmpeg_input

    monkeypatch.setattr(config, "PARALLEL_ENABLED", True)
    args = _ffmpeg_input({"url": "https://media.example/video.mp4"}, cleanups=[])

    assert args[args.index("-i") + 1] == "https://media.example/video.mp4"


def test_ffmpeg_input_keeps_manifests_on_the_origin(monkeypatch: pytest.MonkeyPatch) -> None:
    from core.download import _ffmpeg_input

    monkeypatch.setattr(config, "PARALLEL_ENABLED", True)
    fmt = {"url": "https://media.example/master.m3u8", "protocol": "m3u8_native"}
    args = _ffmpeg_input(fmt, cleanups=[])

    assert args[args.index("-i") + 1] == "https://media.example/master.m3u8"
