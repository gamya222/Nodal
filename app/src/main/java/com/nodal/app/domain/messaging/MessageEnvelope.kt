package com.nodal.app.domain.messaging

import java.nio.ByteBuffer
import java.util.UUID

internal enum class DeletionFrame { REQUEST, ACK, REJECT }

internal data class MessageEnvelope(
    val id: UUID, val sender: UUID, val recipient: UUID, val created: Long, val text: String?,
    val deletion: DeletionFrame? = null,
) {
    companion object {
        // Existing Phase 3 control payload is 512 bytes. The envelope header takes 60.
        const val MAX_TEXT = 452
        fun valid(text: String) = text.isNotBlank() && text.length <= MAX_TEXT &&
            runCatching { text.encodeToByteArray(throwOnInvalidSequence = true).size <= MAX_TEXT }.getOrDefault(false)

        fun decode(bytes: ByteArray, ack: Boolean, deletion: DeletionFrame? = null): MessageEnvelope? {
            if (bytes.size !in 60..512) return null
            val b = ByteBuffer.wrap(bytes)
            if (b.get().toInt() != 1 || b.get().toInt() != 0) return null
            fun uuid() = UUID(b.long, b.long)
            val id = uuid()
            val sender = uuid()
            val recipient = uuid()
            val time = b.long
            val length = b.short.toInt()
            if (length != b.remaining() || ack != (length == 0) || sender == recipient || (deletion != null && (!ack || time < 0))) return null
            val text = if (ack) null else runCatching {
                bytes.decodeToString(60, bytes.size, throwOnInvalidSequence = true)
            }.getOrNull()?.takeIf(::valid) ?: return null
            return MessageEnvelope(id, sender, recipient, time, text, deletion)
        }
    }

    fun encode(): ByteArray {
        require(text == null || (deletion == null && valid(text)))
        val body = text?.encodeToByteArray() ?: byteArrayOf()
        return ByteBuffer.allocate(60 + body.size).apply {
            put(1); put(0)
            for (uuid in listOf(id, sender, recipient)) { putLong(uuid.mostSignificantBits); putLong(uuid.leastSignificantBits) }
            putLong(created); putShort(body.size.toShort()); put(body)
        }.array()
    }
}
