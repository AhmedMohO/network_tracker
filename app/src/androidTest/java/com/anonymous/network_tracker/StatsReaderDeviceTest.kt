package com.anonymous.network_tracker

import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import com.anonymous.network_tracker.core.StatsReader
import com.anonymous.network_tracker.core.UsageAccess
import com.anonymous.network_tracker.data.model.*
import com.anonymous.network_tracker.data.util.RangeUtils
import com.anonymous.network_tracker.service.WifiSessions
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

class StatsReaderDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val range = RangeUtils.calendarDayRange(System.currentTimeMillis(), -3)

    @Before fun allowValidationUsageAccess() {
        check(context.packageName.endsWith(".validation20261105"))
        instrumentation.uiAutomation.executeShellCommand("appops set ${context.packageName} GET_USAGE_STATS allow").use {
            ParcelFileDescriptor.AutoCloseInputStream(it).use { stream -> stream.readBytes() }
        }
        assertTrue(UsageAccess.has(context))
    }

    @Test fun actualWifiSlicesMatchSummaryBytesAndStateForEveryUid() {
        val reader = StatsReader(context)
        val expected = reader.appUsage(UsageQuery(range.start, range.end, "WIFI")).apps.filter { it.total > 0 }
            .associate { it.uid to listOf(it.download, it.upload, it.foreground, it.background) }
        val slices = reader.appUsageByWifiNetwork(WifiUsageQuery(range.start, range.end)).networks
        val actual = slices.flatMap { it.apps }.groupBy { it.uid }.mapValues { (_, apps) ->
            listOf(apps.sumOf { it.download }, apps.sumOf { it.upload },
                apps.sumOf { it.foreground!! }, apps.sumOf { it.background!! })
        }
        assertEquals(expected, actual)
    }

    @Test fun actualChartBinsPreserveSummaryTotalsAndStopAtTheRangeEnd() {
        val reader = StatsReader(context)
        val apps = reader.appUsage(UsageQuery(range.start, range.end, "WIFI")).apps
        val bins = reader.series(SeriesQuery(range.start, range.end, "WIFI", 6 * 3_600_000L)).bins
        assertEquals(apps.sumOf { it.download }, bins.sumOf { it.rxBytes })
        assertEquals(apps.sumOf { it.upload }, bins.sumOf { it.txBytes })
        assertEquals(range.start, bins.first().start)
        assertEquals(range.end, bins.last().end)
    }

    @Suppress("DEPRECATION")
    @Test fun actualHistoryBucketSupportsShortRangesAcrossTwoNetworksWithoutGuessingAnOutsideName() {
        val manager = context.getSystemService(NetworkStatsManager::class.java)
        val detail = manager.queryDetails(ConnectivityManager.TYPE_WIFI, null, range.start, range.end)?.use { history ->
            val bucket = NetworkStats.Bucket()
            while (history.hasNextBucket()) {
                history.getNextBucket(bucket)
                if (bucket.endTimeStamp > bucket.startTimeStamp && bucket.rxBytes + bucket.txBytes >= 64) {
                    return@use WifiUsageQuery(bucket.startTimeStamp, bucket.endTimeStamp)
                }
            }
            null
        }
        assumeTrue("Requires a completed Android Wi-Fi bucket with traffic", detail != null)
        val bucket = requireNotNull(detail)
        val span = bucket.end - bucket.start
        val middle = bucket.start + span / 2
        val from = bucket.start + span / 4
        val to = bucket.end - span / 4
        val prefs = context.getSharedPreferences("wifi-buckets-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val isolated = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int) = prefs
        }
        try {
            WifiSessions.record(isolated, bucket.start, "Home")
            WifiSessions.record(isolated, middle, "Work")
            WifiSessions.record(isolated, bucket.end, null)
            val reader = StatsReader(isolated)
            val summary = reader.appUsage(UsageQuery(from, to, "WIFI")).apps.sumOf { it.total }
            val combined = reader.appUsageByWifiNetwork(WifiUsageQuery(from, to)).networks
            assertTrue(combined.any { it.ssid == "Home" && it.totals.total > 0 })
            assertTrue(combined.any { it.ssid == "Work" && it.totals.total > 0 })
            assertEquals(summary, combined.sumOf { it.totals.total })
            val homeWindow = reader.appUsageByWifiNetwork(WifiUsageQuery(from, middle)).networks
            assertTrue(homeWindow.isNotEmpty())
            assertTrue(homeWindow.all { it.ssid == null })
        } finally {
            prefs.edit().clear().commit()
        }
    }
}
