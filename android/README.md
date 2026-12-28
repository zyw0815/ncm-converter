# NCM 转换器 · Android

[返回项目首页](../README.zh-CN.md) · [应用界面](app/src/main/java/com/ncmconverter/app/) · [文件与队列处理](backend/src/main/java/com/ncmconverter/backend/)

正式安装包是 [Releases](https://github.com/zyw0815/ncm-converter/releases/latest) 中的 `NCM-Converter-android.apk`，支持 Android 8.0（API 26）及以上的 arm64-v8a 和 x86_64 设备。应用通过系统文件选择器（SAF）访问你选中的文件和目录，不要求全盘存储权限。

> 如果之前安装过 `NCM-Converter-android-debug.apk` 测试包，需要先卸载它再安装正式版：测试包与正式版签名不同，无法直接覆盖升级。

## 第一次使用

1. 点右上角的设置，选择一个独立的**输出目录**，确认命名模板和同名文件处理方式后保存。默认是**覆盖**，也可选重命名或跳过。
2. 返回首页，选择文件或文件夹。单独选歌时，可以把同名 `.lrc` 一起选上；导入文件夹时会自动配对。点歌曲菜单查看详情，在“管理”里批量选择、移除或清空。
3. 检查队列后开始转换。结果页会列出失败或部分完成的原因。重试前，先检查目录授权、可用空间和已经写出的文件。

设置、最近使用的目录、主题和历史会保存，当前队列只保留在内存里。长批次请让应用留在前台。运行中保存的设置从下一批开始生效；恢复默认设置会保留输出目录。

## 文件名与歌词

- **排序**：优先使用标题标签。缺少标题时，按文件名中第一个 ` - ` 后面的文字排序，列表里仍显示完整文件名主干。例如 `歌手 - 歌名.flac` 按“歌名”排序。
- **目录**：默认模板是 `{歌手} - {标题}`。用 `/` 建子目录，例如 `{专辑}/{标题}`。“保留目录结构”会沿用导入文件夹的相对层级。
- **随歌曲添加歌词**：优先使用同名 LRC，可选内嵌或外嵌。转 WAV 时使用系统解码器输出 16 位 PCM；开启歌词后自动改为外嵌。设备无法解码时，请查看该曲的失败原因。
- **独立下载歌词**：输入歌曲或公开歌单的 ID、网址或分享短链，另选保存目录。选择 `Music` 时写到 `Music/LRC`，直接选 `LRC` 时写入该目录。已有文件会跳过。

## 同名文件与原文件

“覆盖”针对输出目录中原有的文件。同一批内，如果后面的歌曲与前面已写出的音频或外嵌歌词重名，应用会给音频和歌词一起加序号，例如 `song (1).flac` 和 `song (1).lrc`。若序号已被占用，就继续找下一个。

“删除原文件”默认关闭，首次开启需要确认。只在输出成功后才会尝试删除源音频。多首歌共用一份 LRC 时，要等相关源音频全部成功删除才会清理歌词；有失败、跳过、部分完成或待处理的歌曲时会保留。

| 结果 | 如何处理 |
| --- | --- |
| 成功（`OK`） | 在输出目录检查实际文件名。 |
| 部分完成（`PARTIAL`） | 音频已写出。查看详情，确认歌词写入或原文件删除等步骤是否完成。 |
| 跳过（`SKIPPED`） | 检查同名文件和冲突设置。 |
| 失败（`FAILED`） | 查看原因，处理后可重试单曲或批量重试失败项。 |

## 模块与队列约定

- [app](app/) 负责 Compose 页面和队列状态。[AppViewModel](app/src/main/java/com/ncmconverter/app/AppViewModel.kt) 将界面默认策略设为 `OVERWRITE`，而直接构造后端 [ConversionOptions](backend/src/main/java/com/ncmconverter/backend/Models.kt) 时默认是 `RENAME`。
- [backend](backend/) 负责文件授权、预览、输出和进度事件。入口是 [NcmBackend](backend/src/main/java/com/ncmconverter/backend/NcmBackend.kt)。[Python 桥接层](backend/src/main/python/) 复用根目录的 [core](../core/)，无需另存一份。
- **重复导入**：同一文档按文件提供方和文档 ID 去重。先选文件、再选文件夹时保留原授权 URI，并补全后来发现的同名歌词。队列缓存最大边长 256 像素的压缩缩略图，显示时再解码。
- **停止**：界面通过 `stopRequested` 请求停止，继续收集事件，直到收到 `Completed(cancelled = true)`。准备中的文件不再提交；已经开始写入的文件会写完并报告 `TrackFinished`。收到停止请求后不再开始删除源文件。不要用取消收集协程代替停止按钮。
- **继续和重试**：按文件提供方返回的实际相对路径记录音频和外嵌歌词。`reservedOutputs` 保护同一输出目录内队列已写出的文件，`retainedSources` 保护其他未完成歌曲的源音频和歌词。

## 开发与测试

使用 JDK 17、Android SDK 36、Build Tools 36.0.0 和仓库自带的 Gradle 8.13 Wrapper。Android 模块使用 Python 3.13，与桌面 Python 环境分开。插件和库版本见 [版本目录](gradle/libs.versions.toml)。

应用从 [version.py](../version.py) 读取 `versionName`，按 `主版本 × 10000 + 次版本 × 100 + 修订号` 计算 `versionCode`。例如 1.5.0 对应 10500。

在 `android/` 下按需执行：

```bash
# JVM 测试：文件名、冲突处理、队列、歌词和 WAV
./gradlew :backend:testDebugUnitTest

# 设备测试：连接模拟器或真机后检查 SAF 和应用队列
./gradlew :backend:connectedDebugAndroidTest :app:connectedDebugAndroidTest
```

Python 端的集成测试从仓库根目录运行：`python -m pytest -q tests/android`。验证覆盖或删除行为时，请使用单独的测试目录和文件副本。

## 发布与签名

推送 `v*` 标签时，[Build 工作流](../.github/workflows/build.yml) 会在 Ubuntu 上运行后端 JVM 测试并构建 release APK，校验签名后作为 `NCM-Converter-android.apk` 与 macOS、Windows 安装包一起附加到 GitHub Release。手动触发该工作流只构建，不创建 Release。

release 签名由以下环境变量提供；本地缺少这些变量时，`assembleRelease` 产出未签名 APK：

| 环境变量 | 说明 |
| --- | --- |
| `ANDROID_KEYSTORE_PATH` | PKCS12 keystore 的本地路径（CI 从 Secret 解码到临时目录） |
| `ANDROID_KEYSTORE_PASSWORD` | keystore 密码 |
| `ANDROID_KEY_ALIAS` | 签名密钥别名 |
| `ANDROID_KEY_PASSWORD` | 密钥密码 |

GitHub 仓库 Secrets：`ANDROID_KEYSTORE_BASE64`（keystore 的 Base64）、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`。请备份 keystore 和密码；之后的版本必须使用同一密钥，才能覆盖升级。
