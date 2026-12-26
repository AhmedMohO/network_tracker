package com.anonymous.network_tracker

import android.content.Context
import android.content.ContextWrapper
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import androidx.test.platform.app.InstrumentationRegistry
import com.anonymous.network_tracker.service.WifiSessions
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

class WifiSessionsTest {
    private lateinit var context: Context
    private lateinit var preferences: SharedPreferences

    @Before
    fun setUp() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        preferences = base.getSharedPreferences("wifi-session-test-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        context = object : ContextWrapper(base) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = preferences
            override fun getSystemService(name: String): Any? =
                if (name == Context.ALARM_SERVICE) null else super.getSystemService(name)
            override fun startService(service: Intent): ComponentName? = null
            override fun startForegroundService(service: Intent): ComponentName? = null
            override fun stopService(service: Intent): Boolean = true
        }
    }

    @After
    fun tearDown() {
        preferences.edit().clear().commit()
    }

    @Test fun disablingTrackingClosesTheSessionBeforeTheServiceResponds() {
        preferences.edit().putBoolean("watch-enabled", true).commit()
        val before = System.currentTimeMillis()
        WifiSessions.record(context, before - 1_000, "Home")
        WifiSessions.setEnabled(context, false)
        val after = System.currentTimeMillis()
        val sessions = WifiSessions.sessions(context, before - 1_000, after + 60_000, after + 60_000)
        assertEquals("Home", sessions.single().ssid)
        assertTrue(sessions.single().end in before..after)
        assertTrue(!WifiSessions.isEnabled(context))
    }

    @Test fun aLateObservationCannotReopenDisabledTracking() {
        preferences.edit().putBoolean("watch-enabled", true).commit()
        val now = System.currentTimeMillis()
        WifiSessions.record(context, now - 1_000, "Home")
        WifiSessions.setEnabled(context, false)
        WifiSessions.observe(context, "Cafe")
        assertEquals(listOf("Home"), WifiSessions.knownNetworks(context))
        assertTrue(WifiSessions.sessions(context, now, now + 60_000, now + 60_000).none { it.ssid == "Cafe" })
    }

    @Test fun deliberateShutdownIsPersistedBeforeTrackingResumes() {
        val start = System.currentTimeMillis() - 10 * 3_600_000L
        WifiSessions.record(context, start, "Home")
        val before = System.currentTimeMillis()
        WifiSessions.stopObserving(context, shutdown = true)
        val after = System.currentTimeMillis()
        WifiSessions.interrupt(context)
        val sessions = WifiSessions.sessions(context, start, after + 60_000, after + 60_000)
        assertEquals("Home", sessions.single().ssid)
        assertTrue(sessions.single().end in before..after)
    }

    @Test fun theActiveObserverPersistsAQuietCheckpointBeforeInterruption() {
        preferences.edit().putBoolean("watch-enabled", true).commit()
        val at = System.currentTimeMillis() - 3_600_000L
        WifiSessions.record(context, at, "Home")
        WifiSessions.startObserving()
        try {
            val transitions = preferences.getString("transitions", null)
            WifiSessions.checkpoint(context, force = true)
            val checkpoint = WifiSessions.lastSeen(context)
            assertTrue(checkpoint > at)
            assertEquals(transitions, preferences.getString("transitions", null))
            WifiSessions.interrupt(context)
            val sessions = WifiSessions.sessions(context, at, checkpoint + 60_000, checkpoint + 60_000)
            assertEquals(WifiSessions.Session("Home", at, checkpoint), sessions.single())
        } finally {
            WifiSessions.stopObserving(context)
        }
    }

    @Test fun disconnectedAndPendingResolutionPersistCleanlyAcrossReads() {
        preferences.edit().putBoolean("watch-enabled", true).commit()
        WifiSessions.startObserving()
        try {
            val base = System.currentTimeMillis() - 60_000L
            WifiSessions.observeState(context, com.anonymous.network_tracker.service.WifiObservation.Disconnected, at = base)
            WifiSessions.observeState(context, com.anonymous.network_tracker.service.WifiObservation.Unknown, at = base + 10_000L)
            WifiSessions.resolvePending(context, pendingSince = base + 10_000L, ssid = "Ahmed Moh", at = base + 20_000L)
            val timeline = WifiSessions.timeline(context, base, base + 30_000L, base + 30_000L)
            assertEquals(2, timeline.size)
            assertTrue(timeline[0].disconnected)
            assertEquals("Ahmed Moh", timeline[1].ssid)
            assertEquals(base + 10_000L, timeline[1].start)
        } finally {
            WifiSessions.stopObserving(context)
        }
    }
}
