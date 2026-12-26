package com.nodal.app.domain.connection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrustedReconnectScheduleTest {
    @Test fun onlyTheLowerUnsignedTokenInitiatesAndRetriesAreBounded() {
        var now = 0L
        val schedule = TrustedReconnectSchedule { now }
        assertNull(schedule.choose(-1, listOf(3)))
        assertEquals(3L, schedule.choose(2, listOf(3, 4, 1)))
        schedule.attempted(3)
        assertNull(schedule.choose(2, listOf(3, 4)))
        now = 12_000
        assertEquals(4L, schedule.choose(2, listOf(3, 4)))
        now = 60_000
        assertEquals(3L, schedule.choose(2, listOf(3, 4)))
    }
}
