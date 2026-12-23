package com.nodal.app.data.connection

import android.Manifest
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import com.nodal.app.domain.connection.ControlFragments
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.ArrayDeque
import javax.inject.Inject
import javax.inject.Singleton

/** One callback-correlated GATT client. Writes are serialized; all terminal paths close the GATT object. */
@Singleton
internal class AndroidGattControlClient @Inject constructor(
    @ApplicationContext private val context: Context,
    private val endpoints: BleEndpointRegistry,
) : GattControlClientPort {
    interface Listener { fun ready(); fun frame(bytes: ByteArray); fun failed(reason: String); fun disconnected() }
    private var gatt: BluetoothGatt? = null
    private var writer: BluetoothGattCharacteristic? = null
    private var listener: Listener? = null
    private data class Write(val bytes: ByteArray, val finished: ((Boolean) -> Unit)? = null)
    private val queue = ArrayDeque<Write>()
    private val handler = Handler(Looper.getMainLooper())
    private var writingCompletion: ((Boolean) -> Unit)? = null
    private var writing = false
    private val receiver = ControlFragments.Reassembler()

    override fun connect(token: Long, listener: Listener) {
        close()
        this.listener = listener
        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return fail("Bluetooth permission is required")
        val device = endpoints.resolve(token, SystemClock.elapsedRealtime()) ?: return fail("Nearby device is no longer available")
        try { gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE) } catch (_: SecurityException) { fail("Bluetooth permission is required") } catch (_: RuntimeException) { fail("Bluetooth connection failed") }
    }
    override fun send(fragment: ByteArray): Boolean = enqueue(Write(fragment))
    override fun sendTerminal(fragment: ByteArray, finished: (Boolean) -> Unit): Boolean = enqueue(Write(fragment, finished))
    private fun enqueue(item: Write): Boolean {
        if (writer == null || gatt == null || item.bytes.isEmpty()) return false
        queue += item
        writeNext()
        return true
    }
    override fun close() { queue.clear(); writing = false; writingCompletion = null; writer = null; try { if (permitted()) gatt?.close() } catch (_: SecurityException) { } ; gatt = null; receiver.clear(); listener = null }
    private fun writeNext() {
        if (writing || queue.isEmpty()) return
        val characteristic = writer ?: return fail("Control channel is unavailable")
        val value = queue.removeFirst(); writingCompletion = value.finished; characteristic.value = value.bytes; characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        writing = true
        try { if (!permitted() || gatt?.writeCharacteristic(characteristic) != true) fail("Control write failed") } catch (_: SecurityException) { fail("Bluetooth permission is required") }
    }
    private fun fail(reason: String) { val current = listener; close(); current?.failed(reason) }
    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (gatt !== this@AndroidGattControlClient.gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) return fail("Bluetooth connection failed")
            if (newState == BluetoothGatt.STATE_CONNECTED) try { if (!permitted() || !gatt.discoverServices()) fail("Service discovery failed") } catch (_: SecurityException) { fail("Bluetooth permission is required") }
            else if (newState == BluetoothGatt.STATE_DISCONNECTED) { val current = listener; close(); current?.disconnected() }
        }
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (gatt !== this@AndroidGattControlClient.gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) return fail("Service discovery failed")
            val service = gatt.getService(NodalGattControlServer.SERVICE_UUID) ?: return fail("Nodal control service unavailable")
            writer = service.getCharacteristic(NodalGattControlServer.CLIENT_TO_SERVER_UUID) ?: return fail("Nodal control write unavailable")
            val notify = service.getCharacteristic(NodalGattControlServer.SERVER_TO_CLIENT_UUID) ?: return fail("Nodal control notifications unavailable")
            val descriptor = notify.getDescriptor(NodalGattControlServer.CCCD_UUID) ?: return fail("Nodal notification subscription unavailable")
            try { if (!permitted() || !gatt.setCharacteristicNotification(notify, true)) return fail("Notification setup failed") } catch (_: SecurityException) { return fail("Bluetooth permission is required") }
            descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            try { if (!permitted() || !gatt.writeDescriptor(descriptor)) fail("Notification subscription failed") } catch (_: SecurityException) { fail("Bluetooth permission is required") }
        }
        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (gatt !== this@AndroidGattControlClient.gatt || descriptor.uuid != NodalGattControlServer.CCCD_UUID) return
            if (status != BluetoothGatt.GATT_SUCCESS) fail("Notification subscription failed") else listener?.ready()
        }
        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            handler.post {
                if (gatt !== this@AndroidGattControlClient.gatt ||
                    characteristic.uuid != NodalGattControlServer.CLIENT_TO_SERVER_UUID) return@post
                val completion = writingCompletion
                writingCompletion = null
                writing = false
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    fail("Control write failed")
                } else {
                    completion?.invoke(true)
                    writeNext()
                }
            }
        }
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (gatt !== this@AndroidGattControlClient.gatt || characteristic.uuid != NodalGattControlServer.SERVER_TO_CLIENT_UUID) return
            val bytes = characteristic.value?.copyOf() ?: return
            handler.post {
                if (gatt === this@AndroidGattControlClient.gatt) receiver.accept(bytes)?.let { listener?.frame(it) }
            }
        }
    }
    private fun permitted() = context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
}
