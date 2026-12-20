package com.nodal.app.data.local

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PermissionRequestHistoryRepositoryInstrumentedTest {
    private val harness = AndroidPreferencesDataStoreTestHarness()

    @After
    fun cleanup() {
        harness.cleanup()
    }

    @Test
    fun concurrentWritesRetainEveryPermission() = runBlocking {
        val handle = harness.open("concurrent")
        try {
            val repository = DataStorePermissionRequestHistoryRepository(handle.store)
            val requested = listOf("permission.a", "permission.b", "permission.a", "permission.c")

            val results = coroutineScope {
                requested.map { permission ->
                    async(Dispatchers.Default) { repository.recordRequested(listOf(permission)) }
                }.awaitAll()
            }

            results.forEach { it.getOrThrow() }
            val persisted = withTimeout(5_000) {
                repository.observeRequestedPermissions().first().getOrThrow()
            }
            assertEquals(setOf("permission.a", "permission.b", "permission.c"), persisted)
        } finally {
            withTimeout(5_000) { harness.close(handle) }
        }
    }
}
