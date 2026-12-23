package com.nodal.app.domain.discovery

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryProtocolTest {
    @Test fun versionAndTokenHaveDeterministicWireOrder() {
        val token = 0x0102030405060708L
        val bytes = DiscoveryProtocol.encode(token)
        assertArrayEquals(byteArrayOf(1, 1, 2, 3, 4, 5, 6, 7, 8), bytes)
        assertEquals(token, DiscoveryProtocol.decode(bytes))
        assertEquals(-1L, DiscoveryProtocol.decode(DiscoveryProtocol.encode(-1)))
    }

    @Test fun structuresFitLegacyPacketsIncludingFlagsBudget() {
        val structureOverhead = 2
        val uuidBytes = 16
        assertTrue(structureOverhead + uuidBytes + 3 <= 31)
        assertEquals(27, structureOverhead + uuidBytes + DiscoveryProtocol.PAYLOAD_BYTES)
    }

    @Test fun absentTruncatedPaddedAndUnsupportedDataAreRejected() {
        val valid = DiscoveryProtocol.encode(42)
        assertNull(DiscoveryProtocol.decode(null))
        assertNull(DiscoveryProtocol.decode(valid.copyOf(8)))
        assertNull(DiscoveryProtocol.decode(valid.copyOf(10)))
        assertNull(DiscoveryProtocol.decode(valid.apply { this[0] = 2 }))
    }
}
