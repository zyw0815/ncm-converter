package com.ncmconverter.app

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ncmconverter.backend.ConflictPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class QueueInstrumentedTest {
    @Test
    fun defaultSettings_overwriteWithoutDeletingInputs() {
        val defaults = AppSettings()
        assertEquals(ConflictChoice.OVERWRITE, ConflictChoice.entries.first())
        assertEquals(ConflictPolicy.OVERWRITE, defaults.toBackendOptions().conflictPolicy)
        assertFalse(defaults.toBackendOptions().deleteSource)
    }

    @Test
    fun importingAgain_addsLyricsToTheSameRowWithoutReordering() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dir = Files.createTempDirectory(app.cacheDir.toPath(), "queue-test").toFile()
        try {
            val vm = withContext(Dispatchers.Main) { AppViewModel(app) }
            // Empty files exercise the metadata fallback without audio or network access.
            val a = File(dir, "A - Zebra.flac").apply { createNewFile() }
            val z = File(dir, "Z - Alpha.flac").apply { createNewFile() }
            val lyric = File(dir, "A - Zebra.lrc").apply { createNewFile() }
            suspend fun add(vararg files: File): List<QueueItem> {
                withContext(Dispatchers.Main) { vm.importFileUris(files.map { Uri.fromFile(it) }) }
                return withTimeout(15000) { vm.state.first { !it.importing }.queue }
            }
            val first = add(a, z)
            assertEquals(listOf(z.name, a.name), first.map { it.displayName })
            assertFalse(first.last().hasLocalLyrics)
            val next = add(a, lyric)
            assertEquals(first.map { it.id }, next.map { it.id })
            assertTrue(next.last().hasLocalLyrics)
        } finally {
            dir.deleteRecursively()
        }
    }
}
