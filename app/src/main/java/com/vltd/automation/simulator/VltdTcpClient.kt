package com.vltd.automation.simulator

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Dual-port TCP endpoint for AIS-140 VLTD packet transmission:
 *  - Primary port (default 9031): $LGN, $HEL, $PVT
 *  - Emergency port (default 9032): $EPB,EMR, $EPB,SEM
 */
data class VltdTcpEndpoint(
    val host: String = DEFAULT_HOST,
    val primaryPort: Int = DEFAULT_PRIMARY_PORT,
    val emergencyPort: Int = DEFAULT_EMERGENCY_PORT,
    val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    val soTimeoutMs: Int = DEFAULT_SO_TIMEOUT_MS
) {
    fun normalized(): VltdTcpEndpoint = copy(
        host = sanitizeHost(host),
        primaryPort = primaryPort.coerceIn(1, 65535),
        emergencyPort = emergencyPort.coerceIn(1, 65535),
        connectTimeoutMs = connectTimeoutMs.coerceIn(500, 30_000),
        soTimeoutMs = soTimeoutMs.coerceIn(500, 30_000)
    )

    fun portFor(type: VltdPacketType): Int =
        if (type.isEmergency) emergencyPort else primaryPort

    fun summary(): String = "$host | Primary :$primaryPort | Emergency :$emergencyPort"

    fun portMismatchWarning(): String? = when {
        host.contains("parivahan.gov.in", ignoreCase = true) &&
            (primaryPort != DEFAULT_PRIMARY_PORT || emergencyPort != DEFAULT_EMERGENCY_PORT) ->
            "Parivahan uses Primary :$DEFAULT_PRIMARY_PORT (LGN/HEL/PVT) & Emergency :$DEFAULT_EMERGENCY_PORT (EMR/SEM)"
        !host.equals("localhost", ignoreCase = true) &&
            !host.equals("127.0.0.1") &&
            primaryPort == emergencyPort ->
            "Primary & Emergency ports are identical (:$primaryPort)"
        else -> null
    }

    companion object {
        const val DEFAULT_HOST = "localhost"
        const val DEFAULT_PRIMARY_PORT = 9031
        const val DEFAULT_EMERGENCY_PORT = 9032
        const val DEFAULT_CONNECT_TIMEOUT_MS = 5_000
        const val DEFAULT_SO_TIMEOUT_MS = 4_000
        const val DEFAULT_MAX_RETRIES = 2
        const val DEFAULT_RETRY_BASE_DELAY_MS = 300L
        const val DEFAULT_STEP_DELAY_MS = 120L
        const val DEFAULT_EMERGENCY_STEP_DELAY_MS = 150L

        private val SCHEME_PREFIX_REGEX = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*://""")
        private val VALID_HOST_REGEX =
            Regex("""^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*$""")

        fun sanitizeHost(raw: String?): String {
            val cleaned = raw.orEmpty()
                .trim()
                .replace(SCHEME_PREFIX_REGEX, "")
                .substringBefore('/')
                .substringBefore('?')
                .substringBefore('#')
                .substringAfterLast('@')
                .substringBefore(':')
                .trim()
                .lowercase(Locale.US)
            return if (cleaned.isNotEmpty() && cleaned.length <= 253 && VALID_HOST_REGEX.matches(cleaned)) {
                cleaned
            } else {
                DEFAULT_HOST
            }
        }
    }
}

data class PacketSendResult(
    val packetType: VltdPacketType,
    val host: String,
    val port: Int,
    val packet: String,
    val success: Boolean,
    val serverReply: String = "",
    val errorMessage: String = ""
) {
    fun preview(maxChars: Int = 80): String =
        if (packet.length > maxChars) packet.substring(0, maxChars) + "..." else packet
}

/**
 * Pure-Kotlin dual-port TCP client matching ais140-simulator's VLTD connect-and-close pattern.
 * Connecting fresh per packet avoids WinError 10054 / TCP RST errors from servers that drop
 * idle sockets after receiving a packet.
 */
object VltdTcpClient {

    private const val DNS_CACHE_TTL_MS = 60_000L

    private data class CachedDnsEntry(
        val addresses: List<InetAddress>,
        val expiresAtMs: Long
    )

    private val dnsCache = ConcurrentHashMap<String, CachedDnsEntry>()

    internal fun clearDnsCache() {
        dnsCache.clear()
    }

    internal fun resolveAddressesCached(host: String, bypassCache: Boolean = false): List<InetAddress> {
        val now = System.currentTimeMillis()
        if (!bypassCache) {
            val cached = dnsCache[host]
            if (cached != null && cached.expiresAtMs > now && cached.addresses.isNotEmpty()) {
                return cached.addresses
            }
        }
        val sorted = sortAddressesPreferIpv4(InetAddress.getAllByName(host))
        if (sorted.isNotEmpty()) {
            dnsCache[host] = CachedDnsEntry(sorted, now + DNS_CACHE_TTL_MS)
        }
        return sorted
    }

    internal fun invalidateDnsCache(host: String) {
        dnsCache.remove(host)
    }

    internal fun sortAddressesPreferIpv4(addresses: Array<InetAddress>): List<InetAddress> {
        val ipv4 = addresses.filterIsInstance<Inet4Address>()
        val others = addresses.filterNot { it is Inet4Address }
        return ipv4 + others
    }

    internal fun isTransientConnectError(ex: Throwable): Boolean =
        ex is ConnectException ||
            ex is SocketTimeoutException ||
            ex is NoRouteToHostException ||
            ex is UnknownHostException

    internal fun formatConnectError(
        ex: Throwable,
        host: String,
        port: Int,
        attempts: Int
    ): String {
        val raw = ex.message.orEmpty().trim()
        val lower = raw.lowercase(Locale.ROOT)
        val attemptLabel = if (attempts > 1) " after $attempts attempts" else ""
        return when {
            lower.contains("econnrefused") || lower.contains("connection refused") ->
                "Connection refused on $host:$port$attemptLabel (server temporarily busy or verify Primary :9031 / Emergency :9032)"
            ex is SocketTimeoutException || lower.contains("timed out") ->
                "Connection timed out on $host:$port$attemptLabel (check internet/firewall or retry)"
            ex is UnknownHostException ->
                "Could not resolve host $host$attemptLabel (check DNS/internet connection)"
            raw.isNotEmpty() -> "$raw$attemptLabel"
            else -> "${ex.javaClass.simpleName}$attemptLabel"
        }
    }

    /**
     * Transmits a single VLTD packet to the appropriate port (primary for LGN/HEL/PVT,
     * emergency for EMR/SEM). Prefers IPv4 over NAT64/IPv6 when both DNS records exist,
     * retries transient ECONNREFUSED/timeout errors with backoff, and supports immediate
     * coroutine cancellation by closing the active attempt's socket.
     */
    suspend fun sendPacket(
        endpoint: VltdTcpEndpoint,
        config: VltdPacketConfig,
        type: VltdPacketType,
        readReplyTimeoutMs: Int = 0,
        maxRetries: Int = VltdTcpEndpoint.DEFAULT_MAX_RETRIES,
        retryBaseDelayMs: Long = VltdTcpEndpoint.DEFAULT_RETRY_BASE_DELAY_MS
    ): PacketSendResult = withContext(Dispatchers.IO) {
        val safeEndpoint = endpoint.normalized()
        val targetPort = safeEndpoint.portFor(type)
        val packet = VltdPacketBuilder.buildPacket(type, config)
        val totalAttempts = maxRetries.coerceIn(0, 5) + 1
        val payloadBytes = packet.toByteArray(Charsets.UTF_8)

        val activeSockRef = AtomicReference<Socket?>(null)
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                runCatching { activeSockRef.get()?.close() }
            }
        }

        var lastError: Throwable? = null
        var attemptsDone = 0
        var resolvedCandidates: List<InetAddress> = emptyList()

        try {
            for (attempt in 0 until totalAttempts) {
                currentCoroutineContext().ensureActive()
                attemptsDone = attempt + 1

                if (resolvedCandidates.isEmpty() || lastError != null) {
                    resolvedCandidates = try {
                        resolveAddressesCached(
                            host = safeEndpoint.host,
                            bypassCache = attempt > 0 || lastError != null
                        )
                    } catch (ex: UnknownHostException) {
                        invalidateDnsCache(safeEndpoint.host)
                        lastError = ex
                        if (attempt < totalAttempts - 1) {
                            delay((retryBaseDelayMs * (attempt + 1)).coerceAtLeast(100L))
                            continue
                        }
                        break
                    }
                }

                val targetAddr = resolvedCandidates.getOrNull(attempt % resolvedCandidates.size.coerceAtLeast(1))
                val sockAddr = if (targetAddr != null) {
                    InetSocketAddress(targetAddr, targetPort)
                } else {
                    InetSocketAddress(safeEndpoint.host, targetPort)
                }

                val sock = Socket()
                activeSockRef.set(sock)
                try {
                    currentCoroutineContext().ensureActive()
                    var reply = ""
                    sock.use { activeSock ->
                        activeSock.tcpNoDelay = true
                        activeSock.soTimeout = safeEndpoint.soTimeoutMs
                        activeSock.connect(sockAddr, safeEndpoint.connectTimeoutMs)
                        currentCoroutineContext().ensureActive()
                        val out = activeSock.getOutputStream()
                        out.write(payloadBytes)
                        out.flush()

                        if (readReplyTimeoutMs > 0) {
                            activeSock.soTimeout = readReplyTimeoutMs
                            reply = try {
                                val buf = ByteArray(1024)
                                val n = activeSock.getInputStream().read(buf)
                                if (n > 0) String(buf, 0, n, Charsets.UTF_8).trim() else ""
                            } catch (_: SocketTimeoutException) {
                                ""
                            } catch (_: Exception) {
                                ""
                            }
                        }
                        // Signal graceful TCP FIN after flushing payload bytes
                        runCatching { activeSock.shutdownOutput() }
                    }
                    return@withContext PacketSendResult(
                        packetType = type,
                        host = safeEndpoint.host,
                        port = targetPort,
                        packet = packet,
                        success = true,
                        serverReply = reply
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (ex: Exception) {
                    // Re-throw cancellation if our job was cancelled while blocking in connect/read
                    currentCoroutineContext().ensureActive()
                    invalidateDnsCache(safeEndpoint.host)
                    lastError = ex
                    val canRetry = attempt < totalAttempts - 1 && isTransientConnectError(ex)
                    if (!canRetry) break
                    delay((retryBaseDelayMs * (attempt + 1)).coerceAtLeast(100L))
                } finally {
                    activeSockRef.compareAndSet(sock, null)
                    runCatching { if (!sock.isClosed) sock.close() }
                }
            }

            val finalErr = lastError ?: ConnectException("Unable to connect")
            PacketSendResult(
                packetType = type,
                host = safeEndpoint.host,
                port = targetPort,
                packet = packet,
                success = false,
                errorMessage = formatConnectError(finalErr, safeEndpoint.host, targetPort, attemptsDone)
            )
        } finally {
            cancelHandle?.dispose()
            runCatching { activeSockRef.getAndSet(null)?.close() }
        }
    }

    /**
     * Transmits a batch of VLTD packets preserving intra-port order (`LGN -> HEL -> PVT` on Primary,
     * `EMR -> SEM` on Emergency). When Primary and Emergency use distinct ports and both lanes have
     * packets, both port lanes run concurrently in parallel so 5-packet bursts finish ~2x-6x faster.
     *
     * Pass [seqNumProvider] to draw unique monotonic sequence numbers from a shared counter, and
     * optional [shouldSend] to skip packets that turned GREEN mid-batch.
     */
    suspend fun sendSequence(
        endpoint: VltdTcpEndpoint,
        baseConfig: VltdPacketConfig,
        types: List<VltdPacketType> = VltdPacketType.FULL_SEQUENCE,
        startingSeqNum: Int = 1,
        stepDelayMs: Long = VltdTcpEndpoint.DEFAULT_STEP_DELAY_MS,
        seqNumProvider: (() -> Int)? = null,
        shouldSend: ((VltdPacketType) -> Boolean)? = null,
        onStep: (suspend (index: Int, total: Int, result: PacketSendResult) -> Unit)? = null
    ): List<PacketSendResult> {
        if (types.isEmpty()) return emptyList()
        val safeEndpoint = endpoint.normalized()
        val total = types.size
        val localSeq = AtomicInteger(startingSeqNum.coerceAtLeast(1))
        val completedCount = AtomicInteger(0)
        val callbackMutex = Mutex()
        fun nextSeq(): Int = seqNumProvider?.invoke() ?: localSeq.getAndIncrement()

        suspend fun runLane(laneTypes: List<VltdPacketType>, laneGapMs: Long): List<PacketSendResult> {
            val laneResults = ArrayList<PacketSendResult>(laneTypes.size)
            for ((idx, type) in laneTypes.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (shouldSend != null && !shouldSend(type)) {
                    continue
                }
                val seq = nextSeq()
                val result = sendPacket(
                    endpoint = safeEndpoint,
                    config = baseConfig.copy(seqNum = seq),
                    type = type
                )
                laneResults.add(result)
                val stepIndex = completedCount.incrementAndGet()
                if (onStep != null) {
                    callbackMutex.withLock {
                        onStep.invoke(stepIndex, total, result)
                    }
                }
                if (idx < laneTypes.lastIndex && laneGapMs > 0L) {
                    delay(laneGapMs)
                }
            }
            return laneResults
        }

        val primaryLane = types.filterNot { it.isEmergency }
        val emergencyLane = types.filter { it.isEmergency }
        val canParallelizeDualPorts =
            safeEndpoint.primaryPort != safeEndpoint.emergencyPort &&
                primaryLane.isNotEmpty() &&
                emergencyLane.isNotEmpty()

        return if (canParallelizeDualPorts) {
            // Warm DNS cache once before fanning out both TCP port lanes
            withContext(Dispatchers.IO) {
                runCatching { resolveAddressesCached(safeEndpoint.host) }
            }
            val emergencyGapMs = if (stepDelayMs > 0L) {
                maxOf(stepDelayMs, VltdTcpEndpoint.DEFAULT_EMERGENCY_STEP_DELAY_MS)
            } else {
                0L
            }
            coroutineScope {
                val primaryJob = async { runLane(primaryLane, stepDelayMs) }
                val emergencyJob = async { runLane(emergencyLane, emergencyGapMs) }
                primaryJob.await() + emergencyJob.await()
            }
        } else {
            runLane(types, stepDelayMs)
        }
    }
}
