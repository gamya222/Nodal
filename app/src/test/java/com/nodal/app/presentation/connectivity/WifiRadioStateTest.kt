package com.nodal.app.presentation.connectivity

import android.net.wifi.WifiManager
import com.nodal.app.domain.model.WifiRadioState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WifiRadioStateTest {
    @Test fun distinguishesTransitionsFromFinalRadioStates() {
        assertEquals(WifiRadioState.ENABLED, wifiRadioState(WifiManager.WIFI_STATE_ENABLED))
        assertEquals(WifiRadioState.DISABLED, wifiRadioState(WifiManager.WIFI_STATE_DISABLED))
        assertEquals(WifiRadioState.ENABLING, wifiRadioState(WifiManager.WIFI_STATE_ENABLING))
        assertEquals(WifiRadioState.DISABLING, wifiRadioState(WifiManager.WIFI_STATE_DISABLING))
        assertEquals(WifiRadioState.UNKNOWN, wifiRadioState(WifiManager.WIFI_STATE_UNKNOWN))
        assertNull(WifiRadioState.DISABLING.enabledOrNull())
    }
}