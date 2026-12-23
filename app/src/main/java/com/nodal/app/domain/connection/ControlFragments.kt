package com.nodal.app.domain.connection

/** Fragment headers are four bytes: message id, index and count. Reassembly never exceeds a frame bound. */
internal object ControlFragments {
    private const val HEADER = 4
    fun split(frame: ByteArray, payloadCapacity: Int, messageId: Int): List<ByteArray> {
        require(frame.size <= ConnectionControlProtocol.MAX_FRAME_BYTES)
        require(payloadCapacity > HEADER)
        val chunk = payloadCapacity - HEADER
        val count = (frame.size + chunk - 1) / chunk
        require(count in 1..255)
        return (0 until count).map { index ->
            val start = index * chunk; val end = minOf(frame.size, start + chunk)
            byteArrayOf((messageId ushr 8).toByte(), messageId.toByte(), index.toByte(), count.toByte()) + frame.copyOfRange(start, end)
        }
    }

    class Reassembler {
        private var messageId = -1
        private var count = 0
        private var parts: Array<ByteArray?> = emptyArray()
        fun accept(fragment: ByteArray): ByteArray? {
            if (fragment.size <= HEADER) return null
            val id = ((fragment[0].toInt() and 0xff) shl 8) or (fragment[1].toInt() and 0xff)
            val index = fragment[2].toInt() and 0xff; val total = fragment[3].toInt() and 0xff
            if (total == 0 || index >= total || total * (fragment.size - HEADER) > ConnectionControlProtocol.MAX_FRAME_BYTES + total * HEADER) return null
            if (id != messageId) { messageId = id; count = total; parts = arrayOfNulls(total) }
            if (total != count) return null
            parts[index] = fragment.copyOfRange(HEADER, fragment.size)
            if (parts.any { it == null }) return null
            val frame = parts.filterNotNull().fold(byteArrayOf()) { result, part -> result + part }
            clear()
            return frame.takeIf { it.size <= ConnectionControlProtocol.MAX_FRAME_BYTES }
        }
        fun clear() { messageId = -1; count = 0; parts = emptyArray() }
    }
}
