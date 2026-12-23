package com.nodal.app.domain.discovery

import java.nio.ByteBuffer

internal object DiscoveryProtocol {
    const val SERVICE_UUID = "97e22b87-1f8d-4cb2-bdf8-810ceba17743"
    const val VERSION = 1
    const val PAYLOAD_BYTES = 9

    fun encode(token: Long): ByteArray =
        ByteBuffer.allocate(PAYLOAD_BYTES).put(VERSION.toByte()).putLong(token).array()

    fun decode(bytes: ByteArray?): Long? {
        if (bytes == null || bytes.size != PAYLOAD_BYTES || bytes[0] != VERSION.toByte()) return null
        return ByteBuffer.wrap(bytes, 1, Long.SIZE_BYTES).long
    }
}
