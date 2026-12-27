package com.nodal.app.domain.messaging

import com.nodal.app.data.messaging.ChatMessage
import com.nodal.app.data.messaging.Conversation
import com.nodal.app.data.messaging.Messages
import com.nodal.app.data.messaging.TextReceipt
import com.nodal.app.domain.connection.ConnectionState
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** One communication worker serializes text and deletion writes on the approved link. */
internal class DeliveryCoordinator(
    scope: CoroutineScope,
    private val messages: Messages,
    private val local: () -> UUID?,
    private val connection: StateFlow<ConnectionState>,
    private val transmit: (UUID, MessageEnvelope, (Boolean) -> Unit) -> Boolean,
    private val ackTimeoutMs: Long = ACK_TIMEOUT_MS,
    private val onWriteTimeout: (UUID) -> Unit = {},
    private val trustedPin: suspend (UUID) -> String? = { null },
    private val textAllowed: (ConnectionState) -> Boolean = { true },
    private val onNewMessage: (MessageEnvelope) -> Unit = {},
) {
    companion object {
        const val ACK_TIMEOUT_MS = 8_000L
        const val MAX_ATTEMPTS = 3
    }

    private val incoming = Channel<Pair<UUID, MessageEnvelope>>(16)
    private val submitLock = Mutex()
    private val mutableError = MutableStateFlow<String?>(null)
    val error = mutableError.asStateFlow()

    init {
        scope.launch {
            for ((session, packet) in incoming) {
                try {
                    handleIncoming(session, packet)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    mutableError.value = "Could not save the message update. Delivery can be retried."
                }
            }
        }
        scope.launch {
            connection.map { it.messagingSession }.distinctUntilChanged().collectLatest { session ->
                val current = connection.value
                val peer = current.peer ?: return@collectLatest
                val owner = local()?.toString() ?: return@collectLatest
                if (session == null) return@collectLatest
                val remote = peer.deviceId.toString()
                val pin = current.peerFingerprint?.takeIf { current.deletionSupported }
                try {
                    messages.remember(Conversation(owner, remote, peer.username))
                    messages.resume(owner, remote)
                    if (pin != null && deletionAuthorized(session, peer.deviceId, pin)) {
                        messages.resumeDeletions(owner, remote, pin)
                    }
                    while (currentCoroutineContext().isActive) {
                        val work = if (textAllowed(current)) messages.nextWork(owner, remote, current.peerFingerprint, pin) else messages.nextDeletion(owner, remote, pin)
                        val row = work.filterNotNull().first()
                        if (connection.value.finishing) return@collectLatest
                        val writeCompleted = if (row.deletion == "PENDING") sendDeletion(session, row)
                        else sendText(session, row)
                        if (!writeCompleted) {
                            onWriteTimeout(session)
                            return@collectLatest
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    mutableError.value = "Message storage is unavailable. Reopen the conversation to retry."
                } finally {
                    withContext(NonCancellable) { runCatching { messages.interrupted(owner, remote) } }
                }
            }
        }
    }

    suspend fun deleteForMe(owner: String, peer: String, sender: String, id: String): Boolean =
        submitLock.withLock { local()?.toString() == owner && messages.deleteForMe(owner, peer, sender, id) }

    suspend fun deleteForEveryone(owner: String, peer: String, id: String, time: () -> SendTime): Boolean =
        submitLock.withLock {
            if (local()?.toString() != owner) return@withLock false
            val pin = trustedPin(UUID.fromString(peer))
            messages.deleteForEveryone(owner, peer, id, time(), pin)
        }

    private suspend fun deletionAuthorized(session: UUID, peer: UUID, pin: String): Boolean {
        if (trustedPin(peer) != pin) return false
        val active = connection.value
        return active.messagingSession == session && !active.finishing && active.deletionSupported &&
            active.peer?.deviceId == peer && active.peerFingerprint == pin
    }

    private suspend fun handleIncoming(session: UUID, packet: MessageEnvelope) {
        val active = connection.value
        val peer = active.peer ?: return
        if (active.messagingSession != session || active.finishing || peer.deviceId != packet.sender ||
            local() != packet.recipient) return
        val owner = packet.recipient.toString()
        val remote = peer.deviceId.toString()
        val conversation = Conversation(owner, remote, peer.username)
        val pin = active.peerFingerprint
        if (packet.deletion != null) {
            if (pin == null || !deletionAuthorized(session, peer.deviceId, pin)) return
            when (packet.deletion) {
                DeletionFrame.REQUEST -> {
                    val applied = messages.receiveDeletion(conversation, packet, pin)
                    transmit(session, packet.copy(sender = packet.recipient, recipient = packet.sender,
                        deletion = if (applied) DeletionFrame.ACK else DeletionFrame.REJECT)) {}
                }
                DeletionFrame.ACK -> messages.confirmDeletion(owner, remote, packet.id.toString(), packet.created, pin)
                DeletionFrame.REJECT -> messages.rejectDeletion(owner, remote, packet.id.toString(), packet.created, pin)
            }
        } else if (packet.text == null) {
            messages.acknowledge(owner, remote, packet.id.toString(), pin)
        } else {
            val receipt = messages.receiveText(conversation, packet, pin)
            if (receipt != TextReceipt.REJECTED) {
                transmit(session, packet.copy(sender = packet.recipient, recipient = packet.sender, text = null)) {}
            }
            if (receipt == TextReceipt.INSERTED && pin != null) onNewMessage(packet)
        }
    }

    private suspend fun sendDeletion(session: UUID, row: ChatMessage): Boolean {
        val peer = UUID.fromString(row.peer)
        val pin = checkNotNull(row.peerPin)
        for (attempt in 1..MAX_ATTEMPTS) {
            if (!deletionAuthorized(session, peer, pin)) break
            val done = CompletableDeferred<Boolean>()
            val submitted = submitLock.withLock {
                if (connection.value.messagingSession != session ||
                    messages.selected(row.owner, row.peer, row.seq)?.deletion != "PENDING") return true
                transmit(session, row.envelope()) { done.complete(it) }
            }
            val written = if (submitted) withTimeoutOrNull(ackTimeoutMs) { done.await() } else false
            if (written == null) {
                messages.deletionUnconfirmed(row.seq)
                return false
            }
            if (written && withTimeoutOrNull(ackTimeoutMs) {
                    messages.deletionState(row.seq).first { it != "PENDING" }
                    true
                } == true) return true
            if (attempt < MAX_ATTEMPTS) delay(500L shl (attempt - 1))
        }
        messages.deletionUnconfirmed(row.seq)
        return true
    }

    private suspend fun sendText(session: UUID, row: ChatMessage): Boolean {
        for (attempt in 1..MAX_ATTEMPTS) {
            val done = CompletableDeferred<Boolean>()
            val submitted = submitLock.withLock {
                val state = connection.value
                if (state.messagingSession != session || state.finishing ||
                    messages.claimSend(row.seq, state.peerFingerprint) == 0) return true
                transmit(session, row.envelope()) { done.complete(it) }
            }
            val sent = (if (submitted) withTimeoutOrNull(ackTimeoutMs) { done.await() } else false) ?: return false
            if (sent) {
                if (messages.transition(row.seq, "SENDING", "SENT") == 0) return true
                if (withTimeoutOrNull(ackTimeoutMs) {
                        messages.status(row.seq).first { it == "DELIVERED" || it == "DELETED" }
                    } != null) return true
            }
            val next = if (attempt == MAX_ATTEMPTS) "RETRY_REQUIRED" else "QUEUED"
            if (messages.transition(row.seq, if (sent) "SENT" else "SENDING", next) == 0) return true
            if (attempt < MAX_ATTEMPTS) delay(500L shl (attempt - 1))
        }
        return true
    }

    fun receive(session: UUID, packet: MessageEnvelope) {
        // A dropped packet receives no acknowledgement and remains eligible for sender retry.
        incoming.trySend(session to packet)
    }
}
