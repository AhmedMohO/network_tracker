package com.anonymous.network_tracker.service

internal fun normalizeWifiSsid(raw: String?): String? {
    if (raw == null) return null
    // AOSP emits unquoted "0x" for an empty/hidden 0-byte SSID on some Android versions.
    if (raw == "0x") return null
    val unquoted = raw.removeSurrounding("\"")
    if (unquoted.isBlank()) return null
    if (unquoted.equals("<unknown ssid>", ignoreCase = true)) return null
    if (unquoted.all { it == '\u0000' }) return null
    return unquoted
}

internal fun connectedWifiSsid(networkCount: Int, readName: () -> String?): String? =
    if (networkCount == 1) normalizeWifiSsid(readName()) else null

internal fun resolveConnectedWifiSsid(
    perNetworkSsids: Collection<String?>,
    fallbackRead: () -> String?
): String? {
    if (perNetworkSsids.isEmpty()) return null
    if (perNetworkSsids.size == 1) {
        return normalizeWifiSsid(perNetworkSsids.first()) ?: normalizeWifiSsid(fallbackRead())
    }
    val normalized = perNetworkSsids.map(::normalizeWifiSsid)
    if (normalized.any { it == null }) return null
    return normalized.distinct().singleOrNull()
}

sealed class WifiObservation {
    data class Connected(val ssid: String) : WifiObservation()
    data object Disconnected : WifiObservation()
    data object Unknown : WifiObservation()
}

enum class WifiResolutionReason {
    RESOLVED,
    DISCONNECTED,
    PERMISSION_DENIED,
    BACKGROUND_LOCATION_MISSING,
    LOCATION_SERVICES_OFF,
    CONCURRENT_AMBIGUOUS,
    HIDDEN_OR_REDACTED,
    TRANSIENT_PENDING,
    OBSERVER_UNAVAILABLE
}

data class WifiDiagnostics(
    val enabled: Boolean,
    val observing: Boolean,
    val activeWifiCount: Int,
    val hasResolvedSsid: Boolean,
    val lastReason: WifiResolutionReason,
    val hasLocationPermission: Boolean,
    val locationEnabled: Boolean,
    val hasBackgroundLocation: Boolean,
    val lastTransitionAt: Long
)

internal sealed class WifiTrackerDecision {
    data object NoChange : WifiTrackerDecision()
    data class Record(val at: Long, val observation: WifiObservation) : WifiTrackerDecision()
    data class ResolvePending(val at: Long, val pendingSince: Long, val ssid: String) : WifiTrackerDecision()
}

/**
 * Tracks active Wi-Fi [Network] instances by identity so that:
 * - Each network's resolved SSID is strictly bound to that network handle and never leaks to a
 *   subsequent connection after [onLost].
 * - Redacted capability updates (e.g. background/Doze RSSI updates) on an already-resolved
 *   continuous network do not wipe out its known SSID.
 * - Unresolved sole-network intervals can be retroactively resolved from the exact timestamp the
 *   network became the sole active Wi-Fi connection, once Android exposes its SSID.
 * - Repeated identical callbacks (e.g. RSSI fluctuations) produce [WifiTrackerDecision.NoChange]
 *   with zero storage I/O.
 */
internal class WifiNetworkTracker<T : Any> {
    private data class Entry(
        val firstSeenAt: Long,
        var ssid: String? = null
    )

    private val active = LinkedHashMap<T, Entry>()
    private var soleUnresolvedNetwork: T? = null
    private var soleUnresolvedSince: Long? = null
    var lastPublished: WifiObservation? = null
        private set

    val activeCount: Int get() = active.size
    val activeKeys: Set<T> get() = active.keys.toSet()

    fun hasUnresolvedActiveNetwork(): Boolean = active.values.any { it.ssid == null }

    fun needsRetry(): Boolean = active.isNotEmpty() && evaluateObservation() == WifiObservation.Unknown

    fun hasConcurrentAmbiguity(): Boolean {
        if (active.size <= 1) return false
        val names = active.values.map { it.ssid }
        return names.any { it == null } || names.distinct().size > 1
    }

    fun hasResolvedSsid(): Boolean = evaluateObservation() is WifiObservation.Connected

    fun seedInitial(
        at: Long,
        networks: Map<T, String?>,
        canFallback: Boolean,
        fallbackRead: () -> String?
    ): WifiTrackerDecision {
        active.clear()
        soleUnresolvedNetwork = null
        soleUnresolvedSince = null
        for ((net, rawSsid) in networks) {
            active[net] = Entry(firstSeenAt = at, ssid = normalizeWifiSsid(rawSsid))
        }
        if (active.size == 1) {
            val sole = active.values.first()
            if (sole.ssid == null && canFallback) {
                sole.ssid = normalizeWifiSsid(fallbackRead())
            }
        }
        return decide(at, forceInitial = true)
    }

    fun onAvailable(
        network: T,
        at: Long,
        capabilitySsid: String?,
        canFallback: Boolean,
        fallbackRead: () -> String?
    ): WifiTrackerDecision {
        val entry = active.getOrPut(network) { Entry(firstSeenAt = at) }
        val incoming = normalizeWifiSsid(capabilitySsid)
        if (incoming != null) {
            entry.ssid = incoming
        } else if (entry.ssid == null && active.size == 1 && canFallback) {
            entry.ssid = normalizeWifiSsid(fallbackRead())
        }
        return decide(at, forceInitial = false)
    }

    fun onCapabilitiesChanged(
        network: T,
        at: Long,
        isWifi: Boolean,
        capabilitySsid: String?,
        canFallback: Boolean,
        fallbackRead: () -> String?
    ): WifiTrackerDecision {
        if (!isWifi) return onLost(network, at)
        val entry = active.getOrPut(network) { Entry(firstSeenAt = at) }
        val incoming = normalizeWifiSsid(capabilitySsid)
        if (incoming != null) {
            entry.ssid = incoming
        } else if (entry.ssid == null && active.size == 1 && canFallback) {
            entry.ssid = normalizeWifiSsid(fallbackRead())
        }
        // If entry.ssid was already resolved for this same Network handle and a later callback
        // delivers a redacted/null SSID (e.g. background RSSI update), preserve entry.ssid until
        // onLost or a different valid SSID arrives.
        return decide(at, forceInitial = false)
    }

    fun onLost(network: T, at: Long): WifiTrackerDecision {
        val removed = active.remove(network)
        if (soleUnresolvedNetwork == network) {
            soleUnresolvedNetwork = null
            soleUnresolvedSince = null
        }
        if (removed == null && lastPublished != null) return WifiTrackerDecision.NoChange
        return decide(at, forceInitial = false)
    }

    fun onRecheck(
        at: Long,
        snapshot: Map<T, String?>?,
        canFallback: Boolean,
        fallbackRead: () -> String?
    ): WifiTrackerDecision {
        if (snapshot != null) {
            // Remove networks that disappeared without delivering onLost, and add any missed ones.
            val vanished = active.keys.filter { it !in snapshot.keys }
            for (net in vanished) {
                active.remove(net)
                if (soleUnresolvedNetwork == net) {
                    soleUnresolvedNetwork = null
                    soleUnresolvedSince = null
                }
            }
            for ((net, rawSsid) in snapshot) {
                val entry = active.getOrPut(net) { Entry(firstSeenAt = at) }
                val incoming = normalizeWifiSsid(rawSsid)
                if (incoming != null) entry.ssid = incoming
            }
        }
        if (active.size == 1 && canFallback) {
            val sole = active.values.first()
            if (sole.ssid == null) {
                val fallback = normalizeWifiSsid(fallbackRead())
                if (fallback != null) sole.ssid = fallback
            }
        }
        return decide(at, forceInitial = lastPublished == null)
    }

    fun clear() {
        active.clear()
        soleUnresolvedNetwork = null
        soleUnresolvedSince = null
        lastPublished = null
    }

    private fun evaluateObservation(): WifiObservation {
        if (active.isEmpty()) return WifiObservation.Disconnected
        if (active.size == 1) {
            val ssid = active.values.first().ssid
            return if (ssid != null) WifiObservation.Connected(ssid) else WifiObservation.Unknown
        }
        val ssids = active.values.map { it.ssid }
        if (ssids.any { it == null }) return WifiObservation.Unknown
        val unique = ssids.distinct()
        return if (unique.size == 1) WifiObservation.Connected(unique.single()!!) else WifiObservation.Unknown
    }

    private fun decide(at: Long, forceInitial: Boolean): WifiTrackerDecision {
        val next = evaluateObservation()

        // Check if a sole continuously-tracked unresolved network just resolved its SSID.
        if (next is WifiObservation.Connected && active.size == 1) {
            val soleKey = active.keys.first()
            val pendingSince = soleUnresolvedSince
            if (soleUnresolvedNetwork == soleKey && pendingSince != null && lastPublished == WifiObservation.Unknown) {
                soleUnresolvedNetwork = null
                soleUnresolvedSince = null
                lastPublished = next
                return WifiTrackerDecision.ResolvePending(at = at, pendingSince = pendingSince, ssid = next.ssid)
            }
        }

        // Update sole-unresolved tracking.
        if (active.size == 1 && next == WifiObservation.Unknown) {
            val soleKey = active.keys.first()
            if (soleUnresolvedNetwork != soleKey) {
                soleUnresolvedNetwork = soleKey
                soleUnresolvedSince = at
            }
        } else {
            soleUnresolvedNetwork = null
            soleUnresolvedSince = null
        }

        if (!forceInitial && next == lastPublished) return WifiTrackerDecision.NoChange
        lastPublished = next
        return WifiTrackerDecision.Record(at = at, observation = next)
    }
}
