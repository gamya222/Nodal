package com.nodal.app.data.backup

import com.nodal.app.data.messaging.ChatMessage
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

    @Test fun refusesOversizedPayloadInsteadOfTruncating() {
        val large = message.copy(body = "x".repeat(452))
        val oversized = snapshot.copy(history = snapshot.history.copy(messages = List(40_000) { large }))
        assertThrows(IllegalArgumentException::class.java) { BackupSnapshotCodec.encode(oversized) }
    }
}
