package com.ncmconverter.backend

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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

@RunWith(AndroidJUnit4::class)
class BackendPreviewInstrumentedTest {

    private lateinit var context: Context
    private lateinit var work: File
    private lateinit var backend: NcmBackend

    @Before
    fun setUp() {
        context = Fixtures.context()
        work = Fixtures.newWorkDir(context)
        Fixtures.backendCacheDir(context).deleteRecursively()
        backend = Fixtures.backend()
    }

    @After
    fun tearDown() {
        Fixtures.backendCacheDir(context).deleteRecursively()
    }

    @Test
    fun ncmPreview_returnsTagsAndDownscaledCoverFromHeaderPrefixOnly() = runBlocking {
        val ncm = Fixtures.decodeAsset(context, Fixtures.NCM_FLAC, File(work, "song_flac.ncm"))
        val preview = backend.preview(Fixtures.trackFor(ncm, "flac"))
        assertEquals("flac", preview.format)
        assertEquals("flac", preview.trackId)
        assertEquals(Fixtures.FLAC_TITLE, preview.title)
        assertEquals("周杰伦", preview.artists.first())
        assertTrue("artists=${preview.artists}", preview.artists.contains("方文山"))
        assertEquals(Fixtures.FLAC_ALBUM, preview.album)
        val cover = preview.cover
        assertNotNull(cover)
        assertTrue("cover too small: ${cover!!.size}", cover.size > 100)
        assertEquals(0xFF, cover[0].toInt() and 0xFF)
        assertEquals(0xD8, cover[1].toInt() and 0xFF)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(cover, 0, cover.size, bounds)
        assertTrue("cover width ${bounds.outWidth}", bounds.outWidth in 1..512)
        assertTrue("cover height ${bounds.outHeight}", bounds.outHeight in 1..512)
        Fixtures.assertNoLeftoverJobs(context)
    }

    @Test
    fun ncmPreview_mp3Fixture() = runBlocking {
        val ncm = Fixtures.decodeAsset(context, Fixtures.NCM_MP3, File(work, "song_mp3.ncm"))
        val preview = backend.preview(Fixtures.trackFor(ncm, "mp3"))
        assertEquals("mp3", preview.format)
        assertEquals(Fixtures.MP3_TITLE, preview.title)
        assertEquals(listOf("周杰伦"), preview.artists)
        assertEquals(Fixtures.MP3_ALBUM, preview.album)
        assertNotNull(preview.cover)
        Fixtures.assertNoLeftoverJobs(context)
    }

    @Test
    fun truncatedNcm_fallsBackToFileNameInsteadOfThrowing() = runBlocking {
        val full = Fixtures.bytesOfAsset(context, Fixtures.NCM_FLAC)
        val truncated = File(work, "broken_track.ncm").apply { writeBytes(full.copyOf(120)) }
        val preview = backend.preview(Fixtures.trackFor(truncated, "trunc"))
        assertEquals("trunc", preview.trackId)
        assertEquals("broken_track", preview.title)
        assertEquals("?", preview.format)
        assertTrue(preview.artists.isEmpty())
        assertEquals("", preview.album)
        assertNull(preview.cover)
        Fixtures.assertNoLeftoverJobs(context)
    }

    @Test
    fun nonNcmWithNcmExtension_fallsBackToFileName() = runBlocking {
        val bogus = File(work, "not_really.ncm").apply { writeBytes(ByteArray(300) { 0x41 }) }
        val preview = backend.preview(Fixtures.trackFor(bogus, "bogus"))
        assertEquals("not_really", preview.title)
        assertEquals("?", preview.format)
        assertNull(preview.cover)
        Fixtures.assertNoLeftoverJobs(context)
    }

    @Test
    fun unreadableUri_neverThrows() = runBlocking {
        val missing = SourceTrack(
            id = "missing",
            uri = Uri.parse("content://com.ncmconverter.backend.nonexistent.provider/document/foo%2Fbar.ncm"),
            displayName = "missing_song.ncm",
            sizeBytes = -1L,
        )
        val preview = backend.preview(missing)
        assertEquals("missing", preview.trackId)
        assertEquals("missing_song", preview.title)
        assertEquals("?", preview.format)
        assertNull(preview.cover)
    }

    @Test
    fun queuePreview_sortsUntaggedFilesBySongWithoutChangingDisplayName() = runBlocking {
        val titles = listOf("A - Zebra", "Z - Alpha - Live")
        val previews = titles.map { name ->
            val file = Fixtures.decodeAsset(context, Fixtures.SRC_FLAC, File(work, "$name.flac"))
            backend.queuePreview(Fixtures.trackFor(file, name))
        }
        assertEquals(titles, previews.map { it.title })
        assertEquals(listOf("Zebra", "Alpha - Live"), previews.map { it.sortTitle })
        assertEquals(listOf(1, 0), backend.sortTitleIndices(previews.map { it.sortTitle }))
    }

    @Test
    fun queueCover_isBoundedEvenForLargeArtwork() {
        val image = android.graphics.Bitmap.createBitmap(1024, 768, android.graphics.Bitmap.Config.ARGB_8888)
        val bytes = java.io.ByteArrayOutputStream()
        image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bytes)
        image.recycle()
        val cover = CoverProcessor(maxDimension = 256).process(bytes.toByteArray())!!
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(cover, 0, cover.size, bounds)
        assertEquals(256, bounds.outWidth)
        assertEquals(192, bounds.outHeight)
    }

    @Test
    fun mp3AndFlacPreview_useMediaMetadataRetrieverOrFallback() = runBlocking {
        val flac = Fixtures.decodeAsset(context, Fixtures.SRC_FLAC, File(work, "src.flac"))
        val mp3 = Fixtures.decodeAsset(context, Fixtures.SRC_MP3, File(work, "src.mp3"))

        val flacPreview = backend.preview(Fixtures.trackFor(flac, "src-flac"))
        assertEquals("flac", flacPreview.format)
        assertEquals("src", flacPreview.title)
        assertTrue(flacPreview.artists.isEmpty())
        assertEquals("", flacPreview.album)

        val mp3Preview = backend.preview(Fixtures.trackFor(mp3, "src-mp3"))
        assertEquals("mp3", mp3Preview.format)
        assertEquals("src", mp3Preview.title)
        assertTrue(mp3Preview.artists.isEmpty())
        assertEquals("", mp3Preview.album)
    }

    @Test
    fun mp3AndFlacPreview_readTagsAndCoverFromConvertedOutputs() = runBlocking {
        val bridge = ChaquopyBridge(context)
        val ncmFlac = Fixtures.decodeAsset(context, Fixtures.NCM_FLAC, File(work, "song_flac.ncm"))
        val ncmMp3 = Fixtures.decodeAsset(context, Fixtures.NCM_MP3, File(work, "song_mp3.ncm"))

        val outFlac = convertLocally(bridge, ncmFlac, File(work, "out-flac"))
        val outMp3 = convertLocally(bridge, ncmMp3, File(work, "out-mp3"))
        assertTrue(outFlac.name.endsWith(".flac"))
        assertTrue(outMp3.name.endsWith(".mp3"))

        val flacPreview = backend.preview(Fixtures.trackFor(outFlac, "out-flac"))
        assertEquals("flac", flacPreview.format)
        assertEquals(Fixtures.FLAC_TITLE, flacPreview.title)
        assertEquals(Fixtures.FLAC_ALBUM, flacPreview.album)
        // MediaMetadataRetriever on API 36 returns only one of the multiple Vorbis ARTIST values
        // (observed: 方文山), so only require that the value is one of the track's artists.
        assertTrue("artists=${flacPreview.artists}", flacPreview.artists.isNotEmpty())
        assertTrue(
            "artists=${flacPreview.artists}",
            flacPreview.artists.all { it.contains("周杰伦") || it.contains("方文山") },
        )
        assertNotNull("FLAC output should carry embedded cover art", flacPreview.cover)

        val mp3Preview = backend.preview(Fixtures.trackFor(outMp3, "out-mp3"))
        assertEquals("mp3", mp3Preview.format)
        assertEquals(Fixtures.MP3_TITLE, mp3Preview.title)
        assertEquals(Fixtures.MP3_ALBUM, mp3Preview.album)
        assertTrue("artists=${mp3Preview.artists}", mp3Preview.artists.any { it.contains("周杰伦") })
        assertNotNull("MP3 output should carry embedded cover art", mp3Preview.cover)
        Fixtures.assertNoLeftoverJobs(context)
    }

    @Test
    fun backend_isSingletonAndPythonIsStarted() = runBlocking {
        assertTrue(backend === NcmBackend.getInstance(context))
        val ncm = Fixtures.decodeAsset(context, Fixtures.NCM_FLAC, File(work, "song_flac.ncm"))
        backend.preview(Fixtures.trackFor(ncm, "flac"))
        assertTrue(com.chaquo.python.Python.isStarted())
    }

    private fun convertLocally(bridge: ChaquopyBridge, ncm: File, outDir: File): File {
        outDir.mkdirs()
        val requestJson = BridgeProtocol.buildRequestJson(
            sourcePath = ncm.absolutePath,
            outDir = outDir.absolutePath,
            template = "{歌手} - {标题}",
            conflict = "rename",
            baseRelDir = "",
            existingNames = emptyList(),
            embedLyrics = false,
            lyricsMode = "embed",
        )
        val response = JSONObject(bridge.convert(requestJson))
        assertEquals("ok", response.getString("status"))
        val file = File(response.getString("outputPath"))
        assertTrue("output missing: $file", file.isFile)
        assertFalse(response.getString("outputRelPath").isBlank())
        return file
    }
}
