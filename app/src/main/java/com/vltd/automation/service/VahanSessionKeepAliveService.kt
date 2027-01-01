package com.vltd.automation.service

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.vltd.automation.MainActivity
import com.vltd.automation.R
import com.vltd.automation.network.KeepAliveOutcome
import com.vltd.automation.network.KeepAlivePingResult
import com.vltd.automation.network.VahanKeepAliveClient
import com.vltd.automation.util.CrashGuard
import com.vltd.automation.util.NetworkResilience
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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

    private val stateLock = Any()
    private val notifyLock = Any()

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
        val current = snapshot
        runCatching { listener(current) }
    }

    fun removeListener(listener: (KeepAliveSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun update(transform: (KeepAliveSnapshot) -> KeepAliveSnapshot) {
        synchronized(stateLock) {
            snapshot = transform(snapshot)
        }
        synchronized(notifyLock) {
            val latest = snapshot
            listeners.forEach { runCatching { it(latest) } }
        }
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
 * Uses ELAPSED_REALTIME_WAKEUP AlarmManager (setAndAllowWhileIdle) targeting an internal
 * non-exported BroadcastReceiver (zero background FGS starts on API 31-35) + a synchronously
 * acquired bounded WakeLock + ConnectivityManager default-network recovery pings.
 */
class VahanSessionKeepAliveService : Service() {

    private val serviceExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        CrashGuard.recordHandledThrowable(applicationContext, "VahanSessionKeepAliveService", throwable)
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + serviceExceptionHandler)
    private val pingInFlight = AtomicBoolean(false)
    private var currentPingJob: Job? = null
    @Volatile
    private var destroyed: Boolean = false
    @Volatile
    private var stopping: Boolean = false
    @Volatile
    private var isForegroundActive: Boolean = false
    private var consecutiveAuthChallenges = 0
    private var lastAuthChallengeAtMs = 0L
    private var networkCallbackRegistered = false
    private var alarmReceiverRegistered = false

    private val alarmWakeupReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (destroyed || stopping) return
            if (intent?.action != ACTION_ALARM_WAKEUP) return
            if (!isKeepAliveEnabledInPrefs(applicationContext)) {
                stopKeepAliveCleanly("Keep-Alive disabled in Settings")
                return
            }
            triggerPingAsync(forceEvenIfRecent = false)
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (destroyed || stopping) return
            val snap = VahanSessionKeepAliveState.snapshot
            val elapsed = if (snap.lastPingOkMs > 0L) {
                (System.currentTimeMillis() - snap.lastPingOkMs).coerceAtLeast(0L)
            } else {
                Long.MAX_VALUE
            }
            if (snap.running && (elapsed >= NETWORK_RECOVERY_MIN_GAP_MS || snap.consecutiveErrors > 0)) {
                triggerPingAsync(forceEvenIfRecent = false)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        destroyed = false
        stopping = false
        ensureNotificationChannels()
        registerAlarmReceiverSafe()
        registerNetworkCallbackSafe()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        val passedUa = intent?.getStringExtra(EXTRA_USER_AGENT)?.trim().orEmpty()
        if (passedUa.isNotEmpty()) {
            persistCachedUserAgent(applicationContext, passedUa)
        }
        val startedAsFgs = intent == null ||
            intent.getBooleanExtra(EXTRA_STARTED_AS_FGS, action != ACTION_STOP)

        if (action == ACTION_STOP) {
            ensureForegroundBeforeStoppingIfNeeded(startedAsFgs)
            stopKeepAliveCleanly("Stopped by user", startId)
            return START_NOT_STICKY
        }

        // Read plaintext flag directly from SharedPreferences — NEVER instantiate AppPreferences/Keystore on Main thread
        if (!isKeepAliveEnabledInPrefs(applicationContext)) {
            ensureForegroundBeforeStoppingIfNeeded(startedAsFgs)
            stopKeepAliveCleanly("Keep-Alive disabled in Settings", startId)
            return START_NOT_STICKY
        }

        stopping = false

        val startedFg = if (isForegroundActive) {
            updateActiveNotification()
            true
        } else {
            runCatching {
                startForegroundSafely(buildActiveNotification(VahanSessionKeepAliveState.snapshot))
                isForegroundActive = true
                true
            }.getOrDefault(false)
        }
        if (!startedFg) {
            cancelScheduledWakeup()
            VahanSessionKeepAliveState.update { it.copy(running = false) }
            stopSelf(startId)
            return START_NOT_STICKY
        }

        cancelExpiredNotification()
        VahanSessionKeepAliveState.update {
            it.copy(
                running = true,
                lastDetail = it.lastDetail.ifBlank { "All-day keep-alive active" }
            )
        }

        when (action) {
            ACTION_PING_NOW -> triggerPingAsync(forceEvenIfRecent = true)
            ACTION_SCHEDULED_PING -> triggerPingAsync(forceEvenIfRecent = false)
            else -> {
                val snap = VahanSessionKeepAliveState.snapshot
                val elapsed = if (snap.lastPingOkMs > 0L) {
                    (System.currentTimeMillis() - snap.lastPingOkMs).coerceAtLeast(0L)
                } else {
                    Long.MAX_VALUE
                }
                if (elapsed >= IMMEDIATE_PING_THRESHOLD_MS) {
                    triggerPingAsync(forceEvenIfRecent = false)
                } else {
                    scheduleNextWakeup(computeRemainingWakeupDelayMs(elapsed))
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        destroyed = true
        stopping = true
        isForegroundActive = false
        cancelScheduledWakeup()
        unregisterAlarmReceiverSafe()
        unregisterNetworkCallbackSafe()
        currentPingJob?.cancel()
        serviceScope.cancel()
        VahanSessionKeepAliveState.update { it.copy(running = false) }
        super.onDestroy()
    }

    private fun triggerPingAsync(forceEvenIfRecent: Boolean) {
        if (destroyed || stopping || !serviceScope.isActive) return
        if (!pingInFlight.compareAndSet(false, true)) return

        // Acquire bounded WakeLock synchronously before dispatching to IO so Doze cannot sleep in the gap
        val wakeLock = acquireBoundedWakeLock()
        val finished = AtomicBoolean(false)
        fun releaseResources() {
            if (finished.compareAndSet(false, true)) {
                releaseWakeLockSafely(wakeLock)
                pingInFlight.set(false)
            }
        }

        try {
            val job = serviceScope.launch {
                try {
                    if (destroyed || stopping || !isActive) return@launch

                    if (!isKeepAliveEnabledInPrefs(applicationContext)) {
                        stopKeepAliveCleanly("Keep-Alive disabled")
                        return@launch
                    }

                    val now = System.currentTimeMillis()
                    val snap = VahanSessionKeepAliveState.snapshot
                    val elapsed = if (snap.lastPingOkMs > 0L) {
                        (now - snap.lastPingOkMs).coerceAtLeast(0L)
                    } else {
                        Long.MAX_VALUE
                    }

                    if (consecutiveAuthChallenges > 0 &&
                        shouldResetAuthChallenges(snap.lastPingOkMs, lastAuthChallengeAtMs, now)
                    ) {
                        consecutiveAuthChallenges = 0
                        lastAuthChallengeAtMs = 0L
                    }

                    // If foreground automation is busy and Vahan was active recently, defer without
                    // fabricating a fake lastPingOkMs (automation may be on GPSBull OTA, not Vahan)
                    if (VahanSessionKeepAliveState.isAutomationBusy && elapsed < NORMAL_INTERVAL_MS) {
                        scheduleNextWakeup(computeRemainingWakeupDelayMs(elapsed))
                        return@launch
                    }

                    if (!forceEvenIfRecent && snap.lastPingOkMs > 0L && elapsed < MIN_PING_SPACING_MS) {
                        scheduleNextWakeup(computeRemainingWakeupDelayMs(elapsed))
                        return@launch
                    }

                    val ua = resolveCachedUserAgent(applicationContext)
                    val result = withTimeoutOrNull(PING_OVERALL_TIMEOUT_MS) {
                        VahanKeepAliveClient.pingAsync(ua)
                    } ?: KeepAlivePingResult(
                        outcome = KeepAliveOutcome.TRANSIENT_ERROR,
                        httpCode = 0,
                        detail = "Keep-alive ping timed out"
                    )

                    // Prevent zombie notifications / alarm resurrection if service stopped while ping was in flight
                    ensureActive()
                    if (destroyed || stopping || !isKeepAliveEnabledInPrefs(applicationContext)) {
                        return@launch
                    }

                    when (result.outcome) {
                        KeepAliveOutcome.ALIVE -> {
                            consecutiveAuthChallenges = 0
                            lastAuthChallengeAtMs = 0L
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
                            cancelExpiredNotification()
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
                            val challengeNow = System.currentTimeMillis()
                            val currentSnap = VahanSessionKeepAliveState.snapshot
                            if (shouldResetAuthChallenges(currentSnap.lastPingOkMs, lastAuthChallengeAtMs, challengeNow)) {
                                consecutiveAuthChallenges = 0
                            }
                            consecutiveAuthChallenges++
                            lastAuthChallengeAtMs = challengeNow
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
                    releaseResources()
                }
            }
            currentPingJob = job
            job.invokeOnCompletion { releaseResources() }
        } catch (t: Throwable) {
            releaseResources()
            if (t !is CancellationException) throw t
        }
    }

    private fun ensureForegroundBeforeStoppingIfNeeded(startedAsFgs: Boolean) {
        if (isForegroundActive || !startedAsFgs) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                startForegroundSafely(buildActiveNotification(VahanSessionKeepAliveState.snapshot))
                isForegroundActive = true
            }
        }
    }

    private fun handleConfirmedSessionExpired(detail: String) {
        stopping = true
        isForegroundActive = false
        cancelScheduledWakeup()
        VahanSessionKeepAliveState.markSessionExpired(detail)
        showExpiredNotification()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopKeepAliveCleanly(reason: String, startId: Int? = null) {
        stopping = true
        isForegroundActive = false
        cancelScheduledWakeup()
        currentPingJob?.cancel()
        VahanSessionKeepAliveState.update {
            it.copy(running = false, lastDetail = reason)
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        if (startId != null) {
            stopSelf(startId)
        } else {
            stopSelf()
        }
    }

    private fun scheduleNextWakeup(delayMs: Long) {
        if (destroyed || stopping) return
        val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(MIN_WAKEUP_DELAY_MS)
        val pi = createAlarmPendingIntent(this)
        runCatching {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
        }
    }

    private fun cancelScheduledWakeup() {
        cancelScheduledWakeupFor(this)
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
        if (destroyed || stopping) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching {
            nm.notify(NOTIF_ID_ACTIVE, buildActiveNotification(VahanSessionKeepAliveState.snapshot))
        }
    }

    private fun cancelExpiredNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.cancel(NOTIF_ID_EXPIRED) }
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
            putExtra(EXTRA_STARTED_AS_FGS, false)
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
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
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
        runCatching {
            nm.createNotificationChannel(activeCh)
            nm.createNotificationChannel(alertCh)
        }
    }

    private fun registerAlarmReceiverSafe() {
        if (alarmReceiverRegistered) return
        runCatching {
            ContextCompat.registerReceiver(
                this,
                alarmWakeupReceiver,
                IntentFilter(ACTION_ALARM_WAKEUP),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            alarmReceiverRegistered = true
        }
    }

    private fun unregisterAlarmReceiverSafe() {
        if (!alarmReceiverRegistered) return
        runCatching { unregisterReceiver(alarmWakeupReceiver) }
        alarmReceiverRegistered = false
    }

    private fun registerNetworkCallbackSafe() {
        if (networkCallbackRegistered) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching {
            cm.registerDefaultNetworkCallback(networkCallback)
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
        private const val ACTION_SCHEDULED_PING = "com.vltd.automation.action.KEEP_ALIVE_SCHEDULED_PING"
        private const val ACTION_PING_NOW = "com.vltd.automation.action.KEEP_ALIVE_PING"
        private const val ACTION_STOP = "com.vltd.automation.action.KEEP_ALIVE_STOP"
        private const val ACTION_ALARM_WAKEUP = "com.vltd.automation.action.KEEP_ALIVE_ALARM_WAKEUP"
        private const val EXTRA_USER_AGENT = "extra_user_agent"
        private const val EXTRA_STARTED_AS_FGS = "extra_started_as_fgs"

        private const val PLAIN_PREFS_NAME = "vltd_app_prefs"
        private const val KEY_KEEP_ALIVE_ENABLED = "keep_alive_enabled"
        private const val KEY_CACHED_VAHAN_UA = "cached_vahan_ua"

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
        internal const val MIN_WAKEUP_DELAY_MS = 15_000L
        private const val IMMEDIATE_PING_THRESHOLD_MS = 90_000L
        private const val MIN_PING_SPACING_MS = 35_000L
        private const val NETWORK_RECOVERY_MIN_GAP_MS = 90_000L
        private const val PING_OVERALL_TIMEOUT_MS = 30_000L
        private const val PING_WAKELOCK_MAX_MS = 35_000L
        internal const val AUTH_CHALLENGE_RESET_WINDOW_MS = 300_000L // 5 minutes

        internal fun computeRemainingWakeupDelayMs(
            elapsedMs: Long,
            intervalMs: Long = NORMAL_INTERVAL_MS
        ): Long {
            val safeElapsed = elapsedMs.coerceAtLeast(0L)
            val safeInterval = intervalMs.coerceAtLeast(MIN_WAKEUP_DELAY_MS)
            return (safeInterval - safeElapsed).coerceIn(MIN_WAKEUP_DELAY_MS, safeInterval)
        }

        internal fun shouldResetAuthChallenges(
            lastPingOkMs: Long,
            lastChallengeAtMs: Long,
            nowMs: Long
        ): Boolean {
            if (lastChallengeAtMs <= 0L) return false
            if (lastPingOkMs > lastChallengeAtMs) return true
            return (nowMs - lastChallengeAtMs) > AUTH_CHALLENGE_RESET_WINDOW_MS
        }

        private fun plainPrefs(context: Context): SharedPreferences =
            context.applicationContext.getSharedPreferences(PLAIN_PREFS_NAME, Context.MODE_PRIVATE)

        private fun isKeepAliveEnabledInPrefs(context: Context): Boolean = runCatching {
            plainPrefs(context).getBoolean(KEY_KEEP_ALIVE_ENABLED, true)
        }.getOrDefault(true)

        private fun persistCachedUserAgent(context: Context, userAgent: String) {
            val clean = NetworkResilience.sanitizeWebViewUserAgent(userAgent)
            if (clean.isNotBlank()) {
                VahanSessionKeepAliveState.cachedUserAgent = clean
                runCatching {
                    plainPrefs(context).edit().putString(KEY_CACHED_VAHAN_UA, clean).apply()
                }
            }
        }

        private fun resolveCachedUserAgent(context: Context): String {
            val inMem = VahanSessionKeepAliveState.cachedUserAgent.trim()
            if (inMem.isNotEmpty()) return inMem
            val persisted = runCatching {
                plainPrefs(context).getString(KEY_CACHED_VAHAN_UA, "").orEmpty().trim()
            }.getOrDefault("")
            if (persisted.isNotEmpty()) {
                VahanSessionKeepAliveState.cachedUserAgent = persisted
            }
            return persisted
        }

        private fun createAlarmPendingIntent(context: Context): PendingIntent {
            val appCtx = context.applicationContext
            val intent = Intent(ACTION_ALARM_WAKEUP).apply {
                setPackage(appCtx.packageName)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            return PendingIntent.getBroadcast(appCtx, REQ_PING_ALARM, intent, flags)
        }

        private fun cancelScheduledWakeupFor(context: Context) {
            val appCtx = context.applicationContext
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            runCatching { am.cancel(createAlarmPendingIntent(appCtx)) }
            // Also cancel any legacy foreground-service PendingIntent from prior versions
            runCatching {
                val legacyIntent = Intent(appCtx, VahanSessionKeepAliveService::class.java).apply {
                    action = ACTION_PING_NOW
                }
                val noCreateFlags = PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                val legacyPi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    PendingIntent.getForegroundService(appCtx, REQ_PING_ALARM, legacyIntent, noCreateFlags)
                } else {
                    PendingIntent.getService(appCtx, REQ_PING_ALARM, legacyIntent, noCreateFlags)
                }
                if (legacyPi != null) {
                    am.cancel(legacyPi)
                    legacyPi.cancel()
                }
            }
        }

        fun start(context: Context, userAgent: String = "") {
            val appCtx = context.applicationContext
            if (userAgent.isNotBlank()) {
                persistCachedUserAgent(appCtx, userAgent)
            }
            if (!isKeepAliveEnabledInPrefs(appCtx)) {
                cancelScheduledWakeupFor(appCtx)
                return
            }
            val intent = Intent(appCtx, VahanSessionKeepAliveService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_STARTED_AS_FGS, true)
                if (userAgent.isNotBlank()) putExtra(EXTRA_USER_AGENT, userAgent)
            }
            try {
                ContextCompat.startForegroundService(appCtx, intent)
            } catch (_: IllegalStateException) {
                // Covers ForegroundServiceStartNotAllowedException on API 31+
            } catch (_: SecurityException) {
            } catch (_: Exception) {
            }
        }

        fun pingNow(context: Context, userAgent: String = "") {
            val appCtx = context.applicationContext
            if (userAgent.isNotBlank()) {
                persistCachedUserAgent(appCtx, userAgent)
            }
            if (!isKeepAliveEnabledInPrefs(appCtx)) {
                cancelScheduledWakeupFor(appCtx)
                return
            }
            val intent = Intent(appCtx, VahanSessionKeepAliveService::class.java).apply {
                action = ACTION_PING_NOW
                putExtra(EXTRA_STARTED_AS_FGS, true)
                if (userAgent.isNotBlank()) putExtra(EXTRA_USER_AGENT, userAgent)
            }
            try {
                ContextCompat.startForegroundService(appCtx, intent)
            } catch (_: IllegalStateException) {
                // Covers ForegroundServiceStartNotAllowedException on API 31+
            } catch (_: SecurityException) {
            } catch (_: Exception) {
            }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            cancelScheduledWakeupFor(appCtx)
            val intent = Intent(appCtx, VahanSessionKeepAliveService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { appCtx.stopService(intent) }
            VahanSessionKeepAliveState.update { it.copy(running = false) }
        }
    }
}
