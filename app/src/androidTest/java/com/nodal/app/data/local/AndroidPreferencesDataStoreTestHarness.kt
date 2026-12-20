package com.nodal.app.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin

internal class AndroidPreferencesDataStoreTestHarness {
    private val directory = File(
        InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
        "nodal-datastore-tests-${UUID.randomUUID()}",
    ).apply { check(mkdirs()) }

    fun open(name: String): Handle {
        val job = SupervisorJob()
        return Handle(
            store = PreferenceDataStoreFactory.create(
                scope = CoroutineScope(job + Dispatchers.IO.limitedParallelism(1)),
                produceFile = { File(directory, "$name.preferences_pb") },
            ),
            job = job,
        )
    }

    suspend fun close(handle: Handle) {
        handle.job.cancelAndJoin()
    }

    fun cleanup() {
        directory.deleteRecursively()
    }

    data class Handle(
        val store: DataStore<Preferences>,
        val job: Job,
    )
}
