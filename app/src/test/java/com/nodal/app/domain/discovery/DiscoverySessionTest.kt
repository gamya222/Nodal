package com.nodal.app.domain.discovery

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DiscoverySessionTest {
    private class Radio : DiscoveryRadio {
        var issue: DiscoveryIssue? = null
        var scanStarts = 0
        var lowPowerStarts = 0
        var scanStops = 0
        var advertisingStarts = 0
        var advertisingStops = 0
        var scanStartError: DiscoveryException? = null
        var advertisingStartError: DiscoveryException? = null
        lateinit var result: (ByteArray?, Int?) -> Unit
        lateinit var scanFailure: (DiscoveryException) -> Unit
        lateinit var advertisingFailure: (DiscoveryException) -> Unit
        lateinit var ready: () -> Unit
        var token = 0L
        var advertisementWindow = 0L

        override fun blockingIssue() = issue

        override fun scan(result: (ByteArray?, Int?) -> Unit, failure: (DiscoveryException) -> Unit): AutoCloseable {
            scanStartError?.let { throw it }
            scanStarts++
            this.result = result
            scanFailure = failure
            return AutoCloseable { scanStops++ }
        }

        override fun scanInBackground(result: (ByteArray?, Int?) -> Unit, failure: (DiscoveryException) -> Unit): AutoCloseable {
            lowPowerStarts++
            return scan(result, failure)
        }

        override fun advertise(token: Long, windowMs: Long, ready: () -> Unit, failure: (DiscoveryException) -> Unit): AutoCloseable {
            advertisingStartError?.let { throw it }
            advertisingStarts++
            this.token = token
            advertisementWindow = windowMs
            this.ready = ready
            advertisingFailure = failure
            return AutoCloseable { advertisingStops++ }
        }

        fun observe(token: Long, rssi: Int) = result(DiscoveryProtocol.encode(token), rssi)
    }

    private fun TestScope.session(
        radio: Radio,
        scope: CoroutineScope = backgroundScope,
        tokens: DiscoveryTokenProvider = DiscoveryTokenProvider({ testScheduler.currentTime }) { 100L },
    ): DiscoverySession = DiscoverySession(radio, scope, { testScheduler.currentTime }, tokens)

    @Test fun backgroundWindowHasOneLowPowerScannerAndDropsCallbacksAfterRelease() = runTest {
        val radio = Radio()
        val session = session(radio)
        session.start(rotateTokenAfterMs = 120_000, lowPower = true)
        session.start(rotateTokenAfterMs = 120_000, lowPower = true)
        assertEquals(1, radio.lowPowerStarts)
        assertEquals(1, radio.advertisingStarts)
        radio.ready()
        val oldResult = radio.result
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(DiscoveryPhase.EXPIRED, session.state.value.phase)
        assertEquals(1, radio.scanStops)
        assertEquals(1, radio.advertisingStops)
        session.start()
        oldResult(DiscoveryProtocol.encode(500L), -50)
        assertTrue(session.state.value.peers.isEmpty())
        assertEquals(1, radio.lowPowerStarts)
    }

    @Test fun startupWaitsForAdvertisingAndRepeatedActionsAreIdempotent() = runTest {
        val radio = Radio()
        val session = session(radio)
        assertTrue(session.state.value.canStart)
        session.start()
        session.start()
        assertEquals(1, radio.scanStarts)
        assertEquals(1, radio.advertisingStarts)
        assertEquals(DiscoveryPhase.STARTING, session.state.value.phase)
        assertEquals(ScanStatus.REQUESTED, session.state.value.scan)
        assertEquals(AdvertisingStatus.STARTING, session.state.value.advertising)
        assertFalse(session.state.value.canStart)
        assertTrue(session.state.value.peers.isEmpty())
        radio.ready()
        assertEquals(DiscoveryPhase.DISCOVERING, session.state.value.phase)
        assertEquals(AdvertisingStatus.ACTIVE, session.state.value.advertising)
        session.stop()
        session.stop()
        assertEquals(1, radio.scanStops)
        assertEquals(1, radio.advertisingStops)
        assertEquals(DiscoveryPhase.STOPPED, session.state.value.phase)
        assertTrue(session.state.value.canStart)
    }

    @Test fun recoveryWindowCanSeeLatePeerAndClosesWithoutRestarting() = runTest {
        val radio = Radio()
        val session = session(radio)
        session.start(45_000)
        radio.ready()
        assertEquals(45_000L, radio.advertisementWindow)
        advanceTimeBy(32_000)
        radio.observe(200, -70)
        assertEquals(200L, session.state.value.peers.single().token)
        advanceTimeBy(13_000)
        runCurrent()
        assertEquals(DiscoveryPhase.EXPIRED, session.state.value.phase)
        assertEquals(1, radio.scanStarts)
        assertEquals(1, radio.scanStops)
        assertEquals(1, radio.advertisingStops)
    }

    @Test fun registryMergesObservationsIgnoresSelfAndExpiresFromLastSeen() = runTest {
        val radio = Radio()
        val session = session(radio)
        session.start()
        radio.ready()
        radio.result(null, -61)
        radio.observe(radio.token, -60)
        assertTrue(session.state.value.peers.isEmpty())
        radio.observe(2, -80)
        advanceTimeBy(1_000)
        radio.observe(2, -65)
        val peer = session.state.value.peers.single()
        assertEquals(0L, peer.firstSeen)
        assertEquals(1_000L, peer.lastSeen)
        assertEquals(-65, peer.rssi)
        advanceTimeBy(14_000)
        runCurrent()
        assertEquals(1, session.state.value.peers.size)
        advanceTimeBy(1_000)
        runCurrent()
        assertTrue(session.state.value.peers.isEmpty())
        assertEquals(ScanStatus.RECEIVING, session.state.value.scan)
        session.stop()
    }

    @Test fun callbackFailuresReleaseBothOperationsAndPreserveFailureDetails() = runTest {
        val radio = Radio()
        val session = session(radio)
        session.start()
        radio.advertisingFailure(DiscoveryException(DiscoveryIssue.ADVERTISING_BUSY, 2))
        assertEquals(DiscoveryIssue.ADVERTISING_BUSY, session.state.value.issue)
        assertEquals(2, session.state.value.platformCode)
        assertEquals(AdvertisingStatus.OFF, session.state.value.advertising)
        session.start()
        radio.ready()
        radio.scanFailure(DiscoveryException(DiscoveryIssue.SCAN_FAILED, 3))
        assertEquals(DiscoveryIssue.SCAN_FAILED, session.state.value.issue)
        assertEquals(ScanStatus.OFF, session.state.value.scan)
        assertEquals(2, radio.scanStops)
        assertEquals(2, radio.advertisingStops)
    }

    @Test fun synchronousPartialStartupFailureReleasesOnlyStartedOperations() = runTest {
        val radio = Radio()
        val session = session(radio)
        radio.scanStartError = DiscoveryException(DiscoveryIssue.SCANNER_UNAVAILABLE)
        session.start()
        assertEquals(DiscoveryIssue.SCANNER_UNAVAILABLE, session.state.value.issue)
        assertEquals(0, radio.advertisingStarts)
        radio.scanStartError = null
        radio.advertisingStartError = DiscoveryException(DiscoveryIssue.ADVERTISER_UNAVAILABLE)
        session.start()
        assertEquals(DiscoveryIssue.ADVERTISER_UNAVAILABLE, session.state.value.issue)
        assertEquals(1, radio.scanStops)
        assertEquals(0, radio.advertisingStops)
    }

    @Test fun timeoutsDoNotRestartDiscovery() = runTest {
        val radio = Radio()
        val session = session(radio)
        session.start()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(DiscoveryIssue.STARTUP_TIMEOUT, session.state.value.issue)
        session.start()
        radio.ready()
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(DiscoveryPhase.EXPIRED, session.state.value.phase)
        assertEquals(2, radio.scanStops)
        assertEquals(2, radio.advertisingStops)
        assertEquals(2, radio.scanStarts)
    }

    @Test fun permissionAndRadioLossGateDiscoveryAndStopRunningSessions() = runTest {
        val radio = Radio()
        val session = session(radio)
        radio.issue = DiscoveryIssue.PERMISSION_REQUIRED
        session.start()
        assertEquals(DiscoveryIssue.PERMISSION_REQUIRED, session.state.value.issue)
        assertEquals(0, radio.scanStarts)
        radio.issue = null
        session.start()
        session.availabilityChanged(DiscoveryIssue.BLUETOOTH_OFF)
        assertEquals(DiscoveryIssue.BLUETOOTH_OFF, session.state.value.issue)
        session.availabilityChanged(null)
        assertEquals(1, radio.scanStarts)
        session.start()
        radio.issue = DiscoveryIssue.PERMISSION_REQUIRED
        radio.observe(2, -54)
        assertEquals(DiscoveryIssue.PERMISSION_REQUIRED, session.state.value.issue)
        assertEquals(2, radio.scanStops)
        assertEquals(2, radio.advertisingStops)
    }

    @Test fun newRunRejectsLateCallbacksEvenWithTheSameAdvertisedToken() = runTest {
        val radio = Radio()
        val session = session(radio)
        session.start()
        val oldToken = radio.token
        val oldReady = radio.ready
        val oldResult = radio.result
        val oldFailure = radio.scanFailure
        radio.observe(2, -60)
        session.stop()
        session.start()
        assertEquals(oldToken, radio.token)
        oldReady()
        oldResult(DiscoveryProtocol.encode(3), -60)
        oldFailure(DiscoveryException(DiscoveryIssue.SCAN_FAILED))
        assertEquals(DiscoveryPhase.STARTING, session.state.value.phase)
        assertTrue(session.state.value.peers.isEmpty())
        session.stop()
    }

    @Test fun timeoutAndCoordinatorRecreationReuseTheAdvertisedToken() = runTest {
        var nextToken = 100L
        val provider = DiscoveryTokenProvider({ testScheduler.currentTime }) { nextToken++ }
        val radio = Radio()
        val original = session(radio, tokens = provider)
        original.start()
        radio.ready()
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(DiscoveryPhase.EXPIRED, original.state.value.phase)
        assertEquals(1, radio.scanStops)
        assertEquals(1, radio.advertisingStops)

        val recreated = session(radio, tokens = provider)
        recreated.start()
        assertEquals(100L, radio.token)
        recreated.stop()
        assertEquals(101L, nextToken)
    }

    @Test fun rapidRemoteRestartsUpdateTheSamePeerWithoutMergingDistinctDevices() = runTest {
        val receivingRadio = Radio()
        val receiving = session(receivingRadio)
        val remoteRadio = Radio()
        var nextToken = 200L
        val remote = session(remoteRadio, tokens = DiscoveryTokenProvider({ testScheduler.currentTime }) { nextToken++ })
        receiving.start()
        receivingRadio.ready()
        remote.start()
        remoteRadio.ready()
        receivingRadio.observe(remoteRadio.token, -80)
        receivingRadio.observe(300L, -90)
        repeat(3) { restart ->
            remote.stop()
            advanceTimeBy(1_000)
            remote.start()
            remoteRadio.ready()
            receivingRadio.observe(remoteRadio.token, -70 + restart)
            assertEquals(listOf(200L, 300L), receiving.state.value.peers.map { it.token })
            val peer = receiving.state.value.peers.first()
            assertEquals(0L, peer.firstSeen)
            assertEquals(testScheduler.currentTime, peer.lastSeen)
            assertEquals(-70 + restart, peer.rssi)
        }
        remote.stop()
        advanceTimeBy(15_000)
        runCurrent()
        assertTrue(receiving.state.value.peers.isEmpty())
        assertEquals(DiscoveryPhase.DISCOVERING, receiving.state.value.phase)
        receiving.stop()
    }

    @Test fun ownerScopeCancellationStopsRadio() = runTest {
        val radio = Radio()
        val owner = CoroutineScope(backgroundScope.coroutineContext + Job())
        val session = session(radio, owner)
        session.start()
        owner.cancel()
        runCurrent()
        assertEquals(1, radio.scanStops)
        assertEquals(1, radio.advertisingStops)
        assertEquals(DiscoveryPhase.STOPPED, session.state.value.phase)
    }
}
