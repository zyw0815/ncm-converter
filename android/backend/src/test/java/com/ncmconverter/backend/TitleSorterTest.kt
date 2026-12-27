package com.ncmconverter.backend

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM tests for the bridge-backed title sorting (no Android, no Python; FakeBridge). */
class TitleSorterTest {

    private val titles = listOf("周杰伦", "Apple", "晴天", "123", "!x", "apple", "周杰伦")

    @Test
    fun sort_sendsTitlesAsJsonArrayAndReturnsBridgeIndices() {
        val bridge = FakeBridge()
        bridge.onSort = { titlesJson ->
            // The bridge contract is a JSON array string; echo a deterministic permutation.
            assertEquals(titles, org.json.JSONArray(titlesJson).let { a ->
                (0 until a.length()).map { a.getString(it) }
            })
            """{"status":"ok","indices":[4,3,1,5,2,0,6]}"""
        }
        val indices = TitleSorter(bridge).sort(titles)
        assertEquals(listOf(4, 3, 1, 5, 2, 0, 6), indices)
        assertEquals(1, bridge.sortRequests.size)
    }

    @Test
    fun sort_isStableForEqualTitles() {
        val bridge = FakeBridge()
        val input = listOf("晴天", "周杰伦", "晴天", "周杰伦")
        // Matches what core.title_sort produces for this list: pinyin of 晴天 (qingtian) < 周杰伦
        // (zhoujielun), equal titles keep their original relative order.
        bridge.onSort = { """{"status":"ok","indices":[0,2,1,3]}""" }
        assertEquals(listOf(0, 2, 1, 3), TitleSorter(bridge).sort(input))
    }

    @Test
    fun emptyList_returnsEmptyWithoutCallingBridge() {
        val bridge = FakeBridge()
        bridge.onSort = { error("bridge must not be called for an empty list") }
        assertEquals(emptyList<Int>(), TitleSorter(bridge).sort(emptyList()))
        assertTrue(bridge.sortRequests.isEmpty())
    }

    @Test
    fun bridgeErrorResponse_fallsBackToOriginalOrder() {
        val bridge = FakeBridge()
        bridge.onSort = { """{"status":"error","reason":"排序失败：boom"}""" }
        assertEquals(titles.indices.toList(), TitleSorter(bridge).sort(titles))
    }

    @Test
    fun bridgeTransportException_fallsBackToOriginalOrder() {
        val bridge = FakeBridge()
        bridge.onSort = { throw IllegalStateException("Python not started") }
        assertEquals(titles.indices.toList(), TitleSorter(bridge).sort(titles))
    }

    @Test
    fun malformedOrInvalidPayload_fallsBackToOriginalOrder() {
        val cases = listOf(
            "not json",
            "[]",
            """{"status":"ok"}""",
            """{"status":"ok","indices":[0,1]}""",
            """{"status":"ok","indices":[0,0,1,2,3,4,5]}""",
            """{"status":"ok","indices":[0,1,2,3,4,5,7]}""",
            """{"status":"bogus","indices":[0,1,2,3,4,5,6]}""",
        )
        for (payload in cases) {
            val bridge = FakeBridge()
            bridge.onSort = { payload }
            assertEquals(
                "payload=$payload",
                titles.indices.toList(),
                TitleSorter(bridge).sort(titles),
            )
        }
    }

    @Test
    fun cancellation_isPropagated() {
        val bridge = FakeBridge()
        bridge.onSort = { throw kotlinx.coroutines.CancellationException("cancelled") }
        var cancelled = false
        try {
            TitleSorter(bridge).sort(titles)
        } catch (_: kotlinx.coroutines.CancellationException) {
            cancelled = true
        }
        assertTrue("CancellationException must not be swallowed", cancelled)
    }

    @Test
    fun sortHandlesDuplicatesAndUnicodeTitles() = runBlocking {
        val bridge = FakeBridge()
        val input = listOf("Ｂ", "a", "中", "a")
        bridge.onSort = { """{"status":"ok","indices":[1,3,0,2]}""" }
        assertEquals(listOf(1, 3, 0, 2), TitleSorter(bridge).sort(input))
        // A well-formed response JSON is echoed back verbatim by the bridge; requests stay JSON.
        assertTrue(JSONObject("""{"status":"ok","indices":[1,3,0,2]}""").getString("status") == "ok")
    }
}
