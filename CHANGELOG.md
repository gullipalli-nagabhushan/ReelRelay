# Changelog

All notable changes to ReelRelay are documented here.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project uses [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added

- Inline status tags beside **Get lyrics** and **Fill Tags** on web and Android.
  **Get lyrics** shows `checking...`, `found` or `not found` from a background
  availability lookup (shared with the web pre-download check), and **Fill
  Tags** shows a chip for each field name it actually changed, such as `album`,
  `artist` and `composer`. Original switch ids and labels are unchanged, and
  Android keeps the lookups off the main thread.
- **Copy link** and **Share** actions on the web preview header (beside **Open
  original**, including the fallback player) and on the Android preview card.
  The web uses the native share sheet when the browser supports it and falls
  back to copying the canonical link; clipboard copying also falls back to the
  legacy selection copy when the Clipboard API is unavailable or blocked. The
  temporary textarea is always removed. Android copies the canonical page URL
  via the clipboard with a snackbar confirmation, or opens the system share
  chooser with the media title as the subject.
- Web YouTube playlists at parity with Android. A playlist link (including
  `watch?v=…&list=…`) renders a picker that lists every entry with a checkbox, a
  **Select all** switch (on by default on the web, mirroring the Android
  setting) and a duration; the first three entries are sampled for the heights
  the playlist really offers, with the standard 2160/1440/1080/720/480/360
  fallback. Video rows offer the sampled heights and audio rows offer the five
  audio profiles; the ticked entries download sequentially with one rule
  resolved server-side per entry, per-entry names, `position/total` progress,
  companion files (lyrics only on audio, subtitles only on video), and a final
  summary with saved/missing/problem counts and up to three skipped titles.
  Single-video routes reject playlist URLs with HTTP 400, and the landing-page
  hint and detection now recognise playlist links.
- **Get lyrics** verification on web and Android. Ticking the audio extras option
  now looks up and verifies lyrics before any audio is fetched; the web page
  preflights `/api/lyrics` before `/api/prepare`, `/api/prepare` rejects an
  audio download with `lyrics_sidecar` when no lyrics exist, and Android checks
  single videos and every selected playlist entry before starting the batch.
  A missing song rejects the download with a plain message so audio is never
  saved without the requested `.lrc`, and the `.lrc` download starts in the same
  click gesture as audio.
- Lyrics lookup now checks the video's own YouTube captions after the
  description and LRCLIB. LRCLIB is queried with smart tag queries built from
  the title, description and resolved metadata, and audio tags (especially
  artist, composer and album) are filled accurately from those sources before
  lookup. Both web and Android follow the same description → LRCLIB → captions
  order, and captions are only used as a lyrics source when free lookup fails.
- Android YouTube sign-in. **Settings → Sessions** now has a YouTube row that
  opens Google's YouTube sign-in in the in-app WebView, stores the cookies in a
  dedicated jar and sends that jar only to YouTube/Google extraction and
  downloads, matching the existing Instagram and Facebook session flow.
- Phonetic transliteration moved from Groq to the public
  [Aksharamukha](https://www.aksharamukha.com/) web API on web and Android.
  Telugu, Tamil, Devanagari and other non-Latin lyrics in a saved `.lrc` are
  spelled with plain English letters via `RomanColloquial` with no Groq key
  needed; embedded tags keep the original script. Output is never a translation:
  each line is checked, repaired or the whole answer rejected, and the original
  script is kept if the service is unavailable. No `aksharamukha` package
  dependency is required.
- Lyrics sidecars in the web and Android apps. The audio extras card can save
  the resolved lyrics as a `.lrc` file next to an audio download, so players
  that read timed lyrics can display them without touching the media file. The
  sidecar uses the media's base name, follows a renamed download, and works even
  when tag embedding is off or the container cannot hold lyrics (WAV). On
  Android it is published beside the saved file in `Downloads/ReelRelay`, and
  playlist downloads write one per entry.
- Subtitle sidecars in the web and Android apps. The video extras card lists
  manual and auto-generated captions by language, and one track can be saved as
  a separate `.srt` or `.vtt` file next to the video. Caption URLs are fetched
  with the page's headers so login-gated tracks work, WebVTT and JSON3 sources
  are converted when SubRip is selected, and nothing is burned into the video.
  The preview confirms the exact companion filename before the transfer starts.
  Caption codes are normalised to their base language, so Facebook's `hi_FB`
  track is listed as Hindi and fetched correctly.
- The extras card now follows the active tab: lyrics are offered for audio
  downloads and subtitles for video downloads, never mixed together. After a
  transfer finishes, explicit **Save .lrc** and **Save subtitle** buttons remain
  available in case the browser blocks the automatic companion download.
- The Windows launcher now runs ReelRelay in its own console window. The
  desktop shortcut opens that console, the server log and live requests appear
  inline, and closing the window or pressing Ctrl+C stops the app. Starting the
  shortcut again while a copy is running only reopens the browser. Shortcut
  setup creates only the **ReelRelay** start icon; the old **Stop ReelRelay**
  icon and the `-Stop` background control are gone.
- Shape changes now redraw the photo itself. The web carousel and Images rows,
  and the Android preview strip and rows, reshape to the selected output aspect
  ratio and centre-crop like an editor's crop preview, instead of only changing
  the size caption.
- Carousel arrows are now a light circular button with a dark-grey chevron, so
  they no longer blend into the near-black preview background.
- The image preview matte now uses that same light tone, so the areas around a
  letterboxed portrait or square photo — and any image that is still loading or
  unavailable — show a soft grey frame instead of empty black boxes. The slide
  caption became a compact dark pill so it stays readable on the light matte.
- Image download sizes are shown before downloading. Every Images row now
  states the exact resolution, format and crop state the selected shape will
  save (for example `404 × 720 JPG · cropped`), and the web confirmation panel
  and Android filename dialog repeat it. Because thumbnail metadata can
  disagree with the bytes a CDN actually serves — YouTube often lists a
  `maxresdefault` as 1920×1080 while serving 1280×720 — the server reads the
  real image header from the first 64 KiB, and Android does the same with a
  ranged OkHttp request. Crop dimensions are rounded down to even pixels to
  match ffmpeg's JPEG output exactly.
- Square cover shapes, Images-tab shape controls and editable filenames. The
  **Audio** and **Images** tabs on web and Android now offer Auto, Landscape
  (16:9), Portrait (9:16) and Square (1:1); image downloads are centre-cropped
  to JPEG when a concrete shape is chosen, while Auto keeps the original bytes.
  Carousels gained visible side arrows on both platforms, and every download
  opens a filename field prefilled with the media title. The server keeps the
  plan's real extension when applying a rename.
- YouTube community posts. `/post/…` links now preview and download in the web
  and Android apps: photo posts and carousels appear in the **Images** tab at the
  original upload size, and a post with an attached video is handled by the
  normal video extractor. yt-dlp cannot read `/post/` URLs, so the post page is
  parsed directly; text-only and poll posts explain that there is no media.
- Adaptive ranged-download segment size. The accelerator now sizes each HTTP
  `Range` segment from the file size, targeting about four segments per
  connection and clamping between `PARALLEL_SEGMENT_MIN_MB` (2 MiB) and
  `PARALLEL_SEGMENT_MAX_MB` (10 MiB). Small downloads keep 2 MiB pieces so more
  connections stay busy; multi-gigabyte 8K streams grow toward 10 MiB and spend
  less time on request setup and TCP slow start. The old fixed
  `PARALLEL_SEGMENT_MB` setting is replaced by the two new bounds.
- Instagram photo posts and carousels. Image-only posts no longer fail with
  "There is no video in this post"; the extractor keeps their image candidates,
  the per-post title becomes "Photo by …" (or "Post by …" for a carousel), and a
  new **Images** tab lists every carousel item at its original resolution.
- Cover-image downloads in the web app. Any video or audio link now also offers
  its best thumbnail as a **Cover image** in the **Images** tab, and the same
  artwork is embedded in MP3 and FLAC audio.
- Optional AI lyrics and tag enrichment in the web app, powered by Groq and
  disabled unless a checkbox is ticked. `whisper-large-v3` transcribes up to
  10 minutes of audio and returns timed LRC lines; `openai/gpt-oss-20b` checks
  the description first for verbatim lyrics, formats the transcript without
  inventing words, and fills song tags only from facts stated in the
  description. Results (including "no lyrics") are cached for the server
  session, retries are bounded, and the API key stays server-side. Add
  `GROQ_API_KEY` to `.env` to enable the controls; without it the audio download
  behaves exactly as before.
- Synchronized lyrics across players. MP3 now keeps a plain `USLT` and adds a
  timed `SYLT` frame plus `TXXX:LYRICS`; FLAC writes timed `LYRICS` alongside
  plain `UNSYNCEDLYRICS`, and M4A stores LRC in `©lyr`. Plain lyrics remain the
  fallback, and `REELRELAY_LYRICS_SYNCED=false` restores plain-only output.
- `GET /api/lyrics` resolves lyrics once for the preview and caches the outcome;
  `GET /api/tags` previews description-derived tag suggestions. `/api/prepare`
  and `/download` accept `ai_lyrics` and `ai_tags` and reuse the same cache.
- Lyrics and complete audio identifiers in the web app. Audio downloads now
  embed the video description's lyrics block, or a title/artist/duration-matched
  plain-text result from LRCLIB for music links, in MP3 (`USLT`), FLAC
  (`LYRICS`) and M4A (`©lyr`). MP3 files also gain the missing `COMM` source
  comment. Copyright, publisher, ISRC, disc number and track/disc totals are
  extracted from the source and written to every format that supports them,
  exposed in the preview tag editor, and accepted as `/api/prepare` and
  `/download` overrides. WAV keeps its existing basic RIFF tags and skips lyrics.
- Download confirmation in the web app. Clicking a video or audio download now
  resolves the plan first and shows whether lyrics (audio) or subtitles and
  captions (video) are available, together with the filename, quality and size.
  The transfer only starts after **Confirm download**. Audio format cards also
  show a **Lyrics** or **No lyrics** chip based on the real extraction result,
  next to **Cover art** / **No cover**, instead of a generic "when available"
  badge.
- Desktop-parity format catalogue in the Android app. The picker now shows up to
  three codec families per height (H.264, H.265, AV1, VP9) with fps, HDR and
  Portrait badges, estimated file sizes, a starred 1080p H.264 suggestion and
  the five desktop audio profiles (MP3 320, MP3 192, M4A 256, FLAC, WAV).
  Two-line rows replace the plain label list.
- Cookie import in the Android app: pick a browser-exported `cookies.txt` and it
  is copied into private storage and passed to yt-dlp, which unlocks
  login-only Instagram Reels and Facebook videos.
- YouTube playlist downloads in the Android app. A playlist link is listed
  without downloading, briefly probed for its real heights, and then every
  entry is fetched one by one with the chosen video quality or audio profile.
  Failed entries are skipped and reported, the download button shows the queue
  size, and the first 100 videos are queued.
- Audio tags and cover art in the Android app. Audio files now carry the video
  title, the channel as artist/album artist, the source page as comment, and —
  for MP3, M4A and FLAC — the thumbnail as embedded cover art, matching the
  desktop app. WAV keeps the tags without a cover block, and a cover that cannot
  be decoded never discards the audio.
- Platform `Origin`, `Referer`, `Accept-Language` and `Cookie` headers are sent
  for direct Instagram/Facebook CDN downloads, matching the desktop app.
- Human-readable Android errors for private posts, login requirements, rate
  limits, age restrictions, region locks, deleted posts and live streams instead
  of raw yt-dlp output.
- Photo posts, carousels and cover images in the Android app. Extraction now
  reads yt-dlp's raw JSON so carousel entries and thumbnail dimensions survive;
  an **Images** card lists every slide at its original resolution, numbers
  carousel filenames, and offers a **Cover image** for ordinary video links.
  Image-only posts no longer fail with "no downloadable formats".
- A Settings screen in the Android app. Max video height (8K through 144p),
  parallel on/off, connection count and the adaptive 2-10 MiB segment bounds are
  exposed as dropdowns, mirroring the desktop `.env`. The Groq API key is stored
  with the Android Keystore, and YouTube/Instagram/Facebook sign-in happens in an
  in-app WebView that exports only the resulting session cookies.
- The desktop adaptive segment rule is now shared by the Android accelerator:
  about four segments per connection, clamped between the configured minimum and
  maximum and rounded down to a whole MiB.
- Parallel-range download accelerator. High-resolution streams that ffmpeg
  must mux are fetched over up to 12 HTTP `Range` connections into a bounded
  in-memory window and exposed to ffmpeg through a localhost URL. On a 4K AV1
  test stream this raised throughput from ~0.36 MiB/s (one connection) to
  multiple MiB/s without writing media to disk. Tune it with
  `PARALLEL_DOWNLOADS`, `PARALLEL_CONNECTIONS`,
  `PARALLEL_SEGMENT_MIN_MB`, `PARALLEL_SEGMENT_MAX_MB`,
  `PARALLEL_WINDOW_MB` and `PARALLEL_MAX_CONNECTIONS`.
- Inline preview player on the preview page. `GET /preview/stream` relays a
  small (360p where available) browser-playable rendition, preferring a
  progressive stream, to a native `<video>` element, with a graceful
  "open original" fallback when a link exposes no playable stream.
- Standalone Android app under `android/`. It bundles yt-dlp's Python runtime
  and ffmpeg, previews with ExoPlayer, downloads or extracts audio on the
  device, publishes to `Downloads/ReelRelay` through MediaStore, and accepts
  links shared from other apps.
- Android parallel downloads. Direct video/audio streams are fetched with 12
  ranged connections and remuxed by the bundled ffmpeg, matching the desktop
  accelerator; anything that cannot be split falls back to yt-dlp.
- ABI selection for the Android build. The APK targets `arm64-v8a` by default
  (about 60 MB with Python and ffmpeg still bundled); pass
  `-Preelrelay.abis=...` to build additional architectures.
- Android CI job that runs the app's JVM unit tests and uploads a debug APK
  artifact.
- MIT license.
- Contributor guide, security policy, code of conduct and changelog.
- GitHub issue forms, pull-request template, Dependabot config and CI workflow.
- EditorConfig rules for consistent formatting across editors.
- Image thumbnails and a carousel in the web **Images** tab. Every photo now
  has a row with a small preview, and multi-photo posts get a Bootstrap
  carousel above the list. The row thumbnail uses the lightest CDN candidate so
  a 20-megapixel original is not decoded to draw a 112px tile; the carousel
  keeps the full-size image.
- Cover-shape control in the web **Audio** tab and the Android **Audio** tab.
  Choose **Auto**, **Landscape** (16:9) or **Portrait** (9:16). Auto follows the
  source aspect ratio, so a wide thumbnail stays landscape instead of being
  forced into a square. The server crops the artwork with ffmpeg and the Android
  app crops it with its own decoder before embedding.
- Phonetic lyrics in saved `.lrc` sidecars use Aksharamukha transliteration.
  When the resolved lyrics use a non-Latin script, the public Aksharamukha web
  API spells each line with plain English letters exactly as it sounds -
  transliteration, never translation. Timings, punctuation and blank lines are
  preserved, Latin-script words are left alone, and the original text is kept if
  the service is unavailable. Embedded tags and the on-screen preview keep the
  original script; only the explicit `.lrc` save is romanized, and no Groq key
  is needed on web or Android.
- **Get lyrics** reads the description before anything else. The deterministic
  parser and, when needed, Groq return the song's own lyrics first, and Whisper
  is only used to add timings (or when the description has no lyrics at all).
  Saving lyrics with AI enabled therefore no longer replaces a complete
  description block with a lower-quality transcript. Web and Android both keep
  the published lines and place them on Whisper's timeline; if transcription
  fails, the untimed description text is still saved.
- AI tag fill now treats the description as authoritative for the whole song.
  The title becomes the song's own name instead of the video title, and album
  (movie), composer, artists, publisher, copyright and year are applied together
  with genre. The Android extras card gained the same **Fill song tags with AI**
  switch, and the web and Android download paths use it for the file name and
  embedded tags.
- Android playlist downloads are now selective. The playlist card lists every
  queued video with a checkbox, a **Select all** toggle and a live
  "x of y selected" count; a quality row downloads exactly the ticked entries in
  playlist order, so unticking a video removes it before the batch starts.
  Settings can tick the whole list by default.
- Android image previews are sized from the real photo aspect ratio and the
  phone's screen width. Carousel slides and row thumbnails follow each photo's
  own shape (or the selected crop), and a new **Image carousel size** setting
  offers compact, comfortable and wide slides. The web Images tab has the same
  three sizes and remembers the last choice in the browser.
- YouTube, Instagram and Facebook sessions are stored in separate cookie jars.
  Signing in to one no longer touches the others, each platform's login is shown
  until that platform has a session, and a download only receives the jar for
  its own site. A legacy mixed `cookies.txt` is split on first use. Each
  platform also has its own **Clear** button, and a saved session turns its
  login button into **Refresh** instead of hiding it. Google account cookies
  captured during YouTube sign-in are routed to the YouTube jar.
- The Android home screen and Settings show a small green LED beside the AI
  options when a Groq key is saved, and a grey one when it is missing.
- Android Settings changes now apply without restarting. Returning to the home
  screen re-reads the height cap and carousel size, rebuilds the visible rows and
  keeps the current tab and preview in place.
- Android Settings has a **Downloads folder** picker. The chosen folder is kept
  with a persistable system permission, survives restarts and needs no storage
  permission; **Use default** restores `Downloads/ReelRelay`. Media and every
  `.lrc`/subtitle sidecar are written to that folder.
- The Android home screen now keeps only the app name, version and Settings. The
  small dot beside the name is a real engine light: green only after yt-dlp and
  ffmpeg both start, rose after a boot failure and grey while starting.
- An always-visible Android status dock shows progress and a short guidance line
  that follows the current state (start, reading a link, choosing a format,
  downloading, saved, error); **Cancel** stays available during a transfer. The
  guidance is fixed and local, never generated by Groq.
- Android lyric saves now report what happened in plain language: saved with
  timings, saved without timings, no lyrics found, no Groq key, a rejected key,
  a busy service, an offline connection, or a save failure. Playlist downloads
  summarise the same outcomes.
- The Android and Settings Groq lights now require a real check. A lightweight
  models request turns the light green only when the saved key can make
  requests; a rejected key is rose, a busy or unreachable service is amber and a
  missing key is grey.

### Changed

- Web routes and preview requests are now asynchronous end to end. Every
  blocking extraction, playlist, planning, stream-preparation, lyrics, AI,
  caption or romanization step runs in Starlette's threadpool, and the preview
  page awaits its lyrics, tags, prepare and progress fetches instead of using
  synchronous requests. Android keeps lyrics lookup, downloads, image fetches,
  MediaStore publishing and Groq calls on `Dispatchers.IO` /
  `viewModelScope`, with no `runBlocking` in the app sources.
- Offline QA coverage now includes a full platform/format matrix, short-video
  lyrics and subtitle sidecars, Fill Tags overrides and AI metadata, filename
  pipe truncation with matching sidecars, async web/Android boundaries, and
  Android platform, filename and share-helper tests.
- Mixed-language lyrics now romanize for saved `.lrc` files even when the
  non-Latin stanza is a small share of the song (any line with non-Latin lyrics
  triggers it), and each non-Latin lyric line is sent separately to
  Aksharamukha. The description extraction prompt now only asks to keep lyrics
  in their original language; romanization is left to Aksharamukha.
- Saved media filenames now stop at the first `|` in the title on web and
  Android (for example `Song | Movie | Label` saves as `Song`), and companion
  `.lrc` and subtitle sidecars use the same shortened base name.
- Playlist entries on web and Android now behave like independent single
  requests. Every selected entry is extracted on its own and uses its own video
  title for the filename, with its own channel, description, tags, captions,
  lyrics and cover art; the playlist title, channel and numbering are no longer
  applied to files or tags. On Android the playlist batch skips the filename
  prompt, and on web the confirmation dialog hides the shared filename field
  and tag grid and explains that each video keeps its own metadata.
- Android cookie sign-in was compacted into a single top row with a back arrow,
  platform name and a small top-right **Save** button. **Save** persists the
  captured cookies without leaving the page and changes the button to
  **Saved**; the back arrow closes the page and returns the saved result to
  Settings. The bottom help/Save panel and duplicate **Close** button were
  removed.
- The home-page link field now recognises what was pasted. Its prefix icon
  switches to the YouTube, Instagram or Facebook mark, the **Paste** button
  becomes **Clear** while a link is present (and returns to **Paste** when the
  field is emptied), and the confirmation reads like “I found an Instagram
  reel.” or “I found a YouTube short.” instead of “Looks good”.
- The web header now uses the ReelRelay app mark — the pink tile with a white
  play triangle — instead of a broadcast-pin glyph, so the in-page logo matches
  the favicon, the Android launcher icon and the desktop shortcut.
- The web app now reports version 3.13.0, matching the Android package, so
  `/health`, the footer and the cache-busting fallback agree across both apps.
- Android loses the verbose helper paragraphs on the home and Settings screens;
  the status dock and the controls now carry the guidance instead.
- The Android sign-in screen now has a large platform title, a visible **Close**
  action and a full-width **Save login** button in a bottom bar, with one short
  hint. The small **Save cookies** button in the title row and the paragraph of
  instructions are gone.
- Android **Sessions** settings is now a compact list: YouTube, Instagram and
  Facebook each show **Signed in** or **Not signed in** with a single **Log in**
  or **Refresh** button and a **Sign out** action for that site. The duplicated
  cookie summary, the cookies.txt importer and the separate clear-all row were
  removed from that screen; sign-in via the in-app browser is the primary cookie
  path, while a user-supplied `cookies.txt` import remains available.
- Android audio companions are named **Get lyrics** and **Fill Tags**, with the
  card titled **Companion files** and no vendor name in the audio tab. **Get
  lyrics** verifies lyrics before audio downloads and transliteration no longer
  needs a Groq key. The video companion is **Save subtitles** and always uses
  YouTube's caption list; Groq is never involved. When a video has no caption
  tracks the switch is disabled and the card says **No subtitles found for this
  video**, and a finished download repeats the plain result.
- The Android link field now has a clear **X** icon when it holds text, clearing
  both the field and the leftover preview. Its hint is sized to fit the full
  field width instead of being clipped.
- The Android status dock now teaches the flow: **Paste. Preview. Keep.** when
  idle, a short state-specific tip, and on a finished save it names the actual
  folder plus an **Open Settings** action for changing it. A finished save also
  pops a small green check into the dock with a subtle confirmation haptic, and
  the completed progress bar gives way to that check.
- The Android launcher icon now matches the web app icon: the red-to-orange
  gradient tile with the white play triangle. The extra plug-like mark under the
  play button is gone.
- Android download screen now mirrors the web page with **Video**, **Audio** and
  **Images** tabs, a download button on every row, option counts, disabled empty
  tabs and a green **Downloaded** badge on completed rows. The home screen no
  longer shows cookie import; that lives in Settings. Each platform's login
  button stays visible only while that platform has no saved session, so
  Instagram and Facebook can be signed in independently.
- Minimum supported Python is now 3.11, which current yt-dlp releases require.
  The Windows launcher rebuilds a `.venv` that was created with Python 3.10.
- CI matrix now covers Python 3.11 through 3.15.
- `uvicorn` extras are listed explicitly instead of via `uvicorn[standard]`,
  because its `pyyaml` dependency has no wheels for Python 3.15 and needed a
  C compiler to install.
- README rewritten for developers: architecture, request lifecycle, API,
  testing, contribution workflow and troubleshooting.
- Windows helpers moved into `scripts/`: `run-reelrelay.bat`/`.ps1`,
  `create-desktop-shortcut.bat`/`.ps1` and `health_check.py`. The project root
  now holds only the app, its packages, docs and dependency files. The launcher
  resolves the project directory from its new location, so it still creates or
  reuses `.venv` and runs from any working directory.

### Fixed

- Share actions inside the Android cookie sign-in WebView (including YouTube's
  share option while logging in) now provide a **Copy link** choice and a
  share-sheet choice through an in-app chooser, and clipboard writes fall back
  to the native Android clipboard when the WebView rejects the Clipboard API.
  The compact login header, back arrow and Save/Saved flow are unchanged.
- Metadata overrides and AI **Fill Tags** now keep album artist and date
  consistent: an edited artist also becomes the album artist unless an
  explicit `album_artist` is supplied, and an AI-filled year fills the `date`
  tag used by MP3/FLAC/M4A writers.
- Android no longer shows a YouTube watch or Short link as an image-only post
  when extraction returns only storyboard/DRM entries or no playable formats.
  Such a payload stays a video page, reports a clear "no downloadable formats"
  message, and extraction/download retry public YouTube links cookie-less with
  the visionOS player client when a signed-in cookie jar yields only
  storyboards. YouTube community post image catalogues still open in **Images**.
- The link field no longer shows Bootstrap's green/red validation checkmark on
  top of the Paste/Clear button; the border colour still reports the state.
- The offline test suite no longer assumes ffmpeg is installed. The Facebook
  audio-extraction test now opts into the synthetic ffmpeg fixture like its
  neighbours, so the CI matrix (which installs no ffmpeg) passes on every
  Python and OS combination.
- Synchronized `.lrc` files can no longer inherit a stale compressed timeline.
  The lyrics cache now stores words only and its key carries a timing version, so
  an in-process result from an older build cannot pin 68 lines to a 60-second
  span when a fresh Whisper pass spreads them across the whole song.
- Saved lyrics files keep the `.lrc` extension instead of becoming
  `.lrc.txt`. The sidecar response is served as a generic download, and the
  browser is given the exact `.lrc` filename for both the automatic companion
  save and the **Save .lrc** button, so the extension is no longer inferred from
  the response's text type.
- Lyrics always stay in the song's original language and script. A description
  that lists the original text followed by an "English translation" or
  "Romanized"/"Transliteration" block no longer writes the translated section to
  the `.lrc` sidecar or embedded tags on web or Android, and the Groq formatter
  now explicitly refuses to translate or transliterate a transcript.
- Android extraction no longer stalls on YouTube links whose player challenge
  needs the bundled JavaScript runtime. The app now ships yt-dlp 2026.12.06,
  matching the web server; its reworked player-JS handling, updated default
  clients and EJS 0.9.0 replace the 2026.10.26 zipapp that could spin in QuickJS
  and leave the Video and Audio tabs empty. A unit test keeps
  `BUNDLED_YTDLP_VERSION` in sync with the zipapp in `res/raw/ytdlp`, so a later
  update cannot silently keep an older extracted copy.
- Video quality labels now use the standard tier names even when a source is
  encoded at an unusual size. A 3600x2026 upload no longer lists "2026p / 1350p
  / 1012p / 676p"; the picker shows 2160p (4K), 1440p (2K), 1080p, 720p and so
  on, on both the web page and the Android app. The real pixel height is still
  used to select and download the stream, and heights more than 8% away from a
  standard tier (for example cinematic 1920x800) keep their actual label.
- Facebook reels whose muxed MP4s omit codec and dimension metadata now appear
  as playable progressive video instead of being dropped. Video and audio
  downloads for those links work again, audio profiles are extracted from the
  video track, and the auto-generated caption track is listed and downloadable.
- Android no longer downloads a row that is already marked **Downloaded**. Both
  the ViewModel and the row buttons consult a completed-format key, so tapping a
  green row is a no-op instead of starting the same file again.
- Android **Cancel** now actually stops an in-flight download. Cancellation
  destroys the child process and cancels the OkHttp calls behind the ranged
  workers (and the image fetcher), instead of waiting for a blocked socket to
  finish before the coroutine noticed.
- Downloads no longer appear frozen at 97–98% while ffmpeg flushes the
  container. The web UI shows 99% and "finishing…" once the stream stalls near
  the end; Android maps ffmpeg `-progress` output into the final stretch and
  shows an indeterminate bar while MediaStore copies the finished file.
- The web home page now accepts YouTube community-post links. Its client-side
  check only recognised watch, Shorts, live and embed URLs, so a `/post/…` link
  was blocked with "Paste a YouTube … video link" before the form was submitted
  even though the server could already read it. The check now matches the same
  post ids the backend does.
- Web downloads no longer fail with `HTTP 403` on YouTube streams that reject
  an open-ended `Range` request. Small files (including a 3.5 MB audio track)
  now use the bounded-range proxy instead of being handed to ffmpeg directly,
  and the proxy shrinks or splits a range when the origin refuses a large span.
  Relay downloads and the inline preview use the same proxy.
- Web-app static assets no longer rely on conditional requests that show up as
  `304 Not Modified`. `style.css`, `main.js` and the icons are referenced with a
  token derived from each file's content, served with
  `Cache-Control: public, max-age=31536000, immutable`, and the HTML that carries
  those URLs is `no-store`. The browser fetches each file once, an edit gets a
  fresh URL, and a stale cached sheet or script can no longer hide a UI change.
  CSS, JavaScript and the other bundled asset types are also registered
  explicitly, because Windows resolves `.js` through the registry and can call it
  `text/plain`; with `nosniff` that would make browsers reject the script.
- Android progress no longer sweeps back and forth or completes several times
  per video. A monotonic progress mapping treats separate video and audio
  streams as slices of one bar, retries no longer subtract downloaded bytes from
  the percentage, and a yt-dlp fallback resumes from where the accelerated
  attempt stopped. The bar is determinate from the first frame, "Saving" is a
  99% step, and the screen stays awake while downloading.
- Instagram and Facebook downloads on Android: progressive files are now
  downloadable when a link has no separate audio stream, the audio profiles are
  extracted from the video track, and the CDN gets the `Referer`/`Origin`
  headers it requires.
- Android downloads no longer fail with `HTTP Error 403: Forbidden` on
  high-resolution YouTube formats. The app now overrides youtubedl-android's
  stale yt-dlp (2025.11.12) with a current release (2026.12.06), and replaces
  the extracted copy whenever `BUNDLED_YTDLP_VERSION` changes.
- Windows launcher no longer stops on a fresh install when Python writes to
  stderr while the launcher checks dependencies.
- The launcher skips free-threaded Python builds (`3.13t`), which have no
  prebuilt wheels for `pydantic-core`, `httptools`, `watchfiles` or `pyyaml`,
  and rebuilds an existing `.venv` that uses one.
- Lyric transliteration now spells words phonetically instead of translating
  them on both web and Android. Aksharamukha target `RomanColloquial` produces
  plain ASCII Latin (`पुस्तक` → `pustak`, never "book"; `காதல்` → `kaadhal`,
  never "love"), and per-line checks reject script-retaining, translated or
  partial output before a `.lrc` is accepted. Groq is no longer called for
  romanization at all.

## [3.0.0] - 2026-11-17

### Added

- One-click Windows launchers (`run-reelrelay.bat` / `.ps1`) and a desktop
  shortcut creator.
- 8K (4320p) support, now the default `MAX_VIDEO_HEIGHT`.
- Curated example videos on the landing page: all-time most viewed and
  trending picks.
- Plain-language FAQ in the app and in the README.
- Branded application icons for the shortcut and browser tab.

### Changed

- Cookie support is local-only: `YTDLP_COOKIES_FILE` is the single supported
  mechanism. Serverless base64/raw cookie environment variables were removed.
- The app binds to `127.0.0.1` by default.

### Removed

- Deployment-only artifacts: Dockerfile, Procfile, `runtime.txt`, Vercel
  configuration and the `deploy/` kit.

## Earlier versions

ReelRelay 1.x and 2.x were internal iterations and were never tagged as public
releases.
