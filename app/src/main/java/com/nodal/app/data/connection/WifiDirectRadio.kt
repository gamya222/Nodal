package com.nodal.app.data.connection

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.MacAddress
import android.net.wifi.WifiManager
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.nodal.app.domain.connection.ConnectionTransport
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

internal data class WifiDirectPeer(val id: Long, val label: String, val recoveryHint: Long? = null)
internal fun <T> matchWifiDirectPeer(members: List<T>, requested: T?, visible: (T) -> Boolean): T? =
    members.singleOrNull()?.takeIf { if (requested == null) visible(it) else requested == it }

/** One discovery run. A prepared group may give us a socket route before DNS-SD gives us a peer. */
internal class WifiDirectGroupAdmission<T> {
    data class Candidate<T>(val peer: T?, val ticket: UUID?)
    var ticket: UUID? = null
        private set
    private var ready = false

    fun prepare(ticket: UUID): Boolean {
        if (this.ticket != null) return false
        this.ticket = ticket
        return true
    }

    fun acknowledge(ticket: UUID): Boolean {
        if (this.ticket != ticket) return false
        ready = true
        return true
    }

    fun candidate(members: List<T>, selected: T?, owner: Boolean, visible: (T) -> Boolean): Candidate<T>? {
        val prepared = ticket
        if (prepared != null && !ready) return null
        if (prepared == null || selected != null) {
            return matchWifiDirectPeer(members, selected, visible)?.let { Candidate(it, null) }
        }
        if (members.size > 1 || (!owner && members.isEmpty())) return null
        return Candidate(members.singleOrNull(), prepared)
    }
}

internal fun nodalWifiHint(name: String, record: String?): Long? {
    if (!name.trimEnd('.').equals("Nodal-v1._nodal._tcp.local", ignoreCase = true)) return null
    return record?.takeIf { it.length == 16 }?.toULongOrNull(16)?.toLong()
}

internal interface WifiDirectReplacementLink : ConnectionTransport {
    fun confirmReplacement(ticket: UUID)
}

internal data class WifiDirectState(
    val status: String = "Wi-Fi Direct is idle",
    val peers: List<WifiDirectPeer> = emptyList(),
    val active: Boolean = false,
    val connected: Boolean = false,
)

/** All platform callbacks and public methods run on the foreground dispatcher. */
internal class WifiDirectRadio @Inject constructor(@ApplicationContext private val context: Context) {
    private companion object {
        const val INSTANCE = "Nodal-v1"
        const val SERVICE = "_nodal._tcp"
        const val DISCOVERY_MS = 60_000L
    }
    interface Listener {
        fun reserve(link: ConnectionTransport): Boolean
        fun reserve(link: ConnectionTransport, outgoing: Boolean): Boolean = reserve(link)
        fun reservePrepared(link: ConnectionTransport, ticket: UUID): Boolean = false
        fun ready(link: ConnectionTransport, outgoing: Boolean)
        fun frame(link: ConnectionTransport, frame: ByteArray)
        fun ended(link: ConnectionTransport, reason: String)
        fun discoveryEnded(reason: String, ticket: UUID?) = Unit
    }
    private data class Peer(val id: Long, val seen: Long)
    private data class Group(val name: String, val iface: String)
    private class Route(val group: Group, val owner: Boolean, candidate: WifiDirectGroupAdmission.Candidate<String>) {
        var peer = candidate.peer
        val ticket = candidate.ticket
        var owned = ticket == null
        var opening = false
        var started = false
    }
    private class Run(val manager: WifiP2pManager, val scope: CoroutineScope, val listener: Listener, val recoveryHint: Long?) {
        lateinit var channel: WifiP2pManager.Channel
        var receiver: BroadcastReceiver? = null
        var deadline: Job? = null
        var availability: Job? = null
        var selection: String? = null
        val admission = WifiDirectGroupAdmission<String>()
        var route: Route? = null
        var link: Link? = null
        var baselineChecked = false
        var servicesCleared = false
        var discovering = false
        var advertisingReady = false
        var discoveryRetry: Job? = null
        var readingGroup = false
        val peers = linkedMapOf<String, Peer>()
        val txtHints = linkedMapOf<String, Long>()
    }
    private inner class Link(val run: Run, val outgoing: Boolean) : WifiDirectReplacementLink {
        val tcp = TcpControlLink(run.scope, outgoing,
            ready = {
                if (current === run && run.link === this) {
                    mutable.value = WifiDirectState("Wi-Fi Direct TCP ready", active = true, connected = true)
                    run.listener.ready(this, outgoing)
                }
            },
            receive = { if (current === run && run.link === this) run.listener.frame(this, it) },
            failure = { if (current === run && run.link === this) stop("Wi-Fi Direct TCP connection ended or the peer was incompatible") },
            trace = ::trace,
        )
        override fun send(frame: ByteArray) = tcp.send(frame)
        override fun sendTerminal(frame: ByteArray, finished: (Boolean) -> Unit) = tcp.sendTerminal(frame, finished)
        override fun close() { if (current === run) stop("Wi-Fi Direct connection closed") }
        override fun confirmReplacement(ticket: UUID) {
            if (current === run && run.link === this) run.route?.takeIf { it.ticket == ticket }?.owned = true
        }
    }
    private var current: Run? = null
    private var cleaning = false
    private var nextPeer = 0L
    fun connectedDiscoveryHint(): Long? {
        val run = current ?: return null
        return run.route?.peer?.let(run.txtHints::get)
    }

    fun connectedDiscoveryId(): Long? {
        val run = current ?: return null
        return run.route?.peer?.let { run.peers[it]?.id }
    }
    private val mutable = MutableStateFlow(WifiDirectState())
    val state = mutable.asStateFlow()

    fun unavailable(): String? = when {
        !context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT) ->
            "This device does not support Wi-Fi Direct"
        !hasPermission() -> "Allow Wi-Fi Direct permissions"
        context.getSystemService(WifiManager::class.java)?.isWifiEnabled != true -> "Turn on Wi-Fi to use Wi-Fi Direct"
        else -> null
    }

    fun refresh() { unavailable()?.let { reason -> if (current != null) stop(reason) } }

    fun prepareIncomingHandoff(ticket: UUID): Boolean {
        val run = current ?: return false
        if (!run.advertisingReady || run.selection != null || run.link != null || run.route != null ||
            !run.admission.prepare(ticket)) return false
        trace("Discovery run armed for incoming replacement")
        return true
    }

    fun enableIncomingHandoff(ticket: UUID): Boolean {
        val run = current ?: return false
        if (!run.admission.acknowledge(ticket)) return false
        inspectGroup(run)
        return current === run
    }

    fun watchAvailability(changed: () -> Unit): AutoCloseable {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == WifiManager.WIFI_STATE_CHANGED_ACTION) changed()
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        return AutoCloseable { context.unregisterReceiver(receiver) }
    }

    fun start(scope: CoroutineScope, listener: Listener, recoveryHint: Long? = null) {
        if (current != null || cleaning) return
        val unavailable = unavailable()
        val manager = context.getSystemService(WifiP2pManager::class.java)
        if (unavailable != null || manager == null) {
            mutable.value = WifiDirectState(unavailable ?: "Wi-Fi Direct service unavailable")
            return
        }
        val run = Run(manager, scope, listener, recoveryHint)
        val channel = try {
            manager.initialize(context, Looper.getMainLooper()) {
                if (current === run) stop("Wi-Fi Direct channel was lost")
            }
        } catch (_: RuntimeException) { null }
        if (channel == null) {
            mutable.value = WifiDirectState("Could not open Wi-Fi Direct")
            return
        }
        run.channel = channel
        current = run
        mutable.value = WifiDirectState("Checking Wi-Fi Direct availability…", active = true)
        run.deadline = scope.launch { delay(DISCOVERY_MS); if (current === run) stop("Wi-Fi Direct discovery ended") }
        run.availability = scope.launch {
            while (current === run) {
                delay(2_000)
                if (current === run) {
                    refresh()
                    if (run.baselineChecked && run.route?.started != true) inspectGroup(run)
                }
            }
        }
        try {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (current !== run) return
                    when (intent.action) {
                        WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION ->
                            if (intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) == WifiP2pManager.WIFI_P2P_STATE_DISABLED) {
                                stop("Wi-Fi Direct was disabled")
                            }
                        WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> if (run.baselineChecked) inspectGroup(run)
                    }
                }
            }
            val filter = IntentFilter(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION).apply {
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            }
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            run.receiver = receiver
            manager.requestGroupInfo(channel) { group ->
                if (current === run) {
                    if (group != null) stop("Leave the existing Wi-Fi Direct group before starting Nodal")
                    else {
                        run.baselineChecked = true
                        advertise(run)
                    }
                }
            }
        } catch (_: SecurityException) {
            stop("Wi-Fi Direct permission is unavailable")
        } catch (_: RuntimeException) {
            stop("Wi-Fi Direct platform operation failed")
        }
    }

    private fun advertise(run: Run) {
        val manager = run.manager
        val channel = run.channel
        try {
            manager.setDnsSdResponseListeners(channel, { instance, type, device ->
                if (current === run && run.discovering && instance.equals(INSTANCE, true) &&
                    type.trimEnd('.').lowercase(java.util.Locale.ROOT) in setOf(SERVICE, "$SERVICE.local")) {
                    observePeer(run, device.deviceAddress)
                }
            }, { name, records, device ->
                if (current === run && run.discovering) {
                    val hint = nodalWifiHint(name, records["r"])
                    // Android may deliver the qualified TXT record without the PTR callback.
                    if (hint != null) observePeer(run, device.deviceAddress, hint)
                }
            })
            val txt = run.recoveryHint?.let { mapOf("r" to it.toULong().toString(16).padStart(16, '0')) }.orEmpty()
            manager.addLocalService(channel, WifiP2pDnsSdServiceInfo.newInstance(INSTANCE, SERVICE, txt),
                action(run, "Could not advertise Nodal over Wi-Fi Direct") {
                    run.advertisingReady = true
                    manager.addServiceRequest(channel, WifiP2pDnsSdServiceRequest.newInstance(SERVICE),
                        action(run, "Could not register Wi-Fi Direct service discovery") {
                            manager.addServiceRequest(channel, WifiP2pDnsSdServiceRequest.newInstance(INSTANCE, SERVICE),
                                object : WifiP2pManager.ActionListener {
                                    override fun onSuccess() = platform(run) { discover(run) }
                                    // Ordinary explicit discovery is still useful on devices that reject TXT requests.
                                    override fun onFailure(reason: Int) = platform(run) { discover(run) }
                                })
                        })
                })
        } catch (_: SecurityException) { stop("Wi-Fi Direct permission is unavailable") }
        catch (_: RuntimeException) { stop("Wi-Fi Direct discovery failed") }
    }

    private fun observePeer(run: Run, address: String, hint: Long? = null) {
        val now = SystemClock.elapsedRealtime()
        run.peers.entries.removeAll { (peer, entry) ->
            (now - entry.seen >= DISCOVERY_MS).also { if (it) run.txtHints.remove(peer) }
        }
        val previous = run.peers[address]
        if (previous == null && run.peers.size >= 64) return
        run.peers[address] = Peer(previous?.id ?: ++nextPeer, now)
        if (hint != null) run.txtHints[address] = hint
        if (previous == null || hint != null && state.value.peers.none { it.id == previous.id && it.recoveryHint == hint }) {
            trace("Compatible DNS-SD endpoint observed; hint available=${run.txtHints.containsKey(address)}")
        }
        publishPeers(run)
        if (run.route == null) inspectGroup(run)
    }

    private fun publishPeers(run: Run) {
        mutable.value = mutable.value.copy(peers = run.peers.map { (address, peer) ->
            WifiDirectPeer(peer.id, "Wi-Fi Direct peer ${peer.id}", run.txtHints[address])
        })
    }

    private fun discover(run: Run, attempt: Int = 0) {
        run.discovering = true
        if (current !== run) return
        try {
            run.manager.discoverServices(run.channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (current === run && run.discovering && run.selection == null && run.link == null) {
                        mutable.value = mutable.value.copy(status = "Discovering Nodal Wi-Fi Direct peers")
                        trace("DNS-SD discovery started")
                    }
                }
                override fun onFailure(reason: Int) {
                    if (current !== run || !run.discovering || run.selection != null || run.link != null) return
                    trace("DNS-SD start failed; Android code=$reason attempt=${attempt + 1}")
                    if (attempt < 2 && (reason == WifiP2pManager.BUSY || reason == WifiP2pManager.ERROR)) {
                        mutable.value = mutable.value.copy(status = "Android delayed Wi-Fi Direct discovery. Retrying�")
                        run.discoveryRetry = run.scope.launch {
                            delay(750L shl attempt)
                            if (current === run && run.discovering && run.selection == null &&
                                run.link == null && run.admission.ticket == null) discover(run, attempt + 1)
                        }
                    } else {
                        // Keep our advertisement available for a prepared incoming connection.
                        mutable.value = mutable.value.copy(status = "Wi-Fi Direct discovery failed (Android code $reason)")
                    }
                }
            })
        } catch (_: SecurityException) {
            stop("Wi-Fi Direct permission is unavailable")
        } catch (_: RuntimeException) {
            stop("Wi-Fi Direct discovery could not start")
        }
    }

    fun request(id: Long): Boolean {
        val run = current ?: return false
        if (!run.discovering || run.selection != null || run.link != null || run.admission.ticket != null) return false
        val peer = run.peers.entries.firstOrNull { it.value.id == id &&
            SystemClock.elapsedRealtime() - it.value.seen < DISCOVERY_MS }?.key ?: return false
        run.selection = peer
        if (!reserve(run, true)) {
            stop("Another Nodal connection is active")
            return false
        }
        mutable.value = WifiDirectState("Waiting for Wi-Fi Direct group formation…", active = true)
        try {
            val config = peerConfig(peer)
            run.manager.connect(run.channel, config, action(run, "Wi-Fi Direct connection request failed") {
                trace("Android accepted Wi-Fi Direct connection request")
                inspectGroup(run)
            })
        } catch (_: SecurityException) {
            stop("Wi-Fi Direct permission is unavailable")
        } catch (_: RuntimeException) {
            stop("Wi-Fi Direct connection request failed")
        }
        return current === run
    }

    private fun peerConfig(peer: String): WifiP2pConfig = try {
        WifiP2pConfig.Builder().setDeviceAddress(MacAddress.fromString(peer))
            .enablePersistentMode(false).build()
    } catch (_: IllegalStateException) {
        // Older builders require an SSID and passphrase. Legacy peer negotiation uses WPS.
        WifiP2pConfig().apply {
            deviceAddress = peer
            wps.setup = WpsInfo.PBC
        }
    }

    private fun reserve(run: Run, outgoing: Boolean, ticket: UUID? = null): Boolean {
        val link = Link(run, outgoing)
        val accepted = if (ticket == null) run.listener.reserve(link, outgoing) else run.listener.reservePrepared(link, ticket)
        if (!accepted || current !== run) return false
        run.deadline?.cancel()
        run.link = link
        return true
    }

    private fun inspectGroup(run: Run) {
        if (current !== run || run.readingGroup) return
        run.readingGroup = true
        try {
            run.manager.requestGroupInfo(run.channel) { group ->
                if (current === run) {
                    run.readingGroup = false
                    handleGroup(run, group)
                }
            }
        } catch (_: SecurityException) { stop("Wi-Fi Direct permission is unavailable") }
        catch (_: RuntimeException) { stop("Could not inspect the Wi-Fi Direct group") }
    }

    private fun handleGroup(run: Run, group: WifiP2pGroup?) {
        if (group == null) {
            if (run.route?.started == true) stop("Wi-Fi Direct group disconnected")
            return
        }
        val iface = group.getInterface()?.takeIf { it.isNotBlank() } ?: return
        val name = group.networkName?.takeIf { it.isNotBlank() } ?: return
        val key = Group(name, iface)
        val addresses = members(group)
        val route = run.route ?: run {
            val candidate = run.admission.candidate(addresses, run.selection, group.isGroupOwner) { address ->
                run.peers[address]?.let { SystemClock.elapsedRealtime() - it.seen < DISCOVERY_MS } == true
            } ?: return
            if (run.link == null && !reserve(run, false, candidate.ticket)) return
            trace("Accepted group route; owner=${group.isGroupOwner}; prepared=${candidate.ticket != null}; members=${addresses.size}")
            Route(key, group.isGroupOwner, candidate).also { run.route = it }
        }
        val unexpectedMember = addresses.size > 1 || (addresses.isNotEmpty() && route.peer != null && route.peer !in addresses)
        if (route.group != key || route.owner != group.isGroupOwner || unexpectedMember ||
            (route.started && route.peer != null && addresses.isEmpty())) {
            stop("Wi-Fi Direct peer left or the group changed")
            return
        }
        if (route.peer == null) route.peer = addresses.singleOrNull()
        if (route.opening || route.started) return
        route.opening = true
        val link = checkNotNull(run.link)
        mutable.value = WifiDirectState("Wi-Fi Direct group formed. Opening TCP…", active = true)
        platform(run) {
            stopDiscovery(run)
            run.manager.requestConnectionInfo(run.channel) connectionInfo@{ info ->
                if (current !== run || run.link !== link || run.route !== route) return@connectionInfo
                if (!info.groupFormed || (!route.owner && info.groupOwnerAddress == null)) {
                    route.opening = false
                    return@connectionInfo
                }
                if (info.isGroupOwner != route.owner) {
                    stop("Wi-Fi Direct group information changed")
                    return@connectionInfo
                }
                run.scope.launch {
                    val local = withContext(Dispatchers.IO) {
                        runCatching { NetworkInterface.getByName(route.group.iface)?.inetAddresses?.toList()
                            ?.filterIsInstance<Inet4Address>()?.firstOrNull() }.getOrNull()
                    }
                    if (current !== run || run.link !== link || run.route !== route) return@launch
                    route.opening = false
                    val remote: InetAddress? = if (route.owner) local else info.groupOwnerAddress
                    if (local != null && remote != null) {
                        route.started = true
                        trace("Starting TCP on group interface; owner=${route.owner}")
                        link.tcp.start(route.owner, remote, local)
                    }
                }
            }
        }
    }

    private fun members(group: WifiP2pGroup): List<String> = if (group.isGroupOwner) group.clientList.mapNotNull { it.deviceAddress }
        else listOfNotNull(group.owner?.deviceAddress)

    private fun trace(message: String) {
        if (com.nodal.app.BuildConfig.DEBUG) android.util.Log.d("NodalWifiSwitch", message)
    }

    fun stop(reason: String = "Wi-Fi Direct stopped") {
        val run = current ?: return
        current = null
        run.deadline?.cancel()
        run.discoveryRetry?.cancel()
        run.availability?.cancel()
        run.link?.tcp?.close()
        run.receiver?.let { context.unregisterReceiver(it) }
        mutable.value = WifiDirectState(reason)
        trace("Wi-Fi Direct run ended: $reason")
        val manager = run.manager
        val channel = run.channel
        val ownedRoute = run.route?.takeIf { it.owned }
        val group = ownedRoute?.group
        stopDiscovery(run)
        var cleanupPending = true
        fun closeChannel() {
            if (!cleanupPending) return
            cleanupPending = false
            runCatching { channel.close() }
            cleaning = false
        }
        if (group == null && run.selection == null) {
            closeChannel()
        } else {
            cleaning = true
            val handler = android.os.Handler(Looper.getMainLooper())
            val fallback = Runnable { closeChannel() }
            handler.postDelayed(fallback, 3_000)
            fun finish() { handler.removeCallbacks(fallback); closeChannel() }
            try {
                if (group == null) manager.cancelConnect(channel, null)
                manager.requestGroupInfo(channel) { actual ->
                    if (!cleanupPending) return@requestGroupInfo
                    val matches = actual != null && if (ownedRoute != null && group != null) {
                        val members = members(actual)
                        actual.networkName == group.name && actual.getInterface() == group.iface &&
                            ((actual.isGroupOwner && members.isEmpty()) ||
                                (ownedRoute.peer != null && members.singleOrNull() == ownedRoute.peer))
                    } else {
                        matchWifiDirectPeer(members(actual), run.selection) { false } != null
                    }
                    if (matches) {
                        try {
                            manager.removeGroup(channel, object : WifiP2pManager.ActionListener {
                                override fun onSuccess() = finish()
                                override fun onFailure(reason: Int) = finish()
                            })
                        } catch (_: RuntimeException) { finish() }
                    } else finish()
                }
            } catch (_: SecurityException) { finish() }
            catch (_: RuntimeException) { finish() }
        }
        val link = run.link
        if (link != null) run.listener.ended(link, reason) else run.listener.discoveryEnded(reason, run.admission.ticket)
    }

    private fun stopDiscovery(run: Run) {
        if (run.discovering) {
            run.discovering = false
            runCatching { run.manager.stopPeerDiscovery(run.channel, null) }
        }
        // Local advertisement and service requests can exist before discovery starts.
        if (run.baselineChecked && !run.servicesCleared) {
            run.servicesCleared = true
            runCatching { run.manager.clearServiceRequests(run.channel, null) }
            runCatching { run.manager.clearLocalServices(run.channel, null) }
        }
    }

    private inline fun platform(run: Run, operation: () -> Unit) {
        if (current !== run) return
        try { operation() }
        catch (_: SecurityException) { stop("Wi-Fi Direct permission is unavailable") }
        catch (_: RuntimeException) { stop("Wi-Fi Direct platform operation failed") }
    }

    private fun action(run: Run, failure: String, success: () -> Unit) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() = platform(run, success)
        override fun onFailure(reason: Int) { if (current === run) stop("$failure (Android code $reason)") }
    }

    private fun hasPermission(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
            else Manifest.permission.ACCESS_FINE_LOCATION
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED &&
            (Build.VERSION.SDK_INT < 37 || context.checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") ==
                PackageManager.PERMISSION_GRANTED)
    }
}
