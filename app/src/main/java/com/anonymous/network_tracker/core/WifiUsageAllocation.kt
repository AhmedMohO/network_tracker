package com.anonymous.network_tracker.core

import com.anonymous.network_tracker.data.model.WifiUsageQuery
import com.anonymous.network_tracker.service.WifiSessions

internal fun wifiBucketShares(
    start: Long,
    end: Long,
    rx: Long,
    tx: Long,
    sessions: List<WifiSessions.Session>,
    range: WifiUsageQuery
): Map<String?, LongArray> = wifiBucketSharesFromTimeline(
    start = start,
    end = end,
    rx = rx,
    tx = tx,
    segments = sessions.map { WifiSessions.TimelineSegment(it.ssid, disconnected = false, start = it.start, end = it.end) },
    range = range
)

private data class ActiveSlice(val ssid: String?, val start: Long, val end: Long)

internal fun wifiBucketSharesFromTimeline(
    start: Long,
    end: Long,
    rx: Long,
    tx: Long,
    segments: List<WifiSessions.TimelineSegment>,
    range: WifiUsageQuery
): Map<String?, LongArray> {
    val from = maxOf(start, range.start)
    val to = minOf(end, range.end)
    if (to <= from || end <= start) return emptyMap()

    // Collect every sub-interval of [start, end] where Wi-Fi could have carried traffic:
    // Named Wi-Fi sessions + unobserved/unknown gaps. Observed Disconnected intervals carry 0 Wi-Fi
    // traffic and are excluded so offline/mobile-data time never steals bytes into Unknown Wi-Fi.
    val activeSlices = ArrayList<ActiveSlice>()
    var activeSpan = 0L
    var cursor = start

    val first = -segments.binarySearch { if (it.end <= start) -1 else 1 } - 1
    for (index in first until segments.size) {
        val seg = segments[index]
        if (seg.start >= end) break
        val left = maxOf(cursor, seg.start)
        val right = minOf(end, seg.end)
        if (right <= left) continue
        if (left > cursor) {
            activeSlices.add(ActiveSlice(null, cursor, left))
            activeSpan += left - cursor
        }
        if (!seg.disconnected) {
            activeSlices.add(ActiveSlice(seg.ssid, left, right))
            activeSpan += right - left
        }
        cursor = right
    }
    if (cursor < end) {
        activeSlices.add(ActiveSlice(null, cursor, end))
        activeSpan += end - cursor
    }

    // If the entire bucket was marked Disconnected yet Android reported TYPE_WIFI bytes, preserve
    // all bytes safely as Unknown rather than dropping or misattributing them.
    if (activeSpan == 0L) {
        val span = end - start
        return mapOf(
            null to longArrayOf(
                proportionalBytes(rx, from - start, to - start, span),
                proportionalBytes(tx, from - start, to - start, span)
            )
        )
    }

    val result = linkedMapOf<String?, LongArray>()
    val outside = HashSet<String?>()
    var activeCursor = 0L
    var insideRx = 0L
    var insideTx = 0L

    for (slice in activeSlices) {
        val sliceStart = slice.start
        val sliceEnd = slice.end

        if (sliceStart < from) {
            outside.add(slice.ssid)
            val len = minOf(sliceEnd, from) - sliceStart
            if (len > 0) activeCursor += len
        }

        val insideFrom = maxOf(sliceStart, from)
        val insideTo = minOf(sliceEnd, to)
        if (insideTo > insideFrom) {
            val len = insideTo - insideFrom
            val shareRx = proportionalBytes(rx, activeCursor, activeCursor + len, activeSpan)
            val shareTx = proportionalBytes(tx, activeCursor, activeCursor + len, activeSpan)
            val slot = result.getOrPut(slice.ssid) { LongArray(2) }
            slot[0] += shareRx
            slot[1] += shareTx
            insideRx += shareRx
            insideTx += shareTx
            activeCursor += len
        }

        if (sliceEnd > to) {
            outside.add(slice.ssid)
            val len = sliceEnd - maxOf(sliceStart, to)
            if (len > 0) activeCursor += len
        }
    }

    if (result.isEmpty()) return emptyMap()

    // A bucket can contain traffic from another Wi-Fi network (or an unobserved gap) seen only
    // outside the requested slice; keep it Unknown rather than attributing it to the inside SSID.
    if (!result.keys.containsAll(outside)) {
        return mapOf(null to longArrayOf(insideRx, insideTx))
    }
    return result
}

/**
 * Returns the single Wi-Fi SSID if [start, end) is 100% covered by observed timeline segments
 * (zero unobserved/Unknown gaps) and every connected Wi-Fi segment in that interval has the exact
 * same SSID. Otherwise returns null.
 */
internal fun soleObservedWifiSsid(
    start: Long,
    end: Long,
    segments: List<WifiSessions.TimelineSegment>
): String? {
    if (end <= start || segments.isEmpty()) return null
    var cursor = start
    var soleSsid: String? = null
    val first = -segments.binarySearch { if (it.end <= start) -1 else 1 } - 1
    for (index in first until segments.size) {
        val seg = segments[index]
        if (seg.start >= end) break
        val left = maxOf(cursor, seg.start)
        val right = minOf(end, seg.end)
        if (right <= left) continue
        // Any uncovered gap means an Unknown/unobserved period exists inside [start, end).
        if (left > cursor) return null
        if (!seg.disconnected) {
            val ssid = seg.ssid ?: return null
            if (soleSsid == null) soleSsid = ssid
            else if (soleSsid != ssid) return null
        }
        cursor = right
    }
    if (cursor < end) return null
    return soleSsid
}
