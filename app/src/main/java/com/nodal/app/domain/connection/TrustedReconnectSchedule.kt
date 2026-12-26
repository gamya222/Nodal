package com.nodal.app.domain.connection

/** Temporary discovery tokens only arbitrate who probes. TLS decides which peers can reconnect. */
internal class TrustedReconnectSchedule(private val now: () -> Long) {
    private val attempts = LinkedHashMap<Long, Long>()
    private var nextAttempt = 0L

    fun choose(localToken: Long, candidates: List<Long>): Long? {
        val time = now()
        if (time < nextAttempt) return null
        attempts.entries.removeAll { time >= it.value }
        return candidates.filter { localToken.toULong() < it.toULong() && it !in attempts }
            .minByOrNull { it.toULong() }
    }

    fun attempted(token: Long) {
        val time = now()
        nextAttempt = time + 12_000
        if (attempts.size == 64) attempts.remove(attempts.keys.first())
        attempts[token] = time + 60_000
    }
}
