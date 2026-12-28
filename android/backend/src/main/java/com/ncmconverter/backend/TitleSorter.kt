package com.ncmconverter.backend

import android.util.Log
import kotlinx.coroutines.CancellationException

/**
 * Sorts track titles with the desktop rules in `core/title_sort.py` through the Python bridge.
 *
 * Returns the original indices in sorted order (stable for equal titles). Any bridge, Python or
 * protocol failure falls back to the original order, so callers never crash on a sorting problem.
 */
internal class TitleSorter(private val bridge: NcmBridge) {

    fun sort(titles: List<String>): List<Int> {
        val identity = titles.indices.toList()
        if (titles.isEmpty()) return identity
        return try {
            val raw = bridge.sortTitleIndices(BridgeProtocol.buildSortRequestJson(titles))
            BridgeProtocol.parseSortIndices(raw, titles.size) ?: run {
                Log.w(TAG, "sort_title_indices returned an unusable payload; keeping original order")
                identity
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Log.w(TAG, "sort_title_indices failed; keeping original order: ${t.message ?: t.javaClass.simpleName}")
            identity
        }
    }

    private companion object {
        const val TAG = "NcmTitleSort"
    }
}
