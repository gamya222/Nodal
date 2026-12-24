package com.nodal.app.data.connection

import com.nodal.app.domain.messaging.MessageEnvelope
import java.util.UUID
import com.nodal.app.domain.connection.ConnectionCoordinator
import com.nodal.app.domain.connection.ConnectionControlProtocol
import com.nodal.app.domain.connection.ConnectionPhase
import com.nodal.app.domain.connection.ConnectionState
import com.nodal.app.domain.connection.TransportKind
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
    fun messagingReceiver(receiver: (UUID, MessageEnvelope) -> Unit) { coordinator.onMessage = receiver }
    fun transmit(session: UUID, envelope: MessageEnvelope, completed: (Boolean) -> Unit) =
        coordinator.transmitMessage(session, envelope, completed)

    fun messageWriteTimedOut(session: UUID) {
        if (state.value.messagingSession == session) coordinator.failed("Message transmission timed out. Reconnect to retry.")
    }
    private val generation = AtomicInteger()
    private var serverPeer: String? = null
    private var messageId = 0
    private var collisionPending = false
    private val idlePhases = setOf(ConnectionPhase.DISCONNECTED, ConnectionPhase.REJECTED, ConnectionPhase.FAILED)
    private var wifiLink: ConnectionTransport? = null
    val usingWifiDirect get() = wifiLink != null

    private var wifiTarget: UUID? = null
    var expectedIncomingPeer: UUID? = null

    fun requestWifi(target: UUID?, request: () -> Unit) {
        wifiTarget = target
        try { request() } finally { wifiTarget = null }
    }

    val wifiListener = object : WifiDirectRadio.Listener {
        override fun reserve(link: ConnectionTransport): Boolean {
            if (state.value.phase !in idlePhases || state.value.finishing) return false
            wifiLink = link
            coordinator.connecting(link, wifiTarget ?: expectedIncomingPeer, TransportKind.WIFI_DIRECT)
            return true
        }

        override fun ready(link: ConnectionTransport, outgoing: Boolean) {
            if (wifiLink !== link || state.value.phase != ConnectionPhase.CONNECTING) return
            coordinator.connected(link)
            if (outgoing) coordinator.requestConnection()
        }

        override fun frame(link: ConnectionTransport, frame: ByteArray) {
            if (wifiLink === link) coordinator.received(frame)
        }

        override fun ended(link: ConnectionTransport, reason: String) {
            if (wifiLink !== link) return
            wifiLink = null
            if (!coordinator.owns(link)) return
            if (state.value.finishing) coordinator.disconnected()
            else if (state.value.phase !in idlePhases) coordinator.failed(reason)
        }
    }

    init {
        scope.launch { server.inboundFrames.collect { inbound ->
            if (usingWifiDirect) return@collect
            val phase = state.value.phase
            val frame = ConnectionControlProtocol.decode(inbound.value)
            if (frame?.type == ConnectionControlProtocol.Type.REQUEST &&
                phase in setOf(ConnectionPhase.CONNECTING, ConnectionPhase.OUTGOING_PENDING)) {
                rejectCollision(inbound.peer, frame)
            } else if (inbound.peer == serverPeer) {
                coordinator.received(inbound.value)
            } else if (frame?.type == ConnectionControlProtocol.Type.REQUEST &&
                phase in idlePhases && !state.value.finishing) {
                serverPeer = inbound.peer
                coordinator.connected(ServerTransport(inbound.peer), TransportKind.BLE, expectedIncomingPeer)
                coordinator.received(inbound.value)
            }
        } }
        scope.launch { server.disconnectedPeers.collect { peer ->
            if (peer == serverPeer) coordinator.disconnected()
        } }
    }

    private fun rejectCollision(peer: String, request: ConnectionControlProtocol.Frame) {
        if (collisionPending) return
        collisionPending = true
        val current = generation.get()
        val reply = ConnectionControlProtocol.encode(request.copy(
            type = ConnectionControlProtocol.Type.REJECT, payload = byteArrayOf(),
        ))
        fun finish() {
            if (generation.get() != current) return
            collisionPending = false
            coordinator.failed("Both devices requested a connection. Retry from one device.")
            server.disconnectPeer(peer)
        }
        val queued = server.transmit(peer, ControlFragments.split(reply, 20, nextMessage())) {
            scope.launch { finish() }
        }
        if (!queued) finish()
    }

    fun requestConnection(token: Long, target: UUID? = null) {
        if (state.value.phase !in idlePhases || state.value.finishing) return
        val current = generation.incrementAndGet()
        serverPeer = null
        collisionPending = false
        val link = ClientTransport()
        coordinator.connecting(link, target, TransportKind.BLE)
        client.connect(token, object : AndroidGattControlClient.Listener {
            override fun ready() = dispatch {
                if (state.value.phase == ConnectionPhase.CONNECTING) {
                    coordinator.connected(link)
                    coordinator.requestConnection()
                }
            }
            override fun frame(bytes: ByteArray) = dispatch { coordinator.received(bytes) }
            override fun failed(reason: String) = dispatch { coordinator.failed(reason) }
            override fun disconnected() = dispatch { coordinator.disconnected() }

            private fun dispatch(action: () -> Unit) {
                scope.launch { if (current == generation.get()) action() }
            }
        })
    }
    fun accept() = coordinator.accept()
    fun reject() = coordinator.reject()
    fun cancel() {
        if (state.value.phase in setOf(ConnectionPhase.CONNECTING, ConnectionPhase.PREPARING)) {
            coordinator.failed("Connection cancelled")
        } else coordinator.cancel()
    }
    fun disconnect() = coordinator.disconnect()
    fun unavailable(reason: String) { generation.incrementAndGet(); coordinator.failed(reason); client.close(); serverPeer = null }

    private inner class ClientTransport : ConnectionTransport {
        override fun send(frame: ByteArray): Boolean = ControlFragments.split(frame, 20, nextMessage()).all(client::send)
        override fun sendTerminal(frame: ByteArray, finished: (Boolean) -> Unit): Boolean {
            val fragments = ControlFragments.split(frame, 20, nextMessage())
            return fragments.dropLast(1).all(client::send) &&
                client.sendTerminal(fragments.last()) { success -> scope.launch { finished(success) } }
        }
        override fun close() {
            generation.incrementAndGet()
            client.close()
        }
    }
    private inner class ServerTransport(private val peer: String) : ConnectionTransport {
        override fun send(frame: ByteArray): Boolean = server.transmit(peer, ControlFragments.split(frame, 20, nextMessage())) { success ->
            if (!success && serverPeer == peer) coordinator.failed("Control notification failed")
        }
        override fun sendTerminal(frame: ByteArray, finished: (Boolean) -> Unit): Boolean =
            server.transmit(peer, ControlFragments.split(frame, 20, nextMessage()), finished)
        override fun close() {
            if (serverPeer == peer) serverPeer = null
            server.disconnectPeer(peer)
        }
    }
    private fun nextMessage(): Int = (++messageId and 0xffff)
}
