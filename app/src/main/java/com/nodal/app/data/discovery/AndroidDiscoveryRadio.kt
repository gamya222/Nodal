package com.nodal.app.data.discovery

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import com.nodal.app.domain.discovery.DiscoveryException
import com.nodal.app.domain.discovery.DiscoveryIssue
import com.nodal.app.domain.discovery.DiscoveryProtocol
import com.nodal.app.domain.discovery.DiscoveryRadio
import com.nodal.app.data.connection.NodalGattControlServer
import com.nodal.app.data.connection.BleEndpointRegistry
import android.os.SystemClock
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

internal class AndroidDiscoveryRadio @Inject constructor(
    @ApplicationContext private val context: Context,
    private val controlServer: NodalGattControlServer,
    private val endpoints: BleEndpointRegistry,
) : DiscoveryRadio {
    private companion object {
        // Android can wait for scanner registration. Serialize scan commands off the UI thread.
        val scanCommands = ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue())
    }

    private val uuid = ParcelUuid.fromString(DiscoveryProtocol.SERVICE_UUID)
    private val adapter get() = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val mainExecutor = ContextCompat.getMainExecutor(context)

    override fun blockingIssue(): DiscoveryIssue? = try {
        availability()
    } catch (error: DiscoveryException) {
        error.issue
    }

    private fun availability(): DiscoveryIssue? = platformCall {
        val bluetooth = adapter
        when {
            bluetooth == null || !context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) ->
                DiscoveryIssue.HARDWARE_UNSUPPORTED
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED ||
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED ||
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED ->
                DiscoveryIssue.PERMISSION_REQUIRED
            bluetooth.state != BluetoothAdapter.STATE_ON -> DiscoveryIssue.BLUETOOTH_OFF
            bluetooth.bluetoothLeScanner == null -> DiscoveryIssue.SCANNER_UNAVAILABLE
            bluetooth.isMultipleAdvertisementSupported && bluetooth.bluetoothLeAdvertiser == null ->
                DiscoveryIssue.ADVERTISER_UNAVAILABLE
            !bluetooth.isMultipleAdvertisementSupported && bluetooth.bluetoothLeAdvertiser == null ->
                DiscoveryIssue.ADVERTISING_UNSUPPORTED
            else -> null
        }
    }

    fun watchAvailability(changed: () -> Unit): AutoCloseable = platformCall {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) changed()
            }
        }
        // Bluetooth broadcasts can originate from a privileged process outside the system UID.
        ContextCompat.registerReceiver(
            context, receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED,
        )
        AutoCloseable { context.unregisterReceiver(receiver) }
    }

    override fun scan(
        result: (ByteArray?, Int?) -> Unit,
        failure: (DiscoveryException) -> Unit,
    ): AutoCloseable = scan(ScanSettings.SCAN_MODE_LOW_LATENCY, result, failure)

    override fun scanForReconnect(
        result: (ByteArray?, Int?) -> Unit,
        failure: (DiscoveryException) -> Unit,
    ): AutoCloseable = scan(ScanSettings.SCAN_MODE_BALANCED, result, failure)

    override fun scanInBackground(
        result: (ByteArray?, Int?) -> Unit,
        failure: (DiscoveryException) -> Unit,
    ): AutoCloseable = scan(ScanSettings.SCAN_MODE_LOW_POWER, result, failure)

    private fun scan(
        mode: Int,
        result: (ByteArray?, Int?) -> Unit,
        failure: (DiscoveryException) -> Unit,
    ): AutoCloseable = platformCall {
        val scanner = adapter?.bluetoothLeScanner ?: throw DiscoveryException(DiscoveryIssue.SCANNER_UNAVAILABLE)
        val closed = AtomicBoolean()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, scan: ScanResult) {
                val payload = scan.scanRecord?.getServiceData(uuid)
                mainExecutor.execute {
                    if (!closed.get()) {
                        DiscoveryProtocol.decode(payload)?.let { endpoints.record(it, scan.device, SystemClock.elapsedRealtime()) }
                        result(payload, scan.rssi.takeIf { it in -127..20 })
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                mainExecutor.execute { if (!closed.get()) failure(DiscoveryException(DiscoveryIssue.SCAN_FAILED, errorCode)) }
            }
        }
        val filter = ScanFilter.Builder().setServiceUuid(uuid).build()
        val settings = ScanSettings.Builder()
            .setScanMode(mode)
            .setLegacy(true)
            .setReportDelay(0)
            .build()
        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
            throw DiscoveryException(DiscoveryIssue.PERMISSION_REQUIRED)
        }
        // This flag is only accessed by the serial scanner executor.
        var startAttempted = false
        scanCommands.execute {
            if (!closed.get()) {
                try {
                    platformCall {
                        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                            throw DiscoveryException(DiscoveryIssue.PERMISSION_REQUIRED)
                        }
                        startAttempted = true
                        scanner.startScan(listOf(filter), settings, callback)
                    }
                } catch (error: DiscoveryException) {
                    mainExecutor.execute { if (!closed.get()) failure(error) }
                }
            }
        }
        AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                scanCommands.execute {
                    if (startAttempted) {
                        try {
                            platformCall {
                                if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED) {
                                    scanner.stopScan(callback)
                                }
                            }
                        } catch (error: DiscoveryException) {
                            // Radio shutdown or permission loss may remove the registration first.
                            android.util.Log.w("NodalDiscovery", "Scanner cleanup returned ${error.issue}")
                        }
                    }
                }
            }
        }
    }

    override fun advertise(
        token: Long,
        windowMs: Long,
        ready: () -> Unit,
        failure: (DiscoveryException) -> Unit,
    ): AutoCloseable = platformCall {
        val advertiser = adapter?.bluetoothLeAdvertiser ?: throw DiscoveryException(DiscoveryIssue.ADVERTISER_UNAVAILABLE)
        var closed = false
        fun stop(callback: AdvertiseCallback) = platformCall {
            if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED) {
                throw DiscoveryException(DiscoveryIssue.PERMISSION_REQUIRED)
            }
            advertiser.stopAdvertising(callback)
        }
        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                mainExecutor.execute {
                    if (!closed) ready()
                    else try {
                        stop(this)
                    } catch (error: DiscoveryException) {
                        // The hardware timeout still bounds an advertisement during permission loss.
                        android.util.Log.w("NodalDiscovery", "Late advertiser cleanup failed: ${error.issue}")
                    }
                }
            }

            override fun onStartFailure(errorCode: Int) {
                val issue = when (errorCode) {
                    ADVERTISE_FAILED_DATA_TOO_LARGE -> DiscoveryIssue.DATA_TOO_LARGE
                    ADVERTISE_FAILED_TOO_MANY_ADVERTISERS, ADVERTISE_FAILED_ALREADY_STARTED ->
                        DiscoveryIssue.ADVERTISING_BUSY
                    ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> DiscoveryIssue.ADVERTISING_UNSUPPORTED
                    else -> DiscoveryIssue.ADVERTISE_FAILED
                }
                mainExecutor.execute { if (!closed) failure(DiscoveryException(issue, errorCode)) }
            }
        }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .setTimeout(windowMs.toInt())
            .build()
        val primary = AdvertiseData.Builder().addServiceUuid(uuid).build()
        val response = AdvertiseData.Builder().addServiceData(uuid, DiscoveryProtocol.encode(token)).build()
        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED) {
            throw DiscoveryException(DiscoveryIssue.PERMISSION_REQUIRED)
        }
        // The GATT service must be registered before connectable advertising becomes visible.
        controlServer.ensureReady { available ->
            if (closed) return@ensureReady
            if (!available) {
                failure(DiscoveryException(DiscoveryIssue.PLATFORM_ERROR))
            } else {
                try {
                    advertiser.startAdvertising(settings, primary, response, callback)
                } catch (_: SecurityException) {
                    failure(DiscoveryException(DiscoveryIssue.PERMISSION_REQUIRED))
                } catch (_: RuntimeException) {
                    failure(DiscoveryException(DiscoveryIssue.ADVERTISE_FAILED))
                }
            }
        }
        AutoCloseable {
            closed = true
            stop(callback)
        }
    }

    private inline fun <T> platformCall(operation: () -> T): T = try {
        operation()
    } catch (error: DiscoveryException) {
        throw error
    } catch (_: SecurityException) {
        throw DiscoveryException(DiscoveryIssue.PERMISSION_REQUIRED)
    } catch (_: RuntimeException) {
        throw DiscoveryException(DiscoveryIssue.PLATFORM_ERROR)
    }
}
