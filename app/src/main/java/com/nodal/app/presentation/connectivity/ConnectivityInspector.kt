package com.nodal.app.presentation.connectivity

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import androidx.core.content.ContextCompat
import com.nodal.app.domain.model.ConnectivityCapabilities
import com.nodal.app.domain.model.WifiRadioState
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

open class ConnectivityInspector @Inject constructor(@ApplicationContext private val context: Context) {
    open fun capabilities(): ConnectivityCapabilities {
        val pm = context.packageManager
        val adapter = safely { context.getSystemService(BluetoothManager::class.java)?.adapter }
        val wifi = safely { context.applicationContext.getSystemService(WifiManager::class.java) }
        val ble = pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
        val connectGranted = granted(Manifest.permission.BLUETOOTH_CONNECT)
        val advertiseGranted = granted(Manifest.permission.BLUETOOTH_ADVERTISE)
        val bluetoothEnabled = if (connectGranted) safely { adapter?.isEnabled } else null
        val advertising = resolveAdvertisingSupport(ble, bluetoothEnabled) {
            if (adapter == null) null else safely { adapter.isMultipleAdvertisementSupported }
        }
        val available = if (advertising == true && advertiseGranted && bluetoothEnabled == true) {
            safely { adapter?.bluetoothLeAdvertiser != null }
        } else null
        val wifiState = safely { wifiRadioState(wifi?.wifiState ?: WifiManager.WIFI_STATE_UNKNOWN) }
            ?: WifiRadioState.UNKNOWN
        return ConnectivityCapabilities(
            bluetoothAvailable = adapter != null,
            bleSupported = ble,
            bleAdvertisingSupported = advertising,
            bluetoothEnabled = bluetoothEnabled,
            wifiDirectSupported = pm.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT),
            wifiEnabled = wifiState.enabledOrNull(),
            wifiAvailable = pm.hasSystemFeature(PackageManager.FEATURE_WIFI) && wifi != null,
            wifiState = wifiState,
            bleAdvertisingPermissionGranted = advertiseGranted,
            bleAdvertisingAvailable = available,
        )
    }

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private inline fun <T> safely(read: () -> T): T? = try {
        read()
    } catch (_: SecurityException) {
        null
    }
}

internal fun wifiRadioState(state: Int): WifiRadioState = when (state) {
    WifiManager.WIFI_STATE_ENABLED -> WifiRadioState.ENABLED
    WifiManager.WIFI_STATE_DISABLED -> WifiRadioState.DISABLED
    WifiManager.WIFI_STATE_ENABLING -> WifiRadioState.ENABLING
    WifiManager.WIFI_STATE_DISABLING -> WifiRadioState.DISABLING
    else -> WifiRadioState.UNKNOWN
}

internal fun WifiRadioState.enabledOrNull(): Boolean? = when (this) {
    WifiRadioState.ENABLED -> true
    WifiRadioState.DISABLED -> false
    else -> null
}
internal fun resolveAdvertisingSupport(bleSupported: Boolean, bluetoothEnabled: Boolean?, query: () -> Boolean?): Boolean? = when {
    !bleSupported -> false
    bluetoothEnabled != true -> null
    else -> query()
}
