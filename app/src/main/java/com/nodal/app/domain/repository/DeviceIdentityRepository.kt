package com.nodal.app.domain.repository

import com.nodal.app.domain.model.DeviceIdentity
import kotlinx.coroutines.flow.Flow

interface DeviceIdentityRepository {
    fun observe(): Flow<Result<DeviceIdentity?>>
    suspend fun initialize(username: String): Result<DeviceIdentity>
    suspend fun updateUsername(username: String): Result<DeviceIdentity>
}
