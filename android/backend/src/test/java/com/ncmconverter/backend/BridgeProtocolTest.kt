package com.ncmconverter.backend

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeProtocolTest {

    @Test
    fun buildRequestJson_emitsExactlyTheContractFields() {
        val json = BridgeProtocol.buildRequestJson(
            sourcePath = "/cache/job/input/Song.ncm",
            outDir = "/cache/job/output",
            template = "{歌手} - {标题}",
            conflict = "rename",
            baseRelDir = "Album/Disc",
            existingNames = listOf("Album/Disc/Old.flac", "Album/Disc/song.lrc", "song.flac"),
            embedLyrics = true,
            lyricsMode = "sidecar",
        )
        val request = JSONObject(json)
        val expectedKeys = setOf(
            "sourcePath", "outDir", "template", "conflict",
            "baseRelDir", "existingNames", "embedLyrics", "lyricsMode",
        )
        assertEquals(expectedKeys, request.keys().asSequence().toSet())
        assertEquals("/cache/job/input/Song.ncm", request.getString("sourcePath"))
        assertEquals("/cache/job/output", request.getString("outDir"))
        assertEquals("{歌手} - {标题}", request.getString("template"))
        assertEquals("rename", request.getString("conflict"))
        assertEquals("Album/Disc", request.getString("baseRelDir"))
        assertEquals(true, request.getBoolean("embedLyrics"))
        assertEquals("sidecar", request.getString("lyricsMode"))
        // Sorted for deterministic wire payloads.
        assertEquals(
            listOf("Album/Disc/Old.flac", "Album/Disc/song.lrc", "song.flac"),
            (request.get("existingNames") as JSONArray).let { array ->
                (0 until array.length()).map { array.getString(it) }
            },
        )
    }

    @Test
    fun buildRequestJson_supportsEmptyNamesAndDisabledLyrics() {
        val request = JSONObject(
            BridgeProtocol.buildRequestJson(
                sourcePath = "/in/a.ncm",
                outDir = "/out",
                template = "{标题}",
                conflict = "skip",
                baseRelDir = "",
                existingNames = emptyList(),
                embedLyrics = false,
                lyricsMode = "embed",
            )
        )
        assertEquals(0, request.getJSONArray("existingNames").length())
        assertFalse(request.getBoolean("embedLyrics"))
        assertEquals("skip", request.getString("conflict"))
        assertEquals("", request.getString("baseRelDir"))
    }

    @Test
    fun enumBridgeValues_matchPythonContract() {
        assertEquals("overwrite", ConflictPolicy.OVERWRITE.bridgeValue)
        assertEquals("rename", ConflictPolicy.RENAME.bridgeValue)
        assertEquals("skip", ConflictPolicy.SKIP.bridgeValue)
        assertEquals("embed", LyricsMode.EMBED.bridgeValue)
        assertEquals("sidecar", LyricsMode.SIDECAR.bridgeValue)
    }

    @Test
    fun trackStatusFromBridge_mapsKnownValuesOnly() {
        assertEquals(TrackStatus.OK, TrackStatus.fromBridge("ok"))
        assertEquals(TrackStatus.PARTIAL, TrackStatus.fromBridge("partial"))
        assertEquals(TrackStatus.SKIPPED, TrackStatus.fromBridge("skipped"))
        assertEquals(TrackStatus.FAILED, TrackStatus.fromBridge("failed"))
        assertEquals(TrackStatus.OK, TrackStatus.fromBridge(" OK "))
        assertNull(TrackStatus.fromBridge("weird"))
        assertNull(TrackStatus.fromBridge(""))
    }

    @Test
    fun parseConvert_okResponse() {
        val json = """
            {"status":"ok","reason":"已嵌入歌词","title":"夜曲","artist":"周杰伦, 方文山",
             "album":"十一月的萧邦","fmt":"flac","special":false,"passthrough":false,
             "outputPath":"/cache/out/Album/Disc/周杰伦 - 夜曲.flac",
             "outputRelPath":"Album/Disc/周杰伦 - 夜曲.flac",
             "sidecarPath":"/cache/out/Album/Disc/周杰伦 - 夜曲.lrc",
             "sidecarRelPath":"Album/Disc/周杰伦 - 夜曲.lrc"}
        """.trimIndent()
        val response = BridgeProtocol.parseConvert(json)
        assertNotNull(response)
        response!!
        assertEquals(TrackStatus.OK, response.status)
        assertEquals("ok", response.rawStatus)
        assertEquals("已嵌入歌词", response.reason)
        assertEquals("夜曲", response.title)
        assertEquals("周杰伦, 方文山", response.artist)
        assertEquals("十一月的萧邦", response.album)
        assertEquals("flac", response.format)
        assertFalse(response.special)
        assertFalse(response.passthrough)
        assertEquals("/cache/out/Album/Disc/周杰伦 - 夜曲.flac", response.outputPath)
        assertEquals("Album/Disc/周杰伦 - 夜曲.flac", response.outputRelPath)
        assertEquals("/cache/out/Album/Disc/周杰伦 - 夜曲.lrc", response.sidecarPath)
        assertEquals("Album/Disc/周杰伦 - 夜曲.lrc", response.sidecarRelPath)
    }

    @Test
    fun parseConvert_skippedAndFailedResponsesHaveNoOutput() {
        val skipped = BridgeProtocol.parseConvert(
            """{"status":"skipped","reason":"目标已存在，按设置跳过","outputPath":"","outputRelPath":"","sidecarPath":null,"sidecarRelPath":null}"""
        )!!
        assertEquals(TrackStatus.SKIPPED, skipped.status)
        assertNull(skipped.outputPath)
        assertNull(skipped.outputRelPath)
        assertNull(skipped.sidecarPath)
        assertNull(skipped.sidecarRelPath)

        val failed = BridgeProtocol.parseConvert("""{"status":"failed","reason":"文件损坏或格式异常：bad"}""")!!
        assertEquals(TrackStatus.FAILED, failed.status)
        assertEquals("文件损坏或格式异常：bad", failed.reason)
        assertNull(failed.outputPath)
        assertEquals("", failed.title)
        assertFalse(failed.special)
    }

    @Test
    fun parseConvert_partialAndSpecialAndPassthroughFlags() {
        val response = BridgeProtocol.parseConvert(
            """{"status":"partial","reason":"标签写入失败：x","fmt":"m4a","special":true,"passthrough":true,
                "outputPath":"/o/a.m4a","outputRelPath":"a.m4a"}"""
        )!!
        assertEquals(TrackStatus.PARTIAL, response.status)
        assertEquals("标签写入失败：x", response.reason)
        assertEquals("m4a", response.format)
        assertTrue(response.special)
        assertTrue(response.passthrough)
        assertNull(response.sidecarPath)
    }

    @Test
    fun parseConvert_unknownStatusBecomesFailedWithReason() {
        val unknown = BridgeProtocol.parseConvert("""{"status":"bogus","reason":"oops"}""")!!
        assertEquals(TrackStatus.FAILED, unknown.status)
        assertEquals("bogus", unknown.rawStatus)
        assertTrue(unknown.reason.contains("oops"))
        assertTrue(unknown.reason.contains("bogus"))

        val missing = BridgeProtocol.parseConvert("""{"reason":"oops"}""")!!
        assertEquals(TrackStatus.FAILED, missing.status)
        assertTrue(missing.reason.contains("缺少 status"))
    }

    @Test
    fun parseConvert_malformedJsonReturnsNull() {
        assertNull(BridgeProtocol.parseConvert("not json"))
        assertNull(BridgeProtocol.parseConvert("[]"))
        assertNull(BridgeProtocol.parseConvert(""))
    }

    @Test
    fun parsePreview_okResponse() {
        val parsed = BridgeProtocol.parsePreview(
            """{"status":"ok","title":"夜曲","artists":["周杰伦","方文山"],"album":"十一月的萧邦","format":"flac","coverPath":"/tmp/cover.bin"}"""
        )
        parsed as BridgePreviewResult.Ok
        assertEquals("夜曲", parsed.title)
        assertEquals(listOf("周杰伦", "方文山"), parsed.artists)
        assertEquals("十一月的萧邦", parsed.album)
        assertEquals("flac", parsed.format)
        assertEquals("/tmp/cover.bin", parsed.coverPath)
    }

    @Test
    fun parsePreview_okDefaultsForMissingFields() {
        val parsed = BridgeProtocol.parsePreview("""{"status":"ok","title":"T"}""")
        parsed as BridgePreviewResult.Ok
        assertEquals("T", parsed.title)
        assertEquals(emptyList<String>(), parsed.artists)
        assertEquals("", parsed.album)
        assertEquals("?", parsed.format)
        assertEquals("", parsed.coverPath)
    }

    @Test
    fun parsePreview_needMoreAndError() {
        val needMore = BridgeProtocol.parsePreview("""{"status":"need_more","required":344}""")
        needMore as BridgePreviewResult.NeedMore
        assertEquals(344L, needMore.required)

        val badNeedMore = BridgeProtocol.parsePreview("""{"status":"need_more"}""")
        assertTrue(badNeedMore is BridgePreviewResult.Error)

        val error = BridgeProtocol.parsePreview("""{"status":"error","reason":"不是 NCM 文件"}""")
        error as BridgePreviewResult.Error
        assertEquals("不是 NCM 文件", error.reason)

        val blankError = BridgeProtocol.parsePreview("""{"status":"error"}""")
        assertTrue(blankError is BridgePreviewResult.Error)
        assertTrue((blankError as BridgePreviewResult.Error).reason.isNotEmpty())

        assertTrue(BridgeProtocol.parsePreview("not json") is BridgePreviewResult.Error)
        assertTrue(BridgeProtocol.parsePreview("""{"status":"weird"}""") is BridgePreviewResult.Error)
        assertTrue(BridgeProtocol.parsePreview("""{}""") is BridgePreviewResult.Error)
    }

    @Test
    fun joinReasons_trimsDropsBlanksAndDeduplicates() {
        assertEquals("a；b", joinReasons(" a ", null, "", "b", "a"))
        assertEquals("", joinReasons(null, "", "   "))
        assertEquals("only", joinReasons("only"))
    }

    @Test
    fun conversionOptions_androidDefaults() {
        val options = ConversionOptions()
        assertEquals("{歌手} - {标题}", options.template)
        assertEquals(ConflictPolicy.RENAME, options.conflictPolicy)
        assertTrue(options.keepDirectoryStructure)
        assertTrue(options.embedLyrics)
        assertEquals(LyricsMode.EMBED, options.lyricsMode)
    }

    @Test
    fun summaryAccumulator_countsEachStatusAndCancellation() {
        val summary = SummaryAccumulator(7)
        summary.record(TrackStatus.OK)
        summary.record(TrackStatus.OK)
        summary.record(TrackStatus.PARTIAL)
        summary.record(TrackStatus.SKIPPED)
        summary.record(TrackStatus.SKIPPED)
        summary.record(TrackStatus.FAILED)
        val built = summary.build(cancelled = false)
        assertEquals(ConversionSummary(total = 7, succeeded = 2, partial = 1, skipped = 2, failed = 1, cancelled = false), built)
        val cancelled = SummaryAccumulator(7).apply { record(TrackStatus.OK) }.build(cancelled = true)
        assertEquals(ConversionSummary(7, 1, 0, 0, 0, true), cancelled)
    }
}
