package com.nodal.app.presentation.connectivity

import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import com.nodal.app.domain.model.ConnectivityCapabilities
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

open class ConnectivityInspector @Inject constructor(@ApplicationContext private val context: Context) {
 open fun capabilities(): ConnectivityCapabilities { val pm=context.packageManager; val manager=context.getSystemService(BluetoothManager::class.java); val adapter=manager?.adapter; val wifi=context.applicationContext.getSystemService(WifiManager::class.java); return ConnectivityCapabilities(adapter!=null,pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE), adapter?.isMultipleAdvertisementSupported==true,adapter?.isEnabled,pm.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT),wifi?.isWifiEnabled) }
}
