package com.nodal.app.data.communication

/** Main-thread ownership for one communication runtime. Tokens keep stale lifecycle callbacks harmless. */
internal class CommunicationOwnership {
    enum class Mode { STOPPED, FOREGROUND, BACKGROUND }

    private var visible: Any? = null
    private var service: Int? = null
    private var pending: Int? = null
    private var sequence = 0
    var maintaining = false
    var enabled = false
        private set

    val mode: Mode
        get() = when {
            maintaining -> Mode.STOPPED
            visible != null -> Mode.FOREGROUND
            enabled && service != null -> Mode.BACKGROUND
            else -> Mode.STOPPED
        }
    val starting get() = pending != null
    val serviceActive get() = service != null
    val canStart get() = enabled && mode == Mode.FOREGROUND && !starting && !serviceActive

    fun visible(token: Any) { visible = token }

    fun hidden(token: Any) {
        if (visible === token) visible = null
    }

    fun authorize(value: Boolean) {
        enabled = value
        if (!value) clearService()
    }

    fun clearService() {
        pending = null
        service = null
    }

    fun request(bluetoothReady: Boolean): Int? {
        if (!canStart || !bluetoothReady) return null
        return (++sequence).also { pending = it }
    }

    fun mayPromote(token: Int) = enabled && !maintaining && pending == token

    fun checkPromotion(token: Int, bluetoothReady: Boolean) = bluetoothReady && mayPromote(token)

    fun promoted(token: Int): Boolean {
        if (!mayPromote(token)) return false
        pending = null
        service = token
        return true
    }

    fun ended(token: Int) {
        if (service == token) service = null
        if (pending == token) pending = null
    }
}

/** The app never acquires an alarm or wake lock to meet these in-process deadlines. */
internal class BackgroundDiscoverySchedule(private val now: () -> Long, private val jitter: () -> Long) {
    private var next = 0L
    private var failures = 0

    fun openWindow(): Boolean {
        if (now() < next) return false
        next = now() + 75_000 + jitter()
        return true
    }

    fun failed() {
        failures = (failures + 1).coerceAtMost(4)
        next = now() + (60_000L shl failures) + jitter()
    }

    fun healthy() { failures = 0 }

    fun available() {
        failures = 0
        next = 0
    }
}
