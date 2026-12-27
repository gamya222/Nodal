package com.nodal.app.presentation.screens.discovery

import com.nodal.app.data.communication.CommunicationRuntime
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nodal.app.domain.discovery.AdvertisingStatus
import com.nodal.app.domain.discovery.DiscoveryIssue
import com.nodal.app.domain.discovery.DiscoveryPhase
import com.nodal.app.domain.discovery.ScanStatus
import com.nodal.app.domain.connection.ConnectionPhase
import com.nodal.app.domain.model.PermissionState
import com.nodal.app.domain.model.shortNodalId
import com.nodal.app.presentation.permissions.rememberRuntimePermissionRequester
import com.nodal.app.presentation.screens.connectivity.findActivity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.UUID
import com.nodal.app.domain.connection.TransportKind
import com.nodal.app.domain.connection.TransportEndpoint

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NearbyDevicesRoute(onBack: () -> Unit, openChat: (UUID) -> Unit, viewModel: CommunicationRuntime) {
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
