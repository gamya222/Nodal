package com.nodal.app.domain.connection

import com.nodal.app.domain.model.DeviceIdentity
import com.nodal.app.domain.messaging.MessageEnvelope
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class ConnectionPhase { DISCONNECTED, CONNECTING, PREPARING, OUTGOING_PENDING, INCOMING_PENDING, EXCHANGING_IDENTITY, APPROVED, REJECTED, CANCELLING, DISCONNECTING, FAILED }
internal data class PeerIdentity(val deviceId: UUID, val username: String)
internal data class ConnectionState(val phase: ConnectionPhase = ConnectionPhase.DISCONNECTED, val peer: PeerIdentity? = null, val requesterName: String? = null, val error: String? = null, val finishing: Boolean = false, val messagingSession: UUID? = null, val transport: TransportKind? = null)
internal interface ConnectionTransport : AutoCloseable {
    fun send(frame: ByteArray): Boolean
    fun sendTerminal(frame: ByteArray, finished: (Boolean) -> Unit): Boolean =
        send(frame).also { if (it) finished(true) }
}

/** Serialized, single-peer application approval state. Transport callbacks must call [received] on one dispatcher. */
internal class ConnectionCoordinator(private val scope: CoroutineScope, private val local: () -> DeviceIdentity?) {
    private val mutable = MutableStateFlow(ConnectionState())
    val state = mutable.asStateFlow()
    private var transport: ConnectionTransport? = null
    private var session: UUID? = null
    private var request = 0L
    private var timeout: Job? = null
    private var remoteOutcome: ConnectionPhase? = null
    private var expectedPeer: UUID? = null
    private var kind: TransportKind? = null

    private fun publish(next: ConnectionState) { mutable.value = next.copy(transport = kind) }

    var onMessage: (UUID, MessageEnvelope) -> Unit = { _, _ -> }

    fun transmitMessage(expected: UUID, envelope: MessageEnvelope, completed: (Boolean) -> Unit): Boolean {
        val s = state.value
        if (s.phase != ConnectionPhase.APPROVED || s.messagingSession != expected ||
            envelope.sender != local()?.deviceId || envelope.recipient != s.peer?.deviceId) return false
        val type = if (envelope.text == null) ConnectionControlProtocol.Type.DELIVERY_ACK else ConnectionControlProtocol.Type.TEXT_MESSAGE
        val frame = ConnectionControlProtocol.encode(ConnectionControlProtocol.Frame(type, expected, request, envelope.encode()))
        return transport?.sendTerminal(frame) { success ->
            if (state.value.messagingSession == expected) completed(success)
        } == true
    }

    fun connecting(link: ConnectionTransport, target: UUID? = null, transportKind: TransportKind? = null) {
        transport = link
        expectedPeer = target
        kind = transportKind
        publish(ConnectionState(ConnectionPhase.CONNECTING))
        armTimeout()
    }

    fun connected(link: ConnectionTransport, transportKind: TransportKind? = null, target: UUID? = null) {
        if (transport != null && transport !== link) { link.close(); return }
        transport = link
        if (transportKind != null) kind = transportKind
        if (target != null) expectedPeer = target
        publish(ConnectionState(ConnectionPhase.PREPARING))
        armTimeout()
    }
    fun requestConnection() {
        val identity = local() ?: return fail("Local identity unavailable")
        if (state.value.phase != ConnectionPhase.PREPARING || transport == null) return
        session = UUID.randomUUID(); request = UUID.randomUUID().leastSignificantBits
        val payload = identity.username.toByteArray(StandardCharsets.UTF_8)
        if (payload.size !in 1..128 || !send(ConnectionControlProtocol.Type.REQUEST, payload)) return fail("Could not send connection request")
        publish(ConnectionState(ConnectionPhase.OUTGOING_PENDING))
        armTimeout()
    }
    fun accept() {
        if (state.value.phase != ConnectionPhase.INCOMING_PENDING) return
        timeout?.cancel(); if (!send(ConnectionControlProtocol.Type.ACCEPT)) return fail("Could not send connection approval")
        publish(ConnectionState(ConnectionPhase.EXCHANGING_IDENTITY))
        sendIdentity()
        armTimeout()
    }
    fun reject() {
        if (state.value.phase == ConnectionPhase.INCOMING_PENDING) {
            terminate(ConnectionControlProtocol.Type.REJECT, ConnectionPhase.REJECTED)
        }
    }

    fun cancel() {
        if (state.value.phase == ConnectionPhase.OUTGOING_PENDING) {
            terminate(ConnectionControlProtocol.Type.CANCEL, ConnectionPhase.DISCONNECTED)
        }
    }

    fun disconnect() {
        if (state.value.phase == ConnectionPhase.APPROVED) {
            terminate(ConnectionControlProtocol.Type.DISCONNECT, ConnectionPhase.DISCONNECTED)
        }
    }

    fun disconnected() {
        if (transport == null) return
        when {
            remoteOutcome != null -> close(checkNotNull(remoteOutcome))
            state.value.finishing -> fail("Bluetooth disconnected before the action could be confirmed")
            else -> fail("Bluetooth connection was lost")
        }
    }

    private fun terminate(type: ConnectionControlProtocol.Type, outcome: ConnectionPhase) {
        if (state.value.finishing) return
        val link = transport ?: return
        val id = session ?: return
        timeout?.cancel()
        val pending = if (outcome == ConnectionPhase.REJECTED) outcome else when (type) {
            ConnectionControlProtocol.Type.CANCEL -> ConnectionPhase.CANCELLING
            else -> ConnectionPhase.DISCONNECTING
        }
        publish(ConnectionState(pending, finishing = true))
        timeout = scope.launch {
            delay(5_000)
            if (transport === link && state.value.finishing) fail("Bluetooth could not confirm the action")
        }
        val frame = ConnectionControlProtocol.encode(ConnectionControlProtocol.Frame(type, id, request))
        val queued = link.sendTerminal(frame) { sent ->
            if (transport === link && state.value.finishing) {
                if (sent) close(outcome) else fail("Bluetooth could not send the action")
            }
        }
        if (!queued && transport === link) fail("Bluetooth could not send the action")
    }
    fun owns(link: ConnectionTransport): Boolean = transport === link

    fun failed(reason: String) { fail(reason) }
    fun received(raw: ByteArray) {
        if (state.value.finishing) return
        val frame = ConnectionControlProtocol.decode(raw) ?: return fail("Invalid control frame")
        if (session != null && (frame.sessionId != session || frame.requestId != request)) return
        when (frame.type) {
            ConnectionControlProtocol.Type.REQUEST -> incoming(frame)
            ConnectionControlProtocol.Type.ACCEPT -> if (state.value.phase == ConnectionPhase.OUTGOING_PENDING) { timeout?.cancel(); publish(ConnectionState(ConnectionPhase.EXCHANGING_IDENTITY)); sendIdentity(); armTimeout() }
            ConnectionControlProtocol.Type.REJECT -> if (state.value.phase == ConnectionPhase.OUTGOING_PENDING) receiveTerminal(ConnectionPhase.REJECTED)
            ConnectionControlProtocol.Type.IDENTITY -> identity(frame)
            ConnectionControlProtocol.Type.COMPLETE -> if (state.value.phase == ConnectionPhase.EXCHANGING_IDENTITY && state.value.peer != null) { timeout?.cancel(); mutable.value = state.value.copy(phase = ConnectionPhase.APPROVED, messagingSession = session.takeIf { frame.payload.contentEquals(byteArrayOf(1)) }) }
            ConnectionControlProtocol.Type.TEXT_MESSAGE, ConnectionControlProtocol.Type.DELIVERY_ACK -> {
                val s = state.value
                if (s.phase != ConnectionPhase.APPROVED || s.messagingSession != frame.sessionId) return
                val envelope = MessageEnvelope.decode(frame.payload, frame.type == ConnectionControlProtocol.Type.DELIVERY_ACK) ?: return
                if (envelope.sender == s.peer?.deviceId && envelope.recipient == local()?.deviceId) onMessage(frame.sessionId, envelope)
            }
            ConnectionControlProtocol.Type.CANCEL -> if (state.value.phase in setOf(ConnectionPhase.INCOMING_PENDING, ConnectionPhase.EXCHANGING_IDENTITY)) receiveTerminal(ConnectionPhase.DISCONNECTED)
            ConnectionControlProtocol.Type.DISCONNECT -> if (state.value.phase == ConnectionPhase.APPROVED) receiveTerminal(ConnectionPhase.DISCONNECTED)
        }
    }
    private fun receiveTerminal(outcome: ConnectionPhase) {
        remoteOutcome = outcome
        publish(ConnectionState(outcome, finishing = true))
        timeout?.cancel()
        // The sender releases the link after its final write or notification completes.
        timeout = scope.launch {
            delay(5_000)
            if (remoteOutcome == outcome) close(outcome)
        }
    }
    private fun incoming(frame: ConnectionControlProtocol.Frame) {
        if (state.value.phase != ConnectionPhase.PREPARING || frame.payload.size !in 1..128) return
        val username = frame.payload.toString(StandardCharsets.UTF_8).trim()
        if (username.isBlank() || username.codePointCount(0, username.length) > 32) return fail("Invalid request")
        session = frame.sessionId; request = frame.requestId; publish(ConnectionState(ConnectionPhase.INCOMING_PENDING, requesterName = username)); armTimeout()
    }
    private fun sendIdentity() {
        val identity = local() ?: return fail("Local identity unavailable")
        val payload = "${identity.deviceId}|${identity.username}".toByteArray(StandardCharsets.UTF_8)
        if (!send(ConnectionControlProtocol.Type.IDENTITY, payload)) return
    }
    private fun identity(frame: ConnectionControlProtocol.Frame) {
        if (state.value.phase != ConnectionPhase.EXCHANGING_IDENTITY) return
        val values = frame.payload.toString(StandardCharsets.UTF_8).split('|', limit = 2)
        val id = values.getOrNull(0)?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return fail("Invalid peer identity")
        if (expectedPeer != null && id != expectedPeer) return fail("This endpoint is a different peer. The original messages remain queued.")
        val name = values.getOrNull(1)?.trim().orEmpty()
        if (name.isBlank() || name.codePointCount(0, name.length) !in 2..32 || id == local()?.deviceId) return fail("Invalid peer identity")
        mutable.value = mutable.value.copy(peer = PeerIdentity(id, name)); send(ConnectionControlProtocol.Type.COMPLETE, byteArrayOf(1))
    }
    private fun send(type: ConnectionControlProtocol.Type, payload: ByteArray = byteArrayOf()): Boolean {
        val id = session ?: return false
        return transport?.send(ConnectionControlProtocol.encode(ConnectionControlProtocol.Frame(type, id, request, payload))) == true
    }
    private fun armTimeout() { timeout?.cancel(); timeout = scope.launch { delay(30_000); if (state.value.phase !in setOf(ConnectionPhase.APPROVED, ConnectionPhase.DISCONNECTED, ConnectionPhase.REJECTED)) fail("Connection request timed out") } }
    private fun fail(reason: String) { close(ConnectionPhase.FAILED, reason) }
    private fun close(phase: ConnectionPhase, error: String? = null) {
        timeout?.cancel()
        timeout = null
        val link = transport
        transport = null
        session = null
        remoteOutcome = null
        expectedPeer = null
        kind = null
        // Release the old owner before a terminal state can start a replacement.
        try { link?.close() } finally { mutable.value = ConnectionState(phase, error = error) }
    }
}
