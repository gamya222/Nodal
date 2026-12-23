package com.nodal.app.data.connection

import android.bluetooth.BluetoothDevice
import javax.inject.Inject
import javax.inject.Singleton

/** Maps ephemeral discovery tokens to the latest platform endpoint; addresses never leave this layer. */
@Singleton
internal class BleEndpointRegistry @Inject constructor() {
    private data class Entry(val device: BluetoothDevice, val seenAt: Long)
    private val endpoints = mutableMapOf<Long, Entry>()
    @Synchronized fun record(token: Long, device: BluetoothDevice, now: Long) { endpoints[token] = Entry(device, now) }
    @Synchronized fun resolve(token: Long, now: Long, maxAgeMs: Long = 15_000): BluetoothDevice? = endpoints[token]?.takeIf { now - it.seenAt < maxAgeMs }?.device
    @Synchronized fun expire(now: Long, maxAgeMs: Long = 15_000) { endpoints.entries.removeAll { now - it.value.seenAt >= maxAgeMs } }
    @Synchronized fun remove(token: Long) { endpoints.remove(token) }
}
