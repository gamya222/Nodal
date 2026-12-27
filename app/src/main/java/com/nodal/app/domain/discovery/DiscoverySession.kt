package com.nodal.app.domain.discovery

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal const val DISCOVERY_DURATION_MS = 30_000L

internal enum class DiscoveryTransport { BLE }

internal data class DiscoveredPeer(
    val token: Long,
    val transport: DiscoveryTransport,
    val protocolVersion: Int,
    val rssi: Int?,
    val firstSeen: Long,
    val lastSeen: Long,
)

internal enum class DiscoveryIssue {
    HARDWARE_UNSUPPORTED, PERMISSION_REQUIRED, BLUETOOTH_OFF, CAPABILITY_UNKNOWN,
    ADVERTISING_UNSUPPORTED, SCANNER_UNAVAILABLE, ADVERTISER_UNAVAILABLE,
    SCAN_FAILED, ADVERTISE_FAILED, DATA_TOO_LARGE, ADVERTISING_BUSY, STARTUP_TIMEOUT,
    PLATFORM_ERROR, CLEANUP_FAILED,
}

internal class DiscoveryException(val issue: DiscoveryIssue, val code: Int? = null) : RuntimeException()

internal interface DiscoveryRadio {
    fun blockingIssue(): DiscoveryIssue?
    fun scan(result: (ByteArray?, Int?) -> Unit, failure: (DiscoveryException) -> Unit): AutoCloseable
    fun scanForReconnect(result: (ByteArray?, Int?) -> Unit, failure: (DiscoveryException) -> Unit): AutoCloseable = scan(result, failure)
    fun scanInBackground(result: (ByteArray?, Int?) -> Unit, failure: (DiscoveryException) -> Unit): AutoCloseable = scanForReconnect(result, failure)
    fun advertise(token: Long, windowMs: Long, ready: () -> Unit, failure: (DiscoveryException) -> Unit): AutoCloseable
}

internal enum class DiscoveryPhase { IDLE, STARTING, DISCOVERING, STOPPED, EXPIRED, FAILED }
internal enum class ScanStatus { OFF, REQUESTED, RECEIVING }
internal enum class AdvertisingStatus { OFF, STARTING, ACTIVE }

internal data class DiscoveryState(
    val phase: DiscoveryPhase = DiscoveryPhase.IDLE,
    val scan: ScanStatus = ScanStatus.OFF,
    val advertising: AdvertisingStatus = AdvertisingStatus.OFF,
    val issue: DiscoveryIssue? = null,
    val platformCode: Int? = null,
    val cleanupFailed: Boolean = false,
    val peers: List<DiscoveredPeer> = emptyList(),
) {
    val active get() = phase == DiscoveryPhase.STARTING || phase == DiscoveryPhase.DISCOVERING
    val canStart get() = !active && !cleanupFailed
}

/** Owned by the foreground destination. Entry points and radio callbacks use the same main thread. */
internal class DiscoverySession(
    private val radio: DiscoveryRadio,
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val tokens: DiscoveryTokenProvider,
    private val durationMs: Long = DISCOVERY_DURATION_MS,
    private val staleMs: Long = 15_000,
    private val startupMs: Long = 5_000,
) {
    // Each Run instance identifies one operation for callback isolation, even when its token is reused.
    private class Run(val token: Long) {
        var scan: AutoCloseable? = null
        var advertiser: AutoCloseable? = null
        var deadline: Job? = null
        var startup: Job? = null
        var expiry: Job? = null
        val peers = LinkedHashMap<Long, DiscoveredPeer>()
    }

    private var run: Run? = null
    val localToken: Long? get() = run?.token
    private val mutableState = MutableStateFlow(DiscoveryState())
    val state = mutableState.asStateFlow()

    fun start(windowMs: Long = durationMs, rotateTokenAfterMs: Long? = null, lowPower: Boolean = false) {
        if (!scope.isActive || !state.value.canStart || run != null) return
        radio.blockingIssue()?.let {
            mutableState.value = DiscoveryState(DiscoveryPhase.FAILED, issue = it)
            return
        }
        val current = Run(tokens.sessionStarted(rotateTokenAfterMs))
        run = current
        mutableState.value = DiscoveryState(DiscoveryPhase.STARTING, advertising = AdvertisingStatus.STARTING)
        try {
            val result: (ByteArray?, Int?) -> Unit = { bytes, rssi -> observe(current, bytes, rssi) }
            val failure: (DiscoveryException) -> Unit = { fail(current, it) }
            val scan = when {
                lowPower -> radio.scanInBackground(result, failure)
                rotateTokenAfterMs != null -> radio.scanForReconnect(result, failure)
                else -> radio.scan(result, failure)
            }
            if (run !== current) {
                scan.close()
                return
            }
            current.scan = scan
            if (state.value.scan == ScanStatus.OFF) {
                mutableState.value = state.value.copy(scan = ScanStatus.REQUESTED)
            }
            val advertiser = radio.advertise(current.token, windowMs, { advertised(current) }, { fail(current, it) })
            if (run !== current) {
                advertiser.close()
                return
            }
            current.advertiser = advertiser
            current.deadline = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    delay(windowMs)
                    if (run === current) finish(DiscoveryPhase.EXPIRED)
                } finally {
                    if (run === current) finish(DiscoveryPhase.STOPPED)
                }
            }
            if (state.value.advertising != AdvertisingStatus.ACTIVE) {
                current.startup = scope.launch {
                    delay(startupMs)
                    fail(current, DiscoveryException(DiscoveryIssue.STARTUP_TIMEOUT))
                }
            }
        } catch (error: DiscoveryException) {
            if (run === current) fail(current, error)
            else mutableState.value = state.value.copy(cleanupFailed = true)
        }
    }

    fun stop() = finish(DiscoveryPhase.STOPPED)

    fun availabilityChanged(issue: DiscoveryIssue?) {
        if (issue != null && run != null) finish(DiscoveryPhase.FAILED, DiscoveryException(issue))
    }

    private fun advertised(current: Run) {
        if (run !== current || !checkAvailability()) return
        current.startup?.cancel()
        mutableState.value = state.value.copy(
            phase = DiscoveryPhase.DISCOVERING,
            advertising = AdvertisingStatus.ACTIVE,
        )
    }

    private fun observe(current: Run, bytes: ByteArray?, rssi: Int?) {
        if (run !== current || !checkAvailability()) return
        val token = DiscoveryProtocol.decode(bytes)
        if (token == null || token == current.token) return
        val seen = now()
        val previous = current.peers[token]?.takeIf { seen - it.lastSeen < staleMs }
        current.peers[token] = DiscoveredPeer(
            token, DiscoveryTransport.BLE, DiscoveryProtocol.VERSION, rssi, previous?.firstSeen ?: seen, seen,
        )
        publishPeers(current)
        if (current.expiry?.isActive != true) scheduleExpiry(current)
    }

    private fun checkAvailability(): Boolean {
        availabilityChanged(radio.blockingIssue())
        return run != null
    }

    private fun publishPeers(current: Run) {
        val time = now()
        current.peers.values.removeAll { time - it.lastSeen >= staleMs }
        mutableState.value = state.value.copy(scan = ScanStatus.RECEIVING, peers = current.peers.values.toList())
    }

    private fun scheduleExpiry(current: Run) {
        current.expiry = scope.launch {
            while (run === current) {
                val oldest = current.peers.values.minOfOrNull { it.lastSeen } ?: break
                delay((oldest + staleMs - now()).coerceAtLeast(1))
                publishPeers(current)
            }
        }
    }

    private fun fail(current: Run, error: DiscoveryException) {
        if (run === current) finish(DiscoveryPhase.FAILED, error)
    }

    private fun finish(phase: DiscoveryPhase, error: DiscoveryException? = null) {
        val current = run ?: return
        run = null
        current.deadline?.cancel()
        current.startup?.cancel()
        current.expiry?.cancel()
        val scanStopped = close(current.scan)
        val advertisingStopped = close(current.advertiser)
        tokens.sessionEnded()
        mutableState.value = DiscoveryState(
            phase = phase,
            issue = error?.issue,
            platformCode = error?.code,
            cleanupFailed = !scanStopped || !advertisingStopped,
        )
    }

    private fun close(operation: AutoCloseable?): Boolean = try {
        operation?.close()
        true
    } catch (_: DiscoveryException) {
        false
    }
}
