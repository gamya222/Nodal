package com.nodal.app.domain.messaging

import com.nodal.app.domain.connection.ConnectionControlProtocol
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class MessageDeletionTest {
    @Test fun authoringWindowUsesOriginalWallAndBootTime() {
        val sent = SendTime(500_000, 30_000, 12)
        fun eligible(now: SendTime) = DeletionWindow.eligible(sent.wall, sent.elapsed, sent.boot, now)
        assertTrue(eligible(sent))
        assertTrue(eligible(SendTime(sent.wall + 119_999, sent.elapsed + 119_999, sent.boot)))
        assertFalse(eligible(SendTime(sent.wall + 120_000, sent.elapsed + 120_000, sent.boot)))
        assertFalse(eligible(SendTime(sent.wall + 1, sent.elapsed + 120_000, sent.boot)))
        assertFalse(eligible(SendTime(sent.wall - 1, sent.elapsed + 1, sent.boot)))
        assertFalse(eligible(SendTime(sent.wall + 1, sent.elapsed - 1, sent.boot)))
        assertFalse(eligible(sent.copy(boot = 13)))
        assertFalse(eligible(sent.copy(boot = null)))
        assertFalse(DeletionWindow.eligible(sent.wall, null, null, sent))
    }

    @Test fun controlFramesKeepAStableMessageReferenceAndRejectMalformedPayloads() {
        val sender = UUID.randomUUID()
        val recipient = UUID.randomUUID()
        val session = UUID.randomUUID()
        for ((deletion, type) in listOf(
            DeletionFrame.REQUEST to ConnectionControlProtocol.Type.DELETE_MESSAGE,
            DeletionFrame.ACK to ConnectionControlProtocol.Type.DELETE_ACK,
            DeletionFrame.REJECT to ConnectionControlProtocol.Type.DELETE_REJECT,
        )) {
            val packet = MessageEnvelope(UUID.randomUUID(), sender, recipient, 123, null, deletion)
            val frame = ConnectionControlProtocol.Frame(type, session, 9, packet.encode())
            val decoded = ConnectionControlProtocol.decode(ConnectionControlProtocol.encode(frame))!!
            assertEquals(type, decoded.type)
            assertEquals(session, decoded.sessionId)
            assertEquals(packet, MessageEnvelope.decode(decoded.payload, ack = true, deletion = deletion))
            assertNull(MessageEnvelope.decode(decoded.payload.copyOf(59), ack = true, deletion = deletion))
            assertNull(MessageEnvelope.decode(ByteArray(513), ack = true, deletion = deletion))
            assertNull(MessageEnvelope.decode(decoded.payload.clone().apply { this[0] = 2 }, ack = true, deletion = deletion))
            assertNull(MessageEnvelope.decode(packet.copy(recipient = sender).encode(), ack = true, deletion = deletion))
            assertNull(MessageEnvelope.decode(packet.copy(created = -1).encode(), ack = true, deletion = deletion))
            val text = packet.copy(text = "unexpected body", deletion = null)
            assertNull(MessageEnvelope.decode(text.encode(), ack = true, deletion = deletion))
        }
    }
}
