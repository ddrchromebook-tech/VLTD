package com.vltd.automation.service

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.vltd.automation.MainActivity
import com.vltd.automation.R
import com.vltd.automation.data.AppPreferences
import com.vltd.automation.network.KeepAliveOutcome
import com.vltd.automation.network.VahanKeepAliveClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

data class KeepAliveSnapshot(
    val running: Boolean = false,
    val sessionAlive: Boolean = false,
    val lastPingOkMs: Long = 0L,
    val successfulPings: Int = 0,
    val consecutiveErrors: Int = 0,
    val lastDetail: String = ""
)

/**
 * Process-wide live state shared cleanly between VahanSessionKeepAliveService, MainActivity,
 * and AutomationEngine.
 */
object VahanSessionKeepAliveState {

    @Volatile
    var snapshot: KeepAliveSnapshot = KeepAliveSnapshot()
        private set

    @Volatile
    var isAutomationBusy: Boolean = false

    @Volatile
    var cachedUserAgent: String = ""

    private val listeners = CopyOnWriteArraySet<(KeepAliveSnapshot) -> Unit>()

    fun addListener(listener: (KeepAliveSnapshot) -> Unit) {
        listeners.add(listener)
        listener(snapshot)
    }

    fun removeListener(listener: (KeepAliveSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun update(transform: (KeepAliveSnapshot) -> KeepAliveSnapshot) {
        val next = transform(snapshot)
        snapshot = next
        listeners.forEach { runCatching { it(next) } }
    }

    fun recordForegroundActivity() {
        val now = System.currentTimeMillis()
        update {
            it.copy(
                sessionAlive = true,
                lastPingOkMs = now,
                consecutiveErrors = 0
            )
        }
    }

    fun markSessionExpired(detail: String) {
        update {
            it.copy(
                running = false,
                sessionAlive = false,
                lastDetail = detail
            )
        }
    }
}

/**
 * All-day Doze-resilient Foreground Service that keeps the Vahan Parivahan HttpOnly JSESSIONID
 * alive even when the user switches to WhatsApp/Camera or locks the phone screen.
 *
 * Uses ELAPSED_REALTIME_WAKEUP AlarmManager (setAndAllowWhileIdle) + a short bounded WakeLock
 * ONLY during the ~500ms HTTPS ping, plus ConnectivityManager network-recovery pings.
 */
class VahanSessionKeepAliveService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pingInFlight = AtomicBoolean(false)
    private var currentPingJob: Job? = null
    private var consecutiveAuthChallenges = 0
    private var networkCallbackRegistered = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val snap = VahanSessionKeepAliveState.snapshot
            val elapsed = System.currentTimeMillis() - snap.lastPingOkMs
            if (snap.running && elapsed >= NETWORK_RECOVERY_MIN_GAP_MS) {
                triggerPingAsync(forceEvenIfRecent = false)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannels()
        registerNetworkCallbackSafe()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        val passedUa = intent?.getStringExtra(EXTRA_USER_AGENT)?.trim().orEmpty()
        if (passedUa.isNotEmpty()) {
            VahanSessionKeepAliveState.cachedUserAgent = passedUa
        }

        if (action == ACTION_STOP) {
            stopKeepAliveCleanly("Stopped by user")
            return START_NOT_STICKY
        }

        val prefs = AppPreferences(applicationContext)
        if (!prefs.keepAliveEnabled) {
            stopKeepAliveCleanly("Keep-Alive disabled in Settings")
            return START_NOT_STICKY
        }

        val startedFg = runCatching {
            startForegroundSafely(buildActiveNotification(VahanSessionKeepAliveState.snapshot))
            true
        }.getOrDefault(false)
        if (!startedFg) {
            stopSelf()
            return START_NOT_STICKY
        }
        VahanSessionKeepAliveState.update {
            it.copy(
                running = true,
                lastDetail = it.lastDetail.ifBlank { "All-day keep-alive active" }
            )
        }

        when (action) {
            ACTION_PING_NOW -> triggerPingAsync(forceEvenIfRecent = true)
            else -> {
                val elapsed = System.currentTimeMillis() - VahanSessionKeepAliveState.snapshot.lastPingOkMs
                if (elapsed >= IMMEDIATE_PING_THRESHOLD_MS) {
                    triggerPingAsync(forceEvenIfRecent = false)
                } else {
                    scheduleNextWakeup(NORMAL_INTERVAL_MS)
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        cancelScheduledWakeup()
        unregisterNetworkCallbackSafe()
        currentPingJob?.cancel()
        serviceScope.cancel()
        VahanSessionKeepAliveState.update { it.copy(running = false) }
        super.onDestroy()
    }

    private fun triggerPingAsync(forceEvenIfRecent: Boolean) {
        if (!pingInFlight.compareAndSet(false, true)) return

        currentPingJob = serviceScope.launch {
            val wakeLock = acquireBoundedWakeLock()
            try {
                val prefs = AppPreferences(applicationContext)
                if (!prefs.keepAliveEnabled) {
                    stopKeepAliveCleanly("Keep-Alive disabled")
                    return@launch
                }

                // If foreground automation is actively hitting Vahan, session is already being refreshed
                if (VahanSessionKeepAliveState.isAutomationBusy) {
                    VahanSessionKeepAliveState.recordForegroundActivity()
                    updateActiveNotification()
                    scheduleNextWakeup(NORMAL_INTERVAL_MS)
                    return@launch
                }

                val now = System.currentTimeMillis()
                val lastOk = VahanSessionKeepAliveState.snapshot.lastPingOkMs
                if (!forceEvenIfRecent && lastOk > 0L && (now - lastOk) < MIN_PING_SPACING_MS) {
                    scheduleNextWakeup(NORMAL_INTERVAL_MS)
                    return@launch
                }

                val result = VahanKeepAliveClient.ping(VahanSessionKeepAliveState.cachedUserAgent)
                when (result.outcome) {
                    KeepAliveOutcome.ALIVE -> {
                        consecutiveAuthChallenges = 0
                        val ts = System.currentTimeMillis()
                        VahanSessionKeepAliveState.update {
                            it.copy(
                                running = true,
                                sessionAlive = true,
                                lastPingOkMs = ts,
                                successfulPings = it.successfulPings + 1,
                                consecutiveErrors = 0,
                                lastDetail = result.detail
                            )
                        }
                        updateActiveNotification()
                        scheduleNextWakeup(NORMAL_INTERVAL_MS)
                    }

                    KeepAliveOutcome.TRANSIENT_ERROR -> {
                        VahanSessionKeepAliveState.update {
                            it.copy(
                                running = true,
                                consecutiveErrors = it.consecutiveErrors + 1,
                                lastDetail = "${result.detail} — retrying soon"
                            )
                        }
                        updateActiveNotification()
                        scheduleNextWakeup(RETRY_TRANSIENT_MS)
                    }

                    KeepAliveOutcome.AUTH_CHALLENGE -> {
                        consecutiveAuthChallenges++
                        if (consecutiveAuthChallenges < 2) {
                            VahanSessionKeepAliveState.update {
                                it.copy(
                                    running = true,
                                    consecutiveErrors = it.consecutiveErrors + 1,
                                    lastDetail = "${result.detail} — verifying..."
                                )
                            }
                            updateActiveNotification()
                            scheduleNextWakeup(RETRY_AUTH_VERIFY_MS)
                        } else {
                            handleConfirmedSessionExpired(result.detail)
                        }
                    }

                    KeepAliveOutcome.EXPIRED, KeepAliveOutcome.NO_SESSION -> {
                        handleConfirmedSessionExpired(result.detail)
                    }
                }
            } finally {
                releaseWakeLockSafely(wakeLock)
                pingInFlight.set(false)
            }
        }
    }

    private fun handleConfirmedSessionExpired(detail: String) {
        cancelScheduledWakeup()
        VahanSessionKeepAliveState.markSessionExpired(detail)
        showExpiredNotification()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopKeepAliveCleanly(reason: String) {
        cancelScheduledWakeup()
        VahanSessionKeepAliveState.update {
            it.copy(running = false, lastDetail = reason)
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun scheduleNextWakeup(delayMs: Long) {
        val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(15_000L)
        val pi = createPingPendingIntent()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        }
    }

    private fun cancelScheduledWakeup() {
        val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        runCatching { am.cancel(createPingPendingIntent()) }
    }

    private fun createPingPendingIntent(): PendingIntent {
        val intent = Intent(this, VahanSessionKeepAliveService::class.java).apply {
            action = ACTION_PING_NOW
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this, REQ_PING_ALARM, intent, flags)
        } else {
            PendingIntent.getService(this, REQ_PING_ALARM, intent, flags)
        }
    }

    private fun startForegroundSafely(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID_ACTIVE,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIF_ID_ACTIVE, notification)
        }
    }

    private fun updateActiveNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching {
            nm.notify(NOTIF_ID_ACTIVE, buildActiveNotification(VahanSessionKeepAliveState.snapshot))
        }
    }

    private fun buildActiveNotification(snap: KeepAliveSnapshot): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            REQ_OPEN_APP,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, VahanSessionKeepAliveService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            this,
            REQ_STOP_ACTION,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val timeText = if (snap.lastPingOkMs > 0L) {
            SimpleDateFormat("hh:mm a", Locale.US).format(Date(snap.lastPingOkMs))
        } else {
            "starting…"
        }
        val body = if (snap.consecutiveErrors > 0) {
            "Retrying after network blip • Last OK: $timeText"
        } else {
            "All-day keep-alive ON • Last ping $timeText (${snap.successfulPings} OK)"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID_ACTIVE)
            .setSmallIcon(R.drawable.ic_stat_session)
            .setContentTitle("Vahan Session Active")
            .setContentText(body)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openPi)
            .addAction(0, "Stop", stopPi)
            .build()
    }

    private fun showExpiredNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            REQ_OPEN_EXPIRED,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_ID_ALERT)
            .setSmallIcon(R.drawable.ic_stat_session)
            .setContentTitle("Vahan Session Expired")
            .setContentText("Tap to open VLTD Automation and sign in again (saved form data is safe).")
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(openPi)
            .build()
        runCatching { nm.notify(NOTIF_ID_EXPIRED, notif) }
    }

    private fun ensureNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val activeCh = NotificationChannel(
            CHANNEL_ID_ACTIVE,
            "Vahan Session Keep-Alive",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps your Vahan Parivahan login session alive in the background all day"
            setShowBadge(false)
        }
        val alertCh = NotificationChannel(
            CHANNEL_ID_ALERT,
            "Vahan Session Alerts",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Notifies if Parivahan logs out your session"
        }
        nm.createNotificationChannel(activeCh)
        nm.createNotificationChannel(alertCh)
    }

    private fun registerNetworkCallbackSafe() {
        if (networkCallbackRegistered) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching {
            cm.registerNetworkCallback(req, networkCallback)
            networkCallbackRegistered = true
        }
    }

    private fun unregisterNetworkCallbackSafe() {
        if (!networkCallbackRegistered) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching { cm.unregisterNetworkCallback(networkCallback) }
        networkCallbackRegistered = false
    }

    private fun acquireBoundedWakeLock(): PowerManager.WakeLock? = runCatching {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return null
        pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VLTD:VahanKeepAlivePing").apply {
            setReferenceCounted(false)
            acquire(PING_WAKELOCK_MAX_MS)
        }
    }.getOrNull()

    private fun releaseWakeLockSafely(wl: PowerManager.WakeLock?) {
        runCatching {
            if (wl != null && wl.isHeld) wl.release()
        }
    }

    companion object {
        private const val ACTION_START = "com.vltd.automation.action.KEEP_ALIVE_START"
        private const val ACTION_PING_NOW = "com.vltd.automation.action.KEEP_ALIVE_PING"
        private const val ACTION_STOP = "com.vltd.automation.action.KEEP_ALIVE_STOP"
        private const val EXTRA_USER_AGENT = "extra_user_agent"

        private const val CHANNEL_ID_ACTIVE = "vltd_session_keep_alive"
        private const val CHANNEL_ID_ALERT = "vltd_session_alerts"
        private const val NOTIF_ID_ACTIVE = 4101
        private const val NOTIF_ID_EXPIRED = 4102

        private const val REQ_PING_ALARM = 4201
        private const val REQ_OPEN_APP = 4202
        private const val REQ_STOP_ACTION = 4203
        private const val REQ_OPEN_EXPIRED = 4204

        internal const val NORMAL_INTERVAL_MS = 150_000L // 2.5 minutes — safely inside Parivahan idle timeout
        private const val RETRY_TRANSIENT_MS = 45_000L   // Fast retry on 502/503/504/5G drop
        private const val RETRY_AUTH_VERIFY_MS = 15_000L // Verify once before treating 403 as expired
        private const val IMMEDIATE_PING_THRESHOLD_MS = 90_000L
        private const val MIN_PING_SPACING_MS = 35_000L
        private const val NETWORK_RECOVERY_MIN_GAP_MS = 90_000L
        private const val PING_WAKELOCK_MAX_MS = 20_000L

        fun start(context: Context, userAgent: String = "") {
            val appCtx = context.applicationContext
            if (userAgent.isNotBlank()) {
                VahanSessionKeepAliveState.cachedUserAgent = userAgent
            }
            val intent = Intent(appCtx, VahanSessionKeepAliveService::class.java).apply {
                action = ACTION_START
                if (userAgent.isNotBlank()) putExtra(EXTRA_USER_AGENT, userAgent)
            }
            runCatching {
                ContextCompat.startForegroundService(appCtx, intent)
            }
        }

        fun pingNow(context: Context, userAgent: String = "") {
            val appCtx = context.applicationContext
            if (userAgent.isNotBlank()) {
                VahanSessionKeepAliveState.cachedUserAgent = userAgent
            }
            val intent = Intent(appCtx, VahanSessionKeepAliveService::class.java).apply {
                action = ACTION_PING_NOW
                if (userAgent.isNotBlank()) putExtra(EXTRA_USER_AGENT, userAgent)
            }
            runCatching {
                ContextCompat.startForegroundService(appCtx, intent)
            }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, VahanSessionKeepAliveService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { appCtx.stopService(intent) }
            VahanSessionKeepAliveState.update { it.copy(running = false) }
        }
    }
}
