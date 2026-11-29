**English** | [中文](README.zh-CN.md)

<div align="center">

# NCM Converter

**Convert NetEase Cloud Music `.ncm` files into audio any player can open — title, artist, album and cover art fully preserved.**

[![CI](https://github.com/zyw0815/ncm-converter/actions/workflows/ci.yml/badge.svg)](https://github.com/zyw0815/ncm-converter/actions/workflows/ci.yml)
[![release](https://img.shields.io/github/v/release/zyw0815/ncm-converter)](https://github.com/zyw0815/ncm-converter/releases)
[![license](https://img.shields.io/badge/license-non--commercial-blue)](#notes)

[Download](#download) · [Features](#features) · [Online lyrics](#online-lyrics) · [Screenshot](#screenshot) · [Build from source](#build-from-source) · [Notes](#notes)

</div>

---

## Download

Grab the latest build from the [Releases](https://github.com/zyw0815/ncm-converter/releases/latest) page:

| Platform | File | Size |
| --- | --- | --- |
| Windows | `NCM-Converter-windows.zip` | ~56 MB |
| macOS (Apple Silicon) | `NCM-Converter-macos-arm64.zip` | ~36 MB |

Requirements:

- Windows 10 or later
- macOS 11.0 or later (Apple Silicon)

> On Windows, unzip and open `NCM-Converter.exe`. Its runtime dependencies are bundled, so you can move the executable on its own. On macOS, unzip and open `NCM-Converter.app`. Intel Mac users can [build from source](#build-from-source). Install [ffmpeg](https://ffmpeg.org/) to enable WAV conversion.

## Features

- **Lossless by design**: NCM is an encrypted wrapper around the original audio, not a codec. The app decrypts and writes the original stream untouched — FLAC stays FLAC, bit-for-bit identical, with no quality change.
- **Fast & smooth**: the decryption keystream is periodic (256 bytes), so it is precomputed once and applied with a vectorized numpy XOR that releases the GIL. A 24-bit/192 kHz track decrypts in ~0.25 s, and the interface stays responsive even when converting many large files at once.
- **Original format first**: FLAC → FLAC, MP3 → MP3 — no re-encoding.
- **MP3 / FLAC passthrough**: existing `.mp3` and `.flac` files are accepted and passed through unchanged (not re-encoded) — they can still be renamed, have lyrics added, and be copied by default (or moved when "delete source" is on).
- **Special formats handled safely**: spatial / Dolby audio is exported as-is (`.m4a`) and flagged, never force-converted into broken files.
- **Batch & queue management**: drag in files or folders (recursive scan), a numbered list, multi-threaded conversion with per-file progress and a live spinner; remove selected items (Delete / Backspace) or clear all.
- **Preview before converting**: title / artist / album / format / cover thumbnail shown up front.
- **Metadata & cover**: written back into FLAC / MP3; non-RGB covers are normalized to RGB so players display them.
- **Lyrics**: enabled by default for conversion, with lyrics embedded in the output MP3/FLAC. A same-named local `.lrc` takes priority; if missing, the NCM song ID is used to fetch lyrics online. Original and translated timed lines are combined. Sidecar LRC remains an option.
- **Standalone lyrics download**: enter a song or public playlist ID, NetEase URL, or official share short link. On Windows, LRCs are saved to `C:\LRC` (created on first download), independently of the audio output directory. See progress and cancel a batch.
- **Thoughtful options**: naming templates, preserve folder structure, conflict policy (overwrite / rename / skip), optional convert-to-WAV (auto-disabled when ffmpeg is missing), optional delete-source (also removes the matching `.lrc`), light / dark theme, retry failed, one-click open output folder — with a **?** help button next to each option.

## Online lyrics

**Add lyrics** is checked by default during conversion, and **Embedded** writes the lyrics into the output MP3/FLAC file. A same-named local LRC is used first; if absent, the song ID stored in the NCM metadata is looked up online. You can choose **Sidecar** to create a matching `.lrc` beside the audio, or uncheck **Add lyrics**. WAV cannot embed lyrics, so converting to WAV uses a matching sidecar LRC. A lookup failure does not stop audio export.

For a separate download, choose **Song** or **Public playlist**, enter a numeric ID, a `music.163.com` URL, or a `163cn.tv` share short link, and click **Download LRC**. On Windows, files go to `C:\LRC`, which the app creates on the first download; on macOS/Linux, they go to `~/Music/LRC`. Each filename includes the song ID, and existing files are skipped. The audio output directory above does not change this location. During NCM conversion, sidecar LRCs still go beside the output audio so players can find them. This needs no pasted Cookie and only supports songs and playlists accessible without login; owner-only playlists cannot be read.

## Screenshot

![NCM Converter](assets/screenshot.png)

## Build from source

> Most users should just grab a packaged build from [Download](#download). This section is for running / packaging from source (e.g. Intel Macs).

Requires Python 3.9+.

```bash
pip install -r requirements.txt
```

Optional: install [ffmpeg](https://ffmpeg.org/) to enable the "convert to WAV" feature; everything else works without it.

Run:

```bash
python main.py
```

Package with PyInstaller using the bundled spec (run on macOS for a `.app`, on Windows for an `.exe`):

```bash
pip install -r requirements-dev.txt
pyinstaller build.spec
```

On Windows, the output is `dist/NCM-Converter.exe`, a standalone executable with its runtime dependencies bundled. On macOS, open `dist/NCM-Converter.app`.

PyInstaller cannot cross-compile, so a macOS `.app` must be built on macOS and a Windows `.exe` on Windows. To build automatically, push a `v*` tag (e.g. `v1.0.0`): GitHub Actions builds a macOS (Apple Silicon, arm64) package and a Windows package and attaches them to the release. You can also trigger the workflow manually from the Actions tab.

Intel Macs: the arm64 build runs only on Apple Silicon. GitHub's free Intel macOS runners are scarce and being retired, so CI does not produce an Intel (x86_64) build. If you need one, build it on an Intel Mac with `pyinstaller build.spec` (that build also runs on Apple Silicon via Rosetta).

## Metadata & cover art

Title, artist, album and cover are preserved where the output format allows:

- **FLAC / MP3**: title, artist, album and cover art are fully written back.
- **WAV**: the WAV format does not support embedded cover art or tags, so converting to WAV loses this information. If you need full metadata and cover, keep the original FLAC instead of converting to WAV.
- **m4a (spatial / immersive audio)**: exported as-is as a special format; tags and cover are not re-written.

## Spatial / immersive audio (Dolby)

NetEase "spatial audio / 沉浸声" (Dolby) downloads are delivered as `.m4a` (an object-based spatial stream). The converter exports them **as-is** and flags them as a special format. They **cannot be converted to FLAC**: FLAC is plain PCM and cannot carry object-based spatial audio, so any conversion would downmix to stereo and lose the immersive effect. Some players also cannot play these `.m4a` files. If you need FLAC output, adding spatial-audio tracks is not recommended.

## Notes

This tool is for converting music you have already downloaded / purchased yourself into a common format so you can play it in other players. For personal use only.

**This software must not be used for any commercial purpose.**
