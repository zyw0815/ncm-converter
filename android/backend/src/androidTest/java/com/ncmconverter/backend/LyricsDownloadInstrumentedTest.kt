package com.ncmconverter.backend

import android.content.Context
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Instrumented tests for the standalone lyrics download on API 36 with the real SAF sink:
 *  - writes real `.lrc` files into `<selected folder>/LRC/` through [TestDocumentsProvider]
 *    (same DocumentsContract flow as a user-granted `Music` folder),
 *  - skip rules driven by the existing files in `LRC/` (including `[id].lrc` suffix matching),
 *  - progress/counters/missing/failure with a deterministic fake bridge (no network),
 *  - selecting the `LRC` folder itself writes directly into it,
 *  - write/create failures clean up and count as failed; a file named `LRC` is reported readably,
 *  - lost grant / malformed tree URI / missing destination produce readable `Failed` events,
 *  - cancellation between songs,
 *  - invalid input through the real Python bridge (local validation, no network).
 *
 * Real ExternalStorageProvider/network behaviour is validated manually (see the hand-off report).
 */
@RunWith(AndroidJUnit4::class)
class LyricsDownloadInstrumentedTest {

    private lateinit var context: Context
    private lateinit var backend: NcmBackend

    @Before
    fun setUp() {
        context = Fixtures.context()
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

    private fun file(relativePath: String): java.io.File = TestDocumentsProvider.fileFor(context, relativePath)

    private fun lrcDir(): java.io.File = file("LRC")

    private fun lrcNames(): List<String> =
        lrcDir().listFiles().orEmpty().filter { it.isFile }.map { it.name }.sorted()

    private fun readLrc(name: String): String = file("LRC/$name").readText()

    private fun treeRequest(kind: LyricsTargetKind, input: String) =
        LyricsDownloadRequest(kind, input, TestDocumentsProvider.treeUri())

    private fun itemJson(id: Long, title: String = "自动化测试歌曲", skip: Boolean = false): String =
        """{"id":$id,"filename":"$title - 测试歌手 [$id].lrc","skip":$skip}"""

    private fun planJson(vararg items: String): String =
        """{"status":"ok","items":[${items.joinToString(",")}]}"""

    private fun existingNamesOf(request: JSONObject): Set<String> {
        val array: JSONArray = request.getJSONArray("existingNames")
        return (0 until array.length()).map { array.getString(it) }.toSet()
    }

    private fun existingIdsOf(names: Set<String>): Set<Long> =
        names.mapNotNull { Regex("""\[(\d+)]\.lrc$""").find(it)?.groupValues?.get(1)?.toLongOrNull() }.toSet()

    private class FakeLyricsBridge(
        var plan: (JSONObject) -> String,
        var fetch: (Long) -> String,
    ) : NcmBridge {
        val planRequests: MutableList<JSONObject> = ArrayList()
        val fetchIds: MutableList<Long> = ArrayList()

        override fun previewNcm(path: String, coverOut: String): String = error("unused")
        override fun convert(requestJson: String): String = error("unused")
        override fun sortTitleIndices(titlesJson: String): String = error("unused")
        override fun lyricsPlan(requestJson: String): String {
            val request = JSONObject(requestJson)
            planRequests.add(request)
            return plan(request)
        }

        override fun lyricsFetch(songId: Long): String {
            fetchIds.add(songId)
            return fetch(songId)
        }
    }

    // ------------------------------------------------------------------ destination handling

    @Test
    fun missingDestination_failsFastWithExactPrompt_andNeverCallsBridgeOrNetwork() = runBlocking {
        val bridge = FakeLyricsBridge(
            plan = { error("bridge must not be called without a destination") },
            fetch = { error("bridge must not be called without a destination") },
        )
        val local = NcmBackend(context, bridge)

        // Valid input and invalid input both get the destination prompt first; nothing is fetched.
        for ((kind, input) in listOf(
            LyricsTargetKind.SONG to "186016",
            LyricsTargetKind.SONG to "not-an-id",
            LyricsTargetKind.PLAYLIST to "https://music.163.com/playlist?id=123",
        )) {
            val events = local.downloadLyrics(LyricsDownloadRequest(kind, input)).toList()
            assertEquals(
                "kind=$kind input=$input",
                listOf(LyricsDownloadEvent.Failed("请先选择歌词下载目录，建议选择 Music 文件夹。")),
                events,
            )
        }
        assertTrue(bridge.planRequests.isEmpty())
        assertTrue(bridge.fetchIds.isEmpty())
        assertFalse("no LRC folder may be created without a destination", lrcDir().exists())

        // The real backend behaves the same without touching Python/network.
        val realEvents = backend.downloadLyrics(LyricsDownloadRequest(LyricsTargetKind.SONG, "186016")).toList()
        assertEquals(
            listOf(LyricsDownloadEvent.Failed("请先选择歌词下载目录，建议选择 Music 文件夹。")),
            realEvents,
        )
    }

    @Test
    fun malformedDestinationUri_returnsReadableFailure() = runBlocking {
        val local = NcmBackend(
            context,
            FakeLyricsBridge(plan = { error("plan must not run for a malformed tree") }, fetch = { error("unused") }),
        )
        val badUri = Uri.parse("content://${TestDocumentsProvider.AUTHORITY}/not-a-doc")
        val events = local.downloadLyrics(LyricsDownloadRequest(LyricsTargetKind.SONG, "186016", badUri)).toList()
        assertEquals(1, events.size)
        val failed = events.single() as LyricsDownloadEvent.Failed
        assertTrue("readable reason expected, got '${failed.reason}'", failed.reason.isNotEmpty())
        assertTrue(failed.reason.contains("目录") || failed.reason.contains("URI"))
    }

    @Test
    fun lostGrant_reportsReadableFailure_butInvalidInputKeepsItsExactMessage() = runBlocking {
        TestDocumentsProvider.rejectQueries = true
        val bridge = FakeLyricsBridge(
            plan = { request ->
                if (request.optBoolean("validateOnly", false)) {
                    assertEquals(0, request.getJSONArray("existingNames").length())
                    """{"status":"ok","items":[]}"""
                } else {
                    error("validateOnly probe must not resolve songs")
                }
            },
            fetch = { error("fetch must not run when the destination is unreadable") },
        )
        val local = NcmBackend(context, bridge)

        // Valid input: the lost-grant reason is surfaced.
        val validEvents = local.downloadLyrics(treeRequest(LyricsTargetKind.SONG, "186016")).toList()
        assertEquals(1, validEvents.size)
        val failed = validEvents.single() as LyricsDownloadEvent.Failed
        assertTrue("expected permission message, got '${failed.reason}'", failed.reason.contains("访问权限"))
        assertTrue(failed.reason.contains("重新选择"))
        assertTrue(bridge.fetchIds.isEmpty())
        assertTrue(lrcNames().isEmpty())
        assertTrue("plan must only have been used for validation", bridge.planRequests.all { it.optBoolean("validateOnly") })

        // Invalid input through the real bridge: exact invalid-input message wins, no network.
        val invalidEvents = backend.downloadLyrics(treeRequest(LyricsTargetKind.SONG, "not-an-id")).toList()
        assertEquals(
            listOf(LyricsDownloadEvent.Failed("请输入与所选类型对应的 ID 或网易云分享网址。")),
            invalidEvents,
        )
        TestDocumentsProvider.rejectQueries = false
    }

    // ------------------------------------------------------------------ main SAF flow

    @Test
    fun download_writesLrcIntoMusicLrcFolder_withProgressCountersSkipAndFailures() = runBlocking {
        // Files outside LRC/ (tree root, other folders) must neither be listed as existing nor be
        // touched; only files inside <selected>/LRC/ count.
        TestDocumentsProvider.writeText(context, "unrelated.txt", "root file")
        TestDocumentsProvider.writeText(context, "Other/x.lrc", "other dir")

        val existingNamesAtPlan = ArrayList<Set<String>>()
        val bridge = FakeLyricsBridge(
            plan = { request ->
                val names = existingNamesOf(request)
                existingNamesAtPlan.add(names)
                val existingIds = existingIdsOf(names)
                // 9 = a file with a different title but the same "[id].lrc" suffix (inserted in run 2).
                planJson(
                    itemJson(900000001, skip = 900000001L in existingIds),
                    itemJson(900000002, skip = 900000002L in existingIds),
                    itemJson(900000003, title = "无歌词歌曲", skip = 900000003L in existingIds),
                    itemJson(900000004, title = "失败歌曲", skip = 900000004L in existingIds),
                    itemJson(900000005, title = "已有歌曲", skip = true),
                    itemJson(900000009, title = "别名歌曲", skip = 900000009L in existingIds),
                )
            },
            fetch = { id ->
                when (id) {
                    900000001L -> """{"status":"ok","lyrics":"[00:00.00]第一首歌词\n[00:01.00]第二行"}"""
                    900000002L -> """{"status":"ok","lyrics":"[00:00.00]第二首歌词"}"""
                    900000003L -> """{"status":"missing"}"""
                    900000004L -> """{"status":"error","reason":"模拟歌词接口失败"}"""
                    900000009L -> """{"status":"error","reason":"模拟歌词接口失败"}"""
                    else -> error("unexpected fetch for $id")
                }
            },
        )
        val local = NcmBackend(context, bridge)

        // ---- run 1: 1,2 saved; 3 missing; 4 failed; 5 plan-skipped; 9 not existing yet ----
        val events = local.downloadLyrics(treeRequest(LyricsTargetKind.PLAYLIST, "123")).toList()
        val progresses = events.filterIsInstance<LyricsDownloadEvent.Progress>()
        assertEquals(6, progresses.size)
        assertEquals(
            listOf(
                "900000001：已保存",
                "900000002：已保存",
                "900000003：无歌词",
                "900000004：失败",
                "900000005：已存在，跳过",
                "900000009：失败",
            ),
            progresses.map { it.status },
        )
        // 9 was not skipped in run 1 (no such file yet) and its fetch fails with unexpected id.
        assertEquals((1..6).toList(), progresses.map { it.done })
        assertTrue(progresses.all { it.total == 6 })
        assertEquals(listOf(1, 2, 2, 2, 2, 2), progresses.map { it.saved })
        assertEquals(listOf(0, 0, 0, 0, 1, 1), progresses.map { it.skipped })
        assertEquals(listOf(0, 0, 1, 1, 1, 1), progresses.map { it.missing })
        assertEquals(listOf(0, 0, 0, 1, 1, 2), progresses.map { it.failed })
        val summary = (events.last() as LyricsDownloadEvent.Completed).summary
        assertEquals(
            LyricsDownloadSummary(
                total = 6, saved = 2, skipped = 1, missing = 1, failed = 2,
                cancelled = false,
                errors = listOf(
                    "900000004: 模拟歌词接口失败",
                    "900000009: 模拟歌词接口失败",
                ),
            ),
            summary,
        )
        assertTrue(
            "LRC folder did not exist before run 1; unrelated root files must not be reported",
            existingNamesAtPlan.first().isEmpty(),
        )

        // Files really landed under <selected>/LRC/, UTF-8 content intact; everything else untouched.
        assertEquals(
            listOf(
                "自动化测试歌曲 - 测试歌手 [900000001].lrc",
                "自动化测试歌曲 - 测试歌手 [900000002].lrc",
            ),
            lrcNames(),
        )
        assertEquals("[00:00.00]第一首歌词\n[00:01.00]第二行", readLrc("自动化测试歌曲 - 测试歌手 [900000001].lrc"))
        assertEquals("[00:00.00]第二首歌词", readLrc("自动化测试歌曲 - 测试歌手 [900000002].lrc"))
        // Nothing for missing / failed / plan-skipped songs.
        assertFalse(file("LRC/无歌词歌曲 - 测试歌手 [900000003].lrc").exists())
        assertFalse(file("LRC/失败歌曲 - 测试歌手 [900000004].lrc").exists())
        assertFalse(file("LRC/已有歌曲 - 测试歌手 [900000005].lrc").exists())
        assertEquals("root file", file("unrelated.txt").readText())
        assertEquals("other dir", file("Other/x.lrc").readText())
        assertFalse(file("LRC/unrelated.txt").exists())
        assertFalse(file("LRC/x.lrc").exists())

        // ---- run 2: existing files in LRC/ drive the skip rules ----
        // Different title, same "[id].lrc" suffix -> counts as existing for song 9.
        TestDocumentsProvider.writeText(context, "LRC/任意名字 - 歌手 [900000009].lrc", "[00:00.00]old")
        bridge.fetchIds.clear()
        existingNamesAtPlan.clear()
        val second = local.downloadLyrics(treeRequest(LyricsTargetKind.PLAYLIST, "123")).toList()
        val secondProgress = second.filterIsInstance<LyricsDownloadEvent.Progress>()
        assertEquals(
            listOf(
                "900000001：已存在，跳过",
                "900000002：已存在，跳过",
                "900000003：无歌词",
                "900000004：失败",
                "900000005：已存在，跳过",
                "900000009：已存在，跳过",
            ),
            secondProgress.map { it.status },
        )
        val secondSummary = (second.last() as LyricsDownloadEvent.Completed).summary
        // 1 and 2 matched by "[id].lrc", 5 is plan-skipped, 9 matched by its different-title "[id].lrc".
        assertEquals(4, secondSummary.skipped)
        assertEquals(0, secondSummary.saved)
        assertEquals(1, secondSummary.missing)
        assertEquals(1, secondSummary.failed)
        // Existing file names of LRC/ were passed to the bridge plan (root files excluded).
        assertEquals(
            setOf(
                "自动化测试歌曲 - 测试歌手 [900000001].lrc",
                "自动化测试歌曲 - 测试歌手 [900000002].lrc",
                "任意名字 - 歌手 [900000009].lrc",
            ),
            existingNamesAtPlan.first(),
        )
        // Only the non-existing, non-plan-skipped songs were fetched.
        assertEquals(listOf(900000003L, 900000004L), bridge.fetchIds)
        // Existing files were not overwritten or duplicated; the differently named 9 is untouched.
        assertEquals(
            listOf(
                "任意名字 - 歌手 [900000009].lrc",
                "自动化测试歌曲 - 测试歌手 [900000001].lrc",
                "自动化测试歌曲 - 测试歌手 [900000002].lrc",
            ),
            lrcNames(),
        )
        assertEquals("[00:00.00]old", readLrc("任意名字 - 歌手 [900000009].lrc"))
        assertEquals("[00:00.00]第一首歌词\n[00:01.00]第二行", readLrc("自动化测试歌曲 - 测试歌手 [900000001].lrc"))
    }

    @Test
    fun userSelectedLrcFolderItself_writesDirectlyIntoSelectedTree() = runBlocking {
        // The selected tree root reports the display name "LRC": the sink must write into it
        // directly instead of creating an LRC/LRC nested folder.
        TestDocumentsProvider.rootDisplayName = "LRC"
        TestDocumentsProvider.writeText(context, "已有 - 歌手 [900000001].lrc", "[00:00.00]old")
        val existingSeen = ArrayList<Set<String>>()
        val bridge = FakeLyricsBridge(
            plan = { request ->
                val names = existingNamesOf(request)
                existingSeen.add(names)
                val existingIds = existingIdsOf(names)
                planJson(
                    itemJson(900000001, skip = 900000001L in existingIds),
                    itemJson(900000002, skip = 900000002L in existingIds),
                )
            },
            fetch = { id -> """{"status":"ok","lyrics":"[00:00.00]lyrics-$id"}""" },
        )
        val events = NcmBackend(context, bridge)
            .downloadLyrics(treeRequest(LyricsTargetKind.PLAYLIST, "1")).toList()
        val progresses = events.filterIsInstance<LyricsDownloadEvent.Progress>()
        assertEquals(listOf("900000001：已存在，跳过", "900000002：已保存"), progresses.map { it.status })
        assertEquals(LyricsDownloadSummary(2, 1, 1, 0, 0), (events.last() as LyricsDownloadEvent.Completed).summary)
        assertEquals(listOf(900000002L), bridge.fetchIds)
        // Existing names were read from the selected LRC root itself.
        assertEquals(setOf("已有 - 歌手 [900000001].lrc"), existingSeen.first())
        // The new file is a direct child of the selected folder; no nested LRC/LRC.
        assertTrue(file("自动化测试歌曲 - 测试歌手 [900000002].lrc").isFile)
        assertFalse(file("LRC").exists())
        assertEquals("[00:00.00]lyrics-900000002", file("自动化测试歌曲 - 测试歌手 [900000002].lrc").readText())
        assertEquals("[00:00.00]old", file("已有 - 歌手 [900000001].lrc").readText())
    }

    // ------------------------------------------------------------------ write failures / cleanup

    @Test
    fun writeFailure_cleansUpPartialFile_andCountsAsFailed() = runBlocking {
        // The provider truncates the newly created file but fails on the first write: the sink
        // must delete the incomplete document so no half-written .lrc remains.
        TestDocumentsProvider.failAfterOpenModes = setOf("w")
        val bridge = FakeLyricsBridge(
            plan = { planJson(itemJson(900000001)) },
            fetch = { """{"status":"ok","lyrics":"[00:00.00]should not survive"}""" },
        )
        val events = NcmBackend(context, bridge)
            .downloadLyrics(treeRequest(LyricsTargetKind.SONG, "900000001")).toList()
        val progress = events.first() as LyricsDownloadEvent.Progress
        assertEquals("900000001：失败", progress.status)
        assertEquals(1, progress.failed)
        val summary = (events.last() as LyricsDownloadEvent.Completed).summary
        assertEquals(LyricsDownloadSummary(1, 0, 0, 0, 1, errors = summary.errors), summary)
        assertTrue(summary.errors.single().startsWith("900000001: 写入歌词文件失败："))
        assertTrue(summary.errors.single().contains("已清理"))
        assertEquals("no half-written .lrc may remain", emptyList<String>(), lrcNames())
        assertFalse(file("LRC/自动化测试歌曲 - 测试歌手 [900000001].lrc").exists())
    }

    @Test
    fun createDocumentFailure_countsAsFailedWithReadableReason() = runBlocking {
        val name = "自动化测试歌曲 - 测试歌手 [900000001].lrc"
        TestDocumentsProvider.failCreateNames = mutableSetOf(name)
        val bridge = FakeLyricsBridge(
            plan = { planJson(itemJson(900000001)) },
            fetch = { """{"status":"ok","lyrics":"[00:00.00]x"}""" },
        )
        val events = NcmBackend(context, bridge)
            .downloadLyrics(treeRequest(LyricsTargetKind.SONG, "900000001")).toList()
        val progress = events.first() as LyricsDownloadEvent.Progress
        assertEquals("900000001：失败", progress.status)
        val summary = (events.last() as LyricsDownloadEvent.Completed).summary
        assertEquals(1, summary.failed)
        assertTrue(summary.errors.single().startsWith("900000001: 无法创建歌词文件："))
        assertEquals(emptyList<String>(), lrcNames())
    }

    @Test
    fun lrcNameOccupiedByAFile_failsReadablyWithoutWriting() = runBlocking {
        // A plain file named "LRC" at the selected root blocks creating the LRC folder.
        TestDocumentsProvider.writeText(context, "LRC", "not a folder")
        val bridge = FakeLyricsBridge(
            plan = { planJson(itemJson(900000001)) },
            fetch = { """{"status":"ok","lyrics":"[00:00.00]x"}""" },
        )
        val events = NcmBackend(context, bridge)
            .downloadLyrics(treeRequest(LyricsTargetKind.SONG, "900000001")).toList()
        val progress = events.first() as LyricsDownloadEvent.Progress
        assertEquals("900000001：失败", progress.status)
        val summary = (events.last() as LyricsDownloadEvent.Completed).summary
        assertEquals(1, summary.failed)
        assertTrue(summary.errors.single().contains("同名文件 LRC"))
        // The blocking file was not replaced and no .lrc was written anywhere.
        assertTrue(file("LRC").isFile)
        assertEquals("not a folder", file("LRC").readText())
        assertFalse(file("LRC").isDirectory)
    }

    // ------------------------------------------------------------------ cancellation

    @Test
    fun cancellationDuringSecondFetch_finishesItCompletely_thenStopsBeforeThird() = runBlocking {
        val enteredSecond = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val bridge = FakeLyricsBridge(
            plan = {
                planJson(
                    itemJson(900000001, title = "自动化测试歌曲一"),
                    itemJson(900000002, title = "自动化测试歌曲二"),
                    itemJson(900000003, title = "自动化测试歌曲三"),
                )
            },
            fetch = { id ->
                if (id == 900000002L) {
                    enteredSecond.countDown()
                    assertTrue("second fetch was not released", releaseSecond.await(15, TimeUnit.SECONDS))
                }
                """{"status":"ok","lyrics":"[00:00.00]lyrics-$id"}"""
            },
        )
        val local = NcmBackend(context, bridge)
        val events: MutableList<LyricsDownloadEvent> = Collections.synchronizedList(ArrayList())
        val job = launch(Dispatchers.Default) {
            local.downloadLyrics(treeRequest(LyricsTargetKind.PLAYLIST, "1")).collect { events.add(it) }
        }
        assertTrue("second fetch never started", enteredSecond.await(15, TimeUnit.SECONDS))
        job.cancel()
        releaseSecond.countDown()
        job.join()

        // Events are delivered through the flowOn channel: the collector was cancelled while the
        // second song was in flight, so at most the first Progress is observed and never Completed.
        // (The UI reconstructs the cancelled counters from its last Progress; see KDoc.)
        val delivered = events.filterIsInstance<LyricsDownloadEvent.Progress>()
        assertTrue("at most the first Progress can be observed, got $delivered", delivered.size <= 1)
        assertTrue(
            "only the first song may be reported before cancellation",
            delivered.all { it.done == 1 && it.status == "900000001：已保存" },
        )
        assertTrue("no Completed after cancellation", events.none { it is LyricsDownloadEvent.Completed })
        // Song 1 and the in-flight song 2 were both written completely; song 3 was never fetched.
        assertEquals(listOf(900000001L, 900000002L), bridge.fetchIds)
        assertEquals(
            listOf(
                "自动化测试歌曲一 - 测试歌手 [900000001].lrc",
                "自动化测试歌曲二 - 测试歌手 [900000002].lrc",
            ),
            lrcNames(),
        )
        assertEquals("[00:00.00]lyrics-900000001", readLrc("自动化测试歌曲一 - 测试歌手 [900000001].lrc"))
        assertEquals("[00:00.00]lyrics-900000002", readLrc("自动化测试歌曲二 - 测试歌手 [900000002].lrc"))
        assertFalse(file("LRC/自动化测试歌曲三 - 测试歌手 [900000003].lrc").exists())
    }

    // ------------------------------------------------------------------ real bridge invalid input

    @Test
    fun invalidInput_throughRealBridge_returnsExactMessageWithoutNetwork() = runBlocking {
        val real = Fixtures.backend()
        val cases = listOf(
            LyricsDownloadRequest(LyricsTargetKind.SONG, "not-an-id-or-url", TestDocumentsProvider.treeUri()),
            LyricsDownloadRequest(LyricsTargetKind.SONG, "https://music.163.com/playlist?id=123", TestDocumentsProvider.treeUri()),
            LyricsDownloadRequest(LyricsTargetKind.PLAYLIST, "https://music.163.com/song?id=123", TestDocumentsProvider.treeUri()),
            LyricsDownloadRequest(LyricsTargetKind.SONG, "   ", TestDocumentsProvider.treeUri()),
            LyricsDownloadRequest(LyricsTargetKind.SONG, "https://example.com/song?id=1", TestDocumentsProvider.treeUri()),
        )
        for (request in cases) {
            val events = real.downloadLyrics(request).toList()
            assertEquals(
                "input=${request.input}",
                listOf(LyricsDownloadEvent.Failed("请输入与所选类型对应的 ID 或网易云分享网址。")),
                events,
            )
        }
        // Validation alone must not create the LRC folder or write anything.
        assertFalse(lrcDir().exists())
    }
}
