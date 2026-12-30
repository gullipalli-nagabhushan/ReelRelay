<div align="center">

# ReelRelay

**A local-first video and audio downloader for YouTube, Instagram and Facebook.**

Paste a link, preview every available quality, and stream the result straight to
your browser — up to **8K video**, or fully tagged audio with cover art.

[![CI](https://github.com/gullipalli-nagabhushan/ReelRelay/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/gullipalli-nagabhushan/ReelRelay/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
[![Python 3.11+](https://img.shields.io/badge/python-3.11%2B-blue.svg)](https://www.python.org/downloads/)
[![Platforms](https://img.shields.io/badge/platform-Windows%20%7C%20macOS%20%7C%20Linux-lightgrey.svg)](#requirements)

[Quick start](#quick-start) ·
[Architecture](#architecture) ·
[HTTP API](#http-api) ·
[Testing](#testing) ·
[Contributing](CONTRIBUTING.md) ·
[FAQ](#frequently-asked-questions) ·
[License](#license)

</div>

---

## Overview

ReelRelay is a FastAPI application that runs on your own machine. It uses
[yt-dlp](https://github.com/yt-dlp/yt-dlp) for metadata and format discovery,
[ffmpeg](https://ffmpeg.org/) for muxing and transcoding, and `httpx` for
byte-exact relay of direct media streams.

The application never stores media on disk. A download is either relayed from
the platform's CDN or piped from ffmpeg's stdout directly into the HTTP
response. The only lasting file is the ordinary browser download chosen by the
user.

**Version:** 3.13.0 · **Status:** actively maintained · **License:** MIT

<p align="center">
  <img src="docs/screenshot.png" alt="ReelRelay landing page showing the search box, 8K badge and example videos" width="100%">
</p>

## Features

| Capability | Details |
| --- | --- |
| Multi-platform | YouTube (videos, Shorts, live, Music, community posts, playlists), Instagram (reels, video posts, photo posts, carousels, IGTV, stories), Facebook (videos, reels, watch, stories, share links) |
| Playlists | YouTube playlists (including `watch?v=…&list=…`) list every entry with a picker, sample the first entries for the heights they really offer, and download the ticked entries one at a time with one video quality or audio profile. Each entry is extracted and tagged on its own: its own title, channel, description, tags, lyrics and filename, never the playlist title or numbering. The web page mirrors the Android app, selecting all entries by default |
| Get lyrics | Tick **Get lyrics** on an audio row and ReelRelay verifies lyrics exist before any audio is fetched, showing a **found** / **not found** tag beside the option while it checks; a missing song rejects the download with a plain message instead of saving audio without its `.lrc`. Works for single videos and per entry in a playlist |
| Up to 8K | Every real stream the source exposes, bounded by `MAX_VIDEO_HEIGHT` (4320p by default) |
| Photo posts | Instagram, Facebook and YouTube post photos, stories and carousel entries download individually at their original resolution |
| Video codecs | H.264, H.265, AV1 and VP9; MP4/WebM containers; HDR and high-frame-rate detection |
| Audio formats | Original stream, MP3 320/192, FLAC, M4A (AAC 256), WAV |
| Metadata | Title, artist, album artist, album, composer, genre, year, track/disc, copyright, publisher and ISRC, editable before download |
| Cover art | Best thumbnail embedded as ID3 `APIC` (MP3) or FLAC picture; also downloadable on its own |
| Lyrics | Description block, title/artist/duration-matched LRCLIB or the video's own YouTube captions, optionally synchronized LRC lines; embedded in MP3, FLAC and M4A and saved as a `.lrc` sidecar beside audio downloads via **Get lyrics**. Non-Latin lyrics are transliterated phonetically into English letters by the public Aksharamukha web API (never translated, no Groq key needed); embedded tags keep the original script |
| Subtitles | Manual and auto-generated YouTube captions listed by language and saved as separate `.srt` or `.vtt` files beside video downloads. No AI is used, and the video tab says when no subtitles exist |
| Optional AI | Opt-in Groq Whisper timings and GPT-OSS description interpretation for lyrics and song tags; the key stays server-side on web and in Android Keystore on the phone. **Fill Tags** lists the field names it actually filled (for example **album**, **artist**, **composer**) beside its label. Romanization never uses Groq |
| Inline preview | Play the video in the page before downloading; a small progressive rendition is relayed to a native `<video>` player |
| Copy and share | The web preview header has **Copy link** and **Share** buttons beside **Open original** (native share sheet when available, clipboard fallback); the Android preview card has **Copy link** with clipboard confirmation and **Share** through the system share sheet. In the Android cookie login WebView, a site's own share action also opens an in-app chooser with **Copy link** and **Share** |
| Android app | Standalone Kotlin app in `android/` with bundled yt-dlp + ffmpeg, parallel high-resolution downloads, inline ExoPlayer preview and a user-chosen save folder (MediaStore by default) |
| Android status dock | An always-visible bottom panel shows download progress and a short, fixed guidance line that follows the current state; a finished save pops in a green check with a subtle haptic. No network or AI call is involved |
| Honest status lights | The home dot is green only after yt-dlp and ffmpeg really start. The Groq dot is green only after a lightweight models request proves the saved key can make requests, with separate states for a rejected key, a busy service and no connection |
| Zero storage | Relay or ffmpeg pipe; no media cache or downloads folder. Sidecars exist only in the browser's own downloads. Opt-in AI lyrics briefly use a temp sample that is deleted immediately. |
| Fast high-res | Parallel-range accelerator feeds ffmpeg over up to 12 connections, staying in memory |
| Resilient relay | Resumes truncated CDN connections with HTTP `Range` requests (bounded retries) |
| Live progress | Elapsed time, bytes, percentage, speed, ETA and stall detection |
| Local by default | Binds to `127.0.0.1`; no accounts, telemetry, analytics or cloud storage |
| One-click start | Windows launcher and desktop-shortcut creator with automatic dependency setup; closing its console stops the server |
| Offline tests | 405 pytest tests plus 167 Android JVM unit tests, with synthetic yt-dlp payloads and a fake HTTP origin |

## Tech stack

| Layer | Choice |
| --- | --- |
| Web framework | FastAPI + Uvicorn |
| Templates | Jinja2 |
| Frontend | Bootstrap 5, Bootstrap Icons, vanilla JavaScript (no build step) |
| Extraction | yt-dlp |
| HTTP client | httpx |
| Media processing | ffmpeg / ffprobe |
| Configuration | Environment variables, optional `python-dotenv` |
| Testing | pytest (fully offline) |

## Architecture

```mermaid
flowchart LR
    subgraph Browser
        UI["Preview UI"]
    end

    subgraph App["FastAPI process"]
        PREVIEW["POST /preview"]
        PREPARE["GET /api/prepare"]
        DOWNLOAD["GET /download"]
        PROGRESS["GET /api/progress/{token}"]
        CACHE[("Info cache")]
        REG[("Progress registry")]
        SEM["Concurrency semaphore"]
    end

    YTDLP["yt-dlp"]
    RELAY["httpx relay"]
    FFMPEG["ffmpeg pipe"]
    SOURCE[("YouTube / Instagram / Facebook")]

    UI -->|"media_url"| PREVIEW --> YTDLP --> SOURCE
    PREVIEW --> CACHE
    UI --> PREPARE --> YTDLP
    PREPARE -->|"plan + token + download_url"| UI
    UI -->|"native download"| DOWNLOAD --> SEM
    DOWNLOAD -->|"progressive"| RELAY --> SOURCE
    DOWNLOAD -->|"merge / convert"| FFMPEG --> SOURCE
    DOWNLOAD --> REG
    UI -.->|"poll every second"| PROGRESS --> REG
```

### Request lifecycle

1. **Preview** — `POST /preview` validates the URL, runs yt-dlp in a threadpool,
   caches the metadata, and renders every deliverable video and audio option.
2. **Inline preview** — pressing play calls `/preview/stream`, which relays a
   small (usually 360p) progressive rendition to the native `<video>` element.
   The stream is never written to disk and shares the download slot guard.
3. **Prepare** — clicking Download calls `/api/prepare`. This builds a
   `DownloadPlan` (filename, MIME type, stream URLs, ffmpeg arguments, tags) and
   returns a progress token plus the final `/download` URL. Planning is cheap
   and side-effect free, so invalid choices fail before the browser starts
   receiving bytes.
4. **Download** — `/download` acquires a concurrency slot and opens exactly one
   pipeline:
   - **relay** for a single file that already contains video and audio;
   - **ffmpeg** for merging separate video/audio streams or transcoding audio.
5. **Progress** — the preview page polls `/api/progress/{token}`. The registry is
   in memory, bounded to 512 entries, and pruned after an hour.
6. **Cleanup** — the response ends, the slot is released, and no media file ever
   existed on disk.

### Module map

| Path | Responsibility |
| --- | --- |
| `main.py` | App factory, routes, template context, security headers, concurrency gate |
| `core/config.py` | Environment configuration, ffmpeg discovery, cookie-file validation |
| `core/ytdlp.py` | URL validation, extraction, metadata normalization, format catalogs, friendly errors |
| `core/download.py` | `DownloadPlan`, `build_plan()`, `prepare_stream()`, tagging rules |
| `core/playlist.py` | Playlist URL detection, listing, sample probing and picker builders |
| `core/lyrics.py` | Description, LRCLIB and caption lookup, plain and synchronized LRC results |
| `core/ai_lyrics.py` | Optional Groq transcription, description interpretation, tag suggestions and Aksharamukha transliteration |
| `core/streaming.py` | `RelayStream` (range resume) and `FFmpegStream` (pipe) |
| `core/accelerator.py` | Parallel-range localhost proxy for high-resolution muxing |
| `core/progress.py` | Thread-safe, bounded progress registry |
| `core/cover.py` | Thumbnail download and JPEG normalization |
| `core/id3.py` | Dependency-free ID3v2.3 writer for non-seekable MP3 pipes |
| `core/utils.py` | Human-readable sizes, durations, filenames and text cleanup |
| `core/examples.py` | Curated landing-page examples |
| `templates/` | Jinja2 pages: home, preview, error, base layout |
| `static/` | CSS, JavaScript and icons |
| `tests/` | Offline pytest suite |

### Design principles

- **Stream, do not store.** Every media byte travels from the origin to the
  browser through the response iterator. Temporary files are limited to
  short-lived cover art for FLAC tagging.
- **Plan, then execute.** A download is validated before a response starts, so
  errors surface as friendly HTML instead of a broken partial file.
- **Local first.** The app binds to `127.0.0.1` and has no authentication by
  design. Public hosting is explicitly out of scope.
- **Boring dependencies.** yt-dlp absorbs platform churn; FastAPI and httpx
  handle transport; ffmpeg handles media. There is no frontend build system.
- **Errors are a feature.** Platform failures are translated into short,
  actionable messages instead of raw extractor tracebacks.

## Project structure

```text
.
├── main.py                     # FastAPI application and routes
├── core/
│   ├── accelerator.py          # Parallel-range download proxy
│   ├── ai_lyrics.py            # Optional Groq transcription, tags and transliteration
│   ├── config.py               # Environment + binary discovery
│   ├── cover.py                # Thumbnail → JPEG
│   ├── download.py             # Plan building and execution
│   ├── examples.py             # Curated landing-page videos
│   ├── id3.py                  # ID3v2.3 writer
│   ├── imagesize.py            # Dependency-free image header reader
│   ├── lyrics.py               # Description, LRCLIB and caption lookups
│   ├── playlist.py             # Playlist listing, sampling and picker rules
│   ├── progress.py             # In-memory progress registry
│   ├── streaming.py            # Relay and ffmpeg pipelines
│   ├── subtitles.py            # Caption selection and SRT/VTT conversion
│   ├── utils.py                # Formatting and filename helpers
│   └── ytdlp.py                # Extraction, validation, format catalogs
├── templates/                  # Jinja2 pages
├── static/                     # CSS, JavaScript, icons
├── docs/                       # README screenshots
├── android/                    # Standalone Kotlin app (bundled yt-dlp + ffmpeg)
├── tests/                      # Offline pytest suite
├── scripts/                    # Windows launchers and helper commands
│   ├── run-reelrelay.bat/.ps1  # Start or reuse the local server
│   ├── create-desktop-shortcut.bat/.ps1
│   └── health_check.py         # CLI health probe
├── .github/                    # CI, Dependabot, issue and PR templates
├── requirements.txt            # Runtime dependencies
├── requirements-dev.txt        # Runtime + test dependencies
├── pytest.ini                  # Offline test configuration
├── .env.example                # Documented configuration
├── CONTRIBUTING.md
├── SECURITY.md
├── CODE_OF_CONDUCT.md
├── CHANGELOG.md
└── LICENSE
```

## Quick start

### Windows: one click

1. Double-click `scripts\create-desktop-shortcut.bat`. It creates a
   **ReelRelay** icon on your desktop.
2. Double-click the **ReelRelay** icon on your desktop.
3. The launcher creates or rebuilds `.venv`, installs dependencies, starts the
   server in a console window, and opens the browser.

A console window runs the server and streams requests. Keep it open while you
use the app; closing that window or pressing Ctrl+C stops ReelRelay.

### Manual setup: Windows

```powershell
git clone https://github.com/gullipalli-nagabhushan/ReelRelay.git
cd ReelRelay

python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r requirements.txt
.\.venv\Scripts\python.exe -m uvicorn main:app --host 127.0.0.1 --port 8080
```

### Manual setup: macOS / Linux

```bash
git clone https://github.com/gullipalli-nagabhushan/ReelRelay.git
cd ReelRelay

python3 -m venv .venv
source .venv/bin/activate
python -m pip install -r requirements.txt
python -m uvicorn main:app --host 127.0.0.1 --port 8080
```

Open <http://127.0.0.1:8080>.

### Verify the installation

```bash
curl http://127.0.0.1:8080/health
```

```powershell
.\.venv\Scripts\python.exe scripts\health_check.py
```

A healthy response includes `"status": "healthy"`, the yt-dlp version, the
configured maximum height, and whether ffmpeg and cookies are available.

### Requirements

| Requirement | Notes |
| --- | --- |
| Python 3.11+ | Required by current yt-dlp releases. CI covers 3.11 through 3.15 on Ubuntu and Windows. |
| ffmpeg | Required for 4K/8K merging, MP3/FLAC/M4A/WAV conversion and cover embedding. Without it, only progressive video and original audio are offered. |
| Internet | Needed for extraction and download; the test suite is offline. |
| Windows 10/11 | Required only for the `.bat` / `.ps1` launchers. The app runs anywhere Python does. |

Install ffmpeg:

```powershell
winget install Gyan.FFmpeg        # Windows
```

```bash
brew install ffmpeg               # macOS
sudo apt install ffmpeg           # Debian / Ubuntu
```

## Configuration

Copy `.env.example` to `.env` and uncomment the settings you need. All values
are optional; `python-dotenv` loads `.env` automatically at startup.

| Variable | Default | Purpose |
| --- | --- | --- |
| `MAX_VIDEO_HEIGHT` | `4320` | Highest video height offered, 144–4320. Set `2160` for 4K-only. |
| `MAX_CONCURRENT_DOWNLOADS` | `4` | Simultaneous streams. Extra requests receive `429`. |
| `PARALLEL_DOWNLOADS` | `true` | Fetch streams over several connections; `false` uses one connection through the same bounded-range proxy. |
| `PARALLEL_CONNECTIONS` | `12` | Range connections per stream (1-32). |
| `PARALLEL_SEGMENT_MIN_MB` | `2` | Smallest ranged segment in MiB; used for small files (1-16). |
| `PARALLEL_SEGMENT_MAX_MB` | `10` | Largest ranged segment in MiB; large files grow toward this ceiling (>= min, up to 64). |
| `PARALLEL_WINDOW_MB` | `32` | In-memory look-ahead window per stream (8-512 MiB); at least one segment per connection, so large segments raise the effective window |
| `PARALLEL_MAX_CONNECTIONS` | `32` | Process-wide cap across every active stream (1-128). |
| `INFO_CACHE_TTL` | `600` | Seconds a yt-dlp metadata result is reused. |
| `INFO_CACHE_SIZE` | `64` | Maximum cached videos. |
| `REELRELAY_LYRICS_LOOKUP` | `true` | Look up plain lyrics on LRCLIB when the description has none. |
| `REELRELAY_LYRICS_SYNCED` | `true` | Prefer timed LRC text in lyrics fields when the source provides timings. |
| `AKSHARAMUKHA_API_URL` | `https://www.aksharamukha.com/api/public` | Public Aksharamukha endpoint used to transliterate non-Latin lyrics into English letters. No key is needed. |
| `AKSHARAMUKHA_TARGET` | `RomanColloquial` | Aksharamukha target script; the colloquial Roman scheme produces plain ASCII. |
| `AKSHARAMUKHA_TIMEOUT` | `45` | Seconds per transliteration request (10-120). |
| `GROQ_API_KEY` | — | Enables the opt-in AI lyrics and tag checkboxes. Server-side only. |
| `REELRELAY_AI_LYRICS` | `true` | Master switch for the AI options; they also need a Groq key and ffmpeg. |
| `GROQ_WHISPER_MODEL` | `whisper-large-v3` | Groq speech-to-text model used for AI lyrics. |
| `GROQ_TEXT_MODEL` | `openai/gpt-oss-20b` | Groq text model used for description and transcript formatting. |
| `GROQ_MAX_AUDIO_SECONDS` | `600` | Hard limit for AI transcription (30-600 seconds). |
| `GROQ_TIMEOUT` | `180` | Seconds to wait for a text request (30-600). |
| `GROQ_AUDIO_TIMEOUT` | `240` | Seconds to wait for a transcription request (30-900). |
| `AI_LYRICS_CACHE_TTL` | `21600` | Seconds an AI lyrics or tags result is reused. |
| `AI_LYRICS_CACHE_SIZE` | `256` | Maximum cached AI results. |
| `GROQ_BASE_URL` | Groq's OpenAI-compatible URL | Override only for a compatible endpoint or proxy. |
| `YTDLP_COOKIES_FILE` | — | Path to a Netscape `cookies.txt` for your own account. |
| `YTDLP_PROXY` | — | Proxy used by yt-dlp, e.g. `http://user:pass@host:8080`. |
| `FFMPEG_BINARY` | auto | Explicit ffmpeg path. |
| `FFPROBE_BINARY` | auto | Explicit ffprobe path. |

### Cookies

Most public media needs no cookies. `YTDLP_COOKIES_FILE` exists only for media
that requires **your own** account: age-restricted videos, private posts, or
YouTube, Instagram or Facebook content behind a sign-in wall.

```ini
YTDLP_COOKIES_FILE=C:\Users\you\Downloads\cookies.txt
```

> A Netscape cookie file is a login token. Keep it on your machine, never commit
> it, never attach it to an issue, and use a throwaway account when possible.
> `.env` is git-ignored for this reason.

The file is validated at startup. A missing path logs a warning and is ignored
rather than crashing the app.

## HTTP API

The web UI uses the same endpoints. They are intentionally unauthenticated
because the app is expected to run on loopback.

| Method | Path | Description |
| --- | --- | --- |
| `GET` | `/` | Landing page. |
| `POST` | `/preview` | Form field `media_url`; renders the preview page. |
| `GET` | `/preview/stream?url=…` | Small inline-playable rendition for the `<video>` player. |
| `GET` | `/api/info?url=…` | JSON metadata and all video, audio and image options. |
| `GET` | `/api/prepare` | Validate a download choice; returns a plan, token and URL. |
| `GET` | `/api/lyrics?url=…&ai=1` | Resolve lyrics once (description, then LRCLIB/captions, with opt-in Groq/Whisper fallback) and cache the result. |
| `GET` | `/api/lrc?url=…` | Download the resolved lyrics as a `.lrc` attachment, transliterated to English letters when non-Latin. |
| `GET` | `/api/subtitles?url=…&lang=en&format=srt` | Download one caption track as a `.srt` or `.vtt` attachment. |
| `GET` | `/api/tags?url=…` | Suggest missing tags from facts stated in the description. |
| `GET` | `/api/progress/{token}` | Snapshot for one download. |
| `GET` | `/download` | Stream the selected media. |
| `GET` | `/health` | Status, versions, ffmpeg and cookie state. |

Single-video routes (`/preview/stream`, `/api/info`, `/api/prepare`,
`/api/lyrics`, `/api/tags`, `/api/lrc`, `/api/subtitles`, `/download`) reject
playlist URLs with HTTP 400 so a playlist is never mistaken for one video.
`POST /preview` with a playlist URL renders the playlist picker instead.

### Inspect a link

```bash
curl --get "http://127.0.0.1:8080/api/info" \
  --data-urlencode "url=https://www.youtube.com/watch?v=dQw4w9WgXcQ"
```

The response contains `ok`, `data.video_options`, `data.audio_options`,
`data.image_options`, normalized metadata, and capability flags such as
`has_4k`, `has_hdr`, `has_60fps` and `ffmpeg_ok`. Image entries carry labels and
dimensions only; the signed URL stays on the server and is resolved again when
the download starts.

### Prepare a download

```bash
curl --get "http://127.0.0.1:8080/api/prepare" \
  --data-urlencode "url=https://www.youtube.com/watch?v=dQw4w9WgXcQ" \
  --data-urlencode "kind=video" \
  --data-urlencode "option=v1080-h264-mp4" \
  --data-urlencode "token=demo-token"
```

Example response:

```json
{
  "ok": true,
  "plan": {
    "filename": "Artist - Title [1080p].mp4",
    "media_type": "video/mp4",
    "quality": "1080p",
    "mode": "video",
    "size_label": "size varies",
    "notes": ["Video and audio are muxed live while streaming — the first bytes take a few seconds."]
  },
  "download_url": "/download?url=...&kind=video&option=v1080-h264-mp4&token=demo-token",
  "token": "demo-token"
}
```

### Download parameters

`/api/prepare` and `/download` accept:

| Parameter | Values | Notes |
| --- | --- | --- |
| `url` | platform URL | Required. |
| `kind` | `video` \| `audio` | Default `video`. |
| `option` | option id | Preferred selection; use the id returned by `/api/info`. |
| `height` | 144–4320 | Fallback selection when no `option` is given. |
| `container` | `mp4` \| `webm` \| `mkv` \| `m4v` | Video container override. |
| `profile` | e.g. `mp3_320`, `flac`, `wav`, `original` | Audio profile. |
| `format_id` | yt-dlp format id | Explicit audio stream selection. |
| `embed_tags` | `true` \| `false` | Audio tags, default `true`. |
| `embed_cover` | `true` \| `false` | Cover art, default `true`. |
| `cover_shape` | `auto` \| `landscape` \| `portrait` \| `square` | How embedded artwork or a downloaded image is cropped. Default `auto` follows the source aspect ratio for covers and keeps photos untouched; landscape is 16:9, portrait is 9:16 and square is 1:1. |
| `ai_lyrics` | `true` \| `false` | Read the description first, then transcribe with Groq when it has no lyrics; the result is cached. |
| `ai_tags` | `true` \| `false` | Fill song title, album, composer, artists, publisher, copyright, year and genre from the description with AI. |
| `lyrics_sidecar` | `true` \| `false` | Also save the resolved lyrics as a `.lrc` file next to an audio download (including WAV or original audio). An audio request is rejected with HTTP 422 when no lyrics exist, so tick this only after **Get lyrics** verified them. |
| `format_selector` | yt-dlp selector | Playlist rule: video stream selector applied per entry (for example `bv*[height<=720]+ba/b[height<=720]/b`). |
| `merge_to` | `mp4` \| `webm` \| `mkv` \| `m4v` | Playlist rule: video container for `format_selector`. |
| `extract_audio_format` | `mp3` \| `m4a` \| `flac` \| `wav` | Playlist rule: audio conversion applied per entry. |
| `extract_audio_bitrate` | `192` \| `256` \| `320` | Playlist rule: bitrate for lossy `extract_audio_format`. |
| `subtitle` | `srt` \| `vtt` | Save one caption track as a separate subtitle file next to a video download. |
| `subtitle_lang` | caption code | Language for `subtitle`; defaults to English when present, otherwise the first track. |
| `filename` | text | Override the suggested filename. The plan's real extension is kept. |
| `token` | up to 64 chars | Enables progress tracking. |
| `title`, `artist`, `album`, `composer`, `genre`, `year`, `track`, `disc`, `copyright`, `publisher`, `isrc` | text | Override derived metadata. |

### Progress snapshots

```json
{
  "ok": true,
  "token": "demo-token",
  "state": "streaming",
  "sent": 184549376,
  "total": 734003200,
  "percent": 25.1,
  "elapsed": 42.3,
  "speed": 4369066,
  "eta": 126.0,
  "stalled": false
}
```

States are `preparing`, `streaming`, `done` and `error`. When the total is an
estimate, `total_is_estimate` is `true` and the percentage is capped below 100
until the response actually completes.

## Download pipeline

### Relay mode

Used for progressive files (video + audio in one stream), Instagram/Facebook
media, and the "Original stream" audio option. `httpx` opens the CDN URL with
the extractor's headers and forwards 64 KiB chunks. If the connection drops
mid-body, `RelayStream` reopens the URL with `Range: bytes=<sent>-` and
continues, up to 10 times. `Content-Length` is advertised when the origin
provides it.

### ffmpeg mode

Used for:

- merging separate video and audio streams (typically 1080p and above);
- converting audio to MP3, FLAC, M4A or WAV;
- copying the audio track out of a progressive video.

ffmpeg reads the source URL(s) with reconnect flags and writes to `pipe:1`.
Because the output is non-seekable, MP3 tags are prepended by `core/id3.py`
instead of ffmpeg. FLAC cover art uses a short-lived JPEG temp file that is
deleted immediately after the request.

### Photo posts and cover images

Instagram photo posts and carousels expose no video or audio formats, so the
extractor asks yt-dlp to return the media metadata even when there is nothing
playable. The photo URLs are the post's image candidates. The **Images** tab
lists each carousel item separately with a small preview thumbnail and a
Bootstrap carousel, and downloads it at its original resolution by default;
video and audio links get one **Cover image** option built from the best
thumbnail, which is the same artwork used for the audio tags. Every row states
the exact resolution and format the selected shape will save (for example
"720 × 720 JPG · cropped"), and the confirmation dialog repeats it. Because
thumbnail metadata can overstate the file a CDN actually serves — YouTube lists
many `maxresdefault` images as 1920×1080 while serving 1280×720 — the server
reads the real image header from the first 64 KiB before showing a size. The
Android app uses the same check with a ranged OkHttp request. The row thumbnail
uses the lightest CDN candidate while the carousel keeps the full-size image, so
a 20-megapixel original is not decoded just to draw a tile.

YouTube community posts (`youtube.com/post/…`) are not videos, so yt-dlp cannot
read them as a watch URL. The extractor fetches the post page instead, reads the
photo carousel from its `ytInitialData`, and asks Google's CDN for the original
upload rather than the square preview. A post whose attachment is a video is
handed back to the normal video extractor, so it keeps every quality and audio
profile. Text-only and poll posts explain that they have no media to download.

### Audio tags and lyrics

Audio downloads carry title, artist, album artist, album, composer, genre,
date, track/total, disc/total, copyright, publisher, ISRC, the source page as
comment and a `ReelRelay` encoder signature. MP3 uses ID3v2.3 (`TIT2`, `TPE1`,
`TPE2`, `TCOM`, `TALB`, `TYER`/`TDAT`, `TCON`, `TRCK`, `TPOS`, `TCOP`, `TSRC`,
`TPUB`, `COMM`, `APIC`, `USLT`). FLAC writes Vorbis comments, M4A writes MP4
`ilst` atoms (`©lyr`, `cprt`, `covr`, `trkn`, `disk`), and WAV keeps the basic
RIFF INFO fields it supports.

Lyrics are embedded in MP3, FLAC and M4A from three sources, in this order:

1. A clear `Lyrics:` block (or a block that starts with `[Verse]` / `[Chorus]`)
   in the video description is used first. Parsing stops at credits, links and
   promo lines.
2. If the description has none and the link looks like music, ReelRelay asks
   [LRCLIB](https://lrclib.net) for plain lyrics using smart tag queries built
   from the title, description and resolved artist/composer/album metadata, and
   only accepts a record whose title, artist and duration match. Only metadata
   is sent; no account or API key is needed. Disable free lookup with
   `REELRELAY_LYRICS_LOOKUP=false`.
3. When free lookup finds nothing and the original source exposes captions,
   ReelRelay reads the video's own YouTube caption/subtitle track and uses it
   as the lyrics source. Captions are fetched with the page's headers, so
   login-gated tracks work.

WAV has no lyrics field and keeps only its basic RIFF INFO tags. Lyrics keep
their line breaks and are bounded to 15,000 characters; other tag values are
trimmed to 240. The "Original stream" audio option stays byte-for-byte untouched
and gets no tags.

Tick **Get lyrics** on the **Audio** tab to write a second file beside the
audio (for example `Artist - Title.lrc`). It uses timed LRC lines when the
source supplies them and plain lyrics otherwise. **Get lyrics** is a
verification step, not a best-effort afterthought: the web page preflights
`/api/lyrics` before `/api/prepare`, and `/api/prepare` rejects an audio request
carrying `lyrics_sidecar` when no lyrics were found, so audio is never saved
without the requested `.lrc`. If the song has no lyrics, untick **Get lyrics**
to download the audio alone. On a playlist, every selected audio entry is
checked before the batch starts. The sidecar works even when tag embedding is
off and for WAV or original-audio downloads, where lyrics cannot be stored
inside the file, and its automatic save starts in the same click gesture as the
audio. On the **Video** tab, choose a caption language and **SRT** or **VTT**
and the preview confirms the exact subtitle filename before the media starts.
Caption URLs are fetched with the page's headers, so login-gated tracks work,
and WebVTT/JSON3 sources are converted to SubRip when needed. Nothing is burned
into the video and no extra server-side copy is kept. The two options stay
separate: audio requests never fetch subtitle sidecars and video requests never
fetch lyrics.

The preview page runs the same lookup before a download starts. Each audio card
shows **Synced lyrics**, **Lyrics** or **No lyrics** when a description block,
LRCLIB match or caption track is available, next to **Cover art** / **No
cover**. Clicking a download opens a confirmation panel with the filename,
quality, size and the lyrics or subtitle/caption status; nothing is streamed
until **Confirm download** is pressed. Video links list manual subtitles and
auto-generated captions, and the extras card discloses when a matching companion
file will follow the main download. If the browser blocks an automatic
companion save, the completion panel keeps **Save .lrc** and **Save subtitle**
buttons available.

The **Audio** tab also has a **Cover shape** control. **Auto** follows the
source aspect ratio (wide artwork stays landscape, tall artwork stays portrait,
and nearly square artwork keeps the square tile every player understands).
**Landscape** crops to 16:9, **Portrait** to 9:16 and **Square** to 1:1; the web
app does this with ffmpeg and the Android app with its own decoder before
embedding.

The **Images** tab has the same shape control for downloads. **Auto** keeps the
original photo and format; the explicit shapes centre-crop to a JPEG so a
carousel photo can be saved as a wallpaper or social tile. Picking a shape
reshapes the carousel and every row thumbnail to the output aspect ratio and
centre-crops the picture, so it previews the real download like an image
editor. Each row updates its size caption at the same time, so the picker shows
exactly what will be written to disk rather than the upload's metadata size. The
carousel has visible side arrows with a light button and a dark-grey chevron so
they never disappear into the dark backdrop, and the confirmation panel lets you
rename the file before it starts. The extension is chosen by the plan, so a
selected format can never change underneath the name. When a title contains a
pipe (`Song | Movie | Label`), the saved filename keeps only the part before the
first `|`; companion `.lrc` and subtitle filenames follow the same base name.

### Optional AI lyrics and tags

The audio tab has opt-in AI checkboxes and the **Get lyrics** sidecar option.
Nothing is sent to Groq unless an AI option is ticked, and the API key never
reaches the browser. Transliteration of non-Latin lyrics does not use Groq and
needs no key; it calls the public Aksharamukha web API only when a `.lrc` is
requested.

- **AI lyrics** checks the description first. The deterministic parser, then
  Groq `openai/gpt-oss-20b`, return the song's own lyrics before any free
  lyrics database; a Groq candidate is accepted only when its lines actually
  appear in the description. When no description lyrics exist, ReelRelay
  extracts up to 10 minutes of mono audio locally with ffmpeg and transcribes it
  with `whisper-large-v3`. Timed Whisper segments become LRC lines, and the text
  model may add punctuation and capitalization but may not add, remove,
  translate or paraphrase words. If a formatted segment changes the recognized
  words, the raw transcript is kept. Lyrics stay in their original language;
  the description prompt asks only for that, translation/romanized blocks are
  filtered out in code, and the text model is told never to translate.
  The mono sample is written to the OS temp directory and deleted in a `finally`
  block as soon as the request finishes.
- **Get lyrics** uses the same description-first, LRCLIB and captions lookup,
  then asks Whisper for timings when AI lyrics are enabled and the description
  already supplied the words. The published description lines are kept and
  placed on Whisper's timeline, so a poor transcript cannot replace the real
  lyrics. If transcription fails, the untimed description text is still saved.
- **Phonetic `.lrc`** is part of the explicit **Get lyrics** option on both web
  and Android. When the resolved lyrics use a non-Latin script (Telugu, Tamil,
  Devanagari and other Indic scripts), ReelRelay transliterates each non-Latin
  lyric line separately with the
  [Aksharamukha](https://www.aksharamukha.com/) public web API (target
  `RomanColloquial`) so each line is spelled with plain English letters exactly
  as it sounds. This is transliteration, never translation: the language and
  meaning stay the same, English and other Latin-script words are untouched,
  timings and punctuation are preserved, and every line is checked so a
  translated, partial or script-retaining answer is repaired or rejected as a
  whole instead of saving mixed output. If Aksharamukha is unavailable, the
  original script is kept rather than losing text. The sidecar is sent as a
  download named with `.lrc`, so browsers save it as `.lrc` rather than
  `.lrc.txt`; Android saves it beside the audio. Embedded tags keep the
  original script on both platforms, and no Groq key is required for the
  transliteration.
- **Fill Tags** reads only the description. It applies the song's
  own title (never the video title), album/movie, composer, artists, publisher,
  copyright, year and genre, but only when the value is explicitly present
  (genre may be a clearly marked inference). Song facts from the description
  are authoritative, so the web button and the Android switch replace a stale
  video title and use the song name for the saved file.
- **Inline result tags** sit beside those two labels on web and Android. With
  **Get lyrics** ticked, a small tag shows `checking...` and then `found` or
  `not found`; with **Fill Tags** ticked, one chip per changed field lists the
  names actually filled (for example `album`, `artist`, `composer`). Both checks
  run asynchronously, the web page shares one cached lyrics lookup between the
  tag and the pre-download check, and Android runs the work on
  `Dispatchers.IO` without blocking the screen.

The result is cached in memory for the server session, including "no lyrics",
so reopening the confirmation dialog or clicking Download does not call Groq
again. Audio longer than `GROQ_MAX_AUDIO_SECONDS` (10 minutes) and video
downloads never use AI. If ffmpeg or `GROQ_API_KEY` is missing, the AI
checkboxes stay disabled and the audio download still works normally; **Get
lyrics** and its Aksharamukha transliteration continue to work without a key.

```ini
GROQ_API_KEY=gsk_your_key_here
# optional
GROQ_WHISPER_MODEL=whisper-large-v3
GROQ_TEXT_MODEL=openai/gpt-oss-20b
REELRELAY_AI_LYRICS=true
REELRELAY_LYRICS_SYNCED=true
```

Synchronized lyrics are written for players that support them: MP3 keeps a
plain `USLT` field, adds a timed `SYLT` frame and stores the LRC text in
`TXXX:LYRICS` for foobar2000-style plugins. FLAC keeps `LYRICS` (timed) plus
`UNSYNCEDLYRICS` (plain), and M4A writes the LRC text to `©lyr`. Set
`REELRELAY_LYRICS_SYNCED=false` to store plain text only.

### Concurrency and caching

- A `threading.BoundedSemaphore` limits active downloads to
  `MAX_CONCURRENT_DOWNLOADS`; excess requests get HTTP `429`.
- Streams go through `core/accelerator.py`: a pool of `PARALLEL_CONNECTIONS`
  workers fetches `Range` segments into a `PARALLEL_WINDOW_MB` memory window,
  and ffmpeg or the relay reads the result from a token-guarded `127.0.0.1`
  URL. The segment size adapts to the file, targeting about four segments per
  connection between `PARALLEL_SEGMENT_MIN_MB` (2) and
  `PARALLEL_SEGMENT_MAX_MB` (10): small files keep small pieces for more
  parallelism, while multi-gigabyte 8K files use fewer, larger requests to
  amortise request setup and TCP slow start. Bounded segments avoid origins that
  reject ffmpeg's open-ended range with HTTP 403; the proxy shrinks a segment
  when a large span is refused and uses one connection when
  `PARALLEL_DOWNLOADS=false`.
  `PARALLEL_MAX_CONNECTIONS` caps the whole process, and the proxy shuts down
  with the stream. Nothing touches the disk.
- Every blocking step - yt-dlp extraction, playlist listing and sampling, plan
  building, stream preparation, lyrics and AI lookups, tag enrichment,
  romanization and caption fetch/conversion - runs in Starlette's threadpool
  (`run_in_threadpool`), so async routes never block the event loop. The
  preview page awaits its lyrics, tags, prepare and progress requests
  asynchronously; Android runs lyrics lookup, downloads, image fetches,
  MediaStore publishing and Groq calls on `Dispatchers.IO` / `viewModelScope`
  with no `runBlocking`.
- Metadata is cached in a small thread-safe LRU-style cache with a TTL.
- Progress is in memory only and per process. Run **one** worker: multiple
  Uvicorn workers would split the cache, progress registry and semaphore.

## Android app

`android/` contains a standalone Kotlin app for Android 7.0+ (API 24+) that
does not need a PC. It bundles yt-dlp's Python runtime and ffmpeg through
[youtubedl-android](https://github.com/yausername/youtubedl-android), so
extraction, merging and audio conversion all run on the phone.

- Paste a link or share one from the YouTube, Instagram or Facebook app.
- The app shows the thumbnail, title, duration and an inline ExoPlayer preview
  of the smallest progressive stream, with **Copy link** and **Share** buttons
  for the loaded post above the download tabs. **Copy link** copies the
  canonical page URL and confirms with a short snackbar; **Share** opens
  Android's share sheet.
- Instagram and Facebook story links and Facebook `/share/` links are
  recognised alongside posts, reels, IGTV and watch links.
- The download panel mirrors the desktop page with three tabs — **Video**,
  **Audio** and **Images** — and a download button on every row. The tabs show
  their option counts, empty tabs are disabled, and the row you saved changes to
  a green **Downloaded** badge so the result is obvious.
- The format catalogue mirrors the desktop catalogue: the same heights (up to
  8K), up to three codec families per height (H.264, H.265, AV1, VP9),
  fps/HDR/Portrait badges, estimated sizes, a starred suggestion, and the five
  audio profiles (MP3 320, MP3 192, M4A 256, FLAC, WAV). Instagram/Facebook,
  which usually expose a single progressive file, get their audio extracted
  from that file.
- Instagram photo posts and carousels work too. The **Images** tab lists every
  carousel slide at its original resolution with a download button, numbers
  carousel filenames so the order survives, and offers a **Cover image** for a
  normal video link. Image-only posts no longer fail with "no downloadable
  formats"; extraction reads yt-dlp's raw JSON so carousel entries and the
  original thumbnail size are preserved.
- YouTube community posts work as well. A `/post/…` link is read from the post
  page itself, so photo posts and carousels appear in the **Images** tab at the
  original upload size, while a post with an attached video is downloaded with
  the normal video and audio options.
- Instagram, Facebook and YouTube frequently require a logged-in session for
  private posts, Reels, carousels, Videos, age-restricted or members-only
  content. Sign in on the **Settings** screen and the app captures the resulting
  cookies from an in-app WebView, keeping them in private storage for both
  extraction and download. Instagram, Facebook and YouTube each have a separate
  jar, so signing in to one never disturbs the others, and each gets its own
  **Sign out** action while a saved session turns its login button into
  **Refresh**. A user-exported `cookies.txt` import works too. Failures caused by
  login requirements, rate limits or region locks are explained in plain
  language instead of a raw yt-dlp traceback. The sign-in page has a compact
  top row with a back arrow, the platform name and a small **Save** button at
  the top right. Tapping **Save** keeps the page open, writes the cookies and
  changes the button to **Saved**; closing the page with the back arrow returns
  to Settings with the refreshed session. Inside that sign-in browser, a site's
  own share action (including YouTube's) opens a small chooser with **Copy
  link** and **Share**, and clipboard writes fall back to the Android
  clipboard if the WebView rejects the Clipboard API. Public YouTube watch links are never
  turned into an image-only post when a signed-in cookie jar yields only
  storyboard formats: extraction retries cookie-less with the visionOS client
  and reports a clear "no downloadable formats" message if the video still has
  no usable stream.
- A **Settings** screen mirrors the desktop environment as dropdowns: maximum
  video height, parallel downloads on/off, connections per file and the adaptive
  segment bounds. The optional Groq API key is encrypted with the Android
  Keystore and never leaves the phone.
- Paste a YouTube playlist link (including `watch?v=…&list=…`) to queue it. The
  first three entries are probed to offer the heights the playlist really has
  (falling back to the standard 4K/1440p/1080p/720p/480p/360p heights), then one
  video quality or audio profile is applied to every entry. Files download one
  at a time — extraction, muxing and audio conversion never run concurrently —
  and a failing entry is skipped and reported while the rest continue. The web
  playlist picker mirrors this flow, including selection, quality rules,
  sequential progress, companion files and the final summary. Every entry is
  extracted like a separate single request, so its own title names the file and
  its own channel, description, tags, captions and lyrics fill the file; the
  shared playlist title and channel are never embedded. Android skips the
  filename prompt for playlists, and the web confirmation hides the shared
  filename field and tag editor with a per-video naming note instead. The first
  100 videos of a playlist are queued. Each queued entry has a
  checkbox and a **Select all** switch, so a quality row downloads only the
  ticked videos; Settings can tick the whole list by default. When **Get
  lyrics** is on for an audio playlist, every selected entry is checked for its
  own `.lrc` before the batch starts; a missing song rejects the playlist with a
  plain message so audio is never saved without the requested lyrics.
- The extras card follows the selected tab: **Get lyrics** appears under
  **Audio** and creates a `.lrc`, while **Save subtitles** appears under
  **Video** and offers the available manual and auto-generated languages plus an
  **SRT**/**VTT** switch. The **Get lyrics** label shows a `found` / `not found`
  tag and **Fill Tags** lists the field names it filled, using the same inline
  chips as the web page and background lookups on `Dispatchers.IO`. Subtitles always come from YouTube's own caption list;
  Groq is never used for them, and the card says plainly when a video has no
  subtitles. Sidecars are published to `Downloads/ReelRelay` beside
  the saved media, use the same base name, and honour the filename typed in the
  download dialog. Lyrics are resolved once from the description, LRCLIB or the
  video's own captions and used for both the embedded tags and the `.lrc` file.
  Non-Latin lyrics in the `.lrc` are transliterated into plain English letters
  with the public Aksharamukha web API (never translated, never Groq); embedded
  tags keep the original script. Caption tracks are fetched with the page's
  headers and converted from WebVTT/JSON3 when SubRip is selected. Nothing is
  burned into the video, and the Groq key is used on the phone only for opt-in
  AI lyrics/Whisper timings or AI tag fill.
- Audio profiles are tagged like the desktop app: title, channel as
  artist/album artist and the source page as comment. MP3, M4A and FLAC also get
  the video thumbnail as embedded cover art (WAV keeps the tags but has no cover
  block). The **Audio** tab offers **Auto**, **Landscape**, **Portrait** and
  **Square** cover shapes; Auto follows the thumbnail's aspect ratio, so a wide
  image is no longer forced into a square. Cover embedding is best-effort — if
  the artwork cannot be decoded the audio is still written with its tags.
- The **Images** tab offers the same four shapes for photos. Auto keeps the
  original bytes; the other choices centre-crop to a JPEG. Picking a shape
  reshapes the preview strip and row thumbnails to the output ratio, so the
  picture itself previews the crop. Each row also shows the exact resolution
  and format the selected shape will save (for example
  `404×720 JPG · cropped`), and the filename dialog repeats it. To keep that
  honest, the app reads the real image header with a ranged request when a
  thumbnail's metadata differs from the bytes the CDN serves. A horizontal
  preview strip with side arrows appears for carousels, and every download
  opens a filename dialog prefilled with the media title. Slides and row
  thumbnails follow each photo's real aspect ratio, and Settings offers
  **Compact**, **Comfortable** and **Wide** carousel sizes; the web Images tab
  has the same three choices.
- High-resolution tracks are fetched over parallel `Range` connections, the same
  trick the desktop app uses, then remuxed on the phone by the bundled ffmpeg.
  Segments are sized from the file size — about four per connection, clamped
  between the configured 2 MiB and 10 MiB bounds — so an 8K stream does not
  spend all its time on request setup. If a stream cannot be split, yt-dlp
  handles it automatically.
- One monotonic progress bar spans the whole job: parallel segments, yt-dlp
  fallback, separate video and audio tracks, cover embedding and the final
  save. It never walks backwards or fills once per track, and the screen stays
  awake while a download runs.
- Finished files are published through MediaStore to `Downloads/ReelRelay`
  (MediaStore on Android 10+, public Downloads plus a permission prompt below
  that).

Build it locally with JDK 17 or newer and the Android SDK:

```bash
cd android
./gradlew testDebugUnitTest assembleDebug
# android/app/build/outputs/apk/debug/app-debug.apk
```

The first build downloads Gradle 8.14.3 and the Android dependencies, so allow
a few minutes. The APK stays around 60 MB because it targets `arm64-v8a` by
default — the architecture of every current phone — while still bundling the
Python runtime, yt-dlp and ffmpeg. Add more ABIs only if you need them:

```bash
./gradlew assembleDebug -Preelrelay.abis=arm64-v8a,armeabi-v7a
./gradlew assembleDebug -Preelrelay.abis=arm64-v8a,armeabi-v7a,x86,x86_64  # ~200 MB
```

The app ships its own current yt-dlp at `android/app/src/main/res/raw/ytdlp`
(overriding the older copy inside youtubedl-android), because YouTube rejects
stale extractors with `HTTP 403` on high-resolution formats and older player-JS
handling can hang on the bundled QuickJS runtime. When you refresh that file,
also bump `BUNDLED_YTDLP_VERSION` in `ReelRelayApp.kt` so existing installs
replace the extracted copy on the next launch. `BundledYtDlpTest` fails if the
constant and the zipapp disagree.

CI builds the default arm64 APK on every push and uploads it as the
`reelrelay-android-debug` artifact. Release signing is intentionally not
configured: sideload the debug APK, or add your own keystore for a release
build.

## Testing

Install the development dependencies and run the suite:

```bash
pip install -r requirements-dev.txt
python -m pytest -q
```

The tests are completely offline:

- synthetic yt-dlp payloads in `tests/conftest.py`;
- a fake HTTP origin for relay and range-resume tests;
- monkeypatched ffmpeg availability, so no local binary is required.

Coverage areas include URL validation and platform detection, a per-platform
format matrix (YouTube watch/Shorts/live/community post, Instagram
post/reel/story/IGTV, Facebook watch/reel/story/share), playlist recognition,
listing, picker rules and route guards, metadata derivation, format discovery,
progressive-only media, download planning, pipe-stripped filenames and matching
sidecar stems, short-video lyrics and caption/subtitle sidecars, Fill Tags
overrides and AI-enriched metadata, the ID3 writer, lyrics resolution and
Aksharamukha transliteration (with the API mocked), async route threadpool
boundaries, progress snapshots, and `RelayStream` resume logic. Android JVM
unit tests cover format catalogues, tags, captions, lyrics, filename and
sidecar naming, platform/share helpers, cookie login and coroutine IO
boundaries.

CI runs the same suite on Ubuntu and Windows with Python 3.11 through 3.15,
byte-compiles `main.py` and `core/`, and validates the PowerShell launchers on
Windows.

### Adding tests

- Add a regression test for every bug fix.
- Keep new tests offline — never call a live platform or CDN.
- Prefer the shared fixtures in `tests/conftest.py`.
- For ffmpeg-dependent code, monkeypatch `config.FFMPEG_OK` and
  `config.FFMPEG` rather than requiring ffmpeg.

## Development workflow

```bash
git switch -c feat/my-change
# edit code and tests
python -m pytest -q
git commit -m "feat: describe the change"
```

Run with auto-reload while developing:

```bash
uvicorn main:app --reload --host 127.0.0.1 --port 8080
```

Guidelines:

- Python 3.11+, type hints on public functions, four-space indentation.
- Keep the plan/execute split: validate in `build_plan()`, stream in
  `prepare_stream()`.
- Never write media to disk and never log cookies or authenticated URLs.
- Keep platform-specific logic in `core/ytdlp.py`; keep the UI free of build
  tooling.
- Update `.env.example` and this README when adding a setting.
- Update `CHANGELOG.md` for user-visible changes.

See [CONTRIBUTING.md](CONTRIBUTING.md) for the full guide, commit conventions
and pull-request checklist.

## Troubleshooting

| Symptom | Likely cause | Fix |
| --- | --- | --- |
| `Python was not found` | Python missing from `PATH` | Install Python 3.11+, tick **Add Python to PATH**, reopen the terminal. |
| Launcher closes immediately | Startup error | Run `scripts\run-reelrelay.bat` from a terminal to see the traceback. |
| Browser does not open | Port busy or slow start | Open `http://127.0.0.1:8080` manually; the launcher prints the chosen port. |
| `ffmpeg was not found` | Binary missing | Install ffmpeg and restart the app. |
| `Failed building wheel for pydantic-core` / `httptools` | A free-threaded (`3.13t`) or unsupported Python build has no prebuilt wheels | Install a standard Python 3.11–3.15 build, delete `.venv`, and start the launcher again. |
| `Sign in to confirm you're not a bot` | IP reputation / platform challenge | Update yt-dlp first. Public media may work later; private media needs your own cookie file. |
| `Media link expired` | CDN URL TTL | Reload the preview and download again. |
| Download stalls at 0% | ffmpeg preparing output | Wait for the first byte; the UI detects stalls. Try a lower quality if it persists. |
| 429 response | Concurrency limit reached | Wait for a download to finish or raise `MAX_CONCURRENT_DOWNLOADS`. |
| 4K/8K download slower than expected | CDN per-connection throttle | Keep `PARALLEL_DOWNLOADS=true` and raise `PARALLEL_CONNECTIONS` (up to 32). |
| Instagram/Facebook public post fails | Extractor or IP blocking | Update yt-dlp; retry later; a proxy may help. |
| Progress jumps back to "check your downloads" | Instance restarted or token expired | The download may still complete in the browser; check your downloads folder. |
| Antivirus flags the launcher | Unsigned PowerShell script | Allow the script for this folder; it only starts the local app. |

Capture a diagnostic snapshot while the app is running:

```bash
python scripts\health_check.py
```

## Privacy and security

- **No telemetry.** No analytics, accounts, crash reporting or cloud storage.
- **No media retention.** Files are streamed to the browser; the app keeps no
  copy. The only exception is the temporary mono MP3 sample used for opt-in AI
  lyrics, which lives in the OS temp directory and is deleted immediately after
  the Groq request.
- **Loopback binding.** The server binds to `127.0.0.1`. Do not expose it to the
  internet without authentication and TLS.
- **Cookies are optional.** A cookie file is read only from
  `YTDLP_COOKIES_FILE`, never logged, and never written into the repository.
- **Credential hygiene.** `.env` and cookie files are git-ignored. Use a
  throwaway account for authenticated tests.
- **Optional AI is opt-in.** Groq is contacted only when an AI checkbox is
  ticked. Audio or description text is sent to Groq for that request; the key
  is read from `.env`, used server-side only, and never returned to the browser.
- **Transliteration is separate.** When non-Latin lyrics are saved as a `.lrc`,
  only the non-Latin lyric lines are sent one at a time to the public
  Aksharamukha web API for phonetic transliteration; no Groq key or account is
  involved.
- **Dependency updates.** Dependabot watches pip and GitHub Actions; yt-dlp
  should be updated regularly because platforms change often.

Report vulnerabilities privately through
[GitHub Security Advisories](https://github.com/gullipalli-nagabhushan/ReelRelay/security/advisories/new).
See [SECURITY.md](SECURITY.md) for scope, response expectations and a hardening
checklist.

### Public hosting

ReelRelay is **not** designed as a public service. It has no authentication,
no per-user isolation, no persistent job queue, and a datacenter IP is likely to
be challenged by the platforms. If you self-host anyway, put it behind a
reverse proxy with HTTPS and authentication, restrict access by firewall, and
run one worker.

## Frequently asked questions

### Do I need an account or a subscription?

No. ReelRelay is free, local and has no sign-up. A platform account is only
relevant for media that requires one, such as age-restricted or private posts.

### What is the highest quality I can download?

Up to 4320p (8K) when the source offers it. A 1080p upload cannot become 8K.
High resolutions usually need ffmpeg to merge separate video and audio streams.

### Where do my files go?

Wherever your browser saves downloads, normally your **Downloads** folder.
ReelRelay itself writes no media anywhere.

### Why does it say "sign in required" or "age-restricted"?

The media is private, age-gated or members-only. If it is your own account,
export a Netscape `cookies.txt` and set `YTDLP_COOKIES_FILE`. If it belongs to
someone else and is private, there is no legitimate workaround.

### It says ffmpeg is missing. What now?

Install it with `winget install Gyan.FFmpeg` (Windows), `brew install ffmpeg`
(macOS), or `sudo apt install ffmpeg` (Debian/Ubuntu), then restart ReelRelay.
Single-file video and original audio still work without ffmpeg.

### Can I download just the audio?

Yes. Choose MP3, FLAC, M4A, WAV or the untouched original stream. MP3 and FLAC
provide the most reliable cover art; the **Images** tab also offers the cover
image itself.

### Is downloading videos legal?

It depends on your jurisdiction and the content. Save only material you own,
material under a permissive licence, or material you have permission to
download. Respect copyright law and each platform's terms. You are responsible
for your use of the tool.

### How do I update yt-dlp?

```bash
python -m pip install -U yt-dlp
```

Then restart the app. If a previously working link fails, update yt-dlp first.

### How do I uninstall it?

Delete the repository folder and both desktop shortcuts. Nothing is installed
system-wide. Browser downloads are separate files and are not touched.

## Contributing

Contributions are welcome. Read [CONTRIBUTING.md](CONTRIBUTING.md) and the
[Code of Conduct](CODE_OF_CONDUCT.md) before opening a pull request.

Good first issues:

- add a synthetic test for an uncovered extractor shape;
- improve a user-facing error message;
- document a platform quirk;
- add a test for a new audio profile or container.

Please keep the local-first, zero-storage design intact. Pull requests that
write media to disk, add telemetry, or expose the app publicly by default will
not be merged.

## License

Released under the [MIT License](LICENSE).

Copyright © 2026 Gullipalli Nagabhushan.

## Acknowledgements

- [yt-dlp](https://github.com/yt-dlp/yt-dlp) — extraction and format discovery.
- [FastAPI](https://fastapi.tiangolo.com/) and [Starlette](https://www.starlette.io/) — web framework and streaming responses.
- [httpx](https://www.python-httpx.org/) — relay transport.
- [ffmpeg](https://ffmpeg.org/) — muxing, transcoding and cover art.
- [Bootstrap](https://getbootstrap.com/) and [Bootstrap Icons](https://icons.getbootstrap.com/) — UI.
- [pytest](https://pytest.org/) — offline test suite.
