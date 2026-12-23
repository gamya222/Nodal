package com.nodal.app.domain.connection

import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectionControlProtocolTest {
    @Test fun encodesAndDecodesVersionedFrame() {
        val frame = ConnectionControlProtocol.Frame(ConnectionControlProtocol.Type.REQUEST, UUID.randomUUID(), 7, byteArrayOf(1, 2))
        val result = ConnectionControlProtocol.decode(ConnectionControlProtocol.encode(frame))!!
        assertEquals(frame.type, result.type); assertEquals(frame.sessionId, result.sessionId); assertEquals(frame.requestId, result.requestId); assertArrayEquals(frame.payload, result.payload)
    }
    @Test fun rejectsMalformedAndUnknownVersionFrames() {
        assertNull(ConnectionControlProtocol.decode(byteArrayOf(1)))
        val bytes = ConnectionControlProtocol.encode(ConnectionControlProtocol.Frame(ConnectionControlProtocol.Type.CANCEL, UUID.randomUUID(), 1)).also { it[0] = 2 }
        assertNull(ConnectionControlProtocol.decode(bytes))
    }
    @Test fun reassemblesBoundedFragments() {
        val frame = ConnectionControlProtocol.encode(ConnectionControlProtocol.Frame(ConnectionControlProtocol.Type.IDENTITY, UUID.randomUUID(), 1, ByteArray(100) { it.toByte() }))
        val reassembler = ControlFragments.Reassembler()
        val restored = ControlFragments.split(frame, 20, 3).mapNotNull(reassembler::accept).single()
        assertArrayEquals(frame, restored)
    }
}
