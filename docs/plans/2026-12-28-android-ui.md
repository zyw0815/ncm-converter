# Android 前端实现计划（2026-12-28）

关联 issue：[#149](https://github.com/zyw0815/ncm-converter/issues/149)（实现移动端转换队列、设置与历史，提供测试 APK）

## 唯一验收基准

以仓库内原型 `dist/NCM-Android-Preview.html` 为准（与 `http://127.0.0.1:57330/` 内容一致）。
所有原型功能都要有真实实现，不用示例数据、不模拟进度/结果；确实受 Android 平台限制的地方才做等价适配并在 UI 说清。若后端能力不足，按原型补后端。

## 范围

### 要做

- 主队列：导入 NCM / MP3 / FLAC（文件多选 + 文件夹递归；同名 `.lrc` 配对）、按标题排序、歌曲预览（封面/标题/歌手/专辑/格式）、状态、行内菜单、歌曲信息、管理多选、全选/取消全选、移除所选、清空确认、开始/重试失败/重试此曲/停止、完成与警告结果页。
- 顶栏顺序：主题（日/夜）、转换记录、转换设置。
- 设置：输出目录（SAF 选择 + 打开目录看文件列表）、命名模板（可编辑 + 4 个预设）、冲突策略（默认**覆盖**）、保留目录结构、添加歌词（内嵌/外嵌 LRC）、转 WAV、删除原文件（首次确认）、独立下载歌词、恢复默认、保存。
- 转换记录：持久化展示（今天/更早分组）与点击查看输出目录；设置与主题持久化。
- 独立歌词下载：歌曲/公开歌单，数字 ID / 网易云链接 / 分享短链；写到用户授权的 `<Music>/LRC`（系统目录选择器一次授权）；进度与取消；已有跳过；无歌词/失败统计。
- 系统文件选择器（SAF）导入与输出；系统权限/URI 授权处理；仅声明 `INTERNET`。
- 构建可安装 debug APK 到 `dist/`，模拟器实际导入/导出验证。

### 不做 / 适配

- 原型页脚“示例数据 / 重置预览”、`加载示例歌曲`、`模拟转换`、`模拟进度`等演示内容不进入真实 App；空队列按钮改为真实“选择文件”。
- 原型里固定的 3 个示例输出目录改为 SAF 选择的目录 + 最近使用列表；未选择目录时引导选择。
- 在手机上使用真实系统状态栏/手势条，不画原型里的假状态栏、导航条。
- 独立歌词下载目录保留 `Music / LRC` 语义，但 Android 11+ 的 MediaStore 不允许把非媒体 `.lrc` 写入公共 `Music`（只能写 Download/Documents，且文本 MIME 会把 `.lrc` 改名成 `.lrc.txt`）。因此改为：用户用系统目录选择器授权 `Music` 文件夹（一次即可，持久授权），后端写入 `<所选目录>/LRC/`；弹层显示实际 label（选中 Music 时即 `Music / LRC`），未选择时明确引导。无需存储权限，API 26+ 可用。
- 拖拽导入（原型桌面浏览器能力）不作为必需；系统文件/文件夹选择器覆盖导入。

## 架构

```text
android/app (Compose + ViewModel, 无后端逻辑)
   │ 依赖 project(":backend")
   ▼
android/backend (NcmBackend API；Chaquopy 打包 Python core + bridge)
   ▼
core/ + ncm_bridge.py
```

- App 模块**不要**复制 backend Kotlin 源码、不要排除 `PythonBridge.kt`，必须真正依赖 `project(":backend")` 并打包 Chaquopy/Python 运行时。
- 沿用当前分支 `feat/149-android-ui` 与 issue #149；最终不合并、不 push 到 main/develop（由维护者决定）。
- App 的 `applicationId` / namespace：`com.ncmconverter.app`；编译 36 / target 36 / min 26；debug 含 `arm64-v8a` + `x86_64`（方便模拟器）。
- Compose 依赖建议（可按实际可用版本微调）：Kotlin 2.2.21 + Compose 插件 2.2.21、Compose BOM 2025.12.01、activity-compose 1.11.0、lifecycle 2.9.4、core-ktx 1.17.0、coroutines 1.10.2；不引入图标扩展库，图标按原型 SVG 路径做 vector drawable 或 Compose Path。
- 状态与持久化：`AndroidViewModel` 保存队列/任务/临时选择；SharedPreferences 存设置、历史、主题与输出目录 URI；进程重建后可恢复设置和历史，队列不要求持久化。
- 转换进行中用快照设置（保存设置提示“设置将在下一批生效”）。主题切换立即生效并持久化。

## 后端新增契约（以原型为准）

### 1. ConversionOptions

```kotlin
data class ConversionOptions(
    val template: String = DEFAULT_TEMPLATE,
    val conflictPolicy: ConflictPolicy = ConflictPolicy.RENAME,
    val keepDirectoryStructure: Boolean = true,
    val embedLyrics: Boolean = true,
    val lyricsMode: LyricsMode = LyricsMode.EMBED,
    val toWav: Boolean = false,       // 新增
    val deleteSource: Boolean = false // 新增
)
```

- 默认值保持旧测试兼容；App 会显式传：`conflictPolicy=OVERWRITE`、`keepDirectoryStructure=false`、`embedLyrics=true`、`lyricsMode=EMBED`、`toWav=false`、`deleteSource=false`。
- `toWav=true`：
  - 输出扩展名固定 `.wav`；NCM/MP3/FLAC 都转成真实可播放 WAV（不能只改后缀）。
  - 强制外嵌歌词（忽略 `lyricsMode=EMBED`）；不内嵌标签/封面。
  - 命名/冲突/保留目录/模板规则不变，只是目标名以 `.wav` 参与冲突判断（sidecar `.lrc` 一起避开）。
  - 特殊格式（m4a 等）或解码失败：`FAILED`，不得留下坏 WAV；错误原因要可读。
  - 用 Android 平台能力在本地转码（例如 `MediaExtractor` + `MediaCodec` 解 PCM，再写 WAV）；不能依赖 ffmpeg 子进程。
- `deleteSource=true`：
  - 仅在该曲目最终为 `OK`（音频成功写入且非 `PARTIAL`/`SKIPPED`/`FAILED`）后，删除源音频与配对 `.lrc`（`SourceTrack.lyricUri`）。
  - 删除失败：音频/歌词已保留，结果报 `PARTIAL` 并写明“原文件删除失败：…”。
  - `PARTIAL`（歌词/标签问题）、`SKIPPED`、`FAILED` 不删除源文件。

### 2. 标题排序

```kotlin
suspend fun NcmBackend.sortTitleIndices(titles: List<String>): List<Int>
```

- 复用 `core/title_sort.py` 的桌面排序规则（符号/数字/拉丁大小写/Kana/西里尔/CJK 拼音/其他），通过 bridge 调 Python；返回按排序结果排列的原始下标；同标题稳定。
- App 在导入后（拿到预览标题后）对**新加入**的曲目排序再追加到队列；新批次内部排序，不重排已有队列（与原型 `newRows` 一致）。
- Python 异常时 App 可退回 `Collator`/原顺序，但不能崩溃。

### 3. 输出目录列表

```kotlin
suspend fun NcmBackend.listOutputFiles(treeUri: Uri): List<String>
```

- 返回该 SAF 树内所有文件的相对路径（`/` 分隔，排序）；只列文件，不列目录；用于“打开目录”与历史记录的文件列表弹层。
- 授权丢失/读取失败抛可读异常（或返回明确失败）；App 提示/切回。

### 4. 独立歌词下载

在 backend 新增（文件名建议 `LyricsDownload.kt`）：

```kotlin
enum class LyricsTargetKind { SONG, PLAYLIST }
data class LyricsDownloadRequest(
    val kind: LyricsTargetKind,
    val input: String,
    val destinationTreeUri: Uri? = null, // 父目录（建议 Music）；实际写入 <tree>/LRC/
)
data class LyricsDownloadSummary(
    val total: Int, val saved: Int, val skipped: Int, val missing: Int, val failed: Int,
    val cancelled: Boolean = false, val errors: List<String> = emptyList()
)
sealed class LyricsDownloadEvent {
    data class Progress(
        val done: Int, val total: Int, val status: String,
        val saved: Int, val skipped: Int, val missing: Int, val failed: Int
    ) : LyricsDownloadEvent()
    data class Completed(val summary: LyricsDownloadSummary) : LyricsDownloadEvent()
    data class Failed(val reason: String) : LyricsDownloadEvent()
}
fun NcmBackend.downloadLyrics(request: LyricsDownloadRequest): Flow<LyricsDownloadEvent>
```

- 输入解析与文件名规则复用 `core/online_lyrics.py`（数字 ID、`music.163.com` 链接、`163cn.tv` 短链；歌曲/歌单类型匹配；文件名 `标题 - 歌手 [id].lrc`；已有 ID 跳过）。
- 输出到用户通过 SAF 授权的 `<destinationTreeUri>/LRC/`（DocumentsContract，真实 `.lrc` 文件名）；不申请存储权限；`destinationTreeUri == null` 时返回 `Failed("请先选择歌词下载目录，建议选择 Music 文件夹。")`，不发起网络请求。
- 事件：先校验输入（无效→`Failed("请输入与所选类型对应的 ID 或网易云分享网址。")`），查询歌单（UI 初始“正在查询歌曲…”），随后逐首 `Progress`，最后 `Completed`；取消在歌曲之间生效，取消时不留下半截文件。
- 原型统计：保存/已有/无歌词/失败；`status` 文案供可选展示（如“186016：已保存”），UI 主文案用原型格式。
- 测试不依赖真实外网；真实联网验证作为模拟器手工步骤（如网络不可用则记录）。

## 原型交互映射（前端实现清单）

### 主页面

- 顶栏：标题 `NCM 转换器`；右侧依次 moon/sun、clock、gear，带无障碍标签。
- Hero 卡片：用提取的背景图 `android/app/src/main/res/drawable-nodpi/banner_bg.png`（已从原型提取好）；标题/说明/两个按钮；运行中切换为“正在转换 N%”“done / total 首 · 转换中”+ 进度条；停止中显示“正在停止…”。
- 队列标题：“转换队列 n 首”；管理态为“已选 n 首”+ 全选/取消全选 + 完成；运行时右侧 done/total；失败且仍有 pending 时可显示“重试失败 (n)”。
- 行：序号（待转/完成等所有状态都显示序号；管理态为圆形勾选）、50dp 封面（无封面用主题渐变+音符占位）、标题 + `词` 标记（本地有配对 LRC 且歌词开启）、`歌手 · 专辑`（缺省用文件名）、格式徽标（NCM 蓝 / MP3 橙 / FLAC 绿，各含深色主题配色）、状态文字（待转/转换中/完成/部分完成/跳过/失败；转换中带旋转 spinner）、右侧“更多”菜单（管理/运行时隐藏）。
- 行点击：非管理态打开“歌曲信息”sheet（封面、标题、歌手、专辑、文件格式、大小、文件名、状态、输出预览或输出文件；底部“从队列移除”，失败时追加“重试此曲”；转换中不显示操作）。
- 行菜单：`歌曲信息`、失败时的`重试此曲`、`从队列移除`。
- 管理态底栏：`清空队列`（destructive，弹确认 sheet）与`移除所选 (n)`（primary，未选禁用）。
- 普通底栏：
  - 运行中：`停止转换`（secondary；点击后“正在停止…”禁用）。
  - 有 pending 或队列为空：`开始转换 (pending)`（primary；无 pending 禁用）。
  - 无 pending 且有 failed：`重试失败 (n)`（primary）。
  - 其余：`打开输出目录`（primary）。
- 空队列：音符图标 + “还没有添加音乐” + “选择文件，或一次导入整个文件夹” + “选择文件”按钮（真实 picker）。
- 添加文件/文件夹按钮：系统选择器；返回后过滤/预览/排序/去重；添加成功 toast `已添加 n 首歌曲` / `这些歌曲已在队列中`；导入失败/不支持 toast 提示。预览读取中显示繁忙状态，避免半成品队列。
- 转换：用当前设置快照；无输出目录时先引导选择；删除原文件开启且未确认时先弹确认 sheet；成功后更新行状态、进度、历史；完成后弹结果 sheet（无错误“转换完成”，有 partial/failed“转换结束”，列出问题曲目、输出目录、歌词方式、查看输出文件、查看队列/重试失败）。取消后行回到待转，历史记“已停止”，toast `已停止 n 首`。
- 完成后底栏状态需符合原型；重试只处理失败项并保留原队列顺序/其他行结果。
- 输出目录未选择时：底部 / 设置 / 查看输出处统一引导选择目录；不得崩溃或写出 App 私有目录冒充。

### 设置页

- 头部：返回、标题“转换设置”、右侧“恢复默认设置”；底部固定“保存设置”。
- 输出目录：图标 + 当前 label（未选择显示“未选择，点击选择”）+ 下拉；“打开目录”链接。点击目录打开选择 sheet：列出最近输出文件夹（已授权）+“选择其他文件夹…”（系统 SAF），选中后“使用此文件夹”；新选目录持久授权并记住 label（如 `Music / NCM Converter`）。
- 文件名：输入框（最大 100，空保存时恢复默认模板）+ 示例（按队列第一首/占位数据、当前模板、当前 wav/保留目录设置）；“选择模板”sheet 展示 4 个预设及各自示例和选中勾。
- 冲突：segmented 覆盖/重命名/跳过；标题右侧说明“用新文件替换旧文件/自动添加 (1)、(2) 等序号/保留旧文件，不重复转换”；默认**覆盖**。
- 保留目录结构、添加歌词（开启时显示 内嵌歌词/外嵌 LRC；WAV 开启时强制外嵌并禁用切换）、转 WAV、删除原文件。每项副标题与原型一致；关闭删除原文件并保存后重置“已确认删除”状态。
- 下载歌词入口（图标 + 标题 + 副标题 + 箭头）→ 下载歌词 sheet。
- 恢复默认：重置为默认值（保留当前输出目录授权，避免每次重选；如原型必须一致可同时清空选择，但要提示），toast `已恢复默认选项，保存后生效`。
- 保存：模板空则回退默认；关闭删除原文件则重置确认；写持久化；回首页；toast `设置将在下一批生效`（转换中）或 `设置已保存`。

### 历史页

- 头部返回 + “转换记录”；空态（时钟圆图标、暂无转换记录、转换结束后记录会显示在这里、返回队列）。
- 非空：按日期分组（今天/昨天/日期），记录行：48dp 封面（首曲封面或无封面占位）、`已完成 · n 首` 或 `已停止 · n 首`、摘要（`完成 x · 部分完成 y · ...`）或目录 label、右侧 HH:mm 与箭头。
- 点击记录：打开输出目录列表 sheet（label + 文件数 + 文件行；空态“此文件夹为空”）；授权失效提示。
- 转换结束（含取消）时写入历史，最新在前；持久化，App 重启仍在。

### 下载歌词 sheet

- 标题“下载歌词”；segmented 歌曲/公开歌单；label“歌曲/歌单 ID 或网易云分享网址”；输入框占位“输入 ID 或粘贴链接”（最大 512，Enter 触发）；`独立下载目录 <label> / LRC`，目录行可点击选择父目录（建议 Music，SAF 持久授权；未选择时提示“未选择，点击选择 Music 文件夹”，选完显示如 `Music / LRC`）；提示“已有文件会跳过。此目录独立于音频输出目录。”；进度条（运行中）；状态文案；按钮 `下载 LRC`（primary），运行中隐藏并显示 `取消下载`（secondary）。取消后文案 `已取消：保存 x，已有 y，无歌词 z`；完成 `已完成：保存 x，已有 y，无歌词 z，失败 n`；无效输入/错误显示在状态文案。转换运行中禁止下载（提示/禁用）。

### 其他 sheet

- 歌曲信息、行菜单、清空确认、删除原文件确认、模板选择、输出目录选择、输出目录文件列表、结果页、下载歌词：统一底部圆角 sheet（顶部拖动条、标题、关闭 X、滚动内容、底部主按钮/双按钮），深色主题同步。
- toast：底部浮层深色 pill，2.1 秒自动消失。

## 视觉规范（来自原型 CSS）

- 浅色：bg `#FFFFFF`、fg `#181E30`、muted `#727D90`、line `#E9EDF3`、low `#F3F6FB`、primary `#235DEF`、bright `#2865FC`、pale `#ECF2FF`、danger `#D63743`、ok `#009A73`。
- 深色：bg `#171C28`、fg `#F3F6FF`、muted `#A0ADC6`、line `#2B3243`、low `#222A3A`、primary `#8FB2FF`、bright `#3068FA`、pale `#233553`、danger `#FF828E`、ok `#5AD8B4`；page `#111522`。
- 关键尺寸（dp）：左右主边距约 18–21；header 64；hero 154 高、圆角 23、边距 17；队列行 72（小屏 65/59）、封面 50（大屏 51）、圆角 10；底部按钮高 53、圆角 17；顶栏图标触控 46×48；设置分组上下约 16–24；sheet 顶部圆角 28、左右 20、最大高度 92%；开关 43×26；segmented 高 40/容器 48；segmented 容器圆角 14。
- 字体：系统无衬线；标题 21sp/750、hero 25sp/700、section 18sp/680、行标题 16sp/610、副标题 12.5sp/430、按钮 16sp/630、sheet 标题 20sp、正文 14–15sp。
- 图标：按原型 SVG 线性图标（stroke≈1.85，more 3.1）转换成 vector/Path；深色同步。
- 封面：真实封面用 backend 预览返回的 JPEG bytes 解码；无封面用蓝/紫渐变 + 音符图标占位。历史封面可存小图/字节。
- 系统栏：edge-to-edge，状态栏/导航栏透明；浅色深色图标随主题；内容用 WindowInsets 避开；底部按钮/列表不被手势条遮挡。

## 测试与交付

1. Python：`QT_QPA_PLATFORM=offscreen /tmp/ncm-venv39/bin/python -m pytest -q` 与 ruff 保持通过；bridge 新测试。
2. Backend：`:backend:testDebugUnitTest`、`:backend:connectedDebugAndroidTest` 与新功能测试通过。
3. App：`:app:assembleDebug`；在 `ncm_api36`（API 36 arm64）上安装，使用 `adb push` 的合成 NCM/MP3/FLAC + 同名 LRC 实际走：
   - 选择文件 / 选择文件夹导入 → 预览/排序/队列；
   - SAF 输出目录选择 → 转换 NCM + MP3 + FLAC → 输出文件可读、标签/封面/歌词正确；
   - 重命名/跳过/覆盖；WAV 输出（文件头 + 可播放）；删除原文件（树导入）；独立歌词下载（网络可用时）；历史/设置/主题重启保留；空队列/错误/取消路径。
4. 截图对照原型（首页浅色/深色、管理、设置、历史、sheet、运行/结果），修正明显视觉偏差。
5. `assembleDebug` 后复制 APK 到 `dist/NCM-Converter-android-debug.apk`；APK 不入 git（dist 已忽略）。

## 环境

- 本机 Android SDK 在 `~/Library/Android/sdk`；emulator/AVD `ncm_api36` 已存在；JDK 17 需显式 `JAVA_HOME`。
- Google Maven 走仓库外 init script 镜像；仓库内保持标准仓库。
- 不提交真实 NCM/音频/签名密钥；测试夹具用合成静音文件与 `.b64.txt`。
