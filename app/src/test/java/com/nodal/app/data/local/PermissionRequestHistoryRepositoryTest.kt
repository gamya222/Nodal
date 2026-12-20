package com.nodal.app.data.local

import com.nodal.app.domain.repository.PermissionRequestHistoryRepository
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.Ignore

class PermissionRequestHistoryRepositoryTest {
    private val harness=PreferencesDataStoreTestHarness()
    @After fun close(){harness.cleanup()}
    @Ignore("Windows JVM DataStore atomic rename IOException; preserved diagnostic")
    @Test fun windowsConcurrentWritesDiagnostic() = runBlocking { val handle=harness.open("concurrent"); try { val repo=DataStorePermissionRequestHistoryRepository(handle.store); val results=listOf("a","b","a","c").map{async{repo.recordRequested(listOf(it))}}.awaitAll(); results.forEach { it.getOrThrow() }; val persisted=withTimeout(5_000){repo.observeRequestedPermissions().first().getOrThrow()}; assertEquals(setOf("a","b","c"),persisted) } finally { harness.close(handle) } }
    @Test fun persistsAcrossSequentialRecreation() = runBlocking { val first=harness.open("recreate"); try { val repo=DataStorePermissionRequestHistoryRepository(first.store); repo.recordRequested(listOf("a","b")).getOrThrow(); assertEquals(setOf("a","b"),withTimeout(5_000){repo.observeRequestedPermissions().first { it.getOrThrow().size == 2 }.getOrThrow()}) } finally { withTimeout(5_000){harness.close(first)} }; val second=harness.open("recreate"); try { assertEquals(setOf("a","b"),withTimeout(5_000){DataStorePermissionRequestHistoryRepository(second.store).observeRequestedPermissions().first { it.getOrThrow().size == 2 }.getOrThrow()}) } finally { withTimeout(5_000){harness.close(second)} } }
    @Test fun startsEmptyAndIsIdempotent() = runBlocking { val handle=harness.open("empty"); val repo=DataStorePermissionRequestHistoryRepository(handle.store); assertTrue(repo.observeRequestedPermissions().first().getOrThrow().isEmpty()); repo.recordRequested(listOf("a","a")).getOrThrow(); repo.recordRequested(listOf("a")).getOrThrow(); assertEquals(setOf("a"),repo.observeRequestedPermissions().first { it.getOrThrow().isNotEmpty() }.getOrThrow()); harness.close(handle) }
    @Test fun readIOExceptionIsReportedInsteadOfEmptyHistory() = runBlocking { val error=IOException("read failed"); val result=DataStorePermissionRequestHistoryRepository(ControlledPreferencesDataStore(readFailure=error)).observeRequestedPermissions().first(); assertTrue(result.isFailure); assertEquals(error,result.exceptionOrNull()) }
    @Test fun writeIOExceptionIsReportedAsFailure() = runBlocking { val error=IOException("write failed"); val result=DataStorePermissionRequestHistoryRepository(ControlledPreferencesDataStore(writeFailure=error)).recordRequested(listOf("a")); assertTrue(result.isFailure); assertEquals(error,result.exceptionOrNull()) }
    @Test fun cancellationDuringWritePropagates() = runBlocking { val repo=DataStorePermissionRequestHistoryRepository(ControlledPreferencesDataStore(writeFailure=CancellationException("cancelled"))); try { repo.recordRequested(listOf("a")); fail("Expected cancellation to propagate.") } catch (_: CancellationException) { } }
}
