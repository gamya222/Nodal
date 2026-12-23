package com.nodal.app.domain.connection

import com.nodal.app.domain.model.DeviceIdentity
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
internal data class ConnectionState(val phase: ConnectionPhase = ConnectionPhase.DISCONNECTED, val peer: PeerIdentity? = null, val requesterName: String? = null, val error: String? = null)
internal interface ConnectionTransport : AutoCloseable { fun send(frame: ByteArray): Boolean }

/** Serialized, single-peer application approval state. Transport callbacks must call [received] on one dispatcher. */
internal class ConnectionCoordinator(private val scope: CoroutineScope, private val local: () -> DeviceIdentity?) {
    private val mutable = MutableStateFlow(ConnectionState())
    val state = mutable.asStateFlow()
    private var transport: ConnectionTransport? = null
    private var session: UUID? = null
    private var request = 0L
    private var timeout: Job? = null

    fun connected(link: ConnectionTransport) { if (transport != null) { link.close(); return }; transport = link; mutable.value = ConnectionState(ConnectionPhase.PREPARING) }
    fun requestConnection() {
        val identity = local() ?: return fail("Local identity unavailable")
        if (state.value.phase != ConnectionPhase.PREPARING || transport == null) return
        session = UUID.randomUUID(); request = UUID.randomUUID().leastSignificantBits
        val payload = identity.username.toByteArray(StandardCharsets.UTF_8)
        if (payload.size !in 1..128 || !send(ConnectionControlProtocol.Type.REQUEST, payload)) return
        mutable.value = ConnectionState(ConnectionPhase.OUTGOING_PENDING)
        armTimeout()
    }
    fun accept() {
        if (state.value.phase != ConnectionPhase.INCOMING_PENDING) return
        timeout?.cancel(); if (!send(ConnectionControlProtocol.Type.ACCEPT)) return
        mutable.value = ConnectionState(ConnectionPhase.EXCHANGING_IDENTITY)
        sendIdentity()
        armTimeout()
    }
    fun reject() { if (state.value.phase == ConnectionPhase.INCOMING_PENDING) { send(ConnectionControlProtocol.Type.REJECT); close(ConnectionPhase.REJECTED) } }
    fun cancel() { if (transport == null) return; send(ConnectionControlProtocol.Type.CANCEL); close(ConnectionPhase.DISCONNECTED) }
    fun disconnected() { close(ConnectionPhase.DISCONNECTED) }
    fun failed(reason: String) { fail(reason) }
    fun received(raw: ByteArray) {
        val frame = ConnectionControlProtocol.decode(raw) ?: return fail("Invalid control frame")
        if (session != null && frame.sessionId != session) return
        when (frame.type) {
            ConnectionControlProtocol.Type.REQUEST -> incoming(frame)
            ConnectionControlProtocol.Type.ACCEPT -> if (state.value.phase == ConnectionPhase.OUTGOING_PENDING) { timeout?.cancel(); mutable.value = ConnectionState(ConnectionPhase.EXCHANGING_IDENTITY); sendIdentity(); armTimeout() }
            ConnectionControlProtocol.Type.REJECT -> if (state.value.phase == ConnectionPhase.OUTGOING_PENDING) close(ConnectionPhase.REJECTED)
            ConnectionControlProtocol.Type.IDENTITY -> identity(frame)
            ConnectionControlProtocol.Type.COMPLETE -> if (state.value.phase == ConnectionPhase.EXCHANGING_IDENTITY && state.value.peer != null) { timeout?.cancel(); mutable.value = state.value.copy(phase = ConnectionPhase.APPROVED) }
            ConnectionControlProtocol.Type.CANCEL, ConnectionControlProtocol.Type.DISCONNECT -> close(ConnectionPhase.DISCONNECTED)
        }
    }
    private fun incoming(frame: ConnectionControlProtocol.Frame) {
        if (state.value.phase != ConnectionPhase.PREPARING || frame.payload.size !in 1..128) return
        val username = frame.payload.toString(StandardCharsets.UTF_8).trim()
        if (username.isBlank() || username.codePointCount(0, username.length) > 32) return fail("Invalid request")
        session = frame.sessionId; request = frame.requestId; mutable.value = ConnectionState(ConnectionPhase.INCOMING_PENDING, requesterName = username); armTimeout()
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
        val name = values.getOrNull(1)?.trim().orEmpty()
        if (name.isBlank() || name.codePointCount(0, name.length) !in 2..32 || id == local()?.deviceId) return fail("Invalid peer identity")
        mutable.value = mutable.value.copy(peer = PeerIdentity(id, name)); send(ConnectionControlProtocol.Type.COMPLETE)
    }
    private fun send(type: ConnectionControlProtocol.Type, payload: ByteArray = byteArrayOf()): Boolean {
        val id = session ?: return false
        return transport?.send(ConnectionControlProtocol.encode(ConnectionControlProtocol.Frame(type, id, request, payload))) == true
    }
    private fun armTimeout() { timeout?.cancel(); timeout = scope.launch { delay(30_000); if (state.value.phase !in setOf(ConnectionPhase.APPROVED, ConnectionPhase.DISCONNECTED, ConnectionPhase.REJECTED)) fail("Connection request timed out") } }
    private fun fail(reason: String) { close(ConnectionPhase.FAILED, reason) }
    private fun close(phase: ConnectionPhase, error: String? = null) { timeout?.cancel(); timeout = null; transport?.close(); transport = null; session = null; mutable.value = ConnectionState(phase, error = error) }
}
