package com.nodal.app.data.connection

/** One-peer callback-driven notification queue; Android supplies submission and timeout scheduling. */
internal class NotificationQueue(
    private val submit: (String, ByteArray) -> Boolean,
    private val timeout: (Runnable) -> Unit,
    private val cancelTimeout: (Runnable) -> Unit,
) {
    private data class Pending(val peer: String, val fragments: ArrayDeque<ByteArray>, val done: (Boolean) -> Unit)
    private var pending: Pending? = null
    private val expiry = Runnable { finish(false) }
    fun enqueue(peer: String, fragments: List<ByteArray>, done: (Boolean) -> Unit): Boolean {
        if (pending != null || fragments.isEmpty()) return false
        pending = Pending(peer, ArrayDeque(fragments), done); next(); return pending != null
    }
    fun completed(peer: String, success: Boolean) { val current = pending ?: return; if (current.peer != peer) return; cancelTimeout(expiry); if (!success) finish(false) else { current.fragments.removeFirst(); next() } }
    fun cancel(peer: String? = null) { if (peer == null || pending?.peer == peer) finish(false) }
    private fun next() { val current = pending ?: return; val fragment = current.fragments.firstOrNull() ?: return finish(true); if (!submit(current.peer, fragment)) return finish(false); timeout(expiry) }
    private fun finish(success: Boolean) { val current = pending ?: return; pending = null; cancelTimeout(expiry); current.done(success) }
}
