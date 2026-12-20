package com.nodal.app.domain.usecase

import org.junit.Assert.assertEquals
import org.junit.Test

class RuntimePermissionRequestFilterTest {
    private val filter = RuntimePermissionRequestFilter()
    @Test fun removesGrantedAndDuplicates() = assertEquals(listOf("b"), filter.filter(listOf("a", "b", "b"), setOf("a")))
    @Test fun returnsEmptyForAnEmptyApplicableRequestSet() = assertEquals(emptyList<String>(), filter.filter(emptyList(), emptySet()))
    @Test fun returnsEmptyWhenEverythingGranted() = assertEquals(emptyList<String>(), filter.filter(listOf("a"), setOf("a")))
    @Test fun keepsOnlyUngrantedPermissionsFromPartiallyGrantedSet() = assertEquals(listOf("b"), filter.filter(listOf("a", "b"), setOf("a")))
    @Test fun onlyRequestsPermissionsProvidedByApplicableRequirementSet() = assertEquals(listOf("applicable"), filter.filter(listOf("applicable"), emptySet()))
    @Test fun keepsCoarseWithFineWhenFineNeedsRequest() = assertEquals(listOf("android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION"), filter.filter(listOf("android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION"), setOf("android.permission.ACCESS_COARSE_LOCATION")))
    @Test fun requestsRemainingCoarseLocationWhenFineIsAlreadyGranted() = assertEquals(listOf("android.permission.ACCESS_COARSE_LOCATION"), filter.filter(listOf("android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION"), setOf("android.permission.ACCESS_FINE_LOCATION")))
    @Test fun removesBothLocationPermissionsWhenBothGranted() = assertEquals(emptyList<String>(), filter.filter(listOf("android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION"), setOf("android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION")))
}
