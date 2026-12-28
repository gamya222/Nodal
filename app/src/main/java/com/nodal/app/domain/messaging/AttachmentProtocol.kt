package com.nodal.app.domain.messaging

import com.nodal.app.domain.connection.ConnectionControlProtocol
import com.nodal.app.domain.connection.TransportKind
import java.nio.ByteBuffer
import java.util.UUID

internal object AttachmentPolicy {
    const val BLE_LIMIT = 128 * 1024
    const val MAX_BYTES = 25 * 1024 * 1024
    const val WIFI_IDLE_MS = 60_000L
    val types = setOf("image/jpeg", "image/png", "image/webp", "image/gif", "application/pdf", "text/plain",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document")
    fun requiredTransport(size: Int) = if (size <= BLE_LIMIT) TransportKind.BLE else TransportKind.WIFI_DIRECT
    fun allowed(size: Int, transport: TransportKind?) = transport == TransportKind.WIFI_DIRECT ||
        (transport == TransportKind.BLE && size <= BLE_LIMIT)
    fun safeName(raw: String): String = raw.take(256).map { char ->
        if (char.isISOControl() || CharCategory.FORMAT == char.category || char in "/\\:*?\"<>|") '_' else char
    }.joinToString("").take(60).trim { it == '.' || it.isWhitespace() }.let {
        if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1).trimEnd { char -> char == '.' || char.isWhitespace() } else it
    }.ifBlank { "Attachment" }
    fun validName(name: String) = name == safeName(name) && name.isNotEmpty() && name.encodeToByteArray().size <= 240 &&
        runCatching { name.encodeToByteArray(throwOnInvalidSequence = true) }.isSuccess
}

/** A late completion cannot shorten another transfer's lease or reset an existing idle timer. */
internal class AttachmentWifiLease(private val now: () -> Long) {
    private val transfers = mutableSetOf<UUID>()
    private var idleAt: Long? = null
    val active get() = transfers.isNotEmpty()

    fun use(id: UUID) { transfers += id; idleAt = null }
    fun finish(id: UUID): Boolean {
        if (!transfers.remove(id) || active) return false
        idleAt = now() + AttachmentPolicy.WIFI_IDLE_MS
        return true
    }
    fun expired() = idleAt?.let { now() >= it } == true && !active
    fun clear() { transfers.clear(); idleAt = null }
}

internal data class AttachmentInfo(val name: String, val mime: String, val size: Int, val sha256: String) {
    fun valid() = AttachmentPolicy.validName(name) && mime in AttachmentPolicy.types && size in 1..AttachmentPolicy.MAX_BYTES &&
        sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' }
}

/** Wire version, operation, 128-bit transfer/message ID, then an operation-specific payload. */
internal sealed interface AttachmentFrame {
    val id: UUID
    data class Offer(override val id: UUID, val created: Long, val info: AttachmentInfo) : AttachmentFrame
    data class Accept(override val id: UUID, val wifiHint: Long?) : AttachmentFrame
    data class Chunk(override val id: UUID, val offset: Int, val bytes: ByteArray) : AttachmentFrame
    data class Progress(override val id: UUID, val offset: Int) : AttachmentFrame
    data class Signal(override val id: UUID, val op: Op) : AttachmentFrame

    enum class Op(val code: Int) {
        OFFER(1), ACCEPT(2), REJECT(3), START(4), DATA(5), PROGRESS(6), CANCEL(7), FAIL(8), COMPLETE(9), DELIVERED(10)
    }

    companion object {
        const val CHUNK_BYTES = ConnectionControlProtocol.MAX_PAYLOAD_BYTES - 22

        fun encode(frame: AttachmentFrame): ByteArray {
            val buffer = ByteBuffer.allocate(ConnectionControlProtocol.MAX_PAYLOAD_BYTES)
            val op = when (frame) {
                is Offer -> Op.OFFER
                is Accept -> Op.ACCEPT
                is Chunk -> Op.DATA
                is Progress -> Op.PROGRESS
                is Signal -> frame.op.also { require(it in signals) }
            }
            buffer.put(1).put(op.code.toByte()).putLong(frame.id.mostSignificantBits).putLong(frame.id.leastSignificantBits)
            when (frame) {
                is Offer -> {
                    require(frame.created >= 0 && frame.info.valid())
                    val name = frame.info.name.encodeToByteArray()
                    val mime = frame.info.mime.encodeToByteArray()
                    buffer.putLong(frame.created).putInt(frame.info.size).put(frame.info.sha256.encodeToByteArray())
                        .put(name.size.toByte()).put(name).put(mime.size.toByte()).put(mime)
                }
                is Accept -> frame.wifiHint?.let { buffer.putLong(it) }
                is Chunk -> {
                    require(frame.offset >= 0 && frame.bytes.size in 1..CHUNK_BYTES)
                    buffer.putInt(frame.offset).put(frame.bytes)
                }
                is Progress -> buffer.putInt(frame.offset.also { require(it in 0..AttachmentPolicy.MAX_BYTES) })
                is Signal -> Unit
            }
            return buffer.array().copyOf(buffer.position())
        }

        fun decode(bytes: ByteArray): AttachmentFrame? = runCatching {
            require(bytes.size in 18..ConnectionControlProtocol.MAX_PAYLOAD_BYTES)
            val b = ByteBuffer.wrap(bytes)
            require(b.get() == 1.toByte())
            val op = Op.entries.first { it.code == b.getUnsignedAt(1) }
            b.position(2)
            val id = UUID(b.long, b.long)
            val frame = when (op) {
                Op.OFFER -> {
                    val created = b.long.also { require(it >= 0) }
                    val size = b.int
                    val hash = b.text(64)
                    val name = b.text(b.get().toInt() and 255)
                    val mime = b.text(b.get().toInt() and 255)
                    Offer(id, created, AttachmentInfo(name, mime, size, hash).also { require(it.valid()) })
                }
                Op.ACCEPT -> Accept(id, if (b.hasRemaining()) b.long else null)
                Op.DATA -> {
                    val offset = b.int.also { require(it in 0 until AttachmentPolicy.MAX_BYTES) }
                    require(b.remaining() in 1..CHUNK_BYTES)
                    Chunk(id, offset, ByteArray(b.remaining()).also(b::get))
                }
                Op.PROGRESS -> Progress(id, b.int.also { require(it in 0..AttachmentPolicy.MAX_BYTES) })
                else -> Signal(id, op)
            }
            require(!b.hasRemaining())
            frame
        }.getOrNull()

        private val signals = setOf(Op.REJECT, Op.START, Op.CANCEL, Op.FAIL, Op.COMPLETE, Op.DELIVERED)
        private fun ByteBuffer.getUnsignedAt(index: Int) = get(index).toInt() and 255
        private fun ByteBuffer.text(size: Int) = ByteArray(size).also(::get).decodeToString(throwOnInvalidSequence = true)
    }
}
