package com.hrbridge

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Resources
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelUuid
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.hrbridge.ble.BleUuids
import com.hrbridge.ble.HrSourceClient
import com.hrbridge.ble.SourceConnectionState
import com.hrbridge.service.BridgeState
import com.hrbridge.service.BridgeStateStore
import com.hrbridge.service.HrBridgeService
import com.hrbridge.service.SilenceState
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Labels of the Google Health menu item, taken from Google Health 5.13.1 resources.
// Google Health follows the system language, not this app's.
private const val SHARE_HR_LABEL_EN = "Share heart rate"
private const val SHARE_HR_LABEL_RU = "Настройка доступа к данным о пульсе"

/** Lets the previous GATT client finish its 0x0000 CCCD write before a new one subscribes. */
private const val RESTART_COOLDOWN_MS = HrSourceClient.CLOSE_GUARD_MS + 50L

/** How long Start stays disabled while waiting for the service to report isRunning. */
private const val START_PENDING_TIMEOUT_MS = 2_000L

/** A receiver that has not subscribed by then is likely blocked, not still searching. */
private const val RECEIVER_HINT_DELAY_MS = 30_000L

@Composable
private fun statusOkColor(): Color = if (isSystemInDarkTheme()) Color(0xFF66D18A) else Color(0xFF1B7F3A)

@Composable
private fun statusWaitColor(): Color = if (isSystemInDarkTheme()) Color(0xFFF2B84B) else Color(0xFFB26A00)

private enum class SourceGroup { BONDED, LAST_USED, SCANNED, OTHER_PAIRED }

private data class SourceDeviceItem(
    val name: String,
    val address: String,
    val group: SourceGroup,
    val rssi: Int? = null,
)

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = colorScheme) {
                HrBridgeScreen()
            }
        }
    }
}

private val blePermissions = arrayOf(
    Manifest.permission.BLUETOOTH_SCAN,
    Manifest.permission.BLUETOOTH_CONNECT,
    Manifest.permission.BLUETOOTH_ADVERTISE,
)

private fun requestedPermissions(): Array<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        blePermissions + Manifest.permission.POST_NOTIFICATIONS
    } else {
        blePermissions
    }

private fun hasAllBlePermissions(context: Context): Boolean =
    blePermissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

private fun bluetoothAdapter(context: Context): BluetoothAdapter? =
    (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

private fun isBatteryOptimized(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
    return !pm.isIgnoringBatteryOptimizations(context.packageName)
}

private fun shareHeartRateLabel(): String =
    if (Resources.getSystem().configuration.locales[0].language == "ru") SHARE_HR_LABEL_RU else SHARE_HR_LABEL_EN

/** Settings screens and other apps can be missing on vendor builds or uninstalled while we run. */
private fun safeStartActivity(context: Context, intent: Intent) {
    runCatching { context.startActivity(intent) }
        .onFailure { BridgeStateStore.log("UI: cannot open ${intent.action ?: intent.`package`}: ${it.javaClass.simpleName}") }
}

private fun appSettingsIntent(context: Context): Intent =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
        data = Uri.fromParts("package", context.packageName, null)
    }

@SuppressLint("MissingPermission")
@Composable
private fun HrBridgeScreen() {
    val context = LocalContext.current
    val state by BridgeStateStore.state.collectAsState()
    val prefs = remember { context.getSharedPreferences("hr_bridge_prefs", Context.MODE_PRIVATE) }
    val uiScope = rememberCoroutineScope()

    var hasPermissions by remember { mutableStateOf(hasAllBlePermissions(context)) }
    var permissionsBlocked by rememberSaveable { mutableStateOf(false) }
    var bluetoothOn by remember { mutableStateOf(bluetoothAdapter(context)?.isEnabled == true) }
    var batteryOptimized by remember { mutableStateOf(isBatteryOptimized(context)) }
    var googleHealthIntent by remember {
        mutableStateOf(context.packageManager.getLaunchIntentForPackage(GoogleHealth.PACKAGE))
    }

    var bondedItems by remember { mutableStateOf<List<SourceDeviceItem>>(emptyList()) }
    var bondedLoaded by remember { mutableStateOf(false) }
    var scannedItems by remember { mutableStateOf<Map<String, SourceDeviceItem>>(emptyMap()) }
    var isScanning by remember { mutableStateOf(false) }
    var scanFinished by remember { mutableStateOf(false) }
    var scanStopJob by remember { mutableStateOf<Job?>(null) }

    var selectedName by remember { mutableStateOf(prefs.getString("source_name", "") ?: "") }
    var selectedAddress by remember { mutableStateOf(prefs.getString("source_address", "") ?: "") }
    var staleTimeoutSec by remember { mutableIntStateOf(prefs.getInt("stale_timeout_sec", 15)) }
    var reportContact by remember { mutableStateOf(prefs.getBoolean("report_contact", true)) }

    var sourcesExpanded by rememberSaveable { mutableStateOf(false) }
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }
    var logExpanded by rememberSaveable { mutableStateOf(false) }
    var restartCooldown by remember { mutableStateOf(false) }
    var startPending by remember { mutableStateOf(false) }

    val scanCallback = remember {
        object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val addr = dev.address ?: return
                val name = dev.name ?: result.scanRecord?.deviceName ?: addr
                val old = scannedItems[addr]
                // LOW_LATENCY delivers several packets per second per device; only recompose on visible changes.
                if (old != null && old.name == name && abs((old.rssi ?: 0) - result.rssi) < 5) return
                scannedItems = scannedItems + (addr to SourceDeviceItem(name, addr, SourceGroup.SCANNED, result.rssi))
            }

            override fun onScanFailed(errorCode: Int) {
                BridgeStateStore.log("Scanner: failed code=$errorCode")
                scanStopJob?.cancel()
                scanStopJob = null
                isScanning = false
            }
        }
    }

    fun stopScan() {
        scanStopJob?.cancel()
        scanStopJob = null
        if (isScanning) {
            try {
                bluetoothAdapter(context)?.bluetoothLeScanner?.stopScan(scanCallback)
            } catch (_: Throwable) {
            }
            isScanning = false
        }
    }

    fun startScan() {
        if (!hasAllBlePermissions(context)) return
        stopScan()
        val scanner = bluetoothAdapter(context)?.bluetoothLeScanner ?: return
        scannedItems = emptyMap()
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(BleUuids.HEART_RATE_SERVICE))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            scanner.startScan(listOf(filter), settings, scanCallback)
            isScanning = true
            scanFinished = false
            BridgeStateStore.log("Scanner: scanning BLE 0x180D for 8s...")
            scanStopJob = uiScope.launch {
                delay(8_000L)
                stopScan()
                scanFinished = true
                BridgeStateStore.log("Scanner: scan finished (${scannedItems.size} found)")
            }
        } catch (e: Throwable) {
            BridgeStateStore.log("Scanner: failed (${e.message})")
            isScanning = false
        }
    }

    fun select(item: SourceDeviceItem) {
        selectedName = item.name
        selectedAddress = item.address
        prefs.edit()
            .putString("source_name", item.name)
            .putString("source_address", item.address)
            .apply()
    }

    fun refreshBonded() {
        if (!hasAllBlePermissions(context)) return
        val adapter = bluetoothAdapter(context) ?: return
        val list = HrSourceClient.findBondedCandidates(adapter).map { dev ->
            SourceDeviceItem(
                name = dev.name ?: dev.address,
                address = dev.address,
                group = if (HrSourceClient.isLikelyAudio(dev)) SourceGroup.OTHER_PAIRED else SourceGroup.BONDED,
            )
        }
        bondedItems = list
        bondedLoaded = true
        if (selectedName.isBlank() && selectedAddress.isBlank()) {
            list.firstOrNull { it.group == SourceGroup.BONDED && GoogleHealth.managesSource(it.name) }
                ?.let { select(it) }
        }
    }

    fun sendConfigUpdate() {
        if (!state.isRunning) return
        context.startService(
            Intent(context, HrBridgeService::class.java).apply {
                action = HrBridgeService.ACTION_UPDATE_CONFIG
                putExtra(HrBridgeService.EXTRA_STALE_TIMEOUT_SEC, staleTimeoutSec)
                putExtra(HrBridgeService.EXTRA_REPORT_CONTACT, reportContact)
            },
        )
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        hasPermissions = hasAllBlePermissions(context)
        if (hasPermissions) {
            permissionsBlocked = false
            refreshBonded()
        } else {
            val activity = context as? Activity
            permissionsBlocked = activity != null && blePermissions.any {
                ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED &&
                    !activity.shouldShowRequestPermissionRationale(it)
            }
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    hasPermissions = hasAllBlePermissions(context)
                    if (hasPermissions) permissionsBlocked = false
                    bluetoothOn = bluetoothAdapter(context)?.isEnabled == true
                    batteryOptimized = isBatteryOptimized(context)
                    googleHealthIntent = context.packageManager.getLaunchIntentForPackage(GoogleHealth.PACKAGE)
                    refreshBonded()
                }
                Lifecycle.Event.ON_STOP -> stopScan()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            stopScan()
        }
    }

    DisposableEffect(Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val btState = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                bluetoothOn = btState == BluetoothAdapter.STATE_ON
                if (!bluetoothOn) stopScan() else refreshBonded()
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        onDispose { context.unregisterReceiver(receiver) }
    }

    // Covers Stop from the notification too: the service records when it stopped.
    LaunchedEffect(state.lastStoppedElapsedMs) {
        val remaining = state.lastStoppedElapsedMs + RESTART_COOLDOWN_MS - SystemClock.elapsedRealtime()
        if (state.lastStoppedElapsedMs > 0L && remaining > 0L) {
            restartCooldown = true
            delay(remaining)
        }
        restartCooldown = false
    }

    // Heart rate is flowing and we advertise, yet nothing subscribes: typical when the watch is already
    // linked to this phone through its own app and refuses a second connection.
    val receiverMissing = state.isRunning && state.bluetoothEnabled && state.isSampleFresh &&
        state.isAdvertising && state.subscriberCount == 0
    var receiverHintVisible by remember { mutableStateOf(false) }
    LaunchedEffect(receiverMissing) {
        receiverHintVisible = false
        if (receiverMissing) {
            delay(RECEIVER_HINT_DELAY_MS)
            receiverHintVisible = true
        }
    }

    LaunchedEffect(startPending, state.isRunning) {
        if (startPending && !state.isRunning) {
            delay(START_PENDING_TIMEOUT_MS)
        }
        startPending = false
    }

    val sourceItems = remember(bondedItems, scannedItems, selectedName, selectedAddress) {
        val bondedAddresses = bondedItems.mapTo(HashSet()) { it.address }
        val known = bondedAddresses + scannedItems.keys
        val lastUsed = if (selectedAddress.isNotBlank() && selectedAddress !in known &&
            bondedItems.none { it.name == selectedName }
        ) {
            listOf(SourceDeviceItem(selectedName.ifBlank { selectedAddress }, selectedAddress, SourceGroup.LAST_USED))
        } else {
            emptyList()
        }
        val scanned = scannedItems.values
            .filter { it.address !in bondedAddresses }
            .sortedByDescending { it.rssi ?: Int.MIN_VALUE }
        bondedItems.filter { it.group == SourceGroup.BONDED } + lastUsed + scanned +
            bondedItems.filter { it.group == SourceGroup.OTHER_PAIRED }
    }
    val hasSelection = selectedName.isNotBlank() || selectedAddress.isNotBlank()

    LaunchedEffect(hasPermissions, bluetoothOn, bondedLoaded, sourceItems.isEmpty(), state.isRunning) {
        if (hasPermissions && bluetoothOn && bondedLoaded && !state.isRunning && sourceItems.isEmpty()) {
            sourcesExpanded = true
        }
    }

    val running = state.isRunning
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        bottomBar = {
            if (hasPermissions) {
                // Pinned so the main action stays under the finger whatever the content above does.
                Column(
                    Modifier
                        .background(MaterialTheme.colorScheme.background)
                        .navigationBarsPadding(),
                ) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Button(
                        onClick = {
                            stopScan()
                            sourcesExpanded = false
                            if (running) {
                                context.startService(
                                    Intent(context, HrBridgeService::class.java).apply { action = HrBridgeService.ACTION_STOP },
                                )
                            } else {
                                startPending = true
                                val startIntent = Intent(context, HrBridgeService::class.java).apply {
                                    action = HrBridgeService.ACTION_START
                                    putExtra(HrBridgeService.EXTRA_DEVICE_NAME, selectedName)
                                    putExtra(HrBridgeService.EXTRA_DEVICE_ADDRESS, selectedAddress)
                                    putExtra(HrBridgeService.EXTRA_STALE_TIMEOUT_SEC, staleTimeoutSec)
                                    putExtra(HrBridgeService.EXTRA_REPORT_CONTACT, reportContact)
                                }
                                runCatching {
                                    ContextCompat.startForegroundService(context, startIntent)
                                }.onFailure { e ->
                                    startPending = false
                                    BridgeStateStore.log("UI: startForegroundService failed: ${e.javaClass.simpleName}: ${e.message}")
                                }
                            }
                        },
                        enabled = running || (bluetoothOn && hasSelection && !restartCooldown && !startPending),
                        modifier = Modifier
                            .padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 16.dp)
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                        colors = if (running) {
                            ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                        } else {
                            ButtonDefaults.buttonColors()
                        },
                    ) {
                        Text(if (running) "Stop Bridge" else "Start Bridge")
                    }
                }
            }
        },
    ) { innerPadding ->
        if (!hasPermissions) {
            PermissionsSection(
                blocked = permissionsBlocked,
                onRequest = { permLauncher.launch(requestedPermissions()) },
                onOpenSettings = { safeStartActivity(context, appSettingsIntent(context)) },
                modifier = Modifier.padding(innerPadding),
            )
            return@Scaffold
        }

        // The same skeleton in every state (BPM, then the Source/Receiver card) so Start/Stop only
        // changes texts and status dots, not the layout.
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            BpmHero(state.currentBpm?.takeIf { running && state.isSampleFresh })

            StatusCard {
                if (running) {
                    StatusRow(sourceStatus(state))
                } else {
                    StatusRow(
                        color = MaterialTheme.colorScheme.outline,
                        title = selectedName.ifBlank { selectedAddress }.ifBlank { "Select a sensor" },
                        modifier = Modifier.clickable(enabled = bluetoothOn) { sourcesExpanded = !sourcesExpanded },
                    ) { ChangeLabel(expanded = sourcesExpanded, enabled = bluetoothOn) }
                    if (sourcesExpanded && bluetoothOn) {
                        SourceList(
                            selectedName = selectedName,
                            selectedAddress = selectedAddress,
                            items = sourceItems,
                            isScanning = isScanning,
                            nothingNewFound = scanFinished && sourceItems.none { it.group == SourceGroup.SCANNED },
                            onSelect = {
                                select(it)
                                stopScan()
                                sourcesExpanded = false
                            },
                            onScan = { if (isScanning) stopScan() else startScan() },
                        )
                    }
                }
                StatusRow(
                    if (running) {
                        receiverStatus(state)
                    } else {
                        StatusLine(MaterialTheme.colorScheme.outline, "Receiver", "Starts with the bridge")
                    },
                )
            }

            HeartRateHint(
                visible = running && shouldShowHint(state),
                needsGoogleHealth = GoogleHealth.managesSource(state.sourceName),
                openGoogleHealth = googleHealthIntent?.let { intent -> { safeStartActivity(context, intent) } },
            )

            ReceiverHint(visible = receiverHintVisible && receiverMissing)

            if (!running && !bluetoothOn) {
                BluetoothOffCard(onOpenSettings = {
                    safeStartActivity(context, Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                })
            }

            Column {
                HorizontalDivider()
                ExpandableHeader("Advanced", advancedExpanded) { advancedExpanded = !advancedExpanded }
                if (advancedExpanded) {
                    AdvancedSettings(
                        staleTimeoutSec = staleTimeoutSec,
                        reportContact = reportContact,
                        batteryOptimized = batteryOptimized,
                        onOpenBatterySettings = { safeStartActivity(context, appSettingsIntent(context)) },
                        onTimeout = { sec ->
                            staleTimeoutSec = sec
                            prefs.edit().putInt("stale_timeout_sec", sec).apply()
                            sendConfigUpdate()
                        },
                        onReportContact = { checked ->
                            reportContact = checked
                            prefs.edit().putBoolean("report_contact", checked).apply()
                            sendConfigUpdate()
                        },
                    )
                }
                HorizontalDivider()
                ExpandableHeader("Log", logExpanded) { logExpanded = !logExpanded }
                if (logExpanded) LogSection(state.logs)
            }
        }
    }
}

@Composable
private fun PermissionsSection(
    blocked: Boolean,
    onRequest: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
    ) {
        Icon(
            painterResource(R.drawable.ic_bluetooth),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(40.dp),
        )
        Text("Bluetooth access needed", style = MaterialTheme.typography.headlineSmall)
        Text(
            text = if (blocked) {
                "Bluetooth permissions were denied. Allow \"Nearby devices\" in the app settings to continue."
            } else {
                "HR Bridge reads heart rate from a Bluetooth sensor and relays it to your watch, bike trainer or app. " +
                    "It shows a notification while the bridge is running."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(
            onClick = if (blocked) onOpenSettings else onRequest,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
        ) {
            Text(if (blocked) "Open app settings" else "Grant permissions")
        }
    }
}

@Composable
private fun BluetoothOffCard(onOpenSettings: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(start = 16.dp, top = 16.dp, end = 8.dp, bottom = 4.dp)) {
            Text(
                "Bluetooth is off. Turn it on to choose a sensor and start the bridge.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(end = 8.dp),
            )
            TextButton(onClick = onOpenSettings, modifier = Modifier.align(Alignment.End)) {
                Text("Bluetooth settings")
            }
        }
    }
}

/** One- to three-line row in the M3 list layout: optional leading/trailing slots, 56 dp minimum height. */
@Composable
private fun ItemRow(
    headline: String,
    modifier: Modifier = Modifier,
    overline: String? = null,
    supporting: String? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        leading?.invoke()
        Column(Modifier.weight(1f)) {
            if (overline != null) {
                Text(overline, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(headline, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (supporting != null) {
                Text(supporting, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        trailing?.invoke()
    }
}

@Composable
private fun ChangeLabel(expanded: Boolean, enabled: Boolean) {
    val color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(if (expanded) "Done" else "Change", style = MaterialTheme.typography.labelLarge, color = color)
        Icon(
            painterResource(if (expanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more),
            contentDescription = null,
            tint = color,
            modifier = Modifier.size(20.dp),
        )
    }
}

/** Expanded source chooser, rendered inside the status card under the source row. */
@Composable
private fun SourceList(
    selectedName: String,
    selectedAddress: String,
    items: List<SourceDeviceItem>,
    isScanning: Boolean,
    nothingNewFound: Boolean,
    onSelect: (SourceDeviceItem) -> Unit,
    onScan: () -> Unit,
) {
    HorizontalDivider()
    // Name matching is a fallback for bonded devices whose address rotates (RPA); use it only
    // when no row matches the saved address, so at most one row is selected.
    val addressMatched = items.any { it.address == selectedAddress }
    val nameMatch = if (addressMatched || selectedName.isBlank()) {
        null
    } else {
        items.firstOrNull { it.group == SourceGroup.BONDED && it.name == selectedName }
    }
    var previousGroup: SourceGroup? = null
    items.forEach { item ->
        if (item.group == SourceGroup.OTHER_PAIRED && previousGroup != SourceGroup.OTHER_PAIRED) {
            Text(
                "Other paired devices",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp),
            )
        }
        previousGroup = item.group
        val selected = if (addressMatched) item.address == selectedAddress else item === nameMatch
        ItemRow(
            headline = item.name,
            supporting = when (item.group) {
                SourceGroup.SCANNED -> "Nearby · ${item.rssi ?: "?"} dBm"
                SourceGroup.LAST_USED -> "Last used"
                else -> null
            },
            modifier = Modifier.selectable(selected = selected, role = Role.RadioButton) { onSelect(item) },
            leading = { RadioButton(selected = selected, onClick = null) },
        )
    }
    HorizontalDivider()
    if (isScanning) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    ItemRow(
        headline = if (isScanning) "Searching nearby sensors…" else "Search nearby sensors",
        supporting = when {
            isScanning -> "Tap to stop"
            nothingNewFound -> "No new sensors found"
            else -> null
        },
        modifier = Modifier.clickable(onClick = onScan),
        leading = { Icon(painterResource(R.drawable.ic_search), null) },
    )
    HorizontalDivider()
}

private data class StatusLine(val color: Color, val title: String, val status: String)

@Composable
private fun sourceStatus(state: BridgeState): StatusLine {
    val title = state.sourceName.ifBlank { "Source" }
    val error = MaterialTheme.colorScheme.error
    return when {
        !state.bluetoothEnabled -> StatusLine(MaterialTheme.colorScheme.outline, title, "Bluetooth is off")
        state.sourceName.isBlank() -> StatusLine(error, title, "Not found")
        state.sourceState != SourceConnectionState.STREAMING -> StatusLine(statusWaitColor(), title, "Connecting…")
        state.isSampleFresh -> StatusLine(statusOkColor(), title, "Streaming")
        state.silence == SilenceState.SIGNAL_LOST -> StatusLine(error, title, "No signal")
        else -> StatusLine(statusWaitColor(), title, "Waiting for data")
    }
}

@Composable
private fun receiverStatus(state: BridgeState): StatusLine = when {
    !state.bluetoothEnabled -> StatusLine(MaterialTheme.colorScheme.outline, "Receiver", "Bluetooth is off")
    state.subscriberCount > 0 -> StatusLine(
        statusOkColor(),
        state.subscriberNames.joinToString().ifBlank { "Receiver" },
        "Connected",
    )
    state.isAdvertising -> StatusLine(statusWaitColor(), "Receiver", "Waiting to connect")
    else -> StatusLine(MaterialTheme.colorScheme.outline, "Receiver", "Not broadcasting")
}

@Composable
private fun BpmHero(bpm: Int?) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = bpm?.toString() ?: "--",
            fontSize = 72.sp,
            lineHeight = 80.sp,
            color = if (bpm != null) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text("bpm", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun StatusCard(content: @Composable ColumnScope.() -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = 4.dp), content = content)
    }
}

@Composable
private fun StatusRow(line: StatusLine) {
    StatusRow(color = line.color, title = line.title) {
        Text(
            line.status,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            softWrap = false,
        )
    }
}

@Composable
private fun StatusRow(
    color: Color,
    title: String,
    modifier: Modifier = Modifier,
    trailing: @Composable () -> Unit,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .semantics(mergeDescendants = true) {}
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier
                .size(10.dp)
                .background(color, CircleShape),
        )
        Text(
            title,
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        trailing()
    }
}

/** Google Health sources usually need it right away; other sensors get a grace period first. */
private fun shouldShowHint(state: BridgeState): Boolean {
    if (!state.bluetoothEnabled) return false
    return if (GoogleHealth.managesSource(state.sourceName)) {
        state.silence != SilenceState.NONE
    } else {
        state.silence == SilenceState.SILENT_INITIAL || state.silence == SilenceState.SIGNAL_LOST
    }
}

@Composable
private fun ColumnScope.ReceiverHint(visible: Boolean) {
    AnimatedVisibility(visible = visible) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            ),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Receiver not connecting?", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                Text(
                    "A watch that is also connected to this phone through its own app may refuse a second " +
                        "connection. Turn off the watch's phone connection, then it can pick up the bridge.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun ColumnScope.HeartRateHint(visible: Boolean, needsGoogleHealth: Boolean, openGoogleHealth: (() -> Unit)?) {
    AnimatedVisibility(visible = visible) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            ),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (needsGoogleHealth) {
                    Text(
                        "Turn on heart rate sharing",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        "In Google Health, tap your band, then \"${shareHeartRateLabel()}\". " +
                            "Data starts in a few seconds — then you can switch back.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (openGoogleHealth != null) {
                        Button(onClick = openGoogleHealth, modifier = Modifier.padding(top = 4.dp)) {
                            Icon(
                                painterResource(R.drawable.ic_open_in_new),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Text("Open Google Health", modifier = Modifier.padding(start = 8.dp))
                        }
                    } else {
                        Text("Google Health is not installed.", style = MaterialTheme.typography.bodyMedium)
                    }
                } else {
                    Text(
                        "No heart rate from the sensor",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text("Make sure the sensor is worn and switched on.", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun ExpandableHeader(title: String, expanded: Boolean, onToggle: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(onClick = onToggle)
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
            .padding(end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Icon(
            painterResource(if (expanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more),
            contentDescription = if (expanded) "Collapse" else "Expand",
        )
    }
}

@Composable
private fun AdvancedSettings(
    staleTimeoutSec: Int,
    reportContact: Boolean,
    batteryOptimized: Boolean,
    onOpenBatterySettings: () -> Unit,
    onTimeout: (Int) -> Unit,
    onReportContact: (Boolean) -> Unit,
) {
    Column(Modifier.padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            "Stop relaying after no data for",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(5, 15, 30).forEach { sec ->
                FilterChip(
                    selected = staleTimeoutSec == sec,
                    onClick = { onTimeout(sec) },
                    label = { Text("$sec s") },
                )
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .toggleable(value = reportContact, role = Role.Switch, onValueChange = onReportContact),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Report sensor contact", style = MaterialTheme.typography.bodyLarge)
                Text(
                    "Flag 0x06 in relayed packets",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = reportContact, onCheckedChange = null)
        }
        if (batteryOptimized) {
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Battery optimization is on", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Turn it off if the bridge stops with the screen off",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = onOpenBatterySettings) { Text("Settings") }
            }
        }
    }
}

/** Separate composable so 1 Hz heart-rate updates skip it while the log list is unchanged. */
@Composable
private fun LogSection(logs: List<String>) {
    val text = remember(logs) { logs.asReversed().joinToString("\n") }
    Text(
        text = text,
        fontSize = 11.sp,
        lineHeight = 16.sp,
        fontFamily = FontFamily.Monospace,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 8.dp),
    )
}
