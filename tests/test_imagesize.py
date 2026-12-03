"""Dimension parsing for the image-size probe (no network needed)."""

from __future__ import annotations

from core import imagesize


def _png(width: int, height: int) -> bytes:
    return (
        b"\x89PNG\r\n\x1a\n"
        + (13).to_bytes(4, "big")
        + b"IHDR"
        + width.to_bytes(4, "big")
        + height.to_bytes(4, "big")
        + b"\x08\x02\x00\x00\x00"
    )


def _jpeg(width: int, height: int) -> bytes:
    app0 = b"\xff\xe0" + (16).to_bytes(2, "big") + b"\x00" * 14
    sof0 = (
        b"\xff\xc0"
        + (17).to_bytes(2, "big")
        + b"\x08"
        + height.to_bytes(2, "big")
        + width.to_bytes(2, "big")
        + b"\x03\x01\x11\x00\x02\x11\x01\x03\x11\x01"
    )
    return b"\xff\xd8" + app0 + sof0 + b"\xff\xd9"


def _gif(width: int, height: int) -> bytes:
    return b"GIF89a" + width.to_bytes(2, "little") + height.to_bytes(2, "little")


def _webp_lossless(width: int, height: int) -> bytes:
    bits = (width - 1) | ((height - 1) << 14)
    return (
        b"RIFF"
        + (22).to_bytes(4, "little")
        + b"WEBP"
        + b"VP8L"
        + (5).to_bytes(4, "little")
        + b"\x2f"
        + bits.to_bytes(4, "little")
    )


def _webp_extended(width: int, height: int) -> bytes:
    return (
        b"RIFF"
        + (22).to_bytes(4, "little")
        + b"WEBP"
        + b"VP8X"
        + (10).to_bytes(4, "little")
        + b"\x00" * 4
        + (width - 1).to_bytes(3, "little")
        + (height - 1).to_bytes(3, "little")
    )


def test_png_dimensions() -> None:
    assert imagesize.parse(_png(1920, 1080)) == (1920, 1080)


def test_jpeg_dimensions() -> None:
    assert imagesize.parse(_jpeg(1280, 720)) == (1280, 720)


def test_gif_dimensions() -> None:
    assert imagesize.parse(_gif(640, 480)) == (640, 480)


def test_webp_lossless_dimensions() -> None:
    assert imagesize.parse(_webp_lossless(4000, 3000)) == (4000, 3000)


def test_webp_extended_dimensions() -> None:
    assert imagesize.parse(_webp_extended(2048, 1536)) == (2048, 1536)


def test_unknown_bytes_have_no_size() -> None:
    assert imagesize.parse(b"not really an image") is None
