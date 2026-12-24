package com.nodal.app.domain.connection

import java.util.UUID

internal enum class TransportKind(val label: String) {
    BLE("Bluetooth LE"), WIFI_DIRECT("Wi-Fi Direct"),
}

internal enum class Protection { DEVELOPMENT_UNPROTECTED, AUTHENTICATED }

internal data class TransportEndpoint(val kind: TransportKind, val discoveryId: Long)
internal data class TransportCandidate(
    val endpoint: TransportEndpoint,
    val eligible: Boolean,
    val protection: Protection = Protection.DEVELOPMENT_UNPROTECTED,
    val recoveryHint: Long? = null,
)

/** Foreground hints nominate an endpoint for a new request. They never confer approval. */
internal class TransportPolicy {
    private val known = mutableMapOf<TransportEndpoint, UUID>()
    private val recoveryHints = mutableMapOf<UUID, Long>()

    fun remember(endpoint: TransportEndpoint, peer: UUID, recoveryHint: Long? = null) {
        // Each peer needs at most the latest endpoint on each transport.
        known.entries.removeAll { it.value == peer && it.key.kind == endpoint.kind }
        known[endpoint] = peer
        if (recoveryHint != null) recoveryHints[peer] = recoveryHint
    }

    fun forget(endpoint: TransportEndpoint) { known.remove(endpoint) }

    fun choose(
        peer: UUID,
        candidates: List<TransportCandidate>,
        active: TransportKind? = null,
        definitiveFailure: Boolean = false,
        requiredProtection: Protection = Protection.DEVELOPMENT_UNPROTECTED,
    ): TransportEndpoint? {
        if (active != null && !definitiveFailure) return null
        val ready = candidates.filter { it.endpoint.kind == TransportKind.BLE && it.eligible && it.protection == requiredProtection  }
        val hint = recoveryHints[peer]?.takeIf { value -> recoveryHints.count { it.value == value } == 1 }
        val eligible = ready.filter { candidate ->
            val owner = known[candidate.endpoint]
            if (owner != null) owner == peer
            else hint != null && candidate.recoveryHint == hint &&
                ready.count { it.endpoint.kind == candidate.endpoint.kind && it.recoveryHint == hint } == 1
        }
        return eligible.minByOrNull { it.endpoint.discoveryId }?.endpoint
    }
}
