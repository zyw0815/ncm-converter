package com.ncmconverter.backend

import kotlinx.coroutines.Job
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

/**
 * JVM engine tests for the two new conversion options: `toWav` (decode → commit `.wav` + `.lrc`)
 * and `deleteSource` (delete source only after a final OK, deletion failure → PARTIAL).
 * Fake bridge/stager/tree/transcoder only; the real MediaCodec transcoder and SAF/ContentResolver
 * deleter are exercised by instrumented tests.
 */
class ConversionEngineExtrasTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var cacheRoot: File

    @Before
    fun setUp() {
        cacheRoot = File(temp.root, "cache")
    }

    private fun engine(
        bridge: NcmBridge,
        stager: TrackStager = FakeStager(),
        tree: TreeSink,
        wavTranscoder: WavTranscoder? = null,
        deleteSource: SourceDeleter = SourceDeleter { null },
    ): ConversionEngine = ConversionEngine(
        bridge = bridge,
        cacheRoot = cacheRoot,
        stager = stager,
        openTree = { tree },
        availableBytes = { 1L shl 40 },
        mutex = Mutex(),
        wavTranscoder = wavTranscoder,
        deleteSource = deleteSource,
    )

    private fun request(tracks: List<TrackInput>, options: ConversionOptions) =
        EngineRequest(tracks, options)

    private fun List<EngineEvent>.outcomes(): List<TrackOutcome> =
        filterIsInstance<EngineEvent.TrackFinished>().map { it.outcome }

    private fun List<EngineEvent>.completed(): ConversionSummary =
        filterIsInstance<EngineEvent.Completed>().single().summary

    private fun assertNoConvertJobLeft() {
        val leftovers = cacheRoot.listFiles().orEmpty().filter { it.name.startsWith("convert-") }
        assertTrue("cache job dirs should be cleaned, found $leftovers", leftovers.isEmpty())
    }

    private val wavOptions = ConversionOptions(
        keepDirectoryStructure = true,
        embedLyrics = true,
        lyricsMode = LyricsMode.EMBED, // WAV forces sidecar; the bridge ignores EMBED
        toWav = true,
    )

    // ------------------------------------------------------------------ WAV happy path

    @Test
    fun wavConversion_sendsToWav_decodesAndCommitsWavAndSidecar() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultWavConvertResponse(it) } }
        val transcoder = FakeWavTranscoder()
        val tree = FakeTreeSink()
        val events = engine(bridge, tree = tree, wavTranscoder = transcoder)
            .convert(request(listOf(input("t0", "song.ncm", "Album", hasLyric = true)), wavOptions))
            .toList()

        val req = bridge.requests.single()
        assertTrue(req.getBoolean("toWav"))
        assertTrue(req.getBoolean("embedLyrics"))
        assertEquals("embed", req.getString("lyricsMode")) // bridge forces sidecar itself

        val outcome = events.outcomes().single()
        assertEquals(TrackStatus.OK, outcome.status)
        assertEquals("wav", outcome.format)
        assertEquals("Album/song.wav", outcome.outputRelativePath)
        assertEquals("song.wav", outcome.outputDisplayName)
        assertEquals("content://fake/tree/Album/song.wav", outcome.outputUri)
        assertEquals("已转换为 WAV；已生成歌词文件", outcome.reason)

        // Only the WAV (from the decoder) and the sidecar are committed; the hidden decode source
        // and the temporary WAV never reach the output tree.
        assertEquals(setOf("Album/song.wav", "Album/song.lrc"), tree.files.keys)
        assertTrue(tree.content("Album/song.wav").startsWith("WAV:.wavsrc-test.flac:"))
        assertEquals("[00:00.00]la", tree.content("Album/song.lrc"))
        assertEquals("audio/wav", tree.createdMimeTypes["Album/song.wav"])
        // Sidecar .lrc must be created as binary so ExternalStorageProvider keeps ".lrc".
        assertEquals("application/octet-stream", tree.createdMimeTypes["Album/song.lrc"])
        assertEquals(1, transcoder.calls.size)
        val (sourceName, targetName) = transcoder.calls.single()
        assertEquals(".wavsrc-test.flac", sourceName)
        assertTrue("temporary WAV name should be hidden: $targetName", targetName.startsWith(".wav-") && targetName.endsWith(".wav"))
        assertEquals(ConversionSummary(1, 1, 0, 0, 0, false), events.completed())
        assertNoConvertJobLeft()
    }

    @Test
    fun wavConversion_withoutLyrics_writesOnlyWav() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultWavConvertResponse(it, sidecarText = null) } }
        val transcoder = FakeWavTranscoder()
        val tree = FakeTreeSink()
        val options = wavOptions.copy(embedLyrics = false)
        val events = engine(bridge, tree = tree, wavTranscoder = transcoder)
            .convert(request(listOf(input("t0", "song.ncm", "Album")), options))
            .toList()
        val outcome = events.outcomes().single()
        assertEquals(TrackStatus.OK, outcome.status)
        assertEquals("wav", outcome.format)
        assertEquals("已转换为 WAV；未找到歌词", outcome.reason)
        assertEquals(setOf("Album/song.wav"), tree.files.keys)
        assertFalse(req(bridge).getBoolean("embedLyrics"))
        assertEquals(1, transcoder.calls.size)
    }

    private fun req(bridge: FakeBridge): JSONObject = bridge.requests.last()

    // ------------------------------------------------------------------ WAV failures

    @Test
    fun wavDecodeFailure_isFailed_andLeavesNoWavOrPartialFile() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultWavConvertResponse(it) } }
        val transcoder = FakeWavTranscoder(
            failFor = setOf(".wavsrc-test.flac"),
            onTranscode = { _, target -> target.writeBytes("partial-wav".toByteArray()) },
        )
        val tree = FakeTreeSink()
        val events = engine(bridge, tree = tree, wavTranscoder = transcoder)
            .convert(request(listOf(input("t0", "song.ncm", "Album")), wavOptions))
            .toList()
        val outcome = events.outcomes().single()
        assertEquals(TrackStatus.FAILED, outcome.status)
        assertEquals("无法解码为 WAV：模拟解码失败（.wavsrc-test.flac）", outcome.reason)
        assertNull(outcome.outputUri)
        assertNull(outcome.outputRelativePath)
        assertNull(outcome.outputDisplayName)
        assertEquals("Song", outcome.title)
        assertTrue("no output must be committed: ${tree.files.keys}", tree.files.isEmpty())
        assertTrue(tree.created.isEmpty())
        assertEquals(1, transcoder.calls.size)
        assertEquals(ConversionSummary(1, 0, 0, 0, 1, false), events.completed())
        assertNoConvertJobLeft()
    }

    @Test
    fun wavBridgeFailure_specialFormat_isFailedWithMetadata_andNeverTranscodes() = runBlocking {
        val bridge = FakeBridge().apply {
            onConvert = {
                failedWavResponse(
                    "不支持转换为 WAV 的音频格式：m4a（仅支持 FLAC 与 MP3）",
                    title = "Song",
                    artist = "Artist",
                    album = "Album",
                )
            }
        }
        val transcoder = FakeWavTranscoder()
        val tree = FakeTreeSink()
        val events = engine(bridge, tree = tree, wavTranscoder = transcoder)
            .convert(request(listOf(input("t0", "song.ncm", "Album")), wavOptions))
            .toList()
        val outcome = events.outcomes().single()
        assertEquals(TrackStatus.FAILED, outcome.status)
        assertEquals("不支持转换为 WAV 的音频格式：m4a（仅支持 FLAC 与 MP3）", outcome.reason)
        assertEquals("Song", outcome.title)
        assertEquals("Artist", outcome.artist)
        assertEquals("Album", outcome.album)
        assertTrue(transcoder.calls.isEmpty())
        assertTrue(tree.files.isEmpty())
        assertEquals(ConversionSummary(1, 0, 0, 0, 1, false), events.completed())
    }

    @Test
    fun wavConversion_missingOrEscapingSourcePath_failsBeforeTranscode() = runBlocking {
        val bridge = FakeBridge()
        bridge.onConvert = { req ->
            val outDir = File(req.getString("outDir"))
            when {
                req.getString("sourcePath").contains("/track-0/") -> {
                    val json = JSONObject(defaultWavConvertResponse(req))
                    json.put("wavSourcePath", JSONObject.NULL)
                    json.toString()
                }
                req.getString("sourcePath").contains("/track-1/") -> {
                    val outside = File(temp.root, "outside.flac").apply { writeBytes("x".toByteArray()) }
                    val json = JSONObject(defaultWavConvertResponse(req))
                    json.put("wavSourcePath", outside.absolutePath)
                    json.toString()
                }
                else -> {
                    val missing = File(outDir, ".does-not-exist.flac")
                    val json = JSONObject(defaultWavConvertResponse(req))
                    json.put("wavSourcePath", missing.absolutePath)
                    json.toString()
                }
            }
        }
        val transcoder = FakeWavTranscoder()
        val tree = FakeTreeSink()
        val tracks = (0..2).map { input("t$it", "song.ncm", "Album") }
        val events = engine(bridge, tree = tree, wavTranscoder = transcoder)
            .convert(request(tracks, wavOptions))
            .toList()
        val outcomes = events.outcomes()
        assertEquals(3, outcomes.size)
        outcomes.forEach {
            assertEquals(TrackStatus.FAILED, it.status)
            assertNull(it.outputUri)
            assertTrue("reason=${it.reason}", it.reason.isNotEmpty())
        }
        assertTrue(outcomes[0].reason.contains("未返回 WAV 解码源文件路径"))
        assertTrue(outcomes[1].reason.contains("位于工作目录之外"))
        assertTrue(outcomes[2].reason.contains("位于工作目录之外"))
        assertTrue(transcoder.calls.isEmpty())
        assertTrue(tree.files.isEmpty())
        assertNoConvertJobLeft()
    }

    @Test
    fun wavConversion_nonWavTargetPath_failsWithoutTranscode() = runBlocking {
        val bridge = FakeBridge()
        bridge.onConvert = { req ->
            val json = JSONObject(defaultWavConvertResponse(req))
            json.put("outputRelPath", "Album/song.flac")
            json.toString()
        }
        val transcoder = FakeWavTranscoder()
        val tree = FakeTreeSink()
        val events = engine(bridge, tree = tree, wavTranscoder = transcoder)
            .convert(request(listOf(input("t0", "song.ncm", "Album")), wavOptions))
            .toList()
        val outcome = events.outcomes().single()
        assertEquals(TrackStatus.FAILED, outcome.status)
        assertTrue(outcome.reason.contains("必须以 .wav 结尾"))
        assertTrue(transcoder.calls.isEmpty())
        assertTrue(tree.files.isEmpty())
    }

    @Test
    fun wavConversion_withoutTranscoder_failsReadably() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultWavConvertResponse(it) } }
        val tree = FakeTreeSink()
        val events = engine(bridge, tree = tree, wavTranscoder = null)
            .convert(request(listOf(input("t0", "song.ncm", "Album")), wavOptions))
            .toList()
        val outcome = events.outcomes().single()
        assertEquals(TrackStatus.FAILED, outcome.status)
        assertTrue(outcome.reason.contains("WAV 转码器未配置"))
        assertTrue(tree.files.isEmpty())
    }

    // ------------------------------------------------------------------ WAV conflicts

    @Test
    fun wavRename_avoidsExistingWavAndSidecarTogether() = runBlocking {
        // Existing "song.wav" and "song.lrc": bridge must pick "song (1).wav" + "song (1).lrc".
        val bridge = FakeBridge().apply { onConvert = { defaultWavConvertResponse(it) } }
        val tree = FakeTreeSink(initialNames = listOf("Album/song.wav", "Album/song.lrc"))
        tree.files["Album/song.wav"] = "old-wav".toByteArray()
        tree.files["Album/song.lrc"] = "old-lrc".toByteArray()
        val events = engine(bridge, tree = tree, wavTranscoder = FakeWavTranscoder())
            .convert(request(listOf(input("t0", "song.ncm", "Album")), wavOptions.copy(conflictPolicy = ConflictPolicy.RENAME)))
            .toList()
        val outcome = events.outcomes().single()
        assertEquals(TrackStatus.OK, outcome.status)
        assertEquals("Album/song (1).wav", outcome.outputRelativePath)
        assertEquals("song (1).wav", outcome.outputDisplayName)
        assertEquals("Album/song (1).lrc", FileNames.sidecarPathFor(outcome.outputRelativePath!!))
        assertEquals("old-wav", tree.content("Album/song.wav"))
        assertEquals("old-lrc", tree.content("Album/song.lrc"))
        assertTrue(tree.content("Album/song (1).wav").startsWith("WAV:"))
        assertEquals("[00:00.00]la", tree.content("Album/song (1).lrc"))
        assertEquals(setOf("Album/song.wav", "Album/song.lrc", "Album/song (1).wav", "Album/song (1).lrc"), tree.existingNames)
    }

    @Test
    fun wavRename_skipsCandidateWhoseSidecarIsTaken() = runBlocking {
        // "song.wav" exists and "song (1).lrc" exists -> candidate (1) is not free for the pair;
        // the bridge picks "song (2).wav" + "song (2).lrc".
        val bridge = FakeBridge().apply {
            onConvert = { req ->
                assertEquals(
                    setOf("Album/song.wav", "Album/song (1).lrc"),
                    jsonStringSet(req.getJSONArray("existingNames")),
                )
                defaultWavConvertResponse(req)
            }
        }
        val tree = FakeTreeSink(initialNames = listOf("Album/song.wav", "Album/song (1).lrc"))
        val events = engine(bridge, tree = tree, wavTranscoder = FakeWavTranscoder())
            .convert(request(listOf(input("t0", "song.ncm", "Album")), wavOptions.copy(conflictPolicy = ConflictPolicy.RENAME)))
            .toList()
        val outcome = events.outcomes().single()
        assertEquals(TrackStatus.OK, outcome.status)
        assertEquals("Album/song (2).wav", outcome.outputRelativePath)
        assertEquals(setOf("Album/song (2).wav", "Album/song (2).lrc"), tree.files.keys)
    }

    @Test
    fun wavSkip_whenSidecarAlreadyExists_skipsWithoutTranscoding() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultWavConvertResponse(it) } }
        val transcoder = FakeWavTranscoder()
        val tree = FakeTreeSink(initialNames = listOf("Album/song.lrc"))
        val events = engine(bridge, tree = tree, wavTranscoder = transcoder)
            .convert(request(listOf(input("t0", "song.ncm", "Album")), wavOptions.copy(conflictPolicy = ConflictPolicy.SKIP)))
            .toList()
        val outcome = events.outcomes().single()
        assertEquals(TrackStatus.SKIPPED, outcome.status)
        assertEquals("目标已存在，按设置跳过", outcome.reason)
        assertNull(outcome.outputUri)
        assertTrue(transcoder.calls.isEmpty())
        assertTrue(tree.files.isEmpty())
        assertEquals(ConversionSummary(1, 0, 0, 1, 0, false), events.completed())
    }

    @Test
    fun wavSkip_whenWavAlreadyExists_skips() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultWavConvertResponse(it, sidecarText = null) } }
        val transcoder = FakeWavTranscoder()
        val tree = FakeTreeSink(initialNames = listOf("Album/song.wav"))
        val events = engine(bridge, tree = tree, wavTranscoder = transcoder)
            .convert(request(listOf(input("t0", "song.ncm", "Album")), wavOptions.copy(conflictPolicy = ConflictPolicy.SKIP, embedLyrics = false)))
            .toList()
        assertEquals(TrackStatus.SKIPPED, events.outcomes().single().status)
        assertTrue(transcoder.calls.isEmpty())
        assertTrue(tree.files.isEmpty())
    }

    @Test
    fun wavOverwrite_replacesWavAndSidecarInPlace() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultWavConvertResponse(it) } }
        val tree = FakeTreeSink(initialNames = listOf("Album/song.wav", "Album/song.lrc"))
        tree.files["Album/song.wav"] = "old-wav".toByteArray()
        tree.files["Album/song.lrc"] = "old-lrc".toByteArray()
        val events = engine(bridge, tree = tree, wavTranscoder = FakeWavTranscoder())
            .convert(request(listOf(input("t0", "song.ncm", "Album")), wavOptions.copy(conflictPolicy = ConflictPolicy.OVERWRITE)))
            .toList()
        val outcome = events.outcomes().single()
        assertEquals(TrackStatus.OK, outcome.status)
        assertEquals("Album/song.wav", outcome.outputRelativePath)
        assertEquals(listOf("Album/song.wav", "Album/song.lrc"), tree.overwritten)
        assertTrue(tree.content("Album/song.wav").startsWith("WAV:"))
        assertEquals("[00:00.00]la", tree.content("Album/song.lrc"))
        assertEquals(0, tree.createCalls)
        // WAV + .lrc both kept the same names; the file provider was not asked to create new docs.
        assertEquals(setOf("Album/song.wav", "Album/song.lrc"), tree.existingNames)
    }

    @Test
    fun wavAndNormalConversions_mixInOneRun() = runBlocking {
        val bridge = FakeBridge().apply {
            onConvert = { req ->
                if (req.getBoolean("toWav")) defaultWavConvertResponse(req) else defaultConvertResponse(req)
            }
        }
        val tree = FakeTreeSink()
        val transcoder = FakeWavTranscoder()
        val events = engine(bridge, tree = tree, wavTranscoder = transcoder)
            .convert(request(listOf(input("t0"), input("t1")), wavOptions))
            .toList()
        val outcomes = events.outcomes()
        assertEquals(listOf("wav", "wav"), outcomes.map { it.format })
        assertTrue(outcomes.all { it.status == TrackStatus.OK })
        assertEquals(2, transcoder.calls.size)
        assertEquals(setOf("Album/song.wav", "Album/song.lrc", "Album/song (1).wav", "Album/song (1).lrc"), tree.files.keys)
    }

    // ------------------------------------------------------------------ deleteSource

    private val overwriteDelete = ConversionOptions(conflictPolicy = ConflictPolicy.OVERWRITE, deleteSource = true)

    @Test
    fun overwrite_replacesOldTargetButNeverAnEarlierResultOrItsSidecar() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it, sidecar = true) } }
        val tree = FakeTreeSink(listOf("Album/song.flac", "Album/song.lrc", "Album/song (1).lrc"))
        val deleted = mutableListOf<String>()
        val events = engine(bridge, tree = tree, deleteSource = SourceDeleter { deleted.add(it.id); null })
            .convert(request(listOf(input("a"), input("b")), overwriteDelete)).toList()
        assertEquals(listOf("Album/song.flac", "Album/song.lrc"), tree.overwritten)
        assertEquals(listOf("Album/song (2).flac", "Album/song (2).lrc"), tree.created)
        assertEquals(listOf("song.flac", "song (2).flac"), events.outcomes().map { it.outputDisplayName })
        assertEquals(listOf("a", "b"), deleted)
        assertEquals(2, events.completed().succeeded)
    }

    @Test
    fun sharedLyric_onlyTheLastSuccessfulOwnerDeletesIt() = runBlocking {
        val tracks = listOf(input("a"), input("b")).map { it.copy(lyricKey = "shared") }
        for (failed in listOf(emptySet(), setOf("a"), setOf("b"))) {
            val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
            val deleted = mutableListOf<TrackInput>()
            val stager = FakeStager(failFor = failed)
            val events = engine(bridge, stager, FakeTreeSink(), deleteSource = SourceDeleter { deleted.add(it); null })
                .convert(request(tracks, overwriteDelete)).toList()
            assertEquals(failed.size, events.completed().failed)
            assertEquals(if (failed.isEmpty()) listOf("b") else emptyList(), deleted.filter { it.hasLyric }.map { it.id })
            assertEquals(tracks.map { it.id } - failed, deleted.map { it.id })
        }
    }

    @Test
    fun retry_protectsExistingQueueResultsAndLyricsOfOtherTracks() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val tree = FakeTreeSink(listOf("Album/song.flac"))
        val deleted = mutableListOf<TrackInput>()
        val run = EngineRequest(
            listOf(input("retry").copy(lyricKey = "shared")), overwriteDelete,
            reservedOutputs = setOf("Album/song.flac"), retainedLyrics = setOf("shared"),
        )
        engine(bridge, tree = tree, deleteSource = SourceDeleter { deleted.add(it); null }).convert(run).toList()
        assertEquals(listOf("Album/song (1).flac"), tree.created)
        assertTrue(tree.overwritten.isEmpty())
        assertFalse(deleted.single().hasLyric)
    }

    @Test
    fun stopDuringCommit_reportsTheCompletedWriteButKeepsSource() = runBlocking {
        var stop = false
        val tree = FakeTreeSink(onWrite = { stop = true })
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val deleted = mutableListOf<String>()
        val run = EngineRequest(listOf(input("a"), input("b")), overwriteDelete, stopRequested = { stop })
        val events = engine(bridge, tree = tree, deleteSource = SourceDeleter { deleted.add(it.id); null })
            .convert(run).toList()
        assertEquals("Album/song.flac", events.outcomes().single().outputRelativePath)
        assertEquals(ConversionSummary(2, 1, 0, 0, 0, true), events.completed())
        assertTrue(deleted.isEmpty())
        assertEquals(1, bridge.convertCalls)
        assertNoConvertJobLeft()
    }

    @Test
    fun cancellingCollectorDuringWrite_neverDeletesTheUnreportedSource() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val tree = FakeTreeSink()
        val deleted = mutableListOf<String>()
        val runner = launch {
            val job = coroutineContext[Job]!!
            tree.onWrite = { job.cancel() }
            engine(bridge, tree = tree, deleteSource = SourceDeleter { deleted.add(it.id); null })
                .convert(request(listOf(input("a")), overwriteDelete)).toList()
        }
        runner.join()
        assertTrue(runner.isCancelled)
        assertEquals(listOf("Album/song.flac"), tree.created)
        assertTrue(deleted.isEmpty())
    }

    @Test
    fun deleteSource_success_deletesAfterCommit_andKeepsOk() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val tree = FakeTreeSink()
        val deleted = ArrayList<String>()
        var outputPresentAtDelete = false
        val deleter = SourceDeleter { track ->
            deleted.add(track.id)
            outputPresentAtDelete = "Album/song.flac" in tree.files
            null
        }
        val events = engine(bridge, tree = tree, deleteSource = deleter)
            .convert(
                request(
                    listOf(input("t0", "song.ncm", "Album", hasLyric = true)),
                    ConversionOptions(embedLyrics = false, deleteSource = true),
                )
            )
            .toList()
        val outcome = events.outcomes().single()
        assertEquals(TrackStatus.OK, outcome.status)
        // OK reason carries an informational note (hasLyric=true in this test).
        assertEquals("converted；已删除原文件及同名 LRC", outcome.reason)
        assertEquals(listOf("t0"), deleted)
        assertTrue("source must be deleted only after the output was committed", outputPresentAtDelete)
        assertEquals("audio-bytes:Album/song.flac", tree.content("Album/song.flac"))
        assertEquals(ConversionSummary(1, 1, 0, 0, 0, false), events.completed())
    }

    @Test
    fun deleteSource_false_neverDeletes() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        var calls = 0
        val events = engine(bridge, tree = FakeTreeSink(), deleteSource = SourceDeleter { calls++; null })
            .convert(request(listOf(input("t0")), ConversionOptions(embedLyrics = false, deleteSource = false)))
            .toList()
        assertEquals(TrackStatus.OK, events.outcomes().single().status)
        assertEquals(0, calls)
    }

    @Test
    fun deleteSource_successWithoutPairedLyric_notesAudioOnlyDeletion() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val events = engine(bridge, tree = FakeTreeSink(), deleteSource = SourceDeleter { null })
            .convert(
                request(
                    listOf(input("t0", "song.ncm", "Album", hasLyric = false)),
                    ConversionOptions(embedLyrics = false, deleteSource = true),
                )
            )
            .toList()
        val outcome = events.outcomes().single()
        assertEquals(TrackStatus.OK, outcome.status)
        assertEquals("converted；已删除原文件", outcome.reason)
    }

    @Test
    fun deleteSource_failure_downgradesToPartial_andKeepsOutput() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val tree = FakeTreeSink()
        val events = engine(
            bridge,
            tree = tree,
            deleteSource = SourceDeleter { "源音频 song.ncm：provider 拒绝删除" },
        ).convert(
            request(
                listOf(input("t0", "song.ncm", "Album"), input("t1", "song.ncm", "Album")),
                ConversionOptions(embedLyrics = false, deleteSource = true),
            )
        ).toList()
        val outcomes = events.outcomes()
        assertEquals(2, outcomes.size)
        val first = outcomes[0]
        assertEquals(TrackStatus.PARTIAL, first.status)
        assertEquals("converted；原文件删除失败：源音频 song.ncm：provider 拒绝删除", first.reason)
        assertEquals("Album/song.flac", first.outputRelativePath)
        assertNotNull(first.outputUri)
        assertEquals("audio-bytes:Album/song.flac", tree.content("Album/song.flac"))
        // The run continues; the next track still finishes OK (with its own deletion result).
        assertEquals(TrackStatus.PARTIAL, outcomes[1].status)
        assertEquals("Album/song (1).flac", outcomes[1].outputRelativePath)
        assertEquals(ConversionSummary(2, 0, 2, 0, 0, false), events.completed())
    }

    @Test
    fun deleteSource_throwingDeleter_becomesPartialWithReadableReason() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val events = engine(
            bridge,
            tree = FakeTreeSink(),
            deleteSource = SourceDeleter { throw SecurityException("no permission") },
        ).convert(request(listOf(input("t0")), ConversionOptions(embedLyrics = false, deleteSource = true))).toList()
        val outcome = events.outcomes().single()
        assertEquals(TrackStatus.PARTIAL, outcome.status)
        assertEquals("converted；原文件删除失败：no permission", outcome.reason)
        assertEquals("Album/song.flac", outcome.outputRelativePath)
    }

    @Test
    fun deleteSource_neverCalledForPartialSkippedOrFailed() = runBlocking {
        val deleted = ArrayList<String>()
        val deleter = SourceDeleter { deleted.add(it.id); null }
        val options = ConversionOptions(embedLyrics = false, deleteSource = true)

        // 1) PARTIAL from the bridge (e.g. tag write failure).
        val partialBridge = FakeBridge().apply {
            onConvert = { defaultConvertResponse(it, status = "partial", reason = "标签写入失败：x") }
        }
        val partialEvents = engine(partialBridge, tree = FakeTreeSink(), deleteSource = deleter)
            .convert(request(listOf(input("p0")), options)).toList()
        assertEquals(TrackStatus.PARTIAL, partialEvents.outcomes().single().status)
        assertTrue(deleted.isEmpty())

        // 2) PARTIAL because the sidecar could not be committed.
        val sidecarBridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it, sidecar = true) } }
        val sidecarTree = FakeTreeSink(failCreateNames = mutableSetOf("Album/song.lrc"))
        val sidecarEvents = engine(sidecarBridge, tree = sidecarTree, deleteSource = deleter)
            .convert(
                request(
                    listOf(input("p1", "song.ncm", "Album", hasLyric = true)),
                    options.copy(embedLyrics = true, lyricsMode = LyricsMode.SIDECAR),
                )
            ).toList()
        assertEquals(TrackStatus.PARTIAL, sidecarEvents.outcomes().single().status)
        assertTrue(deleted.isEmpty())

        // 3) SKIPPED.
        val skipBridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val skipEvents = engine(
            skipBridge,
            tree = FakeTreeSink(initialNames = listOf("Album/song.flac")),
            deleteSource = deleter,
        ).convert(request(listOf(input("s0")), options.copy(conflictPolicy = ConflictPolicy.SKIP))).toList()
        assertEquals(TrackStatus.SKIPPED, skipEvents.outcomes().single().status)
        assertTrue(deleted.isEmpty())

        // 4) FAILED (bridge business failure and decode/commit failure).
        val failBridge = FakeBridge().apply { onConvert = { failedResponse("文件损坏或格式异常：bad") } }
        val failEvents = engine(failBridge, tree = FakeTreeSink(), deleteSource = deleter)
            .convert(request(listOf(input("f0")), options)).toList()
        assertEquals(TrackStatus.FAILED, failEvents.outcomes().single().status)
        assertTrue(deleted.isEmpty())

        // 5) WAV decode failure is FAILED too: no deletion.
        val wavBridge = FakeBridge().apply { onConvert = { defaultWavConvertResponse(it) } }
        val wavEvents = engine(
            wavBridge,
            tree = FakeTreeSink(),
            wavTranscoder = FakeWavTranscoder(failFor = setOf(".wavsrc-test.flac")),
            deleteSource = deleter,
        ).convert(request(listOf(input("w0")), wavOptions.copy(deleteSource = true))).toList()
        assertEquals(TrackStatus.FAILED, wavEvents.outcomes().single().status)
        assertTrue("no source may be deleted for PARTIAL/SKIPPED/FAILED", deleted.isEmpty())
    }

    @Test
    fun deleteSource_isNotCalledWhenCancelledBeforeCommit() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultConvertResponse(it) } }
        val tree = FakeTreeSink()
        var deletes = 0
        val events = Collections.synchronizedList(ArrayList<EngineEvent>())
        val job = launch {
            val self = coroutineContext[Job]!!
            engine(bridge, tree = tree, deleteSource = SourceDeleter { deletes++; null })
                .convert(
                    request(
                        listOf(input("t0"), input("t1")),
                        ConversionOptions(embedLyrics = false, deleteSource = true),
                    )
                )
                .collect { event ->
                    events.add(event)
                    if (event is EngineEvent.TrackStarted) self.cancel()
                }
        }
        job.join()
        assertTrue(job.isCancelled)
        // Track 0 finished converting but was not committed; its source must not be deleted.
        assertEquals(0, tree.createCalls + tree.overwriteCalls)
        assertEquals(0, deletes)
        assertEquals(listOf("Started", "TrackStarted"), events.map { it::class.simpleName })
        assertNoConvertJobLeft()
    }

    @Test
    fun deleteSource_withWav_success_deletesOnlyAfterWavAndSidecarCommitted() = runBlocking {
        val bridge = FakeBridge().apply { onConvert = { defaultWavConvertResponse(it) } }
        val tree = FakeTreeSink()
        var treeFilesAtDelete: Set<String> = emptySet()
        val deleted = ArrayList<String>()
        val events = engine(
            bridge,
            tree = tree,
            wavTranscoder = FakeWavTranscoder(),
            deleteSource = SourceDeleter { track ->
                deleted.add(track.id)
                treeFilesAtDelete = tree.files.keys.toSet()
                null
            },
        ).convert(
            request(
                listOf(input("t0", "song.ncm", "Album", hasLyric = true)),
                wavOptions.copy(deleteSource = true),
            )
        ).toList()
        val outcome = events.outcomes().single()
        assertEquals(TrackStatus.OK, outcome.status)
        assertEquals(listOf("t0"), deleted)
        assertEquals(setOf("Album/song.wav", "Album/song.lrc"), treeFilesAtDelete)
        assertEquals("wav", outcome.format)
        assertTrue("OK reason should note the deletion: ${outcome.reason}", outcome.reason.endsWith("已删除原文件及同名 LRC"))
    }
}
