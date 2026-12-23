package com.nodal.app.data.messaging

import android.content.Context
import androidx.room.*
import com.nodal.app.domain.messaging.MessageEnvelope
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

@Entity(indices = [Index(value = ["sender", "id"], unique = true), Index(value = ["owner", "peer", "seq"])])
internal data class ChatMessage(
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
    val id: String, val owner: String, val peer: String, val sender: String, val recipient: String,
    val body: String, val created: Long, val stored: Long, val status: String, val attempts: Int = 0,
) {
    fun envelope() = MessageEnvelope(UUID.fromString(id), UUID.fromString(sender), UUID.fromString(recipient), created, body)
}

@Dao
internal abstract class Messages {
    @Upsert abstract suspend fun remember(conversation: Conversation)
    @Query("SELECT * FROM Conversation WHERE owner=:owner ORDER BY name,peer")
    abstract fun conversations(owner: String): Flow<List<Conversation>>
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

@Database(entities = [ChatMessage::class, Conversation::class], version = 1, exportSchema = true)
internal abstract class MessageDatabase : RoomDatabase() { abstract fun messages(): Messages }

@Module
@InstallIn(SingletonComponent::class)
internal object MessageModule {
    @Provides @Singleton fun messages(@ApplicationContext context: Context): Messages =
        Room.databaseBuilder(context, MessageDatabase::class.java, "nodal-messages.db")
            .addCallback(object : RoomDatabase.Callback() {
                override fun onOpen(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                    db.execSQL("UPDATE ChatMessage SET status='QUEUED' WHERE status IN ('SENDING','SENT')")
                }
            }).build().messages()
}
