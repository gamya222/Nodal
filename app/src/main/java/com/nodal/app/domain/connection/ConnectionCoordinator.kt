package com.nodal.app.domain.connection

import com.nodal.app.domain.model.DeviceIdentity
import com.nodal.app.domain.messaging.MessageEnvelope
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class ConnectionPhase { DISCONNECTED, CONNECTING, PREPARING, OUTGOING_PENDING, INCOMING_PENDING, EXCHANGING_IDENTITY, APPROVED, REJECTED, CANCELLING, DISCONNECTING, FAILED }
internal data class PeerIdentity(val deviceId: UUID, val username: String)
internal enum class SessionAuthentication { NONE, AUTHENTICATING, FIRST_CONTACT, TRUSTED_KEY, AUTHENTICATED }
internal data class ConnectionState(val phase: ConnectionPhase = ConnectionPhase.DISCONNECTED, val peer: PeerIdentity? = null, val requesterName: String? = null, val error: String? = null, val finishing: Boolean = false, val messagingSession: UUID? = null, val transport: TransportKind? = null, val authentication: SessionAuthentication = SessionAuthentication.NONE)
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
    private var trust: SessionTrust? = null
    private var savingTrust: Job? = null
    private var localReady = false
    private var remoteReady = false
    private var authentication = SessionAuthentication.NONE

    private fun publish(next: ConnectionState) { mutable.value = next.copy(transport = kind, authentication = authentication) }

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

    fun connecting(link: ConnectionTransport, target: UUID? = null, transportKind: TransportKind? = null, secure: Boolean = false) {
        transport = link
        expectedPeer = target
        kind = transportKind
        authentication = if (secure) SessionAuthentication.AUTHENTICATING else SessionAuthentication.NONE
        publish(ConnectionState(ConnectionPhase.CONNECTING))
        armTimeout()
    }

    fun connected(link: ConnectionTransport, transportKind: TransportKind? = null, target: UUID? = null, verified: SessionTrust? = null) {
        if (transport != null && transport !== link) { link.close(); return }
        if (authentication == SessionAuthentication.AUTHENTICATING && verified == null) return fail("Authentication is required")
        transport = link
        if (transportKind != null) kind = transportKind
        if (target != null) expectedPeer = target
        if (verified != null) {
            if (verified.keyConflict || verified.peer == local()?.deviceId ||
                (expectedPeer != null && expectedPeer != verified.peer)) return fail("Peer identity or trusted key does not match")
            trust = verified
            authentication = if (verified.trusted) SessionAuthentication.TRUSTED_KEY else SessionAuthentication.FIRST_CONTACT
        }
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
    fun matchesAuthenticatedPeer(peer: UUID): Boolean = trust?.peer == peer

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
            ConnectionControlProtocol.Type.COMPLETE -> complete(frame)
            ConnectionControlProtocol.Type.TRUST_READY -> {
                if (trust == null || state.value.phase != ConnectionPhase.EXCHANGING_IDENTITY ||
                    savingTrust == null || frame.payload.isNotEmpty()) return fail("Invalid trust confirmation")
                remoteReady = true
                finishSecureApproval()
            }
            ConnectionControlProtocol.Type.TLS -> fail("Unexpected TLS carrier")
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
        // A terminal frame can arrive while DataStore is still saving first-contact trust.
        savingTrust?.cancel()
        savingTrust = null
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
        if (trust?.trusted == true) accept()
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
        if (trust?.let { it.peer != id } == true) return fail("Peer UUID does not match the authenticated certificate")
        if (expectedPeer != null && id != expectedPeer) return fail("This endpoint is a different peer. The original messages remain queued.")
        val name = values.getOrNull(1)?.trim().orEmpty()
        if (name.isBlank() || name.codePointCount(0, name.length) !in 2..32 || id == local()?.deviceId) return fail("Invalid peer identity")
        val peer = PeerIdentity(id, name)
        if (trust != null && state.value.peer != null) return fail("Duplicate peer identity")
        mutable.value = mutable.value.copy(peer = peer)
        if (!send(ConnectionControlProtocol.Type.COMPLETE, byteArrayOf(if (trust == null) 1 else 2))) {
            fail("Could not confirm peer identity")
        }
    }

    private fun complete(frame: ConnectionControlProtocol.Frame) {
        val peer = state.value.peer ?: return
        if (state.value.phase != ConnectionPhase.EXCHANGING_IDENTITY) return
        val verified = trust
        if (verified == null) {
            timeout?.cancel()
            publish(state.value.copy(phase = ConnectionPhase.APPROVED, messagingSession = session.takeIf { frame.payload.contentEquals(byteArrayOf(1)) }))
            return
        }
        if (!frame.payload.contentEquals(byteArrayOf(2)) || savingTrust != null) return fail("Incompatible trust protocol")
        val link = transport ?: return
        savingTrust = scope.launch {
            val saved = try {
                verified.store.approve(peer.deviceId, verified.fingerprint, peer.username, verified.previous)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { false }
            if (transport !== link || !canFinishSecureApproval()) return@launch
            if (!saved) return@launch fail("Trust changed or could not be saved. Try reconnecting.")
            if (!send(ConnectionControlProtocol.Type.TRUST_READY)) return@launch fail("Could not confirm saved trust")
            localReady = true
            finishSecureApproval()
        }
    }

    private fun finishSecureApproval() {
        if (!canFinishSecureApproval() || !localReady || !remoteReady) return
        timeout?.cancel()
        authentication = SessionAuthentication.AUTHENTICATED
        publish(state.value.copy(phase = ConnectionPhase.APPROVED, messagingSession = session))
    }
    private fun canFinishSecureApproval(): Boolean =
        !state.value.finishing && state.value.phase == ConnectionPhase.EXCHANGING_IDENTITY
    private fun send(type: ConnectionControlProtocol.Type, payload: ByteArray = byteArrayOf()): Boolean {
        val id = session ?: return false
        return transport?.send(ConnectionControlProtocol.encode(ConnectionControlProtocol.Frame(type, id, request, payload))) == true
    }
    private fun armTimeout() { timeout?.cancel(); timeout = scope.launch { delay(30_000); if (state.value.phase !in setOf(ConnectionPhase.APPROVED, ConnectionPhase.DISCONNECTED, ConnectionPhase.REJECTED)) fail("Connection request timed out") } }
    private fun fail(reason: String) { close(ConnectionPhase.FAILED, reason) }
    private fun close(phase: ConnectionPhase, error: String? = null) {
        timeout?.cancel()
        timeout = null
        savingTrust?.cancel()
        savingTrust = null
        localReady = false
        remoteReady = false
        trust = null
        authentication = SessionAuthentication.NONE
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
