package com.nodal.app.presentation.screens.connectivity

import android.content.ContextWrapper
import com.nodal.app.domain.model.ConnectivityCapabilities
import com.nodal.app.domain.model.PermissionState
import com.nodal.app.domain.repository.PermissionRequestHistoryRepository
import com.nodal.app.domain.usecase.ConnectivityPermissionResolver
import com.nodal.app.domain.usecase.PermissionStateClassifier
import com.nodal.app.presentation.connectivity.ConnectivityInspector
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectivityViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    @Test fun startsInLoadingStateUntilHistoryResolves() {
        val viewModel = viewModel(MutableStateFlow(Result.success(emptySet<String>())))
        assertTrue(viewModel.state.value.loading)
    }

    @Test fun resolvesPermissionStatesAndRefreshesPartialGrants() = runTest {
        val history = MutableStateFlow(Result.success(emptySet<String>()))
        val viewModel = viewModel(history)
        dispatcher.scheduler.advanceUntilIdle()
        assertFalse(viewModel.state.value.loading)
        assertTrue(viewModel.state.value.permissions.all { it.state == PermissionState.NOT_YET_REQUESTED })

        val grantedPermission = viewModel.state.value.permissions.first().permission
        viewModel.refresh(mapOf(grantedPermission to true), emptyMap())
        assertEquals(PermissionState.GRANTED, viewModel.state.value.permissions.first { it.permission == grantedPermission }.state)

        val deniedPermission = viewModel.state.value.permissions.last().permission
        history.value = Result.success(setOf(deniedPermission))
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(PermissionState.DENIED_WITHOUT_RATIONALE, viewModel.state.value.permissions.first { it.permission == deniedPermission }.state)
    }

    @Test fun historyReadFailureIsExposed() = runTest {
        val viewModel = viewModel(MutableStateFlow(Result.failure(IOException("history unavailable"))))
        dispatcher.scheduler.advanceUntilIdle()
        assertFalse(viewModel.state.value.loading)
        assertTrue(viewModel.state.value.historyError)
        assertTrue(viewModel.state.value.permissions.isEmpty())
    }

    @Test fun refreshReadsUnsupportedAndDisabledCapabilities() = runTest {
        val inspector = FakeInspector(ConnectivityCapabilities(false, false, false, false, false, false))
        val viewModel = viewModel(MutableStateFlow(Result.success(emptySet<String>())), inspector)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(inspector.value, viewModel.capabilities)

        inspector.value = inspector.value.copy(bluetoothAvailable = true, bluetoothEnabled = true, wifiEnabled = true)
        viewModel.refresh(emptyMap(), emptyMap())
        assertEquals(inspector.value, viewModel.capabilities)
    }

    @Test fun wifiBroadcastUpdatesObservableCapabilities() = runTest {
        val viewModel = viewModel(MutableStateFlow(Result.success(emptySet<String>())))
        dispatcher.scheduler.advanceUntilIdle()
        viewModel.onWifiStateChanged(com.nodal.app.domain.model.WifiRadioState.DISABLING)
        assertEquals(com.nodal.app.domain.model.WifiRadioState.DISABLING, viewModel.capabilities.wifiState)
        viewModel.onWifiStateChanged(com.nodal.app.domain.model.WifiRadioState.DISABLED)
        assertEquals(false, viewModel.capabilities.wifiEnabled)
        viewModel.onWifiStateChanged(com.nodal.app.domain.model.WifiRadioState.ENABLED)
        assertEquals(true, viewModel.capabilities.wifiEnabled)
    }
    @Test fun wifiNetworkConnectionIsIndependentOfRadioState() = runTest {
        val viewModel = viewModel(MutableStateFlow(Result.success(emptySet<String>())))
        dispatcher.scheduler.advanceUntilIdle()
        viewModel.onWifiStateChanged(com.nodal.app.domain.model.WifiRadioState.ENABLED)
        viewModel.onWifiNetworkStateChanged(false)
        assertEquals(true, viewModel.capabilities.wifiEnabled)
        assertEquals(false, viewModel.wifiNetworkConnected)
        viewModel.onWifiNetworkStateChanged(true)
        assertEquals(true, viewModel.wifiNetworkConnected)
        viewModel.onWifiNetworkStateChanged(null)
        assertEquals(null, viewModel.wifiNetworkConnected)
    }
    private fun viewModel(history: MutableStateFlow<Result<Set<String>>>, inspector: FakeInspector = FakeInspector(supportedCapabilities)) = ConnectivityViewModel(inspector, ConnectivityPermissionResolver(), PermissionStateClassifier(), FakeHistoryRepository(history))

    private class FakeHistoryRepository(private val history: Flow<Result<Set<String>>>) : PermissionRequestHistoryRepository {
        override fun observeRequestedPermissions(): Flow<Result<Set<String>>> = history
        override suspend fun recordRequested(permissions: Collection<String>): Result<Unit> = Result.success(Unit)
    }

    private class FakeInspector(var value: ConnectivityCapabilities) : ConnectivityInspector(ContextWrapper(null)) {
        override fun capabilities(): ConnectivityCapabilities = value
    }

    private companion object { val supportedCapabilities = ConnectivityCapabilities(true, true, true, true, true, true) }
}
