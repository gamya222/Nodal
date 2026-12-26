package com.nodal.app.data.connection

import com.nodal.app.domain.connection.ConnectionPhase
import com.nodal.app.domain.connection.ConnectionControlProtocol
import com.nodal.app.domain.connection.ConnectionTransport
import com.nodal.app.domain.messaging.MessageEnvelope
import com.nodal.app.domain.model.DeviceIdentity
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BleConnectionFacadeTest {
    private class WifiLink : ConnectionTransport {
        val sent = ArrayDeque<ByteArray>()
        var closed = false
        override fun send(frame: ByteArray) = true.also { sent.addLast(frame) }
        override fun close() { closed = true }
    }

    @Test fun wifiApprovalGatesBidirectionalMessagesAndAcknowledgements() = runTest {
        val a = identity()
        val b = identity().copy(username = "Remote")
        val sender = BleConnectionFacade(backgroundScope, Server(), Client()) { a }
        val receiver = BleConnectionFacade(backgroundScope, Server(), Client()) { b }
        val outgoing = WifiLink()
        val incoming = WifiLink()
        val message = MessageEnvelope(UUID.randomUUID(), a.deviceId, b.deviceId, 0L, "Hello")
        assertTrue(sender.wifiListener.reserve(outgoing))
        assertTrue(receiver.wifiListener.reserve(incoming))
        assertTrue(outgoing.sent.isEmpty())
        assertFalse(sender.transmit(UUID.randomUUID(), message) {})
        receiver.wifiListener.ready(incoming, false)
        sender.wifiListener.ready(outgoing, true)
        fun drain() {
            while (outgoing.sent.isNotEmpty() || incoming.sent.isNotEmpty()) {
                while (outgoing.sent.isNotEmpty()) receiver.wifiListener.frame(incoming, outgoing.sent.removeFirst())
                while (incoming.sent.isNotEmpty()) sender.wifiListener.frame(outgoing, incoming.sent.removeFirst())
            }
        }
        drain()
        assertEquals(ConnectionPhase.INCOMING_PENDING, receiver.state.value.phase)
        assertEquals(ConnectionPhase.OUTGOING_PENDING, sender.state.value.phase)
        receiver.accept()
        drain()
        val session = checkNotNull(sender.state.value.messagingSession)
        assertEquals(session, receiver.state.value.messagingSession)
        val delivered = mutableListOf<MessageEnvelope>()
        receiver.messagingReceiver { id, envelope ->
            delivered += envelope
            assertTrue(receiver.transmit(id, message.copy(sender = b.deviceId, recipient = a.deviceId, text = null)) {})
        }
        sender.messagingReceiver { _, envelope -> delivered += envelope }
        assertTrue(sender.transmit(session, message) {})
        drain()
        assertEquals(listOf(message, message.copy(sender = b.deviceId, recipient = a.deviceId, text = null)), delivered)
        sender.disconnect()
        drain()
        assertTrue(outgoing.closed)
        receiver.wifiListener.ended(incoming, "Remote closed")
        assertTrue(incoming.closed)
        assertEquals(ConnectionPhase.DISCONNECTED, receiver.state.value.phase)
    }

    @Test fun wifiLossReleasesReservationAndIgnoresSupersededCallbacks() = runTest {
        val facade = BleConnectionFacade(backgroundScope, Server(), Client()) { identity() }
        val old = WifiLink()
        val next = WifiLink()
        assertTrue(facade.wifiListener.reserve(old))
        assertFalse(facade.wifiListener.reserve(next))
        facade.wifiListener.ended(old, "Wi-Fi disabled")
        assertTrue(old.closed)
        assertEquals(ConnectionPhase.FAILED, facade.state.value.phase)
        assertTrue(facade.wifiListener.reserve(next))
        facade.wifiListener.ready(old, true)
        facade.wifiListener.ended(old, "Late callback")
        assertTrue(next.sent.isEmpty())
        assertEquals(ConnectionPhase.CONNECTING, facade.state.value.phase)
        facade.cancel()
        assertTrue(next.closed)
    }
    private class Client : GattControlClientPort {
        lateinit var listener: AndroidGattControlClient.Listener; var closed = 0; val sent = mutableListOf<ByteArray>()
        override fun connect(token: Long, listener: AndroidGattControlClient.Listener) { this.listener = listener }
        override fun send(fragment: ByteArray) = true.also { sent += fragment }
        override fun close() { closed++ }
    }
    private class Server : GattControlServerPort {
        val peers = MutableSharedFlow<String>(extraBufferCapacity = 2); val frames = MutableSharedFlow<ServerInbound>(extraBufferCapacity = 2); var sent = 0
        var completion: ((Boolean) -> Unit)? = null
        override val connectedPeers = peers; override val inboundFrames = frames
        override fun transmit(peer: String, fragments: List<ByteArray>, finished: (Boolean) -> Unit) = true.also { sent += fragments.size; completion = finished }
    }
    private fun identity() = DeviceIdentity(UUID.randomUUID(), "Local", Instant.EPOCH)

    @Test fun incomingPeerOwnsControlTransportUntilDisconnect() = runTest {
        val server = Server(); val client = Client(); val facade = BleConnectionFacade(backgroundScope, server, client) { identity() }
        runCurrent()
        server.peers.emit("peer-a")
        runCurrent()
        assertEquals(ConnectionPhase.DISCONNECTED, facade.state.value.phase)
        val request = ConnectionControlProtocol.encode(
            ConnectionControlProtocol.Frame(ConnectionControlProtocol.Type.REQUEST, UUID.randomUUID(), 4, "Peer".toByteArray()),
        )
        server.frames.emit(ServerInbound("peer-a", request))
        runCurrent()
        assertEquals(ConnectionPhase.INCOMING_PENDING, facade.state.value.phase)
        server.peers.emit("peer-b")
        server.frames.emit(ServerInbound("peer-b", request))
        runCurrent()
        assertEquals(ConnectionPhase.INCOMING_PENDING, facade.state.value.phase)
        facade.unavailable("Bluetooth unavailable"); assertEquals(ConnectionPhase.FAILED, facade.state.value.phase); assertTrue(client.closed > 0)
    }
    @Test fun outgoingWaitsForReadyAndStaleCallbacksAreIgnored() = runTest {
        val server = Server(); val client = Client(); val facade = BleConnectionFacade(backgroundScope, server, client) { identity() }
        facade.requestConnection(1); val stale = client.listener; facade.unavailable("Bluetooth unavailable"); facade.requestConnection(2); stale.ready(); runCurrent(); assertEquals(ConnectionPhase.CONNECTING, facade.state.value.phase)
        client.listener.ready(); runCurrent(); assertEquals(ConnectionPhase.OUTGOING_PENDING, facade.state.value.phase)
    }
    @Test fun serverCallbackForOutgoingLinkDoesNotClaimTheConnection() = runTest {
        val server = Server()
        val client = Client()
        val facade = BleConnectionFacade(backgroundScope, server, client) { identity() }
        runCurrent()
        facade.requestConnection(1)
        server.peers.emit("same-physical-link")
        runCurrent()
        assertEquals(ConnectionPhase.CONNECTING, facade.state.value.phase)
        client.listener.ready()
        runCurrent()
        assertEquals(ConnectionPhase.OUTGOING_PENDING, facade.state.value.phase)
        assertEquals(0, client.closed)
        assertTrue(client.sent.isNotEmpty())
    }

    @Test fun collisionNotifiesOtherRequesterBeforeClosingTheLocalLink() = runTest {
        val server = Server()
        val client = Client()
        val facade = BleConnectionFacade(backgroundScope, server, client) { identity() }
        runCurrent()
        facade.requestConnection(1)
        client.listener.ready()
        runCurrent()
        server.frames.emit(ServerInbound("peer", ConnectionControlProtocol.encode(
            ConnectionControlProtocol.Frame(ConnectionControlProtocol.Type.REQUEST, UUID.randomUUID(), 4, "Peer".toByteArray()),
        )))
        runCurrent()
        assertTrue(server.sent > 0)
        assertEquals(ConnectionPhase.OUTGOING_PENDING, facade.state.value.phase)
        assertEquals(0, client.closed)
        checkNotNull(server.completion)(true)
        runCurrent()
        assertEquals(ConnectionPhase.FAILED, facade.state.value.phase)
        assertEquals(1, client.closed)
    }

    @Test fun cancellationAndForegroundLossCleanUpClient() = runTest {
        val server = Server(); val client = Client(); val facade = BleConnectionFacade(backgroundScope, server, client) { identity() }
        facade.requestConnection(1); client.listener.ready(); runCurrent(); facade.cancel(); runCurrent(); assertEquals(ConnectionPhase.DISCONNECTED, facade.state.value.phase)
        facade.unavailable("Bluetooth unavailable"); assertEquals(ConnectionPhase.FAILED, facade.state.value.phase); assertTrue(client.closed >= 2)
    }

    @Test fun foregroundStopRejectsLateInboundAndAllowsNewRequestsAfterResume() = runTest {
        val server = Server()
        val client = Client()
        val facade = BleConnectionFacade(backgroundScope, server, client) { identity() }
        val request = ConnectionControlProtocol.encode(
            ConnectionControlProtocol.Frame(ConnectionControlProtocol.Type.REQUEST, UUID.randomUUID(), 4, "Peer".encodeToByteArray()),
        )
        runCurrent()
        facade.setForeground(false)
        server.frames.emit(ServerInbound("late", request))
        runCurrent()
        assertEquals(ConnectionPhase.DISCONNECTED, facade.state.value.phase)
        assertFalse(facade.wifiListener.reserve(WifiLink()))
        facade.setForeground(true)
        server.frames.emit(ServerInbound("current", request))
        runCurrent()
        assertEquals(ConnectionPhase.INCOMING_PENDING, facade.state.value.phase)
    }
}
