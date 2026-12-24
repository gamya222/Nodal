package com.nodal.app.data.connection

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TcpControlFramesTest {
    @Test fun tcpGroupOwnerCanBeEitherLogicalRoleAndCloseSignalsEof() = runBlocking {
        for (ownerRequests in listOf(true, false)) {
            val address = InetAddress.getByName("127.0.0.1")
            val port = ServerSocket(0, 1, address).use { it.localPort }
            val events = Channel<String>(8)
            val owner = TcpControlLink(this, ownerRequests, { events.trySend("owner ready") },
                { events.trySend("owner received ${it[0]}") }, { events.trySend("owner failed") }, port)
            val client = TcpControlLink(this, !ownerRequests, { events.trySend("client ready") },
                { events.trySend("client received ${it[0]}") }, { events.trySend("client failed") }, port)
            try {
                withTimeout(8_000) {
                    owner.start(true, address)
                    client.start(false, address)
                    assertEquals(setOf("owner ready", "client ready"), setOf(events.receive(), events.receive()))
                    assertTrue(owner.send(ByteArray(28) { 1 }))
                    assertTrue(client.send(ByteArray(28) { 2 }))
                    assertEquals(setOf("owner received 2", "client received 1"), setOf(events.receive(), events.receive()))
                    owner.close()
                    assertEquals("client failed", events.receive())
                }
            } finally {
                client.close()
                owner.close()
                events.close()
            }
        }
    }
    @Test fun clientWaitsForDelayedGroupOwnerAfterImmediateConnectionRefusals() = runBlocking {
        val address = InetAddress.getLoopbackAddress()
        val port = ServerSocket(0, 1, address).use { it.localPort }
        val events = Channel<String>(4)
        val refused = CompletableDeferred<Unit>()
        val owner = TcpControlLink(this, false, { events.trySend("owner ready") },
            {}, { events.trySend("owner failed") }, port)
        val client = TcpControlLink(this, true, { events.trySend("client ready") },
            {}, { events.trySend("client failed") }, port, trace = {
                if (it.startsWith("TCP client attempt failed")) refused.complete(Unit)
            })
        try {
            withTimeout(8_000) {
                client.start(false, address, address)
                refused.await()
                // Model an owner whose group callback comes after six immediate refusals.
                delay(1_800)
                owner.start(true, address)
                assertEquals(setOf("owner ready", "client ready"), setOf(events.receive(), events.receive()))
            }
        } finally {
            client.close()
            owner.close()
            events.close()
        }
    }

    @Test fun readsAdjacentFramesAcrossPartialReads() {
        val first = ByteArray(28) { 1 }
        val second = ByteArray(540) { it.toByte() }
        val wire = ByteArrayOutputStream()
        val output = DataOutputStream(wire)
        TcpControlFrames.write(output, first)
        TcpControlFrames.write(output, second)
        val input = DataInputStream(object : FilterInputStream(ByteArrayInputStream(wire.toByteArray())) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                super.read(bytes, offset, minOf(3, length))
        })
        assertArrayEquals(first, TcpControlFrames.read(input))
        assertArrayEquals(second, TcpControlFrames.read(input))
        assertThrows(EOFException::class.java) { TcpControlFrames.read(input) }
    }

    @Test fun rejectsInvalidLengthsBeforeReadingPayload() {
        for (length in listOf(-1, 0, 27, 541, Int.MAX_VALUE)) {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).writeInt(length)
            assertThrows(IOException::class.java) {
                TcpControlFrames.read(DataInputStream(ByteArrayInputStream(bytes.toByteArray())))
            }
        }
    }

    @Test fun rejectsTruncatedBody() {
        val input = DataInputStream(ByteArrayInputStream(byteArrayOf(0, 0, 0, 28, 1)))
        assertThrows(EOFException::class.java) { TcpControlFrames.read(input) }
    }

    @Test fun introductionRequiresOneRequesterIndependentOfSocketRole() {
        fun preface(role: Int) = DataInputStream(ByteArrayInputStream(
            byteArrayOf(0x4e, 0x4f, 0x44, 0x4c, 1, role.toByte()),
        ))
        val wire = ByteArrayOutputStream()
        TcpControlFrames.introduction(preface(0), DataOutputStream(wire), true)
        assertArrayEquals(byteArrayOf(0x4e, 0x4f, 0x44, 0x4c, 1, 1), wire.toByteArray())
        TcpControlFrames.introduction(preface(1), DataOutputStream(ByteArrayOutputStream()), false)
        assertThrows(IOException::class.java) {
            TcpControlFrames.introduction(preface(1), DataOutputStream(ByteArrayOutputStream()), true)
        }
        assertThrows(IOException::class.java) {
            TcpControlFrames.introduction(preface(2), DataOutputStream(ByteArrayOutputStream()), false)
        }
    }
}
