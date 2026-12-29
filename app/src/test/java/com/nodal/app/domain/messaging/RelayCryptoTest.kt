package com.nodal.app.domain.messaging

import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class RelayCryptoTest {
    private val sender = UUID.randomUUID()
    private val relay = UUID.randomUUID()
    private val recipient = UUID.randomUUID()
    private val now = 1_000_000L
    private val payload = MessageEnvelope(UUID.randomUUID(), sender, recipient, now, "a".repeat(MessageEnvelope.MAX_TEXT))
    private val header = RelayHeader(UUID.randomUUID(), payload.id, sender, recipient, relay, payload.created, now,
        now + RelayHeader.TTL_MS, false)

    @Test fun threeNodesUseTheProductionEnvelopeAndOnlyTheRecipientCanOpenIt() {
        val a = keys()
        val b = keys()
        val c = keys()
        val packet = a.seal(header, payload, c.card)
        val forwarded = checkNotNull(SealedRelay.decode(packet.encode()))
        assertNull(b.open(forwarded, a.card))
        assertNull(a.open(forwarded, a.card))
        assertEquals(payload, c.open(forwarded, a.card))
        assertNull(c.open(forwarded, b.card))
        val tampered = packet.ciphertext.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertNull(c.open(packet.copy(ciphertext = tampered), a.card))
        assertNull(c.open(packet.copy(header = header.copy(relay = UUID.randomUUID())), a.card))
        assertEquals(c.card.pin, RelayCard.decode(c.card.encode())?.pin)
    }

    @Test fun signedReceiptBindsOutcomeAndTheExactAttempt() {
        val a = keys()
        val b = keys()
        val c = keys()
        val packet = a.seal(header, payload, c.card)
        assertNull(RelayCrypto.verifyReceipt(packet, b.receipt(packet, true), c.card))
        val ack = c.receipt(packet, true)
        assertEquals(true, RelayCrypto.verifyReceipt(packet, ack, c.card))
        assertEquals(false, RelayCrypto.verifyReceipt(packet, c.receipt(packet, false), c.card))
        assertNull(RelayCrypto.verifyReceipt(packet, ack.copyOf().also { it[0] = 0 }, c.card))
        val retry = a.seal(header.copy(attempt = UUID.randomUUID()), payload, c.card)
        assertNull(RelayCrypto.verifyReceipt(retry, ack, c.card))
        assertEquals(payload.id, c.open(retry, a.card)?.id)
    }

    @Test fun routeRejectsLoopsAndExpiredOrFarFuturePackets() {
        assertTrue(header.valid(now))
        assertFalse(header.copy(relay = sender).valid(now))
        assertFalse(header.copy(relay = recipient).valid(now))
        assertFalse(header.copy(sender = recipient).valid(now))
        assertTrue(header.valid(now - 30_000))
        assertFalse(header.valid(now - 30_001))
        assertFalse(header.valid(header.expires))
        assertFalse(header.copy(expires = header.expires + 1).valid(now))
    }

    @Test fun framingRejectsOldSessionCallbacksUnboundedAndExpiredAssemblies() {
        val packet = ByteArray(740) { (it % 251).toByte() }
        val parts = RelayPart.split(header.attempt, RelayKind.SUBMIT, packet).map {
            checkNotNull(RelayPart.decode(it.encode()))
        }
        val ingress = RelayAssembly()
        val session = UUID.randomUUID()
        assertNull(ingress.accept(session, parts[0], 0))
        assertNull(ingress.accept(UUID.randomUUID(), parts[1], 1))
        assertArrayEquals(packet, ingress.accept(session, parts[1], 2))
        assertNull(ingress.accept(session, parts[0], 20_000))
        assertNull(ingress.accept(session, parts[1], 32_000))
        assertNull(RelayPart.decode(ByteArray(513)))
        assertThrows(IllegalArgumentException::class.java) { RelayPart.split(header.attempt, RelayKind.SUBMIT, ByteArray(961)) }
    }

    private fun keys(): RelayCrypto {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        return RelayCrypto(pair.public.encoded, pair.private, RelayCrypto.generateKeyset())
    }
}
