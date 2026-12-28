package com.ncmconverter.backend

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * JVM tests for the standalone lyrics download flow: fake bridge (no network) + fake sink (no
 * Android/SAF). Covers progress/counters, skip/missing/failure, exact invalid-input message,
 * destination/transport errors and both cancellation paths.
 */
class LyricsDownloaderTest {

    // ------------------------------------------------------------------ fakes

    private class FakeLyricsSink(
        var existing: MutableList<String> = ArrayList(),
        var existingError: Exception? = null,
        var failWritesFor: Set<String> = emptySet(),
        var skipWritesFor: Set<String> = emptySet(),
        var throwOnWriteFor: Set<String> = emptySet(),
    ) : LyricsSink {
        val files: MutableMap<String, String> = LinkedHashMap()
        val writes: MutableList<String> = ArrayList()
        var existingCalls: Int = 0
            private set

        override fun existingNames(): List<String> {
            existingCalls++
            existingError?.let { throw it }
            return existing.toList()
        }

        override fun write(fileName: String, content: String): LyricsWriteResult {
            writes.add(fileName)
            if (fileName in throwOnWriteFor) throw IOException("io failure")
            if (fileName in failWritesFor) return LyricsWriteResult.Failed("磁盘已满")
            if (fileName in skipWritesFor || fileName in existing) return LyricsWriteResult.Skipped("已存在，跳过")
            files[fileName] = content
            return LyricsWriteResult.Saved("content://fake/$fileName")
        }
    }

    private fun planOk(vararg items: Pair<String, Boolean>): String =
        items.joinToString(prefix = """{"status":"ok","items":[""", postfix = "]}") { (filename, skip) ->
            val id = Regex("""\[(\d+)]\.lrc$""").find(filename)!!.groupValues[1]
            """{"id":$id,"filename":"$filename","skip":$skip}"""
        }

    private fun item(id: Long, skip: Boolean = false, title: String = "Song - Singer"): Pair<String, Boolean> =
        "$title [$id].lrc" to skip

    private fun request(kind: LyricsTargetKind = LyricsTargetKind.SONG, input: String = "186016") =
        LyricsDownloadRequest(kind, input)

    private fun bridge(
        items: String,
        fetch: (Long) -> String = { id -> """{"status":"ok","lyrics":"[00:00.00]lyrics-$id"}""" },
    ): FakeBridge = FakeBridge().apply {
        onLyricsPlan = { items }
        onLyricsFetch = fetch
    }

    // ------------------------------------------------------------------ happy path

    @Test
    fun songFlow_emitsProgressThenCompleted_andWritesExactLrc() = runBlocking {
        val sink = FakeLyricsSink()
        val bridge = bridge(planOk(item(186016, title = "晴天 - 周杰伦"))) { id ->
            """{"status":"ok","lyrics":"[00:00.00]故事的小黄花\n[00:01.00]从出生那年就飘着"}"""
        }
        val events = LyricsDownloader(bridge, sink).download(request()).toList()

        assertEquals(2, events.size)
        val progress = events[0] as LyricsDownloadEvent.Progress
        assertEquals(1, progress.done)
        assertEquals(1, progress.total)
        assertEquals("186016：已保存", progress.status)
        assertEquals(1, progress.saved)
        assertEquals(0, progress.skipped)
        assertEquals(0, progress.missing)
        assertEquals(0, progress.failed)
        val completed = events[1] as LyricsDownloadEvent.Completed
        assertEquals(
            LyricsDownloadSummary(total = 1, saved = 1, skipped = 0, missing = 0, failed = 0, cancelled = false, errors = emptyList()),
            completed.summary,
        )

        assertEquals(listOf("晴天 - 周杰伦 [186016].lrc"), sink.writes)
        assertEquals(
            "[00:00.00]故事的小黄花\n[00:01.00]从出生那年就飘着",
            sink.files["晴天 - 周杰伦 [186016].lrc"],
        )
        assertEquals(1, sink.existingCalls)

        // Request wire contract: kind/input/existingNames; then the song id for fetch.
        val planRequest = bridge.lyricsPlanRequests.single()
        assertEquals("song", planRequest.getString("kind"))
        assertEquals("186016", planRequest.getString("input"))
        assertEquals(0, planRequest.getJSONArray("existingNames").length())
        assertFalse(planRequest.has("validateOnly"))
        assertEquals(listOf(186016L), bridge.lyricsFetchIds)
    }

    @Test
    fun playlistFlow_countsSavedSkippedMissingFailed_andReportsErrors() = runBlocking {
        val sink = FakeLyricsSink(
            failWritesFor = setOf("WriteFail [14].lrc"),
            skipWritesFor = setOf("WriteSkip [15].lrc"),
        )
        val bridge = bridge(
            planOk(
                item(10, title = "Saved"),
                item(11, skip = true, title = "PlanSkip"),
                item(12, title = "NoLyrics"),
                item(13, title = "FetchFail"),
                item(14, title = "WriteFail"),
                item(15, title = "WriteSkip"),
            ),
        ) { id ->
            when (id) {
                10L -> """{"status":"ok","lyrics":"[00:00.00]ten"}"""
                12L -> """{"status":"missing"}"""
                13L -> """{"status":"error","reason":"网易云请求失败：timeout"}"""
                14L -> """{"status":"ok","lyrics":"[00:00.00]fourteen"}"""
                15L -> """{"status":"ok","lyrics":"[00:00.00]fifteen"}"""
                else -> error("unexpected fetch for $id")
            }
        }
        val events = LyricsDownloader(bridge, sink).download(request(LyricsTargetKind.PLAYLIST, "123")).toList()

        val progresses = events.filterIsInstance<LyricsDownloadEvent.Progress>()
        assertEquals(6, progresses.size)
        assertEquals(
            listOf(
                "10：已保存",
                "11：已存在，跳过",
                "12：无歌词",
                "13：失败",
                "14：失败",
                "15：已存在，跳过",
            ),
            progresses.map { it.status },
        )
        assertEquals((1..6).toList(), progresses.map { it.done })
        assertTrue(progresses.all { it.total == 6 })
        assertEquals(listOf(1, 1, 1, 1, 1, 1), progresses.map { it.saved })
        assertEquals(listOf(0, 1, 1, 1, 1, 2), progresses.map { it.skipped })
        assertEquals(listOf(0, 0, 1, 1, 1, 1), progresses.map { it.missing })
        assertEquals(listOf(0, 0, 0, 1, 2, 2), progresses.map { it.failed })

        val summary = (events.last() as LyricsDownloadEvent.Completed).summary
        assertEquals(
            LyricsDownloadSummary(
                total = 6,
                saved = 1,
                skipped = 2,
                missing = 1,
                failed = 2,
                cancelled = false,
                errors = listOf("13: 网易云请求失败：timeout", "14: 磁盘已满"),
            ),
            summary,
        )
        // Plan-skipped songs are never fetched; all others are fetched in order.
        assertEquals(listOf(10L, 12L, 13L, 14L, 15L), bridge.lyricsFetchIds)
        assertEquals(listOf("Saved [10].lrc", "WriteFail [14].lrc", "WriteSkip [15].lrc"), sink.writes)
        assertEquals(mapOf("Saved [10].lrc" to "[00:00.00]ten"), sink.files)
        assertEquals("playlist", bridge.lyricsPlanRequests.single().getString("kind"))
    }

    @Test
    fun emptyPlaylist_completesWithZeroCounts() = runBlocking {
        val sink = FakeLyricsSink()
        val bridge = bridge("""{"status":"ok","items":[]}""")
        val events = LyricsDownloader(bridge, sink).download(request(LyricsTargetKind.PLAYLIST, "123")).toList()
        assertEquals(1, events.size)
        assertEquals(LyricsDownloadSummary(0, 0, 0, 0, 0), (events.single() as LyricsDownloadEvent.Completed).summary)
        assertTrue(sink.writes.isEmpty())
        assertTrue(bridge.lyricsFetchIds.isEmpty())
    }

    @Test
    fun existingNames_arePassedToTheBridgeForSkipDecisions() = runBlocking {
        val sink = FakeLyricsSink(existing = mutableListOf("Old [1].lrc", "Other - Song [2].lrc"))
        val bridge = FakeBridge().apply {
            onLyricsPlan = { req ->
                val names = (0 until req.getJSONArray("existingNames").length())
                    .map { req.getJSONArray("existingNames").getString(it) }.toSet()
                if ("Other - Song [2].lrc" in names) planOk(item(2, skip = true, title = "Other - Song"))
                else planOk(item(2, skip = false, title = "Other - Song"))
            }
            onLyricsFetch = { """{"status":"missing"}""" }
        }
        val events = LyricsDownloader(bridge, sink).download(request()).toList()
        val progress = events.first() as LyricsDownloadEvent.Progress
        assertEquals("2：已存在，跳过", progress.status)
        assertEquals(1, progress.skipped)
        assertTrue(bridge.lyricsFetchIds.isEmpty())
        assertEquals(listOf("Old [1].lrc", "Other - Song [2].lrc"), sink.existing.toList())
    }

    // ------------------------------------------------------------------ failures

    @Test
    fun missingDestination_hasExactPrompt() {
        // The Android layer checks the destination before touching the bridge; the message and
        // default-null behaviour are part of the contract.
        val request = LyricsDownloadRequest(LyricsTargetKind.SONG, "186016")
        assertEquals(null, request.destinationTreeUri)
        assertEquals(
            "请先选择歌词下载目录，建议选择 Music 文件夹。",
            lyricsDestinationError(request),
        )
    }

    @Test
    fun invalidInput_failsWithExactMessage_andDoesNotFetchOrWrite() = runBlocking {
        val sink = FakeLyricsSink()
        val bridge = FakeBridge().apply {
            onLyricsPlan = {
                """{"status":"error","code":"invalid_input","reason":"请输入网易云音乐的歌曲或歌单网址"}"""
            }
            onLyricsFetch = { error("fetch must not run for invalid input") }
        }
        val events = LyricsDownloader(bridge, sink).download(request(input = "not-a-url")).toList()
        assertEquals(
            listOf(LyricsDownloadEvent.Failed("请输入与所选类型对应的 ID 或网易云分享网址。")),
            events,
        )
        assertTrue(sink.writes.isEmpty())
        assertEquals(1, sink.existingCalls)
        assertTrue(bridge.lyricsFetchIds.isEmpty())
    }

    @Test
    fun lookupFailure_failsWithReadableBridgeReason() = runBlocking {
        val sink = FakeLyricsSink()
        val reason = "无法读取歌单；它可能不公开或已失效（网易云请求失败：timeout）"
        val bridge = FakeBridge().apply {
            onLyricsPlan = { """{"status":"error","code":"lookup_failed","reason":"$reason"}""" }
            onLyricsFetch = { error("fetch must not run") }
        }
        val events = LyricsDownloader(bridge, sink).download(request(LyricsTargetKind.PLAYLIST, "123")).toList()
        assertEquals(listOf(LyricsDownloadEvent.Failed(reason)), events)
        assertTrue(sink.writes.isEmpty())
    }

    @Test
    fun planTransportException_failsReadably() = runBlocking {
        val sink = FakeLyricsSink()
        val bridge = FakeBridge().apply {
            onLyricsPlan = { throw IOException("python bridge unavailable") }
        }
        val events = LyricsDownloader(bridge, sink).download(request()).toList()
        assertEquals(
            listOf(LyricsDownloadEvent.Failed("歌词查询失败：python bridge unavailable")),
            events,
        )
        assertTrue(sink.writes.isEmpty())
    }

    @Test
    fun malformedPlanPayload_failsReadably() = runBlocking {
        val sink = FakeLyricsSink()
        val bridge = FakeBridge().apply { onLyricsPlan = { "not json" } }
        val events = LyricsDownloader(bridge, sink).download(request()).toList()
        assertEquals(listOf(LyricsDownloadEvent.Failed("歌词查询服务返回了无效响应")), events)
    }

    @Test
    fun fetchTransportException_andSinkException_countAsFailedWithoutPartialFiles() = runBlocking {
        val sink = FakeLyricsSink(throwOnWriteFor = setOf("Throw [22].lrc"))
        val bridge = bridge(planOk(item(21, title = "Fetch"), item(22, title = "Throw"))) { id ->
            when (id) {
                21L -> throw IOException("bridge crashed")
                22L -> """{"status":"ok","lyrics":"[00:00.00]twenty-two"}"""
                else -> error("unexpected $id")
            }
        }
        val events = LyricsDownloader(bridge, sink).download(request()).toList()
        val progresses = events.filterIsInstance<LyricsDownloadEvent.Progress>()
        assertEquals(listOf("21：失败", "22：失败"), progresses.map { it.status })
        val summary = (events.last() as LyricsDownloadEvent.Completed).summary
        assertEquals(2, summary.failed)
        assertEquals(0, summary.saved)
        assertTrue(summary.errors[0].startsWith("21: 歌词获取失败："))
        assertTrue(summary.errors[1].startsWith("22: 写入歌词文件失败：io failure"))
        assertEquals(emptyMap<String, String>(), sink.files)
    }

    @Test
    fun unsupportedDestination_failsReadably_butInvalidInputKeepsItsExactMessage() = runBlocking {
        val unsupported = "独立歌词下载需要 Android 10（API 29）及以上系统；当前设备无法写入公共 Music/LRC 目录"
        val sink = FakeLyricsSink(existingError = LyricsDestinationException(unsupported))

        // Valid input: the destination error is reported.
        val validBridge = FakeBridge().apply {
            onLyricsPlan = { req ->
                if (req.optBoolean("validateOnly", false)) {
                    assertEquals(0, req.getJSONArray("existingNames").length())
                    """{"status":"ok","items":[]}"""
                } else {
                    error("validateOnly probe must not resolve songs")
                }
            }
        }
        val validEvents = LyricsDownloader(validBridge, sink).download(request(input = "186016")).toList()
        assertEquals(listOf(LyricsDownloadEvent.Failed(unsupported)), validEvents)
        assertTrue(validBridge.lyricsFetchIds.isEmpty())
        assertTrue(sink.writes.isEmpty())

        // Invalid input: the exact invalid-input message wins over the destination error.
        val invalidBridge = FakeBridge().apply {
            onLyricsPlan = { """{"status":"error","code":"invalid_input","reason":"x"}""" }
        }
        val invalidEvents = LyricsDownloader(invalidBridge, sink).download(request(input = "abc")).toList()
        assertEquals(
            listOf(LyricsDownloadEvent.Failed("请输入与所选类型对应的 ID 或网易云分享网址。")),
            invalidEvents,
        )
        val planRequest = invalidBridge.lyricsPlanRequests.single()
        assertTrue(planRequest.getBoolean("validateOnly"))
        assertEquals(0, planRequest.getJSONArray("existingNames").length())
    }

    // ------------------------------------------------------------------ cancellation

    @Test
    fun cancelledProgressDelivery_marksSummaryCancelled_andStopsBetweenSongs() = runBlocking {
        val sink = FakeLyricsSink()
        val bridge = bridge(
            planOk(item(1, title = "One"), item(2, title = "Two")),
        ) { id -> """{"status":"ok","lyrics":"[00:00.00]song-$id"}""" }
        val progresses = ArrayList<LyricsDownloadEvent.Progress>()
        val outcome = LyricsDownloader(bridge, sink).run(request(LyricsTargetKind.PLAYLIST, "1")) { progress ->
            progresses.add(progress)
            if (progress.done == 1) throw CancellationException("collector cancelled")
        }
        outcome as LyricsDownloader.RunOutcome.Completed
        assertEquals(
            LyricsDownloadSummary(total = 2, saved = 1, skipped = 0, missing = 0, failed = 0, cancelled = true),
            outcome.summary,
        )
        assertEquals(1, progresses.size)
        assertEquals(listOf(1L), bridge.lyricsFetchIds)
        assertEquals(setOf("One [1].lrc"), sink.files.keys)
    }

    @Test
    fun cancellationDuringFetch_finishesCurrentSongCompletely_thenStopsBeforeNext() = runBlocking {
        val sink = FakeLyricsSink()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val bridge = bridge(
            planOk(item(1, title = "One"), item(2, title = "Two"), item(3, title = "Three")),
        ) { id ->
            if (id == 2L) {
                entered.countDown()
                assertTrue("fetch 2 was not released in time", release.await(10, TimeUnit.SECONDS))
            }
            """{"status":"ok","lyrics":"[00:00.00]song-$id"}"""
        }
        val events: MutableList<LyricsDownloadEvent> = Collections.synchronizedList(ArrayList())
        val job = launch(Dispatchers.Default) {
            LyricsDownloader(bridge, sink).download(request(LyricsTargetKind.PLAYLIST, "1")).collect { events.add(it) }
        }
        assertTrue("fetch 2 never started", entered.await(10, TimeUnit.SECONDS))
        job.cancel()
        release.countDown()
        job.join()

        // Only the progress for song 1 was delivered (the collector was already cancelled).
        assertEquals(1, events.size)
        assertEquals("1：已保存", (events.single() as LyricsDownloadEvent.Progress).status)
        // Song 2 was in flight when cancellation arrived: it was finished and written completely.
        assertEquals(2, bridge.lyricsFetchIds.size)
        assertEquals(listOf(1L, 2L), bridge.lyricsFetchIds)
        assertEquals(
            mapOf(
                "One [1].lrc" to "[00:00.00]song-1",
                "Two [2].lrc" to "[00:00.00]song-2",
            ),
            sink.files,
        )
        // Song 3 was never started.
        assertEquals(2, sink.writes.size)
    }

    @Test
    fun cancellationDuringPlanLookup_stopsBeforeAnySongIsFetched() = runBlocking {
        val sink = FakeLyricsSink()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val bridge = FakeBridge().apply {
            onLyricsPlan = {
                entered.countDown()
                assertTrue("plan was not released in time", release.await(10, TimeUnit.SECONDS))
                planOk(item(1, title = "One"), item(2, title = "Two"))
            }
            onLyricsFetch = { error("fetch must not run after cancellation during plan") }
        }
        val events: MutableList<LyricsDownloadEvent> = Collections.synchronizedList(ArrayList())
        val job = launch(Dispatchers.Default) {
            LyricsDownloader(bridge, sink).download(request(LyricsTargetKind.PLAYLIST, "1")).collect { events.add(it) }
        }
        assertTrue("plan never started", entered.await(10, TimeUnit.SECONDS))
        job.cancel()
        release.countDown()
        job.join()

        assertTrue("no events should be delivered after cancellation during lookup", events.isEmpty())
        assertTrue(bridge.lyricsFetchIds.isEmpty())
        assertTrue(sink.writes.isEmpty())
    }

    @Test
    fun firstOperator_stopsUpstreamAfterFirstSong_andOnlyOneFileIsWritten() = runBlocking {
        val sink = FakeLyricsSink()
        val bridge = bridge(
            planOk(item(1, title = "One"), item(2, title = "Two")),
        ) { id -> """{"status":"ok","lyrics":"[00:00.00]song-$id"}""" }
        val firstEvent = LyricsDownloader(bridge, sink)
            .download(request(LyricsTargetKind.PLAYLIST, "1"))
            .first()
        assertEquals("1：已保存", (firstEvent as LyricsDownloadEvent.Progress).status)
        // The collector stopped after the first Progress: song 2 must never be fetched or written.
        assertEquals(listOf(1L), bridge.lyricsFetchIds)
        assertEquals(setOf("One [1].lrc"), sink.files.keys)
        assertEquals(listOf("One [1].lrc"), sink.writes)
    }

    @Test
    fun downloaderFlow_isCold_andRunsPerCollection() = runBlocking {
        val sink = FakeLyricsSink()
        var planCalls = 0
        val bridge = FakeBridge().apply {
            onLyricsPlan = {
                planCalls++
                planOk(item(1, title = "One"))
            }
            onLyricsFetch = { """{"status":"ok","lyrics":"[00:00.00]x"}""" }
        }
        val flow = LyricsDownloader(bridge, sink).download(request())
        assertEquals(0, planCalls)
        flow.toList()
        flow.toList()
        assertEquals(2, planCalls)
        assertEquals(listOf(1L, 1L), bridge.lyricsFetchIds)
    }
}
