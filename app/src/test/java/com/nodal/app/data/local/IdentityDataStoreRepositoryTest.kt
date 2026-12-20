package com.nodal.app.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.nodal.app.domain.usecase.UsernameValidator
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.Ignore

class IdentityDataStoreRepositoryTest {
    private val harness = PreferencesDataStoreTestHarness()
    private val clock = Clock.fixed(Instant.parse("2026-12-19T00:00:00Z"), ZoneOffset.UTC)
    private fun repository(handle: PreferencesDataStoreTestHarness.Handle) = IdentityDataStoreRepository(handle.store, UsernameValidator(), clock, UUID::randomUUID)
    private fun repository(store: DataStore<Preferences>) = IdentityDataStoreRepository(store, UsernameValidator(), clock, UUID::randomUUID)
    @After fun cleanup() = harness.cleanup()
    @Test fun createsIdentityWithValidUuid() = runBlocking { val handle=harness.open("identity"); try { val identity=repository(handle).initialize("Nodal User").getOrThrow(); assertNotNull(identity.deviceId); assertEquals(UUID.fromString(identity.deviceId.toString()),identity.deviceId); assertEquals("Nodal User",identity.username) } finally { harness.close(handle) } }
    @Test fun repeatedInitializationPreservesIdentity() = runBlocking { val handle=harness.open("repeat"); try { val repo=repository(handle); val first=repo.initialize("First").getOrThrow(); val second=repo.initialize("Second").getOrThrow(); assertEquals(first.deviceId,second.deviceId); assertEquals(first.createdAt,second.createdAt); assertEquals("First",second.username) } finally { harness.close(handle) } }
    @Test fun persistsAcrossDataStoreRecreationAndRead() = runBlocking { val firstHandle=harness.open("persist-read"); val first=try { repository(firstHandle).initialize("First").getOrThrow() } finally { harness.close(firstHandle) }; val secondHandle=harness.open("persist-read"); try { assertEquals(first,withTimeout(5_000){repository(secondHandle).observe().first().getOrThrow()!!}) } finally { harness.close(secondHandle) } }
    @Ignore("Windows JVM DataStore atomic-rename IOException after recreation; requires equivalent Android instrumentation coverage")
    @Test fun identityModificationAfterDataStoreRecreationDiagnostic() = runBlocking { val firstHandle=harness.open("persist-write"); val first=try { repository(firstHandle).initialize("First").getOrThrow() } finally { harness.close(firstHandle) }; val secondHandle=harness.open("persist-write"); try { val updated=repository(secondHandle).updateUsername(" Updated ").getOrThrow(); assertEquals(first.deviceId,updated.deviceId); assertEquals(first.createdAt,updated.createdAt); assertEquals("Updated",updated.username) } finally { harness.close(secondHandle) } }
    @Test fun invalidUsernameDoesNotModifyPersistedIdentity() = runBlocking { val handle=harness.open("invalid"); try { val repo=repository(handle); val identity=repo.initialize("Valid").getOrThrow(); assertTrue(repo.updateUsername(" ").isFailure); assertEquals(identity,withTimeout(5_000){repo.observe().first { it.getOrThrow()!=null }.getOrThrow()}) } finally { harness.close(handle) } }
    @Test fun readIOExceptionIsReportedInsteadOfMissingIdentity() = runBlocking { val error=IOException("read failed"); val repo=repository(ControlledPreferencesDataStore(readFailure=error)); val observed=repo.observe().first(); assertTrue(observed.isFailure); assertEquals(error,observed.exceptionOrNull()); val initialized=repo.initialize("Valid"); assertTrue(initialized.isFailure); assertEquals(error,initialized.exceptionOrNull()) }
    @Test fun writeIOExceptionIsReportedAsInitializationFailure() = runBlocking { val error=IOException("write failed"); val result=repository(ControlledPreferencesDataStore(writeFailure=error)).initialize("Valid"); assertTrue(result.isFailure); assertEquals(error,result.exceptionOrNull()) }
    @Test fun cancellationDuringReadPropagates() = runBlocking { val repo=repository(ControlledPreferencesDataStore(readFailure=CancellationException("cancelled"))); try { repo.initialize("Valid"); fail("Expected cancellation to propagate.") } catch (_: CancellationException) { } }
}
