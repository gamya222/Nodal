package com.nodal.app.core.di

import android.os.SystemClock
import com.nodal.app.domain.discovery.DiscoveryTokenProvider
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
internal object DiscoveryModule {
    @Provides
    @Singleton
    fun tokenProvider(): DiscoveryTokenProvider = DiscoveryTokenProvider(SystemClock::elapsedRealtime)
}
