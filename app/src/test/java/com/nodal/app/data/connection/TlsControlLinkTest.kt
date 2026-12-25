package com.nodal.app.data.connection

import com.nodal.app.domain.connection.ConnectionControlProtocol as Protocol
import com.nodal.app.domain.connection.ConnectionTransport
import com.nodal.app.data.local.DataStorePeerTrust
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.nodal.app.domain.connection.ConnectionPhase
import com.nodal.app.domain.connection.SessionAuthentication
import com.nodal.app.domain.messaging.MessageEnvelope
import com.nodal.app.domain.model.DeviceIdentity
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.time.Instant
import javax.net.ssl.SSLContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

class TlsControlLinkTest {
    private companion object {
        val alice = UUID.randomUUID()
        val bob = UUID.randomUUID()
        lateinit var aliceContext: () -> SSLContext
        lateinit var bobContext: () -> SSLContext
        lateinit var copiedBobContext: () -> SSLContext

        @JvmStatic @BeforeClass
        fun createCertificates() {
            val directory = Files.createTempDirectory("nodal-tls-test")
            try {
                aliceContext = certificate(directory.resolve("alice.p12"), alice)
                bobContext = certificate(directory.resolve("bob.p12"), bob)
                copiedBobContext = certificate(directory.resolve("copy.p12"), bob)
            } finally { directory.toFile().deleteRecursively() }
        }

        fun certificate(file: Path, id: UUID): () -> SSLContext {
            val executable = if (System.getProperty("os.name").orEmpty().startsWith("Windows")) "keytool.exe" else "keytool"
            val process = ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", executable).toString(),
                "-genkeypair", "-alias", "test", "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=$id", "-validity", "1", "-storetype", "PKCS12",
                "-keystore", file.toString(), "-storepass", "test-only", "-noprompt",
            ).redirectErrorStream(true).start()
            if (!process.waitFor(15, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                error("Test certificate generation timed out")
            }
            check(process.exitValue() == 0) { process.inputStream.bufferedReader().use { it.readText() } }
            val store = KeyStore.getInstance("PKCS12").apply {
                Files.newInputStream(file).use { load(it, "test-only".toCharArray()) }
            }
            val entry = store.getEntry("test", KeyStore.PasswordProtection("test-only".toCharArray())) as KeyStore.PrivateKeyEntry
            return { nodalTlsContext(entry.privateKey, entry.certificate as X509Certificate) }
        }
    }

    private class Wire : ConnectionTransport {
        lateinit var remote: TlsControlLink
        var captured: ByteArray? = null
        var corrupt = false
        override fun send(frame: ByteArray): Boolean {
            captured = frame.copyOf()
            val delivered = frame.copyOf()
            if (corrupt) delivered[delivered.lastIndex] = (delivered.last().toInt() xor 1).toByte()
            return remote.input(delivered)
        }
        override fun close() = Unit
    }

    private class Pairing(scope: CoroutineScope) : AutoCloseable {
        val sentByAlice = Wire()
        private val sentByBob = Wire()
        val ready = Channel<TlsPeer>(2)
        val received = Channel<ByteArray>(4)
        val failed = Channel<Unit>(2)
        val a = TlsControlLink(scope, sentByAlice, aliceContext, true, { ready.send(it) }, {}, { failed.trySend(Unit) })
        val b = TlsControlLink(scope, sentByBob, bobContext, false, { ready.send(it) },
            { received.trySend(it) }, { failed.trySend(Unit) })

        init { sentByAlice.remote = b; sentByBob.remote = a }
        suspend fun handshake() {
            b.start()
            a.start()
            assertEquals(setOf(alice, bob), setOf(ready.receive().id, ready.receive().id))
        }
        override fun close() { a.close(); b.close() }
    }

    private fun frame() = Protocol.encode(Protocol.Frame(Protocol.Type.IDENTITY, UUID.randomUUID(), 7, "private text".toByteArray()))

    private class FakeWifi(private val source: WifiDirectRadio.Listener, private val dest: WifiDirectRadio.Listener) : ConnectionTransport {
        lateinit var other: FakeWifi
        var closed = false
        override fun send(frame: ByteArray): Boolean {
            if (closed || other.closed) return false
            dest.frame(other, frame)
            return true
        }
        override fun close() {
            if (closed) return
            closed = true
            source.ended(this, "Test link closed")
        }
    }

    private fun facade(scope: CoroutineScope, id: UUID, context: () -> SSLContext, store: DataStorePeerTrust) =
        BleConnectionFacade(scope, object : GattControlServerPort {
            override val connectedPeers = emptyFlow<String>()
            override val inboundFrames = emptyFlow<ServerInbound>()
            override fun transmit(peer: String, fragments: List<ByteArray>, finished: (Boolean) -> Unit) = false
        }, object : GattControlClientPort {
            override fun connect(token: Long, listener: AndroidGattControlClient.Listener) = error("Test uses Wi-Fi ports")
            override fun send(fragment: ByteArray) = false
            override fun close() = Unit
        }, SecureSessions({ context() }, store)) { DeviceIdentity(id, "Same Name", Instant.EPOCH) }

    private fun open(a: BleConnectionFacade, b: BleConnectionFacade): Pair<FakeWifi, FakeWifi> {
        val ab = FakeWifi(a.wifiListener, b.wifiListener)
        val ba = FakeWifi(b.wifiListener, a.wifiListener)
        ab.other = ba
        ba.other = ab
        assertTrue(a.wifiListener.reserve(ab, true))
        assertTrue(b.wifiListener.reserve(ba, false))
        b.wifiListener.ready(ba, false)
        a.wifiListener.ready(ab, true)
        return ab to ba
    }

    private suspend fun approved(facade: BleConnectionFacade) = facade.state.first {
        it.messagingSession != null || it.phase == ConnectionPhase.FAILED
    }.also { check(it.messagingSession != null) { it.error ?: "Approval failed" } }

    private class MemoryPreferences : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        private val writes = Mutex()
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
            writes.withLock { transform(data.value).also { data.value = it } }
    }

    @Test fun approvalPinsKeysAndReconnectDeliversOnlyToTheAuthenticatedPeer() = runBlocking {
        val owner = Job(coroutineContext[Job])
        val scope = CoroutineScope(coroutineContext + owner)
        try {
            withTimeout(25_000) {
                // Disk reopen is covered separately. Windows DataStore can fail repeated atomic renames.
                val aStore = DataStorePeerTrust(MemoryPreferences())
                val bStore = DataStorePeerTrust(MemoryPreferences())
                val a = facade(scope, alice, aliceContext, aStore)
                val b = facade(scope, bob, bobContext, bStore)
                val (rejected, rejecting) = open(a, b)
                b.state.first { it.phase == ConnectionPhase.INCOMING_PENDING }
                b.reject()
                a.state.first { it.phase == ConnectionPhase.REJECTED }
                a.wifiListener.ended(rejected, "Rejected")
                rejecting.close()
                b.state.first { it.phase == ConnectionPhase.REJECTED && !it.finishing }
                assertEquals(null, aStore.read(bob))
                assertEquals(null, bStore.read(alice))

                val (ab, ba) = open(a, b)
                b.state.first { it.phase == ConnectionPhase.INCOMING_PENDING }
                val text = MessageEnvelope(UUID.randomUUID(), alice, bob, 1L, "Queued message")
                assertFalse(a.transmit(UUID.randomUUID(), text) {})
                b.accept()
                val first = approved(a)
                approved(b)
                assertEquals(SessionAuthentication.AUTHENTICATED, first.authentication)
                assertEquals("Same Name", first.peer?.username)
                assertEquals("Same Name", bStore.read(alice)?.name)
                assertEquals(bob, aStore.read(bob)?.id)
                a.wifiListener.ended(ab, "Link lost")
                b.wifiListener.ended(ba, "Link lost")

                val (next, nextRemote) = open(a, b)
                val current = approved(a)
                approved(b)
                assertFalse(first.messagingSession == current.messagingSession)
                val received = Channel<MessageEnvelope>(1)
                val ack = Channel<MessageEnvelope>(1)
                a.messagingReceiver { _, envelope -> ack.trySend(envelope) }
                b.messagingReceiver { session, message ->
                    received.trySend(message)
                    b.transmit(session, message.copy(sender = bob, recipient = alice, text = null)) {}
                }
                assertFalse(a.transmit(checkNotNull(first.messagingSession), text) {})
                assertTrue(a.transmit(checkNotNull(current.messagingSession), text) {})
                assertEquals(text, received.receive())
                assertEquals(text.id, ack.receive().id)
                a.wifiListener.ended(next, "Link lost")
                b.wifiListener.ended(nextRemote, "Link lost")

                val copy = facade(scope, bob, copiedBobContext, bStore)
                val (_, cloned) = open(a, copy)
                assertTrue(checkNotNull(a.state.first { it.phase == ConnectionPhase.FAILED }.error).contains("key"))
                copy.wifiListener.ended(cloned, "Closed")

                val (_, fresh) = open(a, b)
                approved(a)
                approved(b)
                b.revokeTrust(alice)
                assertTrue(fresh.closed)
                assertTrue(checkNotNull(bStore.read(alice)).revoked)
                assertEquals(null, b.state.value.messagingSession)
                a.wifiListener.ended(fresh.other, "Disconnected")
                val (reapproval, _) = open(a, b)
                b.state.first { it.phase == ConnectionPhase.INCOMING_PENDING }
                assertEquals(null, b.state.value.messagingSession)
                a.wifiListener.ended(reapproval, "Finished")
            }
        } finally {
            owner.cancel()
            owner.join()
        }
    }

    @Test fun mutualTlsProtectsFramesAndRejectsExactRecordReplay() = runBlocking {
        Pairing(this).use { peers ->
            val raw = frame()
            assertFalse(peers.a.send(raw))
            withTimeout(10_000) {
                peers.handshake()
                assertTrue(peers.a.send(raw))
                assertArrayEquals(raw, peers.received.receive())
                val captured = checkNotNull(peers.sentByAlice.captured)
                assertFalse(checkNotNull(TlsCarrier.unwrap(captured)).decodeToString().contains("private text"))
                assertTrue(peers.b.input(captured))
                peers.failed.receive()
                assertTrue(peers.received.tryReceive().isFailure)
            }
        }
    }

    @Test fun corruptedCiphertextFailsWithoutDeliveringAFrame() = runBlocking {
        Pairing(this).use { peers ->
            withTimeout(10_000) {
                peers.handshake()
                peers.sentByAlice.corrupt = true
                assertTrue(peers.a.send(frame()))
                peers.failed.receive()
                assertTrue(peers.received.tryReceive().isFailure)
            }
        }
    }
}
