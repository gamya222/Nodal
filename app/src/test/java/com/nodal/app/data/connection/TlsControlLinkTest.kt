package com.nodal.app.data.connection

import com.nodal.app.domain.connection.ConnectionControlProtocol as Protocol
import com.nodal.app.domain.connection.ConnectionTransport
import com.nodal.app.data.local.DataStorePeerTrust
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.nodal.app.domain.connection.ConnectionPhase
import com.nodal.app.domain.connection.SessionAuthentication
import com.nodal.app.domain.connection.ControlFragments
import com.nodal.app.domain.connection.TransportKind
import com.nodal.app.domain.messaging.MessageEnvelope
import com.nodal.app.domain.messaging.DeletionFrame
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
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    private class Pairing(
        scope: CoroutineScope, legacyServer: Boolean = false, contactsV1: Boolean = false, deletion: Boolean = true,
        relay: Boolean = true,
    ) : AutoCloseable {
        val sentByAlice = Wire()
        private val sentByBob = Wire()
        val ready = Channel<TlsPeer>(2)
        val received = Channel<ByteArray>(4)
        val failed = Channel<Unit>(2)
        val a = TlsControlLink(scope, sentByAlice, aliceContext, true, { ready.send(it) }, {}, { failed.trySend(Unit) })
        val b = TlsControlLink(scope, sentByBob, bobContext, false, { ready.send(it) },
            { received.trySend(it) }, { failed.trySend(Unit) }, offerContactsProtocol = !legacyServer,
            offerWifiHandoff = !contactsV1, offerDeletion = deletion && !contactsV1, offerRelay = relay)

        init { sentByAlice.remote = b; sentByBob.remote = a }
        suspend fun handshake(): List<TlsPeer> {
            b.start()
            a.start()
            val peers = listOf(ready.receive(), ready.receive())
            assertEquals(setOf(alice, bob), peers.map { it.id }.toSet())
            return peers
        }
        override fun close() { a.close(); b.close() }
    }

    @Test fun relayCapabilityIsNegotiatedWithoutBreakingPhaseElevenPeers() = runBlocking {
        withTimeout(10_000) {
            Pairing(this).use { pair -> assertTrue(pair.handshake().all { it.relayProtocol && it.attachmentProtocol }) }
            Pairing(this, relay = false).use { pair ->
                assertTrue(pair.handshake().all { !it.relayProtocol && it.attachmentProtocol })
            }
        }
    }

    private fun frame() = Protocol.encode(Protocol.Frame(Protocol.Type.IDENTITY, UUID.randomUUID(), 7, "private text".toByteArray()))

    private class FakeWifi(private val source: WifiDirectRadio.Listener, private val dest: WifiDirectRadio.Listener) : WifiDirectReplacementLink {
        lateinit var other: FakeWifi
        var closed = false
        var confirmed: UUID? = null
        override fun confirmReplacement(ticket: UUID) { confirmed = ticket }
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

    private class FakeBle {
        private val inbound = MutableSharedFlow<ServerInbound>(extraBufferCapacity = 8)
        private val ended = MutableSharedFlow<String>(extraBufferCapacity = 8)
        private var serverFrames = ControlFragments.Reassembler()
        lateinit var clientListener: AndroidGattControlClient.Listener
        var serverReleased = false
            private set
        var holdNextServerWrite = false
        val heldWrite = Channel<() -> Unit>(1)
        val server = object : GattControlServerPort {
            override val connectedPeers = emptyFlow<String>()
            override val inboundFrames = inbound
            override val disconnectedPeers = ended
            override fun transmit(peer: String, fragments: List<ByteArray>, finished: (Boolean) -> Unit): Boolean {
                val deliver = {
                    val remoteFrames = ControlFragments.Reassembler()
                    fragments.forEach { remoteFrames.accept(it)?.let(clientListener::frame) }
                    finished(true)
                }
                if (holdNextServerWrite) {
                    holdNextServerWrite = false
                    check(heldWrite.trySend(deliver).isSuccess)
                } else deliver()
                return true
            }
            override fun disconnectPeer(peer: String) { serverReleased = true }
        }
        val client = object : GattControlClientPort {
            override fun connect(token: Long, listener: AndroidGattControlClient.Listener) {
                serverFrames = ControlFragments.Reassembler()
                clientListener = listener
                listener.ready()
            }
            override fun send(fragment: ByteArray) = serverFrames.accept(fragment)?.let {
                inbound.tryEmit(ServerInbound("old-ble", it))
            } ?: true
            // Deliberately hold the remote Android disconnect callback past Wi-Fi reservation.
            override fun close() = Unit
        }
        fun dispatchLateDisconnect() { check(ended.tryEmit("old-ble")) }
    }

    private val unusedServer = object : GattControlServerPort {
            override val connectedPeers = emptyFlow<String>()
            override val inboundFrames = emptyFlow<ServerInbound>()
            override fun transmit(peer: String, fragments: List<ByteArray>, finished: (Boolean) -> Unit) = false
    }
    private val unusedClient = object : GattControlClientPort {
            override fun connect(token: Long, listener: AndroidGattControlClient.Listener) = error("Test uses Wi-Fi ports")
            override fun send(fragment: ByteArray) = false
            override fun close() = Unit
    }

    private fun facade(scope: CoroutineScope, id: UUID, context: () -> SSLContext, store: DataStorePeerTrust,
        server: GattControlServerPort = unusedServer, client: GattControlClientPort = unusedClient,
        identity: () -> DeviceIdentity = { DeviceIdentity(id, "Same Name", Instant.EPOCH) }) =
        BleConnectionFacade(scope, server, client, SecureSessions({ context() }, store), identity)

    private fun open(a: BleConnectionFacade, b: BleConnectionFacade, automatic: Boolean = false,
        target: UUID? = null, ready: Boolean = true, incomingTicket: UUID? = null): Pair<FakeWifi, FakeWifi> {
        val ab = FakeWifi(a.wifiListener, b.wifiListener)
        val ba = FakeWifi(b.wifiListener, a.wifiListener)
        ab.other = ba
        ba.other = ab
        a.requestWifi(target, manual = !automatic) { assertTrue(a.wifiListener.reserve(ab, true)) }
        assertTrue(if (incomingTicket == null) b.wifiListener.reserve(ba, false) else b.wifiListener.reservePrepared(ba, incomingTicket))
        if (ready) {
            b.wifiListener.ready(ba, false)
            a.wifiListener.ready(ab, true)
        }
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

    @Test fun attachmentFramesRequireTheApprovedCurrentTlsSession() = runBlocking {
        val job = Job(coroutineContext[Job])
        val scope = CoroutineScope(coroutineContext + job)
        try {
            withTimeout(12_000) {
                val a = facade(scope, alice, aliceContext, DataStorePeerTrust(MemoryPreferences()))
                val b = facade(scope, bob, bobContext, DataStorePeerTrust(MemoryPreferences()))
                val frame = com.nodal.app.domain.messaging.AttachmentFrame.Offer(UUID.randomUUID(), 1,
                    com.nodal.app.domain.messaging.AttachmentInfo("sample.txt", "text/plain", 7, "a".repeat(64)))
                val received = Channel<com.nodal.app.domain.messaging.AttachmentFrame>(1)
                b.attachmentReceiver { _, packet -> received.trySend(packet) }
                open(a, b)
                b.state.first { it.phase == ConnectionPhase.INCOMING_PENDING }
                assertFalse(a.transmitAttachment(UUID.randomUUID(), frame) {})
                assertTrue(received.tryReceive().isFailure)
                b.accept()
                val session = checkNotNull(approved(a).messagingSession)
                assertTrue(approved(b).attachmentSupported)
                assertFalse(a.transmitAttachment(UUID.randomUUID(), frame) {})
                assertTrue(a.transmitAttachment(session, frame) {})
                assertEquals(frame, received.receive())
            }
        } finally { job.cancel(); job.join() }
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
                val deletion = text.copy(text = null, deletion = DeletionFrame.REQUEST)
                assertFalse(a.transmit(UUID.randomUUID(), deletion) {})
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
                    b.transmit(session, message.copy(sender = bob, recipient = alice, text = null,
                        deletion = message.deletion?.let { DeletionFrame.ACK })) {}
                }
                assertFalse(a.transmit(checkNotNull(first.messagingSession), text) {})
                assertTrue(a.transmit(checkNotNull(current.messagingSession), text) {})
                assertEquals(text, received.receive())
                assertEquals(text.id, ack.receive().id)
                assertTrue(current.deletionSupported)
                assertFalse(a.transmit(checkNotNull(first.messagingSession), deletion) {})
                assertFalse(a.transmit(checkNotNull(current.messagingSession), deletion.copy(recipient = UUID.randomUUID())) {})
                assertFalse(a.transmit(checkNotNull(current.messagingSession), deletion.copy(sender = bob)) {})
                assertTrue(a.transmit(checkNotNull(current.messagingSession), deletion) {})
                assertEquals(deletion, received.receive())
                assertEquals(deletion.copy(sender = bob, recipient = alice, deletion = DeletionFrame.ACK), ack.receive())
                a.wifiListener.ended(next, "Link lost")
                b.wifiListener.ended(nextRemote, "Link lost")

                val copy = facade(scope, bob, copiedBobContext, bStore)
                val (_, cloned) = open(a, copy)
                assertTrue(checkNotNull(a.state.first { it.phase == ConnectionPhase.FAILED }.error).contains("key"))
                copy.wifiListener.ended(cloned, "Closed")

                val (_, fresh) = open(a, b)
                val beforeRevocation = approved(a)
                approved(b)
                b.revokeTrust(alice)
                b.state.first { it.phase == ConnectionPhase.DISCONNECTED }
                assertTrue(fresh.closed)
                assertTrue(checkNotNull(bStore.read(alice)).revoked)
                assertEquals(null, b.state.value.messagingSession)
                aStore.observe(bob).first { it?.revoked == true }
                a.state.first { it.phase == ConnectionPhase.DISCONNECTED }
                assertFalse(a.transmit(checkNotNull(beforeRevocation.messagingSession), deletion) {})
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

    @Test fun profilesSynchronizeDuringAndAfterTrustedReconnectAndRemovalBlocksDelivery() = runBlocking {
        val owner = Job(coroutineContext[Job])
        val scope = CoroutineScope(coroutineContext + owner)
        try {
            withTimeout(20_000) {
                var local = DeviceIdentity(alice, "First Name", Instant.EPOCH)
                val aStore = DataStorePeerTrust(MemoryPreferences())
                val bStore = DataStorePeerTrust(MemoryPreferences())
                val a = facade(scope, alice, aliceContext, aStore) { local }
                val b = facade(scope, bob, bobContext, bStore)
                val (ab, ba) = open(a, b)
                b.state.first { it.phase == ConnectionPhase.INCOMING_PENDING }
                b.accept()
                val first = approved(a)
                approved(b)
                val original = checkNotNull(bStore.read(alice))
                local = local.copy(username = "New Name 🌱")
                a.syncProfile()
                b.state.first { it.peer?.username == local.username }
                assertEquals(original.revision, bStore.read(alice)?.revision)
                assertEquals(alice, bStore.read(alice)?.id)

                a.wifiListener.ended(ab, "Test disconnect")
                b.wifiListener.ended(ba, "Test disconnect")
                local = local.copy(username = "Renamed Offline")
                val (_, reconnecting) = open(a, b, automatic = true)
                val current = approved(a)
                approved(b)
                assertFalse(first.messagingSession == current.messagingSession)
                assertEquals(local.username, bStore.read(alice)?.name)
                a.revokeTrust(bob)
                a.state.first { it.phase == ConnectionPhase.DISCONNECTED }
                bStore.observe(alice).first { it?.revoked == true }
                b.state.first { it.phase == ConnectionPhase.DISCONNECTED }
                val text = MessageEnvelope(UUID.randomUUID(), alice, bob, 1L, "Queued message")
                assertFalse(a.transmit(checkNotNull(current.messagingSession), text) {})
                reconnecting.close()

                val (blocked, peer) = open(a, b, automatic = true)
                a.state.first { it.phase == ConnectionPhase.FAILED }
                assertEquals(null, b.state.value.messagingSession)
                b.wifiListener.ended(peer, "Unapproved probe ended")
                assertTrue(blocked.closed)
                open(a, b)
                b.state.first { it.phase == ConnectionPhase.INCOMING_PENDING }
                assertEquals(null, b.state.value.messagingSession)
            }
        } finally { owner.cancel(); owner.join() }
    }

    @Test fun contactsCapabilityIsNegotiatedWithoutBreakingLegacyTls() = runBlocking {
        withTimeout(10_000) {
            Pairing(this).use { assertTrue(it.handshake().all { peer -> peer.wifiHandoffProtocol && peer.deletionProtocol }) }
            Pairing(this, deletion = false).use {
                assertTrue(it.handshake().all { peer -> peer.wifiHandoffProtocol && !peer.deletionProtocol })
            }
            Pairing(this, contactsV1 = true).use {
                assertTrue(it.handshake().all { peer -> peer.contactsProtocol && !peer.wifiHandoffProtocol && !peer.deletionProtocol })
            }
            Pairing(this, legacyServer = true).use { assertTrue(it.handshake().none(TlsPeer::contactsProtocol)) }
        }
    }

    @Test fun preparedWifiSwitchReleasesRemoteBleBeforeItsAndroidDisconnectCallback() = runBlocking {
        val owner = Job(coroutineContext[Job])
        val scope = CoroutineScope(coroutineContext + owner)
        try {
            withTimeout(20_000) {
                val ble = FakeBle()
                val a = facade(scope, alice, aliceContext, DataStorePeerTrust(MemoryPreferences()), client = ble.client)
                val b = facade(scope, bob, bobContext, DataStorePeerTrust(MemoryPreferences()), server = ble.server)
                a.requestConnection(1)
                b.state.first { it.phase == ConnectionPhase.INCOMING_PENDING }
                b.accept()
                val old = checkNotNull(approved(a).messagingSession)
                assertEquals(old, approved(b).messagingSession)
                assertFalse(b.wifiListener.reserve(WifiLinkForTest()))
                assertFalse(a.prepareWifiSwitch(bob)) // The receiving phone has not enabled Wi-Fi discovery.
                assertEquals(old, a.state.value.messagingSession)

                val admission = WifiDirectGroupAdmission<String>()
                b.prepareIncomingWifiSwitch = { ticket ->
                    ble.holdNextServerWrite = true
                    admission.prepare(ticket)
                }
                b.enableIncomingWifiSwitch = admission::acknowledge
                val preparation = scope.async { a.prepareWifiSwitch(bob) }
                val deliverAck = ble.heldWrite.receive()
                val pendingTicket = checkNotNull(admission.ticket)
                assertFalse(preparation.isCompleted)
                assertFalse(b.wifiListener.reservePrepared(WifiLinkForTest(), pendingTicket))
                assertNull(admission.candidate(listOf("native-peer"), null, owner = true) { false })
                deliverAck()
                assertTrue(preparation.await())
                val route = checkNotNull(admission.candidate(listOf("native-peer"), null, owner = true) { false })
                assertTrue(b.switchingWifi)
                assertEquals(old, b.state.value.messagingSession) // Android has not emitted disconnect yet.
                val queued = MessageEnvelope(UUID.randomUUID(), alice, bob, 1L, "Queued during switch")
                assertFalse(a.transmit(old, queued) {})
                a.requestConnection(2, bob, manual = false)
                assertEquals(ConnectionPhase.DISCONNECTED, a.state.value.phase)

                val (ab, ba) = open(a, b, target = bob, ready = false, incomingTicket = route.ticket)
                assertTrue(ble.serverReleased)
                assertEquals(TransportKind.WIFI_DIRECT, b.state.value.transport)
                assertEquals(null, b.state.value.messagingSession)
                assertNull(ba.confirmed)
                ble.dispatchLateDisconnect()
                ble.clientListener.failed("Late callback from old BLE link")
                b.wifiListener.ready(ba, false)
                b.wifiListener.ready(ba, false)
                a.wifiListener.ready(ab, true)
                val replacement = checkNotNull(approved(a).messagingSession)
                assertEquals(replacement, approved(b).messagingSession)
                assertFalse(old == replacement)
                assertEquals(bob, a.state.value.peer?.deviceId)
                assertEquals(SessionAuthentication.AUTHENTICATED, a.state.value.authentication)
                assertEquals(route.ticket, ba.confirmed)
                val received = Channel<MessageEnvelope>(1)
                b.messagingReceiver { _, envelope -> received.trySend(envelope) }
                assertTrue(a.transmit(replacement, queued) {})
                assertEquals(queued.id, received.receive().id)
            }
        } finally { owner.cancel(); owner.join() }
    }

    @Test fun failedWifiSwitchReleasesReservationForBleRecovery() = runBlocking {
        val owner = Job(coroutineContext[Job])
        val scope = CoroutineScope(coroutineContext + owner)
        try {
            withTimeout(20_000) {
                val ble = FakeBle()
                val a = facade(scope, alice, aliceContext, DataStorePeerTrust(MemoryPreferences()), client = ble.client)
                val b = facade(scope, bob, bobContext, DataStorePeerTrust(MemoryPreferences()), server = ble.server)
                val admission = WifiDirectGroupAdmission<String>()
                b.prepareIncomingWifiSwitch = admission::prepare
                b.enableIncomingWifiSwitch = admission::acknowledge
                a.requestConnection(1)
                b.state.first { it.phase == ConnectionPhase.INCOMING_PENDING }
                b.accept()
                approved(a)
                approved(b)
                assertTrue(a.prepareWifiSwitch(bob))
                val ticket = checkNotNull(admission.ticket)
                val (ab, ba) = open(a, b, target = bob, ready = false, incomingTicket = ticket)
                a.wifiListener.ended(ab, "TCP startup deadline expired")
                b.wifiListener.ended(ba, "TCP startup deadline expired")
                assertNull(ba.confirmed)
                assertFalse(a.switchingWifi)
                assertFalse(b.switchingWifi)
                a.requestConnection(2, bob, manual = false)
                assertEquals(TransportKind.BLE, approved(a).transport)
                assertEquals(TransportKind.BLE, approved(b).transport)
                assertFalse(b.wifiListener.reservePrepared(WifiLinkForTest(), ticket))
            }
        } finally { owner.cancel(); owner.join() }
    }

    private class WifiLinkForTest : ConnectionTransport {
        override fun send(frame: ByteArray) = false
        override fun close() = Unit
    }

    @Test fun sameNamesAndCollidingShortIdsKeepIndependentBindings() = runBlocking {
        val first = UUID.fromString("01234567-89ab-0000-0000-000000000001")
        val second = UUID.fromString("01234567-89ab-0000-0000-000000000002")
        val store = DataStorePeerTrust(MemoryPreferences())
        assertTrue(store.approve(first, "first-pin", "Same Name", null))
        assertTrue(store.approve(second, "second-pin", "Same Name", null))
        val before = store.observeContacts().first()
        assertEquals(setOf(first, second), before.keys)
        val firstBinding = before.getValue(first)
        assertTrue(store.updateProfile(first, firstBinding.revision, "New Name"))
        assertEquals("Same Name", store.read(second)?.name)
        assertTrue(store.revokeCurrent(first, firstBinding.revision))
        val revoked = checkNotNull(store.read(first))
        assertFalse(store.updateProfile(first, firstBinding.revision, "Stale Name"))
        assertTrue(store.approve(first, firstBinding.fingerprint, "Fresh Name", revoked))
        assertFalse(store.revokeCurrent(first, firstBinding.revision))
        assertFalse(checkNotNull(store.read(first)).revoked)
        assertEquals(before.getValue(second), store.read(second))
    }

    @Test fun offlineRevocationRefusesAnAutomaticRequestFromTheStillPinnedPeer() = runBlocking {
        val owner = Job(coroutineContext[Job])
        val scope = CoroutineScope(coroutineContext + owner)
        try {
            withTimeout(15_000) {
                val aStore = DataStorePeerTrust(MemoryPreferences())
                val bStore = DataStorePeerTrust(MemoryPreferences())
                val a = facade(scope, alice, aliceContext, aStore)
                val b = facade(scope, bob, bobContext, bStore)
                val (ab, ba) = open(a, b)
                b.state.first { it.phase == ConnectionPhase.INCOMING_PENDING }
                b.accept()
                approved(a)
                approved(b)
                a.wifiListener.ended(ab, "Offline")
                b.wifiListener.ended(ba, "Offline")
                b.revokeTrust(alice)
                assertFalse(checkNotNull(aStore.read(bob)).revoked)
                val (probe, _) = open(a, b, automatic = true)
                assertTrue(b.state.first { it.phase == ConnectionPhase.FAILED }.error.orEmpty().contains("fresh approval"))
                assertEquals(null, b.state.value.messagingSession)
                a.wifiListener.ended(probe, "Probe closed")
                open(a, b)
                b.state.first { it.phase == ConnectionPhase.INCOMING_PENDING }
                assertEquals(null, b.state.value.messagingSession)
            }
        } finally { owner.cancel(); owner.join() }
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
