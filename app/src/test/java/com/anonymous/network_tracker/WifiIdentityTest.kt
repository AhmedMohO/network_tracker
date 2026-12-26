package com.anonymous.network_tracker

import com.anonymous.network_tracker.service.WifiNetworkTracker
import com.anonymous.network_tracker.service.WifiObservation
import com.anonymous.network_tracker.service.WifiTrackerDecision
import com.anonymous.network_tracker.service.connectedWifiSsid
import com.anonymous.network_tracker.service.normalizeWifiSsid
import com.anonymous.network_tracker.service.resolveConnectedWifiSsid
import org.junit.Assert.*
import org.junit.Test

class WifiIdentityTest {
    @Test fun disconnectedWifiNeverReusesACachedNetworkName() {
        assertNull(connectedWifiSsid(0) { error("Disconnected Wi-Fi must not read a name") })
        assertNull(resolveConnectedWifiSsid(emptyList()) { error("Disconnected Wi-Fi must not read fallback") })
    }

    @Test fun oneConnectedNetworkReadsItsNameOnce() {
        var reads = 0
        assertEquals("Home", connectedWifiSsid(1) { reads++; "\"Home\"" })
        assertEquals(1, reads)
    }

    @Test fun ambiguousConcurrentNetworksStayUnknown() {
        assertNull(connectedWifiSsid(2) { error("Android cannot identify both networks with one name read") })
        assertNull(resolveConnectedWifiSsid(listOf("\"Home\"", "\"Work\"")) { error("Must not read fallback") })
        assertNull(resolveConnectedWifiSsid(listOf("\"Home\"", null)) { error("Must not read fallback") })
    }

    @Test fun concurrentNetworksWithIdenticalSsidResolveCleanly() {
        assertEquals(
            "Ahmed Moh",
            resolveConnectedWifiSsid(listOf("\"Ahmed Moh\"", "\"Ahmed Moh\"")) { error("Must not read fallback") }
        )
    }

    @Test fun onlyOneSurroundingPairOfQuotesIsRemovedFromTheSsid() {
        assertEquals("\"Cafe\"", normalizeWifiSsid("\"\"Cafe\"\""))
        assertEquals("Cafe", normalizeWifiSsid("\"Cafe\""))
        assertEquals("Cafe", normalizeWifiSsid("Cafe"))
        assertEquals("Aura Cafe☕", normalizeWifiSsid("\"Aura Cafe☕\""))
        assertNull(normalizeWifiSsid("\"<unknown ssid>\""))
        assertNull(normalizeWifiSsid("<UNKNOWN SSID>"))
        assertNull(normalizeWifiSsid("0x"))
        assertEquals("0x", normalizeWifiSsid("\"0x\""))
        assertNull(normalizeWifiSsid("\u0000\u0000"))
        assertNull(normalizeWifiSsid("   "))
        assertNull(normalizeWifiSsid(null))
    }

    @Test fun trackerInitialSeedRecordsDisconnectedWhenWifiNotConnected() {
        val tracker = WifiNetworkTracker<String>()
        val decision = tracker.seedInitial(1_000L, emptyMap(), canFallback = true) {
            error("Must not read WifiManager when disconnected")
        }
        assertEquals(WifiTrackerDecision.Record(1_000L, WifiObservation.Disconnected), decision)
        assertFalse(tracker.needsRetry())
    }

    @Test fun trackerResolvesDelayedSsidAndBackfillsSoleContinuousNetwork() {
        val tracker = WifiNetworkTracker<String>()
        assertEquals(
            WifiTrackerDecision.Record(1_000L, WifiObservation.Unknown),
            tracker.onAvailable("net1", 1_000L, capabilitySsid = null, canFallback = false) { null }
        )
        assertTrue(tracker.needsRetry())

        // Capabilities arrive shortly later with the real SSID.
        assertEquals(
            WifiTrackerDecision.ResolvePending(at = 1_250L, pendingSince = 1_000L, ssid = "Ahmed Moh"),
            tracker.onCapabilitiesChanged("net1", 1_250L, isWifi = true, capabilitySsid = "\"Ahmed Moh\"", canFallback = false) { null }
        )
        assertFalse(tracker.needsRetry())
    }

    @Test fun trackerPreservesResolvedSsidOnRedactedRssiUpdatesAndAvoidsDuplicateWrites() {
        val tracker = WifiNetworkTracker<String>()
        assertEquals(
            WifiTrackerDecision.Record(1_000L, WifiObservation.Connected("Ahmed Moh")),
            tracker.onCapabilitiesChanged("net1", 1_000L, isWifi = true, capabilitySsid = "\"Ahmed Moh\"", canFallback = false) { null }
        )
        // Subsequent RSSI update in background returns redacted "<unknown ssid>".
        var fallbackCalls = 0
        assertEquals(
            WifiTrackerDecision.NoChange,
            tracker.onCapabilitiesChanged("net1", 5_000L, isWifi = true, capabilitySsid = "\"<unknown ssid>\"", canFallback = true) {
                fallbackCalls++
                null
            }
        )
        assertEquals(0, fallbackCalls)
    }

    @Test fun trackerNeverLeaksPreviousSsidToANewNetworkAfterDisconnect() {
        val tracker = WifiNetworkTracker<String>()
        tracker.onCapabilitiesChanged("net1", 1_000L, isWifi = true, capabilitySsid = "\"Home\"", canFallback = false) { null }
        assertEquals(
            WifiTrackerDecision.Record(2_000L, WifiObservation.Disconnected),
            tracker.onLost("net1", 2_000L)
        )
        // New network connects while background location is unavailable.
        assertEquals(
            WifiTrackerDecision.Record(3_000L, WifiObservation.Unknown),
            tracker.onAvailable("net2", 3_000L, capabilitySsid = null, canFallback = false) { null }
        )
        assertFalse(tracker.hasResolvedSsid())
        // User opens app later while still on net2; recovery backfills ONLY from 3_000L (net2 start).
        assertEquals(
            WifiTrackerDecision.ResolvePending(at = 10_000L, pendingSince = 3_000L, ssid = "White Knight"),
            tracker.onRecheck(10_000L, snapshot = mapOf("net2" to null), canFallback = true) { "\"White Knight\"" }
        )
    }

    @Test fun trackerHandlesMakeBeforeBreakSwitchingWithoutMisattribution() {
        val tracker = WifiNetworkTracker<String>()
        assertEquals(
            WifiTrackerDecision.Record(1_000L, WifiObservation.Connected("Home")),
            tracker.onCapabilitiesChanged("net1", 1_000L, isWifi = true, capabilitySsid = "\"Home\"", canFallback = false) { null }
        )
        // net2 comes up before net1 is lost, initially unresolved.
        assertEquals(
            WifiTrackerDecision.Record(2_000L, WifiObservation.Unknown),
            tracker.onAvailable("net2", 2_000L, capabilitySsid = null, canFallback = true) { "\"Home\"" }
        )
        assertTrue(tracker.hasConcurrentAmbiguity())
        // net1 is lost; net2 is still unresolved and ONLY becomes sole network at 2_500L.
        assertEquals(WifiTrackerDecision.NoChange, tracker.onLost("net1", 2_500L))
        // net2 resolves at 3_000L -> backfill starts at 2_500L (NOT 2_000L when net1 was still active!).
        assertEquals(
            WifiTrackerDecision.ResolvePending(at = 3_000L, pendingSince = 2_500L, ssid = "Cafe"),
            tracker.onCapabilitiesChanged("net2", 3_000L, isWifi = true, capabilitySsid = "\"Cafe\"", canFallback = false) { null }
        )
    }

    @Test fun trackerHandlesDualBandRoamOnSameSsidSeamlessly() {
        val tracker = WifiNetworkTracker<String>()
        assertEquals(
            WifiTrackerDecision.Record(1_000L, WifiObservation.Connected("Ahmed Moh")),
            tracker.onCapabilitiesChanged("net1", 1_000L, isWifi = true, capabilitySsid = "\"Ahmed Moh\"", canFallback = false) { null }
        )
        assertEquals(
            WifiTrackerDecision.NoChange,
            tracker.onCapabilitiesChanged("net2", 2_000L, isWifi = true, capabilitySsid = "\"Ahmed Moh\"", canFallback = false) { null }
        )
        assertEquals(WifiTrackerDecision.NoChange, tracker.onLost("net1", 2_500L))
        assertEquals(1, tracker.activeCount)
    }

    @Test fun trackerHandlesOutOfOrderCallbacksAndRecheckReconciliation() {
        val tracker = WifiNetworkTracker<String>()
        // onLost before any onAvailable does nothing once seeded; before seeding it emits Disconnected.
        assertEquals(WifiTrackerDecision.Record(500L, WifiObservation.Disconnected), tracker.onLost("ghost", 500L))
        assertEquals(WifiTrackerDecision.NoChange, tracker.onLost("ghost2", 600L))

        // onCapabilitiesChanged arrives before onAvailable.
        assertEquals(
            WifiTrackerDecision.Record(1_000L, WifiObservation.Connected("Office")),
            tracker.onCapabilitiesChanged("net1", 1_000L, isWifi = true, capabilitySsid = "\"Office\"", canFallback = false) { null }
        )
        assertEquals(
            WifiTrackerDecision.NoChange,
            tracker.onAvailable("net1", 1_010L, capabilitySsid = null, canFallback = true) { null }
        )
        // Network loses Wi-Fi transport (e.g. capability change) -> transitions to Disconnected.
        assertEquals(
            WifiTrackerDecision.Record(2_000L, WifiObservation.Disconnected),
            tracker.onCapabilitiesChanged("net1", 2_000L, isWifi = false, capabilitySsid = null, canFallback = false) { null }
        )
    }

    @Test fun trackerRecheckRemovesStaleNetworkThatMissedOnLost() {
        val tracker = WifiNetworkTracker<String>()
        tracker.onCapabilitiesChanged("net1", 1_000L, isWifi = true, capabilitySsid = "\"Home\"", canFallback = false) { null }
        assertEquals(
            WifiTrackerDecision.Record(5_000L, WifiObservation.Disconnected),
            tracker.onRecheck(5_000L, snapshot = emptyMap(), canFallback = true) { "\"Home\"" }
        )
        assertEquals(0, tracker.activeCount)
    }
}
