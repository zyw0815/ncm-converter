package com.ncmconverter.backend

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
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
import java.util.Collections

/**
 * End-to-end conversion tests against a real SAF provider ([TestDocumentsProvider]):
 * Python bridge + SAF staging + DocumentsContract output + sidecar `.lrc` + conflict policies
 * + cache cleanup + cancellation. All fixtures are synthetic (silent audio, no copyright).
 */
@RunWith(AndroidJUnit4::class)
class BackendSafConversionInstrumentedTest {

    private lateinit var context: Context
    private lateinit var work: File
    private lateinit var backend: NcmBackend

    private val mp3Lrc = "[00:00.00]晴天歌词\n"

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
        Fixtures.backendCacheDir(context).deleteRecursively()
    }

    private fun writeSources(prefix: String) {
        TestDocumentsProvider.writeBytes(
            context, "$prefix/song_flac.ncm", Fixtures.bytesOfAsset(context, Fixtures.NCM_FLAC),
        )
        TestDocumentsProvider.writeText(context, "$prefix/song_flac.lrc", Fixtures.LRC_TEXT)
        TestDocumentsProvider.writeBytes(
            context, "$prefix/song_mp3.ncm", Fixtures.bytesOfAsset(context, Fixtures.NCM_MP3),
        )
        TestDocumentsProvider.writeText(context, "$prefix/song_mp3.lrc", mp3Lrc)
    }

    private suspend fun sourceTracks(prefix: String): List<SourceTrack> =
        backend.importTree(TestDocumentsProvider.treeUri())
            .filter { it.relativeDir == prefix && (it.displayName == "song_flac.ncm" || it.displayName == "song_mp3.ncm") }

    private suspend fun flacSource(prefix: String): List<SourceTrack> =
        sourceTracks(prefix).filter { it.displayName == "song_flac.ncm" }

    private fun options(
        template: String = ConversionOptions.DEFAULT_TEMPLATE,
        policy: ConflictPolicy = ConflictPolicy.RENAME,
        keepDirectoryStructure: Boolean = true,
        embedLyrics: Boolean = true,
        lyricsMode: LyricsMode = LyricsMode.SIDECAR,
    ) = ConversionOptions(template, policy, keepDirectoryStructure, embedLyrics, lyricsMode)

    private fun labels(events: List<ConversionEvent>): List<String> = events.map { it::class.simpleName ?: "" }

    private fun outcomes(events: List<ConversionEvent>): List<TrackResult> =
        events.filterIsInstance<ConversionEvent.TrackFinished>().map { it.result }

    private fun summary(events: List<ConversionEvent>): ConversionSummary =
        events.filterIsInstance<ConversionEvent.Completed>().single().summary

    private fun file(relativePath: String): File = TestDocumentsProvider.fileFor(context, relativePath)

    @Test
    fun overwriteAndDelete_keepsBothFormatsAndTheirSharedLyrics() = runBlocking {
        TestDocumentsProvider.writeBytes(context, "In/Double.flac", Fixtures.bytesOfAsset(context, Fixtures.SRC_FLAC))
        TestDocumentsProvider.writeBytes(context, "In/Double.mp3", Fixtures.bytesOfAsset(context, Fixtures.SRC_MP3))
        TestDocumentsProvider.writeText(context, "In/Double.lrc", Fixtures.LRC_TEXT)
        val tree = TestDocumentsProvider.treeUri()
        val tracks = backend.importTree(tree)
        val options = options(policy = ConflictPolicy.OVERWRITE, keepDirectoryStructure = false).copy(deleteSource = true)
        val events = backend.convert(ConversionRequest(tracks, tree, options)).toList()
        assertEquals(outcomes(events).toString(), 2, summary(events).succeeded)
        assertTrue(file("Double.flac").isFile)
        assertTrue(file("Double (1).mp3").isFile)
        assertEquals(Fixtures.LRC_SIDECAR_TEXT, file("Double.lrc").readText())
        assertEquals(Fixtures.LRC_SIDECAR_TEXT, file("Double (1).lrc").readText())
        assertTrue(file("In").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun convertsFlacAndMp3IntoTheSafTree_preservingDirectoriesWithSidecarLyrics() = runBlocking {
        val prefix = "Inbox/Album/Disc"
        writeSources(prefix)
        TestDocumentsProvider.writeText(context, "$prefix/readme.txt", "keep me")
        val ncmFlac = Fixtures.bytesOfAsset(context, Fixtures.NCM_FLAC)

        val tracks = sourceTracks(prefix)
        assertEquals(listOf("song_flac.ncm", "song_mp3.ncm"), tracks.map { it.displayName })
        assertNotNull(tracks[0].lyricUri)
        assertNotNull(tracks[1].lyricUri)

        val events = backend.convert(
            ConversionRequest(tracks, TestDocumentsProvider.treeUri(), options(embedLyrics = true, lyricsMode = LyricsMode.SIDECAR))
        ).toList()

        assertEquals(
            listOf("Started", "TrackStarted", "TrackFinished", "TrackStarted", "TrackFinished", "Completed"),
            labels(events),
        )
        val results = outcomes(events)
        val flac = results.first { it.track.displayName == "song_flac.ncm" }
        assertEquals(TrackStatus.OK, flac.status)
        assertEquals("flac", flac.format)
        assertEquals(Fixtures.FLAC_TITLE, flac.title)
        assertEquals("周杰伦, 方文山", flac.artist)
        assertEquals(Fixtures.FLAC_ALBUM, flac.album)
        assertEquals("$prefix/周杰伦, 方文山 - 夜曲.flac", flac.outputRelativePath)
        assertEquals("周杰伦, 方文山 - 夜曲.flac", flac.outputDisplayName)
        assertNotNull(flac.outputUri)
        assertTrue(flac.outputUri.toString().startsWith("content://${TestDocumentsProvider.AUTHORITY}/"))
        assertTrue("reason=${flac.reason}", flac.reason.contains("歌词"))

        val mp3 = results.first { it.track.displayName == "song_mp3.ncm" }
        assertEquals(TrackStatus.OK, mp3.status)
        assertEquals("mp3", mp3.format)
        assertEquals(Fixtures.MP3_TITLE, mp3.title)
        assertEquals("$prefix/周杰伦 - 晴天.mp3", mp3.outputRelativePath)
        assertEquals("周杰伦 - 晴天.mp3", mp3.outputDisplayName)

        // The audio and sidecars really landed in the provider tree.
        val flacOut = file("$prefix/周杰伦, 方文山 - 夜曲.flac")
        val flacLrc = file("$prefix/周杰伦, 方文山 - 夜曲.lrc")
        val mp3Out = file("$prefix/周杰伦 - 晴天.mp3")
        val mp3Lrc = file("$prefix/周杰伦 - 晴天.lrc")
        assertTrue("FLAC output missing", flacOut.isFile)
        assertTrue("MP3 output missing", mp3Out.isFile)
        assertTrue("FLAC sidecar missing", flacLrc.isFile)
        assertTrue("MP3 sidecar missing", mp3Lrc.isFile)
        assertEquals("fLaC", String(flacOut.readBytes().copyOf(4), Charsets.US_ASCII))
        assertTrue("FLAC output too small: ${flacOut.length()}", flacOut.length() > 2000)
        assertTrue("MP3 output too small: ${mp3Out.length()}", mp3Out.length() > 500)
        assertEquals(Fixtures.LRC_SIDECAR_TEXT, flacLrc.readText())
        assertEquals("[00:00.00]晴天歌词", mp3Lrc.readText())
        // Untouched files stay as they were; the source NCM is never modified or deleted.
        assertEquals("keep me", file("$prefix/readme.txt").readText())
        assertTrue(ncmFlac.contentEquals(file("$prefix/song_flac.ncm").readBytes()))
        assertFalse("no renamed duplicates expected", file("$prefix/周杰伦, 方文山 - 夜曲 (1).flac").exists())

        assertEquals(ConversionSummary(2, 2, 0, 0, 0, false), summary(events))

        // The committed FLAC is readable through the SAF URI and carries tags + cover.
        val outputTrack = SourceTrack(
            id = "committed-flac",
            uri = flac.outputUri!!,
            displayName = flac.outputDisplayName!!,
            sizeBytes = flacOut.length(),
        )
        val preview = backend.preview(outputTrack)
        assertEquals("flac", preview.format)
        assertEquals(Fixtures.FLAC_TITLE, preview.title)
        assertEquals(Fixtures.FLAC_ALBUM, preview.album)
        // Multiple Vorbis ARTIST values may be reduced to one by MediaMetadataRetriever.
        assertTrue("artists=${preview.artists}", preview.artists.isNotEmpty())
        assertTrue(
            "artists=${preview.artists}",
            preview.artists.all { it.contains("周杰伦") || it.contains("方文山") },
        )
        assertNotNull("committed FLAC should keep its cover", preview.cover)

        Fixtures.assertNoLeftoverJobs(context)
    }

    @Test
    fun renamePolicy_keepsExistingFileAndWritesNumberedAudioAndSidecar() = runBlocking {
        val prefix = "Out/Album/Disc"
        writeSources(prefix)
        file("$prefix/夜曲.flac").writeText("old audio")
        file("$prefix/夜曲.lrc").writeText("old lrc")

        val tracks = flacSource(prefix)
        val events = backend.convert(
            ConversionRequest(
                tracks,
                TestDocumentsProvider.treeUri(),
                options(template = "{标题}", policy = ConflictPolicy.RENAME, embedLyrics = true, lyricsMode = LyricsMode.SIDECAR),
            )
        ).toList()

        val result = outcomes(events).single()
        assertEquals(TrackStatus.OK, result.status)
        assertEquals("$prefix/夜曲 (1).flac", result.outputRelativePath)
        assertEquals("夜曲 (1).flac", result.outputDisplayName)
        assertEquals("fLaC", String(file("$prefix/夜曲 (1).flac").readBytes().copyOf(4), Charsets.US_ASCII))
        assertEquals(Fixtures.LRC_SIDECAR_TEXT, file("$prefix/夜曲 (1).lrc").readText())
        // The pre-existing files are untouched (rename never overwrites).
        assertEquals("old audio", file("$prefix/夜曲.flac").readText())
        assertEquals("old lrc", file("$prefix/夜曲.lrc").readText())
        assertEquals(ConversionSummary(1, 1, 0, 0, 0, false), summary(events))
        Fixtures.assertNoLeftoverJobs(context)
    }

    @Test
    fun skipPolicy_leavesExistingTargetUntouchedAndReportsSkipped() = runBlocking {
        val prefix = "Out/Album/Disc"
        writeSources(prefix)
        file("$prefix/夜曲.flac").writeText("old audio")

        val tracks = flacSource(prefix)
        val events = backend.convert(
            ConversionRequest(
                tracks,
                TestDocumentsProvider.treeUri(),
                options(template = "{标题}", policy = ConflictPolicy.SKIP, embedLyrics = true, lyricsMode = LyricsMode.SIDECAR),
            )
        ).toList()

        val result = outcomes(events).single()
        assertEquals(TrackStatus.SKIPPED, result.status)
        assertTrue("reason=${result.reason}", result.reason.contains("跳过"))
        assertNull(result.outputUri)
        assertNull(result.outputRelativePath)
        assertNull(result.outputDisplayName)
        assertEquals("old audio", file("$prefix/夜曲.flac").readText())
        assertFalse(file("$prefix/夜曲 (1).flac").exists())
        assertFalse("skipped track must not write a sidecar", file("$prefix/夜曲.lrc").exists())
        assertEquals(ConversionSummary(1, 0, 0, 1, 0, false), summary(events))
        Fixtures.assertNoLeftoverJobs(context)
    }

    @Test
    fun overwritePolicy_replacesExistingAudioAndSidecarInPlace() = runBlocking {
        val prefix = "Out/Album/Disc"
        writeSources(prefix)
        file("$prefix/夜曲.flac").writeText("old audio")
        file("$prefix/夜曲.lrc").writeText("old lrc")

        val tracks = flacSource(prefix)
        val events = backend.convert(
            ConversionRequest(
                tracks,
                TestDocumentsProvider.treeUri(),
                options(template = "{标题}", policy = ConflictPolicy.OVERWRITE, embedLyrics = true, lyricsMode = LyricsMode.SIDECAR),
            )
        ).toList()

        val result = outcomes(events).single()
        assertEquals(TrackStatus.OK, result.status)
        assertEquals("$prefix/夜曲.flac", result.outputRelativePath)
        assertEquals("fLaC", String(file("$prefix/夜曲.flac").readBytes().copyOf(4), Charsets.US_ASCII))
        assertTrue(file("$prefix/夜曲.flac").length() > 2000)
        assertEquals(Fixtures.LRC_SIDECAR_TEXT, file("$prefix/夜曲.lrc").readText())
        assertFalse("overwrite must not create renamed copies", file("$prefix/夜曲 (1).flac").exists())
        assertEquals(ConversionSummary(1, 1, 0, 0, 0, false), summary(events))
        Fixtures.assertNoLeftoverJobs(context)
    }

    @Test
    fun overwriteWhenProviderRefusesWt_failsExplicitlyWithoutRenamingOrCorruptingTheOriginal() = runBlocking {
        val prefix = "Out/Album/Disc"
        writeSources(prefix)
        file("$prefix/夜曲.flac").writeText("old audio")
        TestDocumentsProvider.rejectWt = true

        val tracks = flacSource(prefix)
        val events = backend.convert(
            ConversionRequest(
                tracks,
                TestDocumentsProvider.treeUri(),
                options(template = "{标题}", policy = ConflictPolicy.OVERWRITE, embedLyrics = false, lyricsMode = LyricsMode.EMBED),
            )
        ).toList()

        val result = outcomes(events).single()
        assertEquals(TrackStatus.FAILED, result.status)
        assertTrue("reason=${result.reason}", result.reason.contains("无法覆盖"))
        assertNull(result.outputUri)
        assertNull(result.outputRelativePath)
        assertEquals("original must stay intact when the provider refuses wt", "old audio", file("$prefix/夜曲.flac").readText())
        assertFalse("failure must not silently rename", file("$prefix/夜曲 (1).flac").exists())
        assertEquals(ConversionSummary(1, 0, 0, 0, 1, false), summary(events))
        Fixtures.assertNoLeftoverJobs(context)
    }

    @Test
    fun sidecarCreationFailure_keepsAudioAndReportsPartial() = runBlocking {
        val prefix = "Out/Album/Disc"
        writeSources(prefix)
        TestDocumentsProvider.failCreateNames = mutableSetOf("夜曲.lrc")

        val tracks = flacSource(prefix)
        val events = backend.convert(
            ConversionRequest(
                tracks,
                TestDocumentsProvider.treeUri(),
                options(template = "{标题}", policy = ConflictPolicy.RENAME, embedLyrics = true, lyricsMode = LyricsMode.SIDECAR),
            )
        ).toList()

        val result = outcomes(events).single()
        assertEquals(TrackStatus.PARTIAL, result.status)
        assertEquals("$prefix/夜曲.flac", result.outputRelativePath)
        assertNotNull(result.outputUri)
        assertTrue("reason=${result.reason}", result.reason.contains("写入歌词失败"))
        assertEquals("fLaC", String(file("$prefix/夜曲.flac").readBytes().copyOf(4), Charsets.US_ASCII))
        assertFalse(file("$prefix/夜曲.lrc").exists())
        assertFalse(file("$prefix/夜曲 (1).flac").exists())
        assertEquals(ConversionSummary(1, 0, 1, 0, 0, false), summary(events))
        Fixtures.assertNoLeftoverJobs(context)
    }

    @Test
    fun templateSubdirectories_areCreatedInsideTheOutputTree() = runBlocking {
        val prefix = "Out/Album"
        writeSources(prefix)
        file("$prefix/existing.flac").writeText("keep")

        val tracks = flacSource(prefix)
        val events = backend.convert(
            ConversionRequest(
                tracks,
                TestDocumentsProvider.treeUri(),
                options(template = "专辑/{标题}", policy = ConflictPolicy.RENAME, embedLyrics = true, lyricsMode = LyricsMode.SIDECAR),
            )
        ).toList()

        val result = outcomes(events).single()
        assertEquals(TrackStatus.OK, result.status)
        assertEquals("$prefix/专辑/夜曲.flac", result.outputRelativePath)
        assertEquals("fLaC", String(file("$prefix/专辑/夜曲.flac").readBytes().copyOf(4), Charsets.US_ASCII))
        assertEquals(Fixtures.LRC_SIDECAR_TEXT, file("$prefix/专辑/夜曲.lrc").readText())
        assertEquals("keep", file("$prefix/existing.flac").readText())
        Fixtures.assertNoLeftoverJobs(context)
    }

    @Test
    fun cancellationDuringConversion_stopsBetweenFilesAndCleansTheCache() = runBlocking {
        val prefix = "Inbox/Album/Disc"
        writeSources(prefix)
        val tracks = sourceTracks(prefix)
        assertEquals(2, tracks.size)

        val events = Collections.synchronizedList(ArrayList<ConversionEvent>())
        val job = launch {
            val self = coroutineContext[Job]!!
            backend.convert(
                ConversionRequest(tracks, TestDocumentsProvider.treeUri(), options())
            ).collect { event ->
                events.add(event)
                if (event is ConversionEvent.TrackStarted) self.cancel()
            }
        }
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(listOf("Started", "TrackStarted"), events.map { it::class.simpleName })
        // The first track finished converting via the bridge but must not have been committed.
        assertFalse(file("$prefix/周杰伦, 方文山 - 夜曲.flac").exists())
        assertFalse(file("$prefix/周杰伦, 方文山 - 夜曲.lrc").exists())
        assertFalse(file("$prefix/周杰伦 - 晴天.mp3").exists())
        Fixtures.assertNoLeftoverJobs(context)
    }

    @Test
    fun keepDirectoryStructureFalse_writesToTheTreeRoot() = runBlocking {
        val prefix = "Inbox/Album/Disc"
        writeSources(prefix)
        val tracks = sourceTracks(prefix).filter { it.displayName == "song_flac.ncm" }
        val events = backend.convert(
            ConversionRequest(
                tracks,
                TestDocumentsProvider.treeUri(),
                options(template = "{标题}", policy = ConflictPolicy.RENAME, keepDirectoryStructure = false, embedLyrics = false, lyricsMode = LyricsMode.EMBED),
            )
        ).toList()
        val result = outcomes(events).single()
        assertEquals(TrackStatus.OK, result.status)
        assertEquals("夜曲.flac", result.outputRelativePath)
        assertTrue(TestDocumentsProvider.rootDir(context).resolve("夜曲.flac").isFile)
        Fixtures.assertNoLeftoverJobs(context)
    }
}
