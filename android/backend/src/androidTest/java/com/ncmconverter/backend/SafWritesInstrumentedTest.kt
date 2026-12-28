package com.ncmconverter.backend

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class SafWritesInstrumentedTest {
    private val context get() = Fixtures.context()
    private val provider = TestDocumentsProvider
    private val backupDir get() = File(context.noBackupFilesDir, "write-tests")
    private fun sink() = SafTreeSink.open(context.contentResolver, provider.treeUri(), backupDir)

    private fun write(target: TreeSink, policy: ConflictPolicy = ConflictPolicy.OVERWRITE): CommitOutcome {
        val staged = File(context.cacheDir, "staged").apply { writeText("new") }
        return OutputCommitter(target, policy).commit(CommitPlan("song.mp3", staged, "audio/mpeg"))
    }

    @Before
    fun reset() = provider.reset(context)

    @Test
    fun overwrite_writeFailureRestoresTheOriginal() {
        val original = provider.writeText(context, "song.mp3", "original")
        provider.failAfterOpenModes = setOf("wt")
        val outcome = write(sink())
        assertTrue("result=$outcome", outcome is CommitOutcome.Failed)
        assertTrue("original lost: $outcome", original.isFile)
        assertEquals("original", original.readText())
        assertTrue(backupDir.list().isNullOrEmpty())
    }

    @Test
    fun overwrite_permanentWriteFailureRetainsARecoveryCopy() {
        provider.writeText(context, "song.mp3", "original")
        provider.failAfterOpenModes = setOf("wt", "rwt")
        val outcome = write(sink())
        val backup = provider.rootDir(context).listFiles()!!.single { it.extension == "bak" }
        assertTrue("result=$outcome", outcome is CommitOutcome.Failed && backup.name in outcome.reason)
        assertEquals("original", backup.readText())
        assertTrue(backupDir.list().isNullOrEmpty())
    }

    @Test
    fun overwrite_rejectsInputDocumentEvenWithADifferentUriGrant() {
        val original = provider.writeText(context, "song.mp3", "source")
        val tree = SafTreeSink.open(
            context.contentResolver, provider.treeUri(), backupDir, listOf(provider.documentUri("song.mp3"))
        )
        val outcome = write(tree)
        assertTrue("result=$outcome", outcome is CommitOutcome.Failed && "源文件" in outcome.reason)
        assertEquals("source", original.readText())
    }

    @Test
    fun overwrite_successDoesNotLeaveBackups() {
        val original = provider.writeText(context, "song.mp3", "original")
        assertTrue(write(sink()) is CommitOutcome.Committed)
        assertEquals("new", original.readText())
        assertTrue(backupDir.list().isNullOrEmpty())
    }

    @Test
    fun overwrite_refusedOpenNeverRenamesOrDeletesTheOriginal() {
        val original = provider.writeText(context, "song.mp3", "original")
        provider.rejectWt = true
        assertTrue(write(sink()) is CommitOutcome.Failed)
        assertEquals("original", original.readText())
        assertEquals(listOf("song.mp3"), provider.rootDir(context).list()?.toList())
    }

    @Test
    fun skip_failedCleanupReportsTheLeftoverCopy() {
        val target = sink()
        val original = provider.writeText(context, "song.mp3", "original")
        provider.rejectDelete = true
        val outcome = write(target, ConflictPolicy.SKIP)
        assertTrue("result=$outcome", outcome is CommitOutcome.Failed && "song (1).mp3" in outcome.reason)
        assertEquals("original", original.readText())
        assertEquals("new", provider.fileFor(context, "song (1).mp3").readText())
    }

    @Test
    fun overwrite_recreatesTargetDeletedAfterEnumeration() {
        val original = provider.writeText(context, "song.mp3", "original")
        val target = sink()
        assertTrue(original.delete())
        val outcome = write(target)
        assertTrue("result=$outcome", outcome is CommitOutcome.Committed)
        assertEquals("new", original.readText())
        assertEquals(setOf("song.mp3"), target.existingNames)
    }
}
