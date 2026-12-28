package com.nodal.app.domain.messaging

import com.nodal.app.data.messaging.AttachmentDisk
import com.nodal.app.domain.connection.TransportKind
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AttachmentProtocolTest {
    private val id = UUID.randomUUID()
    private val sender = UUID.randomUUID().toString()

    @Test fun wifiIdleDeadlineStartsOnlyAfterLastTransfer() {
        var now = 0L
        val lease = AttachmentWifiLease { now }
        val second = UUID.randomUUID()
        lease.use(id)
        lease.use(second)
        assertFalse(lease.finish(id))
        now = 70_000
        assertFalse(lease.expired())
        assertTrue(lease.finish(second))
        now = 100_000
        assertFalse(lease.finish(second))
        lease.use(id)
        now = 200_000
        assertFalse(lease.expired())
        assertTrue(lease.finish(id))
        now += AttachmentPolicy.WIFI_IDLE_MS
        assertTrue(lease.expired())
    }

    @Test fun wireBoundsAndTransportPolicy() {
        val info = AttachmentInfo("draft.txt", "text/plain", AttachmentPolicy.BLE_LIMIT, "a".repeat(64))
        val offer = AttachmentFrame.Offer(id, 1, info)
        assertEquals(offer, AttachmentFrame.decode(AttachmentFrame.encode(offer)))
        assertFalse(info.copy(size = AttachmentPolicy.MAX_BYTES + 1).valid())
        assertFalse(info.copy(mime = "application/x-msdownload").valid())
        assertFalse(info.copy(name = "../../name").valid())
        assertTrue(AttachmentPolicy.validName(AttachmentPolicy.safeName("../\u202ebad\u0000.txt")))
        assertEquals(TransportKind.BLE, AttachmentPolicy.requiredTransport(info.size))
        assertEquals(TransportKind.WIFI_DIRECT, AttachmentPolicy.requiredTransport(info.size + 1))
        assertFalse(AttachmentPolicy.allowed(info.size + 1, TransportKind.BLE))
        val chunk = AttachmentFrame.Chunk(id, 0, ByteArray(AttachmentFrame.CHUNK_BYTES) { 2 })
        assertArrayEquals(chunk.bytes, (AttachmentFrame.decode(AttachmentFrame.encode(chunk)) as AttachmentFrame.Chunk).bytes)
        assertNull(AttachmentFrame.decode(AttachmentFrame.encode(chunk).copyOf(513)))
        assertNull(AttachmentFrame.decode(AttachmentFrame.encode(offer).also { it[0] = 9 }))
        assertNull(AttachmentFrame.decode(AttachmentFrame.encode(offer).dropLast(1).toByteArray()))
    }

    @Test fun attachmentTransportUses128KiBBoundary() {
        for (size in listOf(32_768, 52_579, 131_072)) {
            assertEquals(TransportKind.BLE, AttachmentPolicy.requiredTransport(size))
            assertTrue(AttachmentPolicy.allowed(size, TransportKind.BLE))
        }
        assertEquals(TransportKind.WIFI_DIRECT, AttachmentPolicy.requiredTransport(131_073))
        assertFalse(AttachmentPolicy.allowed(131_073, TransportKind.BLE))
        assertEquals(25 * 1024 * 1024, AttachmentPolicy.MAX_BYTES)
    }

    @Test fun stageVerifyDuplicateAndRejectCorruptContent() = runBlocking {
        val root = Files.createTempDirectory("nodal-attachment-test").toFile()
        try {
            val disk = AttachmentDisk(root)
            val bytes = "original test file".encodeToByteArray()
            val original = root.resolve("original.txt").apply { writeBytes(bytes) }
            val outgoing = id.toString()
            val incoming = UUID.randomUUID().toString()
            val info = disk.stage(sender, outgoing, "original.txt", "text/plain", original::inputStream)
            disk.begin(sender, incoming, bytes.size)
            assertThrows(IllegalArgumentException::class.java) { disk.append(sender, incoming, bytes.size, 1, bytes) }
            assertEquals(bytes.size, disk.append(sender, incoming, bytes.size, 0, bytes))
            assertEquals(bytes.size, disk.append(sender, incoming, bytes.size, 0, bytes))
            assertThrows(IllegalArgumentException::class.java) {
                disk.append(sender, incoming, bytes.size, 0, bytes.copyOf().also { it[0] = 5 })
            }
            assertFalse(disk.finish(sender, incoming, info.copy(sha256 = "0".repeat(64))))
            assertFalse(disk.file(sender, incoming).exists())
            assertTrue(disk.finish(sender, incoming, info))
            assertArrayEquals(bytes, disk.file(sender, incoming).readBytes())
            assertFalse(disk.finish(sender, incoming, info))
            disk.remove(sender, outgoing)
            assertArrayEquals(bytes, original.readBytes())
            assertThrows(IllegalArgumentException::class.java) { disk.file(sender, "../original") }
        } finally { root.deleteRecursively() }
        Unit
    }

    @Test fun unavailableSourceAndFullDiskLeaveNoStagedFile() = runBlocking {
        val root = Files.createTempDirectory("nodal-attachment-space").toFile()
        try {
            var free = 0L
            val disk = AttachmentDisk(root, free = { free })
            suspend fun attempt(source: () -> java.io.InputStream) = runCatching {
                disk.stage(sender, id.toString(), "a.txt", "text/plain", source)
            }
            assertTrue(attempt { "a".byteInputStream() }.isFailure)
            free = Long.MAX_VALUE
            assertTrue(attempt { throw java.io.FileNotFoundException() }.isFailure)
            assertTrue(root.list().orEmpty().isEmpty())
            disk.begin(sender, id.toString(), 10)
            disk.removePartials()
            assertTrue(root.list().orEmpty().isEmpty())
        } finally { root.deleteRecursively() }
        Unit
    }
}
