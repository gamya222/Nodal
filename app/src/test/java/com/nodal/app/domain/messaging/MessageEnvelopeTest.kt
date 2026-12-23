package com.nodal.app.domain.messaging

import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class MessageEnvelopeTest {
    private val packet = MessageEnvelope(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 17, "Καλημέρα 🌱")
    @Test fun textAndAcknowledgementRoundTripSeparately() {
        assertEquals(packet, MessageEnvelope.decode(packet.encode(), false))
        val ack = packet.copy(sender = packet.recipient, recipient = packet.sender, text = null)
        assertEquals(ack, MessageEnvelope.decode(ack.encode(), true))
        assertNull(MessageEnvelope.decode(ack.encode(), false))
        assertNull(MessageEnvelope.decode(packet.encode(), true))
    }
    @Test fun limitIsUtf8BytesAndEmptyOrInvalidTextIsRejected() {
        assertTrue(MessageEnvelope.valid("🌱".repeat(113)))
        assertFalse(MessageEnvelope.valid("🌱".repeat(114)))
        assertFalse(MessageEnvelope.valid(" \n"))
        assertFalse(MessageEnvelope.valid("\uD800"))
        assertEquals(512, packet.copy(text = "a".repeat(452)).encode().size)
    }
    @Test fun rejectsUnknownModeVersionBadLengthAndInvalidUtf8() {
        for (index in listOf(0, 1, 58)) {
            assertNull(MessageEnvelope.decode(packet.encode().also { it[index] = 2 }, false))
        }
        assertNull(MessageEnvelope.decode(packet.encode().also { it[60] = 0xff.toByte() }, false))
        assertNull(MessageEnvelope.decode(packet.encode().copyOf(59), false))
        assertNull(MessageEnvelope.decode(packet.copy(recipient = packet.sender).encode(), false))
    }
}
