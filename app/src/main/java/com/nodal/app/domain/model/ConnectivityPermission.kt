package com.nodal.app.domain.model

data class PermissionRequirement(val permission: String, val runtime: Boolean)
data class ConnectivityCapabilities(val bluetoothAvailable:Boolean, val bleSupported:Boolean, val bleAdvertisingSupported:Boolean, val bluetoothEnabled:Boolean?, val wifiDirectSupported:Boolean, val wifiEnabled:Boolean?)
enum class PermissionState { NOT_REQUIRED, GRANTED, NOT_YET_REQUESTED, DENIED_WITH_RATIONALE, DENIED_WITHOUT_RATIONALE }
