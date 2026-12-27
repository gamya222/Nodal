package com.nodal.app.data.messaging

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.nodal.app.domain.messaging.MessageEnvelope
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class MessageMigrationTest {
    @Test fun migrationKeepsConversationAndQueueAndTracksNewUnreadMessages() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val filename = "phase8-migration-${UUID.randomUUID()}.db"
        val owner = UUID.randomUUID()
        val peer = UUID.randomUUID()
        val id = UUID.randomUUID()
        val chat = Conversation(owner.toString(), peer.toString(), "Peer")
        try {
            context.openOrCreateDatabase(filename, 0, null).use { legacy ->
                legacy.execSQL("CREATE TABLE Conversation (owner TEXT NOT NULL, peer TEXT NOT NULL, name TEXT NOT NULL, PRIMARY KEY(owner, peer))")
                legacy.execSQL("CREATE TABLE ChatMessage (seq INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, id TEXT NOT NULL, owner TEXT NOT NULL, peer TEXT NOT NULL, sender TEXT NOT NULL, recipient TEXT NOT NULL, body TEXT NOT NULL, created INTEGER NOT NULL, stored INTEGER NOT NULL, status TEXT NOT NULL, attempts INTEGER NOT NULL)")
                legacy.execSQL("CREATE UNIQUE INDEX index_ChatMessage_sender_id ON ChatMessage(sender, id)")
                legacy.execSQL("CREATE INDEX index_ChatMessage_owner_peer_seq ON ChatMessage(owner, peer, seq)")
                legacy.execSQL("INSERT INTO Conversation VALUES (?, ?, ?)", arrayOf(chat.owner, chat.peer, chat.name))
                legacy.execSQL("INSERT INTO ChatMessage VALUES (1, ?, ?, ?, ?, ?, 'Queued before migration', 1, 2, 'QUEUED', 0)",
                    arrayOf(id.toString(), chat.owner, chat.peer, chat.owner, chat.peer))
                legacy.version = 1
            }
            val database = Room.databaseBuilder(context, MessageDatabase::class.java, filename)
            .addMigrations(messageMigration1To2, messageMigration2To3, messageMigration3To4, messageMigration4To5).build()
            try {
                withTimeout(10_000) {
                    val dao = database.messages()
                    val before = dao.summaries(chat.owner).first().single()
                    assertEquals(chat, before.conversation)
                    assertEquals(id.toString(), dao.next(chat.owner, chat.peer).first()?.id)
                    assertEquals("Queued before migration", before.preview)
                    val preserved = checkNotNull(dao.find(chat.owner, id.toString()))
                    assertNull(preserved.deletion)
                    assertFalse(preserved.hidden)
                    assertEquals("QUEUED", preserved.status)
                    assertTrue(before.pending)
                    assertEquals(0, before.unread)
                    val incoming = MessageEnvelope(UUID.randomUUID(), peer, owner, 3, "New 🌱")
                    assertTrue(dao.receive(chat, incoming))
                    // A retransmission of a persisted message can be acknowledged again.
                    assertTrue(dao.receive(chat, incoming))
                    assertEquals(1, dao.summaries(chat.owner).first().single().unread)
                    val last = dao.history(chat.owner, chat.peer, 2).first().first()
                    dao.markRead(chat.owner, chat.peer, last.seq)
                    dao.markRead(chat.owner, chat.peer, 1)
                    assertEquals(0, dao.summaries(chat.owner).first().single().unread)
                    assertEquals(2, dao.history(chat.owner, chat.peer, 10).first().size)
                }
            } finally { database.close() }
        } finally { context.deleteDatabase(filename) }
        Unit
    }
}
