package com.nodal.app.data.messaging

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.nodal.app.domain.connection.*
import com.nodal.app.domain.messaging.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class MessageDeliveryTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val local = UUID.randomUUID()
    private val remote = UUID.randomUUID()
    private val chat = Conversation(local.toString(), remote.toString(), "Sample")

    @Test fun persistedHistoryAndDeduplicationSurviveReopen() = runBlocking {
        val file = "phase4-test-" + UUID.randomUUID() + ".db"
        fun open() = Room.databaseBuilder(context, MessageDatabase::class.java, file).build()
        val packet = MessageEnvelope(UUID.randomUUID(), remote, local, 7, "Sample 🌱")
        suspend fun withDatabase(action: suspend (MessageDatabase) -> Unit) {
            val db = open()
            try { action(db) } finally { db.close() }
        }
        try {
            withDatabase { db ->
                val dao = db.messages()
                assertTrue(dao.receive(chat, packet))
                dao.enqueue(chat.owner, chat.peer, "reply")
            }
            withDatabase { db ->
                val dao = db.messages()
                assertTrue(dao.receive(chat, packet))
                assertFalse(dao.receive(chat, packet.copy(text = "conflict")))
                assertEquals(2, dao.history(chat.owner,chat.peer,10).first().size)
                assertEquals("QUEUED", dao.next(chat.owner, chat.peer).first()?.status)
                val stored = dao.find(chat.peer, packet.id.toString())
                assertEquals(packet.text, stored?.body)
            }
        } finally { context.deleteDatabase(file) }
        Unit
    }

    @Test fun persistenceFailureSuppressesAckAndCommittedDuplicateGetsAck() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, MessageDatabase::class.java).build()
        val dao = db.messages()
        val sid = UUID.randomUUID()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val active = MutableStateFlow(ConnectionState(ConnectionPhase.APPROVED, PeerIdentity(remote, "Sample"), messagingSession = sid))
        val acks = kotlinx.coroutines.channels.Channel<MessageEnvelope>(8)
        val delivery = DeliveryCoordinator(scope, dao, { local }, active, { _, msg, done ->
            acks.trySend(msg); done(true); true
        })
        val packet = MessageEnvelope(UUID.randomUUID(), remote, local, 1, "sample")
        try {
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER deny_insert BEFORE INSERT ON ChatMessage BEGIN SELECT RAISE(ABORT,'test write failure'); END")
            delivery.receive(sid, packet)
            withTimeout(5000) { delivery.error.filterNotNull().first() }
            assertNull(dao.find(chat.peer, packet.id.toString()))
            assertTrue(acks.tryReceive().isFailure)
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER deny_insert")
            repeat(2) {
                delivery.receive(sid, packet)
                val ack = withTimeout(5000) { acks.receive() }
                assertEquals(packet.id, ack.id)
                assertNull(ack.text)
                assertEquals("sample", dao.find(chat.peer, packet.id.toString())?.body)
            }
            assertEquals(1, dao.history(chat.owner, chat.peer, 10).first().size)
        } finally { scope.coroutineContext.job.cancelAndJoin(); db.close() }
    }

    @Test fun interruptedWriteRequeuesAndWaitsForTheCorrectApprovedPeer() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, MessageDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val dao = db.messages()
        val active = MutableStateFlow(ConnectionState())
        val attempts = kotlinx.coroutines.channels.Channel<Pair<MessageEnvelope, (Boolean) -> Unit>>(4)
        DeliveryCoordinator(scope, dao, { local }, active, { _, packet, complete ->
            attempts.trySend(packet to complete); true
        })
        fun approved(id: UUID) = ConnectionState(ConnectionPhase.APPROVED, PeerIdentity(id, "Sample"), messagingSession = UUID.randomUUID())
        try {
            dao.remember(chat)
            dao.enqueue(chat.owner, chat.peer, "interrupted")
            val row = dao.next(chat.owner, chat.peer).first()!!
            withTimeout(5_000) {
                active.value = approved(remote)
                val (original, staleCompletion) = attempts.receive()
                active.value = approved(UUID.randomUUID())
                dao.status(row.seq).first { it == "QUEUED" }
                staleCompletion(true)
                assertTrue(attempts.tryReceive().isFailure)
                active.value = approved(remote)
                assertEquals(original, attempts.receive().first)
            }
        } finally { scope.coroutineContext.job.cancelAndJoin(); db.close() }
    }

    @Test fun lostAckRetriesOriginalIdAndOnlyApprovedPeerCanDeliver() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, MessageDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val dao = db.messages()
        val active = MutableStateFlow(ConnectionState())
        val sid = UUID.randomUUID()
        val packets = kotlinx.coroutines.channels.Channel<MessageEnvelope>(8)
        val coordinator = DeliveryCoordinator(scope, dao, { local }, active, { _, envelope, done ->
            packets.trySend(envelope); done(true); true
        }, ackTimeoutMs = 800)
        try {
            dao.remember(chat)
            dao.enqueue(chat.owner, chat.peer, "queued")
            val original = dao.next(chat.owner, chat.peer).first()!!
            assertTrue(packets.tryReceive().isFailure)
            active.value = ConnectionState(ConnectionPhase.APPROVED, PeerIdentity(remote, "Sample"), messagingSession = sid)
            withTimeout(10_000) {
                val first = packets.receive()
                assertEquals(original.id, first.id.toString())
                dao.status(original.seq).first { it == "SENT" }
                val ack = first.copy(sender = remote, recipient = local, text = null)
                coordinator.receive(UUID.randomUUID(), ack)
                coordinator.receive(sid, ack.copy(sender = UUID.randomUUID()))
                assertEquals(first, packets.receive())
                coordinator.receive(sid, ack)
                coordinator.receive(sid, ack)
                dao.status(original.seq).first { it == "DELIVERED" }
                active.value = ConnectionState()
                assertEquals(0, dao.transition(original.seq, "SENDING", "RETRY_REQUIRED"))
            }
        } finally { scope.coroutineContext.job.cancelAndJoin(); db.close(); packets.close() }
    }
}
