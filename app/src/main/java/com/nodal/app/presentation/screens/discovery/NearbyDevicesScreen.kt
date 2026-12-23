package com.nodal.app.presentation.screens.discovery

import com.nodal.app.data.messaging.Messages
import com.nodal.app.data.messaging.Conversation
import com.nodal.app.domain.messaging.DeliveryCoordinator
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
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
import com.nodal.app.domain.repository.PermissionRequestHistoryRepository
import com.nodal.app.domain.repository.DeviceIdentityRepository
import com.nodal.app.domain.usecase.ConnectivityPermissionResolver
import com.nodal.app.domain.usecase.PermissionStateClassifier
import com.nodal.app.presentation.permissions.rememberRuntimePermissionRequester
import com.nodal.app.presentation.screens.connectivity.findActivity
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect

@HiltViewModel
internal class NearbyDevicesViewModel @Inject constructor(
    val messages: Messages,
    private val radio: AndroidDiscoveryRadio,
    server: NodalGattControlServer,
    client: AndroidGattControlClient,
    private val wifi: WifiDirectRadio,
    identityRepository: DeviceIdentityRepository,
    tokens: DiscoveryTokenProvider,
    resolver: ConnectivityPermissionResolver,
    val classifier: PermissionStateClassifier,
    val history: PermissionRequestHistoryRepository,
) : ViewModel() {
    var localIdentity by mutableStateOf<DeviceIdentity?>(null)
        private set
    val connection = BleConnectionFacade(viewModelScope, server, client) { localIdentity }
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

    init { viewModelScope.launch { identityRepository.observe().collect { localIdentity = it.getOrNull() } } }

    fun resume(refreshPermissions: () -> Unit) {
        try {
            if (watcher == null) watcher = radio.watchAvailability {
                refresh()
                refreshPermissions()
            }
            refresh()
        } catch (error: DiscoveryException) {
            issue = error.issue
        }
    }

    fun refresh() {
        wifiIssue = wifi.unavailable()
        wifi.refresh()
        issue = radio.blockingIssue()
        session.availabilityChanged(issue)
        if (!connection.usingWifiDirect) issue?.let { connection.unavailable("Bluetooth is unavailable") }
    }

    fun start() {
        if (watcher == null || wifiState.value.active) return
        refresh()
        session.start()
    }

    fun stop() = session.stop()

    fun startWifi() {
        if (connection.state.value.finishing ||
            connection.state.value.phase !in setOf(ConnectionPhase.DISCONNECTED, ConnectionPhase.REJECTED, ConnectionPhase.FAILED)) return
        session.stop()
        wifi.start(viewModelScope, connection.wifiListener)
    }
    fun requestWifi(peer: Long) = wifi.request(peer)
    fun stopWifi() = wifi.stop()

    fun pause() {
        session.stop()
        if (!connection.usingWifiDirect) connection.unavailable("Connection ended because the app left the foreground")
        watcher?.close()
        watcher = null
    }

    fun leave() {
        wifi.stop("Wi-Fi Direct ended when Nodal left the foreground")
        pause()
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
                    Text(issue?.description() ?: "Bluetooth available")
                    Text(when (state.phase) {
                        DiscoveryPhase.IDLE -> "Discovery is idle"
                        DiscoveryPhase.STARTING -> "Starting discovery"
                        DiscoveryPhase.DISCOVERING -> "Discovery in progress"
                        DiscoveryPhase.STOPPED -> "Discovery stopped"
                        DiscoveryPhase.EXPIRED -> "Discovery session ended after 30 seconds"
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
                            if (wifi.active) TextButton(onClick = viewModel.connection::cancel) { Text("Cancel connection") }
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
                        Button(onClick = viewModel::startWifi, enabled = idle && viewModel.wifiIssue == null) {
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
                    Button(onClick = { viewModel.requestWifi(peer.id) }, enabled = idle) { Text("Request Wi-Fi Direct connection") }
                }
            }
            if (connection.phase == ConnectionPhase.APPROVED && connection.messagingSession == null) item {
                Text("This peer needs a messaging-compatible Nodal version.")
            }
            if (conversations.isNotEmpty()) item { Text("Conversations", style = MaterialTheme.typography.titleMedium) }
            items(conversations, key = { it.peer }) { conversation ->
                TextButton(onClick = { selected = conversation.peer }) { Text("Chat with " + conversation.name) }
            }
            items(state.peers, key = { it.token }) { peer ->
                val label = remember(peer.token) { peer.token.toULong().toString(16).padStart(16, '0') }
                Column {
                    Text("Nodal peer $label", style = MaterialTheme.typography.titleSmall)
                    val signal = peer.rssi?.let { " · $it dBm" }.orEmpty()
                    Text("${peer.transport}$signal · Seen within 15 seconds")
                    Text("Temporary peer ID · Unverified")
                    if (!connection.finishing && connection.phase in setOf(ConnectionPhase.DISCONNECTED, ConnectionPhase.REJECTED, ConnectionPhase.FAILED)) {
                        Button(onClick = { viewModel.connection.requestConnection(peer.token) }) { Text("Request connection") }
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
