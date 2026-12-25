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
import com.nodal.app.domain.connection.SessionTrust
import com.nodal.app.domain.connection.PeerTrustStore
import com.nodal.app.domain.model.DeviceIdentity
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.net.ssl.SSLContext

internal class SecureSessions(val context: (UUID) -> SSLContext, val trust: PeerTrustStore)

/** Foreground owner for exactly one logical Nodal connection. The coordinator remains the state authority. */
internal class BleConnectionFacade(
    private val scope: CoroutineScope,
    private val server: GattControlServerPort,
    private val client: GattControlClientPort,
    private val security: SecureSessions? = null,
    private val localIdentity: () -> DeviceIdentity?,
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
    private var wifiControl: ConnectionTransport? = null
    private var serverControl: TlsControlLink? = null
    private val revoking = mutableSetOf<UUID>()
    val usingWifiDirect get() = wifiLink != null

    private var wifiTarget: UUID? = null
    private var wifiManual = true
    var expectedIncomingPeer: UUID? = null

    fun requestWifi(target: UUID?, manual: Boolean = true, request: () -> Unit) {
        wifiTarget = target
        wifiManual = manual
        try { request() } finally { wifiTarget = null; wifiManual = true }
    }

    val wifiListener = object : WifiDirectRadio.Listener {
        override fun reserve(link: ConnectionTransport) = reserve(link, false)

        override fun reserve(link: ConnectionTransport, outgoing: Boolean): Boolean {
            if (state.value.phase !in idlePhases || state.value.finishing) return false
            wifiLink = link
            val target = wifiTarget ?: expectedIncomingPeer
            val control = secureLink(link, outgoing, target, wifiManual) ?: link
            wifiControl = control
            coordinator.connecting(control, target, TransportKind.WIFI_DIRECT, secure = security != null)
            return true
        }

        override fun ready(link: ConnectionTransport, outgoing: Boolean) {
            if (wifiLink !== link || state.value.phase != ConnectionPhase.CONNECTING) return
            val control = wifiControl ?: return
            if (control is TlsControlLink) { control.start(); return }
            coordinator.connected(control)
            if (outgoing) coordinator.requestConnection()
        }

        override fun frame(link: ConnectionTransport, frame: ByteArray) {
            if (wifiLink === link) wifiControl?.let { input(it, frame) }
        }

        override fun ended(link: ConnectionTransport, reason: String) {
            if (wifiLink !== link) return
            wifiLink = null
            val control = wifiControl
            wifiControl = null
            if (control == null || !coordinator.owns(control)) return
            if (state.value.finishing) coordinator.disconnected()
            else if (state.value.phase !in idlePhases) coordinator.failed(reason)
        }
    }

    private fun secureLink(wire: ConnectionTransport, outgoing: Boolean, target: UUID?, manual: Boolean): TlsControlLink? {
        val config = security ?: return null
        val localId = localIdentity()?.deviceId
        lateinit var secure: TlsControlLink
        secure = TlsControlLink(scope, wire, { config.context(checkNotNull(localId)) }, outgoing,
            authenticated = { peer ->
                if (coordinator.owns(secure)) {
                    val verified = SessionTrust(peer.id, peer.fingerprint, config.trust.read(peer.id), config.trust)
                    if (coordinator.owns(secure)) {
                        when {
                            peer.id in revoking || verified.keyConflict || localId == peer.id ||
                                (target != null && target != peer.id) ->
                                coordinator.failed("Peer identity or trusted key does not match. Review contact trust before retrying.")
                            outgoing && !manual && !verified.trusted ->
                                coordinator.failed("This peer needs fresh approval. Select the endpoint to request it.")
                            else -> {
                                coordinator.connected(secure, verified = verified)
                                if (outgoing) coordinator.requestConnection()
                            }
                        }
                    }
                }
            },
            receive = { if (coordinator.owns(secure)) coordinator.received(it) },
            failure = { if (coordinator.owns(secure)) coordinator.failed("Secure connection failed. Check that both devices support Nodal TLS.") },
        )
        return secure
    }

    private fun input(control: ConnectionTransport, frame: ByteArray) {
        if (!coordinator.owns(control)) return
        if (control is TlsControlLink) {
            if (!control.input(frame)) coordinator.failed("Unsupported or invalid secure connection data. Update both devices.")
        } else coordinator.received(frame)
    }

    suspend fun revokeTrust(peer: UUID) {
        val store = security?.trust ?: return
        if (!revoking.add(peer)) return
        try {
            if (coordinator.matchesAuthenticatedPeer(peer) || state.value.authentication ==
                com.nodal.app.domain.connection.SessionAuthentication.AUTHENTICATING) {
                coordinator.failed("Contact trust revoked locally")
            }
            store.revoke(peer)
        } finally {
            revoking.remove(peer)
        }
    }

    init {
        scope.launch { server.inboundFrames.collect { inbound ->
            if (usingWifiDirect) return@collect
            val phase = state.value.phase
            if (security != null) {
                if (inbound.peer == serverPeer) {
                    serverControl?.let { input(it, inbound.value) }
                } else if (serverPeer == null && phase in setOf(ConnectionPhase.CONNECTING, ConnectionPhase.OUTGOING_PENDING) &&
                    TlsCarrier.unwrap(inbound.value) != null) {
                    server.disconnectPeer(inbound.peer)
                    coordinator.failed("Both devices requested a connection. Retry from one device.")
                } else if (phase in idlePhases && !state.value.finishing) {
                    if (TlsCarrier.unwrap(inbound.value) == null) {
                        server.disconnectPeer(inbound.peer)
                        coordinator.failed("Peer does not support secure Nodal connections. Update both devices.")
                        return@collect
                    }
                    serverPeer = inbound.peer
                    val target = expectedIncomingPeer
                    val link = checkNotNull(secureLink(ServerTransport(inbound.peer), false, target, false))
                    serverControl = link
                    coordinator.connecting(link, target, TransportKind.BLE, secure = true)
                    link.start()
                    input(link, inbound.value)
                }
                return@collect
            }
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

    fun requestConnection(token: Long, target: UUID? = null, manual: Boolean = true) {
        if (state.value.phase !in idlePhases || state.value.finishing) return
        val current = generation.incrementAndGet()
        serverPeer = null
        collisionPending = false
        val wire = ClientTransport()
        val link = secureLink(wire, true, target, manual) ?: wire
        coordinator.connecting(link, target, TransportKind.BLE, secure = security != null)
        client.connect(token, object : AndroidGattControlClient.Listener {
            override fun ready() = dispatch {
                if (state.value.phase == ConnectionPhase.CONNECTING) {
                    if (link is TlsControlLink) link.start()
                    else {
                        coordinator.connected(link)
                        coordinator.requestConnection()
                    }
                }
            }
            override fun frame(bytes: ByteArray) = dispatch { input(link, bytes) }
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
            if (serverPeer == peer) {
                serverPeer = null
                serverControl = null
            }
            server.disconnectPeer(peer)
        }
    }
    private fun nextMessage(): Int = (++messageId and 0xffff)
}
