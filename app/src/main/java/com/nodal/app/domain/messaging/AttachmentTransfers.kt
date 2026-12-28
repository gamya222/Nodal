package com.nodal.app.domain.messaging

import com.nodal.app.data.messaging.AttachmentDisk
import com.nodal.app.data.messaging.AttachmentRecord
import com.nodal.app.data.messaging.AttachmentSelection
import com.nodal.app.data.messaging.ChatMessage
import com.nodal.app.data.messaging.Conversation
import com.nodal.app.data.messaging.Messages
import com.nodal.app.domain.connection.ConnectionState
import com.nodal.app.domain.connection.TransportKind
import com.nodal.app.domain.messaging.AttachmentFrame.Op
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The activity's foreground owner. Each sender has at most one in-flight chunk. */
internal class AttachmentTransfers(
    private val scope: CoroutineScope,
    private val messages: Messages,
    private val disk: AttachmentDisk,
    private val local: () -> UUID?,
    private val connection: StateFlow<ConnectionState>,
    private val pin: suspend (UUID) -> String?,
    private val transmit: (UUID, AttachmentFrame, (Boolean) -> Unit) -> Boolean,
    private val prepareReceiverWifi: (UUID, UUID) -> Long?,
    private val startSenderWifi: suspend (UUID, UUID, Long) -> Boolean,
    private val wifiNeeded: (UUID, UUID) -> Unit,
    private val wifiFinished: (UUID) -> Unit,
) {
    private companion object { const val WRITE_MS = 20_000L }
    private fun trace(message: String) {
        if (com.nodal.app.BuildConfig.DEBUG) android.util.Log.d("NodalBleRate", message)
    }
    private fun elapsed(started: Long) = (System.nanoTime() - started) / 1_000_000


    private data class Link(val session: UUID, val owner: String, val peer: UUID, val fingerprint: String, val transport: TransportKind)
    private data class Incoming(val session: UUID, val sender: String, val id: String, var offset: Int = 0)
    private data class Exchange(val session: UUID, val id: UUID, val replies: Channel<AttachmentFrame>)
    private val packets = Channel<Pair<UUID, AttachmentFrame>>(64)
    private val diskLock = Mutex()
    private val initLock = Mutex()
    private val errorState = MutableStateFlow<String?>(null)
    val error = errorState.asStateFlow()
    private val changes = MutableStateFlow(0L)
    private var initialized = false
    private var recoveredOwner: String? = null
    private var incoming: Incoming? = null
    private var exchange: Exchange? = null
    private var senderJob: Job? = null
    private var offerJob: Job? = null
    private var offered = mutableSetOf<String>()
    private var notified = mutableMapOf<String, String>()
    private var wifiWork: Job? = null
    private var wifiTransfer: UUID? = null
    val busy get() = senderJob?.isActive == true || incoming != null || wifiWork?.isActive == true

    init {
        scope.launch {
            messages.availableAttachmentKeys().distinctUntilChanged().collect {
                try { initialize(); diskLock.withLock { withContext(Dispatchers.IO) { disk.removeOrphans(messages.availableAttachments()) } } }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { errorState.value = "Could not check attachment storage." }
            }
        }
        scope.launch {
            for ((session, frame) in packets) {
                try { handle(session, frame) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    val active = link(session) ?: continue
                    val record = messages.attachment(active.peer.toString(), frame.id.toString())
                    if (record?.state == "TRANSFERRING") failIncoming(active, record, frame.id)
                    errorState.value = "An attachment could not be saved or transferred."
                }
            }
        }
        scope.launch {
            connection.map { it.messagingSession }.distinctUntilChanged().collectLatest { id ->
                senderJob?.cancelAndJoin()
                offered = mutableSetOf()
                notified = mutableMapOf()
                incoming?.takeIf { it.session != id }?.let { previous ->
                    incoming = null
                    discardPartial(previous.sender, previous.id)
                    messages.attachment(previous.sender, previous.id)?.let { row ->
                        if (row.state == "TRANSFERRING") update(row, "ACCEPTED")
                    }
                }
                if (id == null) return@collectLatest
                val owner = local()?.toString() ?: return@collectLatest
                val peer = connection.value.peer?.deviceId ?: return@collectLatest
                initialize(owner)
                kotlinx.coroutines.flow.combine(messages.attachments(owner, peer.toString()), changes) { records, _ -> records }
                    .collect { records ->
                        try { schedule(id, records.filterNot { it.archived }) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { errorState.value = "Could not read the attachment queue." }
                    }
            }
        }
    }

    private suspend fun initialize(owner: String? = null) = initLock.withLock {
        if (!initialized) {
            withContext(Dispatchers.IO) { disk.removePartials() }
            initialized = true
        }
        if (owner != null && owner != recoveredOwner) {
            messages.restartReceivingAttachments(owner)
            messages.restartSendingAttachments(owner)
            recoveredOwner = owner
        }
    }

    fun receive(session: UUID, frame: AttachmentFrame) { packets.trySend(session to frame) }

    suspend fun send(conversation: Conversation, selection: AttachmentSelection, time: SendTime, source: () -> InputStream) {
        require(conversation.owner == local()?.toString())
        val fingerprint = pin(UUID.fromString(conversation.peer)) ?: error("Only trusted contacts can receive attachments.")
        initialize(conversation.owner)
        val id = UUID.randomUUID().toString()
        diskLock.withLock {
            try {
                val info = withContext(Dispatchers.IO) { disk.stage(conversation.owner, id, selection.name, selection.mime, source) }
                require(selection.size == null || selection.size == info.size.toLong()) { "The selected file changed. Select it again." }
                require(pin(UUID.fromString(conversation.peer)) == fingerprint) { "Contact trust changed." }
                val row = AttachmentRecord(conversation.owner, id, conversation.owner, conversation.peer,
                    info.name, info.mime, info.size, info.sha256, "OFFERED", available = true)
                val message = message(row, time.wall, fingerprint).copy(sendElapsed = time.elapsed, sendBoot = time.boot)
                check(messages.createAttachment(conversation, message, row)) { "Too many queued attachments." }
                trace("offer stored bytes=${info.size}")
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    if (messages.attachment(conversation.owner, id)?.available != true) disk.remove(conversation.owner, id)
                }
            }
        }
    }

    suspend fun accept(record: AttachmentRecord) {
        trace("accept action bytes=${record.size}")
        require(record.owner == local()?.toString() && record.sender == record.peer)
        require(pin(UUID.fromString(record.peer)) == messagePin(record)) { "Contact trust changed." }
        require(withContext(Dispatchers.IO) { disk.hasSpace(record.size) }) { "Not enough space for this attachment." }
        require(record.state == "OFFERED" || record.state == "RETRY")
        update(record, "ACCEPTED")
    }

    suspend fun retry(record: AttachmentRecord) {
        require(record.owner == local()?.toString() && record.sender == record.owner && record.available && record.state == "RETRY")
        require(pin(UUID.fromString(record.peer)) == messagePin(record)) { "Contact trust changed." }
        offered.remove(record.id)
        update(record, "OFFERED")
        changes.value++
    }

    suspend fun cancel(record: AttachmentRecord, reject: Boolean) {
        require(record.owner == local()?.toString())
        val current = messages.attachment(record.sender, record.id) ?: return
        if (current.state in setOf("DELIVERED", "REJECTED", "CANCELLED", "UNAVAILABLE")) return
        if (!update(current, if (reject) "REJECTED" else "CANCELLED", available = false)) return
        if (incoming?.id == record.id && incoming?.sender == record.sender) incoming = null
        discardPartial(record.sender, record.id)
        if (wifiTransfer?.toString() == record.id) wifiWork?.cancel()
        wifiFinished(UUID.fromString(record.id))
    }

    suspend fun deleted(sender: String, id: String) {
        if (incoming?.let { it.sender == sender && it.id == id } == true) incoming = null
        if (wifiTransfer?.toString() == id) wifiWork?.cancel()
        discardPartial(sender, id)
        wifiFinished(UUID.fromString(id))
    }

    suspend fun stop() {
        val jobs = listOfNotNull(senderJob, wifiWork, offerJob)
        jobs.forEach { it.cancel() }
        jobs.joinAll()
    }

    private suspend fun link(session: UUID): Link? {
        val s = connection.value
        val owner = local() ?: return null
        if (s.messagingSession != session || s.finishing || !s.attachmentSupported) return null
        val peer = s.peer?.deviceId ?: return null
        val fingerprint = s.peerFingerprint ?: return null
        val kind = s.transport ?: return null
        if (pin(peer) != fingerprint || connection.value.messagingSession != session) return null
        return Link(session, owner.toString(), peer, fingerprint, kind)
    }

    private suspend fun messagePin(record: AttachmentRecord) =
        messages.selectedMessage(record.owner, record.peer, record.sender, record.id)?.takeIf { it.deletion == null }?.peerPin

    private fun message(record: AttachmentRecord, created: Long, fingerprint: String) = ChatMessage(
        id = record.id, owner = record.owner, peer = record.peer, sender = record.sender,
        recipient = if (record.sender == record.owner) record.peer else record.owner,
        body = "Attachment: ${record.name}", created = created, stored = System.currentTimeMillis(), status = "ATTACHMENT", peerPin = fingerprint,
    )

    private suspend fun update(record: AttachmentRecord, state: String, progress: Int = 0, available: Boolean = record.available) =
        messages.changeAttachment(record.sender, record.id, record.state, state, progress, available) == 1

    private suspend fun discardPartial(sender: String, id: String) = diskLock.withLock {
        withContext(Dispatchers.IO) { disk.abandon(sender, id) }
    }

    private suspend fun sendFrame(link: Link, frame: AttachmentFrame): Boolean {
        if (link(link.session) != link) return false
        val done = CompletableDeferred<Boolean>()
        return transmit(link.session, frame) { done.complete(it) } && withTimeoutOrNull(WRITE_MS) { done.await() } == true
    }

    private suspend fun schedule(session: UUID, records: List<AttachmentRecord>) {
        val active = link(session) ?: return
        incoming?.takeIf { it.session == session }?.let { run ->
            if (records.none { it.sender == run.sender && it.id == run.id && it.state == "TRANSFERRING" }) {
                deleted(run.sender, run.id)
            }
        }
        val own = records.filter { it.sender == active.owner }
        if (senderJob?.isActive != true) {
            val next = own.firstOrNull { it.state == "ACCEPTED" && AttachmentPolicy.allowed(it.size, active.transport) }
            if (next != null) senderJob = scope.launch { transfer(active, next) }
        }
        if (offerJob?.isActive == true) return
        val offer = own.firstOrNull { it.available && it.state in setOf("OFFERED", "AWAITING") && it.id !in offered }
        val reply = records.firstOrNull {
            notified[it.id] != it.state && ((it.sender != active.owner && it.state in setOf("ACCEPTED", "REJECTED", "CANCELLED")) ||
                (it.sender == active.owner && it.state == "CANCELLED"))
        }
        if (offer == null && reply == null) return
        offerJob = scope.launch {
            try {
                if (offer != null) {
                    val message = messages.selectedMessage(offer.owner, offer.peer, offer.sender, offer.id)
                    if (message?.deletion == null && message?.peerPin == active.fingerprint && messages.markAttachmentOffer(offer)) {
                        offered += offer.id
                        if (!sendFrame(active, AttachmentFrame.Offer(UUID.fromString(offer.id), message.created, offer.info))) {
                            messages.attachment(offer.sender, offer.id)?.takeIf { it.state == "AWAITING" }?.let { update(it, "RETRY") }
                        }
                    } else offered += offer.id
                }
                if (reply != null && messagePin(reply) == active.fingerprint) {
                    notified[reply.id] = reply.state
                    reply(active, reply)
                } else if (reply != null) notified[reply.id] = reply.state
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { errorState.value = "Could not send the attachment request." }
            finally { offerJob = null; changes.value++ }
        }
    }

    private suspend fun reply(active: Link, row: AttachmentRecord) {
        if (link(active.session) != active) return
        if (messages.attachment(row.sender, row.id)?.state != row.state) return
        val id = UUID.fromString(row.id)
        val frame = when (row.state) {
            "ACCEPTED" -> {
                val hint = if (!AttachmentPolicy.allowed(row.size, active.transport)) {
                    prepareReceiverWifi(active.peer, id) ?: run {
                        update(row, "RETRY")
                        sendFrame(active, AttachmentFrame.Signal(id, Op.FAIL))
                        errorState.value = "Wi-Fi Direct is unavailable. Check connectivity and accept again to retry."
                        return
                    }
                } else null
                AttachmentFrame.Accept(id, hint)
            }
            "DELIVERED" -> {
                val exists = withContext(Dispatchers.IO) { disk.file(row.sender, row.id).length() == row.size.toLong() }
                if (!row.available || !exists) {
                    update(row, "RETRY", available = false)
                    AttachmentFrame.Signal(id, Op.FAIL)
                } else AttachmentFrame.Signal(id, Op.DELIVERED)
            }
            "REJECTED" -> AttachmentFrame.Signal(id, Op.REJECT)
            "CANCELLED" -> AttachmentFrame.Signal(id, Op.CANCEL)
            else -> return
        }
        sendFrame(active, frame)
    }

    private suspend fun handle(session: UUID, frame: AttachmentFrame) {
        val active = link(session) ?: return
        val id = frame.id.toString()
        val fromPeer = messages.attachment(active.peer.toString(), id)?.takeIf { it.owner == active.owner && it.peer == active.peer.toString() }
        val fromLocal = messages.attachment(active.owner, id)?.takeIf { it.peer == active.peer.toString() }
        if (frame is AttachmentFrame.Offer) {
            if (fromLocal != null) return
            val old = messages.find(active.peer.toString(), id)
            if (old != null) {
                if (old.owner != active.owner || old.peer != active.peer.toString() || old.created != frame.created ||
                    old.peerPin != active.fingerprint) return
                if (old.deletion != null || old.hidden || (fromPeer != null && fromPeer.info == frame.info && fromPeer.archived)) {
                    sendFrame(active, AttachmentFrame.Signal(frame.id, Op.CANCEL))
                } else if (fromPeer != null && fromPeer.info == frame.info) reply(active, fromPeer)
                return
            }
            val name = connection.value.peer?.username ?: return
            val row = AttachmentRecord(active.peer.toString(), id, active.owner, active.peer.toString(),
                frame.info.name, frame.info.mime, frame.info.size, frame.info.sha256, "OFFERED")
            if (!messages.createAttachment(Conversation(active.owner, active.peer.toString(), name),
                    message(row, frame.created, active.fingerprint), row)) sendFrame(active, AttachmentFrame.Signal(frame.id, Op.FAIL))
            else trace("offer received bytes=${row.size}")
            return
        }
        val row = (fromLocal ?: fromPeer) ?: return
        if (row.archived || messagePin(row) != active.fingerprint) return
        val outgoing = row.sender == active.owner
        when (frame) {
            is AttachmentFrame.Accept -> if (outgoing && row.state == "AWAITING") {
                if (!AttachmentPolicy.allowed(row.size, active.transport) && frame.wifiHint == null) {
                    update(row, "RETRY")
                } else if (update(row, "ACCEPTED") && !AttachmentPolicy.allowed(row.size, active.transport)) {
                    launchWifi(active, row, checkNotNull(frame.wifiHint))
                }
            }
            is AttachmentFrame.Chunk -> if (!outgoing && row.state == "TRANSFERRING" && AttachmentPolicy.allowed(row.size, active.transport)) {
                val run = incoming?.takeIf { it.session == session && it.sender == row.sender && it.id == row.id } ?: return
                val offset = diskLock.withLock { withContext(Dispatchers.IO) {
                    disk.append(row.sender, row.id, row.size, frame.offset, frame.bytes)
                } }
                if (run.offset == 0) trace("receiver first chunk stored bytes=${frame.bytes.size}")
                run.offset = offset
                if (offset == row.size || offset - row.progress >= 8192) update(row, "TRANSFERRING", offset)
                sendFrame(active, AttachmentFrame.Progress(frame.id, offset))
            }
            is AttachmentFrame.Progress -> if (outgoing) signalExchange(active, frame)
            is AttachmentFrame.Signal -> when (frame.op) {
                Op.START -> if (!outgoing && AttachmentPolicy.allowed(row.size, active.transport)) {
                    if (row.state == "DELIVERED" && row.available) { reply(active, row); return }
                    val previous = incoming
                    if (previous?.session == session && previous.sender == row.sender && previous.id == row.id) {
                        sendFrame(active, AttachmentFrame.Progress(frame.id, previous.offset)); return
                    }
                    if (previous != null || row.state != "ACCEPTED") {
                        sendFrame(active, AttachmentFrame.Signal(frame.id, Op.FAIL)); return
                    }
                    if (!update(row, "TRANSFERRING")) return
                    incoming = Incoming(session, row.sender, row.id)
                    diskLock.withLock { withContext(Dispatchers.IO) { disk.begin(row.sender, row.id, row.size) } }
                    if (active.transport == TransportKind.WIFI_DIRECT) wifiNeeded(active.peer, frame.id)
                    sendFrame(active, AttachmentFrame.Progress(frame.id, 0))
                }
                Op.COMPLETE -> if (!outgoing) {
                    if (row.state == "DELIVERED" && row.available) { reply(active, row); return }
                    val run = incoming?.takeIf { it.session == session && it.id == row.id && it.sender == row.sender } ?: return
                    val verifyStarted = System.nanoTime()
                    val saved = diskLock.withLock {
                        if (run.offset != row.size || !withContext(Dispatchers.IO) { disk.finish(row.sender, row.id, row.info) }) false
                        else if (link(session) == active && update(row, "DELIVERED", row.size, true)) true
                        else { withContext(Dispatchers.IO) { disk.remove(row.sender, row.id) }; false }
                    }
                    incoming = null
                    if (saved) {
                        trace("receiver verified and stored bytes=${row.size} verify_commit_ms=${elapsed(verifyStarted)}")
                        sendFrame(active, AttachmentFrame.Signal(frame.id, Op.DELIVERED))
                    } else failIncoming(active, row, frame.id)
                    wifiFinished(frame.id)
                }
                Op.DELIVERED -> if (outgoing && row.state in setOf("AWAITING", "TRANSFERRING", "ACCEPTED", "RETRY")) {
                    if (update(row, "DELIVERED", row.size)) signalExchange(active, frame)
                }
                Op.CANCEL, Op.REJECT, Op.FAIL -> {
                    if (row.state !in setOf("DELIVERED", "CANCELLED", "REJECTED", "UNAVAILABLE")) {
                        val state = when (frame.op) { Op.CANCEL -> "CANCELLED"; Op.REJECT -> "REJECTED"; else -> "RETRY" }
                        update(row, state, available = state == "RETRY" && row.available)
                    }
                    if (incoming?.id == row.id && incoming?.sender == row.sender) {
                        incoming = null
                        discardPartial(row.sender, row.id)
                    }
                    if (wifiTransfer == frame.id) wifiWork?.cancel()
                    wifiFinished(frame.id)
                    signalExchange(active, frame)
                }
                else -> Unit
            }
            is AttachmentFrame.Offer -> Unit
        }
    }

    private fun signalExchange(active: Link, frame: AttachmentFrame) {
        exchange?.takeIf { it.session == active.session && it.id == frame.id }?.replies?.trySend(frame)
    }

    private suspend fun failIncoming(active: Link, row: AttachmentRecord, id: UUID) {
        incoming = null
        diskLock.withLock { withContext(Dispatchers.IO) { disk.remove(row.sender, row.id) } }
        update(row, "RETRY")
        sendFrame(active, AttachmentFrame.Signal(id, Op.FAIL))
        wifiFinished(id)
    }

    private fun launchWifi(active: Link, record: AttachmentRecord, hint: Long) {
        val id = UUID.fromString(record.id)
        if (wifiWork?.isActive == true) {
            scope.launch { update(record.copy(state = "ACCEPTED"), "RETRY") }
            return
        }
        wifiTransfer = id
        wifiWork = scope.launch {
            try {
                if (!startSenderWifi(active.peer, id, hint)) {
                    update(record.copy(state = "ACCEPTED"), "RETRY")
                    errorState.value = "Wi-Fi Direct setup failed. The attachment can be retried."
                    sendFrame(active, AttachmentFrame.Signal(id, Op.FAIL))
                    wifiFinished(id)
                }
            } finally { wifiTransfer = null }
        }
    }

    private suspend fun transfer(active: Link, original: AttachmentRecord) {
        val id = UUID.fromString(original.id)
        val replies = Channel<AttachmentFrame>(8)
        val pending = Exchange(active.session, id, replies)
        try {
            if (!original.available || messagePin(original) != active.fingerprint || !update(original, "TRANSFERRING")) return
            exchange = pending
            if (active.transport == TransportKind.WIFI_DIRECT) wifiNeeded(active.peer, id)
            val started = System.nanoTime()
            if (!request(active, AttachmentFrame.Signal(id, Op.START), pending, 0)) return
            if (messages.attachment(original.sender, original.id)?.state == "DELIVERED") return
            val source = withContext(Dispatchers.IO) { RandomAccessFile(disk.file(original.sender, original.id), "r") }
            try {
                var offset = 0
                while (offset < original.size) {
                    val current = messages.attachment(original.sender, original.id) ?: return
                    if (current.state != "TRANSFERRING" || messagePin(current) != active.fingerprint) return
                    val bytes = ByteArray(minOf(AttachmentFrame.CHUNK_BYTES, original.size - offset))
                    withContext(Dispatchers.IO) { source.readFully(bytes) }
                    if (!request(active, AttachmentFrame.Chunk(id, offset, bytes), pending, offset + bytes.size)) return
                    if (offset == 0) trace("first chunk confirmed ms=${elapsed(started)} transport=${active.transport}")
                    offset += bytes.size
                    if (offset == original.size || offset - current.progress >= 8192) update(current, "TRANSFERRING", offset)
                }
                trace("last chunk confirmed bytes=$offset data_ms=${elapsed(started)}")
                val finalStarted = System.nanoTime()
                if (request(active, AttachmentFrame.Signal(id, Op.COMPLETE), pending, null)) {
                    trace("durable reply confirmed final_ms=${elapsed(finalStarted)} total_ms=${elapsed(started)}")
                }
            } finally { withContext(NonCancellable + Dispatchers.IO) { source.close() } }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { errorState.value = "The attachment source could not be read." }
        finally {
            if (exchange === pending) exchange = null
            replies.cancel()
            withContext(NonCancellable) {
                messages.attachment(original.sender, original.id)?.takeIf { it.state == "TRANSFERRING" }?.let {
                    if (update(it, "RETRY") && link(active.session) == active) {
                        transmit(active.session, AttachmentFrame.Signal(id, Op.FAIL)) {}
                    }
                }
                wifiFinished(id)
                senderJob = null
                changes.value++
            }
        }
    }

    private suspend fun request(active: Link, frame: AttachmentFrame, exchange: Exchange, offset: Int?): Boolean {
        repeat(2) { attempt ->
            if (attempt != 0) trace("attachment progress timeout, retransmitting once")
            if (!sendFrame(active, frame)) return false
            val result = withTimeoutOrNull(WRITE_MS) {
                while (true) {
                    when (val reply = exchange.replies.receive()) {
                        is AttachmentFrame.Progress -> if (offset != null && reply.offset == offset) return@withTimeoutOrNull true
                        is AttachmentFrame.Signal -> return@withTimeoutOrNull reply.op == Op.DELIVERED &&
                            (offset == null || frame is AttachmentFrame.Signal && frame.op == Op.START)
                        else -> Unit
                    }
                }
                @Suppress("UNREACHABLE_CODE") false
            }
            if (result != null) return result
        }
        return false
    }
}
