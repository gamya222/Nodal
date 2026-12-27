package com.nodal.app.presentation.screens.discovery

import com.nodal.app.data.messaging.Messages
import com.nodal.app.data.messaging.AttachmentFiles
import com.nodal.app.domain.messaging.AttachmentTransfers
import com.nodal.app.domain.messaging.AttachmentPolicy
import com.nodal.app.domain.messaging.AttachmentWifiLease
import com.nodal.app.domain.messaging.DeliveryCoordinator
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.nodal.app.BuildConfig
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.nodal.app.data.discovery.AndroidDiscoveryRadio
import com.nodal.app.data.connection.AndroidGattControlClient
import com.nodal.app.data.connection.BleConnectionFacade
import com.nodal.app.data.connection.DeviceTlsIdentity
import com.nodal.app.data.connection.SecureSessions
import com.nodal.app.data.local.DataStorePeerTrust
import com.nodal.app.data.connection.NodalGattControlServer
import com.nodal.app.data.connection.WifiDirectRadio
import com.nodal.app.domain.discovery.AdvertisingStatus
import com.nodal.app.domain.discovery.DiscoveryException
import com.nodal.app.domain.discovery.DiscoveryIssue
import com.nodal.app.domain.discovery.DiscoveryPhase
import com.nodal.app.domain.discovery.DiscoverySession
import com.nodal.app.domain.discovery.DiscoveryTokenProvider
import com.nodal.app.domain.discovery.ScanStatus
import com.nodal.app.domain.connection.ConnectionPhase
import com.nodal.app.domain.model.PermissionState
import com.nodal.app.domain.model.DeviceIdentity
import com.nodal.app.domain.model.shortNodalId
import com.nodal.app.domain.repository.PermissionRequestHistoryRepository
import com.nodal.app.domain.repository.DeviceIdentityRepository
import com.nodal.app.domain.usecase.ConnectivityPermissionResolver
import com.nodal.app.domain.usecase.PermissionStateClassifier
import com.nodal.app.presentation.permissions.rememberRuntimePermissionRequester
import com.nodal.app.presentation.screens.connectivity.findActivity
import dagger.hilt.android.lifecycle.HiltViewModel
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

@HiltViewModel
internal class NearbyDevicesViewModel @Inject constructor(
    val messages: Messages,
    val attachmentFiles: AttachmentFiles,
    private val radio: AndroidDiscoveryRadio,
    private val server: NodalGattControlServer,
    client: AndroidGattControlClient,
    private val wifi: WifiDirectRadio,
    tlsIdentity: DeviceTlsIdentity,
    private val peerTrust: DataStorePeerTrust,
    identityRepository: DeviceIdentityRepository,
    private val tokens: DiscoveryTokenProvider,
    resolver: ConnectivityPermissionResolver,
    val classifier: PermissionStateClassifier,
    val history: PermissionRequestHistoryRepository,
) : ViewModel() {
    var localIdentity by mutableStateOf<DeviceIdentity?>(null)
        private set
    val connection = BleConnectionFacade(viewModelScope, server, client, SecureSessions({ id ->
        tlsIdentity.newContext(id, localIdentity?.takeIf { it.deviceId == id }?.keyGeneration)
    }, peerTrust)) { localIdentity }
    private val mutableContactError = MutableStateFlow<String?>(null)
    val contactError = mutableContactError
    val contacts = peerTrust.observeContacts().catch {
        mutableContactError.value = "Could not load contact trust. Automatic reconnection is paused."
        emit(emptyMap())
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())
    val delivery = DeliveryCoordinator(viewModelScope, messages, { localIdentity?.deviceId }, connection.state, connection::transmit,
        onWriteTimeout = connection::messageWriteTimedOut,
        trustedPin = { id -> peerTrust.read(id)?.takeUnless { it.revoked }?.fingerprint },
        textAllowed = { it.transport != TransportKind.WIFI_DIRECT || !attachmentOwnedWifi })
    val attachments = AttachmentTransfers(viewModelScope, messages, attachmentFiles.disk, { localIdentity?.deviceId }, connection.state,
        { id -> peerTrust.read(id)?.takeUnless { it.revoked }?.fingerprint }, connection::transmitAttachment,
        ::prepareAttachmentWifi, ::connectAttachmentWifi, ::useAttachmentWifi, ::finishAttachmentWifi)
    init {
        connection.setForeground(false)
        connection.messagingReceiver(delivery::receive)
        connection.attachmentReceiver(attachments::receive)
        connection.prepareIncomingWifiSwitch = wifi::prepareIncomingHandoff
        connection.enableIncomingWifiSwitch = wifi::enableIncomingHandoff
        connection.wifiSwitchFailed = ::wifiSwitchFailed
        if (BuildConfig.DEBUG) connection.wifiSwitchTrace = { Log.d("NodalWifiSwitch", it) }
    }
    val required = resolver.resolve(Build.VERSION.SDK_INT).filter { it.permission.startsWith("android.permission.BLUETOOTH_") }
    val wifiRequired = resolver.wifiDirectRuntime(Build.VERSION.SDK_INT)
    val wifiState = wifi.state
    var wifiIssue by mutableStateOf<String?>(null)
        private set
    private val session = DiscoverySession(radio, viewModelScope, SystemClock::elapsedRealtime, tokens)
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
        viewModelScope.launch {
            identityRepository.observe().collect {
                val previous = localIdentity
                localIdentity = it.getOrNull()
                if (previous?.username != localIdentity?.username) connection.syncProfile()
            }
        }
        viewModelScope.launch {
            wifiState.collect { if (!it.active) {
                releaseDiscoveryHint()
                attachmentOwnedWifi = false
                attachmentWifi.clear()
                attachmentWifiIdle?.cancel()
            } }
        }
        viewModelScope.launch {
            connection.state.collect { current ->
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
        if (!automatic && !connection.switchingWifi) cancelSelection()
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

    private suspend fun runAutomaticDiscovery() {
        val recovery = wifiRecovery?.takeIf { SystemClock.elapsedRealtime() < wifiRecoveryUntil }
        if (!automatic || (addingContact && recovery == null) || connection.switchingWifi ||
            selection?.isActive == true || issue != null || wifiState.value.active || localIdentity == null || attachments.busy) return
        val trusted = contacts.value.values.filterNot { it.revoked }
        val current = connection.state.value
        if (trusted.isEmpty() || current.finishing) return
        val activePeer = current.peer?.deviceId.takeIf { current.messagingSession != null }
        if (activePeer != null && recovery != null) return
        if (activePeer != null && (trusted.size < 2 || current.transport != TransportKind.BLE)) return
        if (activePeer == null && current.phase !in idlePhases) return
        val now = SystemClock.elapsedRealtime()
        if (state.value.canStart && now >= nextScan) {
            nextScan = now + 50_000
            session.start(rotateTokenAfterMs = 120_000)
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
        if (!foreground || connection.state.value.finishing || connection.switchingWifi) return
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
                selection = viewModelScope.launch {
                    if (!connection.prepareWifiSwitch(peer)) return@launch
                    if (foreground) begin(endpoint, peer)
                }
                return
            }
            connection.expectedIncomingPeer = peer
            transportStatus = "Switching to ${endpoint.kind.label}…"
            connection.disconnect()
            selection = viewModelScope.launch {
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
        viewModelScope.launch {
            try { connection.revokeTrust(peer); complete(true) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { complete(false) }
        }
    }

    fun setAddingContact(value: Boolean) {
        addingContact = value
        if (value) start()
    }

    fun cancelSelection() {
        selection?.cancel()
        selection = null
        connection.expectedIncomingPeer = null
        transportStatus = null
    }

    fun resume(refreshPermissions: () -> Unit) {
        foreground = true
        connection.setForeground(true)
        try {
            if (watcher == null) watcher = radio.watchAvailability {
                refresh()
                refreshPermissions()
            }
            if (wifiWatcher == null) wifiWatcher = wifi.watchAvailability(::refresh)
            refresh()
            if (automaticWork?.isActive != true) automaticWork = viewModelScope.launch {
                while (isActive) {
                    try { runAutomaticDiscovery() }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { transportStatus = "Could not check queued conversations." }
                    delay(2_000)
                }
            }
        } catch (error: DiscoveryException) {
            issue = error.issue
        }
    }

    fun refresh() {
        wifiIssue = wifi.unavailable()
        wifi.refresh()
        val previousIssue = issue
        issue = radio.blockingIssue()
        if (issue == null && previousIssue != null) nextScan = 0
        session.availabilityChanged(issue)
        if (addingContact && issue == null && state.value.phase == DiscoveryPhase.FAILED &&
            state.value.issue in setOf(DiscoveryIssue.BLUETOOTH_OFF, DiscoveryIssue.PERMISSION_REQUIRED)) startDiscovery()
        if (connection.state.value.transport == TransportKind.BLE) issue?.let { connection.unavailable("Bluetooth is unavailable") }
        if (issue != null && previousIssue == null) server.close()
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
        refresh()
        if (connection.state.value.finishing ||
            connection.state.value.phase !in idlePhases && connection.state.value.transport != TransportKind.BLE) return
        wifi.start(viewModelScope, connection.wifiListener, ownDiscoveryHint())
    }

    private fun prepareAttachmentWifi(peer: UUID, id: UUID): Long? {
        val current = connection.state.value
        if (!foreground || current.transport != TransportKind.BLE || current.messagingSession == null ||
            current.peer?.deviceId != peer || wifi.unavailable() != null) return null
        val hint = ownDiscoveryHint()
        if (!wifiState.value.active) {
            wifi.start(viewModelScope, connection.wifiListener, hint)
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
        try {
            val endpoint = withTimeoutOrNull(24_000) {
                wifiState.map { state -> state.peers.singleOrNull { it.recoveryHint == hint } }.filterNotNull().first()
            } ?: return false
            if (!connection.prepareWifiSwitch(peer) || !foreground) return false
            begin(TransportEndpoint(TransportKind.WIFI_DIRECT, endpoint.id), peer)
            connected = withTimeoutOrNull(35_000) {
                connection.state.first { it.phase == ConnectionPhase.FAILED ||
                    (it.transport == TransportKind.WIFI_DIRECT && it.messagingSession != null && it.peer?.deviceId == peer) }
            }?.let { it.messagingSession != null && it.transport == TransportKind.WIFI_DIRECT } == true
            return connected
        } finally {
            if (!connected) {
                if (connection.switchingWifi) connection.cancelWifiSwitch("Attachment Wi-Fi Direct setup ended")
                finishAttachmentWifi(id)
                if (attachmentOwnedWifi && !attachmentWifi.active) wifi.stop("Attachment Wi-Fi Direct setup ended")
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
        attachmentWifiIdle = viewModelScope.launch {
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

    fun pause() {
        foreground = false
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

    fun leave() {
        foreground = false
        cancelSelection()
        wifi.stop("Wi-Fi Direct ended when Nodal left the foreground")
        pause()
        releaseDiscoveryHint()
    }

    private fun releaseDiscoveryHint() {
        if (discoveryLease != null) {
            discoveryLease = null
            tokens.sessionEnded()
        }
    }

    suspend fun stopForRestore() {
        leave()
        attachments.stop()
        val jobs = viewModelScope.coroutineContext[kotlinx.coroutines.Job]?.children?.toList().orEmpty()
        jobs.forEach { it.cancel() }
        jobs.forEach { it.join() }
    }

    override fun onCleared() = leave()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NearbyDevicesRoute(onBack: () -> Unit, openChat: (UUID) -> Unit, viewModel: NearbyDevicesViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val connection by viewModel.connection.state.collectAsStateWithLifecycle()
    val wifi by viewModel.wifiState.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = context.findActivity()
    val scope = rememberCoroutineScope()
    val history = remember(viewModel) { viewModel.history.observeRequestedPermissions() }
        .collectAsStateWithLifecycle(initialValue = null).value
    var statuses by remember { mutableStateOf<Map<String, Pair<Boolean, Boolean>>>(emptyMap()) }
    var requestFailed by remember { mutableStateOf(false) }
    val refreshPermissions by rememberUpdatedState {
        statuses = viewModel.required.associate { requirement ->
            val permission = requirement.permission
            permission to (
                (context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) to
                    (activity?.shouldShowRequestPermissionRationale(permission) == true)
                )
        }
    }
    val requester = rememberRuntimePermissionRequester(viewModel.history, scope) {
        requestFailed = it.error != null
        refreshPermissions()
        viewModel.refresh()
    }
    DisposableEffect(viewModel) {
        refreshPermissions()
        viewModel.setAddingContact(true)
        onDispose { viewModel.setAddingContact(false) }
    }
    LaunchedEffect(viewModel.issue) { refreshPermissions() }
    val previousSession = remember { connection.messagingSession }
    LaunchedEffect(connection.messagingSession) {
        if (connection.messagingSession != null && connection.messagingSession != previousSession) {
            connection.peer?.deviceId?.let(openChat)
        }
    }
    val requested = history?.getOrNull()
    val permissionStates = viewModel.required.map { requirement ->
        val permission = requirement.permission
        permission to viewModel.classifier.classify(
            requirement.runtime,
            statuses[permission]?.first == true,
            permission in requested.orEmpty(),
            statuses[permission]?.second == true,
        )
    }
    val pending = permissionStates.filter {
        it.second == PermissionState.NOT_YET_REQUESTED || it.second == PermissionState.DENIED_WITH_RATIONALE
    }.map { it.first }
    val issue = viewModel.issue
    val idle = !connection.finishing && connection.phase in
        setOf(ConnectionPhase.DISCONNECTED, ConnectionPhase.REJECTED, ConnectionPhase.FAILED)
    val missingWifi = viewModel.wifiRequired.any {
        context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
    }
    Scaffold(topBar = {
        TopAppBar(title = { Text("Add Contact") }, navigationIcon = {
            TextButton(onClick = onBack) { Text("Back") }
        })
    }) { insets ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(insets),
            contentPadding = PaddingValues(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (viewModel.automatic) "Transport mode: Automatic" else "Transport mode: Manual")
                    viewModel.transportStatus?.let { Text(it) }
                    TextButton(onClick = viewModel::toggleAutomatic) { Text(if (viewModel.automatic) "Use manual mode" else "Use automatic mode") }
                    if (idle && viewModel.transportStatus != null) TextButton(onClick = viewModel::cancelSelection) { Text("Clear transport selection") }
                    Text(issue?.description() ?: "Bluetooth available")
                    Text(when (state.phase) {
                        DiscoveryPhase.IDLE -> "Discovery is idle"
                        DiscoveryPhase.STARTING -> "Starting discovery"
                        DiscoveryPhase.DISCOVERING -> "Discovery in progress"
                        DiscoveryPhase.STOPPED -> "Discovery stopped"
                        DiscoveryPhase.EXPIRED -> "Discovery session ended"
                        DiscoveryPhase.FAILED -> state.issue?.takeIf { it != issue }?.description()
                            ?: "Discovery could not continue"
                    })
                    state.platformCode?.let { Text("Bluetooth error code $it") }
                    if (state.cleanupFailed) Text("Bluetooth cleanup could not be confirmed. Leave this screen before retrying.")
                    if (state.active) {
                        Text(when (state.scan) {
                            ScanStatus.OFF -> "Scan off"
                            ScanStatus.REQUESTED -> "Scan requested. Waiting for Nodal advertisements."
                            ScanStatus.RECEIVING -> "Scan received Nodal advertisements."
                        })
                        Text(when (state.advertising) {
                            AdvertisingStatus.OFF -> "Advertising off"
                            AdvertisingStatus.STARTING -> "Advertising starting"
                            AdvertisingStatus.ACTIVE -> "Advertising active"
                        })
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (state.active) {
                            Button(onClick = viewModel::stop) { Text("Stop Discovery") }
                        } else {
                            Button(onClick = viewModel::start, enabled = state.canStart && issue == null && !wifi.active) {
                                Text("Start Discovery")
                            }
                        }
                    }
                    if (issue == DiscoveryIssue.PERMISSION_REQUIRED) {
                        if (requestFailed || history?.isFailure == true) Text("Permission request history is unavailable.")
                        if (permissionStates.any { it.second == PermissionState.DENIED_WITH_RATIONALE }) {
                            Text("Bluetooth permissions let Nodal advertise and find nearby devices.")
                        }
                        if (requested != null && pending.isNotEmpty()) {
                            Button(onClick = { requester.request(pending) }, enabled = !requester.isRequesting) {
                                Text("Request Bluetooth permissions")
                            }
                        }
                        if (permissionStates.any { it.second == PermissionState.DENIED_WITHOUT_RATIONALE } ||
                            history?.isFailure == true) {
                            TextButton(onClick = {
                                context.startActivity(Intent(
                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.fromParts("package", context.packageName, null),
                                ))
                            }) { Text("Open app settings") }
                        }
                    }
                    Text("Nearby devices: ${state.peers.size}", style = MaterialTheme.typography.titleMedium)
                    if (state.peers.isEmpty()) Text("No nearby Nodal devices found.")
                    when (connection.phase) {
                        ConnectionPhase.CONNECTING -> {
                            Text("Connecting to nearby device…")
                            TextButton(onClick = viewModel.connection::cancel) { Text("Cancel connection") }
                        }
                        ConnectionPhase.PREPARING -> Text("Preparing control channel…")
                        ConnectionPhase.OUTGOING_PENDING -> { Text("Connection request pending"); Button(onClick = viewModel.connection::cancel) { Text("Cancel request") } }
                        ConnectionPhase.INCOMING_PENDING -> {
                            Text("Incoming connection request from ${connection.requesterName ?: "nearby device"}")
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Button(onClick = viewModel.connection::accept) { Text("Accept") }; TextButton(onClick = viewModel.connection::reject) { Text("Reject") } }
                        }
                        ConnectionPhase.EXCHANGING_IDENTITY -> Text("Exchanging approved identity…")
                        ConnectionPhase.CANCELLING -> Text("Cancelling connection request…")
                        ConnectionPhase.DISCONNECTING -> Text("Disconnecting…")
                        ConnectionPhase.APPROVED -> {
                            val transport = if (wifi.connected) "Wi-Fi Direct" else "Bluetooth LE"
                            Text("Connected with ${connection.peer?.username ?: "nearby peer"} over $transport")
                            connection.peer?.deviceId?.let { Text("Nodal ID: ${it.toString().shortNodalId()}") }
                            Button(onClick = viewModel.connection::disconnect) { Text("Disconnect") }
                        }
                        ConnectionPhase.REJECTED -> Text("Connection request was rejected.")
                        ConnectionPhase.FAILED -> Text(connection.error ?: "Connection failed. Try again.")
                        else -> Unit
                    }
                }
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Wi-Fi Direct", style = MaterialTheme.typography.titleMedium)
                    Text(viewModel.wifiIssue ?: wifi.status)
                    if (missingWifi) {
                        Button(onClick = { requester.request(viewModel.wifiRequired) }, enabled = !requester.isRequesting) {
                            Text("Allow Wi-Fi Direct permissions")
                        }
                        TextButton(onClick = {
                            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null)))
                        }) { Text("Open app settings") }
                    } else if (!wifi.active) {
                        Button(onClick = viewModel::startWifi, enabled = (idle || connection.messagingSession != null && connection.transport == TransportKind.BLE) && viewModel.wifiIssue == null) {
                            Text("Discover over Wi-Fi Direct")
                        }
                    } else if (idle) {
                        TextButton(onClick = viewModel::stopWifi) { Text("Stop Wi-Fi Direct discovery") }
                    }
                }
            }
            items(wifi.peers, key = { "wifi-${it.id}" }) { peer ->
                Column {
                    Text(peer.label)
                    val switching = connection.messagingSession != null && connection.transport != TransportKind.WIFI_DIRECT
                    Button(onClick = { viewModel.requestWifi(peer.id) }, enabled = idle || switching) {
                        Text(if (switching) "Switch to this Wi-Fi Direct endpoint" else "Request Wi-Fi Direct connection")
                    }
                }
            }
            if (connection.phase == ConnectionPhase.APPROVED && connection.messagingSession == null) item {
                Text("This peer needs a messaging-compatible Nodal version.")
            }
            items(state.peers, key = { it.token }) { peer ->
                val label = remember(peer.token) { peer.token.toULong().toString(16).padStart(16, '0') }
                val hint = viewModel.cachedContactHint(peer.token, contacts.values)
                Column {
                    Text(hint?.name ?: "Nodal peer $label", style = MaterialTheme.typography.titleSmall)
                    val signal = peer.rssi?.let { " · $it dBm" }.orEmpty()
                    Text("${peer.transport}$signal · Seen within 15 seconds")
                    Text(if (hint == null) "Temporary peer ID · Unverified" else "Saved contact hint · ${hint.id.toString().shortNodalId()} · Verify on connection")
                    val switching = connection.messagingSession != null && connection.transport != TransportKind.BLE
                    if (idle || switching) {
                        Button(onClick = { viewModel.requestEndpoint(TransportEndpoint(TransportKind.BLE, peer.token)) }) {
                            Text(if (switching) "Switch to this Bluetooth endpoint" else "Request connection")
                        }
                    }
                }
            }
        }
    }
}

private fun DiscoveryIssue.description(): String = when (this) {
    DiscoveryIssue.HARDWARE_UNSUPPORTED -> "This device does not support Bluetooth LE."
    DiscoveryIssue.PERMISSION_REQUIRED -> "Allow Bluetooth permissions to discover nearby devices."
    DiscoveryIssue.BLUETOOTH_OFF -> "Turn on Bluetooth to check availability and start discovery."
    DiscoveryIssue.CAPABILITY_UNKNOWN -> "Bluetooth advertising capability is unknown."
    DiscoveryIssue.ADVERTISING_UNSUPPORTED -> "This device does not support BLE advertising."
    DiscoveryIssue.SCANNER_UNAVAILABLE -> "The Bluetooth scanner is unavailable."
    DiscoveryIssue.ADVERTISER_UNAVAILABLE -> "The Bluetooth advertiser is unavailable."
    DiscoveryIssue.SCAN_FAILED -> "Scanning failed. Try starting discovery again."
    DiscoveryIssue.ADVERTISE_FAILED -> "Advertising failed. Try starting discovery again."
    DiscoveryIssue.DATA_TOO_LARGE -> "Bluetooth rejected the discovery advertisement size."
    DiscoveryIssue.ADVERTISING_BUSY -> "Bluetooth advertising resources are busy. Try again."
    DiscoveryIssue.STARTUP_TIMEOUT -> "Bluetooth advertising did not start in time."
    DiscoveryIssue.PLATFORM_ERROR -> "Bluetooth returned an unexpected error. Try again."
    DiscoveryIssue.CLEANUP_FAILED -> "Bluetooth could not confirm that discovery stopped."
}
