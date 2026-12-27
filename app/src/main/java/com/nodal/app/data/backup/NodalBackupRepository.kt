package com.nodal.app.data.backup

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.nodal.app.data.connection.DeviceTlsIdentity
import com.nodal.app.data.local.DataStorePeerTrust
import com.nodal.app.data.local.IdentityDataStoreRepository
import com.nodal.app.data.messaging.Messages
import com.nodal.app.data.messaging.AttachmentFiles
import com.nodal.app.data.messaging.PendingBackupRestore
import com.nodal.app.domain.model.DeviceIdentity
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.time.Instant
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@Singleton
internal class NodalBackupRepository @Inject constructor(
    @ApplicationContext context: Context,
    private val identities: IdentityDataStoreRepository,
    private val trust: DataStorePeerTrust,
    private val messages: Messages,
    private val tls: DeviceTlsIdentity,
    private val attachments: AttachmentFiles = AttachmentFiles(context),
) {
    private val resolver = context.contentResolver
    private val operation = Mutex()

    suspend fun recover() = withContext(Dispatchers.IO) {
        operation.withLock { rollBackInterruptedRestore() }
    }

    suspend fun installation(): String = withContext(Dispatchers.IO) {
        installationId(checkNotNull(identities.observe().first().getOrThrow()))
    }

    suspend fun export(
        destination: Uri, credential: BackupContainer.Credential, expectedInstallation: String? = null,
    ) = withContext(Dispatchers.IO) {
        operation.withLock {
            check(messages.pendingRestore() == null)
            val payload = identities.withBackupProfile { profile ->
                if (expectedInstallation != null && expectedInstallation != installationId(profile.identity)) {
                    throw BackupInstallationChanged()
                }
                trust.withBackupContacts { contacts ->
                    val history = messages.backupHistory(profile.identity.deviceId.toString())
                    BackupSnapshotCodec.encode(BackupSnapshot(profile, contacts, history))
                }
            }
            try {
                require(destination.scheme == ContentResolver.SCHEME_CONTENT)
                val output = resolver.openOutputStream(destination, "wt") ?: throw IOException("No output stream")
                output.use { BackupContainer.write(it, payload, credential) }
            } finally {
                payload.fill(0)
            }
        }
    }

    suspend fun read(source: Uri, password: CharArray): BackupSnapshot = withContext(Dispatchers.IO) {
        require(source.scheme == ContentResolver.SCHEME_CONTENT)
        val input = resolver.openInputStream(source) ?: throw IOException("No input stream")
        val payload = input.use { BackupContainer.readPayload(it, password) }
        try {
            BackupSnapshotCodec.decode(payload.bytes, payload.schema)
        } finally {
            payload.bytes.fill(0)
        }
    }

    suspend fun restore(snapshot: BackupSnapshot, replaceConfirmed: Boolean) = withContext(Dispatchers.IO) {
        operation.withLock {
            check(messages.pendingRestore() == null)
            val previous = identities.currentBackupProfile()
            check(previous == null || replaceConfirmed) { "Replacement requires confirmation." }
            val profile = snapshot.profile
            val id = profile.identity.deviceId
            val generation = UUID.randomUUID()
            // Preserve local revocations and require renewed approval for every imported contact.
            val previousContacts = trust.observeContacts().first().values.toList()
            val tombstones = if (previous?.identity?.deviceId == id) previousContacts.filter { it.revoked } else emptyList()
            val contacts = (snapshot.contacts + tombstones).associateBy { it.id }.values.toList()
            require(contacts.size <= BackupSnapshotCodec.MAX_PEERS)
            val rollbackContacts = BackupSnapshotCodec.encodeContacts(previousContacts)
            // Keep the journal row comfortably within Android's cursor window.
            require(rollbackContacts.size <= 512 * 1024) { "Existing contacts exceed the restore journal limit." }
            val rollback = PendingBackupRestore(
                id = previous?.identity?.deviceId?.toString().orEmpty(),
                username = previous?.identity?.username.orEmpty(),
                created = previous?.identity?.createdAt?.toString().orEmpty(),
                revision = previous?.revision?.toString().orEmpty(),
                keyGeneration = previous?.identity?.keyGeneration?.toString().orEmpty(),
                contacts = rollbackContacts,
            )
            tls.newContext(id, generation)
            withContext(NonCancellable) {
                messages.stageRestore(rollback)
                try {
                    messages.replaceFromBackup(snapshot.history, id.toString()) {
                        trust.restoreContacts(contacts, requireApproval = true)
                        identities.restoreProfile(profile, generation)
                    }
                } catch (error: Exception) {
                    try {
                        rollBackInterruptedRestore()
                    } catch (recoveryError: Exception) {
                        error.addSuppressed(recoveryError)
                    }
                    throw error
                }
                // Metadata-only replacement owns no restored blobs. Clean files only after the Room commit.
                runCatching { attachments.disk.removeOrphans(messages.availableAttachments()) }
            }
        }
    }

    suspend fun recoveryPending(): Boolean = withContext(Dispatchers.IO) { messages.pendingRestore() != null }

    private fun installationId(identity: DeviceIdentity) = "${identity.deviceId}/${identity.keyGeneration}"

    private suspend fun rollBackInterruptedRestore() {
        val pending = messages.pendingRestore() ?: return
        val generation = pending.keyGeneration.takeIf(String::isNotEmpty)?.let(UUID::fromString)
        val profile = pending.id.takeIf(String::isNotEmpty)?.let { id ->
            BackupProfile(
                DeviceIdentity(UUID.fromString(id), pending.username, Instant.parse(pending.created), generation),
                UUID.fromString(pending.revision),
            )
        }
        trust.restoreContacts(BackupSnapshotCodec.decodeContacts(pending.contacts), requireApproval = false)
        identities.restoreProfile(profile, generation)
        messages.finishRestore()
    }
}

internal class BackupInstallationChanged : IOException()
