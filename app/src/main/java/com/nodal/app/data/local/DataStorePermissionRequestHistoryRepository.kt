package com.nodal.app.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.nodal.app.domain.repository.PermissionRequestHistoryRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.CancellationException

@Singleton
class DataStorePermissionRequestHistoryRepository @Inject constructor(
    private val store: DataStore<Preferences>,
) : PermissionRequestHistoryRepository {
    override fun observeRequestedPermissions(): Flow<Result<Set<String>>> = store.data
        .map { preferences -> Result.success(preferences[REQUESTED] ?: emptySet()) }
        .catch { error -> emit(Result.failure(error)) }

    override suspend fun recordRequested(permissions: Collection<String>): Result<Unit> = try {
        require(permissions.none { it.isBlank() }) { "Permission names cannot be blank." }
        store.edit { preferences ->
            preferences[REQUESTED] = (preferences[REQUESTED] ?: emptySet()) + permissions
        }
        Result.success(Unit)
    } catch (error: CancellationException) { throw error } catch (error: Throwable) { Result.failure(error) }

    private companion object {
        val REQUESTED = stringSetPreferencesKey("requested_runtime_permissions")
    }
}
