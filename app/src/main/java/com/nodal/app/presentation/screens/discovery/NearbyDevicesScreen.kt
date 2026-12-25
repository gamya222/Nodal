package com.nodal.app.presentation.screens.discovery

import com.nodal.app.data.messaging.Messages
import com.nodal.app.data.messaging.Conversation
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import java.util.UUID
import com.nodal.app.domain.connection.TransportKind
import com.nodal.app.domain.connection.TransportEndpoint
import com.nodal.app.domain.connection.TransportCandidate
import com.nodal.app.domain.connection.TransportPolicy

@HiltViewModel
internal class NearbyDevicesViewModel @Inject constructor(
    val messages: Messages,
    private val radio: AndroidDiscoveryRadio,
    server: NodalGattControlServer,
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
    val connection = BleConnectionFacade(viewModelScope, server, client, SecureSessions(tlsIdentity::newContext, peerTrust)) { localIdentity }
    fun trustedContact(peer: UUID) = peerTrust.observe(peer)
    val delivery = DeliveryCoordinator(viewModelScope, messages, { localIdentity?.deviceId }, connection.state, connection::transmit,
        onWriteTimeout = connection::messageWriteTimedOut)
    init { connection.messagingReceiver(delivery::receive) }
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

    private companion object { const val BLE_RECOVERY_MS = 45_000L }
    private val policy = TransportPolicy()
    private var foreground = false
    private var pendingEndpoint: TransportEndpoint? = null
    private data class ApprovedLink(val peer: UUID, val kind: TransportKind, val requester: Boolean)
    private var lastApproved: ApprovedLink? = null
    private var discoveryLease: Long? = null

    private fun ownDiscoveryHint(): Long = discoveryLease ?: tokens.sessionStarted().also { discoveryLease = it }
    private val bleAvailable = MutableStateFlow(false)
    private var selection: Job? = null
    var automatic by mutableStateOf(true)
        private set
    var transportStatus by mutableStateOf<String?>(null)
        private set
    private val idlePhases = setOf(ConnectionPhase.DISCONNECTED, ConnectionPhase.REJECTED, ConnectionPhase.FAILED)
    private val recoveryPeer get() = connection.expectedIncomingPeer

    init {
        viewModelScope.launch { identityRepository.observe().collect { localIdentity = it.getOrNull() } }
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
                        if (BuildConfig.DEBUG) Log.d("NodalRecovery", "approved $kind; current recovery hint present=${hint != null}")
                        val wasRequester = pendingEndpoint?.kind == kind
                        pendingEndpoint = null
                        connection.expectedIncomingPeer = null
                        lastApproved = ApprovedLink(peer, kind, wasRequester)
                        transportStatus = null
                    }
                    current.phase == ConnectionPhase.FAILED -> {
                        pendingEndpoint?.let(policy::forget)
                        pendingEndpoint = null
                        val previous = lastApproved
                        lastApproved = null
                        if (foreground && automatic && previous != null && recoveryPeer == null && selection?.isActive != true) {
                            recover(previous.peer, previous.kind, initiate = previous.requester)
                        } else if (recoveryPeer != null && selection?.isActive != true) {
                            transportStatus = current.error ?: "Recovery failed. Choose a nearby endpoint to retry."
                        } else transportStatus = current.error
                    }
                    current.phase == ConnectionPhase.REJECTED -> {
                        pendingEndpoint = null
                        lastApproved = null
                        transportStatus = "The peer declined. Messages remain queued."
                    }
                    current.phase == ConnectionPhase.DISCONNECTING || current.phase == ConnectionPhase.DISCONNECTED -> {
                        lastApproved = null
                        if (current.phase == ConnectionPhase.DISCONNECTED) pendingEndpoint = null
                    }
                }
            }
        }
    }

    fun toggleAutomatic() {
        automatic = !automatic
        if (!automatic) cancelSelection()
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

    fun discoverAlternatives(excluding: TransportKind? = null, bleRecovery: Boolean = false) {
        if (!foreground) return
        refresh()
        if (excluding != TransportKind.BLE && radio.blockingIssue() == null) {
            if (bleRecovery && state.value.active) session.stop()
            if (state.value.canStart) {
                ownDiscoveryHint()
                if (bleRecovery) session.start(BLE_RECOVERY_MS) else session.start()
            }
        }
        if (excluding != TransportKind.WIFI_DIRECT && !connection.usingWifiDirect && wifi.unavailable() == null) {
            wifi.start(viewModelScope, connection.wifiListener, ownDiscoveryHint())
        }
    }

    fun autoConnect(peer: UUID) {
        if (!automatic || !foreground || connection.state.value.phase !in idlePhases) return
        recover(peer, null)
    }

    private fun recover(peer: UUID, previous: TransportKind?, initiate: Boolean = true) {
        selection?.cancel()
        connection.expectedIncomingPeer = peer
        transportStatus = if (previous == null) "Selecting a transport…" else "Recovering after ${previous.label} loss…"
        selection = viewModelScope.launch {
            refresh()
            if (BuildConfig.DEBUG) Log.d("NodalRecovery", "recovery discovery after $previous; requester=$initiate")
            val endpoint = withTimeoutOrNull(BLE_RECOVERY_MS) {
                if (!bleAvailable.value) {
                    transportStatus = "Bluetooth unavailable. Turn it on to retry. Messages remain queued."
                    bleAvailable.first { it }
                }
                discoverAlternatives(excluding = TransportKind.WIFI_DIRECT, bleRecovery = true)
                if (!initiate) {
                    transportStatus = "Waiting for the previous peer over Bluetooth."
                    return@withTimeoutOrNull null
                }
                state.first { policy.choose(peer, candidates()) != null }
                policy.choose(peer, candidates())
            }
            if (!initiate) return@launch
            if (endpoint != null && foreground && connection.state.value.phase in idlePhases) {
                if (BuildConfig.DEBUG) Log.d("NodalRecovery", "selected ${endpoint.kind}; authenticating peer")
                begin(endpoint, peer, manual = false)
            } else if (connection.state.value.phase in idlePhases && recoveryPeer == peer) {
                if (BuildConfig.DEBUG) Log.d("NodalRecovery", "no matching eligible alternate; queue retained")
                transportStatus = "No known Bluetooth endpoint. Discover again and request approval. Messages remain queued."
            }
        }
    }


    fun requestEndpoint(endpoint: TransportEndpoint) {
        if (!foreground || connection.state.value.finishing) return
        if (candidates().none { it.endpoint == endpoint && it.eligible }) {
            transportStatus = "Endpoint no longer available. Discover again."
            return
        }
        val snapshot = connection.state.value
        selection?.cancel()
        if (snapshot.messagingSession != null) {
            val peer = snapshot.peer?.deviceId ?: return
            if (snapshot.transport == endpoint.kind) return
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
        } else if (snapshot.phase in idlePhases) begin(endpoint, recoveryPeer)
    }

    private fun begin(endpoint: TransportEndpoint, peer: UUID?, manual: Boolean = true) {
        if (candidates().none { it.endpoint == endpoint && it.eligible }) {
            transportStatus = "Endpoint expired. Discover again."
            return
        }
        pendingEndpoint = endpoint
        transportStatus = "Connecting over ${endpoint.kind.label} · Authenticating"
        when (endpoint.kind) {
            TransportKind.BLE -> connection.requestConnection(endpoint.discoveryId, peer, manual)
            TransportKind.WIFI_DIRECT -> connection.requestWifi(peer, manual) {
                if (!wifi.request(endpoint.discoveryId)) {
                    pendingEndpoint = null
                    transportStatus = "Wi-Fi Direct request unavailable. Discover again."
                }
            }
        }
    }

    suspend fun revokeContact(peer: UUID) {
        if (lastApproved?.peer == peer) lastApproved = null
        if (recoveryPeer == peer) cancelSelection()
        connection.revokeTrust(peer)
    }

    fun cancelSelection() {
        selection?.cancel()
        selection = null
        connection.expectedIncomingPeer = null
        transportStatus = null
    }

    fun resume(refreshPermissions: () -> Unit) {
        foreground = true
        try {
            if (watcher == null) watcher = radio.watchAvailability {
                refresh()
                refreshPermissions()
            }
            if (wifiWatcher == null) wifiWatcher = wifi.watchAvailability(::refresh)
            refresh()
        } catch (error: DiscoveryException) {
            issue = error.issue
        }
    }

    fun refresh() {
        wifiIssue = wifi.unavailable()
        wifi.refresh()
        issue = radio.blockingIssue()
        bleAvailable.value = issue == null
        session.availabilityChanged(issue)
        if (connection.state.value.transport == TransportKind.BLE) issue?.let { connection.unavailable("Bluetooth is unavailable") }
    }

    fun start() {
        if (watcher == null || wifiState.value.active) return
        refresh()
        ownDiscoveryHint()
        session.start()
    }

    fun stop() = session.stop()

    fun startWifi() {
        refresh()
        if (connection.state.value.finishing ||
            connection.state.value.phase !in idlePhases && connection.state.value.transport != TransportKind.BLE) return
        wifi.start(viewModelScope, connection.wifiListener, ownDiscoveryHint())
    }
    fun requestWifi(peer: Long) = requestEndpoint(TransportEndpoint(TransportKind.WIFI_DIRECT, peer))
    fun stopWifi() = wifi.stop()

    fun pause() {
        foreground = false
        if (!connection.usingWifiDirect) lastApproved = null
        if (connection.state.value.phase in idlePhases) cancelSelection()
        session.stop()
        if (!connection.usingWifiDirect) connection.unavailable("Connection ended because the app left the foreground")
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
        if (discoveryLease != null) {
            discoveryLease = null
            tokens.sessionEnded()
        }
    }

    override fun onCleared() = leave()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NearbyDevicesRoute(onBack: () -> Unit, viewModel: NearbyDevicesViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val connection by viewModel.connection.state.collectAsStateWithLifecycle()
    val wifi by viewModel.wifiState.collectAsStateWithLifecycle()
    val owner = LocalLifecycleOwner.current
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
    DisposableEffect(owner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    refreshPermissions()
                    viewModel.resume { refreshPermissions() }
                }
                Lifecycle.Event.ON_PAUSE -> viewModel.pause()
                Lifecycle.Event.ON_STOP -> viewModel.leave()
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            viewModel.leave()
        }
    }
    val ownerId = viewModel.localIdentity?.deviceId?.toString().orEmpty()
    val conversations by remember(ownerId) { viewModel.messages.conversations(ownerId) }.collectAsStateWithLifecycle(emptyList())
    val collidingLabels = remember(conversations) {
        conversations.groupingBy { it.peer.shortNodalId() }.eachCount().filterValues { it > 1 }.keys
    }
    var selected by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    val chat = conversations.firstOrNull { it.peer == selected }
    if (chat != null) {
        ChatScreen(viewModel, chat) { selected = null }
        return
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
        TopAppBar(title = { Text("Nearby Devices") }, navigationIcon = {
            TextButton(onClick = { viewModel.leave(); onBack() }) { Text("Back") }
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
                    Row {
                        TextButton(onClick = viewModel::toggleAutomatic) { Text(if (viewModel.automatic) "Use manual mode" else "Use automatic mode") }
                        TextButton(onClick = {
                            viewModel.discoverAlternatives(excluding = TransportKind.WIFI_DIRECT)
                        }) { Text("Discover Bluetooth") }
                    }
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
            if (conversations.isNotEmpty()) item { Text("Conversations", style = MaterialTheme.typography.titleMedium) }
            items(conversations, key = { it.peer }) { conversation ->
                Row {
                    TextButton(onClick = { selected = conversation.peer }) {
                        val shortId = conversation.peer.shortNodalId()
                        val label = if (shortId in collidingLabels) conversation.peer else shortId
                        Text("${conversation.name} · $label")
                    }
                    if (viewModel.automatic && idle) TextButton(onClick = {
                        viewModel.autoConnect(UUID.fromString(conversation.peer))
                    }) { Text("Auto connect") }
                }
            }
            items(state.peers, key = { it.token }) { peer ->
                val label = remember(peer.token) { peer.token.toULong().toString(16).padStart(16, '0') }
                Column {
                    Text("Nodal peer $label", style = MaterialTheme.typography.titleSmall)
                    val signal = peer.rssi?.let { " · $it dBm" }.orEmpty()
                    Text("${peer.transport}$signal · Seen within 15 seconds")
                    Text("Temporary peer ID · Unverified")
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
