package com.ncmconverter.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OutputCommitterTest {

    @get:Rule
    val temp = TemporaryFolder()

    private var counter = 0

    private fun localFile(content: String, suffix: String = ".flac"): File {
        counter++
        return temp.newFile("local-$counter$suffix").apply { writeText(content) }
    }

    private fun plan(
        rel: String = "Album/Disc/song.flac",
        content: String = "new-audio",
        sidecarRel: String? = null,
        sidecarContent: String = "[00:00.00]new-lyric",
    ): CommitPlan = CommitPlan(
        outputRelPath = rel,
        localFile = localFile(content, if (rel.endsWith(".mp3")) ".mp3" else ".flac"),
        mimeType = FileNames.mimeTypeFor(rel, "flac"),
        sidecarRelPath = sidecarRel,
        sidecarFile = sidecarRel?.let { localFile(sidecarContent, ".lrc") },
    )

    private fun committer(sink: TreeSink, policy: ConflictPolicy) = OutputCommitter(sink, policy)

    // ---------------------------------------------------------------- overwrite

    @Test
    fun overwrite_protectsActualProviderNameAndCrossFormatLyrics() {
        val sink = FakeTreeSink(adjustCreatedName = { if (it == "a.flac") "b.flac" else null })
        val writer = committer(sink, ConflictPolicy.OVERWRITE)
        writer.commit(plan(rel = "a.flac", sidecarRel = "a.lrc", sidecarContent = "first"))
        val mp3 = writer.commit(plan(rel = "b.mp3", sidecarRel = "b.lrc")) as CommitOutcome.Committed
        assertEquals("b (1).mp3", mp3.outputRelativePath)
        assertEquals("b (1).lrc", mp3.sidecarRelativePath)
        assertEquals("first", sink.content("b.lrc"))
        val flac = writer.commit(plan(rel = "b.flac")) as CommitOutcome.Committed
        assertEquals("b (1).flac", flac.outputRelativePath)
        assertTrue(sink.overwritten.isEmpty())
    }

    @Test
    fun overwrite_existingAudio_isReplacedInPlaceWithoutRenaming() {
        val sink = FakeTreeSink(listOf("Album/Disc/song.flac", "Album/Disc/other.flac"))
        val outcome = committer(sink, ConflictPolicy.OVERWRITE).commit(plan(content = "new-audio"))
        val committed = outcome as CommitOutcome.Committed
        assertEquals("Album/Disc/song.flac", committed.outputRelativePath)
        assertEquals("song.flac", committed.outputDisplayName)
        assertEquals("content://fake/tree/Album/Disc/song.flac", committed.outputUri)
        assertNull(committed.sidecarRelativePath)
        assertNull(committed.sidecarFailureReason)
        assertEquals(1, sink.overwriteCalls)
        assertEquals(0, sink.createCalls)
        assertEquals(listOf("Album/Disc/song.flac"), sink.overwritten)
        assertEquals("new-audio", sink.content("Album/Disc/song.flac"))
        // No silently-renamed sibling was created, the other file is untouched.
        assertEquals(setOf("Album/Disc/song.flac", "Album/Disc/other.flac"), sink.existingNames)
        assertFalse(sink.files.containsKey("Album/Disc/other.flac"))
    }

    @Test
    fun overwrite_newAudio_isCreatedWithSameName() {
        val sink = FakeTreeSink(listOf("Album/Disc/other.flac"))
        val outcome = committer(sink, ConflictPolicy.OVERWRITE).commit(plan())
        val committed = outcome as CommitOutcome.Committed
        assertEquals("Album/Disc/song.flac", committed.outputRelativePath)
        assertEquals(0, sink.overwriteCalls)
        assertEquals(1, sink.createCalls)
        assertEquals("new-audio", sink.content("Album/Disc/song.flac"))
        assertTrue("Album/Disc/song.flac" in sink.existingNames)
        assertEquals("audio/flac", sink.createdMimeTypes["Album/Disc/song.flac"])
    }

    @Test
    fun overwrite_providerRefusesWt_failsExplicitlyAndNeverRenames() {
        val sink = FakeTreeSink(
            initialNames = listOf("Album/Disc/song.flac"),
            failOverwriteNames = mutableSetOf("Album/Disc/song.flac"),
        )
        val outcome = committer(sink, ConflictPolicy.OVERWRITE).commit(plan())
        val failed = outcome as CommitOutcome.Failed
        assertTrue(failed.reason.contains("无法覆盖"))
        assertTrue(failed.reason.contains("wt"))
        assertEquals(1, sink.overwriteCalls)
        assertEquals(0, sink.createCalls)
        assertTrue("must not create a renamed file", sink.created.isEmpty())
        assertEquals(setOf("Album/Disc/song.flac"), sink.existingNames)
        assertFalse(sink.files.containsKey("Album/Disc/song (1).flac"))
    }

    @Test
    fun overwrite_targetVanishedAfterEnumeration_fallsBackToCreate() {
        val sink = FakeTreeSink(
            initialNames = listOf("Album/Disc/song.flac"),
            overwriteMissingNames = mutableSetOf("Album/Disc/song.flac"),
        )
        val outcome = committer(sink, ConflictPolicy.OVERWRITE).commit(plan())
        val committed = outcome as CommitOutcome.Committed
        assertEquals("Album/Disc/song.flac", committed.outputRelativePath)
        assertEquals(1, sink.overwriteCalls)
        assertEquals(1, sink.createCalls)
        assertEquals("new-audio", sink.content("Album/Disc/song.flac"))
    }

    // ---------------------------------------------------------------- rename / skip

    @Test
    fun renamePolicy_targetStillExists_failsDefensivelyInsteadOfOverwriting() {
        val sink = FakeTreeSink(listOf("Album/Disc/song.flac"))
        val outcome = committer(sink, ConflictPolicy.RENAME).commit(plan())
        val failed = outcome as CommitOutcome.Failed
        assertTrue(failed.reason.contains("RENAME"))
        assertEquals(0, sink.createCalls)
        assertEquals(0, sink.overwriteCalls)
        assertTrue(sink.files.isEmpty())
    }

    @Test
    fun skipPolicy_targetExists_returnsSkippedWithoutWriting() {
        val sink = FakeTreeSink(listOf("Album/Disc/song.flac"))
        val outcome = committer(sink, ConflictPolicy.SKIP).commit(plan())
        val skipped = outcome as CommitOutcome.Skipped
        assertTrue(skipped.reason.contains("跳过"))
        assertEquals(0, sink.createCalls)
        assertEquals(0, sink.overwriteCalls)
        assertTrue(sink.files.isEmpty())
    }

    @Test
    fun skipPolicy_raceAutoRename_deletesCreatedDocumentAndSkips() {
        val sink = FakeTreeSink(
            adjustCreatedName = { "Album/Disc/song (1).flac" },
        )
        val outcome = committer(sink, ConflictPolicy.SKIP).commit(plan())
        assertTrue(outcome is CommitOutcome.Skipped)
        assertEquals(listOf("Album/Disc/song.flac"), sink.created)
        assertEquals(listOf("Album/Disc/song (1).flac"), sink.deleted)
        assertTrue(sink.files.isEmpty())
        assertTrue(sink.existingNames.isEmpty())
    }

    @Test
    fun renamePolicy_providerAutoRenames_actualNameReportedAndSidecarFollows() {
        val sink = FakeTreeSink(
            adjustCreatedName = { if (it.endsWith(".flac")) "Album/Disc/song (3).flac" else null },
        )
        val outcome = committer(sink, ConflictPolicy.RENAME).commit(plan(sidecarRel = "Album/Disc/song.lrc"))
        val committed = outcome as CommitOutcome.Committed
        assertEquals("Album/Disc/song (3).flac", committed.outputRelativePath)
        assertEquals("song (3).flac", committed.outputDisplayName)
        assertEquals("Album/Disc/song (3).lrc", committed.sidecarRelativePath)
        assertNull(committed.sidecarFailureReason)
        assertEquals("new-audio", sink.content("Album/Disc/song (3).flac"))
        assertEquals("[00:00.00]new-lyric", sink.content("Album/Disc/song (3).lrc"))
        assertTrue("Album/Disc/song (3).flac" in sink.existingNames)
        assertTrue("Album/Disc/song (3).lrc" in sink.existingNames)
        assertFalse("Album/Disc/song.lrc" in sink.existingNames)
    }

    // ---------------------------------------------------------------- sidecar

    @Test
    fun sidecar_isCreatedNextToAudioAndAddedToExistingNames() {
        val sink = FakeTreeSink()
        val outcome = committer(sink, ConflictPolicy.RENAME).commit(plan(sidecarRel = "Album/Disc/song.lrc"))
        val committed = outcome as CommitOutcome.Committed
        assertEquals("Album/Disc/song.flac", committed.outputRelativePath)
        assertEquals("Album/Disc/song.lrc", committed.sidecarRelativePath)
        assertNull(committed.sidecarFailureReason)
        assertEquals(2, sink.createCalls)
        assertEquals(setOf("Album/Disc/song.flac", "Album/Disc/song.lrc"), sink.existingNames)
        // Generic binary MIME preserves the exact .lrc name on real SAF providers.
        assertEquals("application/octet-stream", sink.createdMimeTypes["Album/Disc/song.lrc"])
        assertEquals("[00:00.00]new-lyric", sink.content("Album/Disc/song.lrc"))
    }

    @Test
    fun sidecarExisting_underRenameOrSkip_failsBeforeWritingAudio() {
        for (policy in listOf(ConflictPolicy.RENAME, ConflictPolicy.SKIP)) {
            val sink = FakeTreeSink(listOf("Album/Disc/song.lrc"))
            val outcome = committer(sink, policy).commit(plan(sidecarRel = "Album/Disc/song.lrc"))
            val failed = outcome as CommitOutcome.Failed
            assertTrue("policy=$policy reason=${failed.reason}", failed.reason.contains("歌词文件目标已存在"))
            assertEquals("policy=$policy must not write audio", 0, sink.createCalls)
            assertEquals(0, sink.overwriteCalls)
            assertTrue(sink.files.isEmpty())
        }
    }

    @Test
    fun sidecarExisting_underOverwrite_isOverwrittenWithAudio() {
        val sink = FakeTreeSink(listOf("Album/Disc/song.flac", "Album/Disc/song.lrc"))
        val outcome = committer(sink, ConflictPolicy.OVERWRITE).commit(plan(sidecarRel = "Album/Disc/song.lrc"))
        val committed = outcome as CommitOutcome.Committed
        assertEquals("Album/Disc/song.flac", committed.outputRelativePath)
        assertEquals("Album/Disc/song.lrc", committed.sidecarRelativePath)
        assertEquals(listOf("Album/Disc/song.flac", "Album/Disc/song.lrc"), sink.overwritten)
        assertEquals("new-audio", sink.content("Album/Disc/song.flac"))
        assertEquals("[00:00.00]new-lyric", sink.content("Album/Disc/song.lrc"))
        assertEquals(0, sink.createCalls)
    }

    @Test
    fun sidecarExisting_underOverwrite_butAudioIsNew_createsAudioAndOverwritesSidecar() {
        val sink = FakeTreeSink(listOf("Album/Disc/song.lrc"))
        val outcome = committer(sink, ConflictPolicy.OVERWRITE).commit(plan(sidecarRel = "Album/Disc/song.lrc"))
        val committed = outcome as CommitOutcome.Committed
        assertEquals("Album/Disc/song.flac", committed.outputRelativePath)
        assertEquals("Album/Disc/song.lrc", committed.sidecarRelativePath)
        assertEquals(1, sink.createCalls)
        assertEquals(listOf("Album/Disc/song.lrc"), sink.overwritten)
        assertEquals("new-audio", sink.content("Album/Disc/song.flac"))
    }

    @Test
    fun sidecarWriteFailure_keepsAudioAndReportsPartialReason() {
        val sink = FakeTreeSink(failCreateNames = mutableSetOf("Album/Disc/song.lrc"))
        val outcome = committer(sink, ConflictPolicy.RENAME).commit(plan(sidecarRel = "Album/Disc/song.lrc"))
        val committed = outcome as CommitOutcome.Committed
        assertEquals("Album/Disc/song.flac", committed.outputRelativePath)
        assertNull(committed.sidecarRelativePath)
        assertTrue(committed.sidecarFailureReason!!.contains("写入歌词失败"))
        assertEquals("new-audio", sink.content("Album/Disc/song.flac"))
        assertFalse(sink.files.containsKey("Album/Disc/song.lrc"))
        assertEquals(setOf("Album/Disc/song.flac"), sink.existingNames)
    }

    @Test
    fun sidecarProviderAutoRenamed_isDeletedAndReportedAsFailure() {
        val sink = FakeTreeSink(
            adjustCreatedName = { if (it.endsWith(".lrc")) "Album/Disc/song (1).lrc" else null },
        )
        val outcome = committer(sink, ConflictPolicy.RENAME).commit(plan(sidecarRel = "Album/Disc/song.lrc"))
        val committed = outcome as CommitOutcome.Committed
        assertEquals("Album/Disc/song.flac", committed.outputRelativePath)
        assertNull(committed.sidecarRelativePath)
        assertTrue(committed.sidecarFailureReason!!.contains("歌词文件名"))
        assertEquals(listOf("Album/Disc/song (1).lrc"), sink.deleted)
        assertFalse(sink.files.containsKey("Album/Disc/song (1).lrc"))
        assertEquals(setOf("Album/Disc/song.flac"), sink.existingNames)
    }

    // ---------------------------------------------------------------- validation

    @Test
    fun invalidAudioPaths_areRejectedBeforeAnyWrite() {
        for (bad in listOf("../escape.flac", "/abs/song.flac", "Album/../../escape.flac", "Album/", "Album//song.flac")) {
            val sink = FakeTreeSink(listOf("Album/Disc/song.flac"))
            val outcome = committer(sink, ConflictPolicy.RENAME).commit(plan(rel = bad))
            val failed = outcome as CommitOutcome.Failed
            assertTrue("path=$bad reason=${failed.reason}", failed.reason.contains("非法输出路径"))
            assertEquals(0, sink.createCalls + sink.overwriteCalls)
        }
    }

    @Test
    fun invalidSidecarPaths_areRejectedBeforeWritingAudio() {
        val sink = FakeTreeSink()
        val mismatched = committer(sink, ConflictPolicy.RENAME).commit(plan(sidecarRel = "Other/song.lrc"))
        assertTrue((mismatched as CommitOutcome.Failed).reason.contains("不一致"))

        val wrongExt = committer(sink, ConflictPolicy.RENAME).commit(plan(sidecarRel = "Album/Disc/song.txt"))
        assertTrue((wrongExt as CommitOutcome.Failed).reason.contains("不一致"))

        val traversal = committer(sink, ConflictPolicy.RENAME).commit(plan(sidecarRel = "Album/Disc/../song.lrc"))
        assertTrue((traversal as CommitOutcome.Failed).reason.contains("非法歌词路径"))

        val differentStem = committer(sink, ConflictPolicy.RENAME).commit(plan(sidecarRel = "Album/Disc/other.lrc"))
        assertTrue((differentStem as CommitOutcome.Failed).reason.contains("不一致"))

        assertEquals(0, sink.createCalls + sink.overwriteCalls)
        assertTrue(sink.files.isEmpty())
    }

    @Test
    fun inconsistentSidecarPlan_isRejected() {
        val sink = FakeTreeSink()
        val relOnly = plan(sidecarRel = "Album/Disc/song.lrc").copy(sidecarFile = null)
        val outcome = committer(sink, ConflictPolicy.RENAME).commit(relOnly)
        assertTrue((outcome as CommitOutcome.Failed).reason.contains("不完整"))

        val fileOnly = plan().copy(sidecarFile = localFile("[00:00.00]x", ".lrc"))
        val outcome2 = committer(sink, ConflictPolicy.RENAME).commit(fileOnly)
        assertTrue((outcome2 as CommitOutcome.Failed).reason.contains("不完整"))

        assertEquals(0, sink.createCalls + sink.overwriteCalls)
    }

    @Test
    fun missingLocalSidecarFile_isRejectedBeforeWritingAudio() {
        val sink = FakeTreeSink()
        val missing = File(temp.root, "does-not-exist.lrc")
        val outcome = committer(sink, ConflictPolicy.RENAME).commit(
            plan(sidecarRel = "Album/Disc/song.lrc").copy(sidecarFile = missing)
        )
        val failed = outcome as CommitOutcome.Failed
        assertTrue(failed.reason.contains("歌词本地文件不存在"))
        assertEquals(0, sink.createCalls + sink.overwriteCalls)
    }

    @Test
    fun overwriteSidecarFailure_keepsOverwrittenAudioAndReportsReason() {
        val sink = FakeTreeSink(
            initialNames = listOf("Album/Disc/song.flac", "Album/Disc/song.lrc"),
            failOverwriteNames = mutableSetOf("Album/Disc/song.lrc"),
        )
        val outcome = committer(sink, ConflictPolicy.OVERWRITE).commit(plan(sidecarRel = "Album/Disc/song.lrc"))
        val committed = outcome as CommitOutcome.Committed
        assertEquals("Album/Disc/song.flac", committed.outputRelativePath)
        assertNull(committed.sidecarRelativePath)
        assertTrue(committed.sidecarFailureReason!!.contains("写入歌词失败"))
        assertEquals("new-audio", sink.content("Album/Disc/song.flac"))
    }
}
