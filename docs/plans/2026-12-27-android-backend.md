# Android 后端迁移计划（2026-12-27）

关联 issue：[#148](https://github.com/zyw0815/ncm-converter/issues/148)

## 范围

本计划只做 Android **后端**，不做 Compose 页面、Activity 布局、主题或前端交互。

后端交付两块：

1. 共享 Python `core/` 的 Android 化改造（流式转换、无 numpy 的 XOR、SAF 友好的命名/冲突接口、bridge）。
2. `android/backend` Android library：SAF 导入/输出、缓存、预览、转换编排，以及供前端调用的 Kotlin API。

不做：WAV 转码、独立歌词下载、拼音排序、删除原文件、前台服务、签名发布、Google Play 上架。

## 已确认前提

- 用户的 NCM 位于公共目录 `/storage/emulated/0/Download/netease/cloudmusic/Music/`，SAF 可选，无需 Shizuku/root。
- 只申请 `INTERNET`（在线歌词）；读写使用 SAF / 应用缓存，不申请广泛存储权限。
- 桌面端行为与现有测试保持兼容。

## 工具链与版本

| 项 | 选择 |
| --- | --- |
| Chaquopy | 17.2.0（MIT） |
| Android 运行时 Python | 3.13 |
| Android Gradle Plugin / Gradle / JDK | 8.13.0 / 8.13 / 17 |
| compileSdk / targetSdk / minSdk | 36 / 36 / 26 |
| ABI | release 以 `arm64-v8a` 为主；debug 同时保留 `x86_64` 供模拟器测试 |
| Android Python 依赖 | `pycryptodome==3.21.0`、`mutagen==1.47.0`、`pypinyin==0.55.0`；**不装 numpy、Pillow** |
| 桌面依赖 | 保持 Python 3.9+；`pycryptodome` 同步升到 3.21.0 并回归 |

本机可能没有 Android SDK；构建前需安装 command-line tools、platform 36、build-tools，并使用 JDK 17 设置 `JAVA_HOME`。不要依赖被忽略的 `build/android-tooling/`。

## Python core 改造

### `core/ncm.py`

- 保留 `parse_ncm(data, decode_audio=True)` 的旧行为，继续被现有测试调用。
- 新增：
  - `NcmNeedMoreData(Exception)`，带 `required`（header 结束所需的总字节数）。
  - `NcmHeader`：`rc4_key`、`metadata`、`cover`、`audio_offset`。
  - `parse_ncm_header(data: bytes) -> NcmHeader`：只读 header；数据不足时抛 `NcmNeedMoreData`；魔数错误抛 `NotNcmError`。
  - `read_ncm_header(stream) -> NcmHeader`：从二进制流按需读 header；流结束视为损坏并抛 `NotNcmError`。
  - `iter_decrypted_chunks(stream, rc4_key, chunk_size=1 << 20)`：分块 XOR 音频，chunk 大小须为 256 的倍数。
- `xor_audio` 优先用 numpy；导入失败时回退到 `Crypto.Util.strxor`（重复 256 字节 pad），结果必须逐字节一致。
- 预览不得解密音频；转换不得整文件读入内存。
- 对明显的恶意头部长度做合理上限保护（需保证真实文件可解析）。

### `core/naming.py`

- 保留 `resolve_conflict(path, policy)`。
- 新增纯函数 `resolve_conflict_name(relative_path, policy, existing_names)`：
  - 路径统一用 `/` 分隔，返回最终相对路径或 `None`（skip）；
  - `rename` 规则与桌面一致：`song.flac` → `song (1).flac`；
  - 不访问文件系统。

### `core/converter.py`

- `ConvertResult` 增加 `output_rel_path: str = ""`。
- `convert_file(...)` 增加可选参数：
  - `existing_names: Optional[set[str]] = None`：提供时用 `resolve_conflict_name` 按相对路径决策（供 Android SAF 使用），输出写到 `out_dir` 下对应的相对路径；为 `None` 时保持桌面原逻辑。
  - `base_rel_dir: str = ""`：保留目录结构时的输出相对目录前缀（`/` 分隔）。
- Android 路径必须流式读取 NCM、分块写入本地暂存文件，再打标签/歌词；失败/跳过/部分完成的语义与桌面一致。
- 歌词仍由现有 `_maybe_embed_lyrics` 写本地暂存文件；bridge 自行推导 sidecar 相对路径。
- 现有调用方（GUI/tests）不传新参数时行为不变。

### 测试

- 覆盖 header 解析、不完整前缀（`required` 正确）、大于 chunk 的 NCM 流式转换逐字节正确、截断/损坏文件、numpy 缺失时 fallback XOR 与正确性、`existing_names` 的 skip/overwrite/rename、`base_rel_dir`、sidecar 输出。
- 现有 92 个测试必须继续通过。

## Python bridge

位置：`android/backend/src/main/python/ncm_bridge.py`。纯 Python、可在桌面 pytest 直接 import，不依赖 Android。

### `preview_ncm(path: str, cover_out: str) -> str`

`path` 为仅包含 NCM 前缀或完整 NCM 的本地文件。返回 JSON：

```json
{"status":"ok","title":"...","artists":["..."],"album":"...","format":"flac","coverPath":"/.../cover.bin"}
```

- header 不完整：`{"status":"need_more","required": 12345}`。
- 错误：`{"status":"error","reason":"..."}`。
- 无封面时 `coverPath` 为 `""`；有封面时把原始封面字节写到 `cover_out`。
- 不读/不解密音频；格式取 NCM metadata 声明值，缺失时为 `"?"`。

### `convert(request_json: str) -> str`

请求：

```json
{
  "sourcePath": "/cache/.../Song.ncm",
  "outDir": "/cache/.../output",
  "template": "{歌手} - {标题}",
  "conflict": "rename",
  "baseRelDir": "Album/Disc",
  "existingNames": ["Album/Disc/Old.flac"],
  "embedLyrics": true,
  "lyricsMode": "embed"
}
```

响应：

```json
{
  "status": "ok",
  "reason": "",
  "title": "...",
  "artist": "...",
  "album": "...",
  "fmt": "flac",
  "special": false,
  "passthrough": false,
  "outputPath": "/cache/.../output/Album/Disc/...flac",
  "outputRelPath": "Album/Disc/...flac",
  "sidecarPath": null,
  "sidecarRelPath": null
}
```

- `status` 为 `ok | partial | skipped | failed`，与 `ConvertResult` 对齐。
- bridge 不抛业务异常，统一转成 `status=failed`；传输/初始化异常由 Kotlin 处理。
- 被 `skip` 时不产生输出文件；失败时输出字段置空。
- `outputRelPath` 一律 `/` 分隔；sidecar 存在时给出 `.lrc` 的本地路径和相对路径。
- sidecar 与输出树已有 `.lrc` 撞名时，由 bridge 在转换后协调：`rename` 同时避开音频与 `.lrc` 并同步改名本地暂存文件；`skip` 整体跳过；`overwrite` 允许覆盖。

## Kotlin API

模块：`android/backend`，包名 `com.ncmconverter.backend`。

```kotlin
class NcmBackend private constructor(context: Context) {
    companion object { @JvmStatic fun getInstance(context: Context): NcmBackend }

    suspend fun importFiles(uris: List<Uri>): List<SourceTrack>
    suspend fun importTree(treeUri: Uri): List<SourceTrack>
    suspend fun preview(track: SourceTrack): TrackPreview
    fun convert(request: ConversionRequest): Flow<ConversionEvent>
}
```

模型：

- `SourceTrack(id, uri, displayName, relativeDir, sizeBytes, lyricUri?)`
- `TrackPreview(trackId, title, artists, album, format, cover: ByteArray?)`
- `ConversionRequest(tracks, outputTreeUri, options)`
- `ConversionOptions(template, conflictPolicy, keepDirectoryStructure, embedLyrics, lyricsMode)`
- `ConflictPolicy { OVERWRITE, RENAME, SKIP }`，Android 默认 `RENAME`
- `LyricsMode { EMBED, SIDECAR }`
- `ConversionEvent`: `Started(total)`、`TrackStarted(index,total,track)`、`TrackFinished(index,result)`、`Completed(summary)`
- `TrackResult(track, status, reason, title, artist, album, format, special, outputUri?, outputRelativePath?, outputDisplayName?)`
- `TrackStatus { OK, PARTIAL, SKIPPED, FAILED }`
- `ConversionSummary(total, succeeded, partial, skipped, failed, cancelled)`

行为：

- 前端负责系统文件/目录选择、持久授权和把 URI 交给后端；后端不提供前端页面。
- `importFiles` 过滤 `.ncm/.mp3/.flac`；`importTree` 递归枚举并配对相邻同名 `.lrc`。不支持的扩展名忽略；不复制整批文件到缓存。
- 预览：NCM 只从 SAF 读 header 前缀（不足时按 `required` 扩张）交给 bridge；MP3/FLAC 用 `MediaMetadataRetriever` 从 URI 读取标签/封面，失败回退文件名与扩展名。
- 转换：一次处理一个文件；把单个源文件（及配对 `.lrc`）暂存到 `cacheDir/ncm-backend/<job>/input`，调用 bridge 输出到 `.../output`，再通过 SAF 写入用户选择的输出树；无论成功失败都清理 job 目录。检查可用空间；写入失败不留下半成品（能删则删）。
- 冲突：转换前枚举输出树已有文件名（相对路径，`/` 分隔）传给 bridge，按策略生成最终名称；每提交一个文件后更新集合。输出文件名/目录受命名模板与 `keepDirectoryStructure` 控制；`baseRelDir` 来自 `SourceTrack.relativeDir`。
- 覆盖：优先对已存在文档 `openOutputStream(..., "wt")`；provider 不允许时返回失败，不静默改名。
- 取消：协程取消在文件之间生效；当前文件完成后不再提交并清理缓存。`convert` 用 Mutex 串行化。
- `INTERNET` 权限由前端 app manifest 声明；后端不自行添加存储权限。
- 后端库通过 Chaquopy 启动 Python（未启动时 `Python.start(AndroidPlatform(context))`）；最终 app 也可用 `PyApplication`。
- Python `core/` 通过 Gradle task 同步到生成目录后加入 Chaquopy sourceSet，禁止复制/分叉源码。

## Android 工程

```text
android/
  settings.gradle.kts
  build.gradle.kts
  gradle.properties
  gradle/libs.versions.toml
  gradlew / gradle/wrapper/...
  backend/
    build.gradle.kts
    src/main/AndroidManifest.xml
    src/main/java/com/ncmconverter/backend/...
    src/main/python/ncm_bridge.py
    src/test/...
    src/androidTest/...
  README.md
```

## 验证

- 桌面：`QT_QPA_PLATFORM=offscreen python -m pytest -q`。
- Android：`./gradlew :backend:testDebugUnitTest :backend:assembleDebug`；如环境允许，再跑 `:backend:connectedDebugAndroidTest`（需模拟器/真机）。
- 合成 NCM 测试数据用 `tests/conftest.py` 的构造逻辑生成，不提交真实音频。
- 真机/模拟器验收要点：公共目录 NCM 预览、转换 FLAC/MP3、标签/封面、内嵌/外嵌歌词、三种冲突、保留目录、缓存清理、跳过损坏文件。
