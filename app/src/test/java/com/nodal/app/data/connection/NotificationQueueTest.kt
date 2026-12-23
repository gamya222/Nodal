package com.nodal.app.data.connection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class NotificationQueueTest {
    @Test fun sequencesCallbacksAndCleansUp() {
        val sent = mutableListOf<ByteArray>(); var expiry: Runnable? = null; var result: Boolean? = null
        val queue = NotificationQueue({ _, value -> sent += value; true }, { expiry = it }, { expiry = null })
        queue.enqueue("peer", listOf(byteArrayOf(1), byteArrayOf(2))) { result = it }
        assertEquals(1, sent.size); queue.completed("other", true); assertEquals(1, sent.size)
        queue.completed("peer", true); assertEquals(2, sent.size); queue.completed("peer", true)
        assertEquals(true, result)
    }
    @Test fun approvalAndIdentityNotificationsWaitTheirTurn() {
        val sent = mutableListOf<Byte>()
        val completed = mutableListOf<Boolean>()
        val queue = NotificationQueue({ _, value -> sent += value.single(); true }, {}, {})
        assertEquals(true, queue.enqueue("peer", listOf(byteArrayOf(1), byteArrayOf(2))) { completed += it })
        assertEquals(true, queue.enqueue("peer", listOf(byteArrayOf(3))) { completed += it })
        assertEquals(listOf<Byte>(1), sent)
        repeat(3) { queue.completed("peer", true) }
        assertEquals(listOf<Byte>(1, 2, 3), sent)
        assertEquals(listOf(true, true), completed)
    }

    @Test fun submissionFailureAndTimeoutFailQueue() {
        var result: Boolean? = null; var expiry: Runnable? = null
        val failing = NotificationQueue({ _, _ -> false }, {}, {})
        assertFalse(failing.enqueue("peer", listOf(byteArrayOf(1))) { result = it }); assertEquals(false, result)
        val timing = NotificationQueue({ _, _ -> true }, { expiry = it }, {})
        timing.enqueue("peer", listOf(byteArrayOf(1))) { result = it }; expiry!!.run(); assertEquals(false, result)
    }
}
