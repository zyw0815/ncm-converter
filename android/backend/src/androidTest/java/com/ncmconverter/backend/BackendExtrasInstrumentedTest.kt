package com.ncmconverter.backend

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer

/**
 * Instrumented tests on API 36 for the capabilities added for the Android UI:
 *  - real `MediaExtractor` + `MediaCodec` NCM/MP3/FLAC → 16-bit PCM WAV conversion through the
 *    real Python bridge and real SAF provider (naming/conflicts/sidecar/forced sidecar/failures),
 *  - `deleteSource` through real `DocumentsContract` deletion (success / refused / non-OK),
 *  - real Python `sort_title_indices` via [NcmBackend.sortTitleIndices],
 *  - real SAF `listOutputFiles` via [NcmBackend.listOutputFiles].
 *
 * All audio fixtures are synthetic silent files from the androidTest assets.
 */
@RunWith(AndroidJUnit4::class)
class BackendExtrasInstrumentedTest {

    private lateinit var context: Context
    private lateinit var work: File
    private lateinit var backend: NcmBackend

    @Before
    fun setUp() {
        context = Fixtures.context()
        work = Fixtures.newWorkDir(context)
        TestDocumentsProvider.reset(context)
        Fixtures.backendCacheDir(context).deleteRecursively()
        backend = Fixtures.backend()
    }

    @After
    fun tearDown() {
        TestDocumentsProvider.reset(context)
        Fixtures.backendCacheDir(context).deleteRecursively()
    }

    // ------------------------------------------------------------------ helpers

    private fun labels(events: List<ConversionEvent>): List<String> =
        events.map { it::class.simpleName ?: "" }

    private fun outcomes(events: List<ConversionEvent>): List<TrackResult> =
        events.filterIsInstance<ConversionEvent.TrackFinished>().map { it.result }

    private fun summary(events: List<ConversionEvent>): ConversionSummary =
        events.filterIsInstance<ConversionEvent.Completed>().single().summary

    private fun file(relativePath: String): File = TestDocumentsProvider.fileFor(context, relativePath)

    private fun writeNcmFlac(prefix: String, withLrc: Boolean = true) {
        TestDocumentsProvider.writeBytes(
            context, "$prefix/song_flac.ncm", Fixtures.bytesOfAsset(context, Fixtures.NCM_FLAC),
        )
        if (withLrc) TestDocumentsProvider.writeText(context, "$prefix/song_flac.lrc", Fixtures.LRC_TEXT)
    }

    private suspend fun tracksIn(prefix: String): List<SourceTrack> =
        backend.importTree(TestDocumentsProvider.treeUri()).filter { it.relativeDir == prefix }

    private suspend fun tracksNamed(prefix: String, vararg names: String): List<SourceTrack> =
        tracksIn(prefix).filter { it.displayName in names }.sortedBy { it.displayName }

    private fun wavOptions(
        policy: ConflictPolicy = ConflictPolicy.RENAME,
        keepDirectoryStructure: Boolean = true,
        embedLyrics: Boolean = true,
        lyricsMode: LyricsMode = LyricsMode.EMBED,
        deleteSource: Boolean = false,
    ) = ConversionOptions(
        template = ConversionOptions.DEFAULT_TEMPLATE,
        conflictPolicy = policy,
        keepDirectoryStructure = keepDirectoryStructure,
        embedLyrics = embedLyrics,
        lyricsMode = lyricsMode,
        toWav = true,
        deleteSource = deleteSource,
    )

    /**
     * Asserts that [wavFile] is a real, playable 16-bit PCM WAV with no trailing tags/cover:
     * valid RIFF/WAVE + fmt + data, non-empty PCM, expected rate/channels, sane duration, and
     * readable again through the platform's `MediaExtractor` (same duration/format).
     */
    private fun assertPlayableWav(
        wavFile: File,
        expectedRate: Int = 44100,
        expectedChannels: Int = 1,
        minDurationMs: Long = 250,
        maxDurationMs: Long = 650,
    ): WavInfo {
        assertTrue("WAV file must exist: ${wavFile.absolutePath}", wavFile.isFile)
        val info = WavFiles.inspect(wavFile)
        assertNotNull("WAV header/PCM validation failed for ${wavFile.name}", info)
        info!!
        assertEquals(expectedRate, info.sampleRate)
        assertEquals(expectedChannels, info.channels)
        assertEquals(16, info.bitsPerSample)
        assertEquals(1, info.audioFormat)
        assertTrue("PCM data must be non-empty", info.dataBytes > 0L)
        assertTrue("expected several hundred ms of PCM, got ${info.durationMs}ms", info.durationMs in minDurationMs..maxDurationMs)
        // Only the 44-byte header + PCM data: no embedded ID3/cover/LYRICS chunks after the audio.
        assertEquals(
            "WAV must be header + PCM only (no embedded tags/cover)",
            WavFiles.HEADER_BYTES + info.dataBytes,
            wavFile.length(),
        )
        val head = wavFile.inputStream().use { it.readBytes().copyOf(12) }
        assertEquals("RIFF", String(head, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(head, 8, 4, Charsets.US_ASCII))

        // Platform extractor recognises the file and reads the same PCM as audio/raw with the
        // same rate/channels: this proves the WAV is decodable, not merely header-shaped.
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(wavFile.absolutePath)
            var audioTrack = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrack = i
                    format = f
                    break
                }
            }
            assertTrue("MediaExtractor found no audio track in ${wavFile.name}", audioTrack >= 0)
            extractor.selectTrack(audioTrack)
            val fmt = format!!
            assertEquals(expectedRate, fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE))
            assertEquals(expectedChannels, fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
            if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                val durationUs = fmt.getLong(MediaFormat.KEY_DURATION)
                val durationMs = durationUs / 1000
                assertTrue(
                    "extractor duration ${durationMs}ms vs header ${info.durationMs}ms",
                    kotlin.math.abs(durationMs - info.durationMs) <= 60,
                )
            }
            val buffer = ByteBuffer.allocate(64 * 1024)
            val sampleBytes = extractor.readSampleData(buffer, 0)
            assertTrue("extractor could not read PCM samples from ${wavFile.name}", sampleBytes > 0)
            val mime = fmt.getString(MediaFormat.KEY_MIME)
            assertTrue(
                "extractor should expose PCM/raw audio for a WAV, got $mime",
                mime == "audio/raw" || mime == "audio/wav" || mime == "audio/x-wav",
            )
        } finally {
            extractor.release()
        }
        return info
    }

    // ------------------------------------------------------------------ title sorting (real Python)

    @Test
    fun realBridge_newEndpointsAreWiredThroughChaquopy() {
        val bridge = ChaquopyBridge(context)
        // sort_title_indices round-trip through Chaquopy.
        assertEquals(
            listOf(1, 0, 2),
            BridgeProtocol.parseSortIndices(
                bridge.sortTitleIndices(BridgeProtocol.buildSortRequestJson(listOf("周杰伦", "晴天", "周杰伦"))),
                3,
            ),
        )
        // lyrics_plan invalid input is validated locally in Python (no network).
        val invalid = BridgeProtocol.parseLyricsPlan(
            bridge.lyricsPlan(BridgeProtocol.buildLyricsPlanJson("song", "abc", emptyList()))
        )
        assertTrue(invalid is BridgeLyricsPlanResult.InvalidInput)
        // lyrics_fetch receives the Java long as a Python int; id <= 0 fails locally (no network).
        val badId = BridgeProtocol.parseLyricsFetch(bridge.lyricsFetch(0L))
        assertTrue("expected a local error for id 0, got $badId", badId is BridgeLyricsFetchResult.Failed)
        assertEquals("歌曲 ID 无效", (badId as BridgeLyricsFetchResult.Failed).reason)
        val negative = BridgeProtocol.parseLyricsFetch(bridge.lyricsFetch(-7L))
        assertEquals("歌曲 ID 无效", (negative as BridgeLyricsFetchResult.Failed).reason)
    }

    @Test
    fun sortTitleIndices_usesRealPythonRules_andIsStableForDuplicates() = runBlocking {
        val titles = listOf("周杰伦", "Apple", "晴天", "123", "!x", "apple", "周杰伦", "あいう", "Борис")
        val indices = backend.sortTitleIndices(titles)
        assertEquals(listOf(4, 3, 1, 5, 7, 8, 2, 0, 6), indices)
        assertEquals(
            listOf("!x", "123", "Apple", "apple", "あいう", "Борис", "晴天", "周杰伦", "周杰伦"),
            indices.map { titles[it] },
        )
        // Duplicates keep their original relative order (0 before 6).
        assertEquals(listOf(1, 0, 2), backend.sortTitleIndices(listOf("周杰伦", "晴天", "周杰伦")))
        assertEquals(emptyList<Int>(), backend.sortTitleIndices(emptyList()))
        assertEquals(listOf(0), backend.sortTitleIndices(listOf("only")))
    }

    // ------------------------------------------------------------------ WAV via real MediaCodec

    @Test
    fun wavFromNcmFlac_producesPlayablePcmWav_andForcesSidecarEvenInEmbedMode() = runBlocking {
        val prefix = "Inbox/Wav"
        writeNcmFlac(prefix)
        val tracks = tracksNamed(prefix, "song_flac.ncm")
        assertEquals(1, tracks.size)
        assertNotNull(tracks.single().lyricUri)

        val events = backend.convert(
            ConversionRequest(tracks, TestDocumentsProvider.treeUri(), wavOptions(lyricsMode = LyricsMode.EMBED))
        ).toList()

        assertEquals(
            listOf("Started", "TrackStarted", "TrackFinished", "Completed"),
            labels(events),
        )
        val result = outcomes(events).single()
        assertEquals("reason=${result.reason}", TrackStatus.OK, result.status)
        assertEquals("wav", result.format)
        assertEquals("夜曲", result.title)
        assertEquals("周杰伦, 方文山", result.artist)
        assertEquals("十一月的萧邦", result.album)
        assertEquals("$prefix/周杰伦, 方文山 - 夜曲.wav", result.outputRelativePath)
        assertEquals("周杰伦, 方文山 - 夜曲.wav", result.outputDisplayName)
        assertNotNull(result.outputUri)
        assertTrue(result.outputUri.toString().startsWith("content://${TestDocumentsProvider.AUTHORITY}/"))
        // Reason notes are informational for OK results; lyrics were forced to a sidecar.
        assertTrue("reason=${result.reason}", result.reason.contains("已转换为 WAV"))
        assertTrue("reason=${result.reason}", result.reason.contains("已生成歌词文件"))

        val wavFile = file("$prefix/周杰伦, 方文山 - 夜曲.wav")
        val info = assertPlayableWav(wavFile)
        assertEquals(44100, info.sampleRate)
        assertEquals(1, info.channels)

        val lrcFile = file("$prefix/周杰伦, 方文山 - 夜曲.lrc")
        assertTrue("sidecar .lrc must exist", lrcFile.isFile)
        assertEquals(Fixtures.LRC_SIDECAR_TEXT, lrcFile.readText())
        // The provider (TestDocumentsProvider) emulates ExternalStorageProvider's MIME rule:
        // text/plain would have become ".lrc.txt"; creation MIME must keep the exact ".lrc" name.
        assertFalse(file("$prefix/周杰伦, 方文山 - 夜曲.lrc.txt").exists())
        assertEquals("application/octet-stream", FileNames.mimeTypeFor("x.lrc"))

        // No FLAC output was produced and the source files are untouched (deleteSource=false).
        assertFalse(file("$prefix/周杰伦, 方文山 - 夜曲.flac").exists())
        assertTrue(file("$prefix/song_flac.ncm").isFile)
        assertTrue(file("$prefix/song_flac.lrc").isFile)
        // Only the sidecar `.lrc` mentions lyrics; the WAV itself has no tag chunks (asserted above).
        assertEquals(ConversionSummary(1, 1, 0, 0, 0, false), summary(events))
        Fixtures.assertNoLeftoverJobs(context)
    }

    @Test
    fun wavFromNcmMp3_producesPlayablePcmWav() = runBlocking {
        val prefix = "Inbox/WavMp3"
        TestDocumentsProvider.writeBytes(
            context, "$prefix/song_mp3.ncm", Fixtures.bytesOfAsset(context, Fixtures.NCM_MP3),
        )
        TestDocumentsProvider.writeText(context, "$prefix/song_mp3.lrc", "[00:00.00]晴天歌词\n")
        val tracks = tracksNamed(prefix, "song_mp3.ncm")

        val events = backend.convert(
            ConversionRequest(tracks, TestDocumentsProvider.treeUri(), wavOptions())
        ).toList()
        val result = outcomes(events).single()
        assertEquals("reason=${result.reason}", TrackStatus.OK, result.status)
        assertEquals("wav", result.format)
        assertEquals("$prefix/周杰伦 - 晴天.wav", result.outputRelativePath)
        assertPlayableWav(file("$prefix/周杰伦 - 晴天.wav"))
        assertTrue(file("$prefix/周杰伦 - 晴天.lrc").isFile)
        assertEquals("[00:00.00]晴天歌词", file("$prefix/周杰伦 - 晴天.lrc").readText())
        assertFalse(file("$prefix/周杰伦 - 晴天.mp3").exists())
    }

    @Test
    fun wavFromDirectFlacAndMp3_producesRealWavForBoth() = runBlocking {
        val prefix = "Inbox/WavDirect"
        TestDocumentsProvider.writeBytes(context, "$prefix/src.flac", Fixtures.bytesOfAsset(context, Fixtures.SRC_FLAC))
        TestDocumentsProvider.writeText(context, "$prefix/src.lrc", "[00:00.00]flac歌词\n")
        TestDocumentsProvider.writeBytes(context, "$prefix/b.mp3", Fixtures.bytesOfAsset(context, Fixtures.SRC_MP3))
        TestDocumentsProvider.writeText(context, "$prefix/b.lrc", "[00:00.00]mp3歌词\n")
        val tracks = tracksNamed(prefix, "src.flac", "b.mp3")
        assertEquals(listOf("b.mp3", "src.flac"), tracks.map { it.displayName })

        // Output tree == input tree in this test, so write to the tree root: the source `.lrc`
        // files inside Inbox/WavDirect would otherwise collide with the target sidecars (which is
        // correct rename behaviour and is covered by the rename test).
        val events = backend.convert(
            ConversionRequest(tracks, TestDocumentsProvider.treeUri(), wavOptions(keepDirectoryStructure = false))
        ).toList()
        val results = outcomes(events)
        assertEquals(2, results.size)
        results.forEach { assertEquals("reason=${it.reason}", TrackStatus.OK, it.status) }
        val mp3Result = results.first { it.track.displayName == "b.mp3" }
        val flacResult = results.first { it.track.displayName == "src.flac" }
        assertEquals("wav", mp3Result.format)
        assertEquals("wav", flacResult.format)
        // Direct files have no tags; the template falls back to the source stem, with `.wav`.
        assertEquals("b.wav", mp3Result.outputRelativePath)
        assertEquals("src.wav", flacResult.outputRelativePath)
        assertPlayableWav(file("b.wav"))
        assertPlayableWav(file("src.wav"))
        assertEquals("[00:00.00]mp3歌词", file("b.lrc").readText())
        assertEquals("[00:00.00]flac歌词", file("src.lrc").readText())
        // Source `.lrc` files under Inbox/WavDirect were used for pairing and are untouched.
        assertEquals("[00:00.00]mp3歌词\n", file("$prefix/b.lrc").readText())
        assertEquals("[00:00.00]flac歌词\n", file("$prefix/src.lrc").readText())
        // Sources are untouched.
        assertTrue(file("$prefix/b.mp3").isFile)
        assertTrue(file("$prefix/src.flac").isFile)
        assertEquals(ConversionSummary(2, 2, 0, 0, 0, false), summary(events))
        Fixtures.assertNoLeftoverJobs(context)
    }

    @Test
    fun wavRename_avoidsExistingSidecarOnly() = runBlocking {
        val prefix = "Inbox/WavRename"
        writeNcmFlac(prefix)
        val target = "$prefix/周杰伦, 方文山 - 夜曲"
        // Only the `.lrc` exists at the base name: the audio+sidecar pair must move to "(1)".
        file("$target.lrc").apply { parentFile?.mkdirs(); writeText("OLD LRC") }
        val tracks = tracksNamed(prefix, "song_flac.ncm")

        val events = backend.convert(
            ConversionRequest(tracks, TestDocumentsProvider.treeUri(), wavOptions(policy = ConflictPolicy.RENAME))
        ).toList()
        val result = outcomes(events).single()
        assertEquals("reason=${result.reason}", TrackStatus.OK, result.status)
        assertEquals("$target (1).wav", result.outputRelativePath)
        assertPlayableWav(file("$target (1).wav"))
        assertEquals(Fixtures.LRC_SIDECAR_TEXT, file("$target (1).lrc").readText())
        assertEquals("OLD LRC", file("$target.lrc").readText())
        assertFalse(file("$target.wav").exists())
    }

    @Test
    fun wavSkip_whenWavOrSidecarAlreadyExists() = runBlocking {
        // Case 1: existing .wav at the target name -> skipped, nothing written.
        val prefix = "Inbox/WavSkip1"
        writeNcmFlac(prefix)
        val target = "$prefix/周杰伦, 方文山 - 夜曲"
        file("$target.wav").apply { parentFile?.mkdirs(); writeBytes("OLD WAV".toByteArray()) }
        val tracks1 = tracksNamed(prefix, "song_flac.ncm")
        val events1 = backend.convert(
            ConversionRequest(tracks1, TestDocumentsProvider.treeUri(), wavOptions(policy = ConflictPolicy.SKIP))
        ).toList()
        val result1 = outcomes(events1).single()
        assertEquals(TrackStatus.SKIPPED, result1.status)
        assertEquals("目标已存在，按设置跳过", result1.reason)
        assertNull(result1.outputUri)
        assertNull(result1.outputRelativePath)
        assertEquals("OLD WAV", file("$target.wav").readText())
        assertFalse(file("$target.lrc").exists())
        assertFalse(file("$target (1).wav").exists())
        assertEquals(ConversionSummary(1, 0, 0, 1, 0, false), summary(events1))

        // Case 2: only the sidecar exists -> skipped as well (the pair would collide).
        val prefix2 = "Inbox/WavSkip2"
        writeNcmFlac(prefix2)
        val target2 = "$prefix2/周杰伦, 方文山 - 夜曲"
        file("$target2.lrc").apply { parentFile?.mkdirs(); writeText("OLD LRC") }
        val tracks2 = tracksNamed(prefix2, "song_flac.ncm")
        val events2 = backend.convert(
            ConversionRequest(tracks2, TestDocumentsProvider.treeUri(), wavOptions(policy = ConflictPolicy.SKIP))
        ).toList()
        val result2 = outcomes(events2).single()
        assertEquals(TrackStatus.SKIPPED, result2.status)
        assertFalse(file("$target2.wav").exists())
        assertFalse(file("$target2 (1).wav").exists())
        assertEquals("OLD LRC", file("$target2.lrc").readText())
        // Sources stay untouched for skipped tracks.
        assertTrue(file("$prefix2/song_flac.ncm").isFile)
    }

    @Test
    fun wavOverwrite_replacesExistingWavAndLrcInPlace() = runBlocking {
        val prefix = "Inbox/WavOverwrite"
        writeNcmFlac(prefix)
        val target = "$prefix/周杰伦, 方文山 - 夜曲"
        file("$target.wav").apply { parentFile?.mkdirs(); writeBytes("OLD WAV".toByteArray()) }
        file("$target.lrc").writeText("OLD LRC")
        val tracks = tracksNamed(prefix, "song_flac.ncm")

        val events = backend.convert(
            ConversionRequest(tracks, TestDocumentsProvider.treeUri(), wavOptions(policy = ConflictPolicy.OVERWRITE))
        ).toList()
        val result = outcomes(events).single()
        assertEquals("reason=${result.reason}", TrackStatus.OK, result.status)
        assertEquals("$target.wav", result.outputRelativePath)
        assertPlayableWav(file("$target.wav"))
        assertEquals(Fixtures.LRC_SIDECAR_TEXT, file("$target.lrc").readText())
        assertFalse(file("$target (1).wav").exists())
    }

    @Test
    fun wavSpecialFormat_failsWithReadableReason_andLeavesNoBadFile() = runBlocking {
        val prefix = "Inbox/WavSpecial"
        // A `.mp3` whose content is actually an M4A/MP4 container ("special" format): the bridge
        // must refuse it before any decoding, with readable metadata and no output at all.
        val m4aBytes = byteArrayOf(0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte()) +
            "M4A ".toByteArray() + ByteArray(512)
        TestDocumentsProvider.writeBytes(context, "$prefix/special.mp3", m4aBytes)
        val tracks = tracksNamed(prefix, "special.mp3")

        val events = backend.convert(
            ConversionRequest(tracks, TestDocumentsProvider.treeUri(), wavOptions())
        ).toList()
        val result = outcomes(events).single()
        assertEquals(TrackStatus.FAILED, result.status)
        assertTrue("reason=${result.reason}", result.reason.contains("不支持转换为 WAV 的音频格式：m4a"))
        assertNull(result.outputUri)
        assertNull(result.outputRelativePath)
        // Only the source remains; no `.wav` and no sidecar were written.
        assertEquals(
            listOf("special.mp3"),
            file(prefix).listFiles().orEmpty().map { it.name }.sorted(),
        )
        assertEquals(ConversionSummary(1, 0, 0, 0, 1, false), summary(events))
        Fixtures.assertNoLeftoverJobs(context)
    }

    @Test
    fun wavUndecodableFlac_failsAndLeavesNoBrokenWavOrSidecar() = runBlocking {
        val prefix = "Inbox/WavBroken"
        // Valid-looking FLAC magic followed by garbage: passes format detection, then the real
        // MediaCodec decoder must fail and the engine must clean up everything.
        val broken = "fLaC".toByteArray() + ByteArray(1024) { (it % 251).toByte() }
        TestDocumentsProvider.writeBytes(context, "$prefix/broken.flac", broken)
        TestDocumentsProvider.writeText(context, "$prefix/broken.lrc", "[00:00.00]不应留下歌词\n")
        val tracks = tracksNamed(prefix, "broken.flac")
        assertNotNull(tracks.single().lyricUri)

        val events = backend.convert(
            ConversionRequest(tracks, TestDocumentsProvider.treeUri(), wavOptions())
        ).toList()
        val result = outcomes(events).single()
        assertEquals("reason=${result.reason}", TrackStatus.FAILED, result.status)
        assertTrue("reason should be readable: ${result.reason}", result.reason.isNotEmpty())
        assertTrue("reason should mention WAV decoding: ${result.reason}", result.reason.contains("WAV"))
        assertNull(result.outputUri)
        assertNull(result.outputRelativePath)
        val names = file(prefix).listFiles().orEmpty().map { it.name }.toSet()
        assertEquals(setOf("broken.flac", "broken.lrc"), names)
        assertEquals(0, names.count { it.endsWith(".wav") })
        assertEquals(ConversionSummary(1, 0, 0, 0, 1, false), summary(events))
        Fixtures.assertNoLeftoverJobs(context)
    }

    @Test
    fun sidecarLrc_nonWavConversion_keepsExactLrcNameWithProviderMimeRules() = runBlocking {
        // Regression for the real ExternalStorageProvider bug: creating ".lrc" with text/plain
        // made the provider rename it to ".lrc.txt". TestDocumentsProvider emulates that rule, so
        // this test fails unless the sidecar is created with a MIME that preserves ".lrc"
        // (application/octet-stream, shared via FileNames.MIME_LYRICS / SafLyricsSink).
        val prefix = "Inbox/SidecarMime"
        writeNcmFlac(prefix)
        val tracks = tracksNamed(prefix, "song_flac.ncm")
        val events = backend.convert(
            ConversionRequest(
                tracks,
                TestDocumentsProvider.treeUri(),
                ConversionOptions(
                    template = ConversionOptions.DEFAULT_TEMPLATE,
                    conflictPolicy = ConflictPolicy.RENAME,
                    keepDirectoryStructure = true,
                    embedLyrics = true,
                    lyricsMode = LyricsMode.SIDECAR,
                    toWav = false,
                    deleteSource = false,
                ),
            )
        ).toList()
        val result = outcomes(events).single()
        assertEquals("reason=${result.reason}", TrackStatus.OK, result.status)
        assertEquals("$prefix/周杰伦, 方文山 - 夜曲.flac", result.outputRelativePath)
        val lrc = file("$prefix/周杰伦, 方文山 - 夜曲.lrc")
        assertTrue("sidecar must keep the exact .lrc name", lrc.isFile)
        assertEquals(Fixtures.LRC_SIDECAR_TEXT, lrc.readText())
        assertFalse(
            "provider must not rename .lrc to .lrc.txt",
            file("$prefix/周杰伦, 方文山 - 夜曲.lrc.txt").exists(),
        )
        assertTrue(file("$prefix/周杰伦, 方文山 - 夜曲.flac").isFile)
        assertEquals("application/octet-stream", FileNames.mimeTypeFor("x.lrc"))
    }

    // ------------------------------------------------------------------ deleteSource

    @Test
    fun deleteSource_ok_deletesSourceAudioAndPairedLyric() = runBlocking {
        val prefix = "Inbox/DelOk"
        writeNcmFlac(prefix)
        val tracks = tracksNamed(prefix, "song_flac.ncm")
        assertEquals(1, tracks.size)
        assertNotNull(tracks.single().lyricUri)

        val events = backend.convert(
            ConversionRequest(
                tracks,
                TestDocumentsProvider.treeUri(),
                ConversionOptions(
                    template = ConversionOptions.DEFAULT_TEMPLATE,
                    conflictPolicy = ConflictPolicy.RENAME,
                    keepDirectoryStructure = true,
                    embedLyrics = true,
                    lyricsMode = LyricsMode.SIDECAR,
                    toWav = false,
                    deleteSource = true,
                ),
            )
        ).toList()
        val result = outcomes(events).single()
        assertEquals("reason=${result.reason}", TrackStatus.OK, result.status)
        // OK reason carries an informational note matching the prototype ("已删除原文件").
        assertTrue(
            "reason should note the deletion: ${result.reason}",
            result.reason.endsWith("；已删除原文件及同名 LRC"),
        )
        assertEquals("$prefix/周杰伦, 方文山 - 夜曲.flac", result.outputRelativePath)
        // Output audio + sidecar are committed.
        assertTrue(file("$prefix/周杰伦, 方文山 - 夜曲.flac").isFile)
        assertTrue(file("$prefix/周杰伦, 方文山 - 夜曲.lrc").isFile)
        // Source audio and paired .lrc are gone from the provider tree.
        assertFalse("source audio should be deleted", file("$prefix/song_flac.ncm").exists())
        assertFalse("paired lyric should be deleted", file("$prefix/song_flac.lrc").exists())
        assertTrue(backend.importTree(TestDocumentsProvider.treeUri()).none { it.relativeDir == prefix && it.displayName == "song_flac.ncm" })
        assertEquals(ConversionSummary(1, 1, 0, 0, 0, false), summary(events))
    }

    @Test
    fun deleteSource_refusedByProvider_reportsPartialKeepsOutputAndSource() = runBlocking {
        val prefix = "Inbox/DelRefused"
        writeNcmFlac(prefix)
        TestDocumentsProvider.rejectDelete = true
        val tracks = tracksNamed(prefix, "song_flac.ncm")

        val events = backend.convert(
            ConversionRequest(
                tracks,
                TestDocumentsProvider.treeUri(),
                ConversionOptions(
                    embedLyrics = true,
                    lyricsMode = LyricsMode.SIDECAR,
                    deleteSource = true,
                ),
            )
        ).toList()
        val result = outcomes(events).single()
        assertEquals("reason=${result.reason}", TrackStatus.PARTIAL, result.status)
        assertTrue("reason must explain deletion failure: ${result.reason}", result.reason.contains("原文件删除失败"))
        assertTrue(result.reason.contains("deletion refused"))
        // Audio + lyrics are kept despite the deletion failure.
        assertEquals("$prefix/周杰伦, 方文山 - 夜曲.flac", result.outputRelativePath)
        assertTrue(file("$prefix/周杰伦, 方文山 - 夜曲.flac").isFile)
        assertTrue(file("$prefix/周杰伦, 方文山 - 夜曲.lrc").isFile)
        // Source files are still there.
        assertTrue(file("$prefix/song_flac.ncm").isFile)
        assertTrue(file("$prefix/song_flac.lrc").isFile)
        assertEquals(ConversionSummary(1, 0, 1, 0, 0, false), summary(events))
    }

    @Test
    fun deleteSource_neverDeletesForSkippedFailedOrPartial() = runBlocking {
        // 1) SKIPPED: existing target under the SKIP policy.
        val skipPrefix = "Inbox/DelSkip"
        writeNcmFlac(skipPrefix)
        file("$skipPrefix/周杰伦, 方文山 - 夜曲.flac").apply { parentFile?.mkdirs(); writeText("existing") }
        val skipTracks = tracksNamed(skipPrefix, "song_flac.ncm")
        val skipEvents = backend.convert(
            ConversionRequest(
                skipTracks,
                TestDocumentsProvider.treeUri(),
                ConversionOptions(conflictPolicy = ConflictPolicy.SKIP, deleteSource = true),
            )
        ).toList()
        assertEquals(TrackStatus.SKIPPED, outcomes(skipEvents).single().status)
        assertTrue(file("$skipPrefix/song_flac.ncm").isFile)
        assertTrue(file("$skipPrefix/song_flac.lrc").isFile)

        // 2) FAILED: corrupt NCM.
        val failPrefix = "Inbox/DelFail"
        TestDocumentsProvider.writeBytes(
            context, "$failPrefix/corrupt.ncm", "CTENFDAM".toByteArray() + ByteArray(64),
        )
        TestDocumentsProvider.writeText(context, "$failPrefix/corrupt.lrc", "[00:00.00]x")
        val failTracks = tracksNamed(failPrefix, "corrupt.ncm")
        val failEvents = backend.convert(
            ConversionRequest(failTracks, TestDocumentsProvider.treeUri(), ConversionOptions(deleteSource = true))
        ).toList()
        assertEquals(TrackStatus.FAILED, outcomes(failEvents).single().status)
        assertTrue(file("$failPrefix/corrupt.ncm").isFile)
        assertTrue(file("$failPrefix/corrupt.lrc").isFile)

        // 3) PARTIAL: audio is written but the sidecar fails to commit.
        val partialPrefix = "Inbox/DelPartial"
        writeNcmFlac(partialPrefix)
        TestDocumentsProvider.failCreateNames = mutableSetOf("周杰伦, 方文山 - 夜曲.lrc")
        val partialTracks = tracksNamed(partialPrefix, "song_flac.ncm")
        val partialEvents = backend.convert(
            ConversionRequest(
                partialTracks,
                TestDocumentsProvider.treeUri(),
                ConversionOptions(embedLyrics = true, lyricsMode = LyricsMode.SIDECAR, deleteSource = true),
            )
        ).toList()
        val partialResult = outcomes(partialEvents).single()
        assertEquals("reason=${partialResult.reason}", TrackStatus.PARTIAL, partialResult.status)
        assertTrue(partialResult.reason.contains("写入歌词失败"))
        assertTrue(file("$partialPrefix/周杰伦, 方文山 - 夜曲.flac").isFile)
        assertTrue("PARTIAL must keep source audio", file("$partialPrefix/song_flac.ncm").isFile)
        assertTrue("PARTIAL must keep paired lyric", file("$partialPrefix/song_flac.lrc").isFile)
    }

    // ------------------------------------------------------------------ listOutputFiles

    @Test
    fun listOutputFiles_listsOnlyFilesSortedByRelativePath() = runBlocking {
        assertEquals(emptyList<String>(), backend.listOutputFiles(TestDocumentsProvider.treeUri()))

        TestDocumentsProvider.writeText(context, "Out/b.lrc", "lrc")
        TestDocumentsProvider.writeText(context, "Out/a.flac", "flac")
        TestDocumentsProvider.writeText(context, "Out/sub/c.wav", "wav")
        TestDocumentsProvider.writeText(context, "Out/sub/deeper/d.txt", "txt")
        TestDocumentsProvider.writeText(context, "Root.mp3", "mp3")
        // Empty directory: must not appear in the result.
        file("Out/empty").mkdirs()

        val files = backend.listOutputFiles(TestDocumentsProvider.treeUri())
        assertEquals(
            listOf(
                "Out/a.flac",
                "Out/b.lrc",
                "Out/sub/c.wav",
                "Out/sub/deeper/d.txt",
                "Root.mp3",
            ),
            files,
        )
        // Directories themselves are not listed.
        assertFalse(files.any { it == "Out" || it == "Out/sub" || it == "Out/sub/deeper" || it == "Out/empty" })
        assertEquals(files.sorted(), files)
    }

    @Test
    fun listOutputFiles_reportsLostGrantAndMissingTreeReadably() = runBlocking {
        TestDocumentsProvider.writeText(context, "Out/a.flac", "flac")
        TestDocumentsProvider.rejectQueries = true
        var deniedMessage: String? = null
        try {
            backend.listOutputFiles(TestDocumentsProvider.treeUri())
        } catch (e: Exception) {
            deniedMessage = e.message
        }
        assertNotNull("a denied tree must throw a readable exception", deniedMessage)
        assertTrue(
            "message should mention the lost permission: $deniedMessage",
            deniedMessage!!.contains("访问权限") || deniedMessage.contains("无法读取输出目录"),
        )
        TestDocumentsProvider.rejectQueries = false

        // Tree root that does not exist / provider failure while listing.
        val missingTree = DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY, "missing-root")
        var missingMessage: String? = null
        try {
            backend.listOutputFiles(missingTree)
        } catch (e: Exception) {
            missingMessage = e.message
        }
        assertNotNull("a missing root must throw a readable exception", missingMessage)
        assertTrue("message=$missingMessage", missingMessage!!.isNotEmpty())

        // A URI that is neither a tree URI nor a document URI.
        var invalidMessage: String? = null
        try {
            backend.listOutputFiles(Uri.parse("content://${TestDocumentsProvider.AUTHORITY}/not-a-doc"))
        } catch (e: Exception) {
            invalidMessage = e.message
        }
        assertNotNull("an invalid URI must throw a readable exception", invalidMessage)
        assertTrue("message=$invalidMessage", invalidMessage!!.isNotEmpty())

        // After the provider is healthy again the listing works.
        assertEquals(listOf("Out/a.flac"), backend.listOutputFiles(TestDocumentsProvider.treeUri()))
    }
}
