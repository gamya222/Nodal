package com.nodal.app.domain.messaging

import com.nodal.app.data.messaging.Conversation
import com.nodal.app.data.messaging.Messages
import com.nodal.app.domain.connection.ConnectionState
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import java.util.UUID

/** Lives with the Nearby Devices foreground owner. One in-flight text per approved session. */
internal class DeliveryCoordinator(
    scope: CoroutineScope,
    private val messages: Messages,
    private val local: () -> UUID?,
    private val connection: StateFlow<ConnectionState>,
    private val transmit: (UUID, MessageEnvelope, (Boolean) -> Unit) -> Boolean,
    private val ackTimeoutMs: Long = ACK_TIMEOUT_MS,
    private val onWriteTimeout: (UUID) -> Unit = {},
) {
    companion object {
        const val ACK_TIMEOUT_MS = 8_000L
        const val MAX_ATTEMPTS = 3
    }

    private val incoming = Channel<Pair<UUID, MessageEnvelope>>(16)
    private val mutableError = MutableStateFlow<String?>(null)
    val error = mutableError.asStateFlow()

    init {
        scope.launch {
            for ((session, packet) in incoming) {
                val active = connection.value
                val peer = active.peer ?: continue
                if (active.messagingSession != session || peer.deviceId != packet.sender || local() != packet.recipient) continue
                try {
                    if (packet.text == null) {
                        messages.acknowledge(packet.recipient.toString(), peer.deviceId.toString(), packet.id.toString())
                    } else {
                        val conversation = Conversation(packet.recipient.toString(), peer.deviceId.toString(), peer.username)
                        if (messages.receive(conversation, packet)) {
                            transmit(session, packet.copy(sender = packet.recipient, recipient = packet.sender, text = null)) {}
                        }
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { mutableError.value = "Could not save the message update. Delivery can be retried." }
            }
        }
        scope.launch {
            connection.map { it.messagingSession }.distinctUntilChanged().collectLatest { session ->
                val peer = connection.value.peer ?: return@collectLatest
                val owner = local()?.toString() ?: return@collectLatest
                if (session == null) return@collectLatest
                val remote = peer.deviceId.toString()
                try {
                    messages.remember(Conversation(owner, remote, peer.username))
                    messages.resume(owner, remote)
                    while (currentCoroutineContext().isActive) {
                        val row = messages.next(owner, remote).filterNotNull().first()
                        for (attempt in 1..MAX_ATTEMPTS) {
                            if (messages.transition(row.seq, "QUEUED", "SENDING", 1) == 0) break
                            val done = CompletableDeferred<Boolean>()
                            val submitted = transmit(session, row.envelope()) { done.complete(it) }
                            val completion = if (submitted) withTimeoutOrNull(ackTimeoutMs) { done.await() } else false
                            if (completion == null) {
                                // Release the link rather than enqueue behind an operation with no completion.
                                onWriteTimeout(session)
                                return@collectLatest
                            }
                            val sent = completion
                            if (sent) {
                                messages.transition(row.seq, "SENDING", "SENT")
                                if (withTimeoutOrNull(ackTimeoutMs) {
                                        messages.status(row.seq).first { it == "DELIVERED" }
                                    } != null) {
                                    break
                                }
                            }
                            val next = if (attempt == MAX_ATTEMPTS) "RETRY_REQUIRED" else "QUEUED"
                            if (messages.transition(row.seq, if (sent) "SENT" else "SENDING", next) == 0) break
                            if (attempt < MAX_ATTEMPTS) delay(500L shl (attempt - 1))
                        }
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { mutableError.value = "Message storage is unavailable. Reopen the conversation to retry." }
                finally {
                    withContext(NonCancellable) { runCatching { messages.interrupted(owner, remote) } }
                }
            }
        }
    }

    fun receive(session: UUID, packet: MessageEnvelope) {
        // A dropped packet receives no acknowledgement and remains eligible for sender retry.
        incoming.trySend(session to packet)
    }
}
