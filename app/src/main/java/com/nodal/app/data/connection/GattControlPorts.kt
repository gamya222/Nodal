package com.nodal.app.data.connection

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

internal interface GattControlClientPort {
    val fragmentCapacity: Int get() = 20
    fun connect(token: Long, listener: AndroidGattControlClient.Listener)
    fun send(fragment: ByteArray): Boolean
    fun sendTerminal(fragment: ByteArray, finished: (Boolean) -> Unit): Boolean =
        send(fragment).also { if (it) finished(true) }
    fun close()
}
internal data class ServerInbound(val peer: String, val value: ByteArray)
internal interface GattControlServerPort {
    val inboundFrames: Flow<ServerInbound>
    val connectedPeers: Flow<String>
    val disconnectedPeers: Flow<String> get() = emptyFlow()
    fun fragmentCapacity(peer: String): Int = 20
    fun disconnectPeer(peer: String) = Unit
    fun transmit(peer: String, fragments: List<ByteArray>, finished: (Boolean) -> Unit): Boolean
}
