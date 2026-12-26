package com.anonymous.network_tracker

import com.anonymous.network_tracker.core.wifiBucketShares
import com.anonymous.network_tracker.data.model.WifiUsageQuery
import com.anonymous.network_tracker.service.WifiSessions.Session
import org.junit.Assert.*
import org.junit.Test

class WifiUsageAllocationTest {
    @Test fun splittingSingleBytesDoesNotTurnRoundingIntoUnknownUsage() {
        val result = wifiBucketShares(0, 3, 1, 2,
            listOf(Session("Home", 0, 1), Session("Office", 1, 3)), WifiUsageQuery(0, 3))
        assertArrayEquals(longArrayOf(0, 0), result["Home"])
        assertArrayEquals(longArrayOf(1, 2), result["Office"])
        assertFalse(result.containsKey(null))
    }

    @Test fun largeCountersKeepEveryByte() {
        val result = wifiBucketShares(0, 2, 9_000_000_000_000_003L, 0,
            listOf(Session("Home", 0, 1), Session("Office", 1, 2)), WifiUsageQuery(0, 2))
        assertArrayEquals(longArrayOf(4_500_000_000_000_001L, 0), result["Home"])
        assertArrayEquals(longArrayOf(4_500_000_000_000_002L, 0), result["Office"])
    }

    @Test fun unobservedIntervalsStayUnknownAndKeepTheirFractionalBytes() {
        val result = wifiBucketShares(0, 4, 3, 5,
            listOf(Session("Home", 1, 3)), WifiUsageQuery(0, 4))
        assertArrayEquals(longArrayOf(2, 2), result["Home"])
        assertArrayEquals(longArrayOf(1, 3), result[null])
    }

    @Test fun partialRangesDoNotReceiveAnEntireHistoryBucket() {
        val sessions = listOf(Session("Home", 0, 4))
        val first = wifiBucketShares(0, 4, 3, 5, sessions, WifiUsageQuery(0, 2))
        val second = wifiBucketShares(0, 4, 3, 5, sessions, WifiUsageQuery(2, 4))
        assertArrayEquals(longArrayOf(1, 2), first["Home"])
        assertArrayEquals(longArrayOf(2, 3), second["Home"])
    }

    @Test fun aPartialBucketCannotPutEarlierCafeTrafficUnderHome() {
        val sessions = listOf(Session("Cafe", 0, 3), Session("Home", 3, 4))
        val shares = wifiBucketShares(0, 4, 600, 40, sessions, WifiUsageQuery(3, 4))
        assertEquals(setOf<String?>(null), shares.keys)
        assertArrayEquals(longArrayOf(150, 10), shares[null])
    }

    @Test fun aShortRangeSpanningBothNetworksCanSplitAnOverlappingBucket() {
        val sessions = listOf(Session("Home", 0, 2), Session("Work", 2, 4))
        val shares = wifiBucketShares(0, 4, 440, 40, sessions, WifiUsageQuery(1, 3))
        assertArrayEquals(longArrayOf(110, 10), shares["Home"])
        assertArrayEquals(longArrayOf(110, 10), shares["Work"])
        assertFalse(shares.containsKey(null))
    }

    @Test fun anUnobservedPrefixCanAlsoContainTrafficFromAnotherNetwork() {
        val shares = wifiBucketShares(0, 4, 120, 40, listOf(Session("Home", 2, 4)), WifiUsageQuery(2, 4))
        assertEquals(setOf<String?>(null), shares.keys)
        assertArrayEquals(longArrayOf(60, 20), shares[null])
    }

    @Test fun repeatedVisitsToOneNetworkAreCombinedWithoutLosingBytes() {
        val result = wifiBucketShares(0, 3, 7, 4,
            listOf(Session("Home", 0, 1), Session("Office", 1, 2), Session("Home", 2, 3)), WifiUsageQuery(0, 3))
        assertArrayEquals(longArrayOf(5, 3), result["Home"])
        assertArrayEquals(longArrayOf(2, 1), result["Office"])
    }

    @Test fun historyOutsideTheQueryDoesNotCreateNetworkShares() {
        val result = wifiBucketShares(0, 4, 100, 20,
            listOf(Session("Home", 0, 2)), WifiUsageQuery(4, 6))
        assertTrue(result.isEmpty())
    }

    @Test fun noObservedNetworkPreservesTheWholeBucketAsUnknown() {
        val result = wifiBucketShares(0, 4, 100, 20, emptyList(), WifiUsageQuery(0, 4))
        assertEquals(setOf<String?>(null), result.keys)
        assertArrayEquals(longArrayOf(100, 20), result[null])
    }

    @Test fun observedDisconnectedTimeDoesNotStealWifiBytesIntoUnknown() {
        val timeline = listOf(
            com.anonymous.network_tracker.service.WifiSessions.TimelineSegment(null, disconnected = true, start = 0, end = 90),
            com.anonymous.network_tracker.service.WifiSessions.TimelineSegment("Ahmed Moh", disconnected = false, start = 90, end = 120)
        )
        val result = com.anonymous.network_tracker.core.wifiBucketSharesFromTimeline(
            0, 120, 1_000, 200, timeline, WifiUsageQuery(0, 120)
        )
        assertEquals(setOf<String?>("Ahmed Moh"), result.keys)
        assertArrayEquals(longArrayOf(1_000, 200), result["Ahmed Moh"])
    }

    @Test fun twoNetworksSeparatedByMobileDataSplitWithoutUnknownLeakage() {
        val timeline = listOf(
            com.anonymous.network_tracker.service.WifiSessions.TimelineSegment("Home", disconnected = false, start = 0, end = 30),
            com.anonymous.network_tracker.service.WifiSessions.TimelineSegment(null, disconnected = true, start = 30, end = 90),
            com.anonymous.network_tracker.service.WifiSessions.TimelineSegment("Work", disconnected = false, start = 90, end = 120)
        )
        val result = com.anonymous.network_tracker.core.wifiBucketSharesFromTimeline(
            0, 120, 400, 100, timeline, WifiUsageQuery(0, 120)
        )
        assertEquals(setOf<String?>("Home", "Work"), result.keys)
        assertArrayEquals(longArrayOf(200, 50), result["Home"])
        assertArrayEquals(longArrayOf(200, 50), result["Work"])
    }

    @Test fun disconnectedOutsidePartialRangeDoesNotPoisonInsideNetwork() {
        val timeline = listOf(
            com.anonymous.network_tracker.service.WifiSessions.TimelineSegment(null, disconnected = true, start = 0, end = 60),
            com.anonymous.network_tracker.service.WifiSessions.TimelineSegment("Home", disconnected = false, start = 60, end = 120)
        )
        val result = com.anonymous.network_tracker.core.wifiBucketSharesFromTimeline(
            0, 120, 300, 60, timeline, WifiUsageQuery(60, 120)
        )
        assertEquals(setOf<String?>("Home"), result.keys)
        assertArrayEquals(longArrayOf(300, 60), result["Home"])
    }

    @Test fun fullyDisconnectedBucketStillPreservesBytesAsUnknown() {
        val timeline = listOf(
            com.anonymous.network_tracker.service.WifiSessions.TimelineSegment(null, disconnected = true, start = 0, end = 120)
        )
        val result = com.anonymous.network_tracker.core.wifiBucketSharesFromTimeline(
            0, 120, 300, 60, timeline, WifiUsageQuery(0, 120)
        )
        assertEquals(setOf<String?>(null), result.keys)
        assertArrayEquals(longArrayOf(300, 60), result[null])
    }

    @Test fun disconnectedAndUnobservedGapSplitOnlyAcrossPotentiallyActiveWifiTime() {
        val timeline = listOf(
            com.anonymous.network_tracker.service.WifiSessions.TimelineSegment(null, disconnected = true, start = 0, end = 30),
            // [30, 60) is an unobserved/Unknown gap!
            com.anonymous.network_tracker.service.WifiSessions.TimelineSegment("Home", disconnected = false, start = 60, end = 120)
        )
        val result = com.anonymous.network_tracker.core.wifiBucketSharesFromTimeline(
            0, 120, 900, 90, timeline, WifiUsageQuery(0, 120)
        )
        assertArrayEquals(longArrayOf(300, 30), result[null])
        assertArrayEquals(longArrayOf(600, 60), result["Home"])
    }

    @Test fun soleObservedWifiSsidRequiresCompleteCoverageAndSingleNetwork() {
        val singleWithOff = listOf(
            com.anonymous.network_tracker.service.WifiSessions.TimelineSegment(null, disconnected = true, start = 0, end = 30),
            com.anonymous.network_tracker.service.WifiSessions.TimelineSegment("Home", disconnected = false, start = 30, end = 90),
            com.anonymous.network_tracker.service.WifiSessions.TimelineSegment(null, disconnected = true, start = 90, end = 120)
        )
        assertEquals("Home", com.anonymous.network_tracker.core.soleObservedWifiSsid(0, 120, singleWithOff))

        val withUnknownGap = listOf(
            com.anonymous.network_tracker.service.WifiSessions.TimelineSegment("Home", disconnected = false, start = 30, end = 120)
        )
        assertNull(com.anonymous.network_tracker.core.soleObservedWifiSsid(0, 120, withUnknownGap))

        val twoNetworks = listOf(
            com.anonymous.network_tracker.service.WifiSessions.TimelineSegment("Home", disconnected = false, start = 0, end = 60),
            com.anonymous.network_tracker.service.WifiSessions.TimelineSegment("Work", disconnected = false, start = 60, end = 120)
        )
        assertNull(com.anonymous.network_tracker.core.soleObservedWifiSsid(0, 120, twoNetworks))

        val allOff = listOf(
            com.anonymous.network_tracker.service.WifiSessions.TimelineSegment(null, disconnected = true, start = 0, end = 120)
        )
        assertNull(com.anonymous.network_tracker.core.soleObservedWifiSsid(0, 120, allOff))
    }
}
