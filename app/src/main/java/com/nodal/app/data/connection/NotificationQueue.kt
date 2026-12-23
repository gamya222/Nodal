package com.nodal.app.data.connection

/** One-peer callback-driven notification queue; Android supplies submission and timeout scheduling. */
internal class NotificationQueue(
    private val submit: (String, ByteArray) -> Boolean,
    private val timeout: (Runnable) -> Unit,
    private val cancelTimeout: (Runnable) -> Unit,
) {
    private data class Pending(val peer: String, val fragments: ArrayDeque<ByteArray>, val done: (Boolean) -> Unit)
    private val pending = ArrayDeque<Pending>()
    private val expiry = Runnable { cancel() }

    fun enqueue(peer: String, fragments: List<ByteArray>, done: (Boolean) -> Unit): Boolean {
        if (fragments.isEmpty() || pending.size >= 4 || pending.firstOrNull()?.peer?.let { it != peer } == true) return false
        val entry = Pending(peer, ArrayDeque(fragments), done)
        pending.addLast(entry)
        if (pending.size == 1) next()
        return entry in pending
    }

    fun completed(peer: String, success: Boolean) {
        val current = pending.firstOrNull() ?: return
        if (current.peer != peer) return
        cancelTimeout(expiry)
        if (!success) return cancel()
        current.fragments.removeFirst()
        if (current.fragments.isEmpty()) {
            pending.removeFirst()
            val nextEntry = pending.firstOrNull()
            current.done(true)
            if (nextEntry == null || pending.firstOrNull() !== nextEntry) return
        }
        next()
    }

    fun cancel(peer: String? = null) {
        if (peer != null && pending.firstOrNull()?.peer != peer) return
        val cancelled = pending.toList()
        pending.clear()
        cancelTimeout(expiry)
        cancelled.forEach { it.done(false) }
    }

    private fun next() {
        val current = pending.firstOrNull() ?: return
        if (!submit(current.peer, current.fragments.first())) return cancel()
        timeout(expiry)
    }
}
