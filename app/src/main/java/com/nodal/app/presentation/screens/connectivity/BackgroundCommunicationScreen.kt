package com.nodal.app.presentation.screens.connectivity

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nodal.app.data.communication.CommunicationOwner
import com.nodal.app.data.communication.CommunicationRuntime
import com.nodal.app.data.communication.ServiceStatus
import com.nodal.app.domain.discovery.DiscoveryIssue

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BackgroundCommunicationScreen(owner: CommunicationOwner, runtime: CommunicationRuntime, back: () -> Unit) {
    val preferences by owner.settings.preferences.collectAsStateWithLifecycle()
    val status by owner.status.collectAsStateWithLifecycle()
    val error by owner.error.collectAsStateWithLifecycle()
    val discovery by runtime.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var notificationAllowed by remember { mutableStateOf(runtime.notifications.permitted()) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notificationAllowed = runtime.notifications.permitted()
    }
    DisposableEffect(lifecycle, runtime) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) notificationAllowed = runtime.notifications.permitted()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    val bluetooth = runtime.issue
    val options = preferences?.getOrNull()
    Scaffold(topBar = {
        TopAppBar(title = { Text("Background Communication") }, navigationIcon = { TextButton(onClick = back) { Text("Back") } })
    }) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Let Nodal use Bluetooth to reconnect with trusted contacts and exchange queued messages while minimized or the screen is off. Android or device battery restrictions can interrupt this.")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Enable background communication", Modifier.weight(1f))
                Switch(checked = options?.enabled == true, onCheckedChange = owner::enable, enabled = options != null)
            }
            Text(when {
                preferences == null -> "Loading communication settings…"
                options == null -> "Communication settings are unavailable. Background communication is paused."
                status == ServiceStatus.STARTING -> "Starting background communication…"
                status == ServiceStatus.START_REJECTED -> "Android could not start the service. Try again with Nodal open."
                status == ServiceStatus.ACTIVE && bluetooth == null && discovery.issue == null ->
                    "Active · Available to trusted contacts when nearby"
                status == ServiceStatus.ACTIVE && bluetooth == null ->
                    "Active · Bluetooth discovery could not start. Nodal will retry with backoff."
                status in setOf(ServiceStatus.ACTIVE, ServiceStatus.BLUETOOTH_UNAVAILABLE) ->
                    "Waiting for Bluetooth and Nearby Devices permissions."
                options.enabled -> "Background communication stopped. Start it with Nodal open."
                else -> "Background communication is off."
            })
            if (bluetooth == DiscoveryIssue.PERMISSION_REQUIRED) Text("Grant Nearby Devices permissions in Connectivity.")
            else if (bluetooth == DiscoveryIssue.BLUETOOTH_OFF) Text("Turn on Bluetooth, then start background communication.")
            else if (bluetooth != null) Text("Bluetooth discovery is unavailable on this device right now.")
            if (options?.enabled == true && status !in setOf(ServiceStatus.ACTIVE, ServiceStatus.STARTING)) {
                TextButton(onClick = owner::startIfPermitted) { Text("Start background communication") }
            }
            Text(if (notificationAllowed) "Message notifications are allowed." else "Message notifications are unavailable. Messages are still saved and delivered.")
            if (!notificationAllowed && Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                TextButton(onClick = { request.launch(Manifest.permission.POST_NOTIFICATIONS) }) { Text("Allow notifications") }
            }
            TextButton(onClick = {
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", context.packageName, null)))
            }) { Text("Android app settings") }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Show message previews in notifications", Modifier.weight(1f))
                Switch(checked = options?.previews == true, onCheckedChange = owner::previews, enabled = options != null)
            }
            Text("Notifications are generic by default. If previews are enabled, lock-screen visibility follows your Android settings.")
            error?.let { Text(it) }
        }
    }
}
