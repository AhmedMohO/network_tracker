package com.anonymous.network_tracker.data.util

import com.anonymous.network_tracker.data.model.WifiNetworkSlice
import com.anonymous.network_tracker.data.model.UsageTotals
import com.anonymous.network_tracker.core.reconcileWifiBytes

internal fun preserveWifiAttribution(fresh: List<WifiNetworkSlice>, previous: List<WifiNetworkSlice>): List<WifiNetworkSlice> {
    val unknown = mergeUsage(fresh.filter { it.ssid == null }.flatMap { it.apps }).associate {
        it.uid to longArrayOf(it.download, it.upload, 0, 0)
    }
    if (unknown.isEmpty() || previous.none { it.ssid != null }) return fresh

    val byNetwork = linkedMapOf<String?, HashMap<Int, LongArray>>()
    for (slice in fresh) {
        if (slice.ssid == null) continue
        val apps = byNetwork.getOrPut(slice.ssid) { HashMap() }
        for (app in slice.apps) {
            val slot = apps.getOrPut(app.uid) { LongArray(4) }
            slot[0] += app.download
            slot[1] += app.upload
        }
    }
    val recovered = linkedMapOf<String?, HashMap<Int, LongArray>>()
    for (slice in previous) {
        if (slice.ssid == null) continue
        for (app in slice.apps) {
            if (app.uid !in unknown) continue
            val current = byNetwork[slice.ssid]?.get(app.uid)
            val rx = (app.download - (current?.get(0) ?: 0)).coerceAtLeast(0)
            val tx = (app.upload - (current?.get(1) ?: 0)).coerceAtLeast(0)
            if (rx == 0L && tx == 0L) continue
            recovered.getOrPut(slice.ssid) { HashMap() }[app.uid] = longArrayOf(rx, tx, 0, 0)
        }
    }
    // Only previously named bytes that fit inside the fresh Unknown totals can be restored.
    reconcileWifiBytes(recovered, unknown)
    recovered.remove(null)
    if (recovered.isEmpty()) return fresh
    for ((ssid, apps) in recovered) {
        val target = byNetwork.getOrPut(ssid) { HashMap() }
        for ((uid, bytes) in apps) {
            val slot = target.getOrPut(uid) { LongArray(4) }
            slot[0] += bytes[0]
            slot[1] += bytes[1]
        }
    }

    val totals = mergeUsage(fresh.flatMap { it.apps }).associateBy { it.uid }
    val summary = totals.mapValues { (_, app) ->
        val fg = (app.foreground ?: 0).coerceIn(0, app.total)
        val fgRx = minOf(fg, app.download)
        longArrayOf(app.download, app.upload, fgRx, fg - fgRx)
    }
    reconcileWifiBytes(byNetwork, summary)
    return byNetwork.map { (ssid, apps) ->
        val merged = apps.map { (uid, v) ->
            val app = totals.getValue(uid)
            val total = v[0] + v[1]
            val fg = if (app.foreground == null) null else v[2] + v[3]
            app.copy(download = v[0], upload = v[1], total = total, foreground = fg,
                background = fg?.let { total - it }, isEstimated = true)
        }
        val rx = merged.sumOf { it.download }
        val tx = merged.sumOf { it.upload }
        WifiNetworkSlice(ssid, mergeUsage(merged), UsageTotals(rx, tx, rx + tx))
    }.sortedByDescending { it.totals.total }
}
