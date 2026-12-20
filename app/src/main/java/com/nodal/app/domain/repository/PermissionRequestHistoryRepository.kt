package com.nodal.app.domain.repository

import kotlinx.coroutines.flow.Flow

interface PermissionRequestHistoryRepository {
    fun observeRequestedPermissions(): Flow<Result<Set<String>>>
    suspend fun recordRequested(permissions: Collection<String>): Result<Unit>
}
