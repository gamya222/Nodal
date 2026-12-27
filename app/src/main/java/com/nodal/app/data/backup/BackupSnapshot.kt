package com.nodal.app.data.backup

import com.nodal.app.data.messaging.ChatMessage
import com.nodal.app.data.messaging.AttachmentRecord
import com.nodal.app.domain.messaging.AttachmentInfo
import com.nodal.app.data.messaging.Conversation
import com.nodal.app.data.messaging.ConversationRead
import com.nodal.app.domain.connection.PeerTrust
import com.nodal.app.domain.messaging.MessageEnvelope
import com.nodal.app.domain.model.DeviceIdentity
import com.nodal.app.domain.usecase.UsernameValidation
import com.nodal.app.domain.usecase.UsernameValidator
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.time.Instant
import java.util.UUID

internal data class BackupProfile(val identity: DeviceIdentity, val revision: UUID)
internal data class BackupHistory(
    val conversations: List<Conversation>,
    val messages: List<ChatMessage>,
    val markers: List<ConversationRead>,
    val attachments: List<AttachmentRecord> = emptyList(),
)
internal data class BackupSnapshot(val profile: BackupProfile, val contacts: List<PeerTrust>, val history: BackupHistory)

/** Keep deletions already known to this installation when replacing its own history with an older backup. */
internal fun BackupHistory.preserveDeletions(
    known: List<ChatMessage>, localConversations: List<Conversation>,
): BackupHistory {
    require(known.size <= BackupSnapshotCodec.MAX_MESSAGES)
    val restored = messages.associateByTo(linkedMapOf()) { it.sender to it.id }
    val peers = conversations.associateByTo(linkedMapOf()) { it.peer }
    val localNames = localConversations.associateBy { it.peer }
    var sequence = messages.maxOfOrNull { it.seq } ?: 0L
    for (marker in known) {
        val key = marker.sender to marker.id
        val old = restored[key]
        if (old != null && (old.owner != marker.owner || old.peer != marker.peer ||
                old.recipient != marker.recipient || old.created != marker.created)) {
            error("Backup conflicts with an existing deletion marker.")
        }
        if (marker.peer !in peers) peers[marker.peer] = checkNotNull(localNames[marker.peer])
        val advanced = old?.takeIf {
            it.deletion != null && (marker.deletion == "LOCAL" ||
                (it.peerPin == marker.peerPin && it.deletion == "CONFIRMED"))
        } ?: marker
        restored[key] = advanced.copy(seq = old?.seq ?: ++sequence, hidden = advanced.hidden || marker.hidden || old?.hidden == true)
    }
    require(restored.size <= BackupSnapshotCodec.MAX_MESSAGES && peers.size <= BackupSnapshotCodec.MAX_PEERS)
    return copy(conversations = peers.values.toList(), messages = restored.values.sortedBy { it.seq })
}

internal object BackupSnapshotCodec {
    const val MAX_PEERS = 10_000
    const val MAX_MESSAGES = 50_000
    private const val MAX_SEQUENCE = 1_000_000_000_000L
    private val fingerprint = Regex("[0-9a-f]{64}")
    private val outgoingStates = setOf("QUEUED", "SENDING", "SENT", "RETRY_REQUIRED", "DELIVERED")

    fun encode(snapshot: BackupSnapshot, schema: Int = BackupContainer.CURRENT_SCHEMA): ByteArray = boundedBytes {
        require(schema in BackupContainer.LEGACY_SCHEMA..BackupContainer.CURRENT_SCHEMA)
        val (profile, contacts, history) = snapshot
        writeUTF(profile.identity.deviceId.toString())
        writeUTF(profile.identity.username)
        writeUTF(profile.identity.createdAt.toString())
        writeUTF(profile.revision.toString())
        writeContacts(contacts)
        require(history.conversations.size <= MAX_PEERS && history.markers.size <= MAX_PEERS)
        require(history.messages.size <= MAX_MESSAGES)
        writeInt(history.conversations.size)
        history.conversations.forEach { writeUTF(it.peer); writeUTF(it.name) }
        writeInt(history.messages.size)
        history.messages.forEach {
            writeLong(it.seq)
            writeUTF(it.id)
            writeUTF(it.peer)
            writeBoolean(it.sender == it.owner)
            writeUTF(it.body)
            writeLong(it.created)
            writeLong(it.stored)
            writeUTF(it.status)
            writeInt(it.attempts)
            if (schema >= BackupContainer.DELETION_SCHEMA) {
                writeUTF(it.deletion.orEmpty())
                writeBoolean(it.hidden)
                writeUTF(it.peerPin.orEmpty())
            } else require(it.deletion == null && !it.hidden && it.peerPin == null)
        }
        writeInt(history.markers.size)
        history.markers.forEach { writeUTF(it.peer); writeLong(it.readThrough) }
        require(history.attachments.size <= MAX_MESSAGES)
        if (schema == BackupContainer.CURRENT_SCHEMA) {
            writeInt(history.attachments.size)
            history.attachments.forEach { row ->
                writeUTF(row.sender); writeUTF(row.id); writeUTF(row.name); writeUTF(row.mime)
                writeInt(row.size); writeUTF(row.hash); writeUTF(row.state); writeInt(row.progress)
            }
        } else require(history.attachments.isEmpty())
    }

    fun decode(payload: ByteArray, schema: Int = BackupContainer.CURRENT_SCHEMA): BackupSnapshot = parse(payload) {
        require(schema in BackupContainer.LEGACY_SCHEMA..BackupContainer.CURRENT_SCHEMA)
        val identity = DeviceIdentity(uuid(), readUTF(), Instant.parse(readUTF()))
        require(UsernameValidator().validate(identity.username) == UsernameValidation.Valid(identity.username))
        val profile = BackupProfile(identity, uuid())
        val owner = identity.deviceId.toString()
        val contacts = readContacts().also { require(it.none { peer -> peer.id == identity.deviceId }) }
        val peers = mutableSetOf<String>()
        val conversations = rows(MAX_PEERS) {
            val peer = uuid().toString()
            val name = readUTF()
            require(peer != owner && peers.add(peer) && validName(name))
            Conversation(owner, peer, name)
        }
        val unique = mutableSetOf<Pair<String, String>>()
        var lastSequence = 0L
        val messages = rows(MAX_MESSAGES) {
            val seq = readLong()
            val id = uuid().toString()
            val peer = uuid().toString()
            val outgoing = readBoolean()
            val body = readUTF()
            val created = readLong()
            val stored = readLong()
            val status = readUTF()
            val attempts = readInt()
            val sender = if (outgoing) owner else peer
            val recipient = if (outgoing) peer else owner
            require(seq > lastSequence && seq <= MAX_SEQUENCE && peer in peers)
            require(unique.add(sender to id))
            require(created >= 0 && stored >= 0 && attempts >= 0)
            val current = schema >= BackupContainer.DELETION_SCHEMA
            val deletion = if (current) readUTF().takeIf(String::isNotEmpty) else null
            val hidden = current && readBoolean()
            val pin = if (current) readUTF().takeIf(String::isNotEmpty) else null
            require(pin == null || fingerprint.matches(pin))
            if (deletion == null) {
                require(!hidden && MessageEnvelope.valid(body))
                require((schema == BackupContainer.CURRENT_SCHEMA && status == "ATTACHMENT") ||
                    if (outgoing) status in outgoingStates else status == "RECEIVED" && attempts == 0)
                require(status != "DELIVERED" || attempts > 0)
            } else {
                require(status == "DELETED" && body.isEmpty())
                require(when (deletion) {
                    "LOCAL" -> hidden
                    "CANCELED" -> outgoing && attempts == 0
                    "PENDING", "UNCONFIRMED", "CONFIRMED", "REJECTED" -> outgoing && attempts > 0 && pin != null
                    "EARLY", "REMOTE" -> !outgoing && pin != null
                    else -> false
                })
            }
            lastSequence = seq
            ChatMessage(seq, id, owner, peer, sender, recipient, body, created, stored, status, attempts,
                deletion, hidden, pin)
        }
        val marked = mutableSetOf<String>()
        val markers = rows(MAX_PEERS) {
            val peer = uuid().toString()
            val through = readLong()
            require(peer in peers && marked.add(peer) && through in 0..lastSequence)
            ConversationRead(owner, peer, through)
        }
        val byKey = messages.associateBy { it.sender to it.id }
        val keys = hashSetOf<Pair<String, String>>()
        val attachments = if (schema == BackupContainer.CURRENT_SCHEMA) rows(MAX_MESSAGES) {
            val sender = uuid().toString()
            val id = uuid().toString()
            val message = checkNotNull(byKey[sender to id])
            require(keys.add(sender to id) && (message.status == "ATTACHMENT" || message.deletion != null))
            val info = AttachmentInfo(readUTF(), readUTF(), readInt(), readUTF())
            val state = readUTF()
            val progress = readInt()
            require(info.valid() && progress in 0..info.size && (state != "DELIVERED" || progress == info.size))
            require(state in setOf("OFFERED", "AWAITING", "ACCEPTED", "TRANSFERRING", "DELIVERED", "REJECTED", "CANCELLED", "RETRY"))
            AttachmentRecord(sender, id, owner, message.peer, info.name, info.mime, info.size, info.sha256, state, progress,
                available = false, archived = true)
        } else emptyList()
        require(messages.none { it.status == "ATTACHMENT" && (it.sender to it.id) !in keys })
        BackupSnapshot(profile, contacts, BackupHistory(conversations, messages, markers, attachments))
    }

    fun encodeContacts(contacts: List<PeerTrust>) = boundedBytes { writeContacts(contacts) }
    fun decodeContacts(bytes: ByteArray) = parse(bytes) { readContacts() }

    private fun DataOutputStream.writeContacts(contacts: List<PeerTrust>) {
        require(contacts.size <= MAX_PEERS)
        writeInt(contacts.size)
        for (contact in contacts) {
            writeUTF(contact.id.toString())
            writeUTF(contact.fingerprint)
            writeUTF(contact.name)
            writeBoolean(contact.revoked)
            writeLong(contact.created)
            writeLong(contact.updated)
            writeUTF(contact.revision)
            writeInt(contact.keyVersion)
        }
    }

    private fun DataInputStream.readContacts(): List<PeerTrust> {
        val ids = mutableSetOf<UUID>()
        return rows(MAX_PEERS) {
            val id = uuid()
            val pin = readUTF()
            val name = readUTF()
            val revoked = readBoolean()
            val created = readLong()
            val updated = readLong()
            val revision = uuid().toString()
            val version = readInt()
            require(ids.add(id) && created >= 0 && updated >= 0)
            require((version == 1 && fingerprint.matches(pin) && validName(name)) ||
                (revoked && version == 0 && pin.isEmpty() && name.isEmpty()))
            PeerTrust(id, pin, name, revoked, created, updated, revision, version)
        }
    }

    private fun validName(name: String) = name.length <= 64 && name.none { it.isISOControl() }

    private fun DataInputStream.uuid(): UUID {
        val value = readUTF()
        return UUID.fromString(value).also { require(it.toString() == value) }
    }

    private fun <T> DataInputStream.rows(limit: Int, row: DataInputStream.() -> T): List<T> {
        val count = readInt()
        require(count in 0..limit)
        return List(count) { row() }
    }

    private fun <T> parse(bytes: ByteArray, read: DataInputStream.() -> T): T {
        require(bytes.size in 1..BackupContainer.MAX_PAYLOAD)
        return DataInputStream(bytes.inputStream()).use { input ->
            read(input).also { require(input.read() == -1) }
        }
    }

    private fun boundedBytes(write: DataOutputStream.() -> Unit): ByteArray {
        val buffer = object : ByteArrayOutputStream() {
            override fun write(b: Int) {
                require(count < BackupContainer.MAX_PAYLOAD) { "Backup exceeds 16 MiB." }
                super.write(b)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                require(len <= BackupContainer.MAX_PAYLOAD - count) { "Backup exceeds 16 MiB." }
                super.write(b, off, len)
            }
        }
        DataOutputStream(buffer).use(write)
        return buffer.toByteArray()
    }
}
