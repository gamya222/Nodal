package com.nodal.app.domain.model

import java.time.Instant
import java.util.UUID

data class DeviceIdentity(val deviceId: UUID, val username: String, val createdAt: Instant, val keyGeneration: UUID? = null)

internal fun String.shortNodalId() = replace("-", "").take(12)
