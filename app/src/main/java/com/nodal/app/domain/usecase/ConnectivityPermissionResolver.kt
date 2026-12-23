package com.nodal.app.domain.usecase

import com.nodal.app.domain.model.PermissionRequirement
import javax.inject.Inject

class ConnectivityPermissionResolver @Inject constructor() {
    fun wifiDirectRuntime(api: Int): List<String> = buildList {
        addAll(resolve(api).map { it.permission }.filterNot { it.startsWith("android.permission.BLUETOOTH_") })
        if (api >= 37) add("android.permission.ACCESS_LOCAL_NETWORK")
    }

    fun resolve(api:Int): List<PermissionRequirement> = buildList {
        if(api>=31) addAll(listOf("android.permission.BLUETOOTH_SCAN","android.permission.BLUETOOTH_ADVERTISE","android.permission.BLUETOOTH_CONNECT").map{PermissionRequirement(it,true)})
        if(api>=33) add(PermissionRequirement("android.permission.NEARBY_WIFI_DEVICES",true)) else addAll(listOf("android.permission.ACCESS_FINE_LOCATION","android.permission.ACCESS_COARSE_LOCATION").map { PermissionRequirement(it,true) })
    }
}
