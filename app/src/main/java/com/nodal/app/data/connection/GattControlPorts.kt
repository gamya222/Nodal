package com.nodal.app.data.connection

import kotlinx.coroutines.flow.Flow

internal interface GattControlClientPort {
    fun connect(token: Long, listener: AndroidGattControlClient.Listener)
    fun send(fragment: ByteArray): Boolean
    fun close()
}
internal data class ServerInbound(val peer: String, val value: ByteArray)
internal interface GattControlServerPort {
    val inboundFrames: Flow<ServerInbound>
    val connectedPeers: Flow<String>
    fun transmit(peer: String, fragments: List<ByteArray>, finished: (Boolean) -> Unit): Boolean
}
