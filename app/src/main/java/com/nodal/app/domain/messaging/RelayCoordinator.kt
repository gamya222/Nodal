package com.nodal.app.domain.messaging

import com.nodal.app.data.messaging.ChatMessage
import com.nodal.app.data.messaging.Messages
import com.nodal.app.domain.connection.ConnectionState
import com.nodal.app.domain.connection.PeerTrust
import com.nodal.app.domain.connection.TransportKind
import java.nio.ByteBuffer
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** One foreground routing operation across the existing single-link owner. */
internal class RelayCoordinator(
    private val scope: CoroutineScope,
    private val messages: Messages,
    private val delivery: DeliveryCoordinator,
    private val local: () -> UUID?,
    private val connection: StateFlow<ConnectionState>,
    private val allowed: () -> Boolean,
    private val crypto: suspend () -> RelayCrypto?,
    private val trust: suspend (UUID) -> PeerTrust?,
    private val readCard: suspend (UUID, String) -> RelayCard?,
    private val saveCard: suspend (UUID, String, RelayCard) -> Unit,
    private val localHint: () -> Long?,
    private val remoteHint: (UUID, Long) -> Unit,
    private val hasEndpoint: (UUID) -> Boolean,
    private val dial: suspend (UUID) -> ConnectionState?,
    private val expectIncoming: (UUID?) -> Unit,
    private val transmit: (UUID, ByteArray, (Boolean) -> Unit) -> Boolean,
    private val elapsed: () -> Long,
    private val wall: () -> Long,
) {
    private data class Result(val bytes: ByteArray?)
    private data class Route(val result: CompletableDeferred<Result>, val attempt: UUID, val from: UUID, val kind: RelayKind)
    private val incoming = Channel<Pair<UUID, ByteArray>>(8)
    private val assembly = RelayAssembly()
    private var assemblyExpiry: Job? = null
    private var job: Job? = null
    private var route: Route? = null
    private var published: Pair<UUID, Long?>? = null
    private val tried = LinkedHashMap<Pair<Long, Boolean>, Pair<Long, MutableSet<UUID>>>()
    private val relayed = LinkedHashMap<UUID, Long>()
    private var nextForward = 0L
    private val mutableRouting = MutableStateFlow<String?>(null)
    val routing = mutableRouting.asStateFlow()
    val busy get() = job?.isCompleted == false

    init {
        scope.launch {
            for ((session, raw) in incoming) {
                if (!allowed()) continue
                try { receive(session, raw) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { assembly.clear() }
            }
        }
    }

    fun receiveFrame(session: UUID, payload: ByteArray) {
        if (allowed()) incoming.trySend(session to payload)
    }

    fun stop() {
        job?.cancel()
        assemblyExpiry?.cancel()
        assembly.clear()
        published = null
    }

    /** Called from the existing bounded foreground discovery loop. */
    suspend fun tick() {
        if (!allowed() || busy) return
        val link = active() ?: return
        val id = local() ?: return
        val other = checkNotNull(link.peer).deviceId
        val session = checkNotNull(link.messagingSession)
        val hint = localHint()
        if (published != (session to hint)) {
            val card = crypto()?.card ?: return
            val flags = byteArrayOf(if (hint == null) 0 else 1)
            val bytes = if (hint == null) flags + card.encode()
                else flags + ByteBuffer.allocate(8).putLong(hint).array() + card.encode()
            if (!send(link, RelayKind.CARD, session, bytes)) return
            published = session to hint
        }
        val time = wall()
        val row = messages.relayWork(id.toString(), other.toString(), (time - DAY_MS).coerceAtLeast(0)).firstOrNull {
            val peer = UUID.fromString(it.peer)
            val pin = it.peerPin
            val attempts = tried[it.seq to (it.deletion == "PENDING")]?.takeIf { entry -> elapsed() - entry.first < 120_000 }?.second.orEmpty()
            pin != null && other !in attempts && attempts.size < 2 && !hasEndpoint(peer) &&
                contact(peer)?.fingerprint == pin && readCard(peer, pin) != null
        } ?: return
        if (active()?.messagingSession != session || busy) return
        start { originate(link, row) }
    }

    private suspend fun receive(session: UUID, raw: ByteArray) {
        val link = active()?.takeIf { it.messagingSession == session } ?: return
        val other = checkNotNull(link.peer).deviceId
        val id = local() ?: return
        val part = RelayPart.decode(raw) ?: return
        if (part.index == 0) {
            assemblyExpiry?.cancel()
            assemblyExpiry = scope.launch {
                delay(RelayAssembly.TIMEOUT_MS)
                assembly.clear()
            }
        }
        val body = assembly.accept(session, part, elapsed()) ?: return
        assemblyExpiry?.cancel()
        when (part.kind) {
            RelayKind.CARD -> {
                if (part.id != session) return
                val data = ByteBuffer.wrap(body)
                val hint = when (data.get().toInt()) { 0 -> null; 1 -> data.long; else -> return }
                val card = withContext(Dispatchers.Default) { RelayCard.decode(data.take(data.remaining(), 384)) } ?: return
                val pin = checkNotNull(link.peerFingerprint)
                if (card.pin != pin || active()?.messagingSession != session) return
                saveCard(other, pin, card)
                hint?.let { remoteHint(other, it) }
            }
            RelayKind.SUBMIT, RelayKind.FORWARD -> {
                val packet = SealedRelay.decode(body) ?: return
                val header = packet.header
                if (header.attempt != part.id || !header.valid(wall())) return
                if (part.kind == RelayKind.SUBMIT && header.sender == other && header.relay == id) {
                    val now = elapsed()
                    relayed.entries.removeAll { now >= it.value }
                    if (busy || now < nextForward || header.attempt in relayed ||
                        contact(header.recipient) == null || !hasEndpoint(header.recipient) ||
                        messages.directPending(id.toString(), other.toString())) {
                        send(link, RelayKind.UNAVAILABLE, header.attempt, byteArrayOf(1))
                    } else {
                        relayed[header.attempt] = now + RelayHeader.TTL_MS
                        if (relayed.size > 64) relayed.remove(relayed.keys.first())
                        nextForward = now + 5_000
                        start { forward(link, packet, body) }
                    }
                } else if (part.kind == RelayKind.FORWARD && header.recipient == id && header.relay == other && !busy) {
                    start { receiveAtDestination(link, packet) }
                }
            }
            RelayKind.RECEIPT, RelayKind.RETURN, RelayKind.UNAVAILABLE -> {
                val pending = route ?: return
                if (other == pending.from && part.id == pending.attempt &&
                    (part.kind == pending.kind || part.kind == RelayKind.UNAVAILABLE)) {
                    pending.result.complete(Result(body.takeIf { part.kind != RelayKind.UNAVAILABLE }))
                }
            }
        }
    }

    private suspend fun originate(link: ConnectionState, row: ChatMessage) {
        val sender = local() ?: return
        val relay = checkNotNull(link.peer).deviceId
        val peer = UUID.fromString(row.peer)
        val pin = contact(peer)?.fingerprint?.takeIf { it == row.peerPin } ?: return
        val card = readCard(peer, pin) ?: return
        val keys = crypto() ?: return
        val deletion = row.deletion == "PENDING"
        val issued = wall()
        val header = RelayHeader(UUID.randomUUID(), UUID.fromString(row.id), sender, peer, relay,
            row.created, issued, issued + RelayHeader.TTL_MS, deletion)
        val packet = withContext(Dispatchers.Default) {
            keys.seal(header, MessageEnvelope(header.id, sender, peer, row.created,
                row.body.takeUnless { deletion }, DeletionFrame.REQUEST.takeIf { deletion }), card)
        }
        var claimed = false
        var needsRetry = false
        try {
            withContext(NonCancellable) { claimed = delivery.claimRelay(row, pin) }
            if (!claimed || !allowed()) return
            mutableRouting.value = row.id
            expectIncoming(relay)
            val triedAt = elapsed()
            val work = row.seq to deletion
            val previous = tried[work]?.takeIf { triedAt - it.first < 120_000 }?.second ?: mutableSetOf()
            previous.add(relay)
            tried[work] = triedAt to previous
            if (tried.size > 64) tried.remove(tried.keys.first())
            needsRetry = previous.size >= 2 || !deletion && row.attempts >= 2
            val pending = Route(CompletableDeferred(), header.attempt, relay, RelayKind.RETURN)
            route = pending
            if (!send(link, RelayKind.SUBMIT, header.attempt, packet.encode(), row)) return
            val proof = withTimeoutOrNull(90_000) {
                while (delivery.relayStillAuthorized(row, pin) && allowed()) {
                    val result = withTimeoutOrNull(2_000) { pending.result.await() }
                    if (result != null) return@withTimeoutOrNull result.bytes
                }
                null
            } ?: return
            if (!header.valid(wall()) || contact(peer)?.fingerprint != pin) return
            val receipt = withContext(Dispatchers.Default) { RelayCrypto.verifyReceipt(packet, proof, card) } ?: return
            delivery.finishRelay(row, pin, receipt)
        } finally {
            if (claimed) withContext(NonCancellable) { delivery.releaseRelay(row, needsRetry) }
        }
    }

    private suspend fun forward(from: ConnectionState, packet: SealedRelay, bytes: ByteArray) {
        val header = packet.header
        val previous = checkNotNull(from.peer).deviceId
        val result = withTimeoutOrNull(55_000) {
            if (!allowed() || !header.valid(wall())) return@withTimeoutOrNull null
            val link = dial(header.recipient) ?: return@withTimeoutOrNull null
            if (!header.valid(wall()) || contact(header.sender)?.fingerprint != from.peerFingerprint) return@withTimeoutOrNull null
            val pending = Route(CompletableDeferred(), header.attempt, header.recipient, RelayKind.RECEIPT)
            route = pending
            if (!send(link, RelayKind.FORWARD, header.attempt, bytes)) return@withTimeoutOrNull null
            withTimeoutOrNull(16_000) { pending.result.await().bytes }
        }
        route = null
        if (!allowed() || !header.valid(wall()) || contact(previous)?.fingerprint != from.peerFingerprint) return
        val back = active()?.takeIf { it.peer?.deviceId == previous } ?: dial(previous) ?: return
        send(back, if (result == null) RelayKind.UNAVAILABLE else RelayKind.RETURN, header.attempt, result ?: byteArrayOf(1))
    }

    private suspend fun receiveAtDestination(link: ConnectionState, packet: SealedRelay) {
        val header = packet.header
        val sender = contact(header.sender) ?: return
        val card = readCard(header.sender, sender.fingerprint) ?: return
        val keys = crypto() ?: return
        val plain = withContext(Dispatchers.Default) { keys.open(packet, card) } ?: return
        if (!allowed() || !header.valid(wall()) || active()?.messagingSession != link.messagingSession) return
        val stored = delivery.receiveRelay(plain, sender) ?: return
        val proof = withContext(Dispatchers.Default) { keys.receipt(packet, stored) }
        send(link, RelayKind.RECEIPT, header.attempt, proof)
    }

    private fun start(block: suspend () -> Unit) {
        job = scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* A queues the original on a timeout. */ }
            finally {
                route = null
                mutableRouting.value = null
                expectIncoming(null)
            }
        }
    }

    private suspend fun contact(peer: UUID) = trust(peer)?.takeIf { !it.revoked && it.keyVersion == 1 }

    private suspend fun active(): ConnectionState? {
        val link = connection.value
        val peer = link.peer?.deviceId ?: return null
        if (!allowed() || link.messagingSession == null || link.finishing || !link.relaySupported ||
            link.transport != TransportKind.BLE || contact(peer)?.fingerprint != link.peerFingerprint) return null
        return link.takeIf { connection.value.messagingSession == link.messagingSession }
    }

    private suspend fun send(
        link: ConnectionState, kind: RelayKind, id: UUID, bytes: ByteArray, row: ChatMessage? = null,
    ): Boolean {
        val session = link.messagingSession ?: return false
        for (part in RelayPart.split(id, kind, bytes)) {
            if (active()?.messagingSession != session) return false
            val written = CompletableDeferred<Boolean>()
            val submit = { transmit(session, part.encode()) { written.complete(it) } }
            val submitted = if (row == null) submit() else delivery.submitRelay(row, checkNotNull(row.peerPin), submit)
            if (!submitted || withTimeoutOrNull(8_000) { written.await() } != true) return false
        }
        return true
    }

    private companion object { const val DAY_MS = 86_400_000L }
}
