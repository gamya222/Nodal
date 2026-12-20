package com.nodal.app.domain.usecase

import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectivityPermissionResolverTest {
    private val resolver = ConnectivityPermissionResolver()

    @Test fun api31RequiresBluetoothAndLocationPermissions() = assertEquals(bluetoothPermissions + locationPermissions, resolver.resolve(31).map { it.permission })
    @Test fun api32KeepsLocationAndExcludesNearbyWifiDevices() = assertEquals(bluetoothPermissions + locationPermissions, resolver.resolve(32).map { it.permission })
    @Test fun api33UsesNearbyWifiAndExcludesLocationPermissions() = assertEquals(bluetoothPermissions + listOf(nearbyWifiDevices), resolver.resolve(33).map { it.permission })
    @Test fun targetApiUsesNearbyWifiAndBluetoothPermissions() = assertEquals(bluetoothPermissions + listOf(nearbyWifiDevices), resolver.resolve(targetApi).map { it.permission })
    @Test fun api30ExcludesBluetoothRuntimePermissions() = assertEquals(locationPermissions, resolver.resolve(30).map { it.permission })

    private companion object {
        const val targetApi = 37
        const val nearbyWifiDevices = "android.permission.NEARBY_WIFI_DEVICES"
        val bluetoothPermissions = listOf("android.permission.BLUETOOTH_SCAN", "android.permission.BLUETOOTH_ADVERTISE", "android.permission.BLUETOOTH_CONNECT")
        val locationPermissions = listOf("android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION")
    }
}
