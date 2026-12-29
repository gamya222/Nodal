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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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
    fun attachmentReceiver(receiver: (UUID, com.nodal.app.domain.messaging.AttachmentFrame) -> Unit) { coordinator.onAttachment = receiver }
    fun transmitAttachment(session: UUID, frame: com.nodal.app.domain.messaging.AttachmentFrame, done: (Boolean) -> Unit) =
        coordinator.transmitAttachment(session, frame, done)
    fun relayReceiver(receiver: (UUID, ByteArray) -> Unit) { coordinator.onRelay = receiver }
    fun transmitRelay(session: UUID, payload: ByteArray, complete: (Boolean) -> Unit) =
        coordinator.transmitRelay(session, payload, complete)
    fun syncProfile() = coordinator.syncProfile()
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
    private var wifiReady = false
    private var serverControl: TlsControlLink? = null
    private val revoking = mutableSetOf<UUID>()
    private var foreground = true
    val usingWifiDirect get() = wifiLink != null

    private var wifiTarget: UUID? = null
    private var wifiManual = true
    var expectedIncomingPeer: UUID? = null
    var prepareIncomingWifiSwitch: (UUID) -> Boolean = { false }
    var enableIncomingWifiSwitch: (UUID) -> Boolean = { false }
    var wifiSwitchFailed: (UUID, String) -> Unit = { _, _ -> }
    var wifiSwitchTrace: (String) -> Unit = {}

    private class WifiSwitch(val peer: UUID, val ticket: UUID, val outgoing: Boolean) {
        val response = CompletableDeferred<Boolean>()
        var prepared = false
        var deadline: Job? = null
        var link: ConnectionTransport? = null
    }

    private var wifiSwitch: WifiSwitch? = null
    val switchingWifi get() = wifiSwitch != null

    suspend fun prepareWifiSwitch(peer: UUID): Boolean {
        if (!foreground || wifiSwitch != null) return false
        val change = WifiSwitch(peer, UUID.randomUUID(), outgoing = true)
        reserveWifiSwitch(change)
        wifiSwitchTrace("Preparing replacement over authenticated BLE")
        var prepared = false
        try {
            prepared = coordinator.prepareWifiSwitch(peer, change.ticket) &&
                withTimeoutOrNull(8_000) { change.response.await() } == true && wifiSwitch === change
            return prepared
        } finally {
            if (!prepared) finishWifiSwitch(change, "Peer did not prepare Wi-Fi Direct. Keep discovery open on both devices and retry.")
        }
    }

    fun cancelWifiSwitch(reason: String) {
        wifiSwitch?.let { finishWifiSwitch(it, reason) }
    }

    private fun reserveWifiSwitch(change: WifiSwitch) {
        wifiSwitch = change
        change.deadline = scope.launch {
            delay(45_000)
            val reason = "Wi-Fi Direct switch timed out. Messages remain queued."
            if (wifiSwitch === change) {
                if (change.link === wifiLink && change.link != null) coordinator.failed(reason)
                finishWifiSwitch(change, reason)
            }
        }
    }

    private fun finishWifiSwitch(change: WifiSwitch, error: String? = null) {
        if (wifiSwitch !== change) return
        wifiSwitch = null
        change.deadline?.cancel()
        change.response.complete(false)
        wifiSwitchTrace(if (error == null) "Released switch reservation" else "Switch failed: $error")
        if (error != null && foreground) wifiSwitchFailed(change.peer, error)
    }

    fun setForeground(active: Boolean) {
        if (foreground == active) return
        foreground = active
        if (!active) wifiSwitch?.let { finishWifiSwitch(it) }
        if (!active && (state.value.phase !in idlePhases || state.value.finishing)) {
            unavailable("Connection ended because Nodal left the foreground")
        }
    }

    fun allowNewContacts(allowed: Boolean) = coordinator.allowNewContacts(allowed)

    fun requestWifi(target: UUID?, manual: Boolean = true, request: () -> Unit) {
        wifiTarget = target
        wifiManual = manual
        try { request() } finally { wifiTarget = null; wifiManual = true }
    }

    val wifiListener = object : WifiDirectRadio.Listener {
        override fun reserve(link: ConnectionTransport) = reserve(link, false)

        override fun reserve(link: ConnectionTransport, outgoing: Boolean) = reserve(link, outgoing, null)

        override fun reservePrepared(link: ConnectionTransport, ticket: UUID) = reserve(link, false, ticket)

        private fun reserve(link: ConnectionTransport, outgoing: Boolean, ticket: UUID?): Boolean {
            if (!foreground || wifiLink != null) return false
            val change = wifiSwitch
            if (!outgoing && ticket != change?.ticket) return false
            if (change != null && (change.outgoing != outgoing || !change.prepared ||
                    outgoing && wifiTarget != change.peer)) return false
            if (state.value.phase !in idlePhases || state.value.finishing) {
                // The peer may still be waiting for Android's old BLE disconnect callback.
                if (change == null || outgoing || !coordinator.releaseBleForWifiSwitch(change.peer)) return false
                wifiSwitchTrace("Released receiving BLE owner before reserving Wi-Fi Direct")
            }
            wifiLink = link
            wifiReady = false
            change?.link = link
            if (change != null) wifiSwitchTrace("Reserved Wi-Fi Direct replacement; outgoing=$outgoing")
            val target = change?.peer ?: wifiTarget ?: expectedIncomingPeer
            val control = secureLink(link, outgoing, target, wifiManual, change?.ticket) ?: link
            wifiControl = control
            coordinator.connecting(control, target, TransportKind.WIFI_DIRECT, secure = security != null)
            return true
        }

        override fun ready(link: ConnectionTransport, outgoing: Boolean) {
            if (wifiLink !== link || wifiReady || state.value.phase != ConnectionPhase.CONNECTING) return
            val control = wifiControl ?: return
            if (!coordinator.owns(control)) return
            wifiReady = true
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
            wifiReady = false
            val control = wifiControl
            wifiControl = null
            wifiSwitch?.takeIf { it.link === link }?.let { finishWifiSwitch(it, reason) }
            if (control == null || !coordinator.owns(control)) return
            if (state.value.finishing) coordinator.disconnected()
            else if (state.value.phase !in idlePhases) coordinator.failed(reason)
        }

        override fun discoveryEnded(reason: String, ticket: UUID?) {
            wifiSwitch?.takeIf { !it.outgoing && it.link == null && it.ticket == ticket }?.let { finishWifiSwitch(it, reason) }
        }
    }

    private fun secureLink(wire: ConnectionTransport, outgoing: Boolean, target: UUID?, manual: Boolean,
        replacementTicket: UUID? = null): TlsControlLink? {
        val config = security ?: return null
        val localId = localIdentity()?.deviceId
        lateinit var secure: TlsControlLink
        secure = TlsControlLink(scope, wire, { config.context(checkNotNull(localId)) }, outgoing,
            authenticated = { peer ->
                if (coordinator.owns(secure)) {
                    val verified = SessionTrust(peer.id, peer.fingerprint, config.trust.read(peer.id), config.trust,
                        peer.contactsProtocol, peer.wifiHandoffProtocol, peer.deletionProtocol, peer.attachmentProtocol, peer.relayProtocol)
                    if (coordinator.owns(secure)) {
                        when {
                            peer.id in revoking || coordinator.contactRemovalPending(peer.id) || verified.keyConflict || localId == peer.id ||
                                (target != null && target != peer.id) ->
                                coordinator.failed("Peer identity or trusted key does not match. Review contact trust before retrying.")
                            outgoing && !manual && (!verified.trusted || !verified.contactsProtocol) ->
                                coordinator.failed("This peer needs fresh approval. Select the endpoint to request it.")
                            replacementTicket != null && (!verified.trusted || !verified.wifiHandoffProtocol ||
                                wifiSwitch?.ticket != replacementTicket) ->
                                coordinator.failed("Wi-Fi Direct replacement could not authenticate the prepared contact")
                            else -> {
                                coordinator.connected(secure, verified = verified, replacementTicket = replacementTicket)
                                if (outgoing) coordinator.requestConnection(automatic = !manual)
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
            coordinator.removeContact(peer) { store.revoke(peer) }
            wifiSwitch?.takeIf { it.peer == peer }?.let { finishWifiSwitch(it, "Wi-Fi Direct switch cancelled because trust was revoked") }
        } finally {
            revoking.remove(peer)
        }
    }

    init {
        coordinator.onWifiPrepare = { peer, ticket ->
            val current = wifiSwitch
            if (current != null) !current.outgoing && current.peer == peer && current.ticket == ticket
            else if (!foreground || peer in revoking || !prepareIncomingWifiSwitch(ticket)) false
            else {
                reserveWifiSwitch(WifiSwitch(peer, ticket, outgoing = false))
                wifiSwitchTrace("Peer switch preparation accepted")
                true
            }
        }
        coordinator.onWifiPrepared = { ticket, accepted ->
            val change = wifiSwitch?.takeIf { it.outgoing && it.ticket == ticket }
            if (change != null && !change.response.isCompleted) {
                change.prepared = accepted && coordinator.releaseBleForWifiSwitch(change.peer)
                if (change.prepared) wifiSwitchTrace("Peer ready; releasing outgoing BLE owner before forming group")
                change.response.complete(change.prepared)
            }
        }
        coordinator.onWifiReadySent = ::enablePreparedWifi
        coordinator.onWifiReplacementApproved = { ticket ->
            wifiSwitch?.takeIf { it.link != null && it.link === wifiLink && it.ticket == ticket }?.let { change ->
                (change.link as? WifiDirectReplacementLink)?.confirmReplacement(ticket)
                wifiSwitchTrace("Wi-Fi Direct replacement authenticated and approved")
                finishWifiSwitch(change)
            }
        }
        scope.launch { state.collect { current ->
            // The sender can close BLE after reading the ACK but before the peripheral reports the final write.
            if (current.transport == null) wifiSwitch?.takeIf { !it.outgoing && !it.prepared }?.let { enablePreparedWifi(it.ticket) }
        } }
        scope.launch { server.inboundFrames.collect { inbound ->
            if (!foreground) {
                server.disconnectPeer(inbound.peer)
                return@collect
            }
            if (usingWifiDirect) return@collect
            if (switchingWifi && inbound.peer != serverPeer) {
                server.disconnectPeer(inbound.peer)
                return@collect
            }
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

    private fun enablePreparedWifi(ticket: UUID) {
        val change = wifiSwitch?.takeIf { !it.outgoing && !it.prepared && it.ticket == ticket } ?: return
        change.prepared = true
        if (!enableIncomingWifiSwitch(ticket)) finishWifiSwitch(change, "Wi-Fi Direct discovery ended before the replacement could start")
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
        val queued = server.transmit(peer, ControlFragments.split(reply, server.fragmentCapacity(peer), nextMessage())) {
            scope.launch { finish() }
        }
        if (!queued) finish()
    }

    fun requestConnection(token: Long, target: UUID? = null, manual: Boolean = true) {
        if (!foreground || switchingWifi) return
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
        override fun send(frame: ByteArray): Boolean = ControlFragments.split(frame, client.fragmentCapacity, nextMessage()).all(client::send)
        override fun sendTerminal(frame: ByteArray, finished: (Boolean) -> Unit): Boolean {
            val fragments = ControlFragments.split(frame, client.fragmentCapacity, nextMessage())
            return fragments.dropLast(1).all(client::send) &&
                client.sendTerminal(fragments.last()) { success -> scope.launch { finished(success) } }
        }
        override fun close() {
            generation.incrementAndGet()
            client.close()
        }
    }
    private inner class ServerTransport(private val peer: String) : ConnectionTransport {
        override fun send(frame: ByteArray): Boolean = server.transmit(peer, ControlFragments.split(frame, server.fragmentCapacity(peer), nextMessage())) { success ->
            if (!success && serverPeer == peer) coordinator.failed("Control notification failed")
        }
        override fun sendTerminal(frame: ByteArray, finished: (Boolean) -> Unit): Boolean =
            server.transmit(peer, ControlFragments.split(frame, server.fragmentCapacity(peer), nextMessage()), finished)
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
