package com.nodal.app.data.local

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin

internal class PreferencesDataStoreTestHarness {
    private val directory = createTempDirectory("nodal-datastore-").toFile()
    fun open(name: String): Handle { val job=SupervisorJob(); return Handle(PreferenceDataStoreFactory.create(scope=CoroutineScope(job + Dispatchers.IO.limitedParallelism(1)), produceFile={File(directory,"$name.preferences_pb")}), job) }
    suspend fun close(handle: Handle) { handle.job.cancelAndJoin() }
    fun cleanup() { directory.deleteRecursively() }
    data class Handle(val store: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>, val job: kotlinx.coroutines.Job)
}
