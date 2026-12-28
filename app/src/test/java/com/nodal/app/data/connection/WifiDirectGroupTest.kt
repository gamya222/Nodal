package com.nodal.app.data.connection

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiDirectGroupTest {
    @Test fun qualifiedTxtCanIdentifyEndpointWithoutPtrAndRejectsUnrelatedRecords() {
        assertEquals(42L, nodalWifiHint("Nodal-v1._nodal._tcp.local.", "000000000000002a"))
        assertNull(nodalWifiHint("Other._nodal._tcp.local.", "000000000000002a"))
        assertNull(nodalWifiHint("Nodal-v1._nodal._tcp.local.", "invalid"))
        assertNull(nodalWifiHint("Nodal-v1._nodal._tcp.local.", null))
    }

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

    @Test fun earlyGroupStaysUnclaimedUntilTheMatchingPreparationIsAcknowledged() {
        val gate = WifiDirectGroupAdmission<String>()
        val ticket = UUID.randomUUID()
        assertNull(gate.candidate(listOf("peer"), null, owner = true) { false })
        assertTrue(gate.prepare(ticket))
        assertFalse(gate.prepare(UUID.randomUUID()))
        assertFalse(gate.acknowledge(UUID.randomUUID()))
        assertNull(gate.candidate(listOf("peer"), null, owner = true) { false })
        assertTrue(gate.acknowledge(ticket))
        assertEquals(WifiDirectGroupAdmission.Candidate("peer", ticket),
            gate.candidate(listOf("peer"), null, owner = true) { false })
    }

    @Test fun preparedOwnerCanListenBeforeAndroidSuppliesItsSingleGroupMember() {
        val gate = WifiDirectGroupAdmission<String>()
        val ticket = UUID.randomUUID()
        assertTrue(gate.prepare(ticket))
        assertTrue(gate.acknowledge(ticket))
        assertEquals(WifiDirectGroupAdmission.Candidate<String>(null, ticket),
            gate.candidate(emptyList(), null, owner = true) { false })
        assertNull(gate.candidate(emptyList(), null, owner = false) { false })
        assertNull(gate.candidate(listOf("a", "b"), null, owner = true) { false })
    }
}
