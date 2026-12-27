package com.ncmconverter.backend

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.chaquo.python.Python
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Exercises the real Python bridge through Chaquopy on a device/emulator:
 * the `preview_ncm` need_more loop, `convert` with rename/skip/overwrite/sidecar, and the
 * failed/skipped mappings. No network access is involved (embedLyrics is disabled or a local
 * `.lrc` is next to the NCM).
 */
@RunWith(AndroidJUnit4::class)
class BridgeInstrumentedTest {

    private lateinit var context: Context
    private lateinit var work: File
    private lateinit var bridge: ChaquopyBridge

    @Before
    fun setUp() {
        context = Fixtures.context()
        work = Fixtures.newWorkDir(context)
        Fixtures.backendCacheDir(context).deleteRecursively()
        bridge = ChaquopyBridge(context)
    }

    @After
    fun tearDown() {
        Fixtures.backendCacheDir(context).deleteRecursively()
    }

    private fun newOutDir(name: String): File = File(work, name).apply { mkdirs() }

    private fun request(
        source: File,
        outDir: File,
        template: String = "{标题}",
        conflict: String = "rename",
        baseRelDir: String = "",
        existingNames: List<String> = emptyList(),
        embedLyrics: Boolean = false,
        lyricsMode: String = "embed",
    ): String = BridgeProtocol.buildRequestJson(
        sourcePath = source.absolutePath,
        outDir = outDir.absolutePath,
        template = template,
        conflict = conflict,
        baseRelDir = baseRelDir,
        existingNames = existingNames,
        embedLyrics = embedLyrics,
        lyricsMode = lyricsMode,
    )

    @Test
    fun previewNeedMore_convergesOverMultipleIterations() {
        val allBytes = Fixtures.bytesOfAsset(context, Fixtures.NCM_FLAC)
        val prefix = File(work, "prefix.ncm")
        val coverOut = File(work, "cover.bin")
        var size = 8
        var needMoreCount = 0
        var result: BridgePreviewResult? = null
        while (needMoreCount < 100) {
            prefix.writeBytes(allBytes.copyOf(size))
            val parsed = BridgeProtocol.parsePreview(bridge.previewNcm(prefix.absolutePath, coverOut.absolutePath))
            result = parsed
            if (parsed is BridgePreviewResult.NeedMore) {
                needMoreCount++
                assertTrue(
                    "required=${parsed.required} must be larger than the supplied prefix ($size)",
                    parsed.required > size,
                )
                assertTrue("required=${parsed.required} exceeds file size ${allBytes.size}", parsed.required <= allBytes.size)
                size = parsed.required.toInt()
            } else {
                break
            }
        }
        assertTrue("expected several need_more rounds, saw $needMoreCount", needMoreCount >= 2)
        result as BridgePreviewResult.Ok
        assertEquals(Fixtures.FLAC_TITLE, result.title)
        assertEquals("flac", result.format)
        assertTrue(result.artists.contains("周杰伦"))
        assertTrue("coverPath should be set", result.coverPath.isNotEmpty())
        assertTrue(File(result.coverPath).isFile)
        assertTrue("Python should now be started", Python.isStarted())
    }

    @Test
    fun convert_ncmToSidecarFlac_withRenameSkipAndOverwrite() {
        val ncm = Fixtures.decodeAsset(context, Fixtures.NCM_FLAC, File(work, "song_flac.ncm"))
        File(ncm.parentFile, "song_flac.lrc").writeText(Fixtures.LRC_TEXT)
        val outDir = newOutDir("out")

        // rename: existing "夜曲.flac" -> "夜曲 (1).flac" + "夜曲 (1).lrc"
        val renamed = JSONObject(
            bridge.convert(
                request(
                    ncm, outDir,
                    conflict = "rename",
                    existingNames = listOf("夜曲.flac", "夜曲.lrc"),
                    embedLyrics = true,
                    lyricsMode = "sidecar",
                )
            )
        )
        assertEquals("ok", renamed.getString("status"))
        assertEquals("夜曲 (1).flac", renamed.getString("outputRelPath"))
        assertEquals("夜曲 (1).lrc", renamed.getString("sidecarRelPath"))
        assertEquals(Fixtures.FLAC_TITLE, renamed.getString("title"))
        assertTrue(renamed.getString("artist").contains("周杰伦"))
        val renamedAudio = File(renamed.getString("outputPath"))
        val renamedLrc = File(renamed.getString("sidecarPath"))
        assertTrue(renamedAudio.isFile)
        assertTrue(renamedLrc.isFile)
        assertEquals(Fixtures.LRC_SIDECAR_TEXT, renamedLrc.readText())
        assertEquals("fLaC", String(renamedAudio.readBytes().copyOf(4), Charsets.US_ASCII))
        assertTrue("reason should mention lyrics: ${renamed.getString("reason")}", renamed.getString("reason").contains("歌词"))

        // skip: existing target -> skipped, no output fields
        val skipped = JSONObject(
            bridge.convert(
                request(
                    ncm, outDir,
                    conflict = "skip",
                    existingNames = listOf("夜曲.flac"),
                    embedLyrics = false,
                )
            )
        )
        assertEquals("skipped", skipped.getString("status"))
        assertEquals("", skipped.getString("outputPath"))
        assertEquals("", skipped.getString("outputRelPath"))
        assertTrue(skipped.isNull("sidecarPath"))
        assertTrue(skipped.isNull("sidecarRelPath"))
        assertTrue(skipped.getString("reason").contains("跳过"))

        // overwrite: target kept, sidecar overwritten alongside
        File(outDir, "夜曲.lrc").writeText("old lyrics")
        val overwritten = JSONObject(
            bridge.convert(
                request(
                    ncm, outDir,
                    conflict = "overwrite",
                    existingNames = listOf("夜曲.flac", "夜曲.lrc"),
                    embedLyrics = true,
                    lyricsMode = "sidecar",
                )
            )
        )
        assertEquals("ok", overwritten.getString("status"))
        assertEquals("夜曲.flac", overwritten.getString("outputRelPath"))
        assertEquals("夜曲.lrc", overwritten.getString("sidecarRelPath"))
        assertEquals(Fixtures.LRC_SIDECAR_TEXT, File(overwritten.getString("sidecarPath")).readText())
        assertTrue(File(overwritten.getString("outputPath")).isFile)
    }

    @Test
    fun convert_mp3NcmProducesMp3() {
        val ncm = Fixtures.decodeAsset(context, Fixtures.NCM_MP3, File(work, "song_mp3.ncm"))
        val outDir = newOutDir("out-mp3")
        val response = JSONObject(
            bridge.convert(request(ncm, outDir, template = "{标题}", embedLyrics = false))
        )
        assertEquals("ok", response.getString("status"))
        assertEquals("mp3", response.getString("fmt"))
        assertEquals("晴天.mp3", response.getString("outputRelPath"))
        val audio = File(response.getString("outputPath"))
        assertTrue(audio.isFile)
        assertTrue("mp3 output should have ID3 or an MPEG frame sync", audio.length() > 200)
        assertEquals("晴天", response.getString("title"))
        assertEquals("周杰伦", response.getString("artist"))
        assertEquals("叶惠美", response.getString("album"))
    }

    @Test
    fun convert_corruptNcmFails_andNonNcmIsSkipped_withoutThrowing() {
        val outDir = newOutDir("out-bad")

        val corrupt = File(work, "corrupt.ncm").apply { writeBytes("CTENFDAM".toByteArray(Charsets.US_ASCII) + ByteArray(64)) }
        val failed = JSONObject(bridge.convert(request(corrupt, outDir, embedLyrics = false)))
        assertEquals("failed", failed.getString("status"))
        assertTrue("reason=${failed.getString("reason")}", failed.getString("reason").isNotEmpty())
        assertEquals("", failed.getString("outputPath"))
        assertEquals("", failed.getString("outputRelPath"))
        assertTrue(failed.isNull("sidecarPath"))
        assertTrue(outDir.listFiles().orEmpty().isEmpty())

        val plain = File(work, "plain.ncm").apply { writeText("definitely not an NCM file") }
        val skipped = JSONObject(bridge.convert(request(plain, outDir, embedLyrics = false)))
        assertEquals("skipped", skipped.getString("status"))
        assertEquals("", skipped.getString("outputPath"))
        assertTrue(skipped.getString("reason").contains("非 NCM"))
        assertNotNull(skipped.getString("reason"))
    }
}
