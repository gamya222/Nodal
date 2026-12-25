package com.nodal.app.data.local

import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DataStorePeerTrustTest {
    @Test fun bindingSurvivesStoreReopenAndRejectsSilentKeyReplacement() = runBlocking {
        val files = PreferencesDataStoreTestHarness()
        val peer = UUID.randomUUID()
        try {
            withTimeout(10_000) {
                val first = files.open("trust")
                try {
                    val trust = DataStorePeerTrust(first.store)
                    assertEquals(null, trust.read(peer))
                    assertTrue(trust.approve(peer, "certificate-pin", "Same Name", null))
                } finally { files.close(first) }
                val second = files.open("trust")
                try {
                    val trust = DataStorePeerTrust(second.store)
                    val saved = checkNotNull(trust.read(peer))
                    assertEquals("certificate-pin", saved.fingerprint)
                    assertEquals(peer, saved.id)
                    assertFalse(trust.approve(peer, "different-pin", "Same Name", saved))
                    assertEquals(saved, trust.read(peer))
                } finally { files.close(second) }
            }
        } finally { files.cleanup() }
    }

    @Test fun staleApprovalCannotClearARevocation() = runBlocking {
        val files = PreferencesDataStoreTestHarness()
        val handle = files.open("revoked")
        try {
            val peer = UUID.randomUUID()
            val trust = DataStorePeerTrust(handle.store)
            withTimeout(10_000) {
                val before = trust.read(peer)
                trust.revoke(peer)
                assertFalse(trust.approve(peer, "old-pin", "Peer", before))
                assertTrue(checkNotNull(trust.read(peer)).revoked)
            }
        } finally {
            files.close(handle)
            files.cleanup()
        }
    }
}
