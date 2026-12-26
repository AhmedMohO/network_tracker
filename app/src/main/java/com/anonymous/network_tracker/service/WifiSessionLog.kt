package com.anonymous.network_tracker.service

import org.json.JSONArray
import org.json.JSONObject

internal class WifiSessionLog(raw: String?, seen: Long) {
    private var log = try { JSONArray(raw ?: "[]") } catch (_: Exception) { JSONArray() }
    var lastSeen: Long = seen
        private set
    var mutationCount: Long = 0L
        private set
    val transitions: String get() = log.toString()

    private fun entryState(entry: JSONObject?): WifiObservation? {
        if (entry == null) return null
        val ssid = if (entry.isNull("ssid")) null else entry.optString("ssid").takeIf { it.isNotBlank() }
        return when {
            ssid != null -> WifiObservation.Connected(ssid)
            entry.optBoolean("off", false) -> WifiObservation.Disconnected
            else -> WifiObservation.Unknown
        }
    }

    private fun entryObject(at: Long, state: WifiObservation): JSONObject = when (state) {
        is WifiObservation.Connected -> JSONObject().put("at", at).put("ssid", state.ssid)
        WifiObservation.Disconnected -> JSONObject().put("at", at).put("ssid", JSONObject.NULL).put("off", true)
        WifiObservation.Unknown -> JSONObject().put("at", at).put("ssid", JSONObject.NULL)
    }

    fun checkpoint(at: Long) {
        lastSeen = maxOf(at, lastSeen)
    }

    fun clockChanged(oldAt: Long, newAt: Long) {
        val last = log.optJSONObject(log.length() - 1)
        val previousState = entryState(last) ?: WifiObservation.Unknown
        recordState(minOf(oldAt, newAt), WifiObservation.Unknown)
        recordState(newAt, previousState)
    }

    fun recheck(at: Long, ssid: String?) {
        val normalized = ssid?.takeIf { it.isNotBlank() }
        val next = if (normalized != null) WifiObservation.Connected(normalized) else WifiObservation.Unknown
        recheckState(at, next)
    }

    fun recheckState(at: Long, state: WifiObservation) {
        val last = log.optJSONObject(log.length() - 1)
        val lastState = entryState(last)
        if (lastState != null && lastState != WifiObservation.Unknown && lastState != state) {
            // A snapshot can see the new state but cannot date a missed transition.
            interrupt(at)
        }
        recordState(at, state)
    }

    fun interrupt(at: Long) {
        val last = log.optJSONObject(log.length() - 1)
        val lastState = entryState(last)
        if (last != null && lastState != null && lastState != WifiObservation.Unknown) {
            // A restarted observer cannot prove which network was used after its last observation.
            recordState(minOf(at, maxOf(last.getLong("at"), lastSeen)), WifiObservation.Unknown)
        }
        recordState(at, WifiObservation.Unknown)
        // Always stamp an Unknown boundary at `at` so pending backfill cannot cross a restart.
        val tail = log.optJSONObject(log.length() - 1)
        if (tail == null || tail.getLong("at") < at) {
            log.put(entryObject(at, WifiObservation.Unknown))
            mutationCount++
            trim(at)
        }
    }

    private fun markSeen(at: Long) {
        if (at < lastSeen) {
            // Wall-clock ranges now overlap; retain only history before the new observation.
            while (log.length() > 0 && log.getJSONObject(log.length() - 1).getLong("at") >= at) {
                log.remove(log.length() - 1)
            }
            log.put(entryObject(at, WifiObservation.Unknown))
            mutationCount++
            trim(at)
        }
        lastSeen = at
    }

    fun record(at: Long, ssid: String?) {
        val normalized = ssid?.takeIf { it.isNotBlank() }
        recordState(at, if (normalized != null) WifiObservation.Connected(normalized) else WifiObservation.Unknown)
    }

    fun recordState(at: Long, state: WifiObservation) {
        markSeen(at)
        val normalized = when (state) {
            is WifiObservation.Connected -> state.ssid.takeIf { it.isNotBlank() }
                ?.let { WifiObservation.Connected(it) } ?: WifiObservation.Unknown
            else -> state
        }
        if (log.length() > 0) {
            val last = log.getJSONObject(log.length() - 1)
            val lastState = entryState(last)
            val lastAt = last.getLong("at")
            if (lastState == normalized) return
            if (at < lastAt) return
            if (at == lastAt) {
                log.remove(log.length() - 1)
                mutationCount++
                // Coalesce if removing the same-timestamp entry exposes an identical state.
                if (log.length() > 0 && entryState(log.getJSONObject(log.length() - 1)) == normalized) {
                    return
                }
            }
        }
        log.put(entryObject(at, normalized))
        mutationCount++
        trim(at)
    }

    /**
     * Retroactively resolves a continuously-observed unresolved interval starting at [since]
     * when the same sole active Wi-Fi network resolves to [ssid] at [at].
     *
     * Refuses to backfill if a clock rollback, interrupt, or newer transition occurred after [since].
     */
    fun resolvePending(at: Long, since: Long, ssid: String) {
        val normalized = ssid.takeIf { it.isNotBlank() } ?: return
        if (at < lastSeen || since > at || log.length() == 0) {
            recordState(at, WifiObservation.Connected(normalized))
            return
        }
        val last = log.getJSONObject(log.length() - 1)
        val lastState = entryState(last)
        val lastAt = last.getLong("at")
        if (lastState != WifiObservation.Unknown || since < lastAt) {
            recordState(at, WifiObservation.Connected(normalized))
            return
        }
        val resolved = WifiObservation.Connected(normalized)
        if (since == lastAt) {
            log.remove(log.length() - 1)
            // Merge cleanly if the entry immediately before lastAt was already the same SSID.
            if (log.length() == 0 || entryState(log.getJSONObject(log.length() - 1)) != resolved) {
                log.put(entryObject(since, resolved))
            }
        } else {
            // Keep [lastAt, since) as Unknown (e.g. concurrent overlap before sole network) and
            // start the resolved session at [since].
            log.put(entryObject(since, resolved))
        }
        mutationCount++
        lastSeen = maxOf(lastSeen, at)
        trim(at)
    }

    private fun trim(now: Long) {
        val cutoff = now - RETENTION_MS
        var dropCount = 0
        while (dropCount < log.length() - 1 && log.getJSONObject(dropCount + 1).getLong("at") < cutoff) {
            dropCount++
        }
        val excess = (log.length() - dropCount) - MAX_ENTRIES
        if (excess > 0) dropCount += excess
        if (dropCount <= 0) return
        val kept = JSONArray()
        for (i in dropCount until log.length()) kept.put(log.get(i))
        log = kept
    }

    fun sessions(start: Long, end: Long, now: Long): List<WifiSessions.Session> {
        val result = ArrayList<WifiSessions.Session>()
        for (i in 0 until log.length()) {
            val entry = log.getJSONObject(i)
            val from = entry.getLong("at")
            val state = entryState(entry)
            val to = if (i + 1 < log.length()) log.getJSONObject(i + 1).getLong("at") else now
            if (state is WifiObservation.Connected && to > from && to > start && from < end) {
                result.add(WifiSessions.Session(state.ssid, from, to))
            }
        }
        return result
    }

    fun timeline(start: Long, end: Long, now: Long): List<WifiSessions.TimelineSegment> {
        val result = ArrayList<WifiSessions.TimelineSegment>()
        for (i in 0 until log.length()) {
            val entry = log.getJSONObject(i)
            val from = entry.getLong("at")
            val state = entryState(entry) ?: continue
            val to = if (i + 1 < log.length()) log.getJSONObject(i + 1).getLong("at") else now
            if (to <= from || to <= start || from >= end) continue
            when (state) {
                is WifiObservation.Connected ->
                    result.add(WifiSessions.TimelineSegment(state.ssid, disconnected = false, start = from, end = to))
                WifiObservation.Disconnected ->
                    result.add(WifiSessions.TimelineSegment(ssid = null, disconnected = true, start = from, end = to))
                WifiObservation.Unknown -> Unit
            }
        }
        return result
    }

    fun knownNetworks(): List<String> {
        val result = LinkedHashSet<String>()
        for (i in log.length() - 1 downTo 0) {
            val entry = log.getJSONObject(i)
            val state = entryState(entry)
            if (state is WifiObservation.Connected) result.add(state.ssid)
        }
        return result.toList()
    }

    private companion object {
        const val RETENTION_MS = 120L * 24 * 60 * 60 * 1000
        const val MAX_ENTRIES = 20_000
    }
}
