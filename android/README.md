# ncm-converter Android（Compose 前端 + 共享 core 后端）

本目录包含 Android 版的两部分：

- `android/app`：Jetpack Compose 前端，按仓库内原型 `dist/NCM-Android-Preview.html` 实现（队列、管理与重试、设置、历史、独立歌词下载、WAV、删源等）。
- `android/backend`：Android 后端库，把仓库共享的 Python `core/`（NCM 解析/转换、标签、歌词）通过 Chaquopy 跑在 Android 上，并用 Kotlin 包一层 SAF 导入/输出、缓存、预览与转换编排。后端自身不申请存储权限，也不包含 UI。

> 下面第 1–8 节主要是后端库的接口、行为与验证记录；文末「Android 应用（`android/app`）」是前端构建与验证说明。

- 后端计划与契约：[`docs/plans/2026-12-27-android-backend.md`](../docs/plans/2026-12-27-android-backend.md)
- 前端计划与清单：[`docs/plans/2026-12-28-android-ui.md`](../docs/plans/2026-12-28-android-ui.md)
- 模块：`android/backend`，包名 `com.ncmconverter.backend`，产物是 Android library（AAR）
- Python bridge：`android/backend/src/main/python/ncm_bridge.py`（`preview_ncm` / `convert`，纯 Python，桌面 pytest 可直接 import）
- 共享 Python 源码：仓库根 `core/`，**不复制、不分叉**；Gradle 任务 `syncCorePython` 在构建前把它同步到 `android/backend/build/generated/python/core/` 并加入 Chaquopy sourceSet。

---

## 1. 工具链与版本

| 项 | 版本 / 选择 | 说明 |
| --- | --- | --- |
| Android Gradle Plugin | 8.13.0 | `gradle/libs.versions.toml` |
| Gradle | 8.13（wrapper） | `./gradlew`，首次会下载发行包 |
| JDK | 17 | AGP 8.13 / Gradle 8.13 需 JDK 17；默认 `java` 若是 27 必须显式 `JAVA_HOME` |
| Kotlin | 2.2.21 | `org.jetbrains.kotlin.android` |
| Chaquopy | 17.2.0 | 通过 Maven Central 解析；只在本 library 模块应用 |
| Android 运行时 Python | 3.13 | 构建机需有 `python3.13` 在 `PATH`（Chaquopy `buildPython` 自动查找；也可本地覆盖，见下） |
| compileSdk | 36 | |
| minSdk | 26 | |
| targetSdk | 36 | library 不在 AAR 中声明 targetSdk；这里通过 `testOptions.targetSdk = 36` 固定测试目标，宿主 app 自行声明 targetSdk 36 |
| build-tools | 36.0.0 | 显式 pinned（AGP 8.13 对 library 默认 35.0.0） |
| ABI | `arm64-v8a`、`x86_64` | 见 `backend/build.gradle.kts` 的 `ndk.abiFilters`；x86_64 供模拟器。当前 debug 与 release 都打包两种 ABI（Chaquopy 的 pip 依赖也按 ABI 打包）；release 只保留 arm64 的裁剪列为后续事项（计划允许“可后续”） |
| Android Python 依赖 | `pycryptodome==3.21.0`、`mutagen==1.47.0`、`pypinyin==0.55.0` | 仅这三个；**不装 numpy / Pillow**（`core/ncm.py` 在无 numpy 时回退 `Crypto.Util.strxor`） |
| JVM 测试 | JUnit 4.13.2、`kotlinx-coroutines-test`、`org.json:json`（仅 test） | 纯 JVM，不需要设备 |
| Instrumented 测试 | `androidx.test.ext:junit`、`androidx.test:runner`、`androidx.test:rules` | 使用测试内置的 `TestDocumentsProvider` 模拟 SAF |

`pycryptodome 3.21.0` 在 Chaquopy 的包索引里有 `cp313` 的 `arm64_v8a` / `x86_64` Android wheel；`mutagen`、`pypinyin` 为纯 Python wheel，来自 PyPI。

---

## 2. 构建与测试

前置条件：

1. JDK 17（例如 `export JAVA_HOME=/path/to/jdk-17`）。
2. Android SDK：`platforms;android-36`、`build-tools;36.0.0`（`platform-tools` 仅模拟器/真机需要）。SDK 可以放任意目录：
   - 在 `android/local.properties` 写 `sdk.dir=/path/to/Android/sdk`（**不入库**，已被根 `.gitignore` 忽略），或
   - `export ANDROID_HOME=/path/to/Android/sdk`。
3. `python3.13` 在 `PATH` 上（Chaquopy 构建 Python 依赖 / 字节码用）。若本机命令名不同，可在本地（不要提交）给 `chaquopy.defaultConfig` 加 `buildPython("/path/to/python3.13")`，或临时调整 `PATH`。

```bash
cd android
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME="$HOME/Library/Android/sdk"     # 或写 local.properties
printf 'sdk.dir=%s\n' "$ANDROID_HOME" > local.properties

# 单元测试 + debug AAR
./gradlew :backend:testDebugUnitTest :backend:assembleDebug

# 编译 instrumented 测试 APK（不需要设备）
./gradlew :backend:assembleDebugAndroidTest

# 有模拟器/真机时运行 instrumented 测试
./gradlew :backend:connectedDebugAndroidTest
```

### 模拟器（本地验证用）

```bash
# 安装 emulator 与一个系统镜像（例如 system-images;android-36;aosp_atd;arm64-v8a），创建 AVD 后：
"$ANDROID_HOME/emulator/emulator" -avd <avd-name> -no-window -no-audio -no-boot-anim -gpu swiftshader_indirect &
"$ANDROID_HOME/platform-tools/adb" wait-for-device
# 等待 sys.boot_completed=1 后：
./gradlew :backend:connectedDebugAndroidTest
```

### 常见环境问题

- **`dl.google.com` 不可达/不稳定**：仓库只声明标准 `google()` / `mavenCentral()`；如果本机访问 Google Maven 失败（TLS handshake 被重置等），用**本机** Gradle init script（如 `~/.gradle/init.d/`，不属于本仓库）把 Google Maven 指到镜像（例如 Aliyun `https://maven.aliyun.com/repository/google`）即可，不要改成提交进仓库的镜像地址。Android SDK 包也可用镜像下载后手动放进 SDK 目录并接受 license。
- **Gradle 使用 Java 27 报错**：Gradle 8.13 / AGP 8.13 需要 JDK 17；务必显式 `JAVA_HOME`。
- **首次构建慢**：要下载 Gradle 8.13、AGP、Kotlin、Chaquopy 及两个 ABI 的 Python 依赖。之后增量构建很快。
- **`syncCorePython` 什么时候跑**：`preBuild` 以及 Chaquopy 的 Python 相关任务（`merge*PythonSources`、`generate*Python*` 等）都依赖它。改动 `core/` 后重新构建即会同步。生成目录在 `android/backend/build/generated/python/core/`，不进入源码树。

### 产物位置（均被 `.gitignore` 忽略，不入库）

| 产物 | 路径 |
| --- | --- |
| Debug AAR | `android/backend/build/outputs/aar/backend-debug.aar` |
| Release AAR | `android/backend/build/outputs/aar/backend-release.aar`（`./gradlew :backend:assembleRelease`） |
| Instrumented 测试 APK | `android/backend/build/outputs/apk/androidTest/debug/backend-debug-androidTest.apk` |
| JVM 测试报告 | `android/backend/build/reports/tests/testDebugUnitTest/index.html` |
| Instrumented 测试报告 | `android/backend/build/reports/androidTests/connected/debug/index.html` |

AAR 已自带 Chaquopy 运行时、Python 3.13 stdlib、三个 pip 依赖（按 ABI）以及同步进去的 `core/` 与 `ncm_bridge.py`；宿主 app 不需要再应用 Chaquopy。

---

## 3. 前端接入

### 3.1 引入库

推荐直接依赖构建好的 AAR（或发布到内部 Maven 仓库）：

```kotlin
// 宿主 app 的 build.gradle.kts
dependencies {
    implementation(files("libs/backend-release.aar"))   // 或 debug AAR / Maven 坐标
}
```

要求宿主 app：

- `compileSdk = 36`、`minSdk = 26`、`targetSdk = 36`；
- 不要同时应用 `com.chaquo.python`（Chaquopy 每个 app 只能在一个模块使用；后端 library 已经应用）；
- 若宿主 app 自己设置了 `ndk.abiFilters`，必须至少包含 `arm64-v8a`（真机）或 `x86_64`（x86_64 模拟器）——AAR 里两种 ABI 的 Python 运行时都有；
- 在宿主 `AndroidManifest.xml` 声明 `android.permission.INTERNET` **仅当**需要在线歌词（见 3.4）。后端不声明任何权限，不申请存储权限。

也可以把 `android/backend` 作为源码子工程接入（保持仓库目录结构 `android/backend` 与根 `core/`；`syncCorePython` 用 `../../core` 定位共享源码）。此时宿主根工程同样不要应用 Chaquopy，且不要把它和宿主自己的 Chaquopy 模块混用。

### 3.2 URI 授权（SAF）

后端只接受调用方交进来的 URI/树 URI，**不弹选择器、不申请权限**。选择与持久授权由前端完成：

```kotlin
// 输出目录（tree URI，需要读写持久授权）
private val pickOutputTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
    if (uri != null) {
        contentResolver.takePersistableUriPermission(
            uri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
        outputTreeUri = uri
    }
}
pickOutputTree.launch(null)

// 音频文件（可以多选；NCM 不是标准 MIME，建议放宽类型）
private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
    lifecycleScope.launch {
        val tracks: List<SourceTrack> = backend.importFiles(uris)
        // ...
    }
}
pickFiles.launch(arrayOf("*/*"))
```

- `importFiles(uris)` 过滤 `.ncm/.mp3/.flac`（大小写不敏感），忽略其它文件；`.lrc` 不成为轨道，但会与同目录同主名的音频配对（所以想让歌词配对时，把相邻 `.lrc` 的 URI 一起传进来）。不复制文件到缓存，只读元数据；重复 URI 只保留一次。
- `importTree(treeUri)` 递归枚举整棵树，返回按 `(relativeDir, displayName)` 排序的音频轨道；`relativeDir` 是相对树根的 `/` 分隔目录（根下为 `""`）；同目录同主名的 `.lrc`（大小写不敏感）被配对到 `lyricUri`；不支持的扩展名忽略；读不了的子目录跳过并打日志；无效 URI 返回空列表而不抛异常。`importTree` 也接受单个文档 URI 当作文件夹。
- 树 URI 需要前端保留 `READ | WRITE` 持久授权；文件 URI 需要 `READ`。

### 3.3 预览

```kotlin
val preview: TrackPreview = backend.preview(track)
// preview.title / artists / album / format / cover: ByteArray?
```

- **NCM**：只从源 URI 读取 header 前缀（首轮 256 字节，之后按 bridge 返回的 `need_more.required` 逐步扩张；`required > 源文件大小`、前缀到 EOF 仍不足、`required` 超过 48 MiB 或连续无进展都按损坏/截断处理）；**不读取、不解密音频**。音频数据不被触碰，临时前缀文件与封面文件在 `cacheDir/ncm-backend/preview-*` 下，结束即删。
- **MP3 / FLAC**：`MediaMetadataRetriever` 读取标题/艺术家/专辑/内嵌封面；缺字段时回退：标题=文件主名、艺术家=空、专辑=""; `format` 取 MIME 推断，失败时取扩展名。
- **封面**：`cover` 是**重新编码后的 JPEG 字节**（长边 ≤ 512 px、质量 85）；无法解码时原样返回原始字节（≤ 8 MiB），否则 `null`。无封面为 `null`。
- **错误处理**：预览不抛业务异常。损坏/截断的 NCM、打不开的 URI、Python 初始化失败等都会记录日志并回退为“文件名 + 格式”预览（NCM 的 `format` 为 `"?"`，MP3/FLAC 为扩展名），`cover = null`。因此前端无法从 `TrackPreview` 区分“无标签”和“预览失败”；如需严格报错请预先校验或直接调用 `convert` 看 `TrackResult`。

### 3.4 转换

```kotlin
val backend = NcmBackend.getInstance(applicationContext)
val options = ConversionOptions(
    template = "{歌手} - {标题}",          // 桌面同款模板，支持 {歌手}/{标题}/{专辑}；"/" 可建子目录
    conflictPolicy = ConflictPolicy.RENAME, // Android 默认 RENAME
    keepDirectoryStructure = true,         // 保留 importTree 的相对目录（"Inbox/Album/Disc"）
    embedLyrics = true,                    // 本地 .lrc 优先；缺失且有 musicId 时会尝试在线歌词
    lyricsMode = LyricsMode.SIDECAR,       // EMBED：写入标签；SIDECAR：输出旁生成同名 .lrc
)
val request = ConversionRequest(tracks, outputTreeUri, options)

lifecycleScope.launch {
    backend.convert(request).collect { event ->
        when (event) {
            is ConversionEvent.Started -> { /* event.total */ }
            is ConversionEvent.TrackStarted -> { /* event.index(0 起), event.total, event.track */ }
            is ConversionEvent.TrackFinished -> {
                val r = event.result
                // r.status: OK / PARTIAL / SKIPPED / FAILED；r.reason 为可展示的原因
                // r.title/artist/album/format/special；成功后 r.outputUri / outputRelativePath / outputDisplayName
            }
            is ConversionEvent.Completed -> { /* event.summary: total/succeeded/partial/skipped/failed/cancelled */ }
        }
    }
}
```

`convert` 返回冷 `Flow`，每次收集才真正开始，并在 `Dispatchers.IO` 上运行。**业务错误全部落在 `TrackResult`**（`FAILED` / `PARTIAL` / `SKIPPED`），不会以异常形式抛出；只有结构化取消 (`CancellationException`) 会向上传播。真正意外的编程错误（如 OOM）不保证捕获。

事件顺序固定：`Started(total)` → 每个被处理的轨道 `TrackStarted(index,total,track)` + `TrackFinished(index,result)` → `Completed(summary)`。`index` **从 0 开始**；`total` 恒等于 `request.tracks.size`。`summary.total` 是请求轨道总数，`succeeded + partial + skipped + failed` 是实际处理完的数量；被取消时未处理的轨道不发事件，`cancelled = true`（`Completed` 在取消时通常无法送达收集方，见下）。

**在线歌词与网络**：`embedLyrics = true` 且本地没有同名 `.lrc`、NCM metadata 有十进制 `musicId` 时，`core` 会请求网易云歌词接口。前端需声明 `INTERNET`。不需要网络时把 `embedLyrics` 设为 `false`，或提供本地 `.lrc`。测试全部避免网络。

**取消**：在可取消的协程里收集（如 `viewModelScope.launch` / `lifecycleScope.launch`），取消收集协程即可。语义：

- 取消在**文件之间**生效；
- 取消发生时正在转换的文件会先完成 Python 侧的暂存 + 转换（`NonCancellable`），但**不会提交**到输出树，随后清理缓存并以 `CancellationException` 结束；
- 若取消发生在 SAF 提交阶段，则允许当前提交完成，之后不再处理后续文件；
- 取消时 `Completed` 通常无法送达（协程已取消）；未处理的轨道不会产生 `TrackStarted`/`TrackFinished`；缓存与临时目录始终在 `finally` 中清理；
- 同一 `NcmBackend` 实例的多个 `convert` 收集由 `Mutex` 串行化；等待互斥锁时取消会直接退出且不产生任何事件/副作用。`NcmBackend` 是进程级单例，因此同一进程内转换天然串行。

**结果映射**：

| 情况 | `TrackStatus` | 输出字段 |
| --- | --- | --- |
| bridge `ok`，提交成功 | `OK` | `outputUri` / `outputRelativePath` / `outputDisplayName` 均非空 |
| bridge `ok`，但歌词暂存失败 / 歌词提交失败 / bridge 报告的 sidecar 本地文件异常 | `PARTIAL` | 音频已提交，输出字段指向音频；`reason` 含失败说明 |
| bridge `partial`，提交成功 | `PARTIAL` | 同上；`reason` 来自 bridge |
| bridge `skipped`（如 `SKIP` 策略命中；或非 NCM 内容） | `SKIPPED` | 全部为 `null`；`title/artist/album/format` 若 bridge 有给则保留 |
| bridge `failed`、bridge 响应无法解析、Python/Chaquopy 调用异常、**提交失败**（覆盖被拒、创建失败、路径非法等）、暂存失败、缓存空间不足、输出树无法访问 | `FAILED` | 全部为 `null`；`reason` 说明原因 |

`sidecar`（`SIDECAR` 模式且确实生成了 `.lrc`）时，`TrackResult` 没有单独的 sidecar 字段：sidecar 与音频同目录、同主名，路径 = 把 `outputRelativePath` 的扩展名换成 `.lrc`（`output.DisplayName` 同理）。若发生 provider 自动改名，以 `outputRelativePath` 为准。

---

## 4. 行为细节与边界

### 4.1 导入

- 支持扩展名仅 `ncm`、`mp3`、`flac`（忽略大小写）。`.lrc` 只用于配对，不会成为轨道；`.wav`、图片、文本等忽略。
- `SourceTrack.id` = 该 URI 字符串的 SHA-256 十六进制（64 字符）；`TrackPreview.trackId` 与 `TrackStarted.track.id`、`TrackResult.track.id` 一致。
- `sizeBytes` 优先来自 `OpenableColumns.SIZE`，否则用 `openAssetFileDescriptor` 的 length，再否则 `-1`（未知）。`-1` 时转换阶段的缓存空间检查改为在暂存后按实际大小检查。
- `importFiles` 按 `file://` 父目录或同一提供方的路径型文档 ID 配对歌词。父目录未知时，只接受同一提供方、父目录也未知且同名候选唯一的歌词。`importTree` 在 `Dispatchers.IO` 扫描并按目录配对，主名忽略大小写。
- 同一提供方下，禁止覆盖与本批次源音频或源歌词具有相同文档 ID 的文件。不同提供方可能指向相同文件，建议选择独立输出目录。

### 4.2 转换流水线（每个轨道）

1. 在 `cacheDir/ncm-backend/convert-<uuid>/track-<i>/input` 与 `.../output` 下工作；每次 `convert` 开始会清掉遗留的 `convert-*` 目录（互斥锁保证进程内没有并发转换）。
2. **空间检查（启发式）**：已知 `sizeBytes` 时要求 `可用空间 ≥ size + 16 MiB`；暂存后要求 `可用空间 ≥ 暂存大小 + 16 MiB`。不足则该轨道 `FAILED`（原因含“缓存空间不足”），不调用 bridge。16 MiB 是固定余量，不保证覆盖极大封面/标签；磁盘满时 bridge 或提交失败会转成 `FAILED`。
3. **暂存**：源显示名经清洗（`/`、`\`、`<>:"|?*`、控制字符替换为 `_`，去掉首尾空白与尾部点，UTF-8 截断保留扩展名）后作为输入文件名；配对 `.lrc` 以**相同目录、相同主名**暂存为 `<主名>.lrc`（`read_lyrics` 按此查找）。`displayName` 里的路径分隔符不会逃出暂存目录。音频读取失败 → `FAILED`；`.lrc` 读取失败不阻止音频转换，但最终结果若原本为 `OK` 会降为 `PARTIAL` 并附原因。`embedLyrics=false` 时不暂存 `.lrc`。
4. **调用 bridge**：请求 JSON 字段固定为 `sourcePath`、`outDir`、`template`、`conflict`（`overwrite|rename|skip`）、`baseRelDir`、`existingNames`（排序后的数组）、`embedLyrics`、`lyricsMode`（`embed|sidecar`）。`baseRelDir` = `keepDirectoryStructure ? sanitize(relativeDir) : ""`；清洗规则：`\`→`/`，丢弃空段、`.`、`..`，去首尾空白，控制字符替换，`/` 连接。
5. **校验 bridge 输出**：`outputPath` 必须位于本次 `output/` 目录内（规范化路径前缀检查）且文件存在；`outputRelPath`/`sidecarRelPath` 必须通过严格校验（非空、非绝对、无 `.`/`..`/空段/控制字符、单段 ≤255 字节）；sidecar 必须与音频同目录同主名、扩展名 `.lrc`、本地文件位于 `output/` 且存在。任一不满足 → `FAILED`（不会把 bridge 给出的任意路径写进输出树）。
6. **提交到 SAF**（见 4.3），成功后把实际音频相对路径与 sidecar 相对路径加入 `existingNames`。
7. 每个轨道结束（成功/失败/跳过/取消）立即删除 `track-<i>`；整次 `convert` 的 `finally` 再删除 job 目录。预览的 `preview-*` 临时目录在预览结束时删除。

### 4.3 SAF 输出与冲突

- 树在转换开始时由 `SafTreeSink.open` 枚举一次：递归列出所有文件（不只是音频），相对路径统一 `/` 分隔（根下 `Song.flac`，子目录 `Album/Disc/Song.flac`），不安全的显示名（含 `/`、`\`、控制字符、`.`、`..`）被忽略。**`existingNames` 包含输出树内所有已存在文件**（含无关文件、原有 `.lrc`）并传给 bridge。
- 每提交一个音频（及 sidecar）后，把**实际**相对路径加回集合；下一轨道的 bridge 请求能看到更新后的集合。provider 自动改名时加入的是改名后的实际路径。
- 名称决策由 Python bridge 基于 `existingNames` 完成（与桌面 `resolve_conflict_name` 一致；`rename` 为 `song.flac → song (1).flac`；sidecar 冲突也由 bridge 处理：`rename` 会同时避开已有 `.lrc` 并改名，`skip` 在确实要写 `.lrc` 而目标已存在时整体跳过）。Kotlin 侧按策略执行写入语义：
  - **`OVERWRITE`**：先将已有文档备份至应用私有目录，再以 `wt` 原地覆盖。需要额外容纳一个旧文件的空间；备份或打开失败时中止。若写入失败，尝试恢复原内容，不删除原文档。若恢复也失败，优先把 `.bak` 保存到目标目录，否则保留在 `noBackupFilesDir/overwrite`，具体位置见 `reason`。如备份时发现目标已消失，重新列出父目录确认后才按原名新建。
  - **`RENAME`**：bridge 已给出不冲突的新名字；Kotlin 新建文档。若发现目标意外仍存在（竞态或集合不同步），返回 `FAILED`（不覆盖）。若 provider 自己把新文件改名（例如返回 `song (3).flac`），以实际名为准返回，sidecar 也跟随实际主名（`song (3).lrc`）。
  - **`SKIP`**：已有目标直接跳过。并发写入导致新文档被自动改名时，删除新副本后返回 `SKIPPED`；若删除失败则返回 `FAILED`，并提示剩余副本的文件名。
  - **sidecar 兜底**：在 `RENAME`/`SKIP` 下若 sidecar 目标已存在（bridge 未避开时的竞态兜底），在写音频**之前**返回 `FAILED`，避免出现音频/歌词不一致；`OVERWRITE` 下 sidecar 存在则覆盖。sidecar 写入失败或 provider 把 `.lrc` 改成不匹配的名字（此时删除该 `.lrc`）不会删除已成功写入的音频，而是将结果降为 `PARTIAL` 并附原因。
- 目录：输出所需父目录（`baseRelDir` 与模板里的 `/` 段）按需通过 `DocumentsContract.createDocument(..., MIME_TYPE_DIR, name)` 创建；若某段路径被同名文件占用则返回 `FAILED`。provider 把目录改名时放弃写入并 `FAILED`。
- 新建文件：`DocumentsContract.createDocument` 后 `openOutputStream(uri, "w")` 流式写入（64 KiB buffer），写完查询实际 `DISPLAY_NAME`；写失败会 `deleteDocument` 刚创建的文件（能删则删）。不把整个文件读入 Kotlin 内存。
- 全部 SAF 操作直接走 `DocumentsContract` + `ContentResolver`，不依赖 `DocumentFile` 包装、不需要存储权限。
- 正常情况下输出树只有最终音频与可选的 `.lrc`。恢复原文件或清理副本失败时，前端应展示完整的 `reason`，方便用户找到保留的文件。

### 4.4 不做 / 限制

- 不做：WAV 转码、独立歌词下载 UI、拼音排序（`core/title_sort.py` 未接入转换）、删除原文件、前台服务、签名发布、Google Play 上架、任何前端界面。
- 不做整文件读入：NCM 转换在 Python 侧流式分块解密（`core` 负责），Kotlin 侧按流拷贝；NCM 预览只读 header 前缀。
- 输出树在每次 `convert` 开始时**整树递归枚举**（`existingNames` 需要所有已存在文件）；树非常大（数万文件）时会有一次枚举开销。目录深度上限 64。
- 同名文件/目录冲突、provider 不支持 `"wt"`、只读树等都会变成 `TrackResult` 失败原因，而不是异常；错误文案目前是中文（与桌面端一致），没有独立的错误码枚举。
- `TrackPreview.cover` 经过 JPEG 重编码（可能丢失透明通道、改变原始字节）；需要原始封面字节的场景目前没有 API。
- `MediaMetadataRetriever` 对不同容器的标签支持由系统决定：多艺术家可能以单个拼接字符串返回（`artists` 为单元素列表），甚至只返回其中一个。API 36 模拟器实测：转换产物 FLAC 的 `artist` Vorbis 注释有两个值（周杰伦、方文山），`MediaMetadataRetriever` 只返回了 `方文山`；MP3 的 ID3 `TPE1` 为 `周杰伦/方文山` 拼接形式。因此 MP3/FLAC 预览的 `artists` 可能与 NCM header 预览（完整列表）不一致；无法识别的字段回退为空/文件名。
- 在线歌词依赖 `INTERNET` 与网易云接口可用性；无网络/被限流时不会让音频失败，只是 `reason` 里会记录“在线歌词获取失败：…”。
- ABI：当前 debug 与 release AAR 都包含 `arm64-v8a + x86_64`（Chaquopy 按 ABI 打包 Python 运行时与 requirements，单 ABI 约减半体积）。release 只保留 `arm64-v8a` 的裁剪是后续事项；宿主 app 也可以在自身 `ndk.abiFilters` 里只保留 `arm64-v8a`（但 AAR 内仍含 x86_64 资产）。
- 未在真实设备/公共目录（`/storage/emulated/0/Download/netease/cloudmusic/Music/`）上回归；instrumented 测试使用测试专用 `TestDocumentsProvider`，不是系统 `ExternalStorageProvider`。系统 provider 的行为差异（例如个别厂商对 `"wt"` 的支持、显示名限制）需要真机验证。

---

## 5. 测试

### 5.1 JVM 单元测试（`src/test`，无需设备）

`./gradlew :backend:testDebugUnitTest`，当前 **79 个测试**：

- `FileNamesTest`：扩展名/主名、`baseRelDir`/相对路径安全清洗、暂存文件名清洗与 Unicode 截断、sidecar 同目录同主名规则、`.lrc` 配对大小写与确定性、MIME 映射、SHA-256 ID。
- `BridgeProtocolTest`：请求 JSON 恰为 8 个契约字段、`existingNames` 排序、枚举到 bridge 字符串映射、`convert`/`preview` 响应解析（ok/partial/skipped/failed/need_more/error/未知状态/非法 JSON）、`ConversionOptions` Android 默认值、`SummaryAccumulator`。
- `OutputCommitterTest`（`FakeTreeSink`）：`OVERWRITE` 原地覆盖/不静默改名/拒绝 `"wt"` 显式失败/目标消失回退创建；`RENAME`/`SKIP` 的防御路径；provider 自动改名时音频与 sidecar 跟随、`SKIP` 竞态删除；sidecar 创建、覆盖、失败保留音频并报 `PARTIAL`、provider 改名 `.lrc` 被删除；非法/越界/不一致路径在写入前被拒。
- `ConversionEngineTest`（fake bridge + fake stager + fake tree）：完整事件顺序与汇总；bridge 请求字段、暂存路径在 job 缓存内、`existingNames` 初始值与逐轨更新（音频 + sidecar）；三种冲突策略端到端；provider 拒绝覆盖；暂存失败隔离；bridge 失败/非法 JSON/抛异常 → `FAILED` 且继续后续轨道；缺失/越界输出文件；歌词暂存失败 → `PARTIAL`；sidecar 提交失败 → `PARTIAL` 且下一轨不看到不存在的 sidecar；空间不足（暂存前/后）；缓存目录不可用；输出树打开失败（全部轨道失败）；空列表；取消（文件间取消、转换中取消不提交、提交中取消让提交完成）；`Mutex` 串行（含并发收集与重枚举后改名）与等待互斥锁时取消。

### 5.2 Instrumented 测试（`src/androidTest`，需要设备/模拟器）

`./gradlew :backend:connectedDebugAndroidTest`。测试用合成夹具（`/tmp` 同款：静音 FLAC/MP3 + JPEG 封面，无版权音频）以 base64 存在 `src/androidTest/assets/*.b64.txt`（避免把 `.ncm/.flac/.mp3` 提交进仓库）；测试运行时解码到 cache。`TestDocumentsProvider` 是一个进程内 SAF `DocumentsProvider`，把 `cacheDir/test-tree` 暴露成树，并支持 `rejectWt`、`failCreateNames`、自动改名等故障开关。

- `BackendPreviewInstrumentedTest`：NCM 预览（仅 header 前缀）返回标签与降采样封面；MP3 NCM 夹具；截断/伪 NCM 回退；不可读 URI 不抛异常；MP3/FLAC 经 `MediaMetadataRetriever` 读取空白音频回退与转换产物（标签 + 内嵌封面）；单例与 Python 启动。
- `BridgeInstrumentedTest`：真实 Chaquopy 上 `preview_ncm` 的 `need_more` 多次收敛循环；`convert` 的 rename/skip/overwrite + sidecar；MP3 输出；损坏 NCM → `failed`、非 NCM → `skipped`。
- `BackendImportInstrumentedTest`：`importTree` 递归/排序/配对/过滤/尺寸/不写缓存；`importFiles` 同目录配对、去重、`file://` 兼容、不可读 URI 忽略；无效 tree URI 返回空；单个文档 URI 当文件夹。
- `SafWritesInstrumentedTest`：覆盖成功、拒绝打开、写入失败回滚、回滚失败保留备份、源文件保护、目标消失、跳过时清理失败。
- `BackendSafConversionInstrumentedTest`：端到端两轨（FLAC+MP3）转换到 SAF 树：目录保留、模板文件名、sidecar 内容、源文件不变、提交产物可就地预览（标签+封面）、汇总与缓存清理；`RENAME` 保留旧文件并写编号副本；`SKIP` 不写任何输出；`OVERWRITE` 原地替换音频与 sidecar；provider 拒绝 `"wt"` 显式失败且原文件不动；sidecar 创建失败 → `PARTIAL`；模板子目录创建；取消（不提交当前文件、缓存清理）；`keepDirectoryStructure=false` 写到树根。

### 5.3 本次实现的实际验证结果

见本文件末尾“验证记录”。

---

## 6. 代码结构

```text
android/
  settings.gradle.kts / build.gradle.kts / gradle.properties
  gradle/libs.versions.toml
  gradle/wrapper/…, gradlew, gradlew.bat        # Gradle 8.13 wrapper（入库）
  backend/
    build.gradle.kts                            # AGP/Kotlin/Chaquopy、core sync、依赖
    consumer-rules.pro
    src/main/AndroidManifest.xml                # 空 manifest：不声明权限
    src/main/python/ncm_bridge.py               # Python bridge（由 Python 侧维护）
    src/main/java/com/ncmconverter/backend/
      NcmBackend.kt          # 公开门面：getInstance/importFiles/importTree/preview/convert
      Models.kt              # SourceTrack/TrackPreview/ConversionOptions/ConversionRequest/
                             # ConversionEvent/TrackResult/ConversionSummary/枚举
      FileNames.kt           # 纯函数：命名/路径清洗与校验、lrc 配对、MIME、track id
      BridgeProtocol.kt      # 纯函数：bridge JSON 请求构造与响应解析
      OutputCommitter.kt     # 纯逻辑：TreeSink 抽象、冲突写入语义、sidecar、路径校验
      ConversionEngine.kt    # 纯编排：缓存/空间/暂存/bridge/提交/取消/Mutex/汇总（JVM 可测）
      SafTreeSink.kt         # SAF 实现：DocumentsContract 枚举、创建目录/文件、wt 覆盖、删除
      PythonBridge.kt        # Chaquopy：PythonRuntime.ensureStarted、preview_ncm/convert 调用
      PreviewLoader.kt       # NCM header 前缀循环、MediaMetadataRetriever、封面降采样
      AndroidIo.kt           # SAF 暂存、importFiles/importTree、URI 元数据查询
    src/test/…               # 79 个 JVM 测试 + TestFakes
    src/androidTest/…        # 4 个 instrumented 测试类 + TestDocumentsProvider + b64 夹具
    src/androidTest/AndroidManifest.xml         # 注册 TestDocumentsProvider
  README.md
```

内部类（`internal`）不对外暴露；宿主只依赖 `NcmBackend` 与 `Models.kt` 中的公开类型。

---

## 7. 与 Python bridge / core 的对接

- 请求字段严格为：`sourcePath`、`outDir`、`template`、`conflict`、`baseRelDir`、`existingNames`、`embedLyrics`、`lyricsMode`（见 `BridgeProtocol.buildRequestJson`）。
- 响应字段：`status`、`reason`、`title`、`artist`、`album`、`fmt`、`special`、`passthrough`、`outputPath`、`outputRelPath`、`sidecarPath`、`sidecarRelPath`；`preview_ncm`：`status` + `title/artists/album/format/coverPath` 或 `required` 或 `reason`。
- 约定：bridge 不抛业务异常，统一 `status=failed|skipped`；传输/初始化异常（Chaquopy、Python 启动失败等）由 Kotlin 捕获并转为 `FAILED`（转换）或文件名回退预览（预览）。`preview_ncm` 的 `need_more` 可连续多次返回且 `required` 逐步增长，Kotlin 侧循环读取到 `required` 再重试，直到 `ok`/`error` 或判定损坏。
- `sidecar` 冲突（与已存在 `.lrc` 撞名）由 Python bridge 负责避开（`rename` 同时避开已有 `.lrc`；`skip` 整体跳过；`overwrite` 覆盖）；Kotlin `OutputCommitter` 的 sidecar 冲突检查是竞态兜底，正常不会触发。
- 共享 `core/` 的改动只需在仓库根完成并跑桌面 pytest；Android 构建时由 `syncCorePython` 同步，禁止把 `core/` 复制进 `android/` 源码树。`android/backend/src/main/python/` 仅放 bridge。
- Android Python 依赖保持三个：`pycryptodome==3.21.0`、`mutagen==1.47.0`、`pypinyin==0.55.0`；新增依赖需同步更新计划文档、`libs.versions.toml`/`build.gradle.kts` 与桌面 requirements 约定。

---

## 8. 验证记录

验证时间：2026-12-27（Asia/Shanghai）。

### 8.1 环境

- macOS arm64（Apple M4，24 GB，`kern.hv_support=1`），GraalVM JDK 17.0.12（`JAVA_HOME` 显式指定）。
- Android SDK 位于 `~/Library/Android/sdk`：`platforms;android-36`（rev 2）、`build-tools;36.0.0`、`platform-tools` 37.0.4、`emulator` 37.4.5、系统镜像 `system-images;android-36;aosp_atd;arm64-v8a`（rev 1）。`android/local.properties` 写入 `sdk.dir`，不入库。
- 构建机 Python：`python3.13`（3.13.9，Anaconda）在 `PATH` 上，Chaquopy 自动找到它作为 `buildPython`；未在仓库写死解释器路径。
- Gradle wrapper 8.13、AGP 8.13.0、Kotlin 2.2.21、Chaquopy 17.2.0、coroutines 1.10.2。
- **本机网络**：直连 `dl.google.com` 会 TLS 失败（`unexpected eof while reading`）。因此：SDK 包（cmdline-tools、platform 36、build-tools 36.0.0、platform-tools、emulator、ATD 镜像）从腾讯镜像下载后放入 SDK 目录并接受 license；Gradle 的 Google Maven 通过**本机** `~/.gradle/init.d/ncm-google-mirror.gradle`（Aliyun `https://maven.aliyun.com/repository/google`，不属于仓库）指向镜像。仓库内仍是标准 `google()`/`mavenCentral()`，换到网络正常的机器无需该 init script。
- Android 侧实现本身没有修改 `core/`、`tests/`、`requirements.txt`、`docs/`；这些改动与 `docs/plans/2026-12-27-android-backend.md` 属同一分支上的 Python 侧改造与计划提交。开发期间未 commit/push/切分支，最终提交由 lead 统一完成。

### 8.2 实际执行的命令与结果

| 命令 | 结果 |
| --- | --- |
| `./gradlew :backend:testDebugUnitTest :backend:assembleDebug` | **BUILD SUCCESSFUL**（首次完整构建含下载约 3–4 分钟；最终复跑 4s，主要任务 up-to-date）。JVM 测试 **79/79 通过**：`BridgeProtocolTest` 15、`FileNamesTest` 17、`ConversionEngineTest` 28、`OutputCommitterTest` 19（0 失败/0 跳过）。AAR 已生成。 |
| `./gradlew :backend:testDebugUnitTest --rerun-tasks` | **BUILD SUCCESSFUL**（1m 58s，22 个任务全部重新执行），强制重跑 79 个单元测试全部通过（见 `android/backend/build/reports/tests/testDebugUnitTest/index.html`）。 |
| `./gradlew :backend:assembleDebugAndroidTest` | **BUILD SUCCESSFUL**，生成 `backend-debug-androidTest.apk`（约 43 MB，含两种 ABI 的 Python 运行时与夹具）。 |
| `./gradlew :backend:connectedDebugAndroidTest` | **BUILD SUCCESSFUL**：在 `ncm_api36(AVD) - 16`（Android 16 / API 36，arm64-v8a，aosp_atd）上 **25/25 通过**（0 失败/0 跳过）。共跑了两轮：第一轮修复测试期望后 25/25；移除未使用夹具资产并重建 APK 后的最终一轮仍为 **25/25**（BUILD SUCCESSFUL in 1m 7s，测试执行 12.35s）。4 个测试类：`BackendPreviewInstrumentedTest` 8、`BridgeInstrumentedTest` 4、`BackendImportInstrumentedTest` 4、`BackendSafConversionInstrumentedTest` 9。 |
| `./gradlew :backend:assembleRelease` | **BUILD SUCCESSFUL**（首次 53s；最终与 androidTest 一起增量构建 31s），生成 `backend-release.aar`（22 MB；当前同样包含 arm64-v8a + x86_64，release 运行未实测）。 |

模拟器启动方式：`avdmanager create avd -n ncm_api36 -k "system-images;android-36;aosp_atd;arm64-v8a" --device "pixel_6"`，然后 `emulator -avd ncm_api36 -no-window -no-audio -no-boot-anim -gpu swiftshader_indirect -no-snapshot -memory 2048 -cores 4`；约 2 分钟 `sys.boot_completed=1`，`adb devices` 显示 `emulator-5554 device`。

产物：

- `android/backend/build/outputs/aar/backend-debug.aar`（22 MB）
- `android/backend/build/outputs/aar/backend-release.aar`（22 MB）
- `android/backend/build/outputs/apk/androidTest/debug/backend-debug-androidTest.apk`（约 43 MB）
- 报告：`android/backend/build/reports/tests/testDebugUnitTest/index.html`、`android/backend/build/reports/androidTests/connected/debug/index.html`、`android/backend/build/outputs/androidTest-results/connected/debug/TEST-ncm_api36(AVD) - 16-_backend-.xml`

### 8.3 已验证（有实际运行证据）

- **Chaquopy 运行时**：Python 3.13 在 Android 上启动（`Python.start(AndroidPlatform)` 从 IO 线程调用成功）；`pycryptodome==3.21.0`、`mutagen==1.47.0`、`pypinyin==0.55.0` 打包并可导入；无 numpy/Pillow。
- **bridge 全链路**：`preview_ncm` 的 `need_more` 连续多轮（从 8 字节前缀开始逐步 `required` 扩张直到 `ok`）；`convert` 合成 NCM→FLAC/MP3，标签/封面/内嵌或外挂歌词，`rename`/`skip`/`overwrite`，损坏 NCM→`failed`、非 NCM→`skipped`；单测中另验证请求字段恰为 8 个、`existingNames` 排序与更新。
- **预览**：NCM 仅 header 前缀（循环、截断/伪 NCM/不可读 URI 回退“文件名+格式”，不抛异常；封面 JPEG 长边 ≤512）；MP3/FLAC `MediaMetadataRetriever` 读转换产物的标题/专辑/封面成功；空白音频回退文件名；预览临时目录清理。
- **导入**：`importTree` 递归/排序/`.lrc` 同目录同主名配对（大小写不敏感）/过滤/尺寸/无效 URI 返回空/单文档 URI 当文件夹；`importFiles` 去重、同目录配对（不误配其它目录同名 `.lrc`）、`file://`、不可读 URI 忽略；不写缓存。
- **SAF 输出**：测试 `DocumentsProvider` 上的 `DocumentsContract.createDocument/openOutputStream("wt")/deleteDocument`；保留 `relativeDir`；模板 `专辑/{标题}` 自动建子目录；音频 + sidecar `.lrc` 落盘且内容正确；源文件与无关文件不被修改；提交产物可通过其 SAF URI 再次预览（标签+封面）；`existingNames` 逐轨更新；三种冲突策略；provider 拒绝 `"wt"` 时显式 `FAILED` 且原文件保持 `old audio`、不产生改名文件；sidecar 创建失败 → `PARTIAL` 且保留音频；`keepDirectoryStructure=false` 写树根；取消当前文件不提交且缓存清理（`convert-*` / `preview-*` 无残留）。
- **JVM 逻辑**：路径/文件名安全校验；冲突提交语义（覆盖不静默改名、目标消失回退创建、provider 自动改名/删除、sidecar 一致性与失败降级）；缓存空间检查（暂存前/后）；缓存目录不可用/输出树打开失败 → 全轨 `FAILED`；`Mutex` 串行（并发收集、第二个转换重枚举后改名）；取消（文件间、转换中、提交中、等待互斥锁）；`SummaryAccumulator`。

### 8.4 未验证 / 已知限制

- **真实设备与系统 `ExternalStorageProvider`**：未在真机、真实公共目录（如 `/storage/emulated/0/Download/netease/cloudmusic/Music/`）、真实 `ACTION_OPEN_DOCUMENT_TREE` 用户授权流程上回归；instrumented 测试使用的是测试 APK 内的 `TestDocumentsProvider`（`AndroidManifest.xml` 中仅测试使用，需 `exported=true` + `MANAGE_DOCUMENTS` 才能被 `DocumentsProvider.attachInfo` 接受；同 UID 调用无需授权）。`"wt"` 被拒、创建失败、自动改名均为测试 provider 模拟，不代表所有厂商 provider 行为。
- **真实设备与系统 `ExternalStorageProvider`**：后端 instrumented 测试仍使用 `TestDocumentsProvider`；app 阶段在 API 36 `google_apis` 模拟器上通过真实 `ExternalStorageProvider` 走通了 SAF 目录选择、输出、覆盖、外嵌 LRC、WAV、删源与独立歌词写入。真机/厂商 ROM 仍未回归；`"wt"` 等 provider 行为可能因厂商而异。
- **宿主 app 以 AAR 形式接入**：`android/app` 通过 `implementation(project(":backend"))` 成功打包并运行（APK 内含 Chaquopy/Python）；未单独验证外部工程只拿 `backend-release.aar` 的消费方式、release 运行、签名/混淆（`isMinifyEnabled=false`）。
- **在线歌词**：`INTERNET` 权限下的真实网易云歌曲/歌单查询已在模拟器端到端验证（歌曲 186016、歌单 3778678）；`musicId` 缺失/网络失败路径仍有核心 Python 单测覆盖。
- **真实 NCM 与大数据**：只用合成夹具（静音 FLAC/MP3 + JPEG 封面，无版权音频）；未用真实网易云 NCM 验证，也未在设备上测超大文件/多 GB 文件/缓存写满场景（空间不足与缓存失败为 JVM fake 覆盖）。
- **系统 `MediaMetadataRetriever` 细节**：FLAC 多艺术家只返回一个值（实测 `方文山`），MP3 为 `周杰伦/方文山` 拼接；预览 `artists` 不保证与 NCM header 一致。不同 ROM 的标签/封面提取可能不同。
- **性能/大目录**：未测数万文件的输出树枚举耗时；每次 `convert` 都会整树枚举一次。
- **release ABI 裁剪**：目前 release 与 debug 一样含两种 ABI（`buildTypes.release.ndk.abiFilters` 对 Chaquopy 的打包未生效，已回退该配置）；计划允许“release 可后续只 arm64”，留作后续事项。
- **首版后端未做、后续已在 app 阶段补齐**：WAV 转码（MediaCodec）、独立歌词下载（SAF 选目录写 Music/LRC）、拼音排序、删除原文件、Compose 前端。仍未做：前台服务/通知、Google Play 发布。
- **测试用例本身**：instrumented 断言曾按实际系统行为修正两处：(1) `core.lyrics.parse_lrc` 会去掉空行与行尾空白，sidecar `.lrc` 末尾无换行；(2) 上述 FLAC 多艺术家行为。

---

## 9. Android 应用（`android/app`）

### 9.1 构建

前置条件与后端相同（JDK 17、Android SDK 36、`python3.13`；见第 2 节）。

```bash
cd android
export JAVA_HOME=/path/to/jdk-17
./gradlew :app:assembleDebug
# 产物：android/app/build/outputs/apk/debug/app-debug.apk
# 本地测试包：cp android/app/build/outputs/apk/debug/app-debug.apk ../dist/NCM-Converter-android-debug.apk
```

`app` 只应用 `com.android.application` + Kotlin/Compose 插件，依赖 `project(":backend")`；Chaquopy 仍只在 `:backend` 应用，APK 实际包含 Python 3.13、`core/`、`ncm_bridge`、pycryptodome、mutagen、pypinyin。`versionName` / `versionCode` 从仓库根 `version.py` 派生（1.4.0 → 10400）。

### 9.2 功能与 Android 适配

- 按原型 `dist/NCM-Android-Preview.html` 实现：导入 NCM/MP3/FLAC（文件多选或 SAF 文件夹，同名 `.lrc` 配对/随选）、预览与封面、按标题排序、队列/管理/全选/移除/清空、行菜单与歌曲信息、开始/停止/重试失败/重试此曲、结果页、历史、设置、主题、独立歌词下载。
- 设置：SAF 输出目录（最近列表 + 系统选择器，持久授权）、输出目录文件列表（过滤 `.thumbnails` 等隐藏项）、可编辑命名模板与 4 预设、冲突默认**覆盖**、保留目录结构、歌词内嵌/外嵌、WAV、删除原文件（首次确认，成功后 reason 追加“已删除原文件及同名 LRC/原文件”）、恢复默认（保留输出目录）、保存；运行中保存设置下一批生效；设置/主题/历史/最近目录/歌词目录持久化（SharedPreferences）。
- 独立歌词：用户选择父目录（建议 Music）后后端写入 `<所选>/LRC/`；无 MediaStore 平台限制、无需存储权限；未选择时点下载自动弹 SAF 选择器，选完继续；真实歌曲/歌单下载、逐首进度、取消、已有跳过。
- 仅声明 `INTERNET`；不申请存储/通知等权限。系统选择器从 Download/Music 初始位置打开。
- 删除原文件：树导入时使用持久读写授权；文件多选合约同时申请读写。provider 拒绝删除时结果降为 `PARTIAL` 并保留输出、写明原因。

### 9.3 验证记录（2026-12-28，API 36 `ncm_gui36` / google_apis arm64）

- `:app:assembleDebug` 成功；APK 约 50 MB（debug，arm64-v8a + x86_64），安装/冷启动正常。
- 真实 ExternalStorageProvider + 真实 Chaquopy + 真实网络 E2E：文件夹导入 9 首 → 拼音/符号排序 → 9 首转换全部 OK（NCM 内部格式 FLAC/MP3、直通 FLAC/MP3）→ 标签/封面/内嵌歌词回读验证通过；WAV（`pcm_s16le`, 44.1 kHz, mono, 1.2 s）与精确 `.lrc` sidecar（无 `.lrc.txt`）；外嵌 LRC；删除源音频+同名 LRC 且结果 OK；失败/重试（坏 FLAC → FAILED → 修复后重试此曲成功）；取消（当前行回待转、历史“已停止 · n 首”）；9 首结果/历史/输出文件列表；设置/历史/主题/目录冷启动持久化；独立歌词真实歌曲 186016 保存 2462 B 并二次跳过、公开歌单 3778678 下载 7 首后取消、无效输入文案。
- 后端：JVM 143 项、instrumented 60 项（TestDocumentsProvider）、Python 243 项全部通过；`ruff` 通过。
- 截图：`/tmp/app-shots/` 与本地 `dist/android-ui-screenshots/`（不入库）。

### 9.4 已知限制

- 仅 API 36 `google_apis` 模拟器验证，未在真机/厂商 ROM 回归；文件多选（`ACTION_OPEN_DOCUMENT` 含写权限）未在 UI E2E 单独走完（文件夹导入/删源/配对已实测），真机首次使用请重点确认文件多选与删源权限。
- WAV 固定 16-bit PCM（保留源采样率/声道）；特殊格式（m4a 等）或解码器不支持时明确 FAILED；真实设备只实测 16-bit 解码输出，8/float/24/32-bit 转换由 JVM 单测覆盖。
- 独立歌词需先授权目录（Android 11+ 不允许 MediaStore 写非媒体到公共 Music）；歌单自然完成未等待到底（下载 7 首后取消验证进度/取消/落盘）。
- 队列不持久化（设置/历史持久化）；无前台服务/通知，长批次请保持 App 前台；不包含 Google Play 发布配置。
