package com.nodal.app.domain.connection

/** Fragment headers are four bytes: message id, index and count. Reassembly never exceeds a frame bound. */
internal object ControlFragments {
    const val DEFAULT_MTU = 23
    const val REQUESTED_MTU = 247
    fun capacity(mtu: Int) = mtu.coerceIn(DEFAULT_MTU, REQUESTED_MTU) - 3

    private const val HEADER = 4
    fun split(frame: ByteArray, payloadCapacity: Int, messageId: Int): List<ByteArray> {
        require(frame.size <= ConnectionControlProtocol.MAX_FRAME_BYTES)
        require(payloadCapacity > HEADER)
        val chunk = payloadCapacity - HEADER
        val count = (frame.size + chunk - 1) / chunk
        require(count in 1..255)
        return (0 until count).map { index ->
            // Keep fragment lengths within one byte of each other for older receivers'
            // per-fragment estimate of the reassembled size.
            val start = frame.size * index / count
            val end = frame.size * (index + 1) / count
            byteArrayOf((messageId ushr 8).toByte(), messageId.toByte(), index.toByte(), count.toByte()) + frame.copyOfRange(start, end)
        }
    }

    class Reassembler {
        private var messageId = -1
        private var count = 0
        private var stored = 0
        private var parts: Array<ByteArray?> = emptyArray()
        fun accept(fragment: ByteArray): ByteArray? {
            if (fragment.size !in (HEADER + 1)..capacity(REQUESTED_MTU)) return null
            val id = ((fragment[0].toInt() and 0xff) shl 8) or (fragment[1].toInt() and 0xff)
            val index = fragment[2].toInt() and 0xff; val total = fragment[3].toInt() and 0xff
            if (total == 0 || index >= total) return null
            if (id != messageId) { clear(); messageId = id; count = total; parts = arrayOfNulls(total) }
            if (total != count) return null
            val size = fragment.size - HEADER
            val next = stored - (parts[index]?.size ?: 0) + size
            if (next > ConnectionControlProtocol.MAX_FRAME_BYTES) { clear(); return null }
            parts[index] = fragment.copyOfRange(HEADER, fragment.size)
            stored = next
            if (parts.any { it == null }) return null
            val frame = parts.filterNotNull().fold(byteArrayOf()) { result, part -> result + part }
            clear()
            return frame.takeIf { it.size <= ConnectionControlProtocol.MAX_FRAME_BYTES }
        }
        fun clear() { messageId = -1; count = 0; stored = 0; parts = emptyArray() }
    }
}
