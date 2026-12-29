package com.nodal.app.data.messaging

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.nodal.app.domain.connection.ConnectionPhase
import com.nodal.app.domain.connection.ConnectionState
import com.nodal.app.domain.connection.PeerIdentity
import com.nodal.app.domain.connection.PeerTrust
import com.nodal.app.domain.connection.TransportKind
import com.nodal.app.domain.messaging.DeliveryCoordinator
import com.nodal.app.domain.messaging.RelayCoordinator
import com.nodal.app.domain.messaging.RelayCrypto
import com.nodal.app.domain.messaging.RelayKind
import com.nodal.app.domain.messaging.RelayPart
import com.nodal.app.domain.messaging.SendTime
import com.nodal.app.domain.messaging.MessageEnvelope
import com.nodal.app.domain.messaging.RelayHeader
import com.nodal.app.data.connection.DeviceRelayIdentity
import com.nodal.app.data.connection.DeviceTlsIdentity
import com.nodal.app.domain.model.DeviceIdentity
import java.time.Instant
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class RelayDeliveryTest {
    @Test fun androidSigningAndWrappedHpkeKeysSurviveRecreation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sender = DeviceIdentity(UUID.randomUUID(), "Relay sender test", Instant.now())
        val recipient = DeviceIdentity(UUID.randomUUID(), "Relay recipient test", Instant.now())
        val tls = DeviceTlsIdentity()
        val a = DeviceRelayIdentity(context, tls).load(sender)
        val c = DeviceRelayIdentity(context, tls).load(recipient)
        try {
            val now = System.currentTimeMillis()
            val message = MessageEnvelope(UUID.randomUUID(), sender.deviceId, recipient.deviceId, now, "Keystore relay")
            val header = RelayHeader(UUID.randomUUID(), message.id, message.sender, message.recipient, UUID.randomUUID(),
                now, now, now + RelayHeader.TTL_MS, false)
            val encrypted = a.seal(header, message, c.card)
            val reopened = DeviceRelayIdentity(context, tls).load(recipient)
            assertArrayEquals(c.card.encryption, reopened.card.encryption)
            assertEquals(message, reopened.open(encrypted, a.card))
            assertEquals(true, RelayCrypto.verifyReceipt(encrypted, reopened.receipt(encrypted, true), c.card))
        } finally {
            val store = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            for ((identity, keys) in listOf(sender to a, recipient to c)) {
                val alias = "nodal-relay-v1-" + keys.card.pin
                android.util.AtomicFile(java.io.File(context.noBackupFilesDir, "$alias.keyset")).delete()
                store.deleteEntry(alias)
                store.deleteEntry("nodal-tls-v1-" + identity.deviceId)
            }
        }
    }

    @Test fun lostReceiptAndRetryStoreOnceAndOnlyFinalReceiptMarksDelivered() = runBlocking {
        withNetwork { net ->
            val (a, b, c) = net.nodes
            val row = net.queue()
            net.loseReceipt = true
            a.relay.tick()
            net.settle(a, b, c)
            assertEquals("QUEUED", a.dao.find(a.id.toString(), row.id)?.status)
            assertEquals(row.body, c.dao.find(a.id.toString(), row.id)?.body)
            assertNull(b.dao.find(a.id.toString(), row.id))
            net.loseReceipt = false
            net.elapsed += 121_000
            a.relay.tick()
            withTimeout(10_000) { a.dao.status(row.seq).first { it == "DELIVERED" } }
            net.settle(a, b, c)
            assertEquals(1, c.dao.history(c.id.toString(), a.id.toString(), 10).first().size)
            assertEquals(2, net.destinationDials)
        }
        Unit
    }

    @Test fun signedDeletionReceiptPreservesPhaseTenRulesOverRelay() = runBlocking {
        withNetwork { net ->
            val (a, b, c) = net.nodes
            val row = net.queue()
            a.relay.tick()
            withTimeout(10_000) { a.dao.status(row.seq).first { it == "DELIVERED" } }
            net.settle(a, b, c)
            net.elapsed += 6_000
            assertTrue(a.delivery.deleteForEveryone(a.id.toString(), c.id.toString(), row.id) {
                SendTime(row.created + 6_000, net.elapsed, 1)
            })
            a.relay.tick()
            withTimeout(10_000) { a.dao.deletionState(row.seq).first { it == "CONFIRMED" } }
            net.settle(a, b, c)
            val received = checkNotNull(c.dao.find(a.id.toString(), row.id))
            assertEquals("REMOTE", received.deletion)
            assertTrue(received.body.isEmpty())
            assertNull(b.dao.find(a.id.toString(), row.id))
        }
        Unit
    }

    @Test fun noFreshDestinationRouteLeavesOriginalQueuedAndNeverDials() = runBlocking {
        withNetwork { net ->
            val (a, b, c) = net.nodes
            net.destinationReachable = false
            val row = net.queue()
            a.relay.tick()
            net.settle(a, b, c)
            assertEquals(0, net.destinationDials)
            assertEquals("QUEUED", a.dao.find(a.id.toString(), row.id)?.status)
            assertNull(c.dao.find(a.id.toString(), row.id))
        }
        Unit
    }

    @Test fun revokedEndpointAndCanceledMessageDoNotForward() = runBlocking {
        withNetwork { net ->
            val (a, b, c) = net.nodes
            val row = net.queue()
            b.revoked += c.id
            a.relay.tick()
            net.settle(a, b, c)
            assertEquals(0, net.destinationDials)
            net.elapsed += 121_000
            b.revoked.clear()
            assertTrue(a.delivery.deleteForMe(a.id.toString(), c.id.toString(), a.id.toString(), row.id))
            a.relay.tick()
            net.settle(a, b, c)
            assertEquals(0, net.destinationDials)
            assertNull(c.dao.find(a.id.toString(), row.id))
        }
        Unit
    }

    private suspend fun withNetwork(block: suspend (Network) -> Unit) = withContext(Dispatchers.Main) {
        val worker = SupervisorJob()
        val net = Network(CoroutineScope(coroutineContext + worker))
        try { block(net) } finally { worker.cancelAndJoin(); net.nodes.forEach { it.db.close() } }
    }

    private class Node(scope: CoroutineScope) {
        val id = UUID.randomUUID()
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, MessageDatabase::class.java).build()
        val dao = db.messages()
        val link = MutableStateFlow(ConnectionState())
        val revoked = mutableSetOf<UUID>()
        val credentials: RelayCrypto
        val peers = mutableMapOf<UUID, Node>()
        lateinit var relay: RelayCoordinator

        init {
            val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            credentials = RelayCrypto(pair.public.encoded, pair.private, RelayCrypto.generateKeyset())
        }

        fun trust(peer: UUID): PeerTrust? = peers[peer]?.let {
            PeerTrust(peer, it.credentials.card.pin, "Test peer", peer in revoked, 0, 0, "revision")
        }

        val delivery = DeliveryCoordinator(scope, dao, { id }, link, { _, _, _ -> false },
            trustedPin = { trust(it)?.takeUnless { peer -> peer.revoked }?.fingerprint })
    }

    private class Network(scope: CoroutineScope) {
        val nodes = List(3) { Node(scope) }
        private val a = nodes[0]
        private val b = nodes[1]
        private val c = nodes[2]
        private val now = System.currentTimeMillis()
        var elapsed = 1_000L
        var destinationReachable = true
        var loseReceipt = false
        var destinationDials = 0

        init {
            nodes.forEach { local ->
                nodes.filterNot { it == local }.forEach { local.peers[it.id] = it }
                local.relay = RelayCoordinator(
                    scope, local.dao, local.delivery, { local.id }, local.link, { true }, { local.credentials },
                    local::trust, { peer, pin -> local.peers[peer]?.credentials?.card?.takeIf { it.pin == pin } },
                    { _, _, _ -> }, { null }, { _, _ -> },
                    { peer -> local == b && (peer == a.id || peer == c.id && destinationReachable) },
                    { peer ->
                        check(local == b)
                        val target = checkNotNull(local.peers[peer])
                        if (target == c) destinationDials++
                        connect(local, target)
                        local.link.value
                    }, {},
                    { session, bytes, done ->
                        val current = local.link.value
                        val remote = local.peers[current.peer?.deviceId]
                        if (current.messagingSession != session || remote?.link?.value?.messagingSession != session) false
                        else {
                            val part = checkNotNull(RelayPart.decode(bytes))
                            val raw = if (loseReceipt && local == c && part.kind == RelayKind.RECEIPT)
                                part.copy(kind = RelayKind.UNAVAILABLE, bytes = byteArrayOf(1)).encode() else bytes
                            remote.relay.receiveFrame(session, raw)
                            done(true)
                            true
                        }
                    }, { elapsed }, { now },
                )
            }
            connect(a, b)
        }

        private fun connect(from: Node, to: Node) {
            for (node in nodes) node.link.value = ConnectionState()
            val session = UUID.randomUUID()
            fun ready(remote: Node) = ConnectionState(ConnectionPhase.APPROVED, PeerIdentity(remote.id, "Test peer"),
                messagingSession = session, transport = TransportKind.BLE, peerFingerprint = remote.credentials.card.pin,
                relaySupported = true)
            from.link.value = ready(to)
            to.link.value = ready(from)
        }

        suspend fun queue(): ChatMessage {
            a.dao.remember(Conversation(a.id.toString(), c.id.toString(), "Test peer"))
            a.dao.enqueue(a.id.toString(), c.id.toString(), "Encrypted test payload",
                SendTime(now, elapsed, 1), c.credentials.card.pin)
            return checkNotNull(a.dao.next(a.id.toString(), c.id.toString()).first())
        }

        suspend fun settle(vararg nodes: Node) = withTimeout(10_000) {
            while (nodes.any { it.relay.busy }) delay(25)
        }
    }
}
