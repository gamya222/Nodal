package com.nodal.app.data.connection

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.Build
import com.nodal.app.domain.connection.ControlFragments
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map

/** Android-only GATT control service. No characteristic is readable. */
@Singleton
internal class NodalGattControlServer @Inject constructor(@ApplicationContext private val context: Context) : GattControlServerPort {
    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("98c68f86-8e6e-4f9b-9a37-8d4fe1c2a001")
        val CLIENT_TO_SERVER_UUID: UUID = UUID.fromString("98c68f86-8e6e-4f9b-9a37-8d4fe1c2a002")
        val SERVER_TO_CLIENT_UUID: UUID = UUID.fromString("98c68f86-8e6e-4f9b-9a37-8d4fe1c2a003")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
    data class Inbound(val device: BluetoothDevice, val value: ByteArray)
    private val inboundMutable = MutableSharedFlow<Inbound>(extraBufferCapacity = 16)
    val inbound = inboundMutable.asSharedFlow()
    override val inboundFrames = inbound.map { ServerInbound(it.device.address, it.value) }
    private val connectedMutable = MutableSharedFlow<BluetoothDevice>(extraBufferCapacity = 4)
    val connected = connectedMutable.asSharedFlow()
    override val connectedPeers = connected.map { it.address }
    private val disconnected = MutableSharedFlow<String>(extraBufferCapacity = 4)
    override val disconnectedPeers = disconnected.asSharedFlow()
    private val mtuByPeer = mutableMapOf<String, Int>()
    override fun fragmentCapacity(peer: String) = ControlFragments.capacity(mtuByPeer[peer] ?: ControlFragments.DEFAULT_MTU)
    private val subscribers = mutableSetOf<String>()
    private val invalidNotifications = mutableSetOf<String>()
    private val reassembly = mutableMapOf<String, ControlFragments.Reassembler>()
    private var server: BluetoothGattServer? = null
    private var ready = false
    val isReady get() = ready
    private var completion: ((Boolean) -> Unit)? = null
    private var generation = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val devices = mutableMapOf<String, BluetoothDevice>()
    private var notificationStart = 0L
    private var notificationBytes = 0
    private var completedOperations = 0
    private var completedBytes = 0L
    private var callbackMicros = 0L
    private val notifications = NotificationQueue(::submitNotification, { handler.postDelayed(it, 5_000) }, handler::removeCallbacks)

    fun ensureReady(result: (Boolean) -> Unit) {
        if (ready) return result(true)
        if (context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return result(false)
        completion = result
        if (server != null) return
        val manager = context.getSystemService(BluetoothManager::class.java) ?: return complete(false)
        val opened = manager.openGattServer(context, callback(++generation)) ?: return complete(false)
        server = opened
        if (!opened.addService(service())) close()
    }
    fun close() {
        generation++
        val opened = server
        server = null
        ready = false
        notifications.cancel()
        completedOperations = 0
        completedBytes = 0
        callbackMicros = 0
        notificationStart = 0
        mtuByPeer.clear()
        subscribers.clear()
        invalidNotifications.clear()
        reassembly.clear()
        devices.clear()
        try { opened?.close() } catch (_: SecurityException) { }
        complete(false)
    }
    override fun disconnectPeer(peer: String) {
        val device = devices[peer] ?: return
        if (permitted()) try { server?.cancelConnection(device) } catch (_: SecurityException) { }
    }
    fun transmit(device: BluetoothDevice, fragments: List<ByteArray>, finished: (Boolean) -> Unit): Boolean {
        if (!ready || device.address !in subscribers || device.address in invalidNotifications || !permitted()) return false
        devices[device.address] = device
        return notifications.enqueue(device.address, fragments) { success -> if (!success) invalidNotifications += device.address; finished(success) }
    }
    override fun transmit(peer: String, fragments: List<ByteArray>, finished: (Boolean) -> Unit): Boolean = devices[peer]?.let { transmit(it, fragments, finished) } ?: false
    private fun submitNotification(peer: String, fragment: ByteArray): Boolean {
        val device = devices[peer] ?: return false
        if (!ready || peer !in subscribers) return false
        val characteristic = server?.getService(SERVICE_UUID)?.getCharacteristic(SERVER_TO_CLIENT_UUID) ?: return false
        characteristic.value = fragment
        notificationStart = android.os.SystemClock.elapsedRealtimeNanos()
        notificationBytes = fragment.size
        val accepted = try {
            if (!permitted()) false else if (Build.VERSION.SDK_INT >= 33) {
                server?.notifyCharacteristicChanged(device, characteristic, false, fragment) == BluetoothStatusCodes.SUCCESS
            } else {
                server?.notifyCharacteristicChanged(device, characteristic, false) == true
            }
        } catch (_: SecurityException) { false }
        return accepted
    }
    private fun complete(value: Boolean) {
        ready = value
        val finished = completion
        completion = null
        finished?.invoke(value)
    }
    private fun service() = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
        addCharacteristic(BluetoothGattCharacteristic(CLIENT_TO_SERVER_UUID, BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE).apply { writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT })
        addCharacteristic(BluetoothGattCharacteristic(SERVER_TO_CLIENT_UUID, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0).apply { addDescriptor(BluetoothGattDescriptor(CCCD_UUID, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE)) })
    }
    private fun callback(owner: Long) = object : BluetoothGattServerCallback() {
        private fun dispatch(action: () -> Unit) {
            handler.post { if (owner == generation && server != null) action() }
        }
        override fun onServiceAdded(status: Int, service: BluetoothGattService) = dispatch {
            if (service.uuid == SERVICE_UUID) {
                if (status == BluetoothGatt.GATT_SUCCESS) complete(true) else close()
            }
        }
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            dispatch {
                if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothGatt.STATE_CONNECTED) {
                    devices[device.address] = device
                    connectedMutable.tryEmit(device)
                }
                if (newState == BluetoothGatt.STATE_DISCONNECTED) {
                    mtuByPeer.remove(device.address)
                    subscribers.remove(device.address)
                    invalidNotifications.remove(device.address)
                    reassembly.remove(device.address)
                    devices.remove(device.address)
                    disconnected.tryEmit(device.address)
                    notifications.cancel(device.address)
                }
            }
        }
        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) = dispatch {
            mtuByPeer[device.address] = mtu
            if (com.nodal.app.BuildConfig.DEBUG) android.util.Log.d("NodalBleRate", "server mtu=$mtu cap=${fragmentCapacity(device.address)}")
        }
        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            dispatch {
                if (com.nodal.app.BuildConfig.DEBUG && notificationStart != 0L && status == BluetoothGatt.GATT_SUCCESS) {
                    completedOperations++
                    completedBytes += notificationBytes
                    callbackMicros += (android.os.SystemClock.elapsedRealtimeNanos() - notificationStart) / 1000
                    if (completedOperations % 64 == 0) android.util.Log.d("NodalBleRate",
                        "server cumulative ops=$completedOperations bytes=$completedBytes callback_us=$callbackMicros")
                }
                notificationStart = 0L
                notifications.completed(device.address, status == BluetoothGatt.GATT_SUCCESS)
            }
        }
        override fun onCharacteristicWriteRequest(device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic, preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray) {
            val payload = value.copyOf()
            dispatch {
                val valid = characteristic.uuid == CLIENT_TO_SERVER_UUID && !preparedWrite && offset == 0 && payload.size in 5..fragmentCapacity(device.address)
                if (responseNeeded && permitted()) try { server?.sendResponse(device, requestId, if (valid) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, 0, null) } catch (_: SecurityException) { }
                if (valid) reassembly.getOrPut(device.address) { ControlFragments.Reassembler() }.accept(payload)?.let { inboundMutable.tryEmit(Inbound(device, it)) }
            }
        }
        override fun onDescriptorWriteRequest(device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor, preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray) {
            val payload = value.copyOf()
            dispatch {
                val enable = payload.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                val valid = descriptor.uuid == CCCD_UUID && !preparedWrite && offset == 0 &&
                    (enable || payload.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE))
                if (valid) {
                    if (enable) {
                        devices[device.address] = device
                        subscribers += device.address
                    } else subscribers -= device.address
                }
                if (responseNeeded && permitted()) try { server?.sendResponse(device, requestId, if (valid) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, 0, null) } catch (_: SecurityException) { }
            }
        }
    }
    private fun permitted() = context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
}
