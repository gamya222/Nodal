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
import android.os.Build
import android.os.Handler
import android.bluetooth.BluetoothStatusCodes
import com.nodal.app.BuildConfig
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
    private var mtu = ControlFragments.DEFAULT_MTU
    override val fragmentCapacity get() = ControlFragments.capacity(mtu)
    private var mtuTimeout: Runnable? = null
    private var writeStarted = 0L
    private var writeBytes = 0
    private var operations = 0
    private var bytes = 0L
    private var callbackMicros = 0L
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
    override fun close() { mtuTimeout?.let(handler::removeCallbacks); mtuTimeout = null; mtu = ControlFragments.DEFAULT_MTU; operations = 0; bytes = 0; callbackMicros = 0; queue.clear(); writing = false; writingCompletion = null; writer = null; try { if (permitted()) gatt?.close() } catch (_: SecurityException) { } ; gatt = null; receiver.clear(); listener = null }
    private fun writeNext() {
        if (writing || queue.isEmpty()) return
        val characteristic = writer ?: return fail("Control channel is unavailable")
        val value = queue.removeFirst()
        writingCompletion = value.finished
        writing = true
        writeStarted = SystemClock.elapsedRealtimeNanos()
        writeBytes = value.bytes.size
        try {
            val submitted = if (!permitted()) false else if (Build.VERSION.SDK_INT >= 33) {
                gatt?.writeCharacteristic(characteristic, value.bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                    BluetoothStatusCodes.SUCCESS
            } else {
                characteristic.value = value.bytes
                characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                gatt?.writeCharacteristic(characteristic) == true
            }
            if (!submitted) fail("Control write failed")
        } catch (_: SecurityException) { fail("Bluetooth permission is required") }
    }
    private fun fail(reason: String) { val current = listener; close(); current?.failed(reason) }
    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                if (gatt !== this@AndroidGattControlClient.gatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) return@post fail("Bluetooth connection failed")
                if (newState == BluetoothGatt.STATE_CONNECTED) try {
                    if (!permitted()) return@post fail("Bluetooth permission is required")
                    if (gatt.requestMtu(ControlFragments.REQUESTED_MTU)) {
                        val timeout = Runnable { if (gatt === this@AndroidGattControlClient.gatt) fail("Bluetooth MTU request timed out") }
                        mtuTimeout = timeout
                        handler.postDelayed(timeout, 5_000)
                    } else discover(gatt)
                } catch (_: SecurityException) { fail("Bluetooth permission is required") }
                else if (newState == BluetoothGatt.STATE_DISCONNECTED) { val current = listener; close(); current?.disconnected() }
            }
        }
        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            handler.post {
                if (gatt !== this@AndroidGattControlClient.gatt) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) this@AndroidGattControlClient.mtu = mtu
                if (BuildConfig.DEBUG) android.util.Log.d("NodalBleRate", "client mtu=${this@AndroidGattControlClient.mtu} cap=$fragmentCapacity")
                val pending = mtuTimeout ?: return@post
                handler.removeCallbacks(pending)
                mtuTimeout = null
                discover(gatt)
            }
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
                    if (BuildConfig.DEBUG) {
                        operations++
                        bytes += writeBytes
                        callbackMicros += (SystemClock.elapsedRealtimeNanos() - writeStarted) / 1_000
                        if (operations % 64 == 0) android.util.Log.d("NodalBleRate",
                            "client cumulative ops=$operations bytes=$bytes callback_us=$callbackMicros")
                    }
                    completion?.invoke(true)
                    writeNext()
                }
            }
        }
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (gatt !== this@AndroidGattControlClient.gatt || characteristic.uuid != NodalGattControlServer.SERVER_TO_CLIENT_UUID) return
            receive(gatt, characteristic.value?.copyOf() ?: return)
        }
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (characteristic.uuid == NodalGattControlServer.SERVER_TO_CLIENT_UUID) receive(gatt, value.copyOf())
        }
        private fun receive(gatt: BluetoothGatt, bytes: ByteArray) {
            handler.post {
                if (gatt === this@AndroidGattControlClient.gatt) receiver.accept(bytes)?.let { listener?.frame(it) }
            }
        }
    }
    private fun discover(gatt: BluetoothGatt) {
        try { if (!permitted() || !gatt.discoverServices()) fail("Service discovery failed") }
        catch (_: SecurityException) { fail("Bluetooth permission is required") }
    }
    private fun permitted() = context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
}
