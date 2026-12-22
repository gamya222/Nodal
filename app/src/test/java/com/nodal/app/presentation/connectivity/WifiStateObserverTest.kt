package com.nodal.app.presentation.connectivity

import android.net.wifi.WifiManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WifiStateObserverTest {
    @Test fun mapsFinalRadioStates() {
        assertEquals(true, wifiEnabledFromState(WifiManager.WIFI_STATE_ENABLED))
        assertEquals(false, wifiEnabledFromState(WifiManager.WIFI_STATE_DISABLED))
    }

    @Test fun ignoresTransitionsAndUnknownState() {
        listOf(WifiManager.WIFI_STATE_ENABLING, WifiManager.WIFI_STATE_DISABLING,
            WifiManager.WIFI_STATE_UNKNOWN, -1).forEach { assertNull(wifiEnabledFromState(it)) }
    }
}