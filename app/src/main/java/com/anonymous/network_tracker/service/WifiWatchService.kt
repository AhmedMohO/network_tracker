package com.anonymous.network_tracker.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.SupplicantState
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.anonymous.network_tracker.data.repository.AlertRules

class WifiWatchService : Service() {

    companion object {
        const val CHANNEL_ID = "wifi-watch"
        private const val NOTIFICATION_ID = 4711
        private const val TAG = "WifiWatch"
        private const val NOTIFICATION_TINT = 0xFF0284C7.toInt()
        private const val CHECKPOINT_INTERVAL_MS = 15 * 60_000L
        private val RETRY_DELAYS_MS = longArrayOf(1_500L, 4_000L, 10_000L)

        @Volatile
        private var activeInstance: WifiWatchService? = null

        @Volatile
        private var appInForeground: Boolean = false

        @Volatile
        private var lastReason: WifiResolutionReason = WifiResolutionReason.OBSERVER_UNAVAILABLE

        @Volatile
        private var lastActiveWifiCount: Int = 0

        @Volatile
        private var lastHasResolvedSsid: Boolean = false

        @Volatile
        private var lastTransitionAt: Long = 0L

        fun start(context: Context) {
            val intent = Intent(context, WifiWatchService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, WifiWatchService::class.java))
        }

        fun sync(context: Context) {
            val keepAlive = SyncKeepAlive.isEnabled(context)
            if (AlertRules.needsWatch(keepAlive, WifiSessions.isEnabled(context))) {
                if (keepAlive) SyncKeepAlive.arm(context) else SyncKeepAlive.cancel(context)
                runCatching { start(context) }.onFailure { Log.w(TAG, "Watch start deferred: ${it.message}") }
            } else {
                stop(context)
                SyncKeepAlive.cancel(context)
            }
        }

        internal fun isWifiCapabilities(caps: NetworkCapabilities): Boolean =
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)

        private fun capabilitySsid(caps: NetworkCapabilities?): String? {
            if (caps == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
            val info = caps.transportInfo as? WifiInfo ?: return null
            return normalizeWifiSsid(info.ssid)
        }

        @Suppress("DEPRECATION")
        private fun readWifiManagerSsid(context: Context): String? {
            if (!canReadSsid(context)) return null
            return try {
                val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    ?: return null
                val info = wm.connectionInfo ?: return null
                // Guard against stale disconnected WifiInfo when Wi-Fi is enabled but not associated.
                if (info.networkId == -1 && info.supplicantState != SupplicantState.COMPLETED) return null
                normalizeWifiSsid(info.ssid)
            } catch (_: SecurityException) {
                null
            } catch (_: RuntimeException) {
                null
            }
        }

        @Suppress("DEPRECATION")
        private fun snapshotActiveWifiNetworks(cm: ConnectivityManager?): Map<Network, String?> {
            if (cm == null) return emptyMap()
            return try {
                val result = LinkedHashMap<Network, String?>()
                for (network in cm.allNetworks.orEmpty()) {
                    val caps = cm.getNetworkCapabilities(network) ?: continue
                    if (isWifiCapabilities(caps)) {
                        result[network] = capabilitySsid(caps)
                    }
                }
                result
            } catch (_: SecurityException) {
                emptyMap()
            } catch (_: RuntimeException) {
                emptyMap()
            }
        }

        fun recheck(context: Context) {
            appInForeground = true
            if (!WifiSessions.isEnabled(context)) return
            val service = activeInstance
            if (service != null) {
                service.postRecheck()
            } else {
                sync(context)
            }
        }

        fun onAppStopped(context: Context) {
            appInForeground = false
            if (!WifiSessions.isObserving(context)) return
            // Never close an active Wi-Fi session just because the Activity stopped:
            // ConnectivityManager.NetworkCallback continues delivering onLost/onAvailable in the
            // background, and any NEW network without background location stays unresolved (Unknown).
            val service = activeInstance
            if (service != null) {
                service.postCheckpoint(force = true)
            } else {
                WifiSessions.checkpoint(context, force = true)
            }
        }

        private fun requiresLocationForSsid(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1

        private fun hasLocationPermission(context: Context): Boolean {
            if (!requiresLocationForSsid()) return true
            val fine = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            if (fine) return true
            return Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ) == PackageManager.PERMISSION_GRANTED
        }

        private fun locationEnabled(context: Context): Boolean {
            if (!requiresLocationForSsid()) return true
            return (context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager)
                ?.let(LocationManagerCompat::isLocationEnabled) == true
        }

        private fun canReadSsid(context: Context): Boolean =
            hasLocationPermission(context) && locationEnabled(context)

        private fun hasBackgroundLocation(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.ACCESS_BACKGROUND_LOCATION
                ) == PackageManager.PERMISSION_GRANTED

        fun problem(context: Context): String? {
            if (!requiresLocationForSsid()) return null
            if (!hasLocationPermission(context)) return "permission"
            if (!locationEnabled(context)) return "locationOff"
            if (!hasBackgroundLocation(context)) return "background"
            return null
        }

        fun diagnostics(context: Context): WifiDiagnostics {
            val enabled = WifiSessions.isEnabled(context)
            val observing = WifiSessions.isObserving(context)
            return WifiDiagnostics(
                enabled = enabled,
                observing = observing,
                activeWifiCount = if (observing) lastActiveWifiCount else 0,
                hasResolvedSsid = observing && lastHasResolvedSsid,
                lastReason = if (observing) lastReason else WifiResolutionReason.OBSERVER_UNAVAILABLE,
                hasLocationPermission = hasLocationPermission(context),
                locationEnabled = locationEnabled(context),
                hasBackgroundLocation = hasBackgroundLocation(context),
                lastTransitionAt = lastTransitionAt
            )
        }

        private fun launch(context: Context, intent: Intent) {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }

        fun openFix(context: Context) {
            if (problem(context) == "locationOff") {
                runCatching { launch(context, Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
                    .onFailure { Log.w(TAG, "No location settings screen: ${it.message}") }
                return
            }

            val pkg = context.packageName
            val locationPage = Intent("android.intent.action.MANAGE_APP_PERMISSION")
                .putExtra("android.intent.extra.PACKAGE_NAME", pkg)
                .putExtra(
                    "android.intent.extra.PERMISSION_GROUP_NAME",
                    Manifest.permission_group.LOCATION
                )
            val permissionList = Intent("android.intent.action.MANAGE_APP_PERMISSIONS")
                .putExtra("android.intent.extra.PACKAGE_NAME", pkg)
            val appInfo = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.fromParts("package", pkg, null))

            runCatching { launch(context, locationPage) }
                .recoverCatching { launch(context, permissionList) }
                .recoverCatching { launch(context, appInfo) }
                .onFailure { Log.w(TAG, "No settings screen: ${it.message}") }
        }
    }

    private lateinit var workerThread: HandlerThread
    private lateinit var workerHandler: Handler

    @Volatile
    private var callback: WifiCallback? = null

    private val tracker = WifiNetworkTracker<Network>()
    private var retryAttempt = 0
    private var retryScheduled = false

    private val checkpointRunnable = object : Runnable {
        override fun run() {
            if (callback == null || !WifiSessions.isObserving(this@WifiWatchService)) return
            WifiSessions.checkpoint(this@WifiWatchService, force = true)
            workerHandler.postDelayed(this, CHECKPOINT_INTERVAL_MS)
        }
    }

    private val retryRunnable = Runnable {
        retryScheduled = false
        val cb = callback ?: return@Runnable
        if (!WifiSessions.isObserving(this@WifiWatchService)) return@Runnable
        if (!tracker.needsRetry()) {
            retryAttempt = 0
            return@Runnable
        }
        recheckOnWorker(cb)
    }

    private val observationEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!WifiSessions.isEnabled(context)) return
            when (intent.action) {
                Intent.ACTION_SHUTDOWN -> unregister(shutdown = true)
                Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> postCheckpoint(force = true)
                LocationManager.MODE_CHANGED_ACTION -> postLocationModeChanged()
                WifiManager.NETWORK_STATE_CHANGED_ACTION -> {
                    val cb = callback ?: return
                    workerHandler.post {
                        if (callback !== cb || !WifiSessions.isObserving(this@WifiWatchService)) return@post
                        if (tracker.needsRetry()) recheckOnWorker(cb)
                    }
                }
            }
        }
    }

    private val connectivity: ConnectivityManager?
        get() = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        workerThread = HandlerThread("WifiWatch", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
        workerHandler = Handler(workerThread.looper)
        activeInstance = this
        startForegroundNotice()
        ContextCompat.registerReceiver(this, observationEvents, IntentFilter().apply {
            addAction(Intent.ACTION_SHUTDOWN)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(LocationManager.MODE_CHANGED_ACTION)
            addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!WifiSessions.isEnabled(this) && !SyncKeepAlive.isEnabled(this)) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        if (WifiSessions.isEnabled(this)) register() else unregister()
        startForegroundNotice()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (WifiSessions.isObserving(this)) {
            WifiSessions.checkpoint(this, force = true, persistNow = true)
        }
        super.onTaskRemoved(rootIntent)
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_BACKGROUND || level == TRIM_MEMORY_RUNNING_CRITICAL) {
            postCheckpoint(force = true)
        }
    }

    override fun onDestroy() {
        activeInstance = null
        runCatching { unregisterReceiver(observationEvents) }
        unregister()
        workerThread.quitSafely()
        super.onDestroy()
    }

    private fun postCheckpoint(force: Boolean) {
        if (!::workerHandler.isInitialized) return
        workerHandler.post {
            if (WifiSessions.isObserving(this@WifiWatchService)) {
                WifiSessions.checkpoint(this@WifiWatchService, force = force)
            }
        }
    }

    private fun postRecheck() {
        if (!::workerHandler.isInitialized) return
        workerHandler.post {
            val cb = callback ?: return@post
            if (!WifiSessions.isObserving(this@WifiWatchService)) return@post
            retryAttempt = 0
            recheckOnWorker(cb)
        }
    }

    private fun postLocationModeChanged() {
        if (!::workerHandler.isInitialized) return
        workerHandler.post {
            val cb = callback ?: return@post
            if (!WifiSessions.isObserving(this@WifiWatchService)) return@post
            retryAttempt = 0
            if (canReadSsid(this@WifiWatchService)) {
                recheckOnWorker(cb)
                // On API 31+, ConnectivityService does not automatically re-emit unredacted
                // NetworkCapabilities when Location toggles ON; if concurrent networks remain
                // unresolved, refresh the callback registration once.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && tracker.needsRetry()) {
                    reregisterOnMain()
                }
            } else {
                updateDiagnostics(retryPending = false)
            }
        }
    }

    private fun reregisterOnMain() {
        Handler(Looper.getMainLooper()).post {
            if (activeInstance !== this || !WifiSessions.isEnabled(this)) return@post
            val old = callback ?: return@post
            callback = null
            workerHandler.removeCallbacks(checkpointRunnable)
            workerHandler.post { cancelRetry() }
            runCatching { connectivity?.unregisterNetworkCallback(old) }
            register(resetSessions = false)
        }
    }

    private fun unregister(shutdown: Boolean = false) {
        val cb = callback ?: return
        callback = null
        workerHandler.removeCallbacks(checkpointRunnable)
        workerHandler.post {
            cancelRetry()
            tracker.clear()
        }
        WifiSessions.stopObserving(this, shutdown)
        runCatching { connectivity?.unregisterNetworkCallback(cb) }
        lastActiveWifiCount = 0
        lastHasResolvedSsid = false
        recordReason(WifiResolutionReason.OBSERVER_UNAVAILABLE)
    }

    private fun register(resetSessions: Boolean = true) {
        if (callback != null) return
        val cm = connectivity ?: return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val cb = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            WifiCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO)
        } else {
            WifiCallback()
        }

        callback = cb
        if (resetSessions || !WifiSessions.isObserving(this)) {
            WifiSessions.startObserving()
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                cm.registerNetworkCallback(request, cb, workerHandler)
            } else {
                cm.registerNetworkCallback(request, cb)
            }
            workerHandler.removeCallbacks(checkpointRunnable)
            // A Handler checkpoint protects quiet sessions without waking the CPU during Doze.
            workerHandler.postDelayed(checkpointRunnable, CHECKPOINT_INTERVAL_MS)
            workerHandler.post {
                if (callback !== cb || !WifiSessions.isObserving(this@WifiWatchService)) return@post
                seedInitialOnWorker(cb)
            }
        } catch (e: RuntimeException) {
            callback = null
            WifiSessions.stopObserving(this)
            recordReason(WifiResolutionReason.OBSERVER_UNAVAILABLE)
            Log.w(TAG, "Wi-Fi observation unavailable", e)
        }
    }

    private fun seedInitialOnWorker(cb: WifiCallback) {
        if (callback !== cb || !WifiSessions.isObserving(this)) return
        val now = System.currentTimeMillis()
        val snapshot = snapshotActiveWifiNetworks(connectivity)
        val decision = if (tracker.lastPublished == null) {
            tracker.seedInitial(
                at = now,
                networks = snapshot,
                canFallback = canReadSsid(this),
                fallbackRead = { readWifiManagerSsid(this) }
            )
        } else {
            tracker.onRecheck(
                at = now,
                snapshot = snapshot,
                canFallback = canReadSsid(this),
                fallbackRead = { readWifiManagerSsid(this) }
            )
        }
        applyDecision(decision)
    }

    private fun recheckOnWorker(cb: WifiCallback) {
        if (callback !== cb || !WifiSessions.isObserving(this)) return
        val now = System.currentTimeMillis()
        val snapshot = snapshotActiveWifiNetworks(connectivity)
        val decision = tracker.onRecheck(
            at = now,
            snapshot = snapshot,
            canFallback = canReadSsid(this),
            fallbackRead = { readWifiManagerSsid(this) }
        )
        applyDecision(decision)
    }

    private fun applyDecision(decision: WifiTrackerDecision) {
        when (decision) {
            WifiTrackerDecision.NoChange -> Unit
            is WifiTrackerDecision.Record -> {
                WifiSessions.observeState(this, decision.observation, at = decision.at)
                lastTransitionAt = decision.at
            }
            is WifiTrackerDecision.ResolvePending -> {
                WifiSessions.resolvePending(this, decision.pendingSince, decision.ssid, at = decision.at)
                lastTransitionAt = decision.at
            }
        }

        if (tracker.needsRetry()) {
            val scheduled = scheduleBoundedRetryIfEligible()
            updateDiagnostics(retryPending = scheduled)
        } else {
            cancelRetry()
            updateDiagnostics(retryPending = false)
        }
    }

    private fun scheduleBoundedRetryIfEligible(): Boolean {
        if (!canReadSsid(this)) return false
        if (retryScheduled) return true
        if (retryAttempt >= RETRY_DELAYS_MS.size) return false
        val delayMs = RETRY_DELAYS_MS[retryAttempt++]
        retryScheduled = true
        workerHandler.postDelayed(retryRunnable, delayMs)
        return true
    }

    private fun cancelRetry() {
        if (retryScheduled) {
            workerHandler.removeCallbacks(retryRunnable)
            retryScheduled = false
        }
        retryAttempt = 0
    }

    private fun updateDiagnostics(retryPending: Boolean) {
        lastActiveWifiCount = tracker.activeCount
        lastHasResolvedSsid = tracker.hasResolvedSsid()
        val reason = when {
            tracker.activeCount == 0 -> WifiResolutionReason.DISCONNECTED
            lastHasResolvedSsid -> WifiResolutionReason.RESOLVED
            tracker.hasConcurrentAmbiguity() -> WifiResolutionReason.CONCURRENT_AMBIGUOUS
            !hasLocationPermission(this) -> WifiResolutionReason.PERMISSION_DENIED
            !locationEnabled(this) -> WifiResolutionReason.LOCATION_SERVICES_OFF
            !appInForeground && !hasBackgroundLocation(this) -> WifiResolutionReason.BACKGROUND_LOCATION_MISSING
            retryPending -> WifiResolutionReason.TRANSIENT_PENDING
            else -> WifiResolutionReason.HIDDEN_OR_REDACTED
        }
        recordReason(reason)
    }

    private fun recordReason(reason: WifiResolutionReason) {
        if (reason == lastReason) return
        lastReason = reason
        // Log only reason transitions without exposing SSID/BSSID values.
        when (reason) {
            WifiResolutionReason.RESOLVED,
            WifiResolutionReason.DISCONNECTED,
            WifiResolutionReason.TRANSIENT_PENDING ->
                Log.i(TAG, "Wi-Fi resolution state: $reason (active=$lastActiveWifiCount)")
            else ->
                Log.w(TAG, "Wi-Fi resolution state: $reason (active=$lastActiveWifiCount)")
        }
    }

    private inner class WifiCallback : ConnectivityManager.NetworkCallback {
        constructor() : super()
        @RequiresApi(Build.VERSION_CODES.S)
        constructor(flags: Int) : super(flags)

        private inline fun runOnWorker(crossinline block: () -> Unit) {
            if (Looper.myLooper() == workerHandler.looper) {
                if (callback !== this || !WifiSessions.isObserving(this@WifiWatchService)) return
                block()
            } else {
                workerHandler.post {
                    if (callback !== this || !WifiSessions.isObserving(this@WifiWatchService)) return@post
                    block()
                }
            }
        }

        override fun onAvailable(network: Network) = runOnWorker {
            val isNew = network !in tracker.activeKeys
            if (isNew) retryAttempt = 0
            val caps = runCatching { connectivity?.getNetworkCapabilities(network) }.getOrNull()
            if (caps != null && !isWifiCapabilities(caps)) return@runOnWorker
            // On API 31+, onCapabilitiesChanged immediately follows with per-network unredacted
            // WifiInfo via FLAG_INCLUDE_LOCATION_INFO; avoid calling global WifiManager fallback in
            // onAvailable so a fast network switch cannot briefly read a stale previous SSID.
            val allowFallbackHere = Build.VERSION.SDK_INT < Build.VERSION_CODES.S && canReadSsid(this@WifiWatchService)
            val decision = tracker.onAvailable(
                network = network,
                at = System.currentTimeMillis(),
                capabilitySsid = capabilitySsid(caps),
                canFallback = allowFallbackHere,
                fallbackRead = { readWifiManagerSsid(this@WifiWatchService) }
            )
            applyDecision(decision)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = runOnWorker {
            val isWifi = isWifiCapabilities(networkCapabilities)
            if (isWifi && network !in tracker.activeKeys) retryAttempt = 0
            val decision = tracker.onCapabilitiesChanged(
                network = network,
                at = System.currentTimeMillis(),
                isWifi = isWifi,
                capabilitySsid = capabilitySsid(networkCapabilities),
                canFallback = canReadSsid(this@WifiWatchService),
                fallbackRead = { readWifiManagerSsid(this@WifiWatchService) }
            )
            applyDecision(decision)
        }

        override fun onLost(network: Network) = runOnWorker {
            val decision = tracker.onLost(network, at = System.currentTimeMillis())
            applyDecision(decision)
        }
    }

    private fun smallIconRes(): Int {
        val res = resources.getIdentifier("notification_icon", "drawable", packageName)
        return if (res != 0) res else android.R.drawable.stat_notify_sync
    }

    private fun startForegroundNotice() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Background tracking",
                    NotificationManager.IMPORTANCE_LOW
                ).apply { setShowBadge(false) }
            )
        }

        val watching = WifiSessions.isEnabled(this)
        val title = if (watching) "Tracking Wi-Fi networks" else "Keeping usage up to date"
        val text = if (watching) {
            "Recording which network your data is used on."
        } else {
            "Checking your data usage in the background."
        }

        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(
                this,
                0,
                it,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(smallIconRes())
            .setColor(NOTIFICATION_TINT)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
            .build()

        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
        )
    }
}
