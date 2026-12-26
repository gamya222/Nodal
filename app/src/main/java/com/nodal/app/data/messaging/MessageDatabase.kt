package com.nodal.app.data.messaging

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.nodal.app.domain.messaging.MessageEnvelope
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
) {
    fun envelope() = MessageEnvelope(UUID.fromString(id), UUID.fromString(sender), UUID.fromString(recipient), created, body)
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

@Dao
internal abstract class Messages {
    @Upsert abstract suspend fun remember(conversation: Conversation)
    @Query("SELECT * FROM Conversation WHERE owner=:owner ORDER BY name,peer")
    abstract fun conversations(owner: String): Flow<List<Conversation>>
    @Query("""
        SELECT c.*, latest.body AS preview, latest.stored AS lastMessageAt,
          (SELECT COUNT(*) FROM ChatMessage m WHERE m.owner=c.owner AND m.peer=c.peer
            AND m.sender=c.peer AND m.seq>COALESCE(r.readThrough,0)) AS unread,
          EXISTS(SELECT 1 FROM ChatMessage m WHERE m.owner=c.owner AND m.peer=c.peer
            AND m.sender=c.owner AND m.status IN ('QUEUED','SENDING','SENT')) AS pending,
          EXISTS(SELECT 1 FROM ChatMessage m WHERE m.owner=c.owner AND m.peer=c.peer
            AND m.sender=c.owner AND m.status='RETRY_REQUIRED') AS failed
        FROM Conversation c
        LEFT JOIN ConversationRead r ON r.owner=c.owner AND r.peer=c.peer
        LEFT JOIN ChatMessage latest ON latest.seq=(SELECT MAX(m.seq) FROM ChatMessage m WHERE m.owner=c.owner AND m.peer=c.peer)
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
    @Query("SELECT * FROM ChatMessage WHERE owner=:owner AND peer=:peer ORDER BY seq DESC LIMIT :limit")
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
    @Query("SELECT status FROM ChatMessage WHERE seq=:seq")
    abstract fun status(seq: Long): Flow<String?>
    @Query("UPDATE ChatMessage SET status='DELIVERED' WHERE sender=:local AND owner=:local AND peer=:peer AND recipient=:peer AND id=:id AND attempts>0 AND status!='DELIVERED'")
    abstract suspend fun acknowledge(local: String, peer: String, id: String)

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

    @Transaction open suspend fun replaceFromBackup(history: BackupHistory, persistMetadata: suspend () -> Unit) {
        check(pendingRestore() != null)
        deleteReadMarkers()
        deleteMessages()
        deleteConversations()
        restoreConversations(history.conversations)
        restoreMessages(history.messages.map {
            if (it.status in setOf("SENDING", "SENT")) it.copy(status = "QUEUED") else it
        })
        restoreReadMarkers(history.markers)
        persistMetadata()
        finishRestore()
    }

    @Transaction open suspend fun enqueue(owner: String, peer: String, body: String) {
        require(MessageEnvelope.valid(body) && known(owner, peer) != null)
        val now = System.currentTimeMillis()
        check(insert(ChatMessage(id = UUID.randomUUID().toString(), owner = owner, peer = peer,
            sender = owner, recipient = peer, body = body, created = now, stored = now, status = "QUEUED")) != -1L)
    }

    @Transaction open suspend fun receive(conversation: Conversation, envelope: MessageEnvelope): Boolean {
        val body = envelope.text ?: return false
        val id = envelope.id.toString()
        val sender = envelope.sender.toString()
        val local = envelope.recipient.toString()
        if (local != conversation.owner || sender != conversation.peer) return false
        remember(conversation)
        val row = ChatMessage(id = id, sender = sender, owner = local, peer = sender, recipient = local,
            body = body, created = envelope.created, stored = System.currentTimeMillis(), status = "RECEIVED")
        if (insert(row) != -1L) return true
        val previous = find(sender, id) ?: return false
        return previous.recipient == local && previous.body == body && previous.created == envelope.created
    }
}

@Database(entities = [ChatMessage::class, Conversation::class, ConversationRead::class, PendingBackupRestore::class], version = 3, exportSchema = true)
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

@Module
@InstallIn(SingletonComponent::class)
internal object MessageModule {
    @Provides @Singleton fun messages(@ApplicationContext context: Context): Messages =
        Room.databaseBuilder(context, MessageDatabase::class.java, "nodal-messages.db")
            .addMigrations(messageMigration1To2, messageMigration2To3)
            .addCallback(object : RoomDatabase.Callback() {
                override fun onOpen(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                    db.execSQL("UPDATE ChatMessage SET status='QUEUED' WHERE status IN ('SENDING','SENT')")
                }
            }).build().messages()
}
