package com.nodal.app.presentation.screens.connectivity

import com.nodal.app.domain.model.PermissionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionActionTest {
    @Test fun grantedAndSettingsOnlyPermissionsAreNotRequested() {
        assertTrue(requestablePermissions(listOf(
            ConnectivityPermissionItem("granted", PermissionState.GRANTED),
            ConnectivityPermissionItem("denied", PermissionState.DENIED_WITHOUT_RATIONALE),
            ConnectivityPermissionItem("unused", PermissionState.NOT_REQUIRED),
        )).isEmpty())
    }

    @Test fun includesRequestablePermissionsAndGroupsLocation() {
        val fine = "android.permission.ACCESS_FINE_LOCATION"
        val coarse = "android.permission.ACCESS_COARSE_LOCATION"
        assertEquals(listOf(fine, "bluetooth", coarse), requestablePermissions(listOf(
            ConnectivityPermissionItem(fine, PermissionState.DENIED_WITH_RATIONALE),
            ConnectivityPermissionItem(coarse, PermissionState.GRANTED),
            ConnectivityPermissionItem("bluetooth", PermissionState.NOT_YET_REQUESTED),
        )))
    }
}