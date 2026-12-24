package com.nodal.app.domain.connection

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class TransportPolicyTest {
    private val peer = UUID.randomUUID()
    private val other = UUID.randomUUID()
    private val ble = TransportEndpoint(TransportKind.BLE, 1)
    private val wifi = TransportEndpoint(TransportKind.WIFI_DIRECT, 2)
    private val candidates = listOf(TransportCandidate(ble, true), TransportCandidate(wifi, true))
    private val policy = TransportPolicy().apply { remember(ble, peer); remember(wifi, peer) }

    @Test fun healthyBleIsRetainedWhenWifiBecomesAvailable() {
        assertNull(policy.choose(peer, candidates, active = TransportKind.BLE))
    }

    @Test fun bleLossCanRetryCurrentBleButNeverUsesWifiAutomatically() {
        assertNull(policy.choose(peer, candidates.drop(1), active = TransportKind.BLE, definitiveFailure = true))
        assertEquals(ble, policy.choose(peer, candidates, active = TransportKind.BLE, definitiveFailure = true))
    }

    @Test fun eligibleBluetoothEndpointMustBeKnownAndMeetProtectionRequirement() {
        assertEquals(ble, policy.choose(peer, candidates))
        assertNull(policy.choose(other, candidates))
        assertNull(policy.choose(peer, candidates.map { it.copy(eligible = false) }))
        assertNull(policy.choose(peer, candidates, requiredProtection = Protection.AUTHENTICATED))
    }

    @Test fun approvedWifiHintCanNominateFreshBleButRejectsWrongOrAmbiguousHints() {
        val learning = TransportPolicy()
        learning.remember(wifi, peer, recoveryHint = 17)
        val seen = TransportCandidate(TransportEndpoint(TransportKind.BLE, 17), true, recoveryHint = 17)
        assertEquals(seen.endpoint, learning.choose(peer, listOf(seen), active = TransportKind.WIFI_DIRECT, definitiveFailure = true))
        assertNull(learning.choose(other, listOf(seen)))
        assertNull(learning.choose(peer, listOf(seen.copy(recoveryHint = 18))))
        assertNull(learning.choose(peer, listOf(seen, seen.copy(endpoint = TransportEndpoint(TransportKind.BLE, 18)))))
    }
}
