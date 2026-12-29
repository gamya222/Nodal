package com.nodal.app.domain.connection

import com.nodal.app.domain.model.DeviceIdentity
import com.nodal.app.domain.messaging.MessageEnvelope
import com.nodal.app.domain.messaging.DeletionFrame
import com.nodal.app.domain.messaging.AttachmentFrame
import com.nodal.app.domain.usecase.UsernameValidation
import com.nodal.app.domain.usecase.UsernameValidator
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.charset.CharacterCodingException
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
internal data class ConnectionState(val phase: ConnectionPhase = ConnectionPhase.DISCONNECTED, val peer: PeerIdentity? = null, val requesterName: String? = null, val error: String? = null, val finishing: Boolean = false, val messagingSession: UUID? = null, val transport: TransportKind? = null, val authentication: SessionAuthentication = SessionAuthentication.NONE,
    val peerFingerprint: String? = null, val deletionSupported: Boolean = false, val attachmentSupported: Boolean = false,
    val relaySupported: Boolean = false)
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
    private var binding: PeerTrust? = null
    private var profileSent = 0L
    private var profileReceived = 0L
    private var profileWrite: Job? = null
    private val remoteRemovals = mutableSetOf<UUID>()
    private val usernameValidator = UsernameValidator()
    private var wifiTicket: UUID? = null
    private var newContactsAllowed = true

    fun allowNewContacts(allowed: Boolean) {
        newContactsAllowed = allowed
        if (!allowed && authentication == SessionAuthentication.FIRST_CONTACT) {
            fail("Open Nodal to approve a new contact")
        }
    }

    private fun publish(next: ConnectionState) {
        val authenticated = trust?.takeIf { next.messagingSession != null && authentication == SessionAuthentication.AUTHENTICATED }
        mutable.value = next.copy(transport = kind, authentication = authentication,
            peerFingerprint = authenticated?.fingerprint, deletionSupported = authenticated?.deletionProtocol == true,
            attachmentSupported = authenticated?.attachmentProtocol == true, relaySupported = authenticated?.relayProtocol == true)
    }

    var onMessage: (UUID, MessageEnvelope) -> Unit = { _, _ -> }
    var onRelay: (UUID, ByteArray) -> Unit = { _, _ -> }

    fun transmitRelay(expected: UUID, payload: ByteArray, completed: (Boolean) -> Unit): Boolean {
        val active = state.value
        if (active.messagingSession != expected || !active.relaySupported || active.finishing ||
            active.transport != TransportKind.BLE || payload.size !in 1..ConnectionControlProtocol.MAX_PAYLOAD_BYTES) return false
        val raw = ConnectionControlProtocol.encode(ConnectionControlProtocol.Frame(ConnectionControlProtocol.Type.RELAY,
            expected, request, payload))
        return transport?.sendTerminal(raw, completed) == true
    }

    var onAttachment: (UUID, AttachmentFrame) -> Unit = { _, _ -> }

    fun transmitAttachment(expected: UUID, frame: AttachmentFrame, completed: (Boolean) -> Unit): Boolean {
        val active = state.value
        if (active.messagingSession != expected || !active.attachmentSupported || active.finishing) return false
        val raw = ConnectionControlProtocol.encode(ConnectionControlProtocol.Frame(ConnectionControlProtocol.Type.ATTACHMENT,
            expected, request, AttachmentFrame.encode(frame)))
        return transport?.sendTerminal(raw) { sent -> if (state.value.messagingSession == expected) completed(sent) } == true
    }
    var onWifiPrepare: (UUID, UUID) -> Boolean = { _, _ -> false }
    var onWifiPrepared: (UUID, Boolean) -> Unit = { _, _ -> }
    var onWifiReadySent: (UUID) -> Unit = {}
    var onWifiReplacementApproved: (UUID) -> Unit = {}

    private fun activeWifiSwitchPeer(): UUID? = trust?.takeIf { it.wifiHandoffProtocol }?.peer
        ?.takeIf { kind == TransportKind.BLE && state.value.messagingSession != null && !state.value.finishing }

    fun prepareWifiSwitch(peer: UUID, ticket: UUID): Boolean = activeWifiSwitchPeer() == peer &&
        send(ConnectionControlProtocol.Type.WIFI_PREPARE, ticket.toPayload())

    fun releaseBleForWifiSwitch(peer: UUID): Boolean {
        if (activeWifiSwitchPeer() != peer) return false
        close(ConnectionPhase.DISCONNECTED)
        return true
    }

    fun transmitMessage(expected: UUID, envelope: MessageEnvelope, completed: (Boolean) -> Unit): Boolean {
        val s = state.value
        if (s.phase != ConnectionPhase.APPROVED || s.messagingSession != expected ||
            envelope.sender != local()?.deviceId || envelope.recipient != s.peer?.deviceId) return false
        if (envelope.deletion != null && (!s.deletionSupported || s.finishing)) return false
        val type = when (envelope.deletion) {
            DeletionFrame.REQUEST -> ConnectionControlProtocol.Type.DELETE_MESSAGE
            DeletionFrame.ACK -> ConnectionControlProtocol.Type.DELETE_ACK
            DeletionFrame.REJECT -> ConnectionControlProtocol.Type.DELETE_REJECT
            null -> if (envelope.text == null) ConnectionControlProtocol.Type.DELIVERY_ACK else ConnectionControlProtocol.Type.TEXT_MESSAGE
        }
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

    fun connected(link: ConnectionTransport, transportKind: TransportKind? = null, target: UUID? = null,
        verified: SessionTrust? = null, replacementTicket: UUID? = null) {
        if (transport != null && transport !== link) { link.close(); return }
        if ((authentication == SessionAuthentication.AUTHENTICATING || !newContactsAllowed) && verified == null) {
            return fail("Authentication is required")
        }
        transport = link
        if (transportKind != null) kind = transportKind
        if (target != null) expectedPeer = target
        if (verified != null) {
            if (verified.keyConflict || verified.peer == local()?.deviceId ||
                (expectedPeer != null && expectedPeer != verified.peer)) return fail("Peer identity or trusted key does not match")
            if (!newContactsAllowed && (!verified.trusted || !verified.contactsProtocol)) {
                return fail("Open Nodal to approve a new contact")
            }
            trust = verified
            authentication = if (verified.trusted) SessionAuthentication.TRUSTED_KEY else SessionAuthentication.FIRST_CONTACT
        }
        wifiTicket = replacementTicket
        publish(ConnectionState(ConnectionPhase.PREPARING))
        armTimeout()
    }
    fun requestConnection(automatic: Boolean = false) {
        val identity = local() ?: return fail("Local identity unavailable")
        if (state.value.phase != ConnectionPhase.PREPARING || transport == null) return
        session = UUID.randomUUID(); request = UUID.randomUUID().leastSignificantBits
        val name = identity.username.toByteArray(StandardCharsets.UTF_8)
        val ticket = wifiTicket
        val type = when {
            ticket != null -> ConnectionControlProtocol.Type.WIFI_REPLACEMENT
            automatic -> ConnectionControlProtocol.Type.TRUSTED_REQUEST
            else -> ConnectionControlProtocol.Type.REQUEST
        }
        val payload = ticket?.toPayload() ?: if (automatic) byteArrayOf() else name
        if (name.size !in 1..128 || !send(type, payload)) return fail("Could not send connection request")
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

    private fun terminate(type: ConnectionControlProtocol.Type, outcome: ConnectionPhase, alreadyFinishing: Boolean = false) {
        if (state.value.finishing && !alreadyFinishing) return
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
    fun contactRemovalPending(peer: UUID): Boolean = peer in remoteRemovals

    fun syncProfile() {
        if (state.value.messagingSession == null || trust?.contactsProtocol != true) return
        val name = local()?.username?.encodeToByteArray() ?: return
        if (name.size !in 1..128) return
        val payload = ByteBuffer.allocate(9 + name.size).put(1).putLong(++profileSent).put(name).array()
        if (!send(ConnectionControlProtocol.Type.PROFILE, payload)) fail("Could not synchronize the profile")
    }

    suspend fun removeContact(peer: UUID, revoke: suspend () -> Unit) {
        val link = transport?.takeIf { matchesAuthenticatedPeer(peer) && state.value.messagingSession != null }
        if (link != null) {
            profileWrite?.cancel()
            publish(ConnectionState(ConnectionPhase.DISCONNECTING, finishing = true))
        } else if (matchesAuthenticatedPeer(peer) || authentication == SessionAuthentication.AUTHENTICATING) {
            fail("Contact trust revoked locally")
        }
        try { revoke() }
        catch (e: Exception) {
            if (link != null && owns(link)) fail("Could not save the contact change")
            throw e
        }
        if (link != null && owns(link)) {
            if (trust?.contactsProtocol == true) terminate(ConnectionControlProtocol.Type.CONTACT_REMOVED, ConnectionPhase.DISCONNECTED, alreadyFinishing = true)
            else close(ConnectionPhase.DISCONNECTED)
        }
    }

    fun failed(reason: String) { fail(reason) }
    fun received(raw: ByteArray) {
        if (state.value.finishing) return
        val frame = ConnectionControlProtocol.decode(raw) ?: return fail("Invalid control frame")
        if (session != null && (frame.sessionId != session || frame.requestId != request)) return
        when (frame.type) {
            ConnectionControlProtocol.Type.REQUEST, ConnectionControlProtocol.Type.TRUSTED_REQUEST,
            ConnectionControlProtocol.Type.WIFI_REPLACEMENT -> incoming(frame)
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
            ConnectionControlProtocol.Type.PROFILE -> receiveProfile(frame)
            ConnectionControlProtocol.Type.CONTACT_REMOVED -> receiveRemoval(frame)
            ConnectionControlProtocol.Type.WIFI_PREPARE -> {
                val peer = activeWifiSwitchPeer() ?: return
                val ticket = frame.payload.readTicket() ?: return fail("Invalid Wi-Fi Direct switch request")
                val accepted = onWifiPrepare(peer, ticket)
                val link = transport ?: return
                val id = session ?: return
                val payload = ticket.toPayload() + if (accepted) 1.toByte() else 0.toByte()
                val reply = ConnectionControlProtocol.encode(ConnectionControlProtocol.Frame(
                    ConnectionControlProtocol.Type.WIFI_PREPARED, id, request, payload))
                if (!link.sendTerminal(reply) { sent ->
                        if (sent && accepted) onWifiReadySent(ticket)
                        else if (!sent && owns(link)) fail("Could not confirm readiness for Wi-Fi Direct")
                    } && owns(link)) fail("Could not confirm readiness for Wi-Fi Direct")
            }
            ConnectionControlProtocol.Type.WIFI_PREPARED -> {
                if (activeWifiSwitchPeer() == null) return
                if (frame.payload.size != 17 || frame.payload.last().toInt() !in 0..1) return fail("Invalid Wi-Fi Direct readiness response")
                val ticket = checkNotNull(frame.payload.copyOf(16).readTicket())
                onWifiPrepared(ticket, frame.payload.last() == 1.toByte())
            }
            ConnectionControlProtocol.Type.RELAY -> {
                val active = state.value
                if (active.messagingSession == frame.sessionId && active.relaySupported && active.transport == TransportKind.BLE)
                    onRelay(frame.sessionId, frame.payload)
            }
            ConnectionControlProtocol.Type.ATTACHMENT -> {
                val active = state.value
                if (active.messagingSession != frame.sessionId || !active.attachmentSupported || active.finishing) return
                val attachment = AttachmentFrame.decode(frame.payload) ?: return fail("Invalid attachment frame")
                onAttachment(frame.sessionId, attachment)
            }
            ConnectionControlProtocol.Type.TEXT_MESSAGE, ConnectionControlProtocol.Type.DELIVERY_ACK,
            ConnectionControlProtocol.Type.DELETE_MESSAGE, ConnectionControlProtocol.Type.DELETE_ACK,
            ConnectionControlProtocol.Type.DELETE_REJECT -> {
                val s = state.value
                if (s.phase != ConnectionPhase.APPROVED || s.messagingSession != frame.sessionId) return
                val deletion = when (frame.type) {
                    ConnectionControlProtocol.Type.DELETE_MESSAGE -> DeletionFrame.REQUEST
                    ConnectionControlProtocol.Type.DELETE_ACK -> DeletionFrame.ACK
                    ConnectionControlProtocol.Type.DELETE_REJECT -> DeletionFrame.REJECT
                    else -> null
                }
                if (deletion != null && (!s.deletionSupported || s.finishing)) return
                val envelope = MessageEnvelope.decode(frame.payload,
                    frame.type != ConnectionControlProtocol.Type.TEXT_MESSAGE, deletion) ?: return
                if (envelope.sender == s.peer?.deviceId && envelope.recipient == local()?.deviceId) onMessage(frame.sessionId, envelope)
            }
            ConnectionControlProtocol.Type.CANCEL -> if (state.value.phase in setOf(ConnectionPhase.INCOMING_PENDING, ConnectionPhase.EXCHANGING_IDENTITY)) receiveTerminal(ConnectionPhase.DISCONNECTED)
            ConnectionControlProtocol.Type.DISCONNECT -> if (state.value.phase == ConnectionPhase.APPROVED) receiveTerminal(ConnectionPhase.DISCONNECTED)
        }
    }

    private fun receiveProfile(frame: ConnectionControlProtocol.Frame) {
        val link = transport ?: return
        val verified = trust?.takeIf { it.contactsProtocol && state.value.messagingSession == frame.sessionId } ?: return
        val current = binding ?: return
        val bytes = frame.payload
        if (bytes.size !in 10..137 || bytes[0] != 1.toByte()) return fail("Invalid profile update")
        val sequence = ByteBuffer.wrap(bytes, 1, 8).long
        if (sequence <= profileReceived) return
        val name = try { bytes.decodeToString(startIndex = 9, throwOnInvalidSequence = true) }
            catch (_: CharacterCodingException) { return fail("Invalid profile encoding") }
        val valid = usernameValidator.validate(name) as? UsernameValidation.Valid ?: return fail("Invalid display name")
        profileReceived = sequence
        profileWrite?.cancel()
        profileWrite = scope.launch {
            val saved = try { verified.store.updateProfile(verified.peer, current.revision, valid.value) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { false }
            if (owns(link) && state.value.messagingSession == frame.sessionId && profileReceived == sequence) {
                if (!saved) fail("Contact profile could not be saved")
                else publish(state.value.copy(peer = PeerIdentity(verified.peer, valid.value)))
            }
        }
    }

    private fun receiveRemoval(frame: ConnectionControlProtocol.Frame) {
        val link = transport ?: return
        val verified = trust?.takeIf { it.contactsProtocol && state.value.messagingSession == frame.sessionId } ?: return
        val current = binding ?: return
        if (frame.payload.isNotEmpty()) return fail("Invalid contact removal")
        if (!remoteRemovals.add(verified.peer)) return
        profileWrite?.cancel()
        publish(ConnectionState(ConnectionPhase.DISCONNECTING, finishing = true))
        scope.launch {
            val saved = try { verified.store.revokeCurrent(verified.peer, current.revision) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { false }
                finally { remoteRemovals.remove(verified.peer) }
            if (owns(link)) {
                if (saved) close(ConnectionPhase.DISCONNECTED) else fail("Could not save the contact removal")
            }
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
        if (state.value.phase != ConnectionPhase.PREPARING) return
        val expectedTicket = wifiTicket
        if (expectedTicket != null || frame.type == ConnectionControlProtocol.Type.WIFI_REPLACEMENT) {
            if (expectedTicket == null || frame.type != ConnectionControlProtocol.Type.WIFI_REPLACEMENT ||
                frame.payload.readTicket() != expectedTicket || trust?.let { it.trusted && it.wifiHandoffProtocol } != true) {
                return fail("Wi-Fi Direct switch did not match the prepared connection")
            }
        }
        val username = if (frame.type == ConnectionControlProtocol.Type.WIFI_REPLACEMENT) {
            checkNotNull(trust?.previous).name
        } else if (frame.type == ConnectionControlProtocol.Type.TRUSTED_REQUEST) {
            if (frame.payload.isNotEmpty()) return fail("Invalid reconnect request")
            trust?.takeIf { it.contactsProtocol && it.trusted }?.previous?.name ?: return fail("This contact needs fresh approval")
        } else {
            if (frame.payload.size !in 1..128) return
            try { frame.payload.decodeToString(throwOnInvalidSequence = true).trim() }
                catch (_: CharacterCodingException) { return fail("Invalid request encoding") }
        }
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
        val values = try { frame.payload.decodeToString(throwOnInvalidSequence = true).split('|', limit = 2) }
            catch (_: CharacterCodingException) { return fail("Invalid identity encoding") }
        val id = values.getOrNull(0)?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return fail("Invalid peer identity")
        if (trust?.let { it.peer != id } == true) return fail("Peer UUID does not match the authenticated certificate")
        if (expectedPeer != null && id != expectedPeer) return fail("This endpoint is a different peer. The original messages remain queued.")
        val name = usernameValidator.validate(values.getOrNull(1).orEmpty()) as? UsernameValidation.Valid
        if (name == null || id == local()?.deviceId) return fail("Invalid peer identity")
        val peer = PeerIdentity(id, name.value)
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
            if (verified.contactsProtocol) {
                binding = try { verified.store.read(peer.deviceId)?.takeIf { !it.revoked && it.fingerprint == verified.fingerprint } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                if (!owns(link) || !canFinishSecureApproval()) return@launch
                if (binding == null) return@launch fail("Contact trust could not be read")
            }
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
        wifiTicket?.let(onWifiReplacementApproved)
        syncProfile()
    }
    private fun canFinishSecureApproval(): Boolean =
        !state.value.finishing && state.value.phase == ConnectionPhase.EXCHANGING_IDENTITY
    private fun send(type: ConnectionControlProtocol.Type, payload: ByteArray = byteArrayOf()): Boolean {
        val id = session ?: return false
        return transport?.send(ConnectionControlProtocol.encode(ConnectionControlProtocol.Frame(type, id, request, payload))) == true
    }
    private fun armTimeout() { timeout?.cancel(); timeout = scope.launch { delay(30_000); if (state.value.phase !in setOf(ConnectionPhase.APPROVED, ConnectionPhase.DISCONNECTED, ConnectionPhase.REJECTED)) fail("Connection request timed out") } }
    private fun fail(reason: String) { close(ConnectionPhase.FAILED, reason) }
    private fun UUID.toPayload() = ByteBuffer.allocate(16).putLong(mostSignificantBits).putLong(leastSignificantBits).array()
    private fun ByteArray.readTicket(): UUID? = takeIf { it.size == 16 }?.let { ByteBuffer.wrap(it) }
        ?.let { UUID(it.long, it.long) }

    private fun close(phase: ConnectionPhase, error: String? = null) {
        timeout?.cancel()
        timeout = null
        savingTrust?.cancel()
        savingTrust = null
        profileWrite?.cancel()
        profileWrite = null
        profileSent = 0
        profileReceived = 0
        binding = null
        wifiTicket = null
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
