package com.ncmconverter.backend

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ConversionEngineTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var cacheRoot: File

    @Before
    fun setUp() {
        cacheRoot = File(temp.root, "cache")
    }

    private val defaultOptions = ConversionOptions(embedLyrics = false)

    private fun engine(
        bridge: NcmBridge,
        stager: TrackStager,
        tree: TreeSink? = null,
        openTree: ((() -> Boolean) -> TreeSink)? = null,
        availableBytes: (File) -> Long = { 1L shl 40 },
        mutex: Mutex = Mutex(),
    ): ConversionEngine = ConversionEngine(
        bridge = bridge,
        cacheRoot = cacheRoot,
        stager = stager,
        openTree = openTree ?: { tree ?: error("test did not provide an output tree") },
        availableBytes = availableBytes,
        mutex = mutex,
    )

    private fun request(
        tracks: List<TrackInput>,
        options: ConversionOptions = defaultOptions,
    ): EngineRequest = EngineRequest(tracks, options)

    private fun List<EngineEvent>.labels(): List<String> = map { it::class.simpleName ?: "" }

    private fun List<EngineEvent>.outcomes(): List<TrackOutcome> =
        filterIsInstance<EngineEvent.TrackFinished>().map { it.outcome }

    private fun List<EngineEvent>.completed(): ConversionSummary =
        filterIsInstance<EngineEvent.Completed>().single().summary

    private fun List<EngineEvent>.startedTracks(): List<Pair<Int, Int>> =
        filterIsInstance<EngineEvent.TrackStarted>().map { it.index to it.total }

    private fun assertNoConvertJobLeft() {
        val leftovers = cacheRoot.listFiles().orEmpty().filter { it.name.startsWith("convert-") }
        assertTrue("cache job dirs should be cleaned, found $leftovers", leftovers.isEmpty())
    }

    // ------------------------------------------------------------ happy path

    @Test
    fun fullRun_emitsEventsInOrderAndRenamesSecondTrack() = runBlocking {
        val bridge = FakeBridge()
        var sourceExistedDuringCall = false
        var outDirExistedDuringCall = false
        bridge.onConvert = { req ->
            sourceExistedDuringCall = File(req.getString("sourcePath")).isFile
            outDirExistedDuringCall = File(req.getString("outDir")).isDirectory
            defaultConvertResponse(req)
        }
        val stager = FakeStager()
        val tree = FakeTreeSink()
        val tracks = listOf(
            input("t0", "song.ncm", "Album/Disc"),
            input("t1", "song.ncm", "Album/Disc"),
        )
        val events = engine(bridge, stager, tree).convert(request(tracks)).toList()

        assertEquals(
            listOf("Started", "TrackStarted", "TrackFinished", "TrackStarted", "TrackFinished", "Completed"),
            events.labels(),
        )
        val started = events.filterIsInstance<EngineEvent.Started>().single()
        assertEquals(2, started.total)
        assertEquals(listOf(0 to 2, 1 to 2), events.startedTracks())
        assertTrue(sourceExistedDuringCall)
        assertTrue(outDirExistedDuringCall)

        val outcomes = events.outcomes()
        assertEquals(2, outcomes.size)
        with(outcomes[0]) {
            assertEquals(TrackStatus.OK, status)
            assertEquals("converted", reason)
            assertEquals("Song", title)
            assertEquals("Artist", artist)
            assertEquals("Album", album)
            assertEquals("flac", format)
            assertFalse(special)
            assertEquals("Album/Disc/song.flac", outputRelativePath)
            assertEquals("song.flac", outputDisplayName)
            assertEquals("content://fake/tree/Album/Disc/song.flac", outputUri)
        }
        with(outcomes[1]) {
            assertEquals(TrackStatus.OK, status)
            assertEquals("Album/Disc/song (1).flac", outputRelativePath)
            assertEquals("song (1).flac", outputDisplayName)
        }
        assertEquals(
            ConversionSummary(total = 2, succeeded = 2, partial = 0, skipped = 0, failed = 0, cancelled = false),
            events.completed(),
        )
        assertEquals(
            listOf("t0" to "song.ncm", "t1" to "song.ncm"),
            stager.stagedAudio,
        )
        assertEquals("audio-bytes:Album/Disc/song.flac", tree.content("Album/Disc/song.flac"))
        assertEquals("audio-bytes:Album/Disc/song (1).flac", tree.content("Album/Disc/song (1).flac"))
        assertNoConvertJobLeft()
    }

    @Test
    fun bridgeRequests_reflectOptionsStagedPathsAndUpdatedExistingNames() = runBlocking {
        val bridge = FakeBridge()
        bridge.onConvert = { req ->
            assertTrue("staged source must exist during bridge call", File(req.getString("sourcePath")).isFile)
            assertTrue("output dir must exist during bridge call", File(req.getString("outDir")).isDirectory)
            defaultConvertResponse(req)
        }
        val tree = FakeTreeSink(listOf("Album/old.flac", "PreExisting/song.flac"))
        val tracks = listOf(input("t0", "song.ncm", "Album/Disc"))
        val options = ConversionOptions(
            template = "{标题}",
            conflictPolicy = ConflictPolicy.RENAME,
            keepDirectoryStructure = true,
            embedLyrics = false,
            lyricsMode = LyricsMode.SIDECAR,
        )
        val events = engine(bridge, FakeStager(), tree)
            .convert(request(tracks, options))
            .toList()

        val req = bridge.requests.single()
        assertEquals(
            setOf(
                "sourcePath", "outDir", "template", "conflict",
                "baseRelDir", "existingNames", "embedLyrics", "lyricsMode", "toWav",
            ),
            req.keys().asSequence().toSet(),
        )
        assertEquals("{标题}", req.getString("template"))
        assertEquals("rename", req.getString("conflict"))
        assertEquals("Album/Disc", req.getString("baseRelDir"))
        assertFalse(req.getBoolean("embedLyrics"))
        assertEquals("sidecar", req.getString("lyricsMode"))
        assertFalse(req.getBoolean("toWav"))
        assertEquals(setOf("Album/old.flac", "PreExisting/song.flac"), jsonStringSet(req.getJSONArray("existingNames")))

        val sourcePath = File(req.getString("sourcePath"))
        val outDir = File(req.getString("outDir"))
        assertTrue(sourcePath.absolutePath.startsWith(cacheRoot.absolutePath + File.separator))
        assertTrue(outDir.absolutePath.startsWith(cacheRoot.absolutePath + File.separator))
        assertTrue(sourcePath.parentFile!!.name == "input")
        assertTrue(outDir.name == "output")
        assertEquals("song.ncm", sourcePath.name)
        assertEquals("Album/Disc/song.flac", events.outcomes().single().outputRelativePath)
        assertNoConvertJobLeft()
    }

    @Test
    fun secondTrackSeesAudiAndSidecarCommittedByFirstTrack() = runBlocking {
        val bridge = FakeBridge()
        bridge.onConvert = { req -> defaultConvertResponse(req, sidecar = true, reason = "已生成歌词文件") }
        val stager = FakeStager(
            lyricContent = mapOf("t0" to "[00:00.00]first", "t1" to "[00:00.00]second"),
        )
        val tree = FakeTreeSink(listOf("Album/old.flac", "PreExisting/song.flac"))
        val tracks = listOf(
            input("t0", "song.ncm", "Album", hasLyric = true),
            input("t1", "song.ncm", "Album", hasLyric = true),
        )
        val options = ConversionOptions(embedLyrics = true, lyricsMode = LyricsMode.SIDECAR)
        val events = engine(bridge, stager, tree).convert(request(tracks, options)).toList()

        assertEquals(2, bridge.requests.size)
        assertEquals(
            setOf("Album/old.flac", "PreExisting/song.flac"),
            jsonStringSet(bridge.requests[0].getJSONArray("existingNames")),
        )
        // After track 0: its audio and sidecar are both added to the existing-name set.
        assertEquals(
            setOf("Album/old.flac", "PreExisting/song.flac", "Album/song.flac", "Album/song.lrc"),
            jsonStringSet(bridge.requests[1].getJSONArray("existingNames")),
        )

        val outcomes = events.outcomes()
        assertEquals("Album/song.flac", outcomes[0].outputRelativePath)
        assertEquals("Album/song (1).flac", outcomes[1].outputRelativePath)
        assertEquals(TrackStatus.OK, outcomes[0].status)
        assertEquals(TrackStatus.OK, outcomes[1].status)
        assertEquals("audio-bytes:Album/song.flac", tree.content("Album/song.flac"))
        assertEquals("audio-bytes:Album/song (1).flac", tree.content("Album/song (1).flac"))
        assertEquals(
            "[00:00.00]lyric-for-song.flac",
            tree.content("Album/song.lrc"),
        )
        assertEquals("[00:00.00]lyric-for-song.flac", tree.content("Album/song (1).lrc"))
        // Staged lyrics sit next to the staged audio with the same stem.
        assertEquals(listOf("t0" to "song.lrc", "t1" to "song.lrc"), stager.stagedLyrics)
        assertTrue("Album/song.lrc" in tree.existingNames)
        assertTrue("Album/song (1).lrc" in tree.existingNames)
        assertNoConvertJobLeft()
    }

    // ------------------------------------------------------------ policy behaviour

    @Test
    fun renamePolicy_usesNextFreeNameWhenTargetExists() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val tree = FakeTreeSink(listOf("Album/song.flac"))
        val events = engine(bridge, FakeStager(), tree)
            .convert(request(listOf(input("t0", "song.ncm", "Album"))))
            .toList()
        val outcome = events.outcomes().single()
        assertEquals(TrackStatus.OK, outcome.status)
        assertEquals("Album/song (1).flac", outcome.outputRelativePath)
        assertEquals("rename", bridge.requests.single().getString("conflict"))
        assertEquals("audio-bytes:Album/song (1).flac", tree.content("Album/song (1).flac"))
        assertFalse(tree.files.containsKey("Album/song.flac"))
        assertEquals(1, tree.createCalls)
        assertEquals(0, tree.overwriteCalls)
    }

    @Test
    fun skipPolicy_existingTarget_skipsWithoutWriting() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val tree = FakeTreeSink(listOf("Album/song.flac"))
        val options = ConversionOptions(conflictPolicy = ConflictPolicy.SKIP, embedLyrics = false)
        val events = engine(bridge, FakeStager(), tree)
            .convert(request(listOf(input("t0", "song.ncm", "Album")), options))
            .toList()
        val outcome = events.outcomes().single()
        assertEquals(TrackStatus.SKIPPED, outcome.status)
        assertTrue(outcome.reason.contains("目标已存在"))
        assertNull(outcome.outputUri)
        assertNull(outcome.outputRelativePath)
        assertNull(outcome.outputDisplayName)
        assertEquals("Song", outcome.title)
        assertEquals(0, tree.createCalls + tree.overwriteCalls)
        assertTrue(tree.files.isEmpty())
        assertEquals(ConversionSummary(1, 0, 0, 1, 0, false), events.completed())
        assertEquals("skip", bridge.requests.single().getString("conflict"))
    }

    @Test
    fun overwritePolicy_existingTarget_isReplacedInPlaceWithNoRename() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val tree = FakeTreeSink(listOf("Album/song.flac", "Album/other.flac"))
        val options = ConversionOptions(conflictPolicy = ConflictPolicy.OVERWRITE, embedLyrics = false)
        val events = engine(bridge, FakeStager(), tree)
            .convert(request(listOf(input("t0", "song.ncm", "Album")), options))
            .toList()
        val outcome = events.outcomes().single()
        assertEquals(TrackStatus.OK, outcome.status)
        assertEquals("Album/song.flac", outcome.outputRelativePath)
        assertEquals(1, tree.overwriteCalls)
        assertEquals(0, tree.createCalls)
        assertEquals("audio-bytes:Album/song.flac", tree.content("Album/song.flac"))
        assertEquals(setOf("Album/song.flac", "Album/other.flac"), tree.existingNames)
        assertFalse(tree.files.containsKey("Album/song (1).flac"))
        assertEquals("overwrite", bridge.requests.single().getString("conflict"))
    }

    @Test
    fun overwritePolicy_providerRefusingWt_failsExplicitly() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val tree = FakeTreeSink(
            initialNames = listOf("Album/song.flac"),
            failOverwriteNames = mutableSetOf("Album/song.flac"),
        )
        val options = ConversionOptions(conflictPolicy = ConflictPolicy.OVERWRITE, embedLyrics = false)
        val events = engine(bridge, FakeStager(), tree)
            .convert(request(listOf(input("t0", "song.ncm", "Album")), options))
            .toList()
        val outcome = events.outcomes().single()
        assertEquals(TrackStatus.FAILED, outcome.status)
        assertTrue(outcome.reason.contains("无法覆盖"))
        assertEquals("Song", outcome.title)
        assertNull(outcome.outputUri)
        assertNull(outcome.outputRelativePath)
        assertNull(outcome.outputDisplayName)
        assertTrue("must not silently rename", tree.created.isEmpty())
        assertEquals(1, tree.overwriteCalls)
        assertEquals(ConversionSummary(1, 0, 0, 0, 1, false), events.completed())
    }

    // ------------------------------------------------------------ staging / options

    @Test
    fun displayNameIsSanitizedForStaging_andLyricsFollowTheStagedStem() = runBlocking {
        val bridge = FakeBridge()
        bridge.onConvert = { req ->
            assertEquals("Song.NCM", File(req.getString("sourcePath")).name)
            defaultConvertResponse(req)
        }
        val stager = FakeStager(lyricContent = mapOf("t1" to "[00:00.00]lyric"))
        val tracks = listOf(
            input("t0", "../../evil.ncm", "Album"),
            input("t1", "Song.NCM", "Album", hasLyric = true),
        )
        val options = ConversionOptions(embedLyrics = true, lyricsMode = LyricsMode.EMBED)
        engine(bridge, stager, FakeTreeSink()).convert(request(tracks, options)).toList()
        assertEquals(
            listOf("t0" to ".._.._evil.ncm", "t1" to "Song.NCM"),
            stager.stagedAudio,
        )
        assertEquals(listOf("t1" to "Song.lrc"), stager.stagedLyrics)
        assertEquals(2, bridge.requests.size)
    }

    @Test
    fun keepDirectoryStructureFalse_sendsEmptyBaseRelDir() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val options = ConversionOptions(keepDirectoryStructure = false, embedLyrics = false)
        val events = engine(bridge, FakeStager(), FakeTreeSink())
            .convert(request(listOf(input("t0", "song.ncm", "Album/Disc")), options))
            .toList()
        assertEquals("", bridge.requests.single().getString("baseRelDir"))
        assertEquals("song.flac", events.outcomes().single().outputRelativePath)
    }

    @Test
    fun relativeDirIsSanitizedBeforeBeingSentAsBaseRelDir() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val events = engine(bridge, FakeStager(), FakeTreeSink())
            .convert(request(listOf(input("t0", "song.ncm", "../../Album/./Disc/"))))
            .toList()
        assertEquals("Album/Disc", bridge.requests.single().getString("baseRelDir"))
        assertEquals("Album/Disc/song.flac", events.outcomes().single().outputRelativePath)
    }

    @Test
    fun lyricStagingFailure_marksOkResultPartialButStillCommitsAudio() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it, reason = "已嵌入歌词") } }
        val stager = FakeStager(lyricErrorFor = setOf("t0"))
        val options = ConversionOptions(embedLyrics = true, lyricsMode = LyricsMode.EMBED)
        val events = engine(bridge, stager, FakeTreeSink())
            .convert(request(listOf(input("t0", "song.ncm", "Album", hasLyric = true)), options))
            .toList()
        val outcome = events.outcomes().single()
        assertEquals(TrackStatus.PARTIAL, outcome.status)
        assertTrue(outcome.reason.contains("已嵌入歌词"))
        assertTrue(outcome.reason.contains("歌词文件暂存失败"))
        assertEquals("Album/song.flac", outcome.outputRelativePath)
        assertNotNull(outcome.outputUri)
        assertEquals(ConversionSummary(1, 0, 1, 0, 0, false), events.completed())
    }

    @Test
    fun withoutEmbedLyrics_noLyricTargetIsStaged() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val stager = FakeStager(lyricErrorFor = setOf("t0"))
        val events = engine(bridge, stager, FakeTreeSink())
            .convert(request(listOf(input("t0", "song.ncm", "Album", hasLyric = true))))
            .toList()
        assertEquals(TrackStatus.OK, events.outcomes().single().status)
        assertTrue(stager.stagedLyrics.isEmpty())
        assertEquals("embed", bridge.requests.single().getString("lyricsMode"))
        assertFalse(bridge.requests.single().getBoolean("embedLyrics"))
    }

    // ------------------------------------------------------------ bridge failures

    @Test
    fun bridgeBusinessFailures_malformedJson_andTransportErrorsBecomeFailedResults() = runBlocking {
        val bridge = FakeBridge()
        bridge.onConvert = { req ->
            val source = req.getString("sourcePath")
            when {
                source.contains("/track-0/") -> failedResponse("文件损坏或格式异常：bad header")
                source.contains("/track-1/") -> "this is not json"
                source.contains("/track-2/") -> throw RuntimeException("chaquopy bridge exploded")
                else -> defaultConvertResponse(req)
            }
        }
        val tracks = (0..3).map { input("t$it", "song.ncm", "Album") }
        val tree = FakeTreeSink()
        val events = engine(bridge, FakeStager(), tree).convert(request(tracks)).toList()
        val outcomes = events.outcomes()
        assertEquals(4, outcomes.size)
        assertEquals(TrackStatus.FAILED, outcomes[0].status)
        assertEquals("文件损坏或格式异常：bad header", outcomes[0].reason)
        assertNull(outcomes[0].outputUri)
        assertEquals(TrackStatus.FAILED, outcomes[1].status)
        assertTrue(outcomes[1].reason.contains("bridge 响应无法解析"))
        assertEquals(TrackStatus.FAILED, outcomes[2].status)
        assertTrue(outcomes[2].reason.contains("Python 转换调用失败"))
        assertTrue(outcomes[2].reason.contains("chaquopy bridge exploded"))
        assertEquals(TrackStatus.OK, outcomes[3].status)
        assertEquals("Album/song.flac", outcomes[3].outputRelativePath)
        assertEquals(setOf("Album/song.flac"), tree.existingNames)
        assertEquals(1, tree.createCalls)
        assertEquals(ConversionSummary(4, 1, 0, 0, 3, false), events.completed())
        assertNoConvertJobLeft()
    }

    @Test
    fun bridgeOkWithMissingOrEscapingOutputFile_becomesFailed() = runBlocking {
        val bridge = FakeBridge()
        bridge.onConvert = { req ->
            val outDir = File(req.getString("outDir"))
            when {
                req.getString("sourcePath").contains("/track-0/") -> {
                    // File never written.
                    JSONObject()
                        .put("status", "ok")
                        .put("reason", "converted")
                        .put("title", "T")
                        .put("fmt", "flac")
                        .put("outputPath", File(outDir, "Album/song.flac").absolutePath)
                        .put("outputRelPath", "Album/song.flac")
                        .toString()
                }
                req.getString("sourcePath").contains("/track-1/") -> {
                    // Path traversal in the bridge response.
                    val escape = File(outDir, "../escape.flac")
                    escape.writeText("evil")
                    JSONObject()
                        .put("status", "ok")
                        .put("title", "T")
                        .put("fmt", "flac")
                        .put("outputPath", escape.absolutePath)
                        .put("outputRelPath", "../escape.flac")
                        .toString()
                }
                else -> {
                    // outputPath points outside the job output dir.
                    val outside = File(temp.root, "outside.flac").apply { writeText("outside") }
                    JSONObject()
                        .put("status", "ok")
                        .put("title", "T")
                        .put("fmt", "flac")
                        .put("outputPath", outside.absolutePath)
                        .put("outputRelPath", "Album/song.flac")
                        .toString()
                }
            }
        }
        val tracks = (0..2).map { input("t$it", "song.ncm", "Album") }
        val tree = FakeTreeSink()
        val events = engine(bridge, FakeStager(), tree).convert(request(tracks)).toList()
        val outcomes = events.outcomes()
        assertTrue(outcomes[0].reason.contains("输出文件缺失或位于输出目录之外"))
        assertTrue(outcomes[1].reason.contains("非法或缺失的输出路径"))
        assertTrue(outcomes[2].reason.contains("输出文件缺失或位于输出目录之外"))
        outcomes.forEach {
            assertEquals(TrackStatus.FAILED, it.status)
            assertNull(it.outputUri)
            assertNull(it.outputRelativePath)
            assertEquals("T", it.title)
        }
        assertEquals(0, tree.createCalls + tree.overwriteCalls)
        assertEquals(ConversionSummary(3, 0, 0, 0, 3, false), events.completed())
        // The escaping temp file is never copied into the output tree.
        assertTrue(tree.files.isEmpty())
        assertNoConvertJobLeft()
    }

    @Test
    fun bridgeOkWithoutOutputRelPath_becomesFailed() = runBlocking {
        val bridge = FakeBridge()
        bridge.onConvert = { req ->
            val outDir = File(req.getString("outDir"))
            val file = File(outDir, "Album/song.flac").apply {
                parentFile?.mkdirs()
                writeText("audio")
            }
            JSONObject()
                .put("status", "ok")
                .put("title", "T")
                .put("fmt", "flac")
                .put("outputPath", file.absolutePath)
                .put("outputRelPath", "")
                .toString()
        }
        val events = engine(bridge, FakeStager(), FakeTreeSink())
            .convert(request(listOf(input("t0", "song.ncm", "Album"))))
            .toList()
        val outcome = events.outcomes().single()
        assertEquals(TrackStatus.FAILED, outcome.status)
        assertTrue(outcome.reason.contains("非法或缺失的输出路径"))
        assertNull(outcome.outputUri)
    }

    @Test
    fun stagingFailure_failsOnlyThatTrackAndDoesNotCallBridgeForIt() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val stager = FakeStager(failFor = setOf("t0"))
        val tracks = listOf(input("t0", "song.ncm", "Album"), input("t1", "song.ncm", "Album"))
        val tree = FakeTreeSink()
        val events = engine(bridge, stager, tree).convert(request(tracks)).toList()
        val outcomes = events.outcomes()
        assertEquals(TrackStatus.FAILED, outcomes[0].status)
        assertTrue(outcomes[0].reason.contains("源文件暂存失败"))
        assertTrue(outcomes[0].reason.contains("permission denied"))
        assertNull(outcomes[0].outputUri)
        assertEquals(TrackStatus.OK, outcomes[1].status)
        assertEquals(1, bridge.convertCalls)
        assertEquals(setOf("Album/song.flac"), tree.existingNames)
        assertEquals(ConversionSummary(2, 1, 0, 0, 1, false), events.completed())
        assertNoConvertJobLeft()
    }

    // ------------------------------------------------------------ sidecar failures

    @Test
    fun sidecarCommitFailure_marksPartialAndNextTrackDoesNotSeeMissingSidecar() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it, sidecar = true) } }
        val tree = FakeTreeSink(failCreateNames = mutableSetOf("Album/song.lrc"))
        val tracks = listOf(
            input("t0", "song.ncm", "Album", hasLyric = true),
            input("t1", "song.ncm", "Album", hasLyric = true),
        )
        val options = ConversionOptions(embedLyrics = true, lyricsMode = LyricsMode.SIDECAR)
        val events = engine(bridge, FakeStager(), tree).convert(request(tracks, options)).toList()
        val outcomes = events.outcomes()
        assertEquals(TrackStatus.PARTIAL, outcomes[0].status)
        assertEquals("Album/song.flac", outcomes[0].outputRelativePath)
        assertTrue(outcomes[0].reason.contains("写入歌词失败"))
        // Track 1 renamed to "song (1)" anyway; its sidecar was created and both are in the set.
        assertEquals(TrackStatus.OK, outcomes[1].status)
        assertEquals("Album/song (1).flac", outcomes[1].outputRelativePath)
        // Request 1 only sees the audio that track 0 actually managed to commit (no sidecar).
        assertEquals(
            setOf("Album/song.flac"),
            jsonStringSet(bridge.requests[1].getJSONArray("existingNames")),
        )
        // Track 1's own audio + sidecar are committed and added to the live set.
        assertEquals(
            setOf("Album/song.flac", "Album/song (1).flac", "Album/song (1).lrc"),
            tree.existingNames,
        )
        assertEquals("audio-bytes:Album/song (1).flac", tree.content("Album/song (1).flac"))
        assertEquals(ConversionSummary(2, 1, 1, 0, 0, false), events.completed())
    }

    @Test
    fun sidecarInfoFromBridgePointingAtMissingLocalFile_isNotedAsPartial() = runBlocking {
        val bridge = FakeBridge()
        bridge.onConvert = { req ->
            val base = JSONObject(defaultConvertResponse(req, reason = "已生成歌词文件"))
            base.put("sidecarRelPath", "Album/song.lrc")
            base.put("sidecarPath", JSONObject.NULL)
            base.toString()
        }
        val options = ConversionOptions(embedLyrics = true, lyricsMode = LyricsMode.SIDECAR)
        val tree = FakeTreeSink()
        val events = engine(bridge, FakeStager(), tree)
            .convert(request(listOf(input("t0", "song.ncm", "Album", hasLyric = true)), options))
            .toList()
        val outcome = events.outcomes().single()
        assertEquals(TrackStatus.PARTIAL, outcome.status)
        assertTrue(outcome.reason.contains("歌词文件未在暂存目录中找到"))
        assertEquals("Album/song.flac", outcome.outputRelativePath)
        assertFalse("Album/song.lrc" in tree.existingNames)
    }

    // ------------------------------------------------------------ space / cache errors

    @Test
    fun insufficientSpaceBeforeStaging_failsWithoutCallingBridgeOrStager() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val stager = FakeStager()
        var staged = 0
        val countingStager = object : TrackStager {
            override fun stage(track: TrackInput, audioTarget: File, lyricTarget: File?): StageResult {
                staged++
                return stager.stage(track, audioTarget, lyricTarget)
            }
        }
        val tree = FakeTreeSink()
        val engine = engine(
            bridge, countingStager, tree,
            availableBytes = { 1024L * 1024L },
        )
        val track = input("t0", "song.ncm", "Album", sizeBytes = 10L * 1024 * 1024)
        val events = engine.convert(request(listOf(track))).toList()
        val outcome = events.outcomes().single()
        assertEquals(TrackStatus.FAILED, outcome.status)
        assertTrue(outcome.reason.contains("缓存空间不足：无法暂存源文件"))
        assertEquals(0, staged)
        assertEquals(0, bridge.convertCalls)
        assertEquals(0, tree.createCalls + tree.overwriteCalls)
        assertEquals(ConversionSummary(1, 0, 0, 0, 1, false), events.completed())
        assertNoConvertJobLeft()
    }

    @Test
    fun insufficientSpaceAfterStaging_failsBeforeCallingBridge() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val tree = FakeTreeSink()
        val engine = engine(
            bridge, FakeStager(), tree,
            availableBytes = { 1024L * 1024L }, // 1 MiB, far below the 16 MiB margin
        )
        // sizeBytes unknown (-1) skips the pre-check; the post-staging check must catch it.
        val track = input("t0", "song.ncm", "Album", sizeBytes = -1L)
        val events = engine.convert(request(listOf(track))).toList()
        val outcome = events.outcomes().single()
        assertEquals(TrackStatus.FAILED, outcome.status)
        assertTrue(outcome.reason.contains("缓存空间不足：无法写出转换结果"))
        assertEquals(0, bridge.convertCalls)
        assertEquals(0, tree.createCalls + tree.overwriteCalls)
        assertNoConvertJobLeft()
    }

    @Test
    fun unusableCacheDirectory_failsAllTracksWithReason() = runBlocking {
        val cacheFile = temp.newFile("cache-is-a-file")
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val tree = FakeTreeSink()
        val engine = ConversionEngine(
            bridge = bridge,
            cacheRoot = cacheFile,
            stager = FakeStager(),
            openTree = { tree },
            availableBytes = { 1L shl 40 },
            mutex = Mutex(),
        )
        val tracks = listOf(input("t0"), input("t1"))
        val events = engine.convert(request(tracks)).toList()
        val outcomes = events.outcomes()
        assertEquals(2, outcomes.size)
        outcomes.forEach {
            assertEquals(TrackStatus.FAILED, it.status)
            assertTrue(it.reason.startsWith("无法准备缓存目录"))
        }
        assertEquals(listOf("Started", "TrackStarted", "TrackFinished", "TrackStarted", "TrackFinished", "Completed"), events.labels())
        assertEquals(ConversionSummary(2, 0, 0, 0, 2, false), events.completed())
        assertEquals(0, bridge.convertCalls)
    }

    @Test
    fun outputTreeOpenFailure_failsAllTracksWithoutCallingBridge() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val stager = FakeStager()
        val engine = engine(
            bridge, stager,
            openTree = { throw SafException("没有输出目录的访问权限，请让用户重新选择输出目录") },
        )
        val tracks = listOf(input("t0"), input("t1"))
        val events = engine.convert(request(tracks)).toList()
        assertEquals(
            listOf("Started", "TrackStarted", "TrackFinished", "TrackStarted", "TrackFinished", "Completed"),
            events.labels(),
        )
        val outcomes = events.outcomes()
        outcomes.forEach {
            assertEquals(TrackStatus.FAILED, it.status)
            assertTrue(it.reason.startsWith("无法访问输出目录"))
            assertTrue(it.reason.contains("没有输出目录的访问权限"))
        }
        assertEquals(0, bridge.convertCalls)
        assertTrue(stager.stagedAudio.isEmpty())
        assertEquals(ConversionSummary(2, 0, 0, 0, 2, false), events.completed())
        assertNoConvertJobLeft()
    }

    @Test
    fun emptyTrackList_emitsStartedAndCompletedOnly() = runBlocking {
        val bridge = FakeBridge()
        val events = engine(bridge, FakeStager(), FakeTreeSink()).convert(request(emptyList())).toList()
        assertEquals(listOf("Started", "Completed"), events.labels())
        assertEquals(0, (events.first() as EngineEvent.Started).total)
        assertEquals(ConversionSummary(0, 0, 0, 0, 0, false), events.completed())
        assertEquals(0, bridge.convertCalls)
    }

    // ------------------------------------------------------------ cancellation

    @Test
    fun cancellationAfterAFinishedTrack_stopsBeforeTheNextTrack() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val tree = FakeTreeSink()
        val tracks = listOf(input("t0", "song.ncm", "Album"), input("t1", "song.ncm", "Album"))
        val events = Collections.synchronizedList(ArrayList<EngineEvent>())
        val job = launch {
            val self = coroutineContext[Job]!!
            engine(bridge, FakeStager(), tree).convert(request(tracks)).collect { event ->
                events.add(event)
                if (event is EngineEvent.TrackFinished && event.index == 0) self.cancel()
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf("Started", "TrackStarted", "TrackFinished"), events.map { it::class.simpleName })
        assertEquals(1, bridge.convertCalls)
        assertEquals(listOf("Album/song.flac"), tree.created)
        assertFalse(tree.existingNames.contains("Album/song (1).flac"))
        assertNoConvertJobLeft()
    }

    @Test
    fun cancellationDuringConversion_finishesCurrentFileButDoesNotCommitIt() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val tree = FakeTreeSink()
        val stager = FakeStager()
        val tracks = listOf(input("t0", "song.ncm", "Album"), input("t1", "song.ncm", "Album"))
        val events = Collections.synchronizedList(ArrayList<EngineEvent>())
        val job = launch {
            val self = coroutineContext[Job]!!
            engine(bridge, stager, tree).convert(request(tracks)).collect { event ->
                events.add(event)
                if (event is EngineEvent.TrackStarted) self.cancel()
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf("Started", "TrackStarted"), events.map { it::class.simpleName })
        // The current file finished converting through the bridge...
        assertEquals(1, bridge.convertCalls)
        assertEquals(listOf("t0" to "song.ncm"), stager.stagedAudio)
        // ...but was not submitted to the output tree, and the cache is clean.
        assertEquals(0, tree.createCalls + tree.overwriteCalls)
        assertTrue(tree.files.isEmpty())
        assertNoConvertJobLeft()
    }

    @Test
    fun cancellationDuringCommit_letsTheCommitFinishThenStops() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val tree = FakeTreeSink()
        val tracks = listOf(input("t0", "song.ncm", "Album"), input("t1", "song.ncm", "Album"))
        val events = Collections.synchronizedList(ArrayList<EngineEvent>())
        val job = launch {
            val self = coroutineContext[Job]!!
            tree.onWrite = { self.cancel() }
            engine(bridge, FakeStager(), tree).convert(request(tracks)).collect { event ->
                events.add(event)
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf("Started", "TrackStarted"), events.map { it::class.simpleName })
        // The in-flight commit is allowed to finish (NonCancellable) so no partial document remains.
        assertEquals(listOf("Album/song.flac"), tree.created)
        assertEquals("audio-bytes:Album/song.flac", tree.content("Album/song.flac"))
        assertEquals(1, bridge.convertCalls)
        assertFalse(tree.existingNames.contains("Album/song (1).flac"))
        assertNoConvertJobLeft()
    }

    @Test
    fun conversionIsSerializedByMutexAcrossConcurrentCollections() = runBlocking {
        val bridge = FakeBridge()
        val firstEntered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val timeline = Collections.synchronizedList(ArrayList<String>())
        bridge.onConvert = { req ->
            val call = synchronized(timeline) {
                val n = timeline.count { it.startsWith("start") } + 1
                timeline.add("start$n")
                n
            }
            if (call == 1) {
                firstEntered.countDown()
                gate.await(10, TimeUnit.SECONDS)
            }
            synchronized(timeline) { timeline.add("end$call") }
            defaultConvertResponse(req)
        }
        val tree = FakeTreeSink()
        val mutex = Mutex()
        val stager = FakeStager()
        val engine = engine(bridge, stager, tree, mutex = mutex)
        val job1Request = request(listOf(input("t0", "song.ncm", "Album")))
        val job2Request = request(listOf(input("t1", "song.ncm", "Album")))

        val firstCompleted = AtomicBoolean(false)
        val secondEvents = Collections.synchronizedList(ArrayList<EngineEvent>())
        val job1 = async(Dispatchers.Default) {
            val events = ArrayList<EngineEvent>()
            engine.convert(job1Request).collect { event ->
                events.add(event)
                if (event is EngineEvent.Completed) firstCompleted.set(true)
            }
            events
        }
        assertTrue("first conversion should reach the bridge", firstEntered.await(10, TimeUnit.SECONDS))
        val job2 = async(Dispatchers.Default) {
            engine.convert(job2Request).collect { event ->
                secondEvents.add(event)
                if (event is EngineEvent.Started) {
                    assertTrue("second conversion must start only after the first completed", firstCompleted.get())
                }
            }
        }
        // While the first conversion is blocked in the bridge, the second must not run at all.
        delay(400)
        assertEquals(1, bridge.convertCalls)
        assertTrue("second conversion emitted events while the mutex was held: $secondEvents", secondEvents.isEmpty())

        gate.countDown()
        val firstEvents = job1.await()
        job2.await()

        assertEquals(
            listOf("Started", "TrackStarted", "TrackFinished", "Completed"),
            firstEvents.map { it::class.simpleName },
        )
        assertEquals(
            listOf("Started", "TrackStarted", "TrackFinished", "Completed"),
            secondEvents.map { it::class.simpleName },
        )
        assertEquals(listOf("start1", "end1", "start2", "end2"), timeline.toList())
        // The second run re-enumerates the tree, so it sees the first run's output and renames.
        val firstOutcome = firstEvents.filterIsInstance<EngineEvent.TrackFinished>().single().outcome
        val secondOutcome = secondEvents.filterIsInstance<EngineEvent.TrackFinished>().single().outcome
        assertEquals("Album/song.flac", firstOutcome.outputRelativePath)
        assertEquals("Album/song (1).flac", secondOutcome.outputRelativePath)
        assertEquals(TrackStatus.OK, secondOutcome.status)
        assertNoConvertJobLeft()
    }

    @Test
    fun cancellationWhileWaitingForMutex_neverStartsAndLeavesFirstRunIntact() = runBlocking {
        val bridge = FakeBridge()
        val firstEntered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        bridge.onConvert = { req ->
            if (req.getString("sourcePath").contains("track-0")) {
                firstEntered.countDown()
                gate.await(10, TimeUnit.SECONDS)
            }
            defaultConvertResponse(req)
        }
        val tree = FakeTreeSink()
        val engine = engine(bridge, FakeStager(), tree, mutex = Mutex())
        val job1 = async(Dispatchers.Default) {
            engine.convert(request(listOf(input("t0", "song.ncm", "Album")))).toList()
        }
        assertTrue(firstEntered.await(10, TimeUnit.SECONDS))
        val secondEvents = Collections.synchronizedList(ArrayList<EngineEvent>())
        val job2 = launch(Dispatchers.Default) {
            engine.convert(request(listOf(input("t1", "song.ncm", "Album")))).collect { secondEvents.add(it) }
        }
        delay(300)
        job2.cancel()
        job2.join()
        assertTrue(job2.isCancelled)
        assertTrue("cancelled waiter must not emit events: $secondEvents", secondEvents.isEmpty())
        gate.countDown()
        val firstEvents = job1.await()
        assertEquals(
            listOf("Started", "TrackStarted", "TrackFinished", "Completed"),
            firstEvents.map { it::class.simpleName },
        )
        assertEquals(1, bridge.convertCalls)
        assertEquals(listOf("Album/song.flac"), tree.created)
        assertNoConvertJobLeft()
    }
}
