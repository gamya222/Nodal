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
        fun ready(link: ConnectionTransport, outgoing: Boolean)
        fun frame(link: ConnectionTransport, frame: ByteArray)
        fun ended(link: ConnectionTransport, reason: String)
    }
    private data class Peer(val id: Long, val seen: Long)
    private data class Group(val name: String, val iface: String)
    private class Run(val manager: WifiP2pManager, val scope: CoroutineScope, val listener: Listener, val recoveryHint: Long?) {
        lateinit var channel: WifiP2pManager.Channel
        var receiver: BroadcastReceiver? = null
        var deadline: Job? = null
        var availability: Job? = null
        var selection: String? = null
        var ownedGroup: Group? = null
        var groupPeer: String? = null
        var link: Link? = null
        var baselineChecked = false
        var servicesCleared = false
        var discovering = false
        var readingGroup = false
        val peers = linkedMapOf<String, Peer>()
        val txtHints = linkedMapOf<String, Long>()
    }
    private inner class Link(val run: Run, val outgoing: Boolean) : ConnectionTransport {
        val tcp = TcpControlLink(run.scope, outgoing,
            ready = {
                if (current === run) {
                    mutable.value = WifiDirectState("Wi-Fi Direct TCP ready", active = true, connected = true)
                    run.listener.ready(this, outgoing)
                }
            },
            receive = { if (current === run) run.listener.frame(this, it) },
            failure = { if (current === run) stop("Wi-Fi Direct TCP connection ended or the peer was incompatible") },
        )
        override fun send(frame: ByteArray) = tcp.send(frame)
        override fun sendTerminal(frame: ByteArray, finished: (Boolean) -> Unit) = tcp.sendTerminal(frame, finished)
        override fun close() { if (current === run) stop("Wi-Fi Direct connection closed") }
    }
    private var current: Run? = null
    private var cleaning = false
    private var nextPeer = 0L
    fun connectedDiscoveryHint(): Long? {
        val run = current ?: return null
        return run.groupPeer?.let(run.txtHints::get)
    }

    fun connectedDiscoveryId(): Long? {
        val run = current ?: return null
        return run.groupPeer?.let { run.peers[it]?.id }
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
                    if (run.baselineChecked && run.ownedGroup == null) inspectGroup(run)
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
                    val now = SystemClock.elapsedRealtime()
                    run.peers.entries.removeAll { now - it.value.seen >= DISCOVERY_MS }
                    if (device.deviceAddress in run.peers || run.peers.size < 64) {
                        val id = run.peers[device.deviceAddress]?.id ?: ++nextPeer
                        run.peers[device.deviceAddress] = Peer(id, now)
                        publishPeers(run)
                        if (run.ownedGroup == null) inspectGroup(run)
                    }
                }
            }, { name, records, device ->
                if (current === run && run.discovering && name.trimEnd('.').equals("$INSTANCE.$SERVICE.local", true)) {
                    val hint = records["r"]?.takeIf { it.length == 16 }?.toULongOrNull(16)?.toLong()
                    if (hint != null && (device.deviceAddress in run.txtHints || run.txtHints.size < 64)) {
                        run.txtHints[device.deviceAddress] = hint
                        if (device.deviceAddress in run.peers) publishPeers(run)
                    }
                }
            })
            val txt = run.recoveryHint?.let { mapOf("r" to it.toULong().toString(16).padStart(16, '0')) }.orEmpty()
            manager.addLocalService(channel, WifiP2pDnsSdServiceInfo.newInstance(INSTANCE, SERVICE, txt),
                action(run, "Could not advertise Nodal over Wi-Fi Direct") {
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

    private fun publishPeers(run: Run) {
        mutable.value = mutable.value.copy(peers = run.peers.map { (address, peer) ->
            WifiDirectPeer(peer.id, "Wi-Fi Direct peer ${peer.id}", run.txtHints[address])
        })
    }

    private fun discover(run: Run) {
        run.discovering = true
        try {
            run.manager.discoverServices(run.channel, action(run, "Could not start Wi-Fi Direct discovery. Check Wi-Fi and Location settings.") {
                if (run.selection == null && run.link == null) {
                    mutable.value = mutable.value.copy(status = "Discovering Nodal Wi-Fi Direct peers")
                }
            })
        } catch (_: SecurityException) { stop("Wi-Fi Direct permission is unavailable") }
    }

    fun request(id: Long): Boolean {
        val run = current ?: return false
        if (!run.discovering || run.selection != null || run.link != null) return false
        val peer = run.peers.entries.firstOrNull { it.value.id == id &&
            SystemClock.elapsedRealtime() - it.value.seen < DISCOVERY_MS }?.key ?: return false
        run.selection = peer
        if (!reserve(run, true)) return false
        mutable.value = WifiDirectState("Waiting for Wi-Fi Direct group formation…", active = true)
        try {
            val config = peerConfig(peer)
            run.manager.connect(run.channel, config, action(run, "Wi-Fi Direct connection request failed") {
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

    private fun reserve(run: Run, outgoing: Boolean): Boolean {
        val link = Link(run, outgoing)
        if (!run.listener.reserve(link, outgoing)) {
            stop("Another Nodal connection is active")
            return false
        }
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
            if (run.ownedGroup != null) stop("Wi-Fi Direct group disconnected")
            return
        }
        val key = Group(group.networkName, group.getInterface())
        val addresses = if (group.isGroupOwner) group.clientList.map { it.deviceAddress }
            else listOf(group.owner.deviceAddress)
        if (run.ownedGroup != null) {
            if (key != run.ownedGroup || run.groupPeer !in addresses) stop("Wi-Fi Direct peer left the group")
            return
        }
        val address = matchWifiDirectPeer(addresses, run.selection) { candidate ->
            run.peers[candidate]?.let { SystemClock.elapsedRealtime() - it.seen < DISCOVERY_MS } == true
        } ?: return
        run.ownedGroup = key
        run.groupPeer = address
        if (run.link == null && !reserve(run, false)) return
        val link = checkNotNull(run.link)
        mutable.value = WifiDirectState("Wi-Fi Direct group formed. Opening TCP…", active = true)
        platform(run) {
            stopDiscovery(run)
            run.manager.requestConnectionInfo(run.channel) connectionInfo@{ info ->
                if (current !== run || run.link !== link) return@connectionInfo
                if (!info.groupFormed || info.isGroupOwner != group.isGroupOwner) {
                    stop("Wi-Fi Direct group information changed")
                    return@connectionInfo
                }
                run.scope.launch {
                    val local = withContext(Dispatchers.IO) {
                        runCatching { NetworkInterface.getByName(key.iface)?.inetAddresses?.toList()
                            ?.filterIsInstance<Inet4Address>()?.firstOrNull() }.getOrNull()
                    }
                    if (current !== run) return@launch
                    val remote: InetAddress? = if (info.isGroupOwner) local else info.groupOwnerAddress
                    if (local == null || remote == null) stop("Wi-Fi Direct interface has no usable TCP address")
                    else link.tcp.start(info.isGroupOwner, remote, local)
                }
            }
        }
    }

    fun stop(reason: String = "Wi-Fi Direct stopped") {
        val run = current ?: return
        current = null
        run.deadline?.cancel()
        run.availability?.cancel()
        run.link?.tcp?.close()
        run.receiver?.let { context.unregisterReceiver(it) }
        mutable.value = WifiDirectState(reason)
        val manager = run.manager
        val channel = run.channel
        val group = run.ownedGroup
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
                    val matches = actual != null && if (group != null) {
                        actual.networkName == group.name && actual.getInterface() == group.iface
                    } else {
                        val members = if (actual.isGroupOwner) actual.clientList else listOf(actual.owner)
                        matchWifiDirectPeer(members.map { it.deviceAddress }, run.selection) { false } != null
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
        run.link?.let { run.listener.ended(it, reason) }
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
        override fun onFailure(reason: Int) { if (current === run) stop(failure) }
    }

    private fun hasPermission(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
            else Manifest.permission.ACCESS_FINE_LOCATION
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED &&
            (Build.VERSION.SDK_INT < 37 || context.checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") ==
                PackageManager.PERMISSION_GRANTED)
    }
}
