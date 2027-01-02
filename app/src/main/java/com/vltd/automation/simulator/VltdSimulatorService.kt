package com.vltd.automation.simulator

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.vltd.automation.MainActivity
import com.vltd.automation.R
import com.vltd.automation.model.ActivationStatusResult
import com.vltd.automation.security.UrlValidator
import com.vltd.automation.util.CrashGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class SimulatorRunStatus(val label: String) {
    STOPPED("STOPPED"),
    CONNECTING("CONNECTING"),
    SENDING("SENDING"),
    ERROR("ERROR")
}

/**
 * Tracks the latest live GREEN/RED checks scraped from vltdactivation.xhtml for a specific
 * vehicle/IMEI so that both AutomationEngine and VltdSimulatorService skip every already-GREEN
 * check and push packets ONLY for remaining RED checks.
 */
data class ActivationCheckSnapshot(
    val knownVehicleKeys: Set<String> = emptySet(),
    val imeiClean: String = "",
    val passedTypes: Set<VltdPacketType> = emptySet(),
    val updatedAtMs: Long = 0L
) {
    fun matchesDevice(vehicleReg: String, imei: String): Boolean {
        if (updatedAtMs <= 0L) return false
        val targetReg = cleanAlnum(vehicleReg).takeUnless {
            it.isEmpty() || it == VltdPacketConfig.DEFAULT_VEHICLE_REG
        }.orEmpty()
        val targetImei = imei.trim().replace(Regex("[^0-9]"), "")

        val hasSnapReg = knownVehicleKeys.isNotEmpty()
        val hasSnapImei = imeiClean.isNotEmpty()

        // Never match if both sides specify a different IMEI
        if (targetImei.isNotEmpty() && hasSnapImei && targetImei != imeiClean) return false

        // Never match if both sides specify a non-default vehicle reg and none of the known keys match
        val regMatches = targetReg.isNotEmpty() && hasSnapReg && targetReg in knownVehicleKeys
        if (targetReg.isNotEmpty() && hasSnapReg && !regMatches) return false

        val imeiMatches = targetImei.isNotEmpty() && hasSnapImei && targetImei == imeiClean
        return imeiMatches || regMatches
    }

    companion object {
        internal fun cleanAlnum(raw: String?): String =
            raw.orEmpty().trim().uppercase(Locale.US).replace(Regex("[^A-Z0-9]"), "")

        fun fromActivationStatus(status: ActivationStatusResult, fallbackVehicle: String = ""): ActivationCheckSnapshot {
            val keys = LinkedHashSet<String>()
            fun addKey(raw: String?) {
                val trimmed = raw.orEmpty().trim()
                if (trimmed.isEmpty()) return
                val full = cleanAlnum(trimmed)
                if (full.isNotEmpty() && full != VltdPacketConfig.DEFAULT_VEHICLE_REG) {
                    keys.add(full)
                }
                // Also capture leading registration token if label has trailing text (e.g. "GJ16AB1234 (Pending)")
                val leading = trimmed.split(Regex("[\\s(|/]"), limit = 2).firstOrNull().orEmpty()
                val leadingClean = cleanAlnum(leading)
                if (leadingClean.length >= 6 && leadingClean != VltdPacketConfig.DEFAULT_VEHICLE_REG) {
                    keys.add(leadingClean)
                }
            }
            addKey(status.vehicleKey)
            addKey(status.vehicleLabel)
            addKey(fallbackVehicle)

            val imeiClean = status.imei.trim().replace(Regex("[^0-9]"), "")
            return ActivationCheckSnapshot(
                knownVehicleKeys = keys,
                imeiClean = imeiClean,
                passedTypes = VltdPacketBuilder.passedPacketTypes(status).toSet(),
                updatedAtMs = System.currentTimeMillis()
            )
        }
    }
}

data class VltdSimulatorSnapshot(
    val running: Boolean = false,
    val status: SimulatorRunStatus = SimulatorRunStatus.STOPPED,
    val packetsSent: Int = 0,
    val lastDetail: String = "Simulator ready (Primary :9031 / Emergency :9032)",
    val endpointSummary: String = VltdTcpEndpoint().summary(),
    val logs: List<String> = emptyList(),
    val lastChecks: ActivationCheckSnapshot = ActivationCheckSnapshot()
)

/**
 * Process-wide live state shared between VltdSimulatorService, AutomationEngine, and MainActivity.
 */
object VltdSimulatorState {

    private const val MAX_LOG_ENTRIES = 120

    private val stateLock = Any()
    private val notifyLock = Any()
    private val sequenceCounter = AtomicInteger(0)

    @Volatile
    var snapshot: VltdSimulatorSnapshot = VltdSimulatorSnapshot()
        private set

    private val listeners = CopyOnWriteArraySet<(VltdSimulatorSnapshot) -> Unit>()

    fun addListener(listener: (VltdSimulatorSnapshot) -> Unit) {
        listeners.add(listener)
        val current = snapshot
        runCatching { listener(current) }
    }

    fun removeListener(listener: (VltdSimulatorSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun nextSequenceNumber(): Int = sequenceCounter.incrementAndGet()

    fun update(transform: (VltdSimulatorSnapshot) -> VltdSimulatorSnapshot) {
        synchronized(stateLock) {
            snapshot = transform(snapshot)
        }
        synchronized(notifyLock) {
            val latest = snapshot
            listeners.forEach { runCatching { it(latest) } }
        }
    }

    fun appendLog(message: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "[$ts] $message"
        update { cur ->
            val updated = ArrayList<String>(minOf(cur.logs.size + 1, MAX_LOG_ENTRIES))
            updated.add(line)
            if (cur.logs.isNotEmpty()) {
                updated.addAll(cur.logs.take(MAX_LOG_ENTRIES - 1))
            }
            cur.copy(logs = updated)
        }
    }

    fun recordPacketResult(result: PacketSendResult, keepCurrentStatus: Boolean = false) {
        val detail = if (result.success) {
            "TX [${result.packetType.sequenceLabel}] -> ${result.host}:${result.port}: ${result.preview(76)}"
        } else {
            "ERR [${result.packetType.sequenceLabel}] -> ${result.host}:${result.port}: ${result.errorMessage}"
        }
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        update { cur ->
            val updated = ArrayList<String>(minOf(cur.logs.size + 1, MAX_LOG_ENTRIES))
            updated.add("[$ts] $detail")
            if (cur.logs.isNotEmpty()) {
                updated.addAll(cur.logs.take(MAX_LOG_ENTRIES - 1))
            }
            val nextStatus = when {
                keepCurrentStatus -> cur.status
                result.success && cur.running -> SimulatorRunStatus.SENDING
                !result.success && cur.running -> SimulatorRunStatus.ERROR
                else -> cur.status
            }
            cur.copy(
                status = nextStatus,
                packetsSent = if (result.success) cur.packetsSent + 1 else cur.packetsSent,
                lastDetail = if (result.success) {
                    "Sent ${result.packetType.code} to ${result.host}:${result.port}"
                } else {
                    "Failed ${result.packetType.code} (${result.host}:${result.port}): ${result.errorMessage}"
                },
                logs = updated
            )
        }
    }

    fun clearLogs() {
        update { it.copy(logs = emptyList()) }
    }

    /**
     * Records live GREEN/RED checks scraped from vltdactivation.xhtml so simulator loops and
     * manual batch pushes automatically skip already-GREEN checks.
     */
    fun updateFromActivationStatus(status: ActivationStatusResult, fallbackVehicle: String = "") {
        if (status.checks.isEmpty()) return
        val checkSnap = ActivationCheckSnapshot.fromActivationStatus(status, fallbackVehicle)
        update { it.copy(lastChecks = checkSnap) }
    }

    fun clearActivationChecks() {
        update { it.copy(lastChecks = ActivationCheckSnapshot()) }
    }

    /**
     * Returns (pendingRedPackets, skippedGreenPackets) for the given vehicle/IMEI based on the
     * latest live portal status. If no matching status has been fetched for this vehicle/IMEI yet,
     * all 5 packets are returned as pending and skippedGreen is empty.
     */
    fun pendingAndSkippedFor(
        vehicleReg: String,
        imei: String
    ): Pair<List<VltdPacketType>, List<VltdPacketType>> {
        val snap = snapshot.lastChecks
        if (!snap.matchesDevice(vehicleReg, imei)) {
            return VltdPacketType.FULL_SEQUENCE to emptyList()
        }
        val passed = VltdPacketType.FULL_SEQUENCE.filter { it in snap.passedTypes }
        val pending = VltdPacketBuilder.filterPendingPackets(snap.passedTypes)
        return pending to passed
    }
}

/**
 * Background Foreground Service that continuously transmits the 5-packet AIS-140 VLTD sequence
 * ($LGN -> $HEL -> $PVT -> $EPB,EMR -> $EPB,SEM) over dual-port TCP (Primary :9031, Emergency :9032).
 */
class VltdSimulatorService : Service() {

    private val serviceExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        CrashGuard.recordHandledThrowable(applicationContext, "VltdSimulatorService", throwable)
        VltdSimulatorState.appendLog("Simulator error: ${throwable.message ?: throwable.javaClass.simpleName}")
        VltdSimulatorState.update {
            it.copy(
                running = false,
                status = SimulatorRunStatus.ERROR,
                lastDetail = "Simulator recovered from error: ${throwable.message ?: throwable.javaClass.simpleName}"
            )
        }
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + serviceExceptionHandler)
    private var loopJob: Job? = null
    private val loopGeneration = AtomicInteger(0)
    @Volatile
    private var isForegroundActive: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopLoopAndService()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val startGen = intent.getIntExtra(EXTRA_START_GEN, -1)
                if (stopRequested.get() || (startGen > 0 && startGen != latestStartGen.get())) {
                    // Stop was requested while startForegroundService was queued; honor Android FGS
                    // contract safely on O+ if needed, then exit cleanly without running the loop.
                    promoteToForeground("Stopping simulator...")
                    stopLoopAndService()
                    return START_NOT_STICKY
                }

                val endpoint = VltdTcpEndpoint(
                    host = intent.getStringExtra(EXTRA_HOST) ?: VltdTcpEndpoint.DEFAULT_HOST,
                    primaryPort = intent.getIntExtra(EXTRA_PRIMARY_PORT, VltdTcpEndpoint.DEFAULT_PRIMARY_PORT),
                    emergencyPort = intent.getIntExtra(EXTRA_EMERGENCY_PORT, VltdTcpEndpoint.DEFAULT_EMERGENCY_PORT)
                ).normalized()

                val rawImei = intent.getStringExtra(EXTRA_IMEI).orEmpty()
                if (!VltdPacketBuilder.isValidImei(rawImei)) {
                    promoteToForeground("Invalid IMEI — stopping simulator")
                    VltdSimulatorState.appendLog("Rejected simulator start: invalid IMEI.")
                    stopLoopAndService()
                    return START_NOT_STICKY
                }

                val config = VltdPacketConfig(
                    imei = VltdPacketBuilder.normalizeImei(rawImei),
                    vehicleReg = VltdPacketBuilder.normalizeVehicleReg(
                        intent.getStringExtra(EXTRA_VEHICLE_REG).orEmpty()
                    ),
                    latitude = intent.getDoubleExtra(EXTRA_LAT, VltdPacketConfig.DEFAULT_LATITUDE),
                    longitude = intent.getDoubleExtra(EXTRA_LON, VltdPacketConfig.DEFAULT_LONGITUDE),
                    vendor = VltdPacketBuilder.sanitizeProtocolToken(
                        intent.getStringExtra(EXTRA_VENDOR).orEmpty(),
                        VltdPacketConfig.DEFAULT_VENDOR
                    ),
                    firmware = VltdPacketBuilder.sanitizeProtocolToken(
                        intent.getStringExtra(EXTRA_FIRMWARE).orEmpty(),
                        VltdPacketConfig.DEFAULT_FIRMWARE,
                        maxLen = 20
                    ),
                    mobile = VltdPacketBuilder.normalizeMobile(intent.getStringExtra(EXTRA_MOBILE).orEmpty())
                )
                val intervalSec = intent.getIntExtra(EXTRA_INTERVAL_SEC, 4).coerceIn(2, 300)

                if (!promoteToForeground("Simulating VLTD packets -> ${endpoint.host}:${endpoint.primaryPort}")) {
                    VltdSimulatorState.appendLog("Foreground start unavailable; stopping simulator service.")
                    VltdSimulatorState.update {
                        it.copy(
                            running = false,
                            status = SimulatorRunStatus.ERROR,
                            lastDetail = "Could not start simulator foreground service."
                        )
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }
                startContinuousLoop(endpoint, config, intervalSec)
                // START_NOT_STICKY prevents Android from reviving the service with a null intent
                return START_NOT_STICKY
            }
            else -> {
                stopLoopAndService()
                return START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        loopGeneration.incrementAndGet()
        loopJob?.cancel()
        serviceScope.cancel()
        if (VltdSimulatorState.snapshot.running) {
            VltdSimulatorState.update {
                it.copy(
                    running = false,
                    status = SimulatorRunStatus.STOPPED,
                    lastDetail = "Simulator stopped."
                )
            }
        }
        isForegroundActive = false
        super.onDestroy()
    }

    private fun startContinuousLoop(
        endpoint: VltdTcpEndpoint,
        config: VltdPacketConfig,
        intervalSec: Int
    ) {
        val myGen = loopGeneration.incrementAndGet()
        loopJob?.cancel()
        VltdSimulatorState.update {
            it.copy(
                running = true,
                status = SimulatorRunStatus.CONNECTING,
                endpointSummary = endpoint.summary(),
                lastDetail = "Starting red-only VLTD stream -> ${endpoint.summary()}"
            )
        }
        VltdSimulatorState.appendLog(
            "Started VLTD Simulator: ${endpoint.summary()} | IMEI=${UrlValidator.maskIdentifier(config.imei)} | VReg=${config.vehicleReg} | Interval=${intervalSec}s"
        )

        loopJob = serviceScope.launch {
            var cycle = 0
            try {
                while (isActive && loopGeneration.get() == myGen) {
                    val (pendingTypes, skippedGreen) = VltdSimulatorState.pendingAndSkippedFor(
                        config.vehicleReg,
                        config.imei
                    )
                    if (pendingTypes.isEmpty()) {
                        if (loopGeneration.get() != myGen) break
                        VltdSimulatorState.appendLog(
                            "All 5/5 VLTD checks already GREEN (${skippedGreen.joinToString(",") { it.code }}) — auto-stopping simulator."
                        )
                        VltdSimulatorState.update {
                            it.copy(
                                running = false,
                                status = SimulatorRunStatus.STOPPED,
                                lastDetail = "All 5/5 checks GREEN — simulator auto-stopped (no duplicate packets sent)."
                            )
                        }
                        if (isForegroundActive && loopGeneration.get() == myGen) {
                            runCatching {
                                ServiceCompat.stopForeground(
                                    this@VltdSimulatorService,
                                    ServiceCompat.STOP_FOREGROUND_REMOVE
                                )
                            }
                            isForegroundActive = false
                        }
                        if (loopGeneration.get() == myGen) {
                            stopSelf()
                        }
                        break
                    }

                    cycle++
                    val skippedNote = if (skippedGreen.isNotEmpty()) {
                        " | Skipping GREEN: ${skippedGreen.joinToString(",") { it.code }}"
                    } else {
                        ""
                    }
                    VltdSimulatorState.appendLog(
                        "--- [Cycle #$cycle] Pushing RED packets: ${pendingTypes.joinToString(" -> ") { it.code }}$skippedNote ---"
                    )

                    val results = VltdTcpClient.sendSequence(
                        endpoint = endpoint,
                        baseConfig = config,
                        types = pendingTypes,
                        stepDelayMs = VltdTcpEndpoint.DEFAULT_STEP_DELAY_MS,
                        seqNumProvider = VltdSimulatorState::nextSequenceNumber,
                        shouldSend = { ptype ->
                            if (!isActive || loopGeneration.get() != myGen) {
                                false
                            } else {
                                val (stillPending, _) = VltdSimulatorState.pendingAndSkippedFor(
                                    config.vehicleReg,
                                    config.imei
                                )
                                if (ptype !in stillPending) {
                                    VltdSimulatorState.appendLog("SKIP [${ptype.label}] — already GREEN on portal.")
                                    false
                                } else {
                                    true
                                }
                            }
                        }
                    ) { _, _, res ->
                        if (!isActive || loopGeneration.get() != myGen) return@sendSequence
                        VltdSimulatorState.recordPacketResult(res)
                        val (stillPending, _) = VltdSimulatorState.pendingAndSkippedFor(
                            config.vehicleReg,
                            config.imei
                        )
                        updateNotification(
                            "TX: ${VltdSimulatorState.snapshot.packetsSent} • ${res.packetType.code} (${stillPending.size} red left) -> ${endpoint.host}:${res.port}"
                        )
                    }
                    val attemptedCount = results.size
                    val okCount = results.count { it.success }
                    if (!isActive || loopGeneration.get() != myGen) break
                    if (attemptedCount > 0 && okCount == 0) {
                        VltdSimulatorState.update {
                            it.copy(
                                status = SimulatorRunStatus.ERROR,
                                lastDetail = "No TCP listener reachable at ${endpoint.host}:${endpoint.primaryPort}/:${endpoint.emergencyPort}"
                            )
                        }
                    } else if (attemptedCount > 0) {
                        VltdSimulatorState.update {
                            it.copy(
                                status = SimulatorRunStatus.SENDING,
                                lastDetail = "Cycle #$cycle done ($okCount/$attemptedCount RED sent, ${skippedGreen.size} GREEN skipped) • next in ${intervalSec}s"
                            )
                        }
                    }
                    delay(intervalSec * 1_000L)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                CrashGuard.recordHandledThrowable(applicationContext, "VltdSimulatorService.loop", ex)
                VltdSimulatorState.appendLog("Simulator loop error: ${ex.message ?: ex.javaClass.simpleName}")
                VltdSimulatorState.update {
                    it.copy(
                        running = false,
                        status = SimulatorRunStatus.ERROR,
                        lastDetail = "Simulator error: ${ex.message ?: ex.javaClass.simpleName}"
                    )
                }
                if (isForegroundActive && loopGeneration.get() == myGen) {
                    runCatching {
                        ServiceCompat.stopForeground(
                            this@VltdSimulatorService,
                            ServiceCompat.STOP_FOREGROUND_REMOVE
                        )
                    }
                    isForegroundActive = false
                }
                if (loopGeneration.get() == myGen) {
                    stopSelf()
                }
            }
        }
    }

    private fun stopLoopAndService() {
        loopGeneration.incrementAndGet()
        loopJob?.cancel()
        loopJob = null
        if (VltdSimulatorState.snapshot.running) {
            VltdSimulatorState.appendLog("Simulator stopped.")
        }
        VltdSimulatorState.update {
            it.copy(
                running = false,
                status = SimulatorRunStatus.STOPPED,
                lastDetail = "Simulator stopped."
            )
        }
        if (isForegroundActive) {
            runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
            isForegroundActive = false
        }
        stopSelf()
    }

    private fun promoteToForeground(contentText: String): Boolean {
        val notification = buildNotification(contentText)
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isForegroundActive = true
            true
        }.getOrDefault(false)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "VLTD Packet Simulator",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Transmits simulated AIS-140 VLTD telemetry packets to your configured TCP server"
                setShowBadge(false)
            }
            runCatching {
                getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
            }
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            201,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, VltdSimulatorService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            this,
            202,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("VLTD Packet Simulator Active")
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_stat_session)
            .setContentIntent(pi)
            .addAction(0, "Stop", stopPi)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun updateNotification(contentText: String) {
        if (!isForegroundActive) return
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(
                NOTIFICATION_ID,
                buildNotification(contentText)
            )
        }
    }

    companion object {
        const val CHANNEL_ID = "vltd_packet_simulator_channel"
        // Must stay distinct from VahanSessionKeepAliveService (4101 active / 4102 expired)
        const val NOTIFICATION_ID = 4103

        const val ACTION_START = "com.vltd.automation.simulator.ACTION_START"
        const val ACTION_STOP = "com.vltd.automation.simulator.ACTION_STOP"

        private const val EXTRA_HOST = "extra_host"
        private const val EXTRA_PRIMARY_PORT = "extra_primary_port"
        private const val EXTRA_EMERGENCY_PORT = "extra_emergency_port"
        private const val EXTRA_IMEI = "extra_imei"
        private const val EXTRA_VEHICLE_REG = "extra_vehicle_reg"
        private const val EXTRA_LAT = "extra_lat"
        private const val EXTRA_LON = "extra_lon"
        private const val EXTRA_VENDOR = "extra_vendor"
        private const val EXTRA_FIRMWARE = "extra_firmware"
        private const val EXTRA_MOBILE = "extra_mobile"
        private const val EXTRA_INTERVAL_SEC = "extra_interval_sec"
        private const val EXTRA_START_GEN = "extra_start_gen"

        private val stopRequested = AtomicBoolean(false)
        private val latestStartGen = AtomicInteger(0)

        fun start(
            context: Context,
            endpoint: VltdTcpEndpoint,
            config: VltdPacketConfig,
            intervalSec: Int
        ): Boolean {
            if (!VltdPacketBuilder.isValidImei(config.imei)) return false
            val safe = endpoint.normalized()
            val gen = latestStartGen.incrementAndGet()
            stopRequested.set(false)
            val intent = Intent(context.applicationContext, VltdSimulatorService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_START_GEN, gen)
                putExtra(EXTRA_HOST, safe.host)
                putExtra(EXTRA_PRIMARY_PORT, safe.primaryPort)
                putExtra(EXTRA_EMERGENCY_PORT, safe.emergencyPort)
                putExtra(EXTRA_IMEI, VltdPacketBuilder.normalizeImei(config.imei))
                putExtra(EXTRA_VEHICLE_REG, VltdPacketBuilder.normalizeVehicleReg(config.vehicleReg))
                putExtra(EXTRA_LAT, config.latitude)
                putExtra(EXTRA_LON, config.longitude)
                putExtra(EXTRA_VENDOR, config.vendor.trim())
                putExtra(EXTRA_FIRMWARE, config.firmware.trim())
                putExtra(EXTRA_MOBILE, config.mobile.trim())
                putExtra(EXTRA_INTERVAL_SEC, intervalSec.coerceIn(2, 300))
            }
            return runCatching {
                ContextCompat.startForegroundService(context.applicationContext, intent)
                true
            }.getOrDefault(false)
        }

        fun stop(context: Context) {
            stopRequested.set(true)
            latestStartGen.incrementAndGet()
            val appCtx = context.applicationContext
            if (!VltdSimulatorState.snapshot.running) {
                runCatching { appCtx.stopService(Intent(appCtx, VltdSimulatorService::class.java)) }
                return
            }
            val intent = Intent(appCtx, VltdSimulatorService::class.java).apply {
                action = ACTION_STOP
            }
            val sent = runCatching {
                appCtx.startService(intent)
                true
            }.getOrDefault(false)
            if (!sent) {
                runCatching { appCtx.stopService(Intent(appCtx, VltdSimulatorService::class.java)) }
            }
        }
    }
}
