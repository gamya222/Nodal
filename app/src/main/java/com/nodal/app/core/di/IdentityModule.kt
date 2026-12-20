package com.nodal.app.core.di

import android.content.Context
import androidx.datastore.preferences.preferencesDataStore
import com.nodal.app.data.local.IdentityDataStoreRepository
import com.nodal.app.data.local.DataStorePermissionRequestHistoryRepository
import com.nodal.app.domain.repository.DeviceIdentityRepository
import com.nodal.app.domain.repository.PermissionRequestHistoryRepository
import com.nodal.app.domain.usecase.UsernameValidator
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.time.Clock
import java.util.UUID
import javax.inject.Singleton

private val Context.identityStore by preferencesDataStore("nodal_identity")

@Module
@InstallIn(SingletonComponent::class)
object IdentityModule {
    @Provides @Singleton fun validator() = UsernameValidator()
    @Provides @Singleton fun clock(): Clock = Clock.systemUTC()
    @Provides @Singleton fun uuidFactory(): () -> UUID = UUID::randomUUID
    @Provides @Singleton fun repository(@ApplicationContext context: Context, validator: UsernameValidator, clock: Clock, uuidFactory: () -> UUID): DeviceIdentityRepository = IdentityDataStoreRepository(context.identityStore, validator, clock, uuidFactory)
    @Provides @Singleton fun permissionHistory(@ApplicationContext context: Context): PermissionRequestHistoryRepository = DataStorePermissionRequestHistoryRepository(context.identityStore)
}
