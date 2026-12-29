package com.nodal.app.data.messaging

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.nodal.app.domain.messaging.MessageEnvelope
import com.nodal.app.domain.messaging.DeletionFrame
import com.nodal.app.domain.messaging.DeletionWindow
import com.nodal.app.domain.messaging.SendTime
import com.nodal.app.domain.messaging.AttachmentInfo
import com.nodal.app.data.backup.preserveDeletions
import com.nodal.app.data.backup.BackupHistory
import com.nodal.app.data.backup.BackupSnapshotCodec
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.Flow
import java.util.UUID
import javax.inject.Singleton

@Entity(primaryKeys = ["owner", "peer"])
internal data class Conversation(val owner: String, val peer: String, val name: String)

@Entity(primaryKeys = ["owner", "peer"])
internal data class ConversationRead(val owner: String, val peer: String, val readThrough: Long)

internal data class ConversationSummary(
    @Embedded val conversation: Conversation,
    val preview: String?, val lastMessageAt: Long?, val unread: Int, val pending: Boolean, val failed: Boolean,
)

@Entity(indices = [Index(value = ["sender", "id"], unique = true), Index(value = ["owner", "peer", "seq"])])
internal data class ChatMessage(
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
    val id: String, val owner: String, val peer: String, val sender: String, val recipient: String,
    val body: String, val created: Long, val stored: Long, val status: String, val attempts: Int = 0,
    val deletion: String? = null,
    @ColumnInfo(defaultValue = "0") val hidden: Boolean = false,
    val peerPin: String? = null,
    val sendElapsed: Long? = null,
    val sendBoot: Int? = null,
) {
    fun envelope() = MessageEnvelope(UUID.fromString(id), UUID.fromString(sender), UUID.fromString(recipient),
        created, body.takeIf { deletion == null }, if (deletion == "PENDING") DeletionFrame.REQUEST else null)

    fun canDeleteForEveryone(now: SendTime, trustedPin: String?) = sender == owner && deletion == null &&
        DeletionWindow.eligible(created, sendElapsed, sendBoot, now) &&
        (attempts == 0 || (trustedPin != null && (peerPin == null || peerPin == trustedPin)))
}

@Entity
internal data class PendingBackupRestore(
    @PrimaryKey val slot: Int = 1,
    val id: String,
    val username: String,
    val created: String,
    val revision: String,
    val keyGeneration: String,
    val contacts: ByteArray,
)

@Entity(primaryKeys = ["sender", "id"], indices = [Index(value = ["owner", "peer"])])
internal data class AttachmentRecord(
    val sender: String, val id: String, val owner: String, val peer: String,
    val name: String, val mime: String, val size: Int, val hash: String,
    val state: String, val progress: Int = 0, val available: Boolean = false, val archived: Boolean = false,
) {
    val info get() = AttachmentInfo(name, mime, size, hash)
}

@Dao
internal abstract class Messages {
    @Insert(onConflict = OnConflictStrategy.ABORT) abstract suspend fun insertAttachment(record: AttachmentRecord)
    @Query("SELECT * FROM AttachmentRecord WHERE owner=:owner AND peer=:peer")
    abstract fun attachments(owner: String, peer: String): Flow<List<AttachmentRecord>>
    @Query("SELECT * FROM AttachmentRecord WHERE sender=:sender AND id=:id")
    abstract suspend fun attachment(sender: String, id: String): AttachmentRecord?
    @Query("SELECT * FROM AttachmentRecord WHERE owner=:owner ORDER BY sender,id LIMIT :limit")
    abstract suspend fun backupAttachments(owner: String, limit: Int): List<AttachmentRecord>
    @Query("SELECT * FROM AttachmentRecord WHERE available=1")
    abstract suspend fun availableAttachments(): List<AttachmentRecord>
    @Query("SELECT sender || '-' || id FROM AttachmentRecord WHERE available=1 ORDER BY sender,id")
    abstract fun availableAttachmentKeys(): Flow<List<String>>
    @Query("SELECT COUNT(*) FROM AttachmentRecord WHERE sender=:sender AND owner=:owner AND archived=0 AND state IN ('OFFERED','AWAITING','ACCEPTED','TRANSFERRING','RETRY')")
    abstract suspend fun pendingAttachmentCount(owner: String, sender: String): Int
    @Query("""UPDATE AttachmentRecord SET state=:state, progress=:progress, available=:available
        WHERE sender=:sender AND id=:id AND state=:expected AND archived=0 AND EXISTS
        (SELECT 1 FROM ChatMessage m WHERE m.sender=:sender AND m.id=:id AND m.deletion IS NULL AND m.hidden=0)""")
    abstract suspend fun changeAttachment(sender: String, id: String, expected: String, state: String, progress: Int, available: Boolean): Int
    @Query("DELETE FROM AttachmentRecord WHERE sender=:sender AND id=:id")
    abstract suspend fun eraseAttachment(sender: String, id: String)
    @Query("UPDATE AttachmentRecord SET state='ACCEPTED', progress=0 WHERE owner=:owner AND sender!=owner AND archived=0 AND state='TRANSFERRING'")
    abstract suspend fun restartReceivingAttachments(owner: String)
    @Query("UPDATE AttachmentRecord SET state='RETRY', progress=0 WHERE owner=:owner AND sender=owner AND archived=0 AND state IN ('ACCEPTED','TRANSFERRING')")
    abstract suspend fun restartSendingAttachments(owner: String)
    @Query("UPDATE ChatMessage SET attempts=MAX(attempts,1) WHERE sender=:sender AND id=:id AND deletion IS NULL")
    abstract suspend fun markAttachmentOffered(sender: String, id: String): Int
    @Query("DELETE FROM AttachmentRecord") abstract suspend fun deleteAttachments()

    @Transaction open suspend fun createAttachment(conversation: Conversation, message: ChatMessage, record: AttachmentRecord): Boolean {
        require(message.owner == conversation.owner && message.peer == conversation.peer && record.owner == message.owner &&
            record.peer == message.peer && record.sender == message.sender && record.id == message.id && record.info.valid())
        if (pendingAttachmentCount(message.owner, message.sender) >= 16) return false
        remember(conversation)
        if (insert(message) == -1L) return false
        insertAttachment(record)
        return true
    }

    @Transaction open suspend fun markAttachmentOffer(record: AttachmentRecord): Boolean =
        changeAttachment(record.sender, record.id, record.state, "AWAITING", 0, record.available) == 1 &&
            markAttachmentOffered(record.sender, record.id) == 1

    @Upsert abstract suspend fun remember(conversation: Conversation)
    @Query("SELECT * FROM Conversation WHERE owner=:owner ORDER BY name,peer")
    abstract fun conversations(owner: String): Flow<List<Conversation>>
    @Query("""
        SELECT c.*, CASE WHEN latest.deletion IS NOT NULL THEN 'Message deleted' ELSE latest.body END AS preview,
          latest.stored AS lastMessageAt,
          (SELECT COUNT(*) FROM ChatMessage m WHERE m.owner=c.owner AND m.peer=c.peer
            AND m.sender=c.peer AND m.deletion IS NULL AND m.seq>COALESCE(r.readThrough,0)) AS unread,
          EXISTS(SELECT 1 FROM ChatMessage m WHERE m.owner=c.owner AND m.peer=c.peer
            AND m.sender=c.owner AND m.hidden=0 AND (m.status IN ('QUEUED','SENDING','SENT') OR m.deletion='PENDING')) AS pending,
          EXISTS(SELECT 1 FROM ChatMessage m WHERE m.owner=c.owner AND m.peer=c.peer
            AND m.sender=c.owner AND m.hidden=0 AND (m.status='RETRY_REQUIRED' OR m.deletion IN ('UNCONFIRMED','REJECTED'))) AS failed
        FROM Conversation c
        LEFT JOIN ConversationRead r ON r.owner=c.owner AND r.peer=c.peer
        LEFT JOIN ChatMessage latest ON latest.seq=(SELECT MAX(m.seq) FROM ChatMessage m WHERE m.owner=c.owner AND m.peer=c.peer AND m.hidden=0)
        WHERE c.owner=:owner ORDER BY latest.seq DESC,c.name,c.peer
    """)
    abstract fun summaries(owner: String): Flow<List<ConversationSummary>>
    @Query("""
        INSERT INTO ConversationRead(owner,peer,readThrough) VALUES(:owner,:peer,:through)
        ON CONFLICT(owner,peer) DO UPDATE SET readThrough=MAX(readThrough,excluded.readThrough)
    """)
    abstract suspend fun markRead(owner: String, peer: String, through: Long)
    @Query("SELECT * FROM Conversation WHERE owner=:owner AND peer=:peer")
    abstract suspend fun known(owner: String, peer: String): Conversation?
    @Query("SELECT * FROM ChatMessage WHERE owner=:owner AND peer=:peer AND hidden=0 ORDER BY seq DESC LIMIT :limit")
    abstract fun history(owner: String, peer: String, limit: Int): Flow<List<ChatMessage>>
    @Insert(onConflict = OnConflictStrategy.IGNORE) abstract suspend fun insert(message: ChatMessage): Long
    @Query("SELECT * FROM ChatMessage WHERE sender=:sender AND id=:id")
    abstract suspend fun find(sender: String, id: String): ChatMessage?
    @Query("SELECT * FROM ChatMessage WHERE owner=:owner AND peer=:peer AND sender=:owner AND status='QUEUED' ORDER BY seq LIMIT 1")
    abstract fun next(owner: String, peer: String): Flow<ChatMessage?>
    @Query("UPDATE ChatMessage SET status='QUEUED' WHERE owner=:owner AND peer=:peer AND sender=:owner AND status IN ('SENDING','SENT','RETRY_REQUIRED')")
    abstract suspend fun resume(owner: String, peer: String)
    @Query("UPDATE ChatMessage SET status=:toStatus,attempts=attempts+:inc WHERE seq=:seq AND status=:fromStatus")
    abstract suspend fun transition(seq: Long, fromStatus: String, toStatus: String, inc: Int = 0): Int
    @Query("UPDATE ChatMessage SET status='QUEUED' WHERE owner=:owner AND peer=:peer AND sender=:owner AND status IN ('SENT','SENDING')")
    abstract suspend fun interrupted(owner: String, peer: String)

    @Query("UPDATE ChatMessage SET status='QUEUED' WHERE owner=:owner AND sender=:owner AND status IN ('SENT','SENDING') AND deletion IS NULL AND hidden=0")
    abstract suspend fun recoverInterruptedSends(owner: String)
    @Query("SELECT status FROM ChatMessage WHERE seq=:seq")
    abstract fun status(seq: Long): Flow<String?>
    @Query("UPDATE ChatMessage SET status='DELIVERED' WHERE sender=:local AND owner=:local AND peer=:peer AND recipient=:peer AND id=:id AND attempts>0 AND deletion IS NULL AND (peerPin IS NULL OR peerPin=:pin) AND status IN ('QUEUED','SENDING','SENT','RETRY_REQUIRED')")
    abstract suspend fun acknowledge(local: String, peer: String, id: String, pin: String? = null)

    @Query("""
        SELECT * FROM ChatMessage WHERE owner=:owner AND peer=:peer AND sender=:owner
        AND ((status='QUEUED' AND (peerPin IS NULL OR peerPin=:pin)) OR (deletion='PENDING' AND peerPin=:deletionPin))
        ORDER BY CASE WHEN deletion='PENDING' THEN 0 ELSE 1 END, seq LIMIT 1
    """)
    abstract fun nextWork(owner: String, peer: String, pin: String?, deletionPin: String? = pin): Flow<ChatMessage?>
    @Query("SELECT * FROM ChatMessage WHERE owner=:owner AND peer=:peer AND sender=:owner AND deletion='PENDING' AND peerPin=:pin ORDER BY seq LIMIT 1")
    abstract fun nextDeletion(owner: String, peer: String, pin: String?): Flow<ChatMessage?>

    @Query("UPDATE ChatMessage SET status='SENDING', attempts=attempts+1, peerPin=COALESCE(peerPin,:pin) WHERE seq=:seq AND status='QUEUED' AND (peerPin IS NULL OR peerPin=:pin)")
    abstract suspend fun claimSend(seq: Long, pin: String?): Int

    @Query("""
        SELECT * FROM ChatMessage WHERE owner=:owner AND sender=:owner AND recipient=peer AND peer!=:excluded
        AND peerPin IS NOT NULL AND (deletion='PENDING' OR
           (created>=:since AND status='QUEUED' AND deletion IS NULL AND hidden=0))
        ORDER BY CASE WHEN deletion='PENDING' THEN 0 ELSE 1 END, seq LIMIT 16
    """)
    abstract suspend fun relayWork(owner: String, excluded: String, since: Long): List<ChatMessage>

    @Query("""
        SELECT EXISTS(SELECT 1 FROM ChatMessage WHERE owner=:owner AND peer=:peer AND sender=:owner
            AND (deletion='PENDING' OR (hidden=0 AND status IN ('QUEUED','SENDING','SENT'))))
    """)
    abstract suspend fun directPending(owner: String, peer: String): Boolean
    @Query("SELECT * FROM ChatMessage WHERE owner=:owner AND peer=:peer AND seq=:seq")
    abstract suspend fun selected(owner: String, peer: String, seq: Long): ChatMessage?
    @Query("SELECT * FROM ChatMessage WHERE owner=:owner AND peer=:peer AND sender=:sender AND id=:id")
    abstract suspend fun selectedMessage(owner: String, peer: String, sender: String, id: String): ChatMessage?
    @Query("SELECT deletion FROM ChatMessage WHERE seq=:seq")
    abstract fun deletionState(seq: Long): Flow<String?>
    @Query("UPDATE ChatMessage SET deletion='PENDING' WHERE owner=:owner AND peer=:peer AND peerPin=:pin AND deletion='UNCONFIRMED'")
    abstract suspend fun resumeDeletions(owner: String, peer: String, pin: String)
    @Query("UPDATE ChatMessage SET deletion='UNCONFIRMED' WHERE seq=:seq AND deletion='PENDING'")
    abstract suspend fun deletionUnconfirmed(seq: Long)
    @Query("""
        UPDATE ChatMessage SET deletion='CONFIRMED'
        WHERE owner=:owner AND sender=:owner AND peer=:peer AND recipient=:peer AND id=:id AND created=:created
        AND peerPin=:pin AND deletion IN ('PENDING','UNCONFIRMED')
    """)
    abstract suspend fun confirmDeletion(owner: String, peer: String, id: String, created: Long, pin: String)
    @Query("""
        UPDATE ChatMessage SET deletion='REJECTED'
        WHERE owner=:owner AND sender=:owner AND peer=:peer AND recipient=:peer AND id=:id AND created=:created
        AND peerPin=:pin AND deletion='PENDING'
    """)
    abstract suspend fun rejectDeletion(owner: String, peer: String, id: String, created: Long, pin: String)
    @Query("UPDATE ChatMessage SET body='', status='DELETED', deletion=:state, hidden=:hidden, peerPin=:pin, sendElapsed=NULL, sendBoot=NULL WHERE seq=:seq")
    abstract suspend fun eraseRow(seq: Long, state: String, hidden: Boolean, pin: String?)

    private suspend fun erase(row: ChatMessage, state: String, hidden: Boolean, pin: String?) {
        eraseRow(row.seq, state, hidden, pin)
        eraseAttachment(row.sender, row.id)
    }
    @Query("SELECT COUNT(*) FROM ChatMessage WHERE owner=:owner AND peer=:peer AND deletion='EARLY'")
    abstract suspend fun earlyDeletions(owner: String, peer: String): Int

    @Transaction open suspend fun deleteForMe(owner: String, peer: String, sender: String, id: String): Boolean {
        val row = selectedMessage(owner, peer, sender, id) ?: return false
        erase(row, row.deletion ?: "LOCAL", true, row.peerPin)
        return true
    }

    @Transaction open suspend fun deleteForEveryone(owner: String, peer: String, id: String, now: SendTime, pin: String?): Boolean {
        val row = selectedMessage(owner, peer, owner, id) ?: return false
        if (!row.canDeleteForEveryone(now, pin)) return false
        erase(row, if (row.attempts == 0) "CANCELED" else "PENDING", false, row.peerPin ?: pin)
        return true
    }

    @Transaction open suspend fun receiveDeletion(conversation: Conversation, request: MessageEnvelope, fingerprint: String): Boolean {
        val id = request.id.toString()
        val sender = request.sender.toString()
        val local = request.recipient.toString()
        if (request.deletion != DeletionFrame.REQUEST || request.text != null ||
            local != conversation.owner || sender != conversation.peer || sender == local || request.created < 0) return false
        val row = find(sender, id)
        if (row != null) {
            if (row.owner != local || row.peer != sender || row.recipient != local ||
                row.created != request.created || row.peerPin != fingerprint) return false
            if (row.deletion !in setOf("EARLY", "REMOTE")) erase(row, "REMOTE", row.hidden, fingerprint)
            return true
        }
        if (find(local, id) != null || earlyDeletions(local, sender) >= 128) return false
        remember(conversation)
        return insert(ChatMessage(id = id, owner = local, peer = sender, sender = sender, recipient = local,
            body = "", created = request.created, stored = System.currentTimeMillis(), status = "DELETED",
            deletion = "EARLY", peerPin = fingerprint)) != -1L
    }

    @Query("SELECT * FROM ChatMessage WHERE owner=:owner AND deletion IS NOT NULL ORDER BY seq LIMIT :limit")
    abstract suspend fun knownDeletions(owner: String, limit: Int): List<ChatMessage>
    @Query("SELECT * FROM Conversation WHERE owner=:owner ORDER BY peer LIMIT :limit")
    abstract suspend fun backupConversations(owner: String, limit: Int): List<Conversation>
    @Query("SELECT * FROM ChatMessage WHERE owner=:owner ORDER BY seq LIMIT :limit")
    abstract suspend fun backupMessages(owner: String, limit: Int): List<ChatMessage>
    @Query("SELECT * FROM ConversationRead WHERE owner=:owner ORDER BY peer LIMIT :limit")
    abstract suspend fun backupMarkers(owner: String, limit: Int): List<ConversationRead>
    @Transaction open suspend fun backupHistory(owner: String): BackupHistory = BackupHistory(
        backupConversations(owner, BackupSnapshotCodec.MAX_PEERS + 1),
        backupMessages(owner, BackupSnapshotCodec.MAX_MESSAGES + 1),
        backupMarkers(owner, BackupSnapshotCodec.MAX_PEERS + 1),
        backupAttachments(owner, BackupSnapshotCodec.MAX_MESSAGES + 1),
    )
    @Query("SELECT * FROM PendingBackupRestore WHERE slot=1")
    abstract suspend fun pendingRestore(): PendingBackupRestore?
    @Query("DELETE FROM PendingBackupRestore WHERE slot=1")
    abstract suspend fun finishRestore()
    @Insert abstract suspend fun stageRestore(restore: PendingBackupRestore)
    @Query("DELETE FROM Conversation") abstract suspend fun deleteConversations()
    @Query("DELETE FROM ChatMessage") abstract suspend fun deleteMessages()
    @Query("DELETE FROM ConversationRead") abstract suspend fun deleteReadMarkers()
    @Insert abstract suspend fun restoreConversations(rows: List<Conversation>)
    @Insert abstract suspend fun restoreMessages(rows: List<ChatMessage>)
    @Insert abstract suspend fun restoreReadMarkers(rows: List<ConversationRead>)

    @Transaction open suspend fun replaceFromBackup(
        history: BackupHistory, restoredOwner: String? = history.conversations.firstOrNull()?.owner,
        persistMetadata: suspend () -> Unit,
    ) {
        val rollback = checkNotNull(pendingRestore())
        val owner = restoredOwner
        val replacement = if (owner != null && owner == rollback.id) {
            history.preserveDeletions(knownDeletions(owner, BackupSnapshotCodec.MAX_MESSAGES + 1),
                backupConversations(owner, BackupSnapshotCodec.MAX_PEERS + 1))
        } else history
        deleteReadMarkers()
        deleteAttachments()
        deleteMessages()
        deleteConversations()
        restoreConversations(replacement.conversations)
        restoreMessages(replacement.messages.map {
            it.copy(status = if (it.status in setOf("SENDING", "SENT")) "QUEUED" else it.status,
                sendElapsed = null, sendBoot = null)
        })
        restoreReadMarkers(replacement.markers)
        val liveKeys = replacement.messages.filter { it.deletion == null }.mapTo(hashSetOf()) { it.sender to it.id }
        replacement.attachments.filter { (it.sender to it.id) in liveKeys }.forEach {
            insertAttachment(it.copy(available = false, archived = true))
        }
        persistMetadata()
        finishRestore()
    }

    @Transaction open suspend fun enqueue(owner: String, peer: String, body: String, time: SendTime? = null, fingerprint: String? = null) {
        require(MessageEnvelope.valid(body) && known(owner, peer) != null)
        val now = time?.wall ?: System.currentTimeMillis()
        check(insert(ChatMessage(id = UUID.randomUUID().toString(), owner = owner, peer = peer,
            sender = owner, recipient = peer, body = body, created = now, stored = now, status = "QUEUED",
            sendElapsed = time?.elapsed, sendBoot = time?.boot, peerPin = fingerprint)) != -1L)
    }

    suspend fun receive(conversation: Conversation, envelope: MessageEnvelope, fingerprint: String? = null): Boolean =
        receiveText(conversation, envelope, fingerprint) != TextReceipt.REJECTED

    @Transaction open suspend fun receiveText(conversation: Conversation, envelope: MessageEnvelope, fingerprint: String?): TextReceipt {
        val body = envelope.text ?: return TextReceipt.REJECTED
        val id = envelope.id.toString()
        val sender = envelope.sender.toString()
        val local = envelope.recipient.toString()
        if (local != conversation.owner || sender != conversation.peer || envelope.created < 0) return TextReceipt.REJECTED
        remember(conversation)
        val row = ChatMessage(id = id, sender = sender, owner = local, peer = sender, recipient = local,
            body = body, created = envelope.created, stored = System.currentTimeMillis(), status = "RECEIVED", peerPin = fingerprint)
        if (insert(row) != -1L) return TextReceipt.INSERTED
        val previous = find(sender, id) ?: return TextReceipt.REJECTED
        if (previous.status == "ATTACHMENT") return TextReceipt.REJECTED
        if (previous.owner != local || previous.peer != sender || previous.recipient != local ||
            previous.created != envelope.created || (previous.peerPin != null && previous.peerPin != fingerprint)) return TextReceipt.REJECTED
        if (previous.deletion == "EARLY") erase(previous, "REMOTE", previous.hidden, previous.peerPin)
        return if (previous.deletion != null || previous.body == body) TextReceipt.ALREADY_STORED else TextReceipt.REJECTED
    }
}

internal enum class TextReceipt { INSERTED, ALREADY_STORED, REJECTED }

@Database(entities = [ChatMessage::class, Conversation::class, ConversationRead::class, PendingBackupRestore::class,
    AttachmentRecord::class], version = 5, exportSchema = true)
internal abstract class MessageDatabase : RoomDatabase() { abstract fun messages(): Messages }

internal val messageMigration1To2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS ConversationRead (owner TEXT NOT NULL, peer TEXT NOT NULL, readThrough INTEGER NOT NULL, PRIMARY KEY(owner, peer))")
        db.execSQL("INSERT INTO ConversationRead SELECT owner, peer, MAX(seq) FROM ChatMessage GROUP BY owner, peer")
    }
}

internal val messageMigration2To3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS PendingBackupRestore (slot INTEGER NOT NULL, id TEXT NOT NULL, username TEXT NOT NULL, created TEXT NOT NULL, revision TEXT NOT NULL, keyGeneration TEXT NOT NULL, contacts BLOB NOT NULL, PRIMARY KEY(slot))")
    }
}

internal val messageMigration3To4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE ChatMessage ADD COLUMN deletion TEXT")
        db.execSQL("ALTER TABLE ChatMessage ADD COLUMN hidden INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE ChatMessage ADD COLUMN peerPin TEXT")
        db.execSQL("ALTER TABLE ChatMessage ADD COLUMN sendElapsed INTEGER")
        db.execSQL("ALTER TABLE ChatMessage ADD COLUMN sendBoot INTEGER")
    }
}

internal val messageMigration4To5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS AttachmentRecord (sender TEXT NOT NULL, id TEXT NOT NULL, owner TEXT NOT NULL, peer TEXT NOT NULL, name TEXT NOT NULL, mime TEXT NOT NULL, size INTEGER NOT NULL, hash TEXT NOT NULL, state TEXT NOT NULL, progress INTEGER NOT NULL, available INTEGER NOT NULL, archived INTEGER NOT NULL, PRIMARY KEY(sender,id))")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_AttachmentRecord_owner_peer ON AttachmentRecord(owner,peer)")
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal object MessageModule {
    @Provides @Singleton fun messages(@ApplicationContext context: Context): Messages =
        Room.databaseBuilder(context, MessageDatabase::class.java, "nodal-messages.db")
            .addMigrations(messageMigration1To2, messageMigration2To3, messageMigration3To4, messageMigration4To5)
            .addCallback(object : RoomDatabase.Callback() {
                override fun onOpen(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                    db.execSQL("UPDATE ChatMessage SET status='QUEUED' WHERE status IN ('SENDING','SENT')")
                }
            }).build().messages()
}
