**English** | [中文](README.zh-CN.md)

# NCM Converter

[![CI](https://github.com/zyw0815/ncm-converter/actions/workflows/ci.yml/badge.svg)](https://github.com/zyw0815/ncm-converter/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/zyw0815/ncm-converter)](https://github.com/zyw0815/ncm-converter/releases)

Organize local music on desktop and Android. Import `.ncm`, `.mp3` or `.flac` files, review titles, artists, albums, formats and covers in the queue, then apply a naming template and add lyrics in one batch.

**Source version: 1.5.0**. This version adds the [Android app](android/README.md). See [Releases](https://github.com/zyw0815/ncm-converter/releases/latest) for published versions and available downloads.

## Platforms

| Platform | Requirements | File or guide |
| --- | --- | --- |
| Windows | Windows 10 or later | `NCM-Converter-windows.zip`. The extracted EXE is portable. |
| macOS | macOS 11 or later, Apple Silicon | `NCM-Converter-macos-arm64.zip` |
| Android | Android 8.0 or later, arm64-v8a or x86_64 | `NCM-Converter-android.apk`; [folder access, queue and settings](android/README.md) |

![Desktop queue and output settings](docs/images/desktop.png)

## Queue and output

1. **Add tracks.** Drop files or folders on the desktop window, or use the Android system picker. The queue sorts by title. If the title tag is missing, `Artist - Title.flac` sorts under “Title”.
2. **Choose an output folder.** Use the main window on desktop or Settings in the top right on Android. Both apps default to **overwriting** existing files. Start with an empty folder or choose Rename or Skip.
3. **Choose a naming template.** The default is `{歌手} - {标题}` (artist and title). Use `{专辑}/{标题}` for an album folder per release, or enable the option to preserve the source folder structure.
4. **Review the results.** Remove selected tracks, clear the queue or retry failures. Source files are kept by default. Check the output and lyrics before enabling source deletion.

### Formats and artwork

- MP3 and FLAC are not re-encoded by default. The app preserves available title, artist, album and cover data where possible.
- WAV output omits tags and artwork. Desktop WAV conversion requires [ffmpeg](https://ffmpeg.org/); Android uses the system decoder.
- Special-format M4A audio retains its original format without rewriting tags or artwork.

### Where do lyrics go?

**With audio:** A matching local `.lrc` takes priority. If none is available, the app can look up lyrics by song ID. Lyrics are embedded in MP3 and FLAC by default. Sidecar mode and WAV output place a matching `.lrc` beside the audio.

**Standalone downloads:** Enter a public song or playlist ID, NetEase URL or share link. Existing files are skipped. The download location is independent of the audio output folder:

| Windows | macOS / Linux | Android |
| --- | --- | --- |
| `C:\LRC` | `~/Music/LRC` | An `LRC` subfolder of the selected folder, or the folder itself if already named `LRC` |

## Development and tests

| Path | Purpose |
| --- | --- |
| [main.py](main.py), [gui/](gui/), [assets/](assets/) | Desktop entry point, PyQt6 interface and app icons |
| [core/](core/) | Shared naming, sorting, metadata and lyrics logic |
| [android/app/](android/app/), [android/backend/](android/backend/) | Compose UI, Android file access and Python bridge |
| [tests/](tests/) | Python tests grouped into `core/`, `desktop/` and `android/` |
| [version.py](version.py) | Shared desktop and Android version |

Desktop development requires Python 3.9+. From an active development environment in the repository root:

```bash
python -m pip install -r requirements.txt -r requirements-dev.txt
python -m pytest -q
ruff check core/ gui/ tests/ android/backend/src/main/python
```

Run `python -m pytest -q tests/desktop` for the desktop UI tests alone. The [Android guide](android/README.md) covers JVM and device tests.

For personal use only. Use only files you have permission to process. **Commercial use is prohibited.**
