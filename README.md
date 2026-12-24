# TurboDM — Multi-Part Download Manager for Android

**TurboDM** is a native Android download manager inspired by **Internet Download Manager (IDM)** on Windows. Built with Kotlin, Jetpack Compose, Material 3, OkHttp, and Coroutines.

## Key Features

### 1. Multi-Part Segmented Download Engine (`SegmentedDownloadEngine`)
- **HTTP Range Probing (`HttpProbe`)**: Sends `HEAD` with automatic `GET Range: bytes=0-0` fallback to discover exact file size, `Accept-Ranges: bytes`, `ETag`, `Last-Modified`, and RFC 5987 `Content-Disposition` filenames.
- **Parallel File Splitting**: Splits resumable files across **1, 2, 4, 8, or 16** concurrent connections writing disjoint byte offsets directly into a single pre-allocated `.turbodm.part` file via `RandomAccessFile` (no extra merge copy).
- **Dynamic Work Stealing (`SegmentCoordinator`)**: When a fast connection finishes its part early, it safely splits the largest remaining active segment in half under a lock to accelerate the tail of the download.
- **Pause, Resume & Safety Checks**: Persists exact segment byte offsets atomically to disk (`TaskRepository`). On resume, validates `ETag`/`Last-Modified` to avoid corrupting updated remote files. Automatically falls back to single-stream if a server returns `200 OK` instead of `206 Partial Content`.
- **Speed Limiter & Retries**: Cooperative token-bucket rate limiter (per-task and global) plus exponential-backoff retries on transient errors.

### 2. Built-In Browser & Video Grabber (`BrowserScreen`, `MediaSniffer`)
- Embedded `WebView` with URL/search bar, history controls, Desktop Mode toggle, cookie sync, and keep-alive state across tab switches.
- **Real-Time Media Sniffing**: Monitors `shouldInterceptRequest`, `onLoadResource`, and injected DOM/MutationObserver/`fetch`/`XMLHttpRequest` hooks to detect MP4, WebM, MKV, MOV, MP3, M4A, FLAC, and **HLS (`.m3u8`)** / DASH (`.mpd`) streams while filtering ad trackers and tiny chunk noise.
- **Floating "Grab Video (N)" Panel (`DetectedMediaSheet`)**: Shows sniffed media with host/format badges, **HLS quality selector** (parses `#EXT-X-STREAM-INF` master playlists for 1080p/720p/480p), and forwards `Cookie`, `Referer`, and `User-Agent` headers to the download engine.
- **Link Interception**: Handles `WebView` file downloads, Android `ACTION_SEND` (share from Chrome/other apps), `ACTION_VIEW` direct links, and clipboard URL detection.

### 3. Multi-Threaded HLS Stream Engine (`HlsDownloadEngine`)
- Parses master and media `.m3u8` playlists (`HlsParser`), including `#EXT-X-MAP` (fMP4 init segment) and **AES-128** `#EXT-X-KEY` decryption.
- Downloads chunks concurrently with resumable per-chunk checkpoints and merges them cleanly into a playable video file (`.ts` or `.mp4`).

### 4. IDM-Inspired UI & Background Service
- **Live Segmented Progress Bar (`SegmentedProgressBar`)**: Visualizes every part's byte range filling up side by side in real time.
- **Live Connections Table (`DownloadDetailSheet`)**: Mirrors Windows IDM's download status dialog with metadata, speed limiter presets, and per-connection status/downloaded bytes.
- **Category Queue (`DownloadsScreen`)**: Filters by All, Unfinished, Completed, Videos, Music, Docs, Programs, and Archives with live aggregate speed counter and Pause All / Resume All controls.
- **Foreground Service & Storage (`DownloadForegroundService`, `MediaStoreExporter`)**: Keeps downloads running reliably in the background with live progress notifications and exports completed files to public `Downloads/TurboDM` via `MediaStore`.

## Limitations
- DRM-protected streaming services (such as Widevine/PlayReady platforms) cannot be decrypted or downloaded. TurboDM downloads direct media files and unencrypted / AES-128 HLS streams.

## Build & Test

```bash
gradle testDebugUnitTest assembleDebug
```

Debug APK output: `app/build/outputs/apk/debug/app-debug.apk`

### Unit Tests Included
- `SegmentedDownloadEngineTest`: Local `HttpServer` integration tests covering 8-part SHA-256 byte-for-byte integrity, non-range `200 OK` fallback, dynamic work-stealing contiguity, encrypted AES-128 HLS end-to-end download & merge, and `TaskRepository` persistence.
- `HlsParserTest`: Master/media playlist parsing, quality sorting, relative URI resolution, and AES-128 round-trip decryption.
- `FormatAndSnifferTest`: RFC 5987 `Content-Disposition` parsing, category classification, URL extraction, and `MediaSniffer` filtering.
