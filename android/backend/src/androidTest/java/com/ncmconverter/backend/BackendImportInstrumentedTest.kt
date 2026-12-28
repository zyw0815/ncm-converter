package com.ncmconverter.backend

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class BackendImportInstrumentedTest {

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
        Fixtures.backendCacheDir(context).deleteRecursively()
    }

    @Test
    fun directAndTreeGrantsUseOneIdentityPerDocument() = runBlocking {
        TestDocumentsProvider.writeBytes(context, "A/Song.flac", byteArrayOf(1))
        TestDocumentsProvider.writeBytes(context, "B/Song.flac", byteArrayOf(2))
        val tree = backend.importTree(TestDocumentsProvider.treeUri())
        val direct = TestDocumentsProvider.documentUri("A/Song.flac")
        val result = backend.importFiles(listOf(direct, tree[0].uri, tree[1].uri))
        assertEquals(2, result.size)
        assertEquals(tree.map { it.id }, result.map { it.id })
        assertEquals(direct, result.first().uri)
    }

    @Test
    fun importTree_walksRecursivelyPairsLyricsAndFiltersUnsupportedFiles() = runBlocking {
        TestDocumentsProvider.writeBytes(context, "Root.flac", byteArrayOf(1, 2, 3, 4, 5))
        TestDocumentsProvider.writeText(context, "Root.lrc", "[00:00.00]root")
        TestDocumentsProvider.writeBytes(context, "A/B/C/deep.ncm", ByteArray(10) { 7 })
        TestDocumentsProvider.writeBytes(context, "Album/Other.mp3", ByteArray(20) { 1 })
        TestDocumentsProvider.writeText(context, "Album/Other.lrc", "[00:00.00]other")
        TestDocumentsProvider.writeBytes(context, "Album/Disc/夜曲.NCM", ByteArray(30) { 2 })
        TestDocumentsProvider.writeText(context, "Album/Disc/夜曲.lrc", "[00:00.00]yequ")
        TestDocumentsProvider.writeBytes(context, "Album/Disc/晴天.ncm", ByteArray(40) { 3 })
        TestDocumentsProvider.writeBytes(context, "Album/Disc/cover.jpg", ByteArray(5) { 4 })
        TestDocumentsProvider.writeText(context, "Album/Disc/notes.txt", "hello")
        TestDocumentsProvider.writeBytes(context, "Unicode/歌曲 - 歌手.flac", ByteArray(12) { 5 })
        TestDocumentsProvider.writeText(context, "Unicode/歌曲 - 歌手.LRC", "[00:00.00]u")
        TestDocumentsProvider.writeText(context, "Album/README", "x")

        val tracks = backend.importTree(TestDocumentsProvider.treeUri())

        assertEquals(
            listOf(
                "" to "Root.flac",
                "A/B/C" to "deep.ncm",
                "Album" to "Other.mp3",
                "Album/Disc" to "夜曲.NCM",
                "Album/Disc" to "晴天.ncm",
                "Unicode" to "歌曲 - 歌手.flac",
            ),
            tracks.map { it.relativeDir to it.displayName },
        )
        val byName = tracks.associateBy { it.displayName }
        assertEquals(5L, byName.getValue("Root.flac").sizeBytes)
        assertNotNull(byName.getValue("Root.flac").lyricUri)
        assertNull(byName.getValue("deep.ncm").lyricUri)
        assertNotNull(byName.getValue("Other.mp3").lyricUri)
        assertEquals(30L, byName.getValue("夜曲.NCM").sizeBytes)
        assertNotNull("夜曲.lrc should pair case-insensitively", byName.getValue("夜曲.NCM").lyricUri)
        assertNull(byName.getValue("晴天.ncm").lyricUri)
        assertNotNull(byName.getValue("歌曲 - 歌手.flac").lyricUri)

        val lrcUri = byName.getValue("夜曲.NCM").lyricUri!!
        val lrcText = context.contentResolver.openInputStream(lrcUri)!!.use { it.readBytes().toString(Charsets.UTF_8) }
        assertEquals("[00:00.00]yequ", lrcText)
        assertEquals("root/Album/Disc/夜曲.lrc", DocumentsContract.getDocumentId(lrcUri))

        assertEquals(tracks.size, tracks.map { it.id }.toSet().size)
        tracks.forEach {
            assertEquals(64, it.id.length)
            assertTrue(
                "track URI should be a provider document URI: ${it.uri}",
                it.uri.toString().startsWith("content://${TestDocumentsProvider.AUTHORITY}/"),
            )
        }
        // Import is metadata-only: nothing is copied into the backend cache.
        assertTrue(
            "import must not copy files to cache",
            Fixtures.backendCacheDir(context).listFiles().orEmpty().isEmpty(),
        )
    }

    @Test
    fun importFiles_filtersPairsSameDirectoryLyricsAndDeduplicates() = runBlocking {
        TestDocumentsProvider.writeBytes(context, "Inbox/Song.ncm", ByteArray(11) { 1 })
        TestDocumentsProvider.writeText(context, "Inbox/Song.lrc", "[00:00.00]inbox")
        TestDocumentsProvider.writeBytes(context, "Inbox/cover.jpg", ByteArray(4) { 2 })
        TestDocumentsProvider.writeBytes(context, "Inbox/Other.mp3", ByteArray(22) { 3 })
        TestDocumentsProvider.writeText(context, "Elsewhere/Song.lrc", "[00:00.00]elsewhere")

        val tracks = backend.importFiles(
            listOf(
                TestDocumentsProvider.documentUri("Inbox/Song.ncm"),
                TestDocumentsProvider.documentUri("Inbox/Song.ncm"),
                TestDocumentsProvider.documentUri("Inbox/cover.jpg"),
                TestDocumentsProvider.documentUri("Inbox/Other.mp3"),
                TestDocumentsProvider.documentUri("Elsewhere/Song.lrc"),
                TestDocumentsProvider.documentUri("Inbox/Song.lrc"),
            )
        )
        assertEquals(listOf("Song.ncm", "Other.mp3"), tracks.map { it.displayName })
        assertEquals("", tracks[0].relativeDir)
        assertEquals(11L, tracks[0].sizeBytes)
        assertEquals(22L, tracks[1].sizeBytes)
        assertNotNull(tracks[0].lyricUri)
        assertEquals(
            "lyrics must come from the audio's own directory",
            "root/Inbox/Song.lrc",
            DocumentsContract.getDocumentId(tracks[0].lyricUri!!),
        )
        assertNull(tracks[1].lyricUri)
        assertEquals(tracks.size, tracks.map { it.id }.toSet().size)

        // file:// URIs are accepted too (name and size come from the path / AFD).
        val ncmFile = File(work, "Local.ncm").apply { writeBytes(ByteArray(17) { 9 }) }
        val lrcFile = File(work, "Local.lrc").apply { writeText("[00:00.00]local") }
        val txtFile = File(work, "notes.txt").apply { writeText("x") }
        val localTracks = backend.importFiles(
            listOf(Uri.fromFile(ncmFile), Uri.fromFile(lrcFile), Uri.fromFile(txtFile))
        )
        assertEquals(1, localTracks.size)
        assertEquals("Local.ncm", localTracks[0].displayName)
        assertEquals(17L, localTracks[0].sizeBytes)
        assertNotNull(localTracks[0].lyricUri)

        // Unreadable or unsupported grants are ignored instead of producing broken tracks.
        val ignored = backend.importFiles(
            listOf(
                Uri.parse("content://com.ncmconverter.backend.missing.provider/document/x.ncm"),
                Uri.parse("file:///does/not/exist/anywhere.ncm"),
                TestDocumentsProvider.documentUri("Inbox/cover.jpg"),
            )
        )
        assertTrue("ignored should be empty: $ignored", ignored.isEmpty())
        assertTrue(Fixtures.backendCacheDir(context).listFiles().orEmpty().isEmpty())
    }

    @Test
    fun importTree_yieldsToTheMainLooper() = runBlocking {
        TestDocumentsProvider.writeText(context, "sample.mp3", "sample")
        withContext(Dispatchers.Main) {
            var handled = false
            Handler(Looper.getMainLooper()).post { handled = true }
            val tracks = backend.importTree(TestDocumentsProvider.treeUri())
            assertEquals(1, tracks.size)
            assertTrue("importTree blocked the main looper", handled)
        }
    }

    @Test
    fun importFiles_matchesFileUrisInTheSameDirectory() = runBlocking {
        val other = TestDocumentsProvider.writeText(context, "A/song.lrc", "A")
        val mine = TestDocumentsProvider.writeText(context, "B/song.lrc", "B")
        val song = TestDocumentsProvider.writeText(context, "B/song.mp3", "sample")
        val track = backend.importFiles(listOf(song, mine, other).map { Uri.fromFile(it) }).single()
        assertEquals(Uri.fromFile(mine), track.lyricUri)
        assertNull(backend.importFiles(listOf(song, other).map { Uri.fromFile(it) }).single().lyricUri)
    }

    @Test
    fun importTree_invalidUriReturnsEmptyWithoutThrowing() = runBlocking {
        val invalid = backend.importTree(Uri.parse("content://com.ncmconverter.backend.invalid/not-a-tree"))
        assertTrue(invalid.isEmpty())
    }

    @Test
    fun importTree_plainDocumentUriIsAcceptedAsFolder() = runBlocking {
        TestDocumentsProvider.writeBytes(context, "Folder/A.ncm", ByteArray(6) { 1 })
        TestDocumentsProvider.writeText(context, "Folder/A.lrc", "[00:00.00]a")
        val folderUri = TestDocumentsProvider.documentUri("Folder")
        val tracks = backend.importTree(folderUri)
        assertEquals(1, tracks.size)
        assertEquals("A.ncm", tracks[0].displayName)
        assertEquals("", tracks[0].relativeDir)
        assertNotNull(tracks[0].lyricUri)
    }
}
