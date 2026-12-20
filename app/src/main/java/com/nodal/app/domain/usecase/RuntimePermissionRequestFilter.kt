package com.nodal.app.domain.usecase

class RuntimePermissionRequestFilter {
    fun filter(required: Collection<String>, granted: Set<String>): List<String> =
        required.distinct().filter { it !in granted || (it == "android.permission.ACCESS_COARSE_LOCATION" && "android.permission.ACCESS_FINE_LOCATION" in required && "android.permission.ACCESS_FINE_LOCATION" !in granted) }
}
