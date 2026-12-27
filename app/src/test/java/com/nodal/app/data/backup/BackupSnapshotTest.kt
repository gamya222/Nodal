package com.nodal.app.data.backup

import com.nodal.app.data.messaging.ChatMessage
import com.nodal.app.data.messaging.AttachmentRecord
import com.nodal.app.data.messaging.Conversation
import com.nodal.app.data.messaging.ConversationRead
import com.nodal.app.domain.connection.PeerTrust
import com.nodal.app.domain.model.DeviceIdentity
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BackupSnapshotTest {
    private val local = UUID.randomUUID()
    private val peer = UUID.randomUUID()
    private val profile = BackupProfile(DeviceIdentity(local, "Nodal user", Instant.EPOCH), UUID.randomUUID())
    private val contact = PeerTrust(peer, "a".repeat(64), "Existing contact", true, 1, 2, UUID.randomUUID().toString())
    private val conversation = Conversation(local.toString(), peer.toString(), contact.name)
    private val message = ChatMessage(1, UUID.randomUUID().toString(), local.toString(), peer.toString(),
        local.toString(), peer.toString(), "A queued message", 100, 200, "QUEUED")
    private val snapshot = BackupSnapshot(profile, listOf(contact),
        BackupHistory(listOf(conversation), listOf(message), listOf(ConversationRead(local.toString(), peer.toString(), 1))))

    @Test fun attachmentBackupKeepsMetadataAndDeliveryWithoutPretendingTheFileWasRestored() {
        val row = message.copy(body = "Attachment: a.txt", status = "ATTACHMENT", attempts = 1, peerPin = contact.fingerprint)
        val attachment = AttachmentRecord(row.sender, row.id, row.owner, row.peer, "a.txt", "text/plain", 11,
            "e".repeat(64), "DELIVERED", 11, available = true)
        val encoded = BackupSnapshotCodec.encode(snapshot.copy(history = snapshot.history.copy(messages = listOf(row), attachments = listOf(attachment))))
        val restored = BackupSnapshotCodec.decode(encoded)
        assertEquals(row, restored.history.messages.single())
        assertEquals(attachment.copy(available = false, archived = true), restored.history.attachments.single())
        val oldSchema = BackupContainer.DELETION_SCHEMA
        assertEquals(snapshot, BackupSnapshotCodec.decode(BackupSnapshotCodec.encode(snapshot, oldSchema), oldSchema))
    }

    @Test fun authenticatedSnapshotPreservesIdentityHistoryQueueAndRevocations() {
        val password = "some backup passphrase".toCharArray()
        val encoded = BackupSnapshotCodec.encode(snapshot)
        val file = ByteArrayOutputStream().apply { BackupContainer.write(this, encoded, password) }
        val payload = BackupContainer.read(file.toByteArray().inputStream(), password)
        assertEquals(snapshot, BackupSnapshotCodec.decode(payload))
    }

    @Test fun configuredCredentialProducesPasswordReadableBackups() {
        val password = "some backup passphrase".toCharArray()
        val payload = BackupSnapshotCodec.encode(snapshot)
        BackupContainer.credential(password).use { credential ->
            repeat(2) {
                val file = ByteArrayOutputStream().apply { BackupContainer.write(this, payload, credential) }
                assertEquals(snapshot, BackupSnapshotCodec.decode(BackupContainer.read(file.toByteArray().inputStream(), password)))
            }
        }
    }

    @Test fun changingCredentialsDoesNotChangeThePasswordForOldFiles() {
        val oldPassword = "old backup passphrase".toCharArray()
        val newPassword = "new backup passphrase".toCharArray()
        val payload = BackupSnapshotCodec.encode(snapshot)
        fun write(password: CharArray) = BackupContainer.credential(password).use { credential ->
            ByteArrayOutputStream().apply { BackupContainer.write(this, payload, credential) }.toByteArray()
        }
        val oldFile = write(oldPassword)
        val newFile = write(newPassword)
        assertEquals(snapshot, BackupSnapshotCodec.decode(BackupContainer.read(oldFile.inputStream(), oldPassword)))
        assertEquals(snapshot, BackupSnapshotCodec.decode(BackupContainer.read(newFile.inputStream(), newPassword)))
        assertThrows(javax.crypto.AEADBadTagException::class.java) {
            BackupContainer.read(oldFile.inputStream(), newPassword)
        }
    }

    @Test fun rejectsDuplicatesAndMissingConversationReferences() {
        val duplicate = snapshot.copy(history = snapshot.history.copy(messages = listOf(message, message.copy(seq = 2))))
        val missing = snapshot.copy(history = snapshot.history.copy(conversations = emptyList()))
        val duplicatedContact = snapshot.copy(contacts = listOf(contact, contact))
        for (invalid in listOf(duplicate, missing, duplicatedContact)) {
            assertThrows(IllegalArgumentException::class.java) { BackupSnapshotCodec.decode(BackupSnapshotCodec.encode(invalid)) }
        }
    }

    @Test fun authenticatedLegacySchemaStillRestoresMessages() {
        val password = "legacy backup passphrase".toCharArray()
        val schema = BackupContainer.LEGACY_SCHEMA
        val payload = BackupSnapshotCodec.encode(snapshot, schema)
        val file = BackupContainer.credential(password).use { key ->
            ByteArrayOutputStream().apply { BackupContainer.write(this, payload, key, schema) }.toByteArray()
        }
        val decoded = BackupContainer.readPayload(file.inputStream(), password)
        assertEquals(schema, decoded.schema)
        assertEquals(snapshot, BackupSnapshotCodec.decode(decoded.bytes, decoded.schema))
    }

    @Test fun deletionSnapshotsPreservePendingAndConfirmedStatesWithoutBodies() {
        val pending = message.copy(body = "", attempts = 1, status = "DELETED", deletion = "PENDING", peerPin = "a".repeat(64))
        val confirmed = pending.copy(seq = 2, id = UUID.randomUUID().toString(), deletion = "CONFIRMED", hidden = true)
        val deleted = snapshot.copy(history = snapshot.history.copy(messages = listOf(pending, confirmed)))
        assertEquals(deleted, BackupSnapshotCodec.decode(BackupSnapshotCodec.encode(deleted)))
        for (invalid in listOf(
            pending.copy(body = "Body must never accompany a marker"),
            pending.copy(peerPin = null),
            pending.copy(status = "QUEUED"),
            pending.copy(deletion = "UNSUPPORTED"),
        )) {
            val bad = deleted.copy(history = deleted.history.copy(messages = listOf(invalid, confirmed)))
            assertThrows(IllegalArgumentException::class.java) { BackupSnapshotCodec.decode(BackupSnapshotCodec.encode(bad)) }
        }
    }

    @Test fun aKnownTombstoneOverridesAnOlderBackupsQueuedBody() {
        val local = message.copy(body = "", status = "DELETED", deletion = "LOCAL", hidden = true)
        val merged = snapshot.history.preserveDeletions(listOf(local), listOf(conversation))
        assertEquals(local, merged.messages.single())
        val missing = BackupHistory(emptyList(), emptyList(), emptyList()).preserveDeletions(listOf(local), listOf(conversation))
        assertEquals(local, missing.messages.single())
        assertEquals(listOf(conversation), missing.conversations)
        val conflicting = snapshot.history.copy(messages = listOf(message.copy(created = message.created + 1)))
        assertThrows(IllegalStateException::class.java) { conflicting.preserveDeletions(listOf(local), listOf(conversation)) }
    }

    @Test fun refusesOversizedPayloadInsteadOfTruncating() {
        val large = message.copy(body = "x".repeat(452))
        val oversized = snapshot.copy(history = snapshot.history.copy(messages = List(40_000) { large }))
        assertThrows(IllegalArgumentException::class.java) { BackupSnapshotCodec.encode(oversized) }
    }
}
