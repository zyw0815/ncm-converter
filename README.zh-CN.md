[English](README.md) | **中文**

<div align="center">

# NCM 转换器

**把网易云音乐下载的 `.ncm` 转成通用播放器可直接播放的无损音频,完整保留标题 / 歌手 / 专辑 / 封面。**

[![CI](https://github.com/zyw0815/ncm-converter/actions/workflows/ci.yml/badge.svg)](https://github.com/zyw0815/ncm-converter/actions/workflows/ci.yml)
[![release](https://img.shields.io/github/v/release/zyw0815/ncm-converter)](https://github.com/zyw0815/ncm-converter/releases)
[![license](https://img.shields.io/badge/license-非商业使用-blue)](#说明)

[下载安装](#下载安装) · [功能特性](#特性) · [在线歌词](#在线歌词) · [截图](#截图) · [从源码构建](#从源码构建) · [说明](#说明)

</div>

---

## 下载安装

前往 [Releases](https://github.com/zyw0815/ncm-converter/releases/latest) 页面下载最新版本:

| 平台 | 文件 | 大小 |
| --- | --- | --- |
| Windows | `NCM-Converter-windows.zip` | ~56 MB |
| macOS (Apple Silicon) | `NCM-Converter-macos-arm64.zip` | ~36 MB |

系统要求:

- Windows 10 或更高版本
- macOS 11.0 或更高版本(Apple 芯片)

> Windows 用户解压后打开 `NCM-Converter.exe`，运行依赖已打包在内，可单独移动这个文件。macOS 用户解压后打开 `NCM-Converter.app`，Intel Mac 用户可[从源码构建](#从源码构建)。安装 [ffmpeg](https://ffmpeg.org/) 后可使用「转 WAV」功能。

## 特性

- **无损本质**:NCM 只是把原始音频加了层加密壳,并非编码格式。本工具解密后原样写出里面的音频流——FLAC 还是 FLAC,逐比特一致,音质毫无改变。
- **又快又顺**:解密密钥流以 256 字节为周期,故只需预计算一次「密钥垫」,再用向量化的 numpy 异或处理;numpy 计算时会释放 GIL。24bit/192kHz 的曲子约 0.25 秒解密完,同时转换多首大文件时界面依然流畅。
- **保留原始格式优先**:FLAC → FLAC,MP3 → MP3,不重新编码。
- **MP3 / FLAC 直接处理**:已是 `.mp3` 或 `.flac` 的文件不重新编码、原样放入输出;同样可改名、可嵌入歌词、可删除原文件(默认复制,勾选「删除原文件」则移动)。
- **特殊格式安全处理**:全景声 / 杜比等以 `.m4a` 原样导出并标注,绝不强转、绝不产出坏文件。
- **批量与队列管理**:拖入文件或文件夹(递归扫描)、带序号的列表、多线程转换、逐文件进度与动效;可移除选中项(Delete / Backspace)或一键清空。
- **转换前预览**:直接显示标题 / 歌手 / 专辑 / 格式 / 封面缩略图。
- **元数据与封面**:写回 FLAC / MP3;非 RGB 封面会归一化为 RGB,确保播放器能显示。
- **歌词**:转换时默认勾选「添加歌词」并选择「内嵌」，将歌词写入输出的 MP3/FLAC。优先使用源文件旁同名 `.lrc`;没有时按 NCM 内的歌曲 ID 在线补全。也可选择「外嵌」在音频旁生成同名 `.lrc`。原文与翻译合并在同一 LRC 中。
- **独立下载歌词**:选择「歌曲」或「公开歌单」,输入数字 ID、网易云网址或官方分享短链。Windows 版将 LRC 保存到 `C:\LRC`（首次下载时自动创建），不受音频输出目录影响。已有文件会跳过,进度可查看和取消。
- **贴心选项**:命名模板、保留目录结构、冲突策略(覆盖 / 重命名 / 跳过)、可选转 WAV(未装 ffmpeg 时自动置灰)、可选转换后删除原文件(连同同名 `.lrc`,带确认)、深 / 浅主题、失败重试、一键打开输出目录——每个选项旁都有「?」帮助按钮。

## 在线歌词

转换 NCM 时默认启用「添加歌词」和「内嵌」，将歌词直接写入输出的 MP3/FLAC 文件。程序先读取源文件旁的同名 `.lrc`;只有缺失时才使用 NCM 元数据里的歌曲 ID 在线查询。也可选择「外嵌」输出音频旁的同名 `.lrc`，或取消勾选不添加歌词。WAV 不支持内嵌，选择「转 WAV」时会生成同名外嵌 `.lrc`。歌词查询失败不会中断音频导出。

也可在「下载歌词」栏选择「歌曲」或「公开歌单」,输入数字 ID、`music.163.com` 歌曲／歌单网址或 `163cn.tv` 分享短链,然后点击「下载 LRC」。Windows 版把文件写入 `C:\LRC`，首次下载时自动创建；macOS/Linux 写入 `~/Music/LRC`。该目录独立于上方的音频输出目录。文件名包含歌曲 ID,已有 LRC 不会被覆盖。转换 NCM 时生成的外嵌 LRC 仍放在输出音频旁，方便播放器识别。处理过程可取消,无歌词和失败数量会显示在界面上。此功能无需填写 Cookie,仅支持无需登录即可访问的歌曲和公开歌单;仅自己可见的歌单无法读取。

## 截图

![NCM 转换器](assets/screenshot.png)

## 从源码构建

> 普通用户直接到「[下载安装](#下载安装)」拿打包好的程序即可。本节面向需要自行运行 / 打包源码的用户(例如 Intel Mac)。

需要 Python 3.9+。

```bash
pip install -r requirements.txt
```

可选:安装 [ffmpeg](https://ffmpeg.org/) 后才能使用「转 WAV」功能;不安装不影响其他功能。

运行:

```bash
python main.py
```

打包(使用 PyInstaller 配合仓库内的配置,在 macOS 上构建 `.app`,在 Windows 上构建 `.exe`):

```bash
pip install -r requirements-dev.txt
pyinstaller build.spec
```

Windows 产物为 `dist/NCM-Converter.exe`，运行依赖已打包到可执行文件中，可单独移动。macOS 产物为 `dist/NCM-Converter.app`。

PyInstaller 无法跨平台编译,所以 macOS 的 `.app` 必须在 macOS 上构建、Windows 的 `.exe` 必须在 Windows 上构建。若要自动构建,推送一个 `v*` 标签(如 `v1.0.0`):GitHub Actions 会产出 macOS(Apple 芯片,arm64)和 Windows 两个包并挂到 Release。也可在 Actions 页面手动触发。

关于 Intel Mac:arm64 包只能在 Apple 芯片上运行。GitHub 免费的 Intel macOS runner 稀缺且正在退役,因此 CI 不产出 Intel(x86_64)包。如需 Intel 包,请在一台 Intel Mac 上运行 `pyinstaller build.spec` 自行构建(该包在 Apple 芯片上也可经 Rosetta 运行)。

## 元数据与封面

在输出格式允许的前提下,尽量保留标题、歌手、专辑、封面:

- **FLAC / MP3**:完整写回标题、歌手、专辑和封面。
- **WAV**:WAV 格式本身不支持内嵌封面与标签,转成 WAV 会丢失这些信息。需要完整元数据和封面,请保留原始 FLAC,不要转 WAV。
- **m4a(沉浸声 / 全景声)**:作为特殊格式原样导出,不回写标签与封面。

## 沉浸声 / 全景声(杜比)

网易云的「沉浸声 / 全景声」(杜比)下载文件是 `.m4a`(对象化的空间音频流)。本工具会将其**原样导出**并标注为特殊格式。它**无法转换为 FLAC**:FLAC 是普通 PCM,承载不了对象化的空间音频,强行转换只会降混为立体声、丢失沉浸效果;部分播放器也无法播放这类 `.m4a`。如果你需要 FLAC 输出,不建议添加沉浸声 / 全景声曲目。

## 说明

本工具用于把你自己已下载 / 已购买的音乐转换为通用格式,便于在其他播放器上播放,仅供个人使用。

**本软件不可用于任何商业行为。**
