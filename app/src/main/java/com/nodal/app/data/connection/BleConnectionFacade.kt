package com.nodal.app.data.connection

import com.nodal.app.domain.connection.ConnectionCoordinator
import com.nodal.app.domain.connection.ConnectionState
import com.nodal.app.domain.connection.ConnectionTransport
import com.nodal.app.domain.connection.ControlFragments
import com.nodal.app.domain.model.DeviceIdentity
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Foreground owner for exactly one logical Nodal connection. The coordinator remains the state authority. */
internal class BleConnectionFacade(
    private val scope: CoroutineScope,
    private val server: GattControlServerPort,
    private val client: GattControlClientPort,
    localIdentity: () -> DeviceIdentity?,
) {
    private val coordinator = ConnectionCoordinator(scope, localIdentity)
    val state: StateFlow<ConnectionState> = coordinator.state
    private val generation = AtomicInteger()
    private var serverPeer: String? = null
    private var messageId = 0

    init {
        scope.launch { server.connectedPeers.collect { peer ->
            if (state.value.phase.name == "DISCONNECTED" || state.value.phase.name == "PREPARING") {
                serverPeer = peer
                coordinator.connected(ServerTransport(peer))
            }
        } }
        scope.launch { server.inboundFrames.collect { inbound ->
            if (inbound.peer == serverPeer) coordinator.received(inbound.value)
        } }
    }

    fun requestConnection(token: Long) {
        val current = generation.incrementAndGet()
        client.connect(token, object : AndroidGattControlClient.Listener {
            override fun ready() { if (current == generation.get()) { coordinator.connected(ClientTransport()); coordinator.requestConnection() } }
            override fun frame(bytes: ByteArray) { if (current == generation.get()) coordinator.received(bytes) }
            override fun failed(reason: String) { if (current == generation.get()) coordinator.failed(reason) }
            override fun disconnected() { if (current == generation.get()) coordinator.disconnected() }
        })
    }
    fun accept() = coordinator.accept()
    fun reject() = coordinator.reject()
    fun cancel() { generation.incrementAndGet(); coordinator.cancel(); client.close() }
    fun disconnect() { generation.incrementAndGet(); coordinator.disconnected(); client.close(); serverPeer = null }
    fun unavailable(reason: String) { generation.incrementAndGet(); coordinator.failed(reason); client.close(); serverPeer = null }

    private inner class ClientTransport : ConnectionTransport {
        override fun send(frame: ByteArray): Boolean = ControlFragments.split(frame, 20, nextMessage()).all(client::send)
        override fun close() = client.close()
    }
    private inner class ServerTransport(private val peer: String) : ConnectionTransport {
        override fun send(frame: ByteArray): Boolean = server.transmit(peer, ControlFragments.split(frame, 20, nextMessage())) { success ->
            if (!success && serverPeer == peer) coordinator.failed("Control notification failed")
        }
        override fun close() { /* The shared server remains available for a later incoming connection. */ }
    }
    private fun nextMessage(): Int = (++messageId and 0xffff)
}
