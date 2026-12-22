package com.nodal.app.presentation.identity

import com.nodal.app.domain.model.DeviceIdentity
import com.nodal.app.domain.repository.DeviceIdentityRepository
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class IdentityViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val original = DeviceIdentity(UUID.randomUUID(), "Original", Instant.parse("2026-01-01T00:00:00Z"))

    @Before fun setup() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    @Test fun successfulSaveCompletesWithoutAnotherObservation() {
        val repo = FakeRepository()
        val vm = IdentityViewModel(repo)
        dispatcher.scheduler.advanceUntilIdle()
        vm.save("Updated")
        dispatcher.scheduler.advanceUntilIdle()
        assertFalse(vm.state.value.saving)
        assertEquals(original.copy(username = "Updated"), vm.state.value.identity)
        assertEquals(1L, vm.state.value.saveVersion)
    }

    @Test fun failureAndCancellationReleaseSavingState() {
        val repo = FakeRepository()
        val vm = IdentityViewModel(repo)
        dispatcher.scheduler.advanceUntilIdle()
        repo.failure = IllegalArgumentException("Invalid username")
        vm.save("Invalid")
        dispatcher.scheduler.advanceUntilIdle()
        assertFalse(vm.state.value.saving)
        assertEquals("Invalid username", vm.state.value.error)
        assertEquals(original, vm.state.value.identity)
        repo.failure = CancellationException("cancelled")
        vm.save("Cancelled")
        dispatcher.scheduler.advanceUntilIdle()
        assertFalse(vm.state.value.saving)
        assertEquals(original, vm.state.value.identity)
    }

    @Test fun repeatedRequestsDoNotStartConcurrentWrites() {
        val repo = FakeRepository()
        repo.gate = CompletableDeferred()
        val vm = IdentityViewModel(repo)
        dispatcher.scheduler.advanceUntilIdle()
        vm.save("First")
        vm.save("Second")
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.state.value.saving)
        assertEquals(1, repo.writes)
        repo.gate!!.complete(Unit)
        dispatcher.scheduler.advanceUntilIdle()
        assertFalse(vm.state.value.saving)
        assertEquals("First", vm.state.value.identity?.username)
    }

    private inner class FakeRepository : DeviceIdentityRepository {
        var failure: Throwable? = null
        var gate: CompletableDeferred<Unit>? = null
        var writes = 0
        override fun observe() = flowOf(Result.success<DeviceIdentity?>(original))
        override suspend fun initialize(username: String) = error("Unexpected initialization")
        override suspend fun updateUsername(username: String): Result<DeviceIdentity> {
            writes++
            gate?.await()
            failure?.let { throw it }
            return Result.success(original.copy(username = username))
        }
    }
}