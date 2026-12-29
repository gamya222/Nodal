package com.nodal.app.data.communication

import com.nodal.app.data.messaging.Messages
import com.nodal.app.data.messaging.AttachmentFiles
import com.nodal.app.domain.messaging.AttachmentTransfers
import com.nodal.app.domain.messaging.AttachmentPolicy
import com.nodal.app.domain.messaging.AttachmentWifiLease
import com.nodal.app.domain.messaging.DeliveryCoordinator
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.nodal.app.BuildConfig
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.nodal.app.data.discovery.AndroidDiscoveryRadio
import com.nodal.app.data.connection.AndroidGattControlClient
import com.nodal.app.data.connection.BleConnectionFacade
import com.nodal.app.data.connection.DeviceTlsIdentity
import com.nodal.app.data.connection.DeviceRelayIdentity
import com.nodal.app.domain.messaging.RelayCoordinator
import com.nodal.app.data.connection.SecureSessions
import com.nodal.app.data.local.DataStorePeerTrust
import com.nodal.app.data.connection.NodalGattControlServer
import com.nodal.app.data.connection.WifiDirectRadio
import com.nodal.app.domain.discovery.DiscoveryException
import com.nodal.app.domain.discovery.DiscoveryIssue
import com.nodal.app.domain.discovery.DiscoveryPhase
import com.nodal.app.domain.discovery.DiscoverySession
import com.nodal.app.domain.discovery.DiscoveryTokenProvider
import com.nodal.app.domain.connection.ConnectionPhase
import com.nodal.app.domain.connection.ConnectionState
import com.nodal.app.domain.model.DeviceIdentity
import com.nodal.app.domain.repository.PermissionRequestHistoryRepository
import com.nodal.app.domain.repository.DeviceIdentityRepository
import com.nodal.app.domain.usecase.ConnectivityPermissionResolver
import com.nodal.app.domain.usecase.PermissionStateClassifier
import javax.inject.Inject
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import com.nodal.app.domain.connection.TrustedReconnectSchedule
import java.util.UUID
import com.nodal.app.domain.connection.TransportKind
import com.nodal.app.domain.connection.TransportEndpoint
import com.nodal.app.domain.connection.TransportCandidate
import com.nodal.app.domain.connection.TransportPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlin.random.Random

internal class CommunicationRuntime @Inject constructor(
    val messages: Messages,
    val attachmentFiles: AttachmentFiles,
    private val radio: AndroidDiscoveryRadio,
    private val server: NodalGattControlServer,
    client: AndroidGattControlClient,
    private val wifi: WifiDirectRadio,
    tlsIdentity: DeviceTlsIdentity,
    relayIdentity: DeviceRelayIdentity,
    private val peerTrust: DataStorePeerTrust,
    identityRepository: DeviceIdentityRepository,
    private val tokens: DiscoveryTokenProvider,
    resolver: ConnectivityPermissionResolver,
    val classifier: PermissionStateClassifier,
    val history: PermissionRequestHistoryRepository,
    val notifications: MessageNotifications,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    var localIdentity by mutableStateOf<DeviceIdentity?>(null)
        private set
    val connection = BleConnectionFacade(scope, server, client, SecureSessions({ id ->
        tlsIdentity.newContext(id, localIdentity?.takeIf { it.deviceId == id }?.keyGeneration)
    }, peerTrust)) { localIdentity }
    private val mutableContactError = MutableStateFlow<String?>(null)
    val contactError = mutableContactError
    val contacts = peerTrust.observeContacts().catch {
        mutableContactError.value = "Could not load contact trust. Automatic reconnection is paused."
        emit(emptyMap())
    }.stateIn(scope, SharingStarted.Eagerly, emptyMap())
    val delivery = DeliveryCoordinator(scope, messages, { localIdentity?.deviceId }, connection.state, connection::transmit,
        onWriteTimeout = connection::messageWriteTimedOut,
        trustedPin = { id -> peerTrust.read(id)?.takeUnless { it.revoked }?.fingerprint },
        textAllowed = { it.transport != TransportKind.WIFI_DIRECT || !attachmentOwnedWifi },
        onNewMessage = notifications::received)
    val attachments = AttachmentTransfers(scope, messages, attachmentFiles.disk, { localIdentity?.deviceId }, connection.state,
        { id -> peerTrust.read(id)?.takeUnless { it.revoked }?.fingerprint }, connection::transmitAttachment,
        ::prepareAttachmentWifi, ::connectAttachmentWifi, ::useAttachmentWifi, ::finishAttachmentWifi)
    private val relayHints = mutableMapOf<UUID, Pair<Long, Long>>()
    val relay = RelayCoordinator(scope, messages, delivery, { localIdentity?.deviceId }, connection.state,
        ::relayAllowed, { localIdentity?.let { identity -> withContext(Dispatchers.IO) { relayIdentity.load(identity) } } },
        peerTrust::read, peerTrust::relayCard, peerTrust::saveRelayCard, { session.localToken },
        ::rememberRelayHint,
        { relayEndpoint(it) != null }, ::dialRelay,
        { peer -> connection.expectedIncomingPeer = peer }, connection::transmitRelay,
        SystemClock::elapsedRealtime, System::currentTimeMillis)
    init {
        connection.setForeground(false)
        connection.messagingReceiver(delivery::receive)
        connection.attachmentReceiver(attachments::receive)
        connection.relayReceiver(relay::receiveFrame)
        connection.prepareIncomingWifiSwitch = { ticket -> foreground && wifi.prepareIncomingHandoff(ticket) }
        connection.enableIncomingWifiSwitch = wifi::enableIncomingHandoff
        connection.wifiSwitchFailed = ::wifiSwitchFailed
        if (BuildConfig.DEBUG) connection.wifiSwitchTrace = { Log.d("NodalWifiSwitch", it) }
    }
    val required = resolver.resolve(Build.VERSION.SDK_INT).filter { it.permission.startsWith("android.permission.BLUETOOTH_") }
    val wifiRequired = resolver.wifiDirectRuntime(Build.VERSION.SDK_INT)
    val wifiState = wifi.state
    var wifiIssue by mutableStateOf<String?>(null)
        private set
    private val session = DiscoverySession(radio, scope, SystemClock::elapsedRealtime, tokens)
    val state = session.state
    var issue by mutableStateOf<DiscoveryIssue?>(null)
        private set
    private var watcher: AutoCloseable? = null
    private var wifiWatcher: AutoCloseable? = null

    private val policy = TransportPolicy()
    private val reconnect = TrustedReconnectSchedule(SystemClock::elapsedRealtime)
    private var automaticWork: Job? = null
    private var addingContact = false
    private var nextScan = 0L
    private var approvedAt = 0L
    private var foreground = false
    private var running = false
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val backgroundWindows = BackgroundDiscoverySchedule(SystemClock::elapsedRealtime) { Random.nextLong(0, 60_000) }
    private var pendingEndpoint: TransportEndpoint? = null
    private var wifiRecovery: UUID? = null
    private var wifiRecoveryUntil = 0L
    private var discoveryLease: Long? = null
    private var attachmentOwnedWifi = false
    private val attachmentWifi = AttachmentWifiLease(SystemClock::elapsedRealtime)
    private var attachmentWifiIdle: Job? = null

    private fun ownDiscoveryHint(): Long = discoveryLease ?: tokens.sessionStarted().also { discoveryLease = it }
    private var selection: Job? = null
    var automatic by mutableStateOf(true)
        private set
    var transportStatus by mutableStateOf<String?>(null)
        private set
    private val idlePhases = setOf(ConnectionPhase.DISCONNECTED, ConnectionPhase.REJECTED, ConnectionPhase.FAILED)
    var connectingContact by mutableStateOf<UUID?>(null)
        private set

    init {
        scope.launch {
            identityRepository.observe().collect {
                val previous = localIdentity
                val next = it.getOrNull()
                if (previous == null && next != null) {
                    try { messages.recoverInterruptedSends(next.deviceId.toString()) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { transportStatus = "Could not recover interrupted messages." }
                }
                localIdentity = next
                if (previous?.username != localIdentity?.username) connection.syncProfile()
            }
        }
        scope.launch { state.collect {
            if (!foreground) when (it.phase) {
                DiscoveryPhase.FAILED -> backgroundWindows.failed()
                DiscoveryPhase.EXPIRED -> backgroundWindows.healthy()
                else -> Unit
            }
            wake.trySend(Unit)
        } }
        scope.launch { contacts.collect { wake.trySend(Unit) } }
        scope.launch {
            wifiState.collect { if (!it.active) {
                releaseDiscoveryHint()
                attachmentOwnedWifi = false
                attachmentWifi.clear()
                attachmentWifiIdle?.cancel()
            } }
        }
        scope.launch {
            connection.state.collect { current ->
                wake.trySend(Unit)
                val peer = current.peer?.deviceId
                val kind = current.transport
                when {
                    current.messagingSession != null && peer != null && kind != null -> {
                        val observed = pendingEndpoint?.takeIf { it.kind == kind } ?: if (kind == TransportKind.WIFI_DIRECT) {
                            wifi.connectedDiscoveryId()?.let { TransportEndpoint(kind, it) }
                        } else null
                        val hint = if (kind == TransportKind.BLE) observed?.discoveryId else wifi.connectedDiscoveryHint()
                        observed?.let { policy.remember(it, peer, hint) }
                        if (pendingEndpoint != null || approvedAt == 0L) approvedAt = SystemClock.elapsedRealtime()
                        pendingEndpoint = null
                        connectingContact = null
                        connection.expectedIncomingPeer = null
                        if (wifiRecovery == peer) wifiRecovery = null
                        transportStatus = null
                    }
                    current.phase == ConnectionPhase.FAILED -> {
                        pendingEndpoint?.let(policy::forget)
                        pendingEndpoint = null
                        connectingContact = null
                        approvedAt = 0
                        transportStatus = current.error
                    }
                    current.phase == ConnectionPhase.REJECTED -> {
                        pendingEndpoint = null
                        connectingContact = null
                        approvedAt = 0
                        transportStatus = "The peer declined. Messages remain queued."
                    }
                    current.phase == ConnectionPhase.DISCONNECTING || current.phase == ConnectionPhase.DISCONNECTED -> {
                        approvedAt = 0
                        connectingContact = null
                        if (current.phase == ConnectionPhase.DISCONNECTED) pendingEndpoint = null
                    }
                }
            }
        }
    }

    fun toggleAutomatic() {
        automatic = !automatic
        wake.trySend(Unit)
        if (!automatic && !connection.switchingWifi) {
            relay.stop()
            cancelSelection()
        }
    }

    private fun candidates(): List<TransportCandidate> {
        val bleReady = state.value.active && radio.blockingIssue() == null
        val wifiReady = wifiState.value.active && !wifiState.value.connected && wifi.unavailable() == null
        return state.value.peers.map {
            TransportCandidate(TransportEndpoint(TransportKind.BLE, it.token), bleReady, recoveryHint = it.token)
        } + wifiState.value.peers.map {
            TransportCandidate(TransportEndpoint(TransportKind.WIFI_DIRECT, it.id), wifiReady, recoveryHint = it.recoveryHint)
        }
    }

    private fun relayAllowed() = foreground && automatic && !addingContact && issue == null &&
        !wifiState.value.active && !connection.switchingWifi && !attachments.busy &&
        selection?.isActive != true

    private fun rememberRelayHint(peer: UUID, hint: Long) {
        val now = SystemClock.elapsedRealtime()
        relayHints.entries.removeAll { now - it.value.second >= 60_000 }
        relayHints[peer] = hint to now
        if (relayHints.size > 64) relayHints.remove(relayHints.minBy { it.value.second }.key)
    }

    private fun relayEndpoint(peer: UUID): TransportEndpoint? {
        val now = SystemClock.elapsedRealtime()
        if (contacts.value[peer]?.revoked != false) return null
        val visible = state.value.peers.filter { now - it.lastSeen < 15_000 }
        val hint = relayHints[peer]?.takeIf { now - it.second < 60_000 }?.first
        if (hint != null && relayHints.count { it.value.first == hint && now - it.value.second < 60_000 } == 1) {
            visible.singleOrNull { it.token == hint }?.let { return TransportEndpoint(TransportKind.BLE, it.token) }
        }
        val tokens = visible.map { it.token }.toSet()
        return policy.choose(peer, candidates().filter { it.endpoint.kind == TransportKind.BLE && it.endpoint.discoveryId in tokens })
    }

    private suspend fun dialRelay(peer: UUID): ConnectionState? {
        if (!relayAllowed()) return null
        fun current() = connection.state.value.takeIf {
            it.messagingSession != null && !it.finishing && it.peer?.deviceId == peer &&
                it.transport == TransportKind.BLE && it.relaySupported
        }
        current()?.let { return it }
        if (relayEndpoint(peer) == null) return null
        connection.expectedIncomingPeer = peer
        if (connection.state.value.messagingSession != null) connection.disconnect()
        val idle = withTimeoutOrNull(7_000) { connection.state.first {
            current() != null || it.phase in idlePhases && !it.finishing
        } } ?: return null
        if (idle.messagingSession != null) return current()
        if (!relayAllowed()) return null
        val endpoint = relayEndpoint(peer) ?: return null
        begin(endpoint, peer, manual = false)
        try {
            return withTimeoutOrNull(15_000) {
                connection.state.first { current() != null || it.phase == ConnectionPhase.FAILED || it.phase == ConnectionPhase.REJECTED }
                current()
            }
        } finally {
            val state = connection.state.value
            if (state.messagingSession == null && connectingContact == peer && state.phase !in idlePhases && !state.finishing) {
                connection.cancel()
            }
        }
    }

    private suspend fun runAutomaticDiscovery() {
        val recovery = wifiRecovery?.takeIf { SystemClock.elapsedRealtime() < wifiRecoveryUntil }
        if ((foreground && !automatic) || (addingContact && recovery == null) || connection.switchingWifi ||
            selection?.isActive == true || issue != null || wifiState.value.active || localIdentity == null || attachments.busy) return
        val trusted = contacts.value.values.filterNot { it.revoked }
        val current = connection.state.value
        if (trusted.isEmpty() || current.finishing) return
        val activePeer = current.peer?.deviceId.takeIf { current.messagingSession != null }
        if (relay.busy) {
            val now = SystemClock.elapsedRealtime()
            if (relayAllowed() && state.value.canStart && now >= nextScan) {
                nextScan = now + 50_000
                session.start(rotateTokenAfterMs = 120_000)
            }
            return
        }
        if (activePeer != null && recovery == null) {
            try { relay.tick() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Relay key or storage setup failed. Keep servicing direct BLE. */ }
            if (relay.busy) return
        }
        if (activePeer != null && recovery != null) return
        if (activePeer != null && (!foreground || trusted.size < 2 || current.transport != TransportKind.BLE)) return
        if (activePeer == null && current.phase !in idlePhases) return
        val now = SystemClock.elapsedRealtime()
        if (state.value.canStart) {
            if (foreground && now >= nextScan) {
                nextScan = now + 50_000
                session.start(rotateTokenAfterMs = 120_000)
            } else if (!foreground && backgroundWindows.openWindow()) {
                session.start(rotateTokenAfterMs = 120_000, lowPower = true)
            }
        }
        val token = session.localToken ?: return
        val eligible = candidates().filter { candidate ->
            candidate.eligible && candidate.endpoint.kind == TransportKind.BLE && contacts.value.values.none { contact ->
                contact.revoked && policy.choose(contact.id, listOf(candidate)) != null
            }
        }
        if (activePeer != null) {
            // Yield an idle BLE link only after a full minute and with an observed alternative.
            val activeEndpoint = policy.choose(activePeer, eligible)
            val alternative = eligible.any { it.endpoint != activeEndpoint && reconnect.choose(token, listOf(it.endpoint.discoveryId)) != null }
            if (!alternative || now - approvedAt < 60_000) return
            val owner = localIdentity?.deviceId?.toString() ?: return
            val active = messages.summaries(owner).first().firstOrNull { it.conversation.peer == activePeer.toString() }
            if (active?.pending == false &&
                connection.state.value.messagingSession == current.messagingSession) connection.disconnect()
            return
        }
        val known = trusted.mapNotNull { contact -> policy.choose(contact.id, eligible)?.let { it to contact.id } }.toMap()
        val remote = reconnect.choose(token, eligible.map { it.endpoint.discoveryId }) ?: return
        val endpoint = TransportEndpoint(TransportKind.BLE, remote)
        reconnect.attempted(remote)
        begin(endpoint, recovery ?: known[endpoint], manual = false)
    }

    fun requestEndpoint(endpoint: TransportEndpoint) {
        if (!foreground || relay.busy || connection.state.value.finishing || connection.switchingWifi) return
        if (candidates().none { it.endpoint == endpoint && it.eligible }) {
            transportStatus = "Endpoint no longer available. Discover again."
            return
        }
        val snapshot = connection.state.value
        selection?.cancel()
        if (snapshot.messagingSession != null) {
            val peer = snapshot.peer?.deviceId ?: return
            if (snapshot.transport == endpoint.kind) return
            if (snapshot.transport == TransportKind.BLE && endpoint.kind == TransportKind.WIFI_DIRECT) {
                transportStatus = "Preparing Wi-Fi Direct with the current contact…"
                selection = scope.launch {
                    if (!connection.prepareWifiSwitch(peer)) return@launch
                    if (foreground) begin(endpoint, peer)
                }
                return
            }
            connection.expectedIncomingPeer = peer
            transportStatus = "Switching to ${endpoint.kind.label}…"
            connection.disconnect()
            selection = scope.launch {
                val released = withTimeoutOrNull(7_000) {
                    connection.state.first { it.phase in idlePhases && !it.finishing }
                }
                if (released != null && foreground) begin(endpoint, peer)
                else transportStatus = "Could not release the previous transport. Messages remain queued."
            }
        } else if (snapshot.phase in idlePhases) {
            val expected = if (endpoint.kind == TransportKind.BLE) cachedContactHint(endpoint.discoveryId, contacts.value.values)?.id else null
            begin(endpoint, expected)
        }
    }

    private fun begin(endpoint: TransportEndpoint, peer: UUID?, manual: Boolean = true) {
        if (candidates().none { it.endpoint == endpoint && it.eligible }) {
            transportStatus = "Endpoint expired. Discover again."
            if (endpoint.kind == TransportKind.WIFI_DIRECT) connection.cancelWifiSwitch("Wi-Fi Direct endpoint expired. Discover again.")
            return
        }
        pendingEndpoint = endpoint
        connectingContact = peer
        transportStatus = "Connecting over ${endpoint.kind.label} · Authenticating"
        when (endpoint.kind) {
            TransportKind.BLE -> connection.requestConnection(endpoint.discoveryId, peer, manual)
            TransportKind.WIFI_DIRECT -> connection.requestWifi(peer, manual) {
                if (!wifi.request(endpoint.discoveryId)) {
                    pendingEndpoint = null
                    transportStatus = "Wi-Fi Direct request unavailable. Discover again."
                    connection.cancelWifiSwitch("Wi-Fi Direct request unavailable. Discover again.")
                }
            }
        }
    }

    private fun wifiSwitchFailed(peer: UUID, reason: String) {
        if (!foreground) return
        wifiRecovery = peer
        wifiRecoveryUntil = SystemClock.elapsedRealtime() + 60_000
        nextScan = 0
        transportStatus = reason
        wifi.stop(reason)
    }

    fun removeContact(peer: UUID, complete: (Boolean) -> Unit) {
        cancelSelection()
        scope.launch {
            try { connection.revokeTrust(peer); complete(true) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { complete(false) }
        }
    }

    fun setAddingContact(value: Boolean) {
        addingContact = value
        if (value) {
            relay.stop()
            start()
        }
    }

    fun cancelSelection() {
        selection?.cancel()
        selection = null
        connection.expectedIncomingPeer = null
        transportStatus = null
    }

    fun setOwnership(ownership: CommunicationOwnership.Mode) {
        val visible = ownership == CommunicationOwnership.Mode.FOREGROUND
        val active = ownership != CommunicationOwnership.Mode.STOPPED
        if (visible == foreground && active == running) return
        val leavingUi = foreground && !visible
        foreground = visible
        running = active
        connection.allowNewContacts(visible)
        if (leavingUi) {
            relay.stop()
            cancelSelection()
            wifi.stop("Wi-Fi Direct ended when Nodal left the foreground")
            releaseDiscoveryHint()
            addingContact = false
            attachmentWifiIdle?.cancel()
            attachmentWifi.clear()
            attachmentOwnedWifi = false
            wifiRecovery = null
            session.stop()
            backgroundWindows.available()
            if (connection.state.value.transport != TransportKind.BLE) server.close()
        }
        if (!active) {
            stopRadios()
            return
        }
        connection.setForeground(true)
        try {
            if (watcher == null) watcher = radio.watchAvailability(::refresh)
            if (visible && wifiWatcher == null) wifiWatcher = wifi.watchAvailability(::refresh)
            if (!visible) {
                wifiWatcher?.close()
                wifiWatcher = null
            }
            refresh()
            if (automaticWork?.isActive != true) automaticWork = scope.launch {
                while (isActive) {
                    try {
                        if (!foreground) refreshBluetooth()
                        runAutomaticDiscovery()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        transportStatus = "Could not check queued conversations."
                    }
                    // In service mode state changes wake this loop. The timeout only checks
                    // permissions and deadlines while the process is running.
                    if (foreground) delay(2_000)
                    else withTimeoutOrNull(15_000) { wake.receive() }
                }
            }
        } catch (error: DiscoveryException) {
            issue = error.issue
        }
        wake.trySend(Unit)
    }

    fun refresh() {
        if (foreground) {
            wifiIssue = wifi.unavailable()
            wifi.refresh()
        }
        refreshBluetooth()
        wake.trySend(Unit)
    }

    private fun refreshBluetooth() {
        val previousIssue = issue
        issue = radio.blockingIssue()
        if (issue == null && previousIssue != null) {
            nextScan = 0
            backgroundWindows.available()
        }
        session.availabilityChanged(issue)
        if (addingContact && issue == null && state.value.phase == DiscoveryPhase.FAILED &&
            state.value.issue in setOf(DiscoveryIssue.BLUETOOTH_OFF, DiscoveryIssue.PERMISSION_REQUIRED)) startDiscovery()
        if (connection.state.value.transport == TransportKind.BLE) issue?.let { connection.unavailable("Bluetooth is unavailable") }
        if (issue != null && previousIssue == null) server.close()
        if (!foreground && !state.value.active && connection.state.value.phase in idlePhases &&
            !connection.state.value.finishing && server.isReady) server.close()
    }

    fun start() {
        if (watcher == null || wifiState.value.active) return
        refresh()
        startDiscovery()
    }

    private fun startDiscovery() {
        if (!foreground || wifiState.value.active) return
        session.start()
    }

    fun stop() = session.stop()

    fun startWifi() {
        if (!foreground) return
        refresh()
        if (connection.state.value.finishing ||
            connection.state.value.phase !in idlePhases && connection.state.value.transport != TransportKind.BLE) return
        wifi.start(scope, connection.wifiListener, ownDiscoveryHint())
    }

    private fun prepareAttachmentWifi(peer: UUID, id: UUID): Long? {
        val current = connection.state.value
        if (!foreground || current.transport != TransportKind.BLE || current.messagingSession == null ||
            current.peer?.deviceId != peer || wifi.unavailable() != null) return null
        val hint = ownDiscoveryHint()
        if (!wifiState.value.active) {
            wifi.start(scope, connection.wifiListener, hint)
        }
        attachmentOwnedWifi = true
        if (!wifiState.value.active) {
            attachmentOwnedWifi = false
            releaseDiscoveryHint()
            return null
        }
        useAttachmentWifi(peer, id)
        return hint
    }

    private suspend fun connectAttachmentWifi(peer: UUID, id: UUID, hint: Long): Boolean {
        if (prepareAttachmentWifi(peer, id) == null) return false
        var connected = false
        var failure = "Attachment Wi-Fi Direct setup ended"
        try {
            val endpoint = withTimeoutOrNull(24_000) {
                wifiState.map { state -> state.takeIf { it.active }?.peers?.singleOrNull { it.recoveryHint == hint } }.filterNotNull().first()
            } ?: run {
                failure = if (wifiState.value.active) "Wi-Fi Direct did not discover the accepting peer. Retry the attachment." else wifiState.value.status
                return false
            }
            if (!connection.prepareWifiSwitch(peer) || !foreground) return false
            begin(TransportEndpoint(TransportKind.WIFI_DIRECT, endpoint.id), peer)
            connected = withTimeoutOrNull(35_000) {
                connection.state.first { it.phase == ConnectionPhase.FAILED ||
                    (it.transport == TransportKind.WIFI_DIRECT && it.messagingSession != null && it.peer?.deviceId == peer) }
            }?.let { it.messagingSession != null && it.transport == TransportKind.WIFI_DIRECT } == true
            return connected
        } finally {
            if (!connected) {
                if (connection.switchingWifi) connection.cancelWifiSwitch(failure)
                finishAttachmentWifi(id)
                if (attachmentOwnedWifi && !attachmentWifi.active) wifi.stop(failure)
            }
        }
    }

    private fun useAttachmentWifi(peer: UUID, id: UUID) {
        if (connection.state.value.peer?.deviceId != peer) return
        attachmentWifiIdle?.cancel()
        attachmentWifi.use(id)
    }

    private fun finishAttachmentWifi(id: UUID) {
        if (!attachmentWifi.finish(id)) return
        attachmentWifiIdle?.cancel()
        attachmentWifiIdle = scope.launch {
            delay(AttachmentPolicy.WIFI_IDLE_MS)
            if (attachmentWifi.expired() && wifiState.value.active) wifi.stop("Wi-Fi Direct attachment session is idle")
        }
    }
    fun requestWifi(peer: Long) = requestEndpoint(TransportEndpoint(TransportKind.WIFI_DIRECT, peer))
    fun stopWifi() = wifi.stop()

    fun cachedContactHint(token: Long, contacts: Collection<com.nodal.app.domain.connection.PeerTrust>) = contacts.firstOrNull { contact ->
        !contact.revoked && policy.choose(contact.id, listOf(TransportCandidate(TransportEndpoint(TransportKind.BLE, token),
            eligible = true, recoveryHint = token))) != null
    }

    private fun stopRadios() {
        relay.stop()
        relayHints.clear()
        wifi.stop("Wi-Fi Direct ended when Nodal communication stopped")
        releaseDiscoveryHint()
        automaticWork?.cancel()
        automaticWork = null
        nextScan = 0
        wifiRecovery = null
        attachmentWifiIdle?.cancel()
        attachmentWifi.clear()
        attachmentOwnedWifi = false
        cancelSelection()
        session.stop()
        connection.setForeground(false)
        server.close()
        watcher?.close()
        watcher = null
        wifiWatcher?.close()
        wifiWatcher = null
    }

    private fun releaseDiscoveryHint() {
        if (discoveryLease != null) {
            discoveryLease = null
            tokens.sessionEnded()
        }
    }

    suspend fun stopForRestore() {
        setOwnership(CommunicationOwnership.Mode.STOPPED)
        attachments.stop()
        val job = checkNotNull(scope.coroutineContext[Job])
        job.cancelAndJoin()
    }
}
