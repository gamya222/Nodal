package com.nodal.app.presentation.connectivity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AdvertisingSupportTest {
    @Test fun disabledOrUnavailableBluetoothCannotEstablishCapability() {
        var queried = false
        assertNull(resolveAdvertisingSupport(true, false) { queried = true; true })
        assertNull(resolveAdvertisingSupport(true, null) { queried = true; true })
        assertEquals(false, resolveAdvertisingSupport(false, false) { queried = true; true })
        assertEquals(false, queried)
    }

    @Test fun enabledBluetoothUsesPlatformResult() {
        assertEquals(true, resolveAdvertisingSupport(true, true) { true })
        assertEquals(false, resolveAdvertisingSupport(true, true) { false })
        assertNull(resolveAdvertisingSupport(true, true) { null })
    }
}