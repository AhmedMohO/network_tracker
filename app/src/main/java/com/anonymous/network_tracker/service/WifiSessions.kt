package com.anonymous.network_tracker.service

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.util.Log
import java.lang.ref.WeakReference
import kotlin.math.abs

object WifiSessions {
    private const val PREFS = "network-usage-wifi-sessions"
    private const val KEY_LOG = "transitions"
    private const val KEY_ENABLED = "watch-enabled"
    private const val KEY_SEEN = "last-seen"
    private const val MIN_CHECKPOINT_MS = 60_000L
    private const val CLOCK_JUMP_MS = 1_000L
    private var clockOffset: Long? = null

    // Reference-validated cache avoids re-parsing JSON on checkpoints and reads while still
    // honoring isolated test SharedPreferences instances and external edits.
    private var cachedPrefs: WeakReference<SharedPreferences>? = null
    private var cachedRaw: String? = null
    private var cachedSeen: Long = Long.MIN_VALUE
    private var cachedLog: WifiSessionLog? = null

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun loadLog(saved: SharedPreferences): WifiSessionLog {
        val raw = saved.getString(KEY_LOG, "[]") ?: "[]"
        val seen = saved.getLong(KEY_SEEN, 0L)
        val existing = cachedLog
        if (existing != null && cachedPrefs?.get() === saved && cachedRaw === raw && cachedSeen == seen) {
            return existing
        }
        return WifiSessionLog(raw, seen).also {
            cachedPrefs = WeakReference(saved)
            cachedRaw = raw
            cachedSeen = seen
            cachedLog = it
        }
    }

    private fun update(context: Context, persistNow: Boolean = false, action: (WifiSessionLog) -> Unit) {
        val saved = prefs(context)
        val before = saved.getString(KEY_LOG, "[]") ?: "[]"
        val lastSeen = saved.getLong(KEY_SEEN, 0L)
        val history = loadLog(saved)
        val beforeMutations = history.mutationCount
        action(history)
        val logChanged = history.mutationCount != beforeMutations
        if (!persistNow && history.lastSeen == lastSeen && !logChanged) return
        val after = if (logChanged) history.transitions else before
        if (!persistNow && history.lastSeen == lastSeen && after == before) return
        val editor = saved.edit().putLong(KEY_SEEN, history.lastSeen)
        if (after != before) editor.putString(KEY_LOG, after)
        if (persistNow) {
            if (!editor.commit()) Log.w("WifiSessions", "Could not persist the shutdown boundary")
        } else editor.apply()
        cachedPrefs = WeakReference(saved)
        cachedRaw = after
        cachedSeen = history.lastSeen
        cachedLog = history
    }

    private fun updateObserved(
        context: Context,
        persistNow: Boolean = false,
        at: Long = System.currentTimeMillis(),
        action: (WifiSessionLog, Long) -> Unit
    ) {
        val elapsed = SystemClock.elapsedRealtime()
        val previousOffset = clockOffset
        val offset = at - elapsed
        if (previousOffset != null) clockOffset = offset
        update(context, persistNow) { log ->
            if (previousOffset != null && abs(offset - previousOffset) >= CLOCK_JUMP_MS) {
                log.clockChanged(elapsed + previousOffset, at)
            }
            action(log, at)
        }
    }

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        val enabling = synchronized(this) {
            val wasEnabled = isEnabled(context)
            prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
            if (!enabled) updateObserved(context) { log, at -> log.recordState(at, WifiObservation.Unknown) }
            enabled && !wasEnabled
        }
        WifiWatchService.sync(context)
        if (enabling) WifiWatchService.recheck(context)
    }

    @Synchronized
    fun startObserving() {
        clockOffset = System.currentTimeMillis() - SystemClock.elapsedRealtime()
    }

    @Synchronized
    fun isObserving(context: Context): Boolean = clockOffset != null && isEnabled(context)

    @Synchronized
    fun checkpoint(context: Context, force: Boolean = false, persistNow: Boolean = false) {
        val offset = clockOffset ?: return
        if (!isEnabled(context)) return
        val at = System.currentTimeMillis()
        val clockMoved = abs(at - SystemClock.elapsedRealtime() - offset) >= CLOCK_JUMP_MS
        if (!force && !persistNow && !clockMoved && at - lastSeen(context) in 0 until MIN_CHECKPOINT_MS) return
        updateObserved(context, persistNow = persistNow, at = at) { log, observedAt -> log.checkpoint(observedAt) }
    }

    @Synchronized
    fun observe(context: Context, ssid: String?) {
        val normalized = ssid?.takeIf { it.isNotBlank() }
        val state = if (normalized != null) WifiObservation.Connected(normalized) else WifiObservation.Unknown
        observeState(context, state)
    }

    @Synchronized
    fun observeState(context: Context, state: WifiObservation, at: Long = System.currentTimeMillis()) {
        if (isEnabled(context)) updateObserved(context, at = at) { log, observedAt -> log.recordState(observedAt, state) }
    }

    @Synchronized
    fun resolvePending(context: Context, pendingSince: Long, ssid: String, at: Long = System.currentTimeMillis()) {
        if (isEnabled(context)) {
            updateObserved(context, at = at) { log, observedAt ->
                log.resolvePending(observedAt, pendingSince, ssid)
            }
        }
    }

    @Synchronized
    fun interrupt(context: Context) {
        clockOffset = null
        update(context) { it.interrupt(System.currentTimeMillis()) }
    }

    @Synchronized
    fun recheck(context: Context, ssid: String?) {
        if (isObserving(context)) updateObserved(context) { log, at -> log.recheck(at, ssid) }
    }

    @Synchronized
    fun stopObserving(context: Context, shutdown: Boolean = false) {
        updateObserved(context, persistNow = shutdown) { log, at -> log.recordState(at, WifiObservation.Unknown) }
        clockOffset = null
    }

    fun lastSeen(context: Context): Long = prefs(context).getLong(KEY_SEEN, 0L)

    @Synchronized
    fun record(context: Context, at: Long, ssid: String?) = update(context) { it.record(at, ssid) }

    data class Session(val ssid: String, val start: Long, val end: Long)

    data class TimelineSegment(
        val ssid: String?,
        val disconnected: Boolean,
        val start: Long,
        val end: Long
    )

    @Synchronized
    fun sessions(context: Context, start: Long, end: Long, now: Long = System.currentTimeMillis()): List<Session> =
        loadLog(prefs(context)).sessions(start, end, now)

    @Synchronized
    fun timeline(context: Context, start: Long, end: Long, now: Long = System.currentTimeMillis()): List<TimelineSegment> =
        loadLog(prefs(context)).timeline(start, end, now)

    @Synchronized
    fun knownNetworks(context: Context): List<String> = loadLog(prefs(context)).knownNetworks()

    @Synchronized
    fun clear(context: Context) {
        prefs(context).edit().remove(KEY_LOG).remove(KEY_SEEN).apply()
        cachedPrefs = null
        cachedRaw = null
        cachedSeen = Long.MIN_VALUE
        cachedLog = null
    }
}
