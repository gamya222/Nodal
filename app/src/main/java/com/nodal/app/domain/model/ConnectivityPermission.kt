package com.nodal.app.domain.model

data class PermissionRequirement(val permission: String, val runtime: Boolean)
enum class WifiRadioState { ENABLED, DISABLED, ENABLING, DISABLING, UNKNOWN }

data class ConnectivityCapabilities(
    val bluetoothAvailable: Boolean,
    val bleSupported: Boolean,
    val bleAdvertisingSupported: Boolean?,
    val bluetoothEnabled: Boolean?,
    val wifiDirectSupported: Boolean,
    val wifiEnabled: Boolean?,
    val wifiAvailable: Boolean = true,
    val wifiState: WifiRadioState = when (wifiEnabled) {
        true -> WifiRadioState.ENABLED
        false -> WifiRadioState.DISABLED
        null -> WifiRadioState.UNKNOWN
    },
    val bleAdvertisingPermissionGranted: Boolean = false,
    val bleAdvertisingAvailable: Boolean? = null,
)
enum class PermissionState { NOT_REQUIRED, GRANTED, NOT_YET_REQUESTED, DENIED_WITH_RATIONALE, DENIED_WITHOUT_RATIONALE }