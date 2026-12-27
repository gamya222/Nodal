package com.nodal.app.data.messaging

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.nodal.app.data.local.AndroidPreferencesDataStoreTestHarness
import com.nodal.app.data.local.DataStorePeerTrust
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

    @Test fun phaseFourHistoryAndQueueSurviveTrustInitializationAndRevocation() = runBlocking {
        val database = "phase7-upgrade-test-${UUID.randomUUID()}.db"
        val file = AndroidPreferencesDataStoreTestHarness()
        val handle = file.open("upgrade-trust")
        val trust = DataStorePeerTrust(handle.store)
        suspend fun <T> withDatabase(action: suspend (MessageDatabase) -> T): T {
            val db = Room.databaseBuilder(context, MessageDatabase::class.java, database).build()
            try { return action(db) } finally { db.close() }
        }
        val packet = MessageEnvelope(UUID.randomUUID(), remote, local, 7, "Existing history")
        try {
            withTimeout(10_000) {
                val original = withDatabase { db ->
                    db.messages().receive(chat, packet)
                    db.messages().enqueue(chat.owner, chat.peer, "Existing queue")
                    checkNotNull(db.messages().next(chat.owner, chat.peer).first()).id
                }
                assertNull(trust.read(remote))
                assertTrue(trust.approve(remote, "test-pin", "Renamed peer", null))
                trust.revoke(remote)
                withDatabase { db ->
                    val dao = db.messages()
                    assertTrue(checkNotNull(trust.read(remote)).revoked)
                    assertEquals(packet.text, dao.find(chat.peer, packet.id.toString())?.body)
                    assertEquals(original, dao.next(chat.owner, chat.peer).first()?.id)
                    assertEquals(2, dao.history(chat.owner, chat.peer, 10).first().size)
                }
            }
        } finally {
            file.close(handle)
            file.cleanup()
            context.deleteDatabase(database)
        }
        Unit
    }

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

    @Test fun committedNewTextNotifiesOnceWhileDuplicateStillGetsAcknowledged() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, MessageDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val dao = db.messages()
        val session = UUID.randomUUID()
        val connection = MutableStateFlow(ConnectionState(ConnectionPhase.APPROVED, PeerIdentity(remote, "Sample"),
            messagingSession = session, peerFingerprint = "test-pin"))
        val notified = kotlinx.coroutines.channels.Channel<MessageEnvelope>(4)
        val acknowledgements = kotlinx.coroutines.channels.Channel<MessageEnvelope>(4)
        val receiver = DeliveryCoordinator(scope, dao, { local }, connection, { _, packet, complete ->
            acknowledgements.trySend(packet)
            complete(true)
            true
        }, onNewMessage = { notified.trySend(it) })
        val original = MessageEnvelope(UUID.randomUUID(), remote, local, 1, "sample")
        val barrier = original.copy(id = UUID.randomUUID(), text = "next")
        try {
            withTimeout(5_000) {
                receiver.receive(session, original)
                receiver.receive(session, original)
                receiver.receive(session, barrier)
                assertEquals(listOf(original.id, original.id, barrier.id),
                    List(3) { acknowledgements.receive().id })
                assertEquals(listOf(original, barrier), List(2) { notified.receive() })
                assertEquals(2, dao.history(chat.owner, chat.peer, 10).first().size)
            }
        } finally { scope.coroutineContext.job.cancelAndJoin(); db.close() }
    }

    @Test fun pinnedQueueCannotBeClaimedOrAcknowledgedByDifferentKey() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, MessageDatabase::class.java).build()
        try {
            val dao = db.messages()
            dao.remember(chat)
            dao.enqueue(chat.owner, chat.peer, "queued", fingerprint = "original")
            val row = checkNotNull(dao.next(chat.owner, chat.peer).first())
            assertNull(dao.nextWork(chat.owner, chat.peer, "changed").first())
            assertEquals(0, dao.claimSend(row.seq, "changed"))
            assertEquals(1, dao.claimSend(row.seq, "original"))
            dao.acknowledge(chat.owner, chat.peer, row.id, "changed")
            assertEquals("SENDING", dao.status(row.seq).first())
            dao.acknowledge(chat.owner, chat.peer, row.id, "original")
            assertEquals("DELIVERED", dao.status(row.seq).first())
        } finally { db.close() }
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
