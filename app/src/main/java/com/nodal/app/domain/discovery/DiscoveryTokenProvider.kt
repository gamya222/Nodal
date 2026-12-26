package com.nodal.app.domain.discovery

import java.security.SecureRandom

/** Process-local token lifetime. Called on the same main thread as the session coordinator. */
internal class DiscoveryTokenProvider(
    private val now: () -> Long,
    private val inactivityGraceMs: Long = 30_000,
    private val newToken: () -> Long = { random.nextLong() },
) {
    private companion object {
        val random by lazy { SecureRandom() }
    }

    private var token: Long? = null
    private var activeSessions = 0
    private var lastEndedAt = 0L
    private var createdAt = 0L

    fun sessionStarted(rotateIfOlderThanMs: Long? = null): Long {
        val current = token
        val time = now()
        val expired = rotateIfOlderThanMs?.let { time - createdAt >= it } == true
        val selected = if (current == null || (activeSessions == 0 && (time - lastEndedAt >= inactivityGraceMs || expired))) {
            createdAt = time
            newToken()
        } else {
            current
        }
        token = selected
        activeSessions++
        return selected
    }

    fun sessionEnded() {
        check(activeSessions > 0)
        activeSessions--
        if (activeSessions == 0) lastEndedAt = now()
    }
}
