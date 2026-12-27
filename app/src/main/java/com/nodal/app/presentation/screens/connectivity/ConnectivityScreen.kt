package com.nodal.app.presentation.screens.connectivity

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.nodal.app.domain.model.PermissionState
import com.nodal.app.domain.model.WifiRadioState
import com.nodal.app.domain.repository.PermissionRequestHistoryRepository
import com.nodal.app.domain.usecase.ConnectivityPermissionResolver
import com.nodal.app.domain.usecase.PermissionStateClassifier
import com.nodal.app.presentation.connectivity.ConnectivityInspector
import com.nodal.app.presentation.connectivity.ObserveWifiState
import com.nodal.app.presentation.permissions.rememberRuntimePermissionRequester
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class ConnectivityPermissionItem(val permission: String, val state: PermissionState)
data class ConnectivityState(
    val loading: Boolean = true,
    val permissions: List<ConnectivityPermissionItem> = emptyList(),
    val historyError: Boolean = false,
)

internal fun requestablePermissions(items: List<ConnectivityPermissionItem>): List<String> {
    val pending = items.filter {
        it.state == PermissionState.NOT_YET_REQUESTED || it.state == PermissionState.DENIED_WITH_RATIONALE
    }.map { it.permission }.toMutableList()
    val fine = "android.permission.ACCESS_FINE_LOCATION"
    val coarse = "android.permission.ACCESS_COARSE_LOCATION"
    if (fine in pending && items.any { it.permission == coarse } && coarse !in pending) pending.add(coarse)
    return pending
}

@HiltViewModel
class ConnectivityViewModel @Inject constructor(
    private val inspector: ConnectivityInspector,
    private val resolver: ConnectivityPermissionResolver,
    private val classifier: PermissionStateClassifier,
    val history: PermissionRequestHistoryRepository,
) : ViewModel() {
    var capabilities by mutableStateOf(inspector.capabilities())
        private set
    val requiredPermissions = resolver.resolve(Build.VERSION.SDK_INT).map { it.permission }
    private val mutable = MutableStateFlow(ConnectivityState())
    val state = mutable.asStateFlow()
    private var grants: Map<String, Boolean> = emptyMap()
    private var rationales: Map<String, Boolean> = emptyMap()
    private var requested: Set<String>? = null

    init {
        viewModelScope.launch {
            history.observeRequestedPermissions().collect { result ->
                result.fold({ requested = it; update(false) }, { update(true) })
            }
        }
    }

    fun refresh(granted: Map<String, Boolean>, rationale: Map<String, Boolean>) {
        grants = granted
        rationales = rationale
        refreshCapabilities()
        if (requested != null) update(false)
    }

    var wifiNetworkConnected by mutableStateOf<Boolean?>(null)
        private set
    fun onWifiNetworkStateChanged(connected: Boolean?) { wifiNetworkConnected = connected }
    fun refreshCapabilities() { capabilities = inspector.capabilities() }

    fun onWifiStateChanged(state: WifiRadioState) {
        capabilities = capabilities.copy(wifiState = state, wifiEnabled = when (state) {
            WifiRadioState.ENABLED -> true
            WifiRadioState.DISABLED -> false
            else -> null
        })
    }

    private fun update(error: Boolean) {
        if (error) {
            mutable.value = ConnectivityState(loading = false, historyError = true)
            return
        }
        val items = resolver.resolve(Build.VERSION.SDK_INT).map { requirement ->
            ConnectivityPermissionItem(requirement.permission, classifier.classify(
                requirement.runtime, grants[requirement.permission] == true,
                requirement.permission in requested.orEmpty(), rationales[requirement.permission] == true,
            ))
        }
        mutable.value = ConnectivityState(false, items, false)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectivityRoute(
    onBack: () -> Unit,
    viewModel: ConnectivityViewModel = hiltViewModel(),
    onBackup: (() -> Unit)? = null,
    onBackground: (() -> Unit)? = null,
) {
    val capabilities = viewModel.capabilities
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var requestError by remember { mutableStateOf<String?>(null) }
    fun refresh() {
        val activity = context.findActivity()
        val permissions = viewModel.requiredPermissions
        viewModel.refresh(
            permissions.associateWith { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED },
            permissions.associateWith { activity?.shouldShowRequestPermissionRationale(it) == true },
        )
    }
    val currentRefresh by rememberUpdatedState(::refresh)
    val requester = rememberRuntimePermissionRequester(viewModel.history, scope) { result ->
        requestError = result.error?.message
        currentRefresh()
    }
    ObserveWifiState(viewModel::onWifiStateChanged, viewModel::refreshCapabilities, viewModel::onWifiNetworkStateChanged)
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) currentRefresh()
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    val pending = requestablePermissions(state.permissions)
    Scaffold(topBar = {
        TopAppBar(title = { Text("Connectivity") }, navigationIcon = {
            TextButton(onClick = onBack) { Text("Back") }
        })
    }) { padding ->
        Column(
            Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            onBackup?.let { TextButton(onClick = it) { Text("Backup & Restore") } }
            onBackground?.let { TextButton(onClick = it) { Text("Background Communication") } }
            Text("Permissions are needed for nearby communication. Your local profile and chats remain available without them.")
            Text("Bluetooth hardware: " + if (capabilities.bluetoothAvailable) "available" else "unavailable")
            Text("BLE: " + if (capabilities.bleSupported) "supported" else "unsupported")
            Text("BLE advertising hardware: " + when (capabilities.bleAdvertisingSupported) { true -> "supported"; false -> "unsupported"; null -> "unknown" })
            Text("BLE advertising runtime: " + when {
                capabilities.bluetoothEnabled == false -> "Bluetooth disabled"
                !capabilities.bleAdvertisingPermissionGranted -> "permission required"
                capabilities.bleAdvertisingAvailable == true -> "available"
                capabilities.bleAdvertisingAvailable == false -> "unavailable"
                else -> "unknown"
            })
            Text("Bluetooth: " + radioState(capabilities.bluetoothEnabled))
            Text("Wi-Fi hardware: " + if (capabilities.wifiAvailable) "available" else "unavailable")
            Text("Wi-Fi Direct: " + if (capabilities.wifiDirectSupported) "supported" else "unsupported")
            Text("Wi-Fi network: " + when (viewModel.wifiNetworkConnected) { true -> "connected"; false -> "disconnected"; null -> "unknown" })
            Text("Wi-Fi radio: " + when (capabilities.wifiState) {
                WifiRadioState.ENABLED -> "enabled"
                WifiRadioState.DISABLED -> "disabled"
                WifiRadioState.ENABLING -> "enabling"
                WifiRadioState.DISABLING -> "disabling"
                WifiRadioState.UNKNOWN -> "unknown"
            })
            if (state.loading) CircularProgressIndicator()
            if (state.historyError) Text("Permission history could not be loaded.", color = MaterialTheme.colorScheme.error)
            requestError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            state.permissions.forEach { Text(label(it.permission) + " — " + status(it.state)) }
            if (state.permissions.any { it.state == PermissionState.DENIED_WITHOUT_RATIONALE }) {
                Text("Review denied permissions in app settings.")
            }
            Button(onClick = { requester.request(pending) },
                enabled = !state.loading && !state.historyError && pending.isNotEmpty() && !requester.isRequesting) {
                Text("Request connectivity permissions")
            }
            Button(onClick = {
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.packageName)))
            }) { Text("Open app settings") }
        }
    }
}

internal fun Context.findActivity(): ComponentActivity? = when (this) {
    is ComponentActivity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
private fun label(value: String) = when (value.substringAfterLast('.')) {
    "BLUETOOTH_SCAN" -> "Bluetooth scanning"
    "BLUETOOTH_ADVERTISE" -> "Bluetooth advertising"
    "BLUETOOTH_CONNECT" -> "Bluetooth connections"
    "NEARBY_WIFI_DEVICES" -> "Nearby Wi-Fi devices"
    else -> "Location for Wi-Fi Direct"
}
private fun status(value: PermissionState) = when (value) {
    PermissionState.GRANTED -> "Granted"
    PermissionState.NOT_YET_REQUESTED -> "Not requested"
    PermissionState.DENIED_WITH_RATIONALE -> "Denied — you can request again"
    PermissionState.DENIED_WITHOUT_RATIONALE -> "Not granted"
    PermissionState.NOT_REQUIRED -> "Not required"
}
private fun radioState(value: Boolean?) = when (value) {
    true -> "enabled"
    false -> "disabled"
    null -> "unavailable"
}