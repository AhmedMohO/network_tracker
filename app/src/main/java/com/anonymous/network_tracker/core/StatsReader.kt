package com.anonymous.network_tracker.core

import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.net.ConnectivityManager
import com.anonymous.network_tracker.data.model.AppUsageItem
import com.anonymous.network_tracker.data.model.SeriesQuery
import com.anonymous.network_tracker.data.model.UsageQuery
import com.anonymous.network_tracker.data.model.UsageTotals
import com.anonymous.network_tracker.data.model.WifiNetworkSlice
import com.anonymous.network_tracker.data.model.WifiUsageQuery
import com.anonymous.network_tracker.data.util.RangeUtils
import com.anonymous.network_tracker.service.WifiSessions

class UsageAccessDeniedException(message: String = "Usage access permission is not granted") :
    SecurityException(message)

data class LiveUsageResult(
    val apps: List<AppUsageItem>,
    val coveredStart: Long,
    val coveredEnd: Long
)

data class WifiUsageResult(
    val networks: List<WifiNetworkSlice>,
    val coveredStart: Long,
    val coveredEnd: Long
)

data class SeriesResult(
    val bins: List<SeriesBin>,
    val coveredStart: Long,
    val coveredEnd: Long
)

class StatsReader(private val context: Context) {

    private val nsm =
        context.getSystemService(Context.NETWORK_STATS_SERVICE) as NetworkStatsManager

    private fun networkTypes(network: String): IntArray = when (network) {
        "MOBILE" -> intArrayOf(ConnectivityManager.TYPE_MOBILE)
        "WIFI" -> intArrayOf(ConnectivityManager.TYPE_WIFI)
        else -> intArrayOf(ConnectivityManager.TYPE_MOBILE, ConnectivityManager.TYPE_WIFI)
    }

    @Suppress("DEPRECATION")
    private inline fun forEachBucket(
        networkType: Int,
        start: Long,
        end: Long,
        body: (NetworkStats.Bucket) -> Unit
    ) {
        try {
            nsm.querySummary(networkType, null, start, end).use { stats ->
                val bucket = NetworkStats.Bucket()
                while (stats.hasNextBucket()) {
                    stats.getNextBucket(bucket)
                    body(bucket)
                }
            }
        } catch (_: SecurityException) {
            throw UsageAccessDeniedException()
        }
    }

    fun appUsage(q: UsageQuery): LiveUsageResult {
        WifiSessions.checkpoint(context)
        val totals = HashMap<Int, LongArray>()
        var coveredStart = Long.MAX_VALUE
        var coveredEnd = Long.MIN_VALUE

        for (type in networkTypes(q.network)) {
            forEachBucket(type, q.start, q.end) { b ->
                if (b.tag != NetworkStats.Bucket.TAG_NONE) return@forEachBucket

                val slot = totals.getOrPut(b.uid) { LongArray(4) }
                slot[0] += b.rxBytes
                slot[1] += b.txBytes
                if (b.state == NetworkStats.Bucket.STATE_FOREGROUND) {
                    slot[2] += b.rxBytes
                    slot[3] += b.txBytes
                }
                if (b.startTimeStamp < coveredStart) coveredStart = b.startTimeStamp
                if (b.endTimeStamp > coveredEnd) coveredEnd = b.endTimeStamp
            }
        }

        if (totals.isEmpty()) {
            coveredStart = q.start
            coveredEnd = q.end
        }

        val grandTotal = totals.values.sumOf { it[0] + it[1] }
        val resolver = AppResolver(context)

        val items = totals.map { (uid, v) ->
            val rx = v[0]
            val tx = v[1]
            val total = rx + tx
            val pkg = resolver.packages(uid).firstOrNull()
            val label = resolver.label(uid) ?: (pkg ?: "UID $uid")
            val pct = if (grandTotal > 0) (total.toDouble() / grandTotal.toDouble()) * 100.0 else 0.0

            AppUsageItem(
                uid = uid,
                name = label,
                packageName = pkg,
                download = rx,
                upload = tx,
                total = total,
                foreground = v[2] + v[3],
                background = (rx - v[2]).coerceAtLeast(0) + (tx - v[3]).coerceAtLeast(0),
                percentage = pct
            )
        }.sortedByDescending { it.total }

        return LiveUsageResult(items, coveredStart, coveredEnd)
    }

    @Suppress("DEPRECATION")
    fun appUsageByWifiNetwork(q: WifiUsageQuery): WifiUsageResult {
        WifiSessions.checkpoint(context)
        val now = System.currentTimeMillis()
        // shortcut: detail buckets longer than the one-day padding can stay Unknown; widen if OEMs use longer buckets.
        val detailStart = q.start.coerceAtLeast(RangeUtils.DAY_MS) - RangeUtils.DAY_MS
        val detailEnd = minOf(q.end, now) + RangeUtils.DAY_MS
        val timeline = WifiSessions.timeline(context, detailStart, detailEnd, now)

        val byNetwork = LinkedHashMap<String?, HashMap<Int, LongArray>>()
        var coveredStart = Long.MAX_VALUE
        var coveredEnd = Long.MIN_VALUE

        val summary = HashMap<Int, LongArray>()
        forEachBucket(ConnectivityManager.TYPE_WIFI, q.start, q.end) { b ->
            if (b.tag != NetworkStats.Bucket.TAG_NONE) return@forEachBucket
            val slot = summary.getOrPut(b.uid) { LongArray(4) }
            slot[0] += b.rxBytes
            slot[1] += b.txBytes
            if (b.state == NetworkStats.Bucket.STATE_FOREGROUND) {
                slot[2] += b.rxBytes
                slot[3] += b.txBytes
            }
            coveredStart = minOf(coveredStart, b.startTimeStamp)
            coveredEnd = maxOf(coveredEnd, b.endTimeStamp)
        }
        val queryEndClamped = minOf(q.end, now)
        var spanStart = q.start
        var spanEnd = queryEndClamped
        if (summary.isNotEmpty() && timeline.any { !it.disconnected && it.start < q.end && it.end > q.start }) {
            try {
                nsm.queryDetails(ConnectivityManager.TYPE_WIFI, null, detailStart, detailEnd)?.use { stats ->
                    val b = NetworkStats.Bucket()
                    while (stats.hasNextBucket()) {
                        stats.getNextBucket(b)
                        if (b.tag != NetworkStats.Bucket.TAG_NONE || b.uid !in summary) continue
                        val bucketEnd = minOf(b.endTimeStamp, now)
                        if (bucketEnd > q.start && b.startTimeStamp < q.end) {
                            spanStart = minOf(spanStart, b.startTimeStamp)
                            spanEnd = maxOf(spanEnd, bucketEnd)
                        }
                        for ((ssid, bytes) in wifiBucketSharesFromTimeline(
                            b.startTimeStamp, bucketEnd, b.rxBytes, b.txBytes, timeline, q
                        )) {
                            val slot = byNetwork.getOrPut(ssid) { HashMap() }.getOrPut(b.uid) { LongArray(4) }
                            slot[0] += bytes[0]
                            slot[1] += bytes[1]
                        }
                    }
                }
            } catch (_: SecurityException) {
                throw UsageAccessDeniedException()
            }
        }
        val fallbackSsid = soleObservedWifiSsid(spanStart, spanEnd, timeline)
        reconcileWifiBytes(byNetwork, summary, fallbackSsid = fallbackSsid)

        if (summary.isEmpty()) {
            coveredStart = q.start
            coveredEnd = q.end
        }

        val resolver = AppResolver(context)
        val networks = byNetwork.entries.map { (ssid, apps) ->
            val networkRx = apps.values.sumOf { it[0] }
            val networkTx = apps.values.sumOf { it[1] }
            val networkTotal = networkRx + networkTx

            val appList = apps.map { (uid, v) ->
                val rx = v[0]
                val tx = v[1]
                val total = rx + tx
                val pkg = resolver.packages(uid).firstOrNull()
                val label = resolver.label(uid) ?: (pkg ?: "UID $uid")
                val pct = if (networkTotal > 0) (total.toDouble() / networkTotal.toDouble()) * 100.0 else 0.0

                AppUsageItem(
                    uid = uid,
                    name = label,
                    packageName = pkg,
                    download = rx,
                    upload = tx,
                    total = total,
                    foreground = v[2] + v[3],
                    background = (rx - v[2]).coerceAtLeast(0) + (tx - v[3]).coerceAtLeast(0),
                    percentage = pct,
                    isEstimated = true
                )
            }.sortedByDescending { it.total }

            WifiNetworkSlice(
                ssid = ssid,
                apps = appList,
                totals = UsageTotals(download = networkRx, upload = networkTx, total = networkTotal)
            )
        }.sortedByDescending { it.totals.total }

        return WifiUsageResult(networks, coveredStart, coveredEnd)
    }

    @Suppress("DEPRECATION")
    fun series(q: SeriesQuery): SeriesResult {
        val bins = summarySeries(q.start, q.end, q.bucketMs) { to ->
            val total = LongArray(2)
            for (type in networkTypes(q.network)) {
                forEachBucket(type, q.start, to) { b ->
                    if (b.tag == NetworkStats.Bucket.TAG_NONE && (q.uid == null || b.uid == q.uid)) {
                        total[0] += b.rxBytes
                        total[1] += b.txBytes
                    }
                }
            }
            total
        }
        return SeriesResult(bins, q.start, q.end)
    }
}
