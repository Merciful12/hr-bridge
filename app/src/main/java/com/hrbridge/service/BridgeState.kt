package com.hrbridge.service

import com.hrbridge.ble.SourceConnectionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.LocalTime
import java.time.format.DateTimeFormatter

data class BridgeState(
    val isRunning: Boolean = false,
    val sourceName: String = "",
    val sourceState: SourceConnectionState = SourceConnectionState.DISCONNECTED,
    val currentBpm: Int? = null,
    val isSampleFresh: Boolean = false,
    val bluetoothEnabled: Boolean = true,
    val silence: SilenceState = SilenceState.NONE,
    /** SystemClock.elapsedRealtime() of the last Stop, from the UI or the notification; 0 if none. */
    val lastStoppedElapsedMs: Long = 0L,
    val isAdvertising: Boolean = false,
    val subscriberCount: Int = 0,
    val subscriberNames: List<String> = emptyList(),
    val staleTimeoutSec: Int = 15,
    val reportContactDetected: Boolean = true,
    val logs: List<String> = emptyList(),
)

/**
 * Why no fresh heart rate is shown. Subscription time is the first CCCD write since the BLE stack started
 * (bridge start or Bluetooth turned back on); watchdog GATT reconnects keep it, so the state does not flicker.
 */
enum class SilenceState {
    /** Not subscribed yet in this BLE stack run, or a fresh sample is available. */
    NONE,

    /** Subscribed, no sample this session yet, for less than HrBridgeService.SILENCE_HINT_MS. */
    WAITING_FIRST_DATA,

    /** Subscribed for at least HrBridgeService.SILENCE_HINT_MS without a single sample this session. */
    SILENT_INITIAL,

    /** Samples arrived earlier this session; none for the stale timeout since the last sample or subscription. */
    SIGNAL_LOST,
}

object BridgeStateStore {
    private const val MAX_LOGS = 40
    private val timeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

    private val _state = MutableStateFlow(BridgeState())
    val state: StateFlow<BridgeState> = _state.asStateFlow()

    fun update(transform: (BridgeState) -> BridgeState) {
        _state.update(transform)
    }

    fun log(message: String) {
        val stamp = LocalTime.now().format(timeFormatter)
        val entry = "$stamp  $message"
        _state.update { current ->
            val updated = (current.logs + entry).takeLast(MAX_LOGS)
            current.copy(logs = updated)
        }
    }
}
