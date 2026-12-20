package com.nodal.app.data.local

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.nodal.app.domain.usecase.UsernameValidator
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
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
class IdentityDataStoreRepositoryInstrumentedTest {
    private val harness = AndroidPreferencesDataStoreTestHarness()
    private val clock = Clock.fixed(Instant.parse("2026-12-19T00:00:00Z"), ZoneOffset.UTC)

    @After
    fun cleanup() {
        harness.cleanup()
    }

    @Test
    fun concurrentInitializationKeepsOneIdentity() = runBlocking {
        val handle = harness.open("concurrent-identity")
        try {
            val repository = repository(handle)
            val identities = coroutineScope {
                List(4) {
                    async(Dispatchers.Default) { repository.initialize("Nodal User").getOrThrow() }
                }.awaitAll()
            }

            val expected = identities.first()
            identities.forEach { assertEquals(expected.deviceId, it.deviceId); assertEquals(expected.createdAt, it.createdAt) }
            val persisted = withTimeout(5_000) { repository.observe().first().getOrThrow() }
            assertEquals(expected, persisted)
        } finally {
            withTimeout(5_000) { harness.close(handle) }
        }
    }

    @Test
    fun usernameModificationAfterRecreationPreservesIdentityMetadata() = runBlocking {
        val firstHandle = harness.open("recreated-identity")
        val original = try {
            repository(firstHandle).initialize("Original").getOrThrow()
        } finally {
            withTimeout(5_000) { harness.close(firstHandle) }
        }

        val secondHandle = harness.open("recreated-identity")
        val updated = try {
            val repository = repository(secondHandle)
            assertEquals(original, withTimeout(5_000) { repository.observe().first().getOrThrow() })
            repository.updateUsername("Updated").getOrThrow()
        } finally {
            withTimeout(5_000) { harness.close(secondHandle) }
        }

        assertEquals(original.deviceId, updated.deviceId)
        assertEquals(original.createdAt, updated.createdAt)
        assertEquals("Updated", updated.username)

        val thirdHandle = harness.open("recreated-identity")
        try {
            assertEquals(updated, withTimeout(5_000) { repository(thirdHandle).observe().first().getOrThrow() })
        } finally {
            withTimeout(5_000) { harness.close(thirdHandle) }
        }
    }

    private fun repository(handle: AndroidPreferencesDataStoreTestHarness.Handle) =
        IdentityDataStoreRepository(handle.store, UsernameValidator(), clock, UUID::randomUUID)
}
