package com.nodal.app.domain.connection

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/** Bounded control protocol carried over a connection transport. It is not a message protocol. */
internal object ConnectionControlProtocol {
    const val VERSION = 1
    const val HEADER_BYTES = 28
    const val MAX_PAYLOAD_BYTES = 512
    const val MAX_FRAME_BYTES = HEADER_BYTES + MAX_PAYLOAD_BYTES

    enum class Type(val wire: Int) {
        REQUEST(1), ACCEPT(2), REJECT(3), IDENTITY(4), COMPLETE(5), CANCEL(6), DISCONNECT(7), TEXT_MESSAGE(8), DELIVERY_ACK(9),
        TLS(10), TRUST_READY(11), TRUSTED_REQUEST(12), PROFILE(13), CONTACT_REMOVED(14),
        WIFI_PREPARE(15), WIFI_PREPARED(16), WIFI_REPLACEMENT(17), DELETE_MESSAGE(18), DELETE_ACK(19), DELETE_REJECT(20), ATTACHMENT(21), RELAY(22);
        companion object { fun fromWire(value: Int) = entries.firstOrNull { it.wire == value } }
    }

    data class Frame(val type: Type, val sessionId: UUID, val requestId: Long, val payload: ByteArray = byteArrayOf())

    fun encode(frame: Frame): ByteArray {
        require(frame.payload.size <= MAX_PAYLOAD_BYTES)
        return ByteBuffer.allocate(HEADER_BYTES + frame.payload.size).order(ByteOrder.BIG_ENDIAN).apply {
            put(VERSION.toByte()); put(frame.type.wire.toByte())
            putLong(frame.sessionId.mostSignificantBits); putLong(frame.sessionId.leastSignificantBits)
            putLong(frame.requestId); putShort(frame.payload.size.toShort()); put(frame.payload)
        }.array()
    }

    fun decode(bytes: ByteArray): Frame? {
        if (bytes.size !in HEADER_BYTES..MAX_FRAME_BYTES) return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        if (buffer.get().toInt() != VERSION) return null
        val type = Type.fromWire(buffer.get().toInt() and 0xff) ?: return null
        val session = UUID(buffer.long, buffer.long)
        val request = buffer.long
        val length = buffer.short.toInt() and 0xffff
        if (length > MAX_PAYLOAD_BYTES || length != buffer.remaining()) return null
        return Frame(type, session, request, ByteArray(length).also(buffer::get))
    }
}
