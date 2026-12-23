package com.nodal.app.data.connection

import com.nodal.app.domain.connection.ConnectionPhase
import com.nodal.app.domain.model.DeviceIdentity
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BleConnectionFacadeTest {
    private class Client : GattControlClientPort {
        lateinit var listener: AndroidGattControlClient.Listener; var closed = 0; val sent = mutableListOf<ByteArray>()
        override fun connect(token: Long, listener: AndroidGattControlClient.Listener) { this.listener = listener }
        override fun send(fragment: ByteArray) = true.also { sent += fragment }
        override fun close() { closed++ }
    }
    private class Server : GattControlServerPort {
        val peers = MutableSharedFlow<String>(extraBufferCapacity = 2); val frames = MutableSharedFlow<ServerInbound>(extraBufferCapacity = 2); var sent = 0
        override val connectedPeers = peers; override val inboundFrames = frames
        override fun transmit(peer: String, fragments: List<ByteArray>, finished: (Boolean) -> Unit) = true.also { sent += fragments.size }
    }
    private fun identity() = DeviceIdentity(UUID.randomUUID(), "Local", Instant.EPOCH)

    @Test fun incomingPeerOwnsControlTransportUntilDisconnect() = runTest {
        val server = Server(); val client = Client(); val facade = BleConnectionFacade(backgroundScope, server, client) { identity() }
        runCurrent()
        server.peers.emit("peer-a"); runCurrent(); assertEquals(ConnectionPhase.PREPARING, facade.state.value.phase)
        server.peers.emit("peer-b"); runCurrent(); assertEquals(ConnectionPhase.PREPARING, facade.state.value.phase)
        facade.disconnect(); assertEquals(ConnectionPhase.DISCONNECTED, facade.state.value.phase); assertTrue(client.closed > 0)
    }
    @Test fun outgoingWaitsForReadyAndStaleCallbacksAreIgnored() = runTest {
        val server = Server(); val client = Client(); val facade = BleConnectionFacade(backgroundScope, server, client) { identity() }
        facade.requestConnection(1); val stale = client.listener; facade.requestConnection(2); stale.ready(); runCurrent(); assertEquals(ConnectionPhase.DISCONNECTED, facade.state.value.phase)
        client.listener.ready(); runCurrent(); assertEquals(ConnectionPhase.OUTGOING_PENDING, facade.state.value.phase)
    }
    @Test fun cancellationAndForegroundLossCleanUpClient() = runTest {
        val server = Server(); val client = Client(); val facade = BleConnectionFacade(backgroundScope, server, client) { identity() }
        facade.requestConnection(1); client.listener.ready(); runCurrent(); facade.cancel(); assertEquals(ConnectionPhase.DISCONNECTED, facade.state.value.phase)
        facade.unavailable("Bluetooth unavailable"); assertEquals(ConnectionPhase.FAILED, facade.state.value.phase); assertTrue(client.closed >= 2)
    }
}
