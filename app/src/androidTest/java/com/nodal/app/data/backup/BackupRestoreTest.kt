package com.nodal.app.data.backup

import android.content.Context
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nodal.app.data.connection.DeviceTlsIdentity
import com.nodal.app.data.connection.tlsPeer
import com.nodal.app.data.local.DataStorePeerTrust
import com.nodal.app.data.local.IdentityDataStoreRepository
import com.nodal.app.data.messaging.ChatMessage
import com.nodal.app.data.messaging.Conversation
import com.nodal.app.data.messaging.MessageDatabase
import com.nodal.app.data.messaging.PendingBackupRestore
import com.nodal.app.domain.model.DeviceIdentity
import com.nodal.app.domain.usecase.UsernameValidator
import java.io.File
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BackupRestoreTest {
    @Test fun realRestorePreservesIdsAndRequiresRenewedTrust() = runBlocking {
        fixture {
            val snapshot = snapshot()
            val owner = snapshot.profile.identity.deviceId
            val peer = snapshot.contacts.single()
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            try {
                assertNotNull(identity.initialize("Previous profile").getOrThrow())
                assertTrue(runCatching { repository.restore(snapshot, replaceConfirmed = false) }.isFailure)
                assertEquals("Previous profile", identity.observe().first().getOrThrow()?.username)

                repository.restore(snapshot, replaceConfirmed = true)
                val restored = checkNotNull(identity.observe().first().getOrThrow())
                assertEquals(owner, restored.deviceId)
                assertEquals(snapshot.history, db.messages().backupHistory(owner.toString()))
                assertTrue(checkNotNull(trust.read(peer.id)).revoked)
                assertFalse(repository.recoveryPending())

                val firstAlias = "nodal-tls-v1-$owner-${restored.keyGeneration}"
                keyStore.load(null)
                val first = tlsPeer(keyStore.getCertificate(firstAlias) as X509Certificate)
                repository.restore(snapshot, replaceConfirmed = true)
                val copy = checkNotNull(identity.observe().first().getOrThrow())
                keyStore.load(null)
                val second = tlsPeer(keyStore.getCertificate("nodal-tls-v1-$owner-${copy.keyGeneration}") as X509Certificate)
                assertEquals(first.id, second.id)
                assertNotEquals(first.fingerprint, second.fingerprint)
                assertEquals(snapshot.history, db.messages().backupHistory(owner.toString()))
                assertTrue(checkNotNull(trust.read(peer.id)).revoked)
            } finally {
                removeTestKeys(owner)
            }
        }
    }

    @Test fun startupRollsBackInterruptedRestoreAcrossRoomAndDataStore() = runBlocking {
        fixture {
            val original = snapshot()
            val incoming = snapshot()
            val owner = original.profile.identity.deviceId.toString()
            val priorPeer = original.contacts.single()
            val oldProfile = original.profile
            identity.restoreProfile(oldProfile, null)
            trust.restoreContacts(original.contacts, requireApproval = false)
            original.history.conversations.forEach { db.messages().remember(it) }
            original.history.messages.forEach { db.messages().insert(it) }
            db.messages().stageRestore(PendingBackupRestore(
                id = owner, username = oldProfile.identity.username, created = oldProfile.identity.createdAt.toString(),
                revision = oldProfile.revision.toString(), keyGeneration = "",
                contacts = BackupSnapshotCodec.encodeContacts(original.contacts),
            ))

            assertTrue(runCatching {
                db.messages().replaceFromBackup(incoming.history) {
                    trust.restoreContacts(incoming.contacts, requireApproval = true)
                    identity.restoreProfile(incoming.profile, UUID.randomUUID())
                    error("Simulated interruption before SQLite commit")
                }
            }.isFailure)
            assertTrue(repository.recoveryPending())
            assertEquals(original.history, db.messages().backupHistory(owner))
            repository.recover()
            repository.recover()
            assertFalse(repository.recoveryPending())
            assertEquals(oldProfile, identity.currentBackupProfile())
            assertEquals(priorPeer, trust.read(priorPeer.id))
            assertNull(trust.read(incoming.contacts.single().id))
            assertEquals(original.history, db.messages().backupHistory(owner))
        }
    }

    @Test fun restoringAnOlderSnapshotDoesNotRequeueALocallyDeletedBody() = runBlocking {
        fixture {
            val older = snapshot()
            val owner = older.profile.identity.deviceId
            val row = older.history.messages.single()
            try {
                repository.restore(older, replaceConfirmed = false)
                assertTrue(db.messages().deleteForMe(row.owner, row.peer, row.sender, row.id))
                repository.restore(older, replaceConfirmed = true)
                assertNull(db.messages().next(row.owner, row.peer).first())
                val known = checkNotNull(db.messages().find(row.sender, row.id))
                assertTrue(known.hidden)
                assertEquals("LOCAL", known.deletion)
                assertEquals("", known.body)
                assertTrue(db.messages().history(row.owner, row.peer, 10).first().isEmpty())
            } finally {
                removeTestKeys(owner)
            }
        }
    }

    @Test fun schedulingPausesOnPasswordChangeAndDisableRemovesCredential() = runBlocking {
        automationFixture { automation, scheduling, alias ->
            automation.configure("first backup password".toCharArray())
            automation.enable()
            assertEquals(1, scheduling.days)
            automation.frequency(7)
            assertEquals(7, scheduling.days)
            automation.configure("second backup password".toCharArray())
            assertNull(scheduling.days)
            assertFalse(automation.settings.value.enabled)
            automation.enable()
            automation.disable()
            assertNull(scheduling.days)
            assertFalse(automation.settings.value.configured)
            assertFalse(KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(alias))
        }
    }

    @Test fun scheduledBackupStopsWhenFolderGrantOrKeystoreKeyIsLost() = runBlocking {
        automationFixture { automation, scheduling, alias ->
            automation.configure("backup test password".toCharArray())
            automation.enable()
            scheduling.granted = false
            automation.runScheduled()
            assertFalse(automation.settings.value.enabled)
            assertNull(scheduling.days)
            assertTrue(automation.settings.value.status.orEmpty().contains("Folder access lost"))

            scheduling.granted = true
            automation.enable()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
            automation.runScheduled()
            assertFalse(automation.settings.value.enabled)
            assertNull(scheduling.days)
            assertTrue(automation.settings.value.status.orEmpty().contains("Backup key unavailable"))
        }
    }

    private class TestScheduling : BackupScheduling {
        var days: Int? = null
        var granted = true
        override fun schedule(days: Int): Boolean {
            this.days = days
            return true
        }
        override fun cancel() { days = null }
        override fun hasFolderGrant(uri: Uri) = granted
    }

    private suspend fun automationFixture(test: suspend (BackupAutomation, TestScheduling, String) -> Unit) {
        fixture {
            identity.initialize("Backup test profile").getOrThrow()
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val alias = "nodal-backup-test-${UUID.randomUUID()}"
            val prefs = context.getSharedPreferences(alias, Context.MODE_PRIVATE)
            prefs.edit().putString("folder", "content://test.backup/tree/test").commit()
            val scheduling = TestScheduling()
            val automation = BackupAutomation(context, repository, prefs, scheduling, alias)
            try {
                test(automation, scheduling, alias)
            } finally {
                automation.disable()
                context.deleteSharedPreferences(alias)
            }
        }
    }

    private data class Fixture(
        val identity: IdentityDataStoreRepository, val trust: DataStorePeerTrust,
        val db: MessageDatabase, val repository: NodalBackupRepository,
    )

    private suspend fun fixture(test: suspend Fixture.() -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val directory = File(context.cacheDir, "backup-test-${UUID.randomUUID()}").apply { mkdir() }
        fun prefs(name: String) = PreferenceDataStoreFactory.create(scope = scope) {
            File(directory, "$name.preferences_pb")
        }
        val identity = IdentityDataStoreRepository(prefs("identity"), UsernameValidator(), Clock.systemUTC(), UUID::randomUUID)
        val trust = DataStorePeerTrust(prefs("trust"))
        val db = Room.inMemoryDatabaseBuilder(context, MessageDatabase::class.java).build()
        try {
            Fixture(identity, trust, db, NodalBackupRepository(context, identity, trust,
                db.messages(), DeviceTlsIdentity())).test()
        } finally {
            db.close()
            scope.cancel()
            directory.deleteRecursively()
        }
    }

    private fun snapshot(): BackupSnapshot {
        val owner = UUID.randomUUID()
        val peer = UUID.randomUUID()
        val identity = BackupProfile(DeviceIdentity(owner, "Restored profile", Instant.EPOCH), UUID.randomUUID())
        val contact = com.nodal.app.domain.connection.PeerTrust(peer, "a".repeat(64), "Contact", false,
            1, 1, UUID.randomUUID().toString())
        val conversation = Conversation(owner.toString(), peer.toString(), "Contact")
        val message = ChatMessage(1, UUID.randomUUID().toString(), owner.toString(), peer.toString(),
            owner.toString(), peer.toString(), "Pending text", 1, 2, "QUEUED")
        return BackupSnapshot(identity, listOf(contact), BackupHistory(listOf(conversation), listOf(message), emptyList()))
    }

    private fun removeTestKeys(owner: UUID) {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.aliases().toList().filter { it.startsWith("nodal-tls-v1-$owner-") }.forEach(store::deleteEntry)
    }
}
