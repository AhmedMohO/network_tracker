package com.anonymous.network_tracker

import com.anonymous.network_tracker.service.WifiSessionLog
import com.anonymous.network_tracker.service.WifiSessions
import org.junit.Assert.*
import org.junit.Test

class WifiSessionLogTest {
    private val history = WifiSessionLog("[]", 0)

    @Test fun quietConnectionStaysOpenUntilTheDisconnectCallback() {
        history.record(3_600_000L, "Home")
        history.record(36_000_000L, null)
        assertEquals(listOf(WifiSessions.Session("Home", 3_600_000L, 36_000_000L)),
            history.sessions(0, 40_000_000L, 40_000_000L))
    }

    @Test fun openingAfterHoursOnTheSameWifiKeepsOneTransition() {
        history.record(3_600_000L, "Home")
        val initialTransitions = history.transitions
        history.recheck(36_000_000L, "Home")
        assertEquals(initialTransitions, history.transitions)
        assertEquals(36_000_000L, history.lastSeen)
    }

    @Test fun openingOnAnotherNetworkLeavesTheMissedSwitchUnattributed() {
        history.record(3_600_000L, "Home")
        history.recheck(4_500_000L, "Home")
        history.recheck(5_400_000L, "Cafe")
        assertEquals(listOf(
            WifiSessions.Session("Home", 3_600_000L, 4_500_000L),
            WifiSessions.Session("Cafe", 5_400_000L, 6_000_000L)
        ), history.sessions(0, 6_000_000L, 6_000_000L))
    }

    @Test fun openingWithoutAReadableNameDoesNotExtendThePreviousNetwork() {
        history.record(3_600_000L, "Home")
        history.recheck(4_500_000L, "Home")
        history.recheck(5_400_000L, null)
        assertEquals(listOf(WifiSessions.Session("Home", 3_600_000L, 4_500_000L)),
            history.sessions(0, 6_000_000L, 6_000_000L))
    }

    @Test fun restartingOnTheSameNetworkDoesNotFillTheUnobservedGap() {
        history.record(3_600_000L, "Home")
        history.recheck(4_500_000L, "Home")
        history.interrupt(5_400_000L)
        history.record(5_400_000L, "Home")
        assertEquals(listOf(
            WifiSessions.Session("Home", 3_600_000L, 4_500_000L),
            WifiSessions.Session("Home", 5_400_000L, 6_000_000L)
        ), history.sessions(0, 6_000_000L, 6_000_000L))
    }

    @Test fun restartingAfterALongOutageClosesAtTheLastObservation() {
        history.record(3_600_000L, "Home")
        history.recheck(4_500_000L, "Home")
        history.interrupt(36_000_000L)
        assertEquals(listOf(WifiSessions.Session("Home", 3_600_000L, 4_500_000L)),
            history.sessions(0, 39_600_000L, 39_600_000L))
        assertEquals(listOf("Home"), history.knownNetworks())
    }

    @Test fun aCheckpointPreservesQuietHoursAfterRestartWithoutAddingATransition() {
        history.record(3_600_000L, "Home")
        val original = history.transitions
        history.checkpoint(36_000_000L)
        assertEquals(original, history.transitions)

        val restored = WifiSessionLog(history.transitions, history.lastSeen)
        restored.interrupt(39_600_000L)
        assertEquals(listOf(WifiSessions.Session("Home", 3_600_000L, 36_000_000L)),
            restored.sessions(0, 39_600_000L, 39_600_000L))
    }

    @Test fun settingTheClockForwardPreservesTheQuietSessionBeforeTheJump() {
        history.record(3_600_000L, "Home")
        history.clockChanged(oldAt = 36_000_000L, newAt = 122_400_000L)
        assertEquals(listOf(
            WifiSessions.Session("Home", 3_600_000L, 36_000_000L),
            WifiSessions.Session("Home", 122_400_000L, 126_000_000L)
        ), history.sessions(0, 126_000_000L, 126_000_000L))
    }

    @Test fun settingTheClockBackRemovesTransitionsInTheRepeatedTime() {
        history.record(3_600_000L, "Home")
        history.record(7_200_000L, "Cafe")
        history.clockChanged(oldAt = 9_000_000L, newAt = 5_400_000L)
        assertEquals(listOf(
            WifiSessions.Session("Home", 3_600_000L, 5_400_000L),
            WifiSessions.Session("Cafe", 5_400_000L, 6_000_000L)
        ), history.sessions(0, 6_000_000L, 6_000_000L))
    }

    @Test fun restartAfterClockRollbackCanObserveTheCurrentNetwork() {
        history.record(3_600_000L, "Home")
        history.record(7_200_000L, "Cafe")
        history.interrupt(5_400_000L)
        history.record(5_400_000L, "Office")
        assertEquals(listOf(
            WifiSessions.Session("Home", 3_600_000L, 5_400_000L),
            WifiSessions.Session("Office", 5_400_000L, 6_000_000L)
        ), history.sessions(0, 6_000_000L, 6_000_000L))
    }

    @Test fun legacyTransitionsKeepTheirNamesAndSessionBoundaries() {
        val saved = WifiSessionLog("""[{"at":3600000,"ssid":"Home"},{"at":5400000,"ssid":null}]""", 5_400_000L)
        assertEquals(listOf(WifiSessions.Session("Home", 3_600_000L, 5_400_000L)),
            saved.sessions(0, 7_200_000L, 7_200_000L))
        assertEquals(listOf("Home"), saved.knownNetworks())
    }

    @Test
    fun aQuietWatchedConnectionIsIncludedInUsageReads() {
        history.record(3_600_000L, "Home")
        assertEquals(listOf(WifiSessions.Session("Home", 3_600_000L, 39_600_000L)),
            history.sessions(0, 39_600_000L, 39_600_000L))
    }

    @Test
    fun switchingAfterHoursClosesTheOldSessionAtTheCallback() {
        history.record(3_600_000L, "Home")
        history.record(36_000_000L, "Cafe")

        assertEquals(
            listOf(
                WifiSessions.Session("Home", 3_600_000L, 36_000_000L),
                WifiSessions.Session("Cafe", 36_000_000L, 39_600_000L)
            ),
            history.sessions(0, 39_600_000L, 39_600_000L)
        )
    }

    @Test
    fun anOrderlyShutdownKeepsTheSessionThroughShutdownAfterRestart() {
        history.record(3_600_000L, "Home")
        history.record(36_000_000L, null)
        val rebooted = WifiSessionLog(history.transitions, history.lastSeen)
        rebooted.interrupt(37_800_000L)
        rebooted.record(37_800_000L, "Home")

        assertEquals(
            listOf(WifiSessions.Session("Home", 3_600_000L, 36_000_000L),
                WifiSessions.Session("Home", 37_800_000L, 39_600_000L)),
            rebooted.sessions(0, 39_600_000L, 39_600_000L)
        )
    }

    @Test
    fun confirmingTheSameNetworkKeepsAContinuousSession() {
        history.record(3_600_000L, "Home")
        history.record(5_400_000L, "Home")
        history.record(7_200_000L, "Home")

        assertEquals(
            listOf(WifiSessions.Session("Home", 3_600_000L, 9_000_000L)),
            history.sessions(0, 9_000_000L, 9_000_000L)
        )
    }

    @Test
    fun normalNetworkChangesKeepTheirObservedBoundary() {
        history.record(3_600_000L, "Home")
        history.record(5_400_000L, "Cafe")

        assertEquals(
            listOf(
                WifiSessions.Session("Home", 3_600_000L, 5_400_000L),
                WifiSessions.Session("Cafe", 5_400_000L, 7_200_000L)
            ),
            history.sessions(0, 7_200_000L, 7_200_000L)
        )
    }

    @Test fun clockRollbackAcceptsTheCurrentNetworkAndDropsAmbiguousFutureTransitions() {
        history.record(3_600_000L, "Home")
        history.record(7_200_000L, "Cafe")
        history.record(5_400_000L, "Office")
        assertEquals(listOf(
            WifiSessions.Session("Home", 3_600_000L, 5_400_000L),
            WifiSessions.Session("Office", 5_400_000L, 6_000_000L)
        ), history.sessions(0, 6_000_000L, 6_000_000L))
    }

    @Test fun rollbackInsideAnUnchangedSessionDoesNotKeepItsOldFutureStart() {
        history.record(7_200_000L, "Home")
        history.record(3_600_000L, "Home")
        assertEquals(listOf(WifiSessions.Session("Home", 3_600_000L, 5_400_000L)),
            history.sessions(0, 5_400_000L, 5_400_000L))
    }

    @Test fun anUnreadableSsidClosesTheNamedSessionInsteadOfExtendingIt() {
        history.record(3_600_000L, "Home")
        history.record(5_400_000L, "Home")
        history.record(6_000_000L, null)
        history.record(6_600_000L, null)
        assertEquals(listOf(WifiSessions.Session("Home", 3_600_000L, 6_000_000L)),
            history.sessions(0, 7_200_000L, 7_200_000L))
    }

    @Test fun disconnectedStateIsPreservedInTimelineAndClosedOnInterrupt() {
        history.recordState(1_000L, com.anonymous.network_tracker.service.WifiObservation.Disconnected)
        history.recordState(2_000L, com.anonymous.network_tracker.service.WifiObservation.Connected("Home"))
        history.recordState(3_000L, com.anonymous.network_tracker.service.WifiObservation.Disconnected)
        history.checkpoint(4_000L)
        history.interrupt(8_000L)

        assertEquals(
            listOf(
                WifiSessions.TimelineSegment(null, disconnected = true, start = 1_000L, end = 2_000L),
                WifiSessions.TimelineSegment("Home", disconnected = false, start = 2_000L, end = 3_000L),
                WifiSessions.TimelineSegment(null, disconnected = true, start = 3_000L, end = 4_000L)
            ),
            history.timeline(0, 10_000L, 10_000L)
        )
    }

    @Test fun resolvePendingBackfillsContinuousUnresolvedIntervalFromExactStart() {
        history.recordState(1_000L, com.anonymous.network_tracker.service.WifiObservation.Disconnected)
        history.recordState(2_000L, com.anonymous.network_tracker.service.WifiObservation.Unknown)
        history.resolvePending(at = 5_000L, since = 2_000L, ssid = "Ahmed Moh")

        assertEquals(
            listOf(WifiSessions.Session("Ahmed Moh", 2_000L, 10_000L)),
            history.sessions(0, 10_000L, 10_000L)
        )
        assertEquals(5_000L, history.lastSeen)
    }

    @Test fun resolvePendingPreservesEarlierOverlapBeforeSoleNetworkStarted() {
        history.recordState(1_000L, com.anonymous.network_tracker.service.WifiObservation.Connected("Home"))
        history.recordState(2_000L, com.anonymous.network_tracker.service.WifiObservation.Unknown)
        // Sole network started at 2_500L after Home dropped; 2_000..2_500 stays Unknown.
        history.resolvePending(at = 3_000L, since = 2_500L, ssid = "Cafe")

        assertEquals(
            listOf(
                WifiSessions.Session("Home", 1_000L, 2_000L),
                WifiSessions.Session("Cafe", 2_500L, 5_000L)
            ),
            history.sessions(0, 5_000L, 5_000L)
        )
    }

    @Test fun resolvePendingRefusesToBackfillAcrossInterruptOrClockRollback() {
        history.recordState(2_000L, com.anonymous.network_tracker.service.WifiObservation.Unknown)
        history.interrupt(4_000L)
        history.resolvePending(at = 5_000L, since = 2_000L, ssid = "Home")
        assertEquals(
            listOf(WifiSessions.Session("Home", 5_000L, 6_000L)),
            history.sessions(0, 6_000L, 6_000L)
        )
    }

    @Test fun clockForwardJumpPreservesDisconnectedStateAfterJump() {
        history.recordState(1_000L, com.anonymous.network_tracker.service.WifiObservation.Disconnected)
        history.clockChanged(oldAt = 5_000L, newAt = 20_000L)
        assertEquals(
            listOf(
                WifiSessions.TimelineSegment(null, disconnected = true, start = 1_000L, end = 5_000L),
                WifiSessions.TimelineSegment(null, disconnected = true, start = 20_000L, end = 25_000L)
            ),
            history.timeline(0, 25_000L, 25_000L)
        )
    }
}
