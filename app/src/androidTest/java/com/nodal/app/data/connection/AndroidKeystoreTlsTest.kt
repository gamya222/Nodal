package com.nodal.app.data.connection

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.nodal.app.domain.connection.ConnectionTransport
import java.security.KeyStore
import java.util.UUID
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidKeystoreTlsTest {
    private class TestWire : ConnectionTransport {
        lateinit var remote: TlsControlLink
        override fun send(frame: ByteArray) = remote.input(frame)
        override fun close() = Unit
    }

    @Test fun platformTlsAuthenticatesBothKeystoreKeysAndReusesTheLocalIdentity() = runBlocking {
        val a = UUID.randomUUID()
        val b = UUID.randomUUID()
        val service = DeviceTlsIdentity()
        val received = Channel<TlsPeer>(2)
        val aWire = TestWire()
        val bWire = TestWire()
        val first = TlsControlLink(this, aWire, { service.newContext(a) }, true,
            { received.send(it) }, {}, { received.close(AssertionError("TLS client failed")) })
        val second = TlsControlLink(this, bWire, { service.newContext(b) }, false,
            { received.send(it) }, {}, { received.close(AssertionError("TLS server failed")) })
        aWire.remote = second
        bWire.remote = first
        try {
            withTimeout(15_000) {
                second.start()
                first.start()
                val observed = listOf(received.receive(), received.receive()).associateBy(TlsPeer::id)
                assertTrue("Both generated identities were authenticated", observed.keys == setOf(a, b))
                assertTrue("Both peers negotiated the current application protocol", observed.values.all {
                    it.contactsProtocol && it.wifiHandoffProtocol && it.deletionProtocol && it.attachmentProtocol
                })
                DeviceTlsIdentity().newContext(a)
                val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                val certificate = store.getCertificate("nodal-tls-v1-$a") as java.security.cert.X509Certificate
                val persisted = tlsPeer(certificate)
                assertTrue("Reopening the identity retained its UUID and public key fingerprint",
                    persisted.id == a && persisted.fingerprint == observed.getValue(a).fingerprint)
            }
        } finally {
            first.close()
            second.close()
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            store.deleteEntry("nodal-tls-v1-$a")
            store.deleteEntry("nodal-tls-v1-$b")
        }
    }
}
