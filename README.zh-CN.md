[English](README.md) | **中文**

# NCM 转换器

[![CI](https://github.com/zyw0815/ncm-converter/actions/workflows/ci.yml/badge.svg)](https://github.com/zyw0815/ncm-converter/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/zyw0815/ncm-converter)](https://github.com/zyw0815/ncm-converter/releases)

在桌面和 Android 上批量整理本地音乐。导入 `.ncm`、`.mp3` 或 `.flac` 后，可以在队列中核对歌名、歌手、专辑、格式和封面，再统一命名、整理目录和添加歌词。

**当前源码版本：1.5.0**。这一版新增了 [Android 客户端](android/README.md)。已发布的版本和安装包以 [Releases](https://github.com/zyw0815/ncm-converter/releases/latest) 为准。

## 平台

| 平台 | 要求 | 文件或说明 |
| --- | --- | --- |
| Windows | Windows 10 及以上 | `NCM-Converter-windows.zip`，解压后可单独移动 EXE |
| macOS | macOS 11 及以上，Apple 芯片 | `NCM-Converter-macos-arm64.zip` |
| Android | Android 8.0 及以上，arm64-v8a 或 x86_64 | `NCM-Converter-android.apk`；[目录授权、队列和设置](android/README.md) |

![桌面版队列和输出设置](docs/images/desktop.png)

## 队列和输出

1. **导入歌曲。** 桌面版可拖入文件或文件夹，Android 版使用系统文件选择器。队列按歌名排序。没有标题标签时，`歌手 - 歌名.flac` 按“歌名”排序。
2. **选好输出目录。** 桌面版在主界面设置，Android 版在右上角的设置中选择。两个界面都默认**覆盖**已有同名文件，建议先选空目录。也可以改成重命名或跳过。
3. **设置文件名。** 默认模板是 `{歌手} - {标题}`。使用 `{专辑}/{标题}` 可按专辑建子目录。需要沿用导入时的文件夹层级，可开启“保留目录结构”。
4. **核对结果。** 可移除选中项、清空队列或重试失败项。默认保留原文件。首次使用时，建议先检查输出文件和歌词，再考虑开启“删除原文件”。

### 格式和封面

- MP3 和 FLAC 默认不重新编码。原文件中有标题、歌手、专辑或封面时，应用会尽量保留。
- 转为 WAV 时，应用不写入标签和封面。桌面版需要 [ffmpeg](https://ffmpeg.org/)，Android 版使用系统解码器。
- 特殊格式的 M4A 文件按原格式保留，不回写标签或封面。

### 歌词存在哪里？

**随歌曲添加**：默认优先读取同名 `.lrc`，缺失时可根据歌曲 ID 在线查找。歌词默认内嵌到 MP3 或 FLAC；选择外嵌或转为 WAV 时，歌词与音频同名、同目录。

**独立下载**：输入公开歌曲或歌单的数字 ID、网易云音乐网址或分享短链。已有文件会跳过。这个目录与音频输出目录分开：

| Windows | macOS / Linux | Android |
| --- | --- | --- |
| `C:\LRC` | `~/Music/LRC` | 所选目录下的 `LRC`；直接选择 `LRC` 时不会再套一层 |

## 开发与测试

| 位置 | 用途 |
| --- | --- |
| [main.py](main.py)、[gui/](gui/)、[assets/](assets/) | 桌面入口、PyQt6 界面和应用图标 |
| [core/](core/) | 两端共用的命名、排序、标签和歌词逻辑 |
| [android/app/](android/app/)、[android/backend/](android/backend/) | Compose 界面、系统文件访问和 Python 桥接 |
| [tests/](tests/) | 按 `core/`、`desktop/`、`android/` 分组的 Python 测试 |
| [version.py](version.py) | 桌面和 Android 共用的版本号 |

桌面端使用 Python 3.9+。在项目根目录、已激活的开发环境中运行：

```bash
python -m pip install -r requirements.txt -r requirements-dev.txt
python -m pytest -q
ruff check core/ gui/ tests/ android/backend/src/main/python
```

只检查桌面界面时运行 `python -m pytest -q tests/desktop`。Android 的 JVM 测试和设备测试见 [Android 文档](android/README.md)。

仅供个人使用，请只处理你有权使用的文件。**禁止商业用途。**
