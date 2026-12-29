package com.nodal.app.domain.messaging

import com.google.crypto.tink.HybridDecrypt
import com.google.crypto.tink.HybridEncrypt
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.google.crypto.tink.hybrid.HpkeParameters
import com.google.crypto.tink.hybrid.HybridConfig
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.UUID

internal data class RelayCard(val signing: ByteArray, val encryption: ByteArray) {
    val pin get() = digest(signing).joinToString("") { "%02x".format(it) }

    fun encode(): ByteArray = ByteBuffer.allocate(2 + signing.size + encryption.size)
        .putShort(signing.size.toShort()).put(signing).put(encryption).array()

    companion object {
        fun decode(raw: ByteArray): RelayCard? = runCatching {
            require(raw.size <= 384)
            val buffer = ByteBuffer.wrap(raw)
            val signing = buffer.take(buffer.short.toInt(), 128)
            val encryption = buffer.take(buffer.remaining(), 254)
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(signing))
            RelayCrypto.encryptor(encryption)
            RelayCard(signing, encryption)
        }.getOrNull()
    }
}

internal data class RelayHeader(
    val attempt: UUID, val id: UUID, val sender: UUID, val recipient: UUID, val relay: UUID,
    val created: Long, val issued: Long, val expires: Long, val deletion: Boolean,
) {
    fun encode(): ByteArray = ByteBuffer.allocate(SIZE).apply {
        put(1); put(if (deletion) 1 else 0)
        for (value in listOf(attempt, id, sender, recipient, relay)) putUuid(value)
        putLong(created); putLong(issued); putLong(expires)
    }.array()

    fun valid(now: Long): Boolean = sender != recipient && sender != relay && recipient != relay &&
        now >= 0 && created >= 0 && issued >= 0 && expires > now && expires > issued &&
            expires - issued <= TTL_MS && issued - now <= CLOCK_SKEW_MS

    companion object {
        const val SIZE = 106
        const val TTL_MS = 120_000L
        private const val CLOCK_SKEW_MS = 30_000L

        fun read(buffer: ByteBuffer): RelayHeader {
            require(buffer.get() == 1.toByte())
            val mode = buffer.get().toInt()
            require(mode in 0..1)
            return RelayHeader(buffer.uuid(), buffer.uuid(), buffer.uuid(), buffer.uuid(), buffer.uuid(),
                buffer.long, buffer.long, buffer.long, mode == 1)
        }
    }
}

internal data class SealedRelay(val header: RelayHeader, val ciphertext: ByteArray, val signature: ByteArray) {
    fun encode(): ByteArray = header.encode() + ByteBuffer.allocate(2).putShort(ciphertext.size.toShort()).array() +
        ciphertext + signature

    companion object {
        fun decode(raw: ByteArray): SealedRelay? = runCatching {
            val buffer = ByteBuffer.wrap(raw)
            val header = RelayHeader.read(buffer)
            val cipher = buffer.take(buffer.short.toInt(), 560)
            SealedRelay(header, cipher, buffer.take(buffer.remaining(), 80))
        }.getOrNull()
    }
}

/** HPKE protects plaintext. Domain-separated signatures authenticate the original request and receipt. */
internal class RelayCrypto(signing: ByteArray, private val signer: PrivateKey, keyset: KeysetHandle) {
    val card = RelayCard(signing, TinkProtoKeysetFormat.serializeKeysetWithoutSecret(keyset.publicKeysetHandle))
    private val decryptor = keyset.getPrimitive(RegistryConfiguration.get(), HybridDecrypt::class.java)

    fun seal(header: RelayHeader, envelope: MessageEnvelope, recipient: RelayCard): SealedRelay {
        require(matches(header, envelope))
        val ciphertext = encryptor(recipient.encryption).encrypt(envelope.encode(), header.encode())
        return SealedRelay(header, ciphertext, sign(REQUEST, header.encode(), ciphertext))
    }

    fun open(packet: SealedRelay, sender: RelayCard): MessageEnvelope? = runCatching {
        val header = packet.header
        require(verify(sender, packet.signature, REQUEST, header.encode(), packet.ciphertext))
        val plaintext = decryptor.decrypt(packet.ciphertext, header.encode())
        MessageEnvelope.decode(plaintext, header.deletion, DeletionFrame.REQUEST.takeIf { header.deletion })
            ?.takeIf { matches(header, it) }
    }.getOrNull()

    fun receipt(packet: SealedRelay, accepted: Boolean): ByteArray {
        val result = byteArrayOf(if (accepted) 1 else 0)
        return result + sign(RECEIPT, digest(packet.encode()), result)
    }

    private fun sign(vararg fields: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run {
        initSign(signer)
        fields.forEach { update(it) }
        sign()
    }

    companion object {
        private val REQUEST = "Nodal relay request v1".encodeToByteArray()
        private val RECEIPT = "Nodal relay receipt v1".encodeToByteArray()

        init { HybridConfig.register() }

        fun generateKeyset(): KeysetHandle = KeysetHandle.generateNew(HpkeParameters.builder()
            .setKemId(HpkeParameters.KemId.DHKEM_X25519_HKDF_SHA256)
            .setKdfId(HpkeParameters.KdfId.HKDF_SHA256)
            .setAeadId(HpkeParameters.AeadId.AES_256_GCM)
            .setVariant(HpkeParameters.Variant.NO_PREFIX)
            .build())

        fun encryptor(bytes: ByteArray): HybridEncrypt = TinkProtoKeysetFormat.parseKeysetWithoutSecret(bytes)
            .getPrimitive(RegistryConfiguration.get(), HybridEncrypt::class.java)

        fun verifyReceipt(packet: SealedRelay, raw: ByteArray, recipient: RelayCard): Boolean? {
            if (raw.size !in 2..81 || raw[0].toInt() !in 0..1) return null
            val result = raw.copyOf(1)
            return (raw[0] == 1.toByte()).takeIf {
                verify(recipient, raw.copyOfRange(1, raw.size), RECEIPT, digest(packet.encode()), result)
            }
        }

        private fun verify(card: RelayCard, signed: ByteArray, vararg fields: ByteArray): Boolean = runCatching {
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(card.signing))
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(key)
                fields.forEach { update(it) }
                verify(signed)
            }
        }.getOrDefault(false)

        private fun matches(header: RelayHeader, message: MessageEnvelope) =
            header.id == message.id && header.sender == message.sender && header.recipient == message.recipient &&
                header.created == message.created &&
                (if (header.deletion) message.deletion == DeletionFrame.REQUEST else message.text != null && message.deletion == null)
    }
}

internal fun digest(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
internal fun ByteBuffer.uuid() = UUID(long, long)
internal fun ByteBuffer.putUuid(value: UUID) { putLong(value.mostSignificantBits); putLong(value.leastSignificantBits) }
internal fun ByteBuffer.take(size: Int, max: Int): ByteArray {
    require(size in 1..max && size <= remaining())
    return ByteArray(size).also(::get)
}
