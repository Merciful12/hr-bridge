package com.hrbridge.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.hrbridge.GoogleHealth
import com.hrbridge.MainActivity
import com.hrbridge.R
import com.hrbridge.ble.HeartRateParser
import com.hrbridge.ble.HrBroadcastServer
import com.hrbridge.ble.HrSourceClient
import com.hrbridge.ble.SourceConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class HrBridgeService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var tickerJob: Job? = null

    @Volatile
    private var sourceClient: HrSourceClient? = null

    @Volatile
    private var broadcastServer: HrBroadcastServer? = null

    @Volatile
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var bridgeActive: Boolean = false

    @Volatile
    private var activePreferredName: String? = null

    @Volatile
    private var activePreferredAddress: String? = null

    @Volatile
    private var btReceiverRegistered: Boolean = false

    @Volatile
    private var lastBpm: Int? = null

    @Volatile
    private var lastSampleElapsedMs: Long = 0L

    @Volatile
    private var streamingStartedElapsedMs: Long = 0L

    @Volatile
    private var connectedStartedElapsedMs: Long = 0L

    @Volatile
    private var lastSentElapsedMs: Long = 0L

    /** First successful source subscription since the BLE stack started; not moved by watchdog reconnects. */
    @Volatile
    private var firstSubscribedElapsedMs: Long = 0L

    @Volatile
    private var hasSampleThisSession: Boolean = false

    @Volatile
    private var lastNotificationUpdateMs: Long = 0L

    @Volatile
    private var staleTimeoutMs: Long = 15_000L

    @Volatile
    private var reportContactDetected: Boolean = true

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            when (state) {
                BluetoothAdapter.STATE_TURNING_OFF,
                BluetoothAdapter.STATE_OFF,
                -> {
                    // TURNING_OFF and OFF both arrive; handle the first one only.
                    if (bridgeActive && BridgeStateStore.state.value.bluetoothEnabled) {
                        BridgeStateStore.log("Service: Bluetooth turned OFF, pausing BLE stack")
                        BridgeStateStore.update { it.copy(bluetoothEnabled = false) }
                        stopBleStack()
                        refreshNotification(force = true)
                    }
                }

                BluetoothAdapter.STATE_ON -> {
                    if (bridgeActive) {
                        BridgeStateStore.log("Service: Bluetooth turned ON, restoring BLE stack")
                        BridgeStateStore.update { it.copy(bluetoothEnabled = true) }
                        startBleStack(activePreferredName, activePreferredAddress)
                        refreshNotification(force = true)
                    }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            if (!bridgeActive) stopSelf()
            return START_NOT_STICKY
        }

        when (intent.action) {
            ACTION_STOP -> {
                BridgeStateStore.log("Service: stop requested")
                stopBridge()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }

            ACTION_UPDATE_CONFIG -> {
                if (!bridgeActive) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                staleTimeoutMs = intent.getIntExtra(EXTRA_STALE_TIMEOUT_SEC, 15).coerceIn(3, 60) * 1000L
                reportContactDetected = intent.getBooleanExtra(EXTRA_REPORT_CONTACT, true)
                val before = BridgeStateStore.state.value
                BridgeStateStore.update {
                    val now = SystemClock.elapsedRealtime()
                    it.copy(
                        staleTimeoutSec = (staleTimeoutMs / 1000L).toInt(),
                        reportContactDetected = reportContactDetected,
                        isSampleFresh = isFresh(now),
                        silence = computeSilence(now),
                    )
                }
                if (before.isSampleFresh != BridgeStateStore.state.value.isSampleFresh) refreshNotification(force = true)
            }

            ACTION_START -> {
                val deviceName = intent.getStringExtra(EXTRA_DEVICE_NAME)
                val deviceAddress = intent.getStringExtra(EXTRA_DEVICE_ADDRESS)
                staleTimeoutMs = intent.getIntExtra(EXTRA_STALE_TIMEOUT_SEC, 15).coerceIn(3, 60) * 1000L
                reportContactDetected = intent.getBooleanExtra(EXTRA_REPORT_CONTACT, true)
                startBridge(deviceName, deviceAddress)
            }

            else -> {
                if (!bridgeActive) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun startBridge(preferredName: String?, preferredAddress: String?) {
        stopBridge()

        val notification = buildNotification("Starting HR bridge...")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            BridgeStateStore.log("Service: startForeground failed: ${e.javaClass.simpleName}: ${e.message}")
            stopSelf()
            return
        }

        bridgeActive = true
        hasSampleThisSession = false
        BridgeStateStore.update {
            it.copy(
                silence = SilenceState.NONE,
                sourceName = preferredName.orEmpty(),
                staleTimeoutSec = (staleTimeoutMs / 1000L).toInt(),
                reportContactDetected = reportContactDetected,
            )
        }
        activePreferredName = preferredName
        activePreferredAddress = preferredAddress
        registerBluetoothReceiver()
        acquireWakeLock()

        val started = startBleStack(preferredName, preferredAddress)
        if (!started) {
            val btEnabled = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.isEnabled == true
            BridgeStateStore.update { it.copy(isRunning = true, bluetoothEnabled = btEnabled) }
            BridgeStateStore.log("Service: waiting for Bluetooth / target device")
            refreshNotification(force = true)
        }

        tickerJob = serviceScope.launch {
            while (isActive && bridgeActive) {
                val now = SystemClock.elapsedRealtime()
                val bpm = lastBpm
                val fresh = bpm != null && (now - lastSampleElapsedMs) <= staleTimeoutMs

                if (fresh && (now - lastSentElapsedMs) >= KEEPALIVE_INTERVAL_MS) {
                    lastSentElapsedMs = now
                    val payload = HeartRateParser.encode8Bit(bpm, reportContactDetected)
                    broadcastServer?.broadcastHeartRate(payload)
                }

                val currentSourceState = BridgeStateStore.state.value.sourceState
                if (currentSourceState == SourceConnectionState.STREAMING) {
                    val lastActivity = maxOf(lastSampleElapsedMs, streamingStartedElapsedMs)
                    val watchdogMs = maxOf(staleTimeoutMs * 3, WATCHDOG_MIN_MS)
                    if (lastActivity > 0L && (now - lastActivity) > watchdogMs) {
                        streamingStartedElapsedMs = now
                        sourceClient?.forceReconnect("watchdog silence >${watchdogMs / 1000}s")
                    }
                } else if (currentSourceState == SourceConnectionState.CONNECTED) {
                    val since = connectedStartedElapsedMs
                    if (since > 0L && (now - since) > CONNECT_WATCHDOG_MS) {
                        connectedStartedElapsedMs = now
                        sourceClient?.forceReconnect("connect timeout >${CONNECT_WATCHDOG_MS / 1000}s")
                    }
                }

                val before = BridgeStateStore.state.value
                // Recomputed inside update(): onHeartRate may land on a binder thread between the read and the write.
                // StateFlow drops equal values, so an unchanged state emits nothing.
                BridgeStateStore.update {
                    val tickNow = SystemClock.elapsedRealtime()
                    it.copy(isSampleFresh = isFresh(tickNow), silence = computeSilence(tickNow))
                }
                if (before.isSampleFresh != BridgeStateStore.state.value.isSampleFresh) refreshNotification(force = true)
                delay(250L)
            }
        }
    }

    private fun isFresh(now: Long): Boolean =
        lastBpm != null && (now - lastSampleElapsedMs) <= staleTimeoutMs

    private fun computeSilence(now: Long): SilenceState {
        val subscribedAt = firstSubscribedElapsedMs
        return when {
            subscribedAt == 0L || isFresh(now) -> SilenceState.NONE
            !hasSampleThisSession ->
                if (now - subscribedAt >= SILENCE_HINT_MS) SilenceState.SILENT_INITIAL else SilenceState.WAITING_FIRST_DATA
            now - maxOf(lastSampleElapsedMs, subscribedAt) >= staleTimeoutMs -> SilenceState.SIGNAL_LOST
            else -> SilenceState.NONE
        }
    }

    @SuppressLint("MissingPermission")
    private fun startBleStack(preferredName: String?, preferredAddress: String?): Boolean {
        stopBleStack()

        val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
        if (btManager == null || adapter == null || !adapter.isEnabled) {
            BridgeStateStore.log("Service: Bluetooth is disabled or unavailable")
            return false
        }

        val bonded = try {
            HrSourceClient.findBondedCandidates(adapter)
        } catch (e: SecurityException) {
            BridgeStateStore.log("Service: missing Bluetooth permission (${e.message})")
            return false
        }
        val target = bonded.firstOrNull { !preferredName.isNullOrBlank() && it.name == preferredName }
            ?: bonded.firstOrNull { !preferredAddress.isNullOrBlank() && it.address == preferredAddress }
            ?: preferredAddress?.takeIf { BluetoothAdapter.checkBluetoothAddress(it) }?.let {
                adapter.getRemoteDevice(it)
            }
            ?: bonded.firstOrNull { GoogleHealth.managesSource(it.name) }

        if (target == null) {
            BridgeStateStore.log("Service: target HR source device not found")
            BridgeStateStore.update { it.copy(sourceName = "") }
            return false
        }

        lastBpm = null
        lastSampleElapsedMs = 0L
        lastSentElapsedMs = 0L
        streamingStartedElapsedMs = 0L
        connectedStartedElapsedMs = 0L

        val displayName = target.name ?: preferredName?.takeIf { it.isNotBlank() } ?: target.address
        BridgeStateStore.update {
            it.copy(
                isRunning = true,
                bluetoothEnabled = true,
                sourceName = displayName,
                sourceState = SourceConnectionState.CONNECTING,
                currentBpm = null,
                isSampleFresh = false,
                silence = SilenceState.NONE,
                staleTimeoutSec = (staleTimeoutMs / 1000L).toInt(),
                reportContactDetected = reportContactDetected,
            )
        }

        // Server and client callbacks arrive on binder threads and may outlive their instance
        // after Stop or a Bluetooth restart; drop those from a replaced instance.
        lateinit var server: HrBroadcastServer
        server = HrBroadcastServer(
            context = this,
            bluetoothManager = btManager,
            adapter = adapter,
            onSubscribersChanged = { count, names ->
                if (!bridgeActive || broadcastServer !== server) return@HrBroadcastServer
                BridgeStateStore.update { it.copy(subscriberCount = count, subscriberNames = names) }
                refreshNotification(force = true)
            },
            onAdvertisingChanged = { advertising ->
                if (!bridgeActive || broadcastServer !== server) return@HrBroadcastServer
                BridgeStateStore.update { it.copy(isAdvertising = advertising) }
                refreshNotification(force = true)
            },
            onLog = { BridgeStateStore.log(it) },
        )
        broadcastServer = server
        if (!server.start()) {
            BridgeStateStore.log("Service: broadcast server failed to start; receivers cannot connect")
        }

        lateinit var client: HrSourceClient
        client = HrSourceClient(
            context = this,
            onStateChanged = { state ->
                if (!bridgeActive || sourceClient !== client) return@HrSourceClient
                val now = SystemClock.elapsedRealtime()
                when (state) {
                    SourceConnectionState.STREAMING -> {
                        streamingStartedElapsedMs = now
                        connectedStartedElapsedMs = 0L
                        if (firstSubscribedElapsedMs == 0L) firstSubscribedElapsedMs = now
                    }
                    SourceConnectionState.CONNECTED -> {
                        if (connectedStartedElapsedMs == 0L) connectedStartedElapsedMs = now
                    }
                    SourceConnectionState.CONNECTING,
                    SourceConnectionState.DISCONNECTED,
                    -> {
                        connectedStartedElapsedMs = 0L
                    }
                }
                BridgeStateStore.update { it.copy(sourceState = state, silence = computeSilence(now)) }
                refreshNotification(force = true)
            },
            onHeartRate = { sample ->
                if (!bridgeActive || sourceClient !== client) return@HrSourceClient
                if (sample.contactSupported && !sample.contactDetected) return@HrSourceClient
                val now = SystemClock.elapsedRealtime()
                lastBpm = sample.bpm
                lastSampleElapsedMs = now
                lastSentElapsedMs = now
                val payload = HeartRateParser.encode8Bit(sample.bpm, reportContactDetected)
                broadcastServer?.broadcastHeartRate(payload)
                if (!hasSampleThisSession) {
                    hasSampleThisSession = true
                    BridgeStateStore.log("Source: first heart rate sample (${sample.bpm} bpm)")
                }
                BridgeStateStore.update {
                    it.copy(
                        currentBpm = sample.bpm,
                        isSampleFresh = true,
                        silence = SilenceState.NONE,
                    )
                }
                refreshNotification(force = false)
            },
            onLog = { BridgeStateStore.log(it) },
        )
        sourceClient = client
        client.start(target)

        BridgeStateStore.log("Service: bridge active ($displayName)")
        return true
    }

    private fun stopBleStack() {
        val client = sourceClient
        sourceClient = null
        client?.stop()

        val server = broadcastServer
        broadcastServer = null
        server?.stop()

        lastBpm = null
        lastSampleElapsedMs = 0L
        lastSentElapsedMs = 0L
        streamingStartedElapsedMs = 0L
        connectedStartedElapsedMs = 0L
        firstSubscribedElapsedMs = 0L

        BridgeStateStore.update {
            it.copy(
                sourceState = SourceConnectionState.DISCONNECTED,
                currentBpm = null,
                isSampleFresh = false,
                silence = SilenceState.NONE,
                isAdvertising = false,
                subscriberCount = 0,
                subscriberNames = emptyList(),
            )
        }
    }

    private fun stopBridge() {
        val wasActive = bridgeActive
        bridgeActive = false
        unregisterBluetoothReceiver()

        tickerJob?.cancel()
        tickerJob = null

        stopBleStack()
        releaseWakeLock()

        BridgeStateStore.update {
            it.copy(
                isRunning = false,
                sourceState = SourceConnectionState.DISCONNECTED,
                currentBpm = null,
                isSampleFresh = false,
                silence = SilenceState.NONE,
                lastStoppedElapsedMs = if (wasActive) SystemClock.elapsedRealtime() else it.lastStoppedElapsedMs,
                isAdvertising = false,
                subscriberCount = 0,
                subscriberNames = emptyList(),
            )
        }
    }

    private fun registerBluetoothReceiver() {
        if (btReceiverRegistered) return
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        ContextCompat.registerReceiver(
            this,
            bluetoothStateReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        btReceiverRegistered = true
    }

    private fun unregisterBluetoothReceiver() {
        if (!btReceiverRegistered) return
        try {
            unregisterReceiver(bluetoothStateReceiver)
        } catch (_: Throwable) {
        }
        btReceiverRegistered = false
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HrBridge::BleRelayWakeLock").apply {
            setReferenceCounted(false)
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    private fun refreshNotification(force: Boolean = false) {
        if (!bridgeActive) return
        val now = SystemClock.elapsedRealtime()
        if (!force && (now - lastNotificationUpdateMs) < NOTIFICATION_THROTTLE_MS) return
        lastNotificationUpdateMs = now

        val state = BridgeStateStore.state.value
        val bpmText = if (state.isSampleFresh && state.currentBpm != null) {
            "${state.currentBpm} bpm"
        } else {
            "-- bpm"
        }
        val relayText = if (state.subscriberCount > 0) {
            "Receiver: connected (${state.subscriberCount})"
        } else if (state.isAdvertising) {
            "Receiver: waiting"
        } else {
            "Receiver: idle"
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification("$bpmText • $relayText"))
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, HrBridgeService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentTitle("HR Bridge")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Heart Rate Bridge",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Live BLE heart rate relay status"
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        stopBridge()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.hrbridge.START"
        const val ACTION_STOP = "com.hrbridge.STOP"
        const val ACTION_UPDATE_CONFIG = "com.hrbridge.UPDATE_CONFIG"

        const val EXTRA_DEVICE_NAME = "device_name"
        const val EXTRA_DEVICE_ADDRESS = "device_address"
        const val EXTRA_STALE_TIMEOUT_SEC = "stale_timeout_sec"
        const val EXTRA_REPORT_CONTACT = "report_contact"

        private const val CHANNEL_ID = "hr_bridge_channel"
        private const val NOTIFICATION_ID = 1001
        private const val KEEPALIVE_INTERVAL_MS = 1000L
        private const val NOTIFICATION_THROTTLE_MS = 2500L
        private const val WATCHDOG_MIN_MS = 45_000L
        private const val CONNECT_WATCHDOG_MS = 30_000L
        const val SILENCE_HINT_MS = 10_000L
    }
}
