package com.nodal.app.domain.connection

import com.nodal.app.domain.model.DeviceIdentity
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionCoordinatorTest {
    private class Link : ConnectionTransport {
        val sent = mutableListOf<ByteArray>(); var closed = false
        override fun send(frame: ByteArray) = !closed.also { if (!closed) sent += frame }
        override fun close() { closed = true }
    }
    private val identity = DeviceIdentity(UUID.randomUUID(), "Nodal", Instant.EPOCH)

    @Test fun outgoingRequestWaitsForAcceptanceAndCancellationCleansUp() = runTest {
        val coordinator = ConnectionCoordinator(backgroundScope) { identity }
        val link = Link(); coordinator.connected(link); coordinator.requestConnection()
        assertEquals(ConnectionPhase.OUTGOING_PENDING, coordinator.state.value.phase)
        assertEquals(ConnectionControlProtocol.Type.REQUEST, ConnectionControlProtocol.decode(link.sent.single())!!.type)
        coordinator.cancel()
        assertEquals(ConnectionPhase.DISCONNECTED, coordinator.state.value.phase); assertTrue(link.closed)
    }
    @Test fun rejectionPublishesImmediatelyAndWaitsForTransmissionBeforeClosing() = runTest {
        var completed: ((Boolean) -> Unit)? = null
        var closed = false
        val link = object : ConnectionTransport {
            override fun send(frame: ByteArray) = error("Expected only terminal transmission")
            override fun sendTerminal(frame: ByteArray, finished: (Boolean) -> Unit): Boolean {
                assertEquals(ConnectionControlProtocol.Type.REJECT, ConnectionControlProtocol.decode(frame)?.type)
                completed = finished
                return true
            }
            override fun close() { closed = true }
        }
        val coordinator = ConnectionCoordinator(backgroundScope) { identity }
        coordinator.connected(link)
        coordinator.received(ConnectionControlProtocol.encode(
            ConnectionControlProtocol.Frame(ConnectionControlProtocol.Type.REQUEST, UUID.randomUUID(), 4, "Peer".toByteArray()),
        ))
        coordinator.reject()
        coordinator.accept()
        coordinator.reject()
        assertEquals(ConnectionPhase.REJECTED, coordinator.state.value.phase)
        assertTrue(coordinator.state.value.finishing)
        assertEquals(false, closed)
        checkNotNull(completed)(true)
        assertTrue(closed)
        assertEquals(false, coordinator.state.value.finishing)
    }

    @Test fun staleSessionFrameIsIgnored() = runTest {
        val coordinator = ConnectionCoordinator(backgroundScope) { identity }
        val link = Link(); coordinator.connected(link); coordinator.requestConnection()
        coordinator.received(ConnectionControlProtocol.encode(ConnectionControlProtocol.Frame(ConnectionControlProtocol.Type.ACCEPT, UUID.randomUUID(), 1)))
        assertEquals(ConnectionPhase.OUTGOING_PENDING, coordinator.state.value.phase)
    }
    @Test fun rejectionLeavesLogicalSessionRejected() = runTest {
        val coordinator = ConnectionCoordinator(backgroundScope) { identity }; val link = Link(); coordinator.connected(link); coordinator.requestConnection()
        val request = ConnectionControlProtocol.decode(link.sent.single())!!
        coordinator.received(ConnectionControlProtocol.encode(ConnectionControlProtocol.Frame(ConnectionControlProtocol.Type.REJECT, request.sessionId, request.requestId)))
        assertEquals(ConnectionPhase.REJECTED, coordinator.state.value.phase)
    }
    @Test fun messagingRequiresNegotiationApprovalAndMatchingSessionAndEndpoints() = runTest {
        val coordinator = ConnectionCoordinator(backgroundScope) { identity }
        val link = Link()
        coordinator.connected(link)
        coordinator.requestConnection()
        val request = ConnectionControlProtocol.decode(link.sent.single())!!
        val peer = UUID.randomUUID()
        val payload = com.nodal.app.domain.messaging.MessageEnvelope(UUID.randomUUID(), peer, identity.deviceId, 1, "sample")
        fun inject(type: ConnectionControlProtocol.Type, data: ByteArray) {
            coordinator.received(ConnectionControlProtocol.encode(request.copy(type = type, payload = data)))
        }
        var accepted = 0
        coordinator.onMessage = { _, _ -> accepted++ }
        inject(ConnectionControlProtocol.Type.TEXT_MESSAGE, payload.encode())
        assertEquals(0, accepted)
        inject(ConnectionControlProtocol.Type.ACCEPT, byteArrayOf())
        inject(ConnectionControlProtocol.Type.IDENTITY, "$peer|Peer".encodeToByteArray())
        inject(ConnectionControlProtocol.Type.TEXT_MESSAGE, payload.encode())
        assertEquals(0, accepted)
        inject(ConnectionControlProtocol.Type.COMPLETE, byteArrayOf(1))
        inject(ConnectionControlProtocol.Type.TEXT_MESSAGE, payload.copy(recipient = UUID.randomUUID()).encode())
        inject(ConnectionControlProtocol.Type.TEXT_MESSAGE, payload.copy(sender = UUID.randomUUID()).encode())
        coordinator.received(ConnectionControlProtocol.encode(request.copy(sessionId = UUID.randomUUID(),
            type = ConnectionControlProtocol.Type.TEXT_MESSAGE, payload = payload.encode())))
        assertEquals(0, accepted)
        inject(ConnectionControlProtocol.Type.TEXT_MESSAGE, payload.encode())
        assertEquals(1, accepted)
        coordinator.disconnect()
        inject(ConnectionControlProtocol.Type.TEXT_MESSAGE, payload.encode())
        assertEquals(1, accepted)
    }

    @Test fun oldTransportIsReleasedBeforeTerminalStateAllowsReplacement() = runTest {
        val coordinator = ConnectionCoordinator(backgroundScope) { identity }
        var phaseDuringRelease: ConnectionPhase? = null
        val old = object : ConnectionTransport {
            override fun send(frame: ByteArray) = true
            override fun close() {
                assertFalse(coordinator.owns(this))
                phaseDuringRelease = coordinator.state.value.phase
            }
        }
        coordinator.connecting(old, transportKind = TransportKind.WIFI_DIRECT)
        coordinator.failed("old link lost")
        assertEquals(ConnectionPhase.CONNECTING, phaseDuringRelease)
        assertEquals(ConnectionPhase.FAILED, coordinator.state.value.phase)
    }

    @Test fun replacementRequiresFreshApprovalAndCannotTakeTheWrongPeerQueue() = runTest {
        val coordinator = ConnectionCoordinator(backgroundScope) { identity }
        val expected = UUID.randomUUID()
        val replacement = Link()
        coordinator.connecting(replacement, expected, TransportKind.WIFI_DIRECT)
        coordinator.connected(replacement)
        coordinator.requestConnection()
        val request = ConnectionControlProtocol.decode(replacement.sent.single())!!
        val text = com.nodal.app.domain.messaging.MessageEnvelope(UUID.randomUUID(), identity.deviceId, expected, 1, "sample")
        assertFalse(coordinator.transmitMessage(request.sessionId, text) {})
        fun frame(type: ConnectionControlProtocol.Type, payload: ByteArray) =
            ConnectionControlProtocol.encode(request.copy(type = type, payload = payload))
        coordinator.received(frame(ConnectionControlProtocol.Type.ACCEPT, byteArrayOf()))
        coordinator.received(frame(ConnectionControlProtocol.Type.IDENTITY, "${UUID.randomUUID()}|Peer".encodeToByteArray()))
        coordinator.received(frame(ConnectionControlProtocol.Type.COMPLETE, byteArrayOf(1)))
        assertEquals(ConnectionPhase.FAILED, coordinator.state.value.phase)
        assertTrue(replacement.closed)
        assertNull(coordinator.state.value.messagingSession)
        assertFalse(coordinator.transmitMessage(request.sessionId, text) {})
    }

    @Test fun incomingRequestRequiresExplicitAcceptance() = runTest {
        val coordinator = ConnectionCoordinator(backgroundScope) { identity }; val link = Link(); coordinator.connected(link)
        val session = UUID.randomUUID(); coordinator.received(ConnectionControlProtocol.encode(ConnectionControlProtocol.Frame(ConnectionControlProtocol.Type.REQUEST, session, 4, "Peer".toByteArray())))
        assertEquals(ConnectionPhase.INCOMING_PENDING, coordinator.state.value.phase)
        coordinator.reject(); assertEquals(ConnectionPhase.REJECTED, coordinator.state.value.phase)
    }
    @Test fun acceptanceAndIdentityCompletionAreRequiredBeforeApproval() = runTest {
        val coordinator = ConnectionCoordinator(backgroundScope) { identity }; val link = Link(); coordinator.connected(link); coordinator.requestConnection()
        val request = ConnectionControlProtocol.decode(link.sent.single())!!
        coordinator.received(ConnectionControlProtocol.encode(ConnectionControlProtocol.Frame(ConnectionControlProtocol.Type.ACCEPT, request.sessionId, request.requestId)))
        assertEquals(ConnectionPhase.EXCHANGING_IDENTITY, coordinator.state.value.phase)
        val peer = UUID.randomUUID()
        coordinator.received(ConnectionControlProtocol.encode(ConnectionControlProtocol.Frame(ConnectionControlProtocol.Type.IDENTITY, request.sessionId, request.requestId, "$peer|Peer".toByteArray())))
        assertEquals(ConnectionPhase.EXCHANGING_IDENTITY, coordinator.state.value.phase)
        coordinator.received(ConnectionControlProtocol.encode(ConnectionControlProtocol.Frame(ConnectionControlProtocol.Type.COMPLETE, request.sessionId, request.requestId)))
        assertEquals(ConnectionPhase.APPROVED, coordinator.state.value.phase)
        assertEquals("Peer", coordinator.state.value.peer?.username)
    }
}
