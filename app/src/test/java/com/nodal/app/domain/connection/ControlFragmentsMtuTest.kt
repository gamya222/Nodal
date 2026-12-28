package com.nodal.app.domain.connection

import org.junit.Assert.*
import org.junit.Test

class ControlFragmentsMtuTest {
    @Test fun capacityFollowsMtuAndCapsCharacteristicValues() {
        val bytes = ByteArray(512) { it.toByte() }
        for ((mtu, capacity) in listOf(0 to 20, 23 to 20, 185 to 182, 247 to 244, 517 to 244)) {
            assertEquals(capacity, ControlFragments.capacity(mtu))
            val fragments = ControlFragments.split(bytes, capacity, 23)
            val receiver = ControlFragments.Reassembler()
            for (fragment in fragments.dropLast(1)) {
                assertTrue(fragment.size <= capacity)
                assertNull(receiver.accept(fragment))
            }
            assertArrayEquals(bytes, receiver.accept(fragments.last()))
        }
    }

    @Test fun oversizedReassemblyIsDiscardedAndNextFrameStillWorks() {
        val receiver = ControlFragments.Reassembler()
        for (index in 0..2) {
            assertNull(receiver.accept(byteArrayOf(0, 1, index.toByte(), 3) + ByteArray(240)))
        }
        val frame = byteArrayOf(3, 5)
        assertArrayEquals(frame, receiver.accept(ControlFragments.split(frame, 20, 2).single()))
    }
}
