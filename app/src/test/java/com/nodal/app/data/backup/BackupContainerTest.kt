package com.nodal.app.data.backup

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import javax.crypto.AEADBadTagException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class BackupContainerTest {
    private val password = "unique long backup passphrase".toCharArray()
    private val payload = "test snapshot".toByteArray()

    @Test fun roundTripAndRandomization() {
        val first = write()
        assertArrayEquals(payload, read(first))
        assertFalse(first.contentEquals(write()))
    }

    @Test fun wrongPasswordAndTamperingFailAuthentication() {
        val backup = write()
        assertThrows(AEADBadTagException::class.java) {
            BackupContainer.read(ByteArrayInputStream(backup), "wrong password".toCharArray())
        }
        for (offset in listOf(20, 36, 48, backup.lastIndex)) {
            val changed = backup.copyOf()
            changed[offset] = (changed[offset].toInt() xor 1).toByte()
            assertThrows(AEADBadTagException::class.java) { read(changed) }
        }
    }

    @Test fun invalidFramingIsRejected() {
        val backup = write()
        val futureVersion = backup.copyOf().apply { this[8] = 2 }
        val excessiveKdf = backup.copyOf().apply { this[12] = 127 }
        val excessiveLength = backup.copyOf().apply { this[16] = 127 }
        for (invalid in listOf(futureVersion, excessiveKdf, excessiveLength, backup + 0.toByte())) {
            assertThrows(IllegalArgumentException::class.java) { read(invalid) }
        }
        assertThrows(EOFException::class.java) { read(backup.copyOf(9)) }
        assertThrows(EOFException::class.java) { read(backup.copyOf(backup.size - 1)) }
    }

    private fun write() = ByteArrayOutputStream().apply {
        BackupContainer.write(this, payload, password)
    }.toByteArray()

    private fun read(bytes: ByteArray) = BackupContainer.read(ByteArrayInputStream(bytes), password)
}
