package com.nodal.app.data.communication

import android.content.Context
import android.content.Intent
import com.nodal.app.data.discovery.AndroidDiscoveryRadio
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class ServiceStatus { OFF, OPEN_APP, STARTING, ACTIVE, BLUETOOTH_UNAVAILABLE, START_REJECTED }

@Singleton
internal class CommunicationOwner @Inject constructor(
    @ApplicationContext private val context: Context,
    private val factory: Provider<CommunicationRuntime>,
    private val radio: AndroidDiscoveryRadio,
    val settings: CommunicationSettings,
) {
    private val ownership = CommunicationOwnership()
    private val mutableRuntime = MutableStateFlow<CommunicationRuntime?>(null)
    val runtime = mutableRuntime.asStateFlow()
    private val mutableStatus = MutableStateFlow(ServiceStatus.OFF)
    val status = mutableStatus.asStateFlow()
    private val mutableError = MutableStateFlow<String?>(null)
    val error = mutableError.asStateFlow()
    private var startupDeadline: Job? = null
    private var saving: Job? = null
    private var stoppedByUser = false

    init {
        settings.scope.launch {
            settings.preferences.collect { result ->
                val enabled = !stoppedByUser && result?.getOrNull()?.enabled == true
                ownership.authorize(enabled)
                if (!enabled) stopService()
                else if (!ownership.starting && !ownership.serviceActive) mutableStatus.value = ServiceStatus.OPEN_APP
                applyMode()
            }
        }
    }

    fun visible(token: Any) {
        ownership.visible(token)
        applyMode()
    }

    fun hidden(token: Any) {
        ownership.hidden(token)
        applyMode()
    }

    fun refresh() {
        mutableRuntime.value?.refresh()
    }

    fun startIfPermitted() {
        if (!ownership.canStart) return
        val ticket = ownership.request(radio.blockingIssue() == null)
        if (ticket == null) {
            mutableStatus.value = ServiceStatus.BLUETOOTH_UNAVAILABLE
            return
        }
        mutableStatus.value = ServiceStatus.STARTING
        try {
            context.startForegroundService(Intent(context, BackgroundCommunicationService::class.java)
                .putExtra(BackgroundCommunicationService.TICKET, ticket))
            startupDeadline = settings.scope.launch {
                delay(10_000)
                if (ownership.mayPromote(ticket)) rejected(ticket)
            }
        } catch (_: IllegalStateException) {
            rejected(ticket)
        } catch (_: SecurityException) {
            rejected(ticket)
        }
    }

    fun checkPromotion(ticket: Int): Boolean = ownership.checkPromotion(ticket, radio.blockingIssue() == null)

    fun promoted(ticket: Int): Boolean {
        if (!ownership.promoted(ticket)) return false
        startupDeadline?.cancel()
        mutableStatus.value = ServiceStatus.ACTIVE
        applyMode()
        return true
    }

    fun rejected(ticket: Int) {
        if (!ownership.mayPromote(ticket)) return
        ownership.ended(ticket)
        startupDeadline?.cancel()
        mutableStatus.value = if (radio.blockingIssue() != null) ServiceStatus.BLUETOOTH_UNAVAILABLE else ServiceStatus.START_REJECTED
        applyMode()
    }

    fun serviceEnded(ticket: Int) {
        ownership.ended(ticket)
        if (ownership.enabled && !ownership.serviceActive && !ownership.starting &&
            mutableStatus.value in setOf(ServiceStatus.ACTIVE, ServiceStatus.STARTING)) {
            mutableStatus.value = ServiceStatus.OPEN_APP
        }
        applyMode()
    }

    fun enable(value: Boolean) {
        if (!value) {
            stoppedByUser = true
            // Relinquish service ownership now, even if writing the preference later fails.
            ownership.authorize(false)
            stopService()
            applyMode()
        }
        save {
            settings.enable(value)
            if (value) {
                stoppedByUser = false
                ownership.authorize(true)
                if (!ownership.serviceActive && !ownership.starting) mutableStatus.value = ServiceStatus.OPEN_APP
                startIfPermitted()
            }
        }
    }

    fun previews(value: Boolean) = save { settings.previews(value) }

    private fun save(block: suspend () -> Unit) {
        // Serialize explicit changes, including a Stop action arriving during a preference write.
        val previous = saving
        saving = settings.scope.launch {
            previous?.join()
            mutableError.value = null
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { mutableError.value = "Could not save communication settings. Try again." }
        }
    }

    fun setMaintenance(active: Boolean) {
        ownership.maintaining = active
        if (active) {
            ownership.clearService()
            stopService()
        } else if (ownership.enabled && !ownership.serviceActive && !ownership.starting) {
            mutableStatus.value = ServiceStatus.OPEN_APP
        }
        applyMode()
    }

    suspend fun stopForRestore() {
        setMaintenance(true)
        val previous = mutableRuntime.value
        // Preserve the reference until shutdown finishes so replacement cannot overlap it.
        withContext(NonCancellable) {
            previous?.stopForRestore()
            mutableRuntime.value = null
        }
    }

    private fun stopService() {
        startupDeadline?.cancel()
        context.stopService(Intent(context, BackgroundCommunicationService::class.java))
        mutableStatus.value = ServiceStatus.OFF
    }

    private fun applyMode() {
        val mode = ownership.mode
        val current = mutableRuntime.value ?: if (mode != CommunicationOwnership.Mode.STOPPED) {
            factory.get().also { mutableRuntime.value = it }
        } else return
        current.setOwnership(mode)
    }

}
