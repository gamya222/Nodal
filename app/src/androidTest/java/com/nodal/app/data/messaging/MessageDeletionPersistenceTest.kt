package com.nodal.app.data.messaging

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.nodal.app.domain.connection.ConnectionPhase
import com.nodal.app.domain.connection.ConnectionState
import com.nodal.app.domain.connection.PeerIdentity
import com.nodal.app.domain.messaging.DeletionFrame
import com.nodal.app.domain.messaging.DeliveryCoordinator
import com.nodal.app.domain.messaging.MessageEnvelope
import com.nodal.app.domain.messaging.SendTime
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class MessageDeletionPersistenceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val local = UUID.randomUUID()
    private val peer = UUID.randomUUID()
    private val chat = Conversation(local.toString(), peer.toString(), "Peer")
    private val pin = "a".repeat(64)
    private val differentPin = "b".repeat(64)
    private val sent = SendTime(300_000, 60_000, 9)

    @Test fun deleteForMeHidesRowsUpdatesPreviewAndSuppressesRetries() = runBlocking {
        withDatabase { dao ->
            dao.remember(chat)
            dao.enqueue(chat.owner, chat.peer, "previous", sent)
            val old = dao.history(chat.owner, chat.peer, 10).first().single()
            val incoming = text()
            assertTrue(dao.receive(chat, incoming, pin))
            val row = dao.find(chat.peer, incoming.id.toString())!!
            assertEquals(1, dao.summaries(chat.owner).first().single().unread)
            assertFalse(dao.deleteForEveryone(chat.owner, chat.peer, row.id, sent, pin))
            assertTrue(dao.deleteForMe(chat.owner, chat.peer, row.sender, row.id))
            assertTrue(dao.receive(chat, incoming, pin))
            assertEquals(listOf(old.id), dao.history(chat.owner, chat.peer, 10).first().map { it.id })
            assertEquals("previous", dao.summaries(chat.owner).first().single().preview)
            assertEquals(0, dao.summaries(chat.owner).first().single().unread)
            assertEquals("", dao.find(chat.peer, incoming.id.toString())?.body)
            assertTrue(dao.deleteForMe(chat.owner, chat.peer, old.sender, old.id))
            assertEquals(0, dao.claimSend(old.seq, pin))
            assertNull(dao.nextWork(chat.owner, chat.peer, pin).first())
            assertEquals(1, dao.conversations(chat.owner).first().size)
        }
    }

    @Test fun eligibilityIsRecheckedAfterDispatchAndNeverExtendsOnRetry() = runBlocking {
        withDatabase { dao ->
            dao.remember(chat)
            dao.enqueue(chat.owner, chat.peer, "unsent", sent)
            val unsent = dao.next(chat.owner, chat.peer).first()!!
            assertTrue(dao.deleteForEveryone(chat.owner, chat.peer, unsent.id, sent.copy(elapsed = sent.elapsed + 1), null))
            assertNull(dao.nextWork(chat.owner, chat.peer, pin).first())
            assertEquals("CANCELED", dao.selected(chat.owner, chat.peer, unsent.seq)?.deletion)

            dao.enqueue(chat.owner, chat.peer, "first attempt", sent)
            val attempted = dao.next(chat.owner, chat.peer).first()!!
            assertEquals(1, dao.claimSend(attempted.seq, pin))
            dao.interrupted(chat.owner, chat.peer)
            assertFalse(dao.deleteForEveryone(chat.owner, chat.peer, attempted.id,
                sent.copy(wall = sent.wall + 120_000, elapsed = sent.elapsed + 120_000), pin))
            assertFalse(dao.deleteForEveryone(chat.owner, chat.peer, attempted.id, sent, differentPin))
            assertTrue(dao.deleteForEveryone(chat.owner, chat.peer, attempted.id, sent, pin))
            dao.acknowledge(chat.owner, chat.peer, attempted.id, pin)
            assertEquals("DELETED", dao.status(attempted.seq).first())
            assertEquals("Message deleted", dao.summaries(chat.owner).first().single().preview)
            assertEquals("", dao.selected(chat.owner, chat.peer, attempted.seq)?.body)
        }
    }

    @Test fun earlyDeletionAndDuplicatesNeverResurrectBodyAndAreConversationScoped() = runBlocking {
        withDatabase { dao ->
            coroutineScope {
                val incoming = text()
                val request = incoming.copy(text = null, deletion = DeletionFrame.REQUEST)
                val visible = async(start = CoroutineStart.UNDISPATCHED) {
                    dao.history(chat.owner, chat.peer, 10).first { rows -> rows.any { it.deletion == "REMOTE" } }
                }
                val stranger = UUID.randomUUID()
                val otherChat = chat.copy(peer = stranger.toString())
                assertFalse(dao.receiveDeletion(otherChat, request, pin))
                assertFalse(dao.receiveDeletion(chat, request.copy(recipient = stranger), pin))
                assertTrue(dao.receiveDeletion(chat, request, pin))
                assertTrue(dao.receiveDeletion(chat, request, pin))
                assertFalse(dao.receiveDeletion(chat, request, differentPin))
                assertFalse(dao.receiveDeletion(chat, request.copy(created = request.created + 1), pin))
                assertTrue(dao.receive(chat, incoming, pin))
                val only = visible.await().single()
                assertEquals("REMOTE", only.deletion)
                assertEquals("", only.body)
                assertEquals("Message deleted", dao.summaries(chat.owner).first().single().preview)
                assertEquals(0, dao.summaries(chat.owner).first().single().unread)
                dao.enqueue(chat.owner, chat.peer, "local reply", sent)
                val own = dao.next(chat.owner, chat.peer).first()!!
                assertFalse(dao.receiveDeletion(chat, request.copy(id = UUID.fromString(own.id)), pin))
                assertEquals("local reply", dao.selected(chat.owner, chat.peer, own.seq)?.body)
            }
        }
    }

    @Test fun pendingDeletionReopensAndWaitsForTheOriginalAuthenticatedPin() = runBlocking {
        val file = "phase10-deletions-${UUID.randomUUID()}.db"
        val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
        fun open() = Room.databaseBuilder(context, MessageDatabase::class.java, file).build()
        val sequence: Long
        try {
            val first = open()
            try {
                val dao = first.messages()
                dao.remember(chat)
                dao.enqueue(chat.owner, chat.peer, "offline deletion", sent)
                val row = dao.next(chat.owner, chat.peer).first()!!
                sequence = row.seq
                dao.claimSend(row.seq, pin)
                assertTrue(dao.deleteForEveryone(chat.owner, chat.peer, row.id, sent, pin))
            } finally { first.close() }
            val reopened = open()
            try {
                val dao = reopened.messages()
                assertEquals("PENDING", dao.deletionState(sequence).first())
                val active = MutableStateFlow(approved(pin))
                val allowed = MutableStateFlow<String?>(null)
                val packets = Channel<MessageEnvelope>(8)
                val coordinator = DeliveryCoordinator(scope, dao, { local }, active, { _, packet, complete ->
                    packets.trySend(packet)
                    complete(true)
                    true
                }, trustedPin = { if (it == peer) allowed.value else null })
                assertNull(withTimeoutOrNull(500) { packets.receive() })
                allowed.value = differentPin
                active.value = approved(differentPin)
                assertNull(withTimeoutOrNull(500) { packets.receive() })
                allowed.value = pin
                active.value = approved(pin)
                val request = withTimeout(5_000) { packets.receive() }
                assertEquals(DeletionFrame.REQUEST, request.deletion)
                assertNull(request.text)
                val session = active.value.messagingSession!!
                val ack = request.copy(sender = peer, recipient = local, deletion = DeletionFrame.ACK)
                coordinator.receive(UUID.randomUUID(), ack)
                coordinator.receive(session, ack.copy(sender = UUID.randomUUID()))
                coordinator.receive(session, ack.copy(created = ack.created + 1))
                assertNull(withTimeoutOrNull(500) { dao.deletionState(sequence).first { it == "CONFIRMED" } })
                coordinator.receive(session, ack)
                coordinator.receive(session, ack)
                withTimeout(5_000) { dao.deletionState(sequence).first { it == "CONFIRMED" } }
                assertEquals("DELETED", dao.status(sequence).first())
            } finally {
                scope.coroutineContext.job.cancelAndJoin()
                reopened.close()
            }
        } finally {
            scope.cancel()
            context.deleteDatabase(file)
        }
        Unit
    }

    @Test fun workerAcknowledgesOnlyAuthorizedDurablyAppliedDeletion() = runBlocking {
        withDatabase { dao ->
            val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
            val active = MutableStateFlow(approved(pin))
            val allowed = MutableStateFlow<String?>(null)
            val packets = Channel<MessageEnvelope>(8)
            val coordinator = DeliveryCoordinator(scope, dao, { local }, active, { _, packet, complete ->
                packets.trySend(packet)
                complete(true)
                true
            }, trustedPin = { if (it == peer) allowed.value else null })
            try {
                val request = text().copy(text = null, deletion = DeletionFrame.REQUEST)
                val session = active.value.messagingSession!!
                coordinator.receive(session, request)
                assertNull(withTimeoutOrNull(500) { packets.receive() })
                assertNull(dao.find(chat.peer, request.id.toString()))
                allowed.value = pin
                repeat(2) {
                    coordinator.receive(session, request)
                    assertEquals(DeletionFrame.ACK, withTimeout(5_000) { packets.receive() }.deletion)
                    assertEquals("", dao.find(chat.peer, request.id.toString())?.body)
                }
                assertEquals(1, dao.history(chat.owner, chat.peer, 10).first().size)
            } finally { scope.coroutineContext.job.cancelAndJoin() }
        }
    }

    private fun approved(pin: String) = ConnectionState(ConnectionPhase.APPROVED, PeerIdentity(peer, "Peer"),
        messagingSession = UUID.randomUUID(), peerFingerprint = pin, deletionSupported = true)

    private fun text() = MessageEnvelope(UUID.randomUUID(), peer, local, sent.wall, "incoming")

    private suspend fun withDatabase(test: suspend (Messages) -> Unit) {
        val db = Room.inMemoryDatabaseBuilder(context, MessageDatabase::class.java).build()
        try { withTimeout(15_000) { test(db.messages()) } } finally { db.close() }
    }
}
