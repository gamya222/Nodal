package com.nodal.app.data.communication

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

private val Context.communicationStore by preferencesDataStore("nodal_communication")

internal data class CommunicationPreferences(val enabled: Boolean = false, val previews: Boolean = false)

@Singleton
internal class CommunicationSettings @Inject constructor(@ApplicationContext context: Context) {
    private val store = context.communicationStore
    private val enabled = booleanPreferencesKey("enabled")
    private val previews = booleanPreferencesKey("previews")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val preferences = store.data.map { Result.success(CommunicationPreferences(it[enabled] == true, it[previews] == true)) }
        .catch { emit(Result.failure(it)) }
        .stateIn(scope, SharingStarted.Eagerly, null)

    suspend fun enable(value: Boolean) { store.edit { it[enabled] = value } }

    suspend fun previews(value: Boolean) { store.edit { it[previews] = value } }
}
