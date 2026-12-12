package com.hrbridge.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap

@SuppressLint("MissingPermission")
class HrBroadcastServer(
    private val context: Context,
    private val bluetoothManager: BluetoothManager,
    private val adapter: BluetoothAdapter,
    private val onSubscribersChanged: (Int, List<String>) -> Unit,
    private val onAdvertisingChanged: (Boolean) -> Unit,
    private val onLog: (String) -> Unit,
) {
    private data class DeviceQueueState(
        val device: BluetoothDevice,
        var inFlight: Boolean = false,
        var inFlightSinceMs: Long = 0L,
        var latestPending: ByteArray? = null,
    )

    private val queueLock = Any()
    private val legacyNotifyLock = Any()
    private val subscribers = ConcurrentHashMap<String, DeviceQueueState>()
    private val bondedSubscribers = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var gattServer: BluetoothGattServer? = null

    @Volatile
    private var hrCharacteristic: BluetoothGattCharacteristic? = null

    @Volatile
    private var advertiser: BluetoothLeAdvertiser? = null

    @Volatile
    private var isRunning = false

    @Volatile
    private var isAdvertising = false

    fun start(): Boolean {
        stop()
        val server = bluetoothManager.openGattServer(context, serverCallback)
        if (server == null) {
            onLog("Server: openGattServer() returned null")
            return false
        }

        val service = BluetoothGattService(
            BleUuids.HEART_RATE_SERVICE,
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        )

        val measurement = BluetoothGattCharacteristic(
            BleUuids.HEART_RATE_MEASUREMENT,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            0,
        )
        val cccd = BluetoothGattDescriptor(
            BleUuids.CCCD,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
        )
        measurement.addDescriptor(cccd)

        val bodyLocation = BluetoothGattCharacteristic(
            BleUuids.BODY_SENSOR_LOCATION,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )

        service.addCharacteristic(measurement)
        service.addCharacteristic(bodyLocation)

        gattServer = server
        hrCharacteristic = measurement
        isRunning = true

        val added = server.addService(service)
        onLog("Server: addService(0x180D) requested=$added")
        if (!added) {
            stop()
            return false
        }
        return true
    }

    fun stop() {
        isRunning = false
        stopAdvertising()
        synchronized(queueLock) {
            subscribers.clear()
            bondedSubscribers.clear()
        }
        notifySubscriberCount()
        try {
            gattServer?.clearServices()
            gattServer?.close()
        } catch (_: Throwable) {
        }
        gattServer = null
        hrCharacteristic = null
    }

    fun broadcastHeartRate(payload: ByteArray) {
        if (!isRunning || subscribers.isEmpty()) return
        val server = gattServer ?: return
        val char = hrCharacteristic ?: return
        val now = SystemClock.elapsedRealtime()

        val toSend = mutableListOf<BluetoothDevice>()
        val timedOutAddresses = mutableListOf<String>()
        synchronized(queueLock) {
            for (state in subscribers.values) {
                val timedOut = state.inFlight && (now - state.inFlightSinceMs > IN_FLIGHT_TIMEOUT_MS)
                if (timedOut) {
                    timedOutAddresses += state.device.address
                    state.inFlight = false
                }
                if (!state.inFlight) {
                    state.inFlight = true
                    state.inFlightSinceMs = now
                    state.latestPending = null
                    toSend += state.device
                } else {
                    state.latestPending = payload
                }
            }
        }

        for (address in timedOutAddresses) {
            onLog("Server: notify timeout for $address, resetting slot")
        }
        for (device in toSend) {
            dispatchNotify(server, char, device, payload)
        }
    }

    private fun dispatchNotify(
        server: BluetoothGattServer,
        char: BluetoothGattCharacteristic,
        device: BluetoothDevice,
        payload: ByteArray,
    ) {
        val ok = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                server.notifyCharacteristicChanged(device, char, false, payload) == BluetoothStatusCodes.SUCCESS
            } else {
                synchronized(legacyNotifyLock) {
                    @Suppress("DEPRECATION")
                    char.value = payload
                    @Suppress("DEPRECATION")
                    server.notifyCharacteristicChanged(device, char, false)
                }
            }
        } catch (_: Throwable) {
            false
        }

        if (!ok) {
            synchronized(queueLock) {
                subscribers[device.address]?.inFlight = false
            }
            onLog("Server: notify failed for ${device.address}")
        }
    }

    private fun startAdvertising() {
        if (!isRunning) return
        val leAdvertiser = adapter.bluetoothLeAdvertiser
        if (leAdvertiser == null) {
            onLog("Server: BluetoothLeAdvertiser unavailable")
            onAdvertisingChanged(false)
            return
        }
        advertiser = leAdvertiser

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()

        // Keep legacy packet compact (<= 31 bytes): Flags + 16-bit Service UUID 0x180D only.
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(BleUuids.HEART_RATE_SERVICE))
            .build()

        try {
            leAdvertiser.startAdvertising(settings, data, advertiseCallback)
        } catch (e: Throwable) {
            onLog("Server: startAdvertising exception: ${e.message}")
            onAdvertisingChanged(false)
        }
    }

    private fun stopAdvertising(notifyChange: Boolean = true) {
        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (_: Throwable) {
        }
        isAdvertising = false
        if (notifyChange) onAdvertisingChanged(false)
    }

    private fun notifySubscriberCount() {
        val names = synchronized(queueLock) {
            subscribers.values.map { it.device.name ?: it.device.address }
        }
        onSubscribersChanged(names.size, names)
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            isAdvertising = true
            onAdvertisingChanged(true)
            onLog("Server: BLE advertising 0x180D started")
        }

        override fun onStartFailure(errorCode: Int) {
            if (errorCode == ADVERTISE_FAILED_ALREADY_STARTED) {
                isAdvertising = true
                onAdvertisingChanged(true)
                onLog("Server: BLE advertising already active")
            } else {
                isAdvertising = false
                onAdvertisingChanged(false)
                onLog("Server: BLE advertising failed code=$errorCode")
            }
        }
    }

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (!isRunning || service.uuid != BleUuids.HEART_RATE_SERVICE) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                onLog("Server: 0x180D service added, starting advertising")
                startAdvertising()
            } else {
                onLog("Server: onServiceAdded failed status=$status")
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    val restored = synchronized(queueLock) {
                        if (bondedSubscribers.contains(device.address) && !subscribers.containsKey(device.address)) {
                            subscribers[device.address] = DeviceQueueState(device)
                            true
                        } else {
                            false
                        }
                    }
                    if (restored) {
                        onLog("Server: restored bonded subscriber (${device.name ?: device.address})")
                        notifySubscriberCount()
                    }
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    val removed = synchronized(queueLock) {
                        subscribers.remove(device.address) != null
                    }
                    if (removed) {
                        onLog("Server: subscriber disconnected (${device.name ?: device.address})")
                        notifySubscriberCount()
                        if (isRunning) {
                            stopAdvertising(notifyChange = false)
                            startAdvertising()
                        }
                    }
                }
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic,
        ) {
            val server = gattServer ?: return
            if (characteristic.uuid == BleUuids.BODY_SENSOR_LOCATION) {
                val value = if (offset == 0) byteArrayOf(0x02) else ByteArray(0)
                server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            } else {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset, null)
            }
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor,
        ) {
            val server = gattServer ?: return
            if (descriptor.uuid == BleUuids.CCCD) {
                val subscribed = synchronized(queueLock) {
                    subscribers.containsKey(device.address) || bondedSubscribers.contains(device.address)
                }
                val value = if (subscribed) {
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                } else {
                    BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                }
                server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            } else {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset, null)
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            val server = gattServer ?: return
            if (descriptor.uuid != BleUuids.CCCD) {
                if (responseNeeded) {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_WRITE_NOT_PERMITTED, offset, null)
                }
                return
            }

            if (value == null || value.size != 2) {
                if (responseNeeded) {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH, offset, null)
                }
                return
            }

            val bits = value[0].toInt() and 0x03
            val notifyEnabled = (bits and 0x01) != 0
            val indicateEnabled = (bits and 0x02) != 0

            if (notifyEnabled || indicateEnabled) {
                synchronized(queueLock) {
                    subscribers[device.address] = DeviceQueueState(device)
                    if (device.bondState == BluetoothDevice.BOND_BONDED) {
                        bondedSubscribers.add(device.address)
                    }
                }
                val mode = if (indicateEnabled && !notifyEnabled) "indicate->notify" else "notify"
                onLog("Server: subscribed ${device.name ?: device.address} ($mode)")
                notifySubscriberCount()
            } else {
                synchronized(queueLock) {
                    subscribers.remove(device.address)
                    bondedSubscribers.remove(device.address)
                }
                onLog("Server: unsubscribed ${device.name ?: device.address}")
                notifySubscriberCount()
            }

            if (responseNeeded) {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            val server = gattServer ?: return
            val char = hrCharacteristic ?: return
            val now = SystemClock.elapsedRealtime()

            var nextPayload: ByteArray? = null
            synchronized(queueLock) {
                val state = subscribers[device.address] ?: return
                val pending = state.latestPending
                if (pending != null && isRunning) {
                    state.inFlight = true
                    state.inFlightSinceMs = now
                    state.latestPending = null
                    nextPayload = pending
                } else {
                    state.inFlight = false
                }
            }

            nextPayload?.let { dispatchNotify(server, char, device, it) }
        }
    }

    companion object {
        private const val IN_FLIGHT_TIMEOUT_MS = 2000L
    }
}
