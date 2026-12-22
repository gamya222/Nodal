package com.nodal.app.presentation.connectivity

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.nodal.app.domain.model.WifiRadioState

internal fun wifiEnabledFromState(state: Int): Boolean? = wifiRadioState(state).enabledOrNull()

@Composable
internal fun ObserveWifiState(
    onState: (WifiRadioState) -> Unit,
    onStart: () -> Unit,
    onNetworkState: (Boolean?) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val owner = LocalLifecycleOwner.current
    val currentOnState by rememberUpdatedState(onState)
    val currentOnStart by rememberUpdatedState(onStart)
    val currentOnNetworkState by rememberUpdatedState(onNetworkState)
    DisposableEffect(context, owner) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != WifiManager.WIFI_STATE_CHANGED_ACTION) return
                val state = wifiRadioState(intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN))
                currentOnState(state)
            }
        }
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val networks = mutableSetOf<Network>()
        val networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                networks.add(network)
                currentOnNetworkState(true)
            }
            override fun onLost(network: Network) {
                networks.remove(network)
                currentOnNetworkState(networks.isNotEmpty())
            }
        }
        var registered = false
        var networkRegistered = false
        fun stop() {
            if (registered) {
                context.unregisterReceiver(receiver)
                registered = false
            }
            if (networkRegistered) {
                manager?.unregisterNetworkCallback(networkCallback)
                networkRegistered = false
            }
            networks.clear()
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    if (!registered) {
                        ContextCompat.registerReceiver(context, receiver,
                            IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION), ContextCompat.RECEIVER_EXPORTED)
                        registered = true
                    }
                    if (!networkRegistered && manager != null) {
                        try {
                            val request = NetworkRequest.Builder()
                                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
                            manager.registerNetworkCallback(request, networkCallback, Handler(Looper.getMainLooper()))
                            networkRegistered = true
                            currentOnNetworkState(false)
                        } catch (_: SecurityException) {
                            currentOnNetworkState(null)
                        }
                    } else if (manager == null) currentOnNetworkState(null)
                    currentOnStart()
                }
                Lifecycle.Event.ON_STOP -> stop()
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            stop()
        }
    }
}