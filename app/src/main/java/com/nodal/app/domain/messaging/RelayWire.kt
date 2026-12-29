package com.nodal.app.domain.messaging

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.UUID

internal enum class RelayKind { CARD, SUBMIT, FORWARD, RECEIPT, RETURN, UNAVAILABLE }

internal data class RelayPart(val id: UUID, val kind: RelayKind, val index: Int, val total: Int, val bytes: ByteArray) {
    fun encode(): ByteArray = ByteBuffer.allocate(20 + bytes.size).apply {
        put(1); put(kind.ordinal.toByte()); putUuid(id); put(index.toByte()); put(total.toByte()); put(bytes)
    }.array()

    companion object {
        private const val CHUNK = 480
        private const val MAX_BYTES = 960

        fun split(id: UUID, kind: RelayKind, bytes: ByteArray): List<RelayPart> {
            require(bytes.size in 1..MAX_BYTES)
            val total = (bytes.size + CHUNK - 1) / CHUNK
            return List(total) { index ->
                RelayPart(id, kind, index, total, bytes.copyOfRange(index * CHUNK, minOf(bytes.size, (index + 1) * CHUNK)))
            }
        }

        fun decode(raw: ByteArray): RelayPart? = runCatching {
            require(raw.size in 21..(20 + CHUNK))
            val buffer = ByteBuffer.wrap(raw)
            require(buffer.get() == 1.toByte())
            val kind = RelayKind.entries[buffer.get().toInt()]
            val id = buffer.uuid()
            val index = buffer.get().toInt()
            val total = buffer.get().toInt()
            require(total in 1..2 && index in 0 until total && (index == total - 1 || buffer.remaining() == CHUNK))
            RelayPart(id, kind, index, total, buffer.take(buffer.remaining(), CHUNK))
        }.getOrNull()
    }
}

/** One partial packet per authenticated session with an elapsed deadline. */
internal class RelayAssembly {
    private data class Pending(val id: UUID, val kind: RelayKind, val session: UUID, val total: Int, val expires: Long) {
        var next = 0
        val bytes = ByteArrayOutputStream()
    }
    private var pending: Pending? = null

    fun clear() { pending = null }

    companion object { const val TIMEOUT_MS = 12_000L }

    fun accept(session: UUID, part: RelayPart, now: Long): ByteArray? {
        if (part.index == 0) pending = Pending(part.id, part.kind, session, part.total, now + TIMEOUT_MS)
        val active = pending ?: return null
        if (active.session != session || active.id != part.id || active.kind != part.kind || active.total != part.total ||
            active.next != part.index || now >= active.expires) return null
        active.bytes.write(part.bytes)
        active.next++
        if (active.next != active.total) return null
        clear()
        return active.bytes.toByteArray()
    }
}
