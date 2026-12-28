package com.nodal.app.data.messaging

import android.os.FileObserver
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.nodal.app.domain.connection.ConnectionPhase
import com.nodal.app.domain.connection.ConnectionState
import com.nodal.app.domain.connection.PeerIdentity
import com.nodal.app.domain.connection.TransportKind
import com.nodal.app.domain.messaging.AttachmentFrame
import com.nodal.app.domain.messaging.AttachmentPolicy
import com.nodal.app.domain.messaging.AttachmentTransfers
import com.nodal.app.domain.messaging.SendTime
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class AttachmentTransferTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val a = UUID.randomUUID()
    private val b = UUID.randomUUID()
    private val pin = "a".repeat(64)
    private val selection = AttachmentSelection("sample.txt", "text/plain", null)

    @Test fun bleWaitsForConsentAndAcknowledgesOnlyVerifiedFiles() = runBlocking {
        withPair { pair ->
            val content = "bounded test text".repeat(70).encodeToByteArray()
            assertTrue(pair.sent.isEmpty())
            pair.first.send(pair.chat, selection, SendTime(10, 10, 1)) { content.inputStream() }
            val offer = pair.received("OFFERED")
            assertTrue(pair.sent.all { it is AttachmentFrame.Offer })
            assertFalse(pair.receivingDisk.file(offer.sender, offer.id).exists())
            pair.second.accept(offer)
            val delivered = pair.outgoing("DELIVERED")
            assertEquals(offer.id, delivered.id)
            assertEquals(0, pair.wifiPreparations)
            assertEquals("DELIVERED", pair.received("DELIVERED").state)
            assertArrayEquals(content, pair.receivingDisk.file(offer.sender, offer.id).readBytes())
            assertEquals(1, pair.receiver.messages().history(b.toString(), a.toString(), 10).first().size)
            pair.second.receive(pair.session, AttachmentFrame.Signal(UUID.fromString(offer.id), AttachmentFrame.Op.COMPLETE))
            assertTrue(pair.receiver.messages().deleteForMe(b.toString(), a.toString(), a.toString(), offer.id))
            pair.second.deleted(a.toString(), offer.id)
            pair.second.receive(pair.session, pair.sent.filterIsInstance<AttachmentFrame.Offer>().single())
            assertTrue(pair.receiver.messages().history(b.toString(), a.toString(), 10).first().isEmpty())
        }
        Unit
    }

    @Test fun optimizedFileUsesEncodedSizeAndWaitsForConsent() = runBlocking {
        withPair { pair ->
            val previewDirectory = File(context.cacheDir, "image-roundtrip-${UUID.randomUUID()}")
            val images = AttachmentImages(previewDirectory)
            val original = AttachmentImagesTest.jpegExample(640, 480)
            val image = AttachmentSelection("photo.jpg", "image/jpeg", original.size.toLong())
            try {
                images.review(image, original::inputStream) {
                    images.optimize(it)
                }
                assertTrue(pair.sent.isEmpty())
                assertEquals(0, pair.wifiPreparations)
                assertTrue(previewDirectory.listFiles().orEmpty().isEmpty())
                val encoded = images.review(image, original::inputStream) {
                    val optimized = images.optimize(it)
                    val bytes = optimized.file.readBytes()
                    println("IMAGE_MEASUREMENT JPEG threshold ${original.size} -> ${bytes.size}")
                    assertEquals(TransportKind.WIFI_DIRECT, AttachmentPolicy.requiredTransport(original.size))
                    assertEquals(TransportKind.BLE, AttachmentPolicy.requiredTransport(bytes.size))
                    pair.first.send(pair.chat, optimized.selection, SendTime(10, 10, 1), optimized.file::inputStream)
                    bytes
                }
                assertTrue(previewDirectory.listFiles().orEmpty().isEmpty())
                val offer = pair.received("OFFERED")
                assertEquals(encoded.size, offer.size)
                assertTrue(pair.sent.all { it is AttachmentFrame.Offer })
                assertFalse(pair.receivingDisk.file(offer.sender, offer.id).exists())
                pair.second.accept(offer)
                val delivered = pair.outgoing("DELIVERED")
                val received = pair.receivingDisk.file(delivered.sender, delivered.id)
                assertEquals(offer.id, delivered.id)
                assertArrayEquals(encoded, received.readBytes())
                assertTrue(AttachmentImages.verify(received, "image/jpeg"))
                assertEquals(0, pair.wifiPreparations)
                val retryId = UUID.randomUUID().toString()
                pair.receivingDisk.begin(offer.sender, retryId, encoded.size)
                val modified = encoded.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
                pair.receivingDisk.append(offer.sender, retryId, encoded.size, 0, modified)
                assertFalse(pair.receivingDisk.finish(offer.sender, retryId, offer.info))
                assertFalse(pair.receivingDisk.file(offer.sender, retryId).exists())
                val removed = CompletableDeferred<Unit>()
                val observer = object : FileObserver(checkNotNull(received.parentFile), DELETE) {
                    override fun onEvent(event: Int, path: String?) {
                        if (path == received.name) removed.complete(Unit)
                    }
                }
                observer.startWatching()
                try {
                    val dao = pair.receiver.messages()
                    assertTrue(dao.deleteForMe(b.toString(), a.toString(), a.toString(), offer.id))
                    pair.second.deleted(a.toString(), offer.id)
                    assertNull(dao.attachment(a.toString(), offer.id))
                    withTimeout(5_000) { removed.await() }
                    assertFalse(received.exists())
                } finally { observer.stopWatching() }
            } finally { previewDirectory.deleteRecursively() }
        }
        Unit
    }

    @Test fun rejectedLargeOfferNeverStartsWifiOrSendsFileData() = runBlocking {
        withPair { pair ->
            val content = ByteArray(AttachmentPolicy.BLE_LIMIT + 1) { 'a'.code.toByte() }
            pair.first.send(pair.chat, selection, SendTime(10, 10, 1)) { content.inputStream() }
            pair.second.cancel(pair.received("OFFERED"), reject = true)
            pair.outgoing("REJECTED")
            assertEquals(0, pair.wifiPreparations)
            assertTrue(pair.sent.none { it is AttachmentFrame.Chunk })
        }
        Unit
    }

    @Test fun largeFileStartsWifiOnlyAfterAcceptAndFailsWithoutBleFallback() = runBlocking {
        withPair { pair ->
            val content = ByteArray(AttachmentPolicy.BLE_LIMIT + 1) { 'a'.code.toByte() }
            pair.wifiSucceeds = false
            pair.first.send(pair.chat, selection, SendTime(10, 10, 1)) { content.inputStream() }
            assertEquals(0, pair.wifiPreparations)
            pair.second.accept(pair.received("OFFERED"))
            pair.outgoing("RETRY")
            assertEquals(1, pair.wifiPreparations)
            assertEquals(1, pair.wifiRequests)
            assertTrue(pair.sent.none { it is AttachmentFrame.Chunk })
            assertEquals(TransportKind.BLE, pair.aState.value.transport)
        }
        Unit
    }

    @Test fun largeAttachmentContinuesAfterAuthenticatedTransportChange() = runBlocking {
        withPair { pair ->
            val content = ByteArray(AttachmentPolicy.BLE_LIMIT + 17) { 'b'.code.toByte() }
            pair.first.send(pair.chat, selection, SendTime(10, 10, 1)) { content.inputStream() }
            pair.second.accept(pair.received("OFFERED"))
            val delivered = pair.outgoing("DELIVERED")
            assertEquals(TransportKind.WIFI_DIRECT, pair.aState.value.transport)
            assertEquals(1, pair.wifiRequests)
            assertFalse(pair.bleData)
            assertArrayEquals(content, pair.receivingDisk.file(delivered.sender, delivered.id).readBytes())
        }
        Unit
    }

    @Test fun revocationAndWrongTransferIdCannotStartAReceive() = runBlocking {
        withPair { pair ->
            pair.first.send(pair.chat, selection, SendTime(10, 10, 1)) { "example".byteInputStream() }
            val offered = pair.received("OFFERED")
            pair.second.receive(pair.session, AttachmentFrame.Signal(UUID.randomUUID(), AttachmentFrame.Op.START))
            pair.second.receive(pair.session, AttachmentFrame.Signal(UUID.fromString(offered.id), AttachmentFrame.Op.START))
            // The valid ID is also ignored before consent.
            assertEquals("OFFERED", pair.receiver.messages().attachment(offered.sender, offered.id)?.state)
            pair.receiverTrusted = false
            val rejectedAcceptance = runCatching { pair.second.accept(offered) }
            assertTrue(rejectedAcceptance.isFailure)
            assertFalse(pair.receivingDisk.file(offered.sender, offered.id).exists())
        }
        Unit
    }

    @Test fun lostDeliveryAckRecoversWithTheSameIdAndOnlyOneReceivedRow() = runBlocking {
        withPair { pair ->
            pair.dropDeliveryAck = true
            pair.first.send(pair.chat, selection, SendTime(10, 10, 1)) { "test durable receipt".byteInputStream() }
            pair.second.accept(pair.received("OFFERED"))
            val received = pair.received("DELIVERED")
            pair.reconnectBle()
            val retry = pair.outgoing("RETRY")
            pair.dropDeliveryAck = false
            pair.first.retry(retry)
            assertEquals(received.id, pair.outgoing("DELIVERED").id)
            assertEquals(listOf(received.id), pair.receiver.messages().history(b.toString(), a.toString(), 5).first().map { it.id })
        }
        Unit
    }

    @Test fun roomFourMigrationPreservesPendingTextAndBodyFreeDeletion() = runBlocking {
        val name = "phase11-v4-${UUID.randomUUID()}.db"
        try {
            val dao = context.openOrCreateDatabase(name, 0, null)
            dao.use { db ->
                db.execSQL("CREATE TABLE Conversation (owner TEXT NOT NULL, peer TEXT NOT NULL, name TEXT NOT NULL, PRIMARY KEY(owner,peer))")
                db.execSQL("CREATE TABLE ConversationRead (owner TEXT NOT NULL, peer TEXT NOT NULL, readThrough INTEGER NOT NULL, PRIMARY KEY(owner,peer))")
                db.execSQL("CREATE TABLE PendingBackupRestore (slot INTEGER NOT NULL PRIMARY KEY, id TEXT NOT NULL, username TEXT NOT NULL, created TEXT NOT NULL, revision TEXT NOT NULL, keyGeneration TEXT NOT NULL, contacts BLOB NOT NULL)")
                db.execSQL("CREATE TABLE ChatMessage (seq INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, id TEXT NOT NULL, owner TEXT NOT NULL, peer TEXT NOT NULL, sender TEXT NOT NULL, recipient TEXT NOT NULL, body TEXT NOT NULL, created INTEGER NOT NULL, stored INTEGER NOT NULL, status TEXT NOT NULL, attempts INTEGER NOT NULL, deletion TEXT, hidden INTEGER NOT NULL DEFAULT 0, peerPin TEXT, sendElapsed INTEGER, sendBoot INTEGER)")
                db.execSQL("CREATE UNIQUE INDEX index_ChatMessage_sender_id ON ChatMessage(sender,id)")
                db.execSQL("CREATE INDEX index_ChatMessage_owner_peer_seq ON ChatMessage(owner,peer,seq)")
                db.execSQL("INSERT INTO Conversation VALUES (?,?,'Contact')", arrayOf(a.toString(), b.toString()))
                db.execSQL("INSERT INTO ChatMessage VALUES(1,'queued',?,?,?,?,'Waiting',2,2,'QUEUED',0,NULL,0,NULL,1,1)",
                    arrayOf(a.toString(), b.toString(), a.toString(), b.toString()))
                db.execSQL("INSERT INTO ChatMessage VALUES(2,'deleted',?,?,?,?,'',3,3,'DELETED',1,'PENDING',0,?,NULL,NULL)",
                    arrayOf(a.toString(), b.toString(), a.toString(), b.toString(), pin))
                db.version = 4
            }
            val db = Room.databaseBuilder(context, MessageDatabase::class.java, name).addMigrations(messageMigration4To5).build()
            try {
                assertEquals("queued", db.messages().next(a.toString(), b.toString()).first()?.id)
                val deletion = db.messages().find(a.toString(), "deleted")!!
                assertEquals("PENDING", deletion.deletion)
                assertEquals("", deletion.body)
                assertTrue(db.messages().attachments(a.toString(), b.toString()).first().isEmpty())
            } finally { db.close() }
        } finally { context.deleteDatabase(name) }
        Unit
    }

    private suspend fun withPair(action: suspend (Pairing) -> Unit) = coroutineScope {
        val owner = SupervisorJob(coroutineContext[Job])
        val folder = File(context.cacheDir, "attachment-test-${UUID.randomUUID()}")
        val pair = Pairing(CoroutineScope(coroutineContext + owner), folder)
        try { withTimeout(20_000) { action(pair) } }
        finally { owner.cancelAndJoin(); pair.sender.close(); pair.receiver.close(); folder.deleteRecursively() }
    }

    private inner class Pairing(scope: CoroutineScope, folder: File) {
        val chat = Conversation(a.toString(), b.toString(), "Receiver")
        val sender = Room.inMemoryDatabaseBuilder(context, MessageDatabase::class.java).build()
        val receiver = Room.inMemoryDatabaseBuilder(context, MessageDatabase::class.java).build()
        val receivingDisk = AttachmentDisk(File(folder, "receiver"))
        val sent = mutableListOf<AttachmentFrame>()
        var session = UUID.randomUUID()
        var wifiPreparations = 0
        var wifiRequests = 0
        var wifiSucceeds = true
        var bleData = false
        var receiverTrusted = true
        var dropDeliveryAck = false
        private fun connected(peer: UUID, kind: TransportKind) = ConnectionState(ConnectionPhase.APPROVED,
            PeerIdentity(peer, "Contact"), messagingSession = session, transport = kind, peerFingerprint = pin, attachmentSupported = true)
        val aState = MutableStateFlow(connected(b, TransportKind.BLE))
        private val bState = MutableStateFlow(connected(a, TransportKind.BLE))
        lateinit var first: AttachmentTransfers
        lateinit var second: AttachmentTransfers
        init {
            first = AttachmentTransfers(scope, sender.messages(), AttachmentDisk(File(folder, "sender")), { a }, aState, { pin },
                { current, frame, done ->
                    sent += frame
                    if (frame is AttachmentFrame.Chunk && aState.value.transport == TransportKind.BLE) bleData = true
                    second.receive(current, frame); done(true); true
                },
                { _, _ -> error("Unexpected incoming Wi-Fi setup") }, { _, _, _ ->
                    wifiRequests++
                    if (wifiSucceeds) {
                        session = UUID.randomUUID()
                        aState.value = connected(b, TransportKind.WIFI_DIRECT)
                        bState.value = connected(a, TransportKind.WIFI_DIRECT)
                    }
                    wifiSucceeds
                }, { _, _ -> }, {})
            second = AttachmentTransfers(scope, receiver.messages(), receivingDisk, { b }, bState, { if (receiverTrusted) pin else null },
                { current, frame, done ->
                    if (!(dropDeliveryAck && frame is AttachmentFrame.Signal && frame.op == AttachmentFrame.Op.DELIVERED)) first.receive(current, frame)
                    done(true); true
                },
                { _, _ -> wifiPreparations++; 17L }, { _, _, _ -> error("Unexpected outgoing Wi-Fi setup") }, { _, _ -> }, {})
        }
        fun reconnectBle() {
            session = UUID.randomUUID()
            aState.value = connected(b, TransportKind.BLE)
            bState.value = connected(a, TransportKind.BLE)
        }
        suspend fun outgoing(state: String) = sender.messages().attachments(a.toString(), b.toString())
            .first { it.singleOrNull()?.state == state }.single()
        suspend fun received(state: String) = receiver.messages().attachments(b.toString(), a.toString())
            .first { it.singleOrNull()?.state == state }.single()
    }
}
