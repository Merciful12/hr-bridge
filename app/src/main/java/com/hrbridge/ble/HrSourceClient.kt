package com.hrbridge.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import com.hrbridge.GoogleHealth
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper

enum class SourceConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    STREAMING,
}

@SuppressLint("MissingPermission")
class HrSourceClient(
    private val context: Context,
    private val onStateChanged: (SourceConnectionState) -> Unit,
    private val onHeartRate: (HeartRateSample) -> Unit,
    private val onLog: (String) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val gattLock = Any()

    @Volatile
    private var targetDevice: BluetoothDevice? = null

    @Volatile
    private var gatt: BluetoothGatt? = null

    private val closingGatts = mutableSetOf<BluetoothGatt>()

    @Volatile
    private var isRunning = false

    @Volatile
    private var reconnectAttempts = 0

    private val reconnectRunnable = Runnable {
        if (!isRunning) return@Runnable
        val device = targetDevice ?: return@Runnable
        connectInternal(device, autoConnect = true)
    }

    fun start(device: BluetoothDevice) {
        stop()
        isRunning = true
        targetDevice = device
        reconnectAttempts = 0
        connectInternal(device, autoConnect = false)
    }

    fun stop() {
        isRunning = false
        mainHandler.removeCallbacks(reconnectRunnable)
        val currentGatt = synchronized(gattLock) {
            val prev = gatt
            gatt = null
            prev
        }
        targetDevice = null
        if (currentGatt != null) {
            unsubscribeAndClose(currentGatt)
        }
        onStateChanged(SourceConnectionState.DISCONNECTED)
    }

    private fun unsubscribeAndClose(g: BluetoothGatt) {
        val cccd = try {
            val hrChar = g.getService(BleUuids.HEART_RATE_SERVICE)
                ?.getCharacteristic(BleUuids.HEART_RATE_MEASUREMENT)
            if (hrChar != null) {
                g.setCharacteristicNotification(hrChar, false)
                hrChar.getDescriptor(BleUuids.CCCD)
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }

        if (cccd == null) {
            closeGattNow(g)
            return
        }

        // Write 0x0000 to CCCD so shared-link devices (bands also connected to their companion app)
        // actually stop streaming 0x2A37 instead of keeping notifications active after disconnect().
        synchronized(gattLock) { closingGatts.add(g) }
        val written = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(cccd, BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE) ==
                    BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
        } catch (_: Throwable) {
            false
        }

        if (written) {
            onLog("Source: disabling 0x2A37 notifications before close")
            mainHandler.postDelayed({ finalizeClose(g) }, CLOSE_GUARD_MS)
        } else {
            finalizeClose(g)
        }
    }

    private fun finalizeClose(g: BluetoothGatt) {
        val shouldClose = synchronized(gattLock) { closingGatts.remove(g) }
        if (shouldClose) {
            closeGattNow(g)
        }
    }

    private fun closeGattNow(g: BluetoothGatt) {
        try {
            g.disconnect()
            g.close()
        } catch (_: Throwable) {
        }
    }

    /** Safe from any thread: runs on the main handler, where stop() runs, so a new GATT cannot outlive stop(). */
    fun forceReconnect(reason: String) {
        mainHandler.post {
            if (!isRunning) return@post
            val device = targetDevice ?: return@post
            onLog("Source: force reconnect ($reason)")
            val currentGatt = synchronized(gattLock) {
                val prev = gatt
                gatt = null
                prev
            }
            try {
                currentGatt?.disconnect()
                currentGatt?.close()
            } catch (_: Throwable) {
            }
            connectInternal(device, autoConnect = false)
        }
    }

    private fun connectInternal(device: BluetoothDevice, autoConnect: Boolean) {
        if (!isRunning) return
        onStateChanged(SourceConnectionState.CONNECTING)
        onLog("Source: connecting to ${device.name ?: device.address} (autoConnect=$autoConnect)")
        val newGatt = synchronized(gattLock) {
            try {
                gatt?.close()
            } catch (_: Throwable) {
            }
            val created = try {
                device.connectGatt(context, autoConnect, gattCallback, BluetoothDevice.TRANSPORT_LE)
            } catch (e: SecurityException) {
                onLog("Source: missing Bluetooth permission (${e.message})")
                null
            }
            gatt = created
            created
        }
        if (newGatt == null) {
            scheduleReconnect("connectGatt returned null")
        }
    }

    private fun scheduleReconnect(reason: String) {
        if (!isRunning) return
        reconnectAttempts++
        val delayMs = (1500L * reconnectAttempts.coerceAtMost(5))
        onLog("Source: $reason -> reconnect in ${delayMs}ms")
        onStateChanged(SourceConnectionState.DISCONNECTED)
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, delayMs)
    }

    private fun isCurrentGatt(g: BluetoothGatt): Boolean =
        synchronized(gattLock) { g === gatt }

    private fun clearIfCurrentGatt(g: BluetoothGatt) {
        synchronized(gattLock) {
            if (gatt === g) gatt = null
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (!isCurrentGatt(g)) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                onLog("Source: GATT error status=$status state=$newState")
                try {
                    g.close()
                } catch (_: Throwable) {
                }
                clearIfCurrentGatt(g)
                scheduleReconnect("status=$status")
                return
            }

            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    reconnectAttempts = 0
                    onStateChanged(SourceConnectionState.CONNECTED)
                    onLog("Source: connected, discovering services...")
                    if (!g.discoverServices()) {
                        onLog("Source: discoverServices() returned false")
                        g.close()
                        clearIfCurrentGatt(g)
                        scheduleReconnect("discoverServices failed")
                    }
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    onLog("Source: disconnected")
                    try {
                        g.close()
                    } catch (_: Throwable) {
                    }
                    clearIfCurrentGatt(g)
                    scheduleReconnect("disconnected")
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (!isCurrentGatt(g)) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                onLog("Source: service discovery failed status=$status")
                g.disconnect()
                return
            }

            val hrService = g.getService(BleUuids.HEART_RATE_SERVICE)
            val hrChar = hrService?.getCharacteristic(BleUuids.HEART_RATE_MEASUREMENT)
            if (hrChar == null) {
                onLog("Source: 0x180D/0x2A37 not found, disconnecting to retry")
                g.disconnect()
                return
            }

            val notifEnabled = g.setCharacteristicNotification(hrChar, true)
            val cccd = hrChar.getDescriptor(BleUuids.CCCD)
            if (cccd == null) {
                onLog("Source: CCCD 0x2902 not found (localNotify=$notifEnabled), disconnecting")
                g.disconnect()
                return
            }

            val writeOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val res = g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                onLog("Source: enabling 0x2A37 notifications (res=$res)")
                res == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                val ok = g.writeDescriptor(cccd)
                onLog("Source: enabling 0x2A37 notifications (ok=$ok)")
                ok
            }

            if (!writeOk) {
                onLog("Source: writeDescriptor failed immediately, disconnecting to retry")
                g.disconnect()
            }
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            if (synchronized(gattLock) { g in closingGatts }) {
                finalizeClose(g)
                return
            }
            if (!isCurrentGatt(g)) return
            if (descriptor.uuid == BleUuids.CCCD) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    onStateChanged(SourceConnectionState.STREAMING)
                    onLog("Source: 0x2A37 notifications enabled")
                } else {
                    onLog("Source: CCCD write failed status=$status, disconnecting to retry")
                    g.disconnect()
                }
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (!isCurrentGatt(g)) return
            if (characteristic.uuid == BleUuids.HEART_RATE_MEASUREMENT) {
                handleMeasurement(value)
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (!isCurrentGatt(g)) return
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU &&
                characteristic.uuid == BleUuids.HEART_RATE_MEASUREMENT
            ) {
                @Suppress("DEPRECATION")
                val value = characteristic.value ?: return
                handleMeasurement(value)
            }
        }
    }

    private fun handleMeasurement(value: ByteArray) {
        val sample = HeartRateParser.parse(value) ?: return
        onHeartRate(sample)
    }

    companion object {
        /** Fallback delay after which stop() closes the GATT if onDescriptorWrite for 0x0000 has not arrived; callers that restart must wait longer. */
        const val CLOSE_GUARD_MS = 350L

        // Phones and laptops are usually DUAL-mode, so the type check alone lets them through.
        private val EXCLUDED_MAJOR_CLASSES = setOf(
            BluetoothClass.Device.Major.PHONE,
            BluetoothClass.Device.Major.COMPUTER,
            BluetoothClass.Device.Major.IMAGING,
            BluetoothClass.Device.Major.NETWORKING,
        )

        /** Includes audio devices: some earbuds expose 0x180D. Use [isLikelyAudio] to group them apart. */
        fun findBondedCandidates(adapter: BluetoothAdapter): List<BluetoothDevice> {
            return adapter.bondedDevices
                ?.filter { it.type != BluetoothDevice.DEVICE_TYPE_CLASSIC }
                ?.filter { hasKnownHeartRateService(it) || it.bluetoothClass?.majorDeviceClass !in EXCLUDED_MAJOR_CLASSES }
                ?.sortedByDescending { GoogleHealth.managesSource(it.name) }
                ?: emptyList()
        }

        fun isLikelyAudio(device: BluetoothDevice): Boolean =
            !hasKnownHeartRateService(device) &&
                device.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO

        // getUuids() is a cache; for bonded LE devices it is often empty.
        private fun hasKnownHeartRateService(device: BluetoothDevice): Boolean =
            device.uuids?.any { it.uuid == BleUuids.HEART_RATE_SERVICE } == true
    }
}
