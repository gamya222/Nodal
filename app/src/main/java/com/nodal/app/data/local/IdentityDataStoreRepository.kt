package com.nodal.app.data.local

import androidx.datastore.core.DataStore
import com.nodal.app.data.backup.BackupProfile
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nodal.app.domain.model.DeviceIdentity
import com.nodal.app.domain.repository.DeviceIdentityRepository
import com.nodal.app.domain.usecase.UsernameValidation
import com.nodal.app.domain.usecase.UsernameValidator
import java.time.Clock
import java.time.Instant
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Singleton
class IdentityDataStoreRepository @Inject constructor(
    private val store: DataStore<Preferences>,
    private val validator: UsernameValidator,
    private val clock: Clock,
    private val uuidFactory: () -> UUID,
) : DeviceIdentityRepository {
    private val mutex = Mutex()
    override fun observe(): Flow<Result<DeviceIdentity?>> = store.data.map { prefs -> runCatching { read(prefs) } }.catch { emit(Result.failure(it)) }
    override suspend fun initialize(username: String): Result<DeviceIdentity> = mutex.withLock {
        try {
            val clean = validated(username)
            val current = read(store.data.first())
            Result.success(current ?: DeviceIdentity(uuidFactory(), clean, clock.instant()).also { write(it) })
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            Result.failure(error)
        }
    }
    override suspend fun updateUsername(username: String): Result<DeviceIdentity> = mutex.withLock {
        try {
            val current = read(store.data.first()) ?: error("Profile has not been created.")
            Result.success(current.copy(username = validated(username)).also { write(it) })
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            Result.failure(error)
        }
    }
    private fun validated(value: String): String = when (val validation = validator.validate(value)) { is UsernameValidation.Valid -> validation.value; is UsernameValidation.Invalid -> error(validation.message) }
    internal suspend fun <T : Any> withBackupProfile(block: suspend (BackupProfile) -> T): T {
        var result: T? = null
        store.updateData { current ->
            val identity = read(current) ?: error("Create a profile before backing up.")
            val revision = current[REVISION]?.let(UUID::fromString) ?: UUID(0, 0)
            result = block(BackupProfile(identity, revision))
            current
        }
        return checkNotNull(result)
    }

    internal suspend fun currentBackupProfile(): BackupProfile? {
        val preferences = store.data.first()
        val identity = read(preferences) ?: return null
        return BackupProfile(identity, preferences[REVISION]?.let(UUID::fromString) ?: UUID(0, 0))
    }

    internal suspend fun restoreProfile(profile: BackupProfile?, generation: UUID?) = mutex.withLock {
        store.edit {
            if (profile == null) {
                it.remove(ID)
                it.remove(NAME)
                it.remove(CREATED)
                it.remove(REVISION)
            } else {
                it[ID] = profile.identity.deviceId.toString()
                it[NAME] = profile.identity.username
                it[CREATED] = profile.identity.createdAt.toString()
                if (profile.revision == UUID(0, 0)) it.remove(REVISION)
                else it[REVISION] = profile.revision.toString()
            }
            if (generation == null) it.remove(KEY_GENERATION)
            else it[KEY_GENERATION] = generation.toString()
        }
        Unit
    }

    private fun read(p: Preferences): DeviceIdentity? { val id=p[ID]; val name=p[NAME]; val created=p[CREATED]; if (id==null&&name==null&&created==null) return null; require(id!=null&&name!=null&&created!=null){"Persisted identity is incomplete."}; return DeviceIdentity(UUID.fromString(id),name,Instant.parse(created),p[KEY_GENERATION]?.let(UUID::fromString)) }
    private suspend fun write(identity: DeviceIdentity) { store.edit { it[ID]=identity.deviceId.toString(); it[NAME]=identity.username; it[CREATED]=identity.createdAt.toString(); it[REVISION]=UUID.randomUUID().toString() } }
    private companion object { val ID=stringPreferencesKey("device_id"); val NAME=stringPreferencesKey("username"); val CREATED=stringPreferencesKey("created_at"); val REVISION=stringPreferencesKey("profile_revision"); val KEY_GENERATION=stringPreferencesKey("key_generation") }
}
