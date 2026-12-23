package com.nodal.app.data.connection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WifiDirectGroupTest {
    @Test fun incomingGroupRequiresOneRecentlyDiscoveredPeer() {
        val visible = setOf("nodal")
        assertEquals("nodal", matchWifiDirectPeer(listOf("nodal"), null, visible::contains))
        assertNull(matchWifiDirectPeer(listOf("unrelated"), null, visible::contains))
        assertNull(matchWifiDirectPeer(listOf("nodal", "unrelated"), null, visible::contains))
        assertNull(matchWifiDirectPeer(emptyList(), null, visible::contains))
    }

    @Test fun explicitRequestSurvivesDiscoveryExpiryAndRejectsDifferentGroup() {
        assertEquals("selected", matchWifiDirectPeer(listOf("selected"), "selected") { false })
        assertNull(matchWifiDirectPeer(listOf("different"), "selected") { true })
    }
}
