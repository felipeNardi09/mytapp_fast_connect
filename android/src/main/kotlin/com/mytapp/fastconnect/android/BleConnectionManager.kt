package com.mytapp.fastconnect.android

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Handles BLE scanning, optional bonding, connection, MTU negotiation, service discovery, the
 * write queue (with optional acknowledged delivery), notification subscriptions, and auto-reconnect.
 *
 * Ported from the app's `BleManager.kt` with neutral types ([BleDevice], [BleConnectionState]) and
 * the app-specific concerns (singleton, persistence, fixed PIN) made configurable via [BleConfig].
 * Behavior with the default [BleConfig] mirrors the reference app: MTU 512, chunk size = MTU − 3,
 * write queue draining one operation at a time, ≤10 retries with 300 ms backoff, CCCD subscription
 * gated only when the descriptor write is actually submitted (with a [BleConfig.descriptorWriteTimeoutMs]
 * watchdog), bond-before-connect, and auto-reconnect on unexpected drops.
 *
 * This class has no UI and does not request runtime permissions — the host app must hold
 * `BLUETOOTH_SCAN` / `BLUETOOTH_CONNECT` (API 31+) or `ACCESS_FINE_LOCATION` (API 24-30) before
 * calling [startScan] / [connect]. Calls without the required permission are no-ops that log a
 * warning. For coroutine/Flow-based use, wrap this in [BleTransport].
 *
 * The target device typically supports only ONE peripheral link, so the host should keep a single
 * manager instance alive for the process (e.g. one [MyTappFastConnect]) rather than creating a new
 * one per Activity/ViewModel.
 */
public class BleConnectionManager(
    private val context: Context,
    private val config: BleConfig = BleConfig(),
) {
    public companion object {
        private const val TAG = "BleConnectionManager"

        // Priority for the pairing-request receiver. Must be high so this app answers the
        // ordered broadcast before the system pairing UI does.
        private const val PAIRING_RECEIVER_PRIORITY = 999

        // Standard Bluetooth SIG services use the base UUID pattern 0000XXXX-0000-1000-8000-00805f9b34fb.
        // The data channel lives in a vendor-specific service, so we skip these when
        // selecting the writable/notifiable characteristic.
        private val STANDARD_BLE_UUID_REGEX = Regex(
            "^0000[0-9a-f]{4}-0000-1000-8000-00805f9b34fb\$",
            RegexOption.IGNORE_CASE,
        )

        // Client Characteristic Configuration Descriptor — written to enable notifications/indications.
        private const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"
    }

    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(BluetoothManager::class.java)

    public val bluetoothAdapter: BluetoothAdapter?
        get() = bluetoothManager?.adapter

    private val scanner: BluetoothLeScanner?
        get() = bluetoothAdapter?.bluetoothLeScanner

    private var bluetoothGatt: BluetoothGatt? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    // Auto-answers the pairing dialog with the configured fixed PIN. Created only when a PIN is set.
    private val pairingReceiver: PairingReceiver? = config.pairingPin?.let { PairingReceiver(it) }
    private var pairingReceiverRegistered = false

    // A connect() request waiting for an explicit bond (createBond) to finish before the GATT is
    // opened. Captured here so the bond-state receiver can resume the connection.
    @Volatile
    private var pendingBondDevice: BluetoothDevice? = null

    @Volatile
    private var pendingBondAutoConnect = false

    // Tracks bond (pairing) transitions so an explicit createBond() can drive the connect flow:
    // we only open the GATT once the device reaches BOND_BONDED. If bonding fails (BOND_NONE) we
    // connect anyway via on-demand pairing, which also reveals firmware that refuses to bond.
    private val bondStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
            val device: BluetoothDevice? =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                }
            val newState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
            val prevState =
                intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR)
            Log.d(TAG, "bondStateReceiver: ${device?.address} bond $prevState -> $newState")

            val pending = pendingBondDevice ?: return
            if (device?.address != pending.address) return

            when (newState) {
                BluetoothDevice.BOND_BONDED -> {
                    Log.d(TAG, "bondStateReceiver: bonded, proceeding to connect")
                    pendingBondDevice = null
                    proceedConnect(pending, pendingBondAutoConnect)
                }

                BluetoothDevice.BOND_NONE -> {
                    Log.w(TAG, "bondStateReceiver: bonding failed (BOND_NONE), connecting without a persistent bond")
                    pendingBondDevice = null
                    proceedConnect(pending, pendingBondAutoConnect)
                }

                else -> Unit // BOND_BONDING: keep waiting
            }
        }
    }
    private var bondStateReceiverRegistered = false

    @Volatile
    private var writableCharacteristic: BluetoothGattCharacteristic? = null

    // Address of the device the current GATT is connected to (null when disconnected). Used to make
    // connect() idempotent: a freshly-created consumer can re-attach to the live connection instead
    // of tearing it down and opening a competing GATT.
    @Volatile
    private var connectedAddress: String? = null

    // Negotiated ATT MTU. Default is 23 bytes; payload = mtu - 3.
    @Volatile
    private var negotiatedMtu: Int = 23

    // Guards against discoverServices being called twice on the same connection
    // (can happen when requestMtu returns false AND onMtuChanged still fires).
    @Volatile
    private var discoverServicesStarted = false

    // A single queued chunk. onComplete is set only on the LAST chunk of a message and is invoked
    // with the delivery result: true once the write is acknowledged (WRITE_TYPE_DEFAULT) or
    // best-effort submitted (WRITE_TYPE_NO_RESPONSE), false if the write is dropped or the link goes
    // down before it completes. requireAck forces WRITE_TYPE_DEFAULT so an ACK is produced — used for
    // critical commands (e.g. INIT_SERVING) where silent loss is unacceptable.
    private class QueuedWrite(
        val bytes: ByteArray,
        val requireAck: Boolean,
        val onComplete: ((Boolean) -> Unit)?,
    )

    // Write queue — WRITE_TYPE_DEFAULT requires waiting for onCharacteristicWrite before the next
    // write. Messages are enqueued and drained one at a time.
    private val writeQueue = ArrayDeque<QueuedWrite>()

    @Volatile
    private var isWritePending = false

    // The chunk currently awaiting an onCharacteristicWrite ACK (WRITE_TYPE_DEFAULT only), so its
    // onComplete can be resolved when the ACK arrives or the link drops.
    @Volatile
    private var inFlightWrite: QueuedWrite? = null

    // Tracks whether a CCCD descriptor write is in progress. Characteristic writes must wait
    // until this completes, otherwise writeCharacteristic returns false because only one
    // outstanding GATT operation is allowed at a time.
    @Volatile
    private var isDescriptorWritePending = false

    // Force-releases the descriptor-write gate if onDescriptorWrite never arrives, so the write
    // queue can never deadlock waiting on a CCCD write that silently failed to complete.
    private val descriptorWriteWatchdog = Runnable {
        if (isDescriptorWritePending) {
            Log.w(TAG, "descriptorWriteWatchdog: CCCD write did not complete within ${config.descriptorWriteTimeoutMs}ms, force-releasing queue gate")
            isDescriptorWritePending = false
            bluetoothGatt?.let { drainWriteQueue(it) }
        }
    }

    // Maximum number of consecutive retries for a single write before giving up
    private var writeRetryCount = 0
    private val maxWriteRetries = 10

    private var onDeviceFound: ((BleDevice) -> Unit)? = null
    private var onConnectionStateChanged: ((BleConnectionState) -> Unit)? = null
    private var onServicesDiscovered: ((List<BluetoothGattService>) -> Unit)? = null
    private var onScanStopped: (() -> Unit)? = null
    private var onDataReceived: ((String) -> Unit)? = null

    // Last state we emitted, kept so reconnect logic can read it without a Flow dependency.
    @Volatile
    private var currentState: BleConnectionState = BleConnectionState.Disconnected

    // Scope for auto-reconnect. Lives for the whole manager so the connection can be kept alive
    // across consumer recreation.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var reconnectJob: Job? = null

    private var isScanning = false

    /** True once service discovery has selected a writable characteristic. */
    public val isConnected: Boolean
        get() = bluetoothGatt != null && writableCharacteristic != null

    init {
        if (pairingReceiver != null) registerPairingReceiver()
        if (config.bondBeforeConnect) registerBondStateReceiver()
    }

    // Centralizes state emission: remember it (for reconnect checks) and notify the consumer on main.
    private fun emitState(state: BleConnectionState) {
        currentState = state
        mainHandler.post { onConnectionStateChanged?.invoke(state) }
    }

    private fun registerBondStateReceiver() {
        if (bondStateReceiverRegistered) return
        context.registerReceiver(bondStateReceiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
        bondStateReceiverRegistered = true
        Log.d(TAG, "registerBondStateReceiver: registered bond-state receiver")
    }

    private fun unregisterBondStateReceiver() {
        if (!bondStateReceiverRegistered) return
        try {
            context.unregisterReceiver(bondStateReceiver)
            Log.d(TAG, "unregisterBondStateReceiver: unregistered bond-state receiver")
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "unregisterBondStateReceiver: receiver was not registered: ${e.message}")
        }
        bondStateReceiverRegistered = false
    }

    private fun registerPairingReceiver() {
        val receiver = pairingReceiver ?: return
        if (pairingReceiverRegistered) return
        val filter = IntentFilter(BluetoothDevice.ACTION_PAIRING_REQUEST).apply {
            priority = PAIRING_RECEIVER_PRIORITY
        }
        context.registerReceiver(receiver, filter)
        pairingReceiverRegistered = true
        Log.d(TAG, "registerPairingReceiver: registered pairing receiver")
    }

    private fun unregisterPairingReceiver() {
        val receiver = pairingReceiver ?: return
        if (!pairingReceiverRegistered) return
        try {
            context.unregisterReceiver(receiver)
            Log.d(TAG, "unregisterPairingReceiver: unregistered pairing receiver")
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "unregisterPairingReceiver: receiver was not registered: ${e.message}")
        }
        pairingReceiverRegistered = false
    }

    // ScanCallback runs on the main thread by default — no posting needed
    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            val address = device.address ?: return
            Log.d(TAG, "onScanResult: $result")
            onDeviceFound?.invoke(
                BleDevice(
                    name = safeDeviceName(device),
                    address = address,
                    rssi = result.rssi,
                ),
            )
        }

        override fun onScanFailed(errorCode: Int) {
            Log.e(TAG, "onScanFailed: errorCode=$errorCode")
            isScanning = false
            mainHandler.post { onScanStopped?.invoke() }
        }
    }

    // BluetoothGattCallback runs on a Binder thread — must post to main thread before
    // touching any state observed by the UI/consumer
    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            Log.d(TAG, "onConnectionStateChange: status=$status, newState=$newState")
            // Ignore events from a GATT we no longer track. A previous, already-closed connection
            // can still deliver late callbacks; acting on them would tear down the current/fresh
            // connection and kick off a reconnect loop. Close the stray client to free its resources.
            if (gatt !== bluetoothGatt) {
                Log.w(TAG, "onConnectionStateChange: ignoring event from stale GATT (status=$status, newState=$newState)")
                if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    try {
                        gatt.close()
                    } catch (e: SecurityException) {
                        Log.e(TAG, "onConnectionStateChange: SecurityException closing stale GATT: ${e.message}")
                    }
                }
                return
            }
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    Log.d(TAG, "onConnectionStateChange: STATE_CONNECTED, address=${gatt.device.address}")
                    val deviceName = safeDeviceName(gatt.device)
                    val deviceAddress = gatt.device.address
                    connectedAddress = deviceAddress
                    emitState(BleConnectionState.Connected(name = deviceName, address = deviceAddress))
                    // A successful connection cancels any pending reconnect and persists the address
                    // so a future unexpected drop can be recovered automatically.
                    cancelReconnect()
                    setSavedAddress(deviceAddress)
                    // Request a larger MTU before discovering services so that messages longer
                    // than the default 20-byte payload can be sent in a single write.
                    // Service discovery is triggered from onMtuChanged once MTU is negotiated.
                    try {
                        Log.d(TAG, "onConnectionStateChange: requesting MTU=${config.requestedMtu}")
                        val mtuRequested = gatt.requestMtu(config.requestedMtu)
                        if (!mtuRequested) {
                            Log.w(TAG, "onConnectionStateChange: requestMtu returned false, falling back to discoverServices")
                            if (!discoverServicesStarted) {
                                discoverServicesStarted = true
                                gatt.discoverServices()
                            }
                        }
                    } catch (e: SecurityException) {
                        Log.e(TAG, "onConnectionStateChange: SecurityException on requestMtu: ${e.message}")
                        emitState(BleConnectionState.Error("Permission denied requesting MTU: ${e.message}"))
                    }
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    Log.d(TAG, "onConnectionStateChange: STATE_DISCONNECTED, address=${gatt.device.address}")
                    emitState(BleConnectionState.Disconnected)
                    mainHandler.post {
                        closeGatt()
                        // Only reconnects if an address is still saved — an explicit user disconnect
                        // clears it first, so this is a no-op in that case.
                        scheduleReconnectIfNeeded()
                    }
                }

                else -> {
                    Log.w(TAG, "onConnectionStateChange: unexpected state status=$status, newState=$newState")
                    emitState(BleConnectionState.Error("Unexpected state change: status=$status, newState=$newState"))
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            Log.d(TAG, "onMtuChanged: mtu=$mtu status=$status (requested=${config.requestedMtu})")
            if (gatt !== bluetoothGatt) {
                Log.w(TAG, "onMtuChanged: ignoring event from stale GATT")
                return
            }
            if (status == BluetoothGatt.GATT_SUCCESS) {
                negotiatedMtu = mtu
                Log.d(TAG, "onMtuChanged: stored negotiatedMtu=$negotiatedMtu (payload=${mtu - 3} bytes)")
            }
            // Proceed with service discovery regardless of whether the full MTU was granted.
            // The negotiated MTU is still larger than the default 23 bytes in most cases.
            if (discoverServicesStarted) {
                Log.d(TAG, "onMtuChanged: discoverServices already started, skipping duplicate call")
                return
            }
            discoverServicesStarted = true
            try {
                gatt.discoverServices()
            } catch (e: SecurityException) {
                Log.e(TAG, "onMtuChanged: SecurityException on discoverServices: ${e.message}")
                emitState(BleConnectionState.Error("Permission denied discovering services: ${e.message}"))
            }
        }

        // Android 13+ delivers the value directly; older versions read it from characteristic.value
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            val message = value.toString(Charsets.UTF_8)
            Log.d(TAG, "onCharacteristicChanged (API33+): uuid=${characteristic.uuid} data='$message'")
            mainHandler.post { onDataReceived?.invoke(message) }
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            val message = characteristic.value?.toString(Charsets.UTF_8) ?: return
            Log.d(TAG, "onCharacteristicChanged (legacy): uuid=${characteristic.uuid} data='$message'")
            mainHandler.post { onDataReceived?.invoke(message) }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            Log.d(TAG, "onDescriptorWrite: uuid=${descriptor.uuid} status=$status char=${descriptor.characteristic?.uuid}")
            // CCCD write completed — cancel the watchdog and free the GATT for characteristic writes.
            mainHandler.removeCallbacks(descriptorWriteWatchdog)
            if (isDescriptorWritePending) {
                isDescriptorWritePending = false
                Log.d(TAG, "onDescriptorWrite: descriptor write completed (status=$status), draining write queue")
                mainHandler.post { drainWriteQueue(gatt) }
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            Log.d(TAG, "onCharacteristicWrite: status=$status uuid=${characteristic.uuid}")
            isWritePending = false
            val completed = inFlightWrite
            inFlightWrite = null
            val success = status == BluetoothGatt.GATT_SUCCESS
            if (completed?.onComplete != null) {
                Log.d(TAG, "onCharacteristicWrite: resolving ACK callback success=$success")
                mainHandler.post { completed.onComplete.invoke(success) }
            }
            mainHandler.post { drainWriteQueue(gatt) }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (gatt !== bluetoothGatt) {
                Log.w(TAG, "onServicesDiscovered: ignoring event from stale GATT")
                return
            }
            if (status == BluetoothGatt.GATT_SUCCESS) {
                val services = gatt.services ?: emptyList()
                Log.d(TAG, "onServicesDiscovered: success, ${services.size} service(s) found")

                services.forEachIndexed { si, service ->
                    Log.d(TAG, "onServicesDiscovered: service[$si] uuid=${service.uuid} type=${service.type}")
                    service.characteristics.forEachIndexed { ci, char ->
                        val props = buildString {
                            if (char.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) append("READ ")
                            if (char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) append("WRITE ")
                            if (char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) append("WRITE_NO_RESPONSE ")
                            if (char.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) append("NOTIFY ")
                            if (char.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) append("INDICATE ")
                        }.trim()
                        Log.d(TAG, "onServicesDiscovered:   char[$ci] uuid=${char.uuid} properties=[$props]")
                    }
                }

                // Find the first writable characteristic in a vendor-specific service.
                // Standard BLE services (Generic Access 0x1800, Generic Attribute 0x1801, etc.)
                // are skipped — their writable characteristics (e.g. 0x2A00 Device Name) are
                // not the data channel.
                // Prefer WRITE_NO_RESPONSE (no per-packet ACK) over WRITE for UART-style protocols.
                val vendorServices = services.filter {
                    !STANDARD_BLE_UUID_REGEX.matches(it.uuid.toString())
                }
                Log.d(TAG, "onServicesDiscovered: ${vendorServices.size} vendor service(s) after filtering standard UUIDs")

                writableCharacteristic = vendorServices
                    .flatMap { it.characteristics }
                    .firstOrNull { char ->
                        char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
                    } ?: vendorServices
                    .flatMap { it.characteristics }
                    .firstOrNull { char ->
                        char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0
                    }
                Log.d(TAG, "onServicesDiscovered: auto-selected writableCharacteristic=${writableCharacteristic?.uuid}")

                // Subscribe to all notifiable/indicatable characteristics in vendor services
                // so the device can send data back.
                vendorServices
                    .flatMap { it.characteristics }
                    .filter { char ->
                        char.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 ||
                            char.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
                    }
                    .forEach { char ->
                        try {
                            val enabled = gatt.setCharacteristicNotification(char, true)
                            Log.d(TAG, "onServicesDiscovered: setCharacteristicNotification uuid=${char.uuid} enabled=$enabled")
                            val cccd = char.getDescriptor(UUID.fromString(CCCD_UUID))
                            if (cccd != null) {
                                val value =
                                    if (char.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) {
                                        BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                                    } else {
                                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                                    }
                                // Only gate the write queue if the descriptor write is actually
                                // submitted. If writeDescriptor returns false/non-SUCCESS (e.g. the
                                // GATT is busy with another op), gating would deadlock the queue
                                // because onDescriptorWrite would never fire.
                                val submitted =
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        val r = gatt.writeDescriptor(cccd, value)
                                        Log.d(TAG, "onServicesDiscovered: writeDescriptor result=$r uuid=${char.uuid}")
                                        r == BluetoothStatusCodes.SUCCESS
                                    } else {
                                        @Suppress("DEPRECATION")
                                        cccd.value = value
                                        @Suppress("DEPRECATION")
                                        val r = gatt.writeDescriptor(cccd)
                                        Log.d(TAG, "onServicesDiscovered: writeDescriptor(legacy) returned=$r uuid=${char.uuid}")
                                        r
                                    }
                                if (submitted) {
                                    isDescriptorWritePending = true
                                    mainHandler.removeCallbacks(descriptorWriteWatchdog)
                                    mainHandler.postDelayed(descriptorWriteWatchdog, config.descriptorWriteTimeoutMs)
                                    Log.d(TAG, "onServicesDiscovered: CCCD write submitted, queue gated (watchdog ${config.descriptorWriteTimeoutMs}ms) uuid=${char.uuid}")
                                } else {
                                    Log.w(TAG, "onServicesDiscovered: CCCD writeDescriptor NOT submitted (GATT busy?) — leaving queue ungated uuid=${char.uuid}")
                                }
                            } else {
                                Log.w(TAG, "onServicesDiscovered: no CCCD descriptor for uuid=${char.uuid}")
                            }
                        } catch (e: SecurityException) {
                            Log.e(TAG, "onServicesDiscovered: SecurityException subscribing to ${char.uuid}: ${e.message}")
                        }
                    }

                mainHandler.post { onServicesDiscovered?.invoke(services) }
            } else {
                Log.e(TAG, "onServicesDiscovered: failed with status=$status")
                emitState(BleConnectionState.Error("Failed to discover services: $status"))
            }
        }
    }

    /** Registers callbacks. Pass `{}` for any you don't need. */
    public fun setCallbacks(
        onDeviceFound: (BleDevice) -> Unit = {},
        onConnectionStateChanged: (BleConnectionState) -> Unit = {},
        onServicesDiscovered: (List<BluetoothGattService>) -> Unit = {},
        onScanStopped: () -> Unit = {},
        onDataReceived: (String) -> Unit = {},
    ) {
        this.onDeviceFound = onDeviceFound
        this.onConnectionStateChanged = onConnectionStateChanged
        this.onServicesDiscovered = onServicesDiscovered
        this.onScanStopped = onScanStopped
        this.onDataReceived = onDataReceived
    }

    public fun isBluetoothEnabled(): Boolean = bluetoothAdapter?.isEnabled == true

    public fun hasBleFeature(): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)

    public fun startScan(scanPeriodMs: Long = 10_000L) {
        if (!hasScanPermission()) {
            Log.w(TAG, "startScan: missing BLUETOOTH_SCAN permission, aborting")
            return
        }
        if (!isBluetoothEnabled()) {
            Log.w(TAG, "startScan: Bluetooth is not enabled, aborting")
            return
        }
        if (isScanning) {
            Log.d(TAG, "startScan: already scanning, ignoring")
            return
        }

        val bleScanner = scanner ?: run {
            Log.e(TAG, "startScan: BluetoothLeScanner is null, aborting")
            return
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        isScanning = true
        try {
            bleScanner.startScan(null, settings, scanCallback)
            Log.d(TAG, "startScan: scan started, will auto-stop after ${scanPeriodMs}ms")
        } catch (e: SecurityException) {
            Log.e(TAG, "startScan: SecurityException: ${e.message}")
            isScanning = false
            return
        }

        mainHandler.postDelayed({
            Log.d(TAG, "startScan: scan period elapsed, stopping scan")
            stopScan()
        }, scanPeriodMs)
    }

    public fun stopScan() {
        if (!hasScanPermission()) {
            Log.w(TAG, "stopScan: missing BLUETOOTH_SCAN permission, aborting")
            return
        }
        if (!isScanning) {
            Log.d(TAG, "stopScan: not scanning, ignoring")
            return
        }

        try {
            scanner?.stopScan(scanCallback)
            Log.d(TAG, "stopScan: scan stopped")
        } catch (e: SecurityException) {
            Log.e(TAG, "stopScan: SecurityException: ${e.message}")
        }
        isScanning = false
        onScanStopped?.invoke()
    }

    /**
     * Connects to [device]. [autoConnect] maps to [BluetoothDevice.connectGatt]'s autoConnect flag:
     * false for fast, user-initiated connections; true for background reconnection, where the
     * Android stack maintains the request and re-establishes the link automatically whenever the
     * device becomes available — the resilient choice for a link that must stay up.
     *
     * When [BleConfig.bondBeforeConnect] is true, a persistent bond is created first and the GATT is
     * opened once the device reaches `BOND_BONDED` (or bonding fails). Re-calling connect() while
     * already connected to the same device is idempotent: it re-emits [BleConnectionState.Connected]
     * instead of tearing down the live link.
     */
    public fun connect(device: BluetoothDevice, autoConnect: Boolean = false) {
        if (!hasConnectPermission()) {
            Log.w(TAG, "connect: missing BLUETOOTH_CONNECT permission, aborting")
            return
        }

        // Idempotent: if we already hold a live GATT to this exact device, do NOT tear it down and
        // open a competing one (the device may only support a single peripheral link). Just re-emit
        // Connected so a freshly-created consumer can sync its state to the existing connection.
        if (bluetoothGatt != null && connectedAddress == device.address && writableCharacteristic != null) {
            Log.d(TAG, "connect: already connected to ${device.address}, re-emitting Connected (reusing existing GATT)")
            emitState(BleConnectionState.Connected(name = safeDeviceName(device), address = device.address))
            return
        }

        if (!config.bondBeforeConnect) {
            proceedConnect(device, autoConnect)
            return
        }

        // bondState: 10=BOND_NONE, 11=BOND_BONDING, 12=BOND_BONDED. A device that keeps re-showing
        // the pairing dialog never reaches/keeps BOND_BONDED — either it never persists a bond
        // (firmware "No Bonding"), or a stale Android bond no longer matches the device's keys.
        val bondState = try {
            device.bondState
        } catch (e: SecurityException) {
            Log.e(TAG, "connect: SecurityException reading bondState: ${e.message}")
            BluetoothDevice.BOND_NONE
        }
        Log.d(TAG, "connect: address=${device.address} autoConnect=$autoConnect bondState=$bondState")

        when (bondState) {
            BluetoothDevice.BOND_BONDED -> proceedConnect(device, autoConnect)

            BluetoothDevice.BOND_BONDING -> {
                // A bond is already being created (e.g. user confirming the dialog). Wait for it to
                // settle; the bond-state receiver resumes the connect once it reaches BOND_BONDED.
                Log.d(TAG, "connect: bonding already in progress, waiting for BOND_BONDED")
                emitState(BleConnectionState.Connecting(device.address))
                pendingBondDevice = device
                pendingBondAutoConnect = autoConnect
            }

            else -> {
                // Not bonded: create a persistent bond FIRST, then open the GATT once bonded.
                // Explicit bonding can persist where on-demand pairing does not, so a known device
                // ideally prompts the pairing dialog only once instead of on every connection.
                Log.d(TAG, "connect: not bonded, creating bond before connecting")
                emitState(BleConnectionState.Connecting(device.address))
                stopScan()
                pendingBondDevice = device
                pendingBondAutoConnect = autoConnect
                val started = try {
                    device.createBond()
                } catch (e: SecurityException) {
                    Log.e(TAG, "connect: SecurityException on createBond: ${e.message}")
                    false
                }
                Log.d(TAG, "connect: createBond started=$started")
                if (!started) {
                    // Could not even start bonding — fall back to a direct connect (on-demand pairing).
                    pendingBondDevice = null
                    proceedConnect(device, autoConnect)
                }
            }
        }
    }

    /** Connects to a device by MAC address using the system adapter's remote-device lookup. */
    public fun connect(address: String, autoConnect: Boolean = false) {
        val adapter = bluetoothAdapter ?: run {
            Log.e(TAG, "connect: bluetoothAdapter is null, aborting")
            return
        }
        val device = try {
            adapter.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "connect: invalid address '$address': ${e.message}")
            emitState(BleConnectionState.Error("Invalid address: $address"))
            return
        }
        connect(device, autoConnect)
    }

    private fun proceedConnect(device: BluetoothDevice, autoConnect: Boolean) {
        Log.d(TAG, "proceedConnect: connecting to ${device.address} (autoConnect=$autoConnect)")
        stopScan()
        emitState(BleConnectionState.Connecting(device.address))
        closeGatt()
        try {
            bluetoothGatt = device.connectGatt(context, autoConnect, gattCallback)
            Log.d(TAG, "proceedConnect: connectGatt called for ${device.address}")
        } catch (e: SecurityException) {
            Log.e(TAG, "proceedConnect: SecurityException: ${e.message}")
            emitState(BleConnectionState.Error("Permission denied connecting: ${e.message}"))
        }
    }

    /**
     * Explicit user disconnect: clears the saved address and cancels auto-reconnect so the link is
     * not re-established, then tears down the GATT.
     */
    public fun disconnect() {
        if (!hasConnectPermission()) {
            Log.w(TAG, "disconnect: missing BLUETOOTH_CONNECT permission, aborting")
            return
        }
        Log.d(TAG, "disconnect: clearing saved address and disconnecting")
        cancelReconnect()
        setSavedAddress(null)
        try {
            bluetoothGatt?.disconnect()
            Log.d(TAG, "disconnect: disconnect called")
        } catch (e: SecurityException) {
            Log.e(TAG, "disconnect: SecurityException: ${e.message}")
        }
    }

    /**
     * Reconnects to the last known device address (from [BleConfig.addressStore]) if one is saved
     * and we are not already connected/connecting. Safe to call repeatedly. No-op unless
     * [BleConfig.autoReconnect] is enabled.
     */
    public fun reconnectToSavedDevice() {
        if (!config.autoReconnect) {
            Log.d(TAG, "reconnectToSavedDevice: auto-reconnect disabled, skipping")
            return
        }
        if (!hasConnectPermission()) {
            Log.w(TAG, "reconnectToSavedDevice: missing BLUETOOTH_CONNECT permission, aborting")
            return
        }
        val address = config.addressStore.load() ?: run {
            Log.d(TAG, "reconnectToSavedDevice: no saved address, skipping")
            return
        }
        val state = currentState
        if (state is BleConnectionState.Connected || state is BleConnectionState.Connecting) {
            Log.d(TAG, "reconnectToSavedDevice: already connected/connecting, skipping")
            return
        }
        val adapter = bluetoothAdapter ?: run {
            Log.e(TAG, "reconnectToSavedDevice: BluetoothAdapter is null, aborting")
            return
        }
        Log.d(TAG, "reconnectToSavedDevice: reconnecting to $address")
        // autoConnect=true: let the Android stack persist the request and restore the link as soon
        // as the device is reachable, instead of firing one-shot direct connects that can race the
        // device coming back.
        connect(adapter.getRemoteDevice(address), autoConnect = true)
    }

    /**
     * Reconnects to the persisted device address if Bluetooth is on. Call this on app/BLE startup to
     * restore a previously-established link.
     */
    public fun restoreSavedAddressAndReconnect() {
        scope.launch {
            if (isBluetoothEnabled()) reconnectToSavedDevice()
        }
    }

    private fun scheduleReconnectIfNeeded() {
        if (!config.autoReconnect) return
        val address = config.addressStore.load() ?: return
        Log.d(TAG, "scheduleReconnectIfNeeded: scheduling reconnect to $address in ${config.reconnectDelayMs}ms")
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(config.reconnectDelayMs)
            reconnectToSavedDevice()
        }
    }

    private fun cancelReconnect() {
        reconnectJob?.cancel()
        reconnectJob = null
    }

    private fun setSavedAddress(address: String?) {
        if (address != null) {
            config.addressStore.save(address)
        } else {
            config.addressStore.clear()
        }
    }

    /**
     * Sends a UTF-8 string to the connected device via the first writable characteristic found
     * during service discovery (best effort). Returns true if the write was submitted (enqueued).
     *
     * Messages longer than the negotiated MTU payload (MTU − 3) are split into chunks.
     */
    public fun sendString(data: String): Boolean = enqueueString(data, requireAck = false, onComplete = null)

    /**
     * Like [sendString], but forces an acknowledged write (WRITE_TYPE_DEFAULT) so delivery can be
     * confirmed, and invokes [onComplete] with the real outcome: true once the device ACKs the
     * write, false if it is dropped (retries exhausted) or the link goes down before completion.
     *
     * Use for critical commands where a silently-lost packet is unacceptable (e.g. INIT_SERVING).
     * Falls back to a best-effort no-response write only if the characteristic does not advertise
     * the WRITE property — in that case [onComplete] fires true right after submission.
     *
     * Returns false (and does NOT call [onComplete]) if the message could not even be enqueued
     * (no connection / characteristic not ready / missing permission).
     */
    public fun sendStringReliable(data: String, onComplete: (Boolean) -> Unit): Boolean =
        enqueueString(data, requireAck = true, onComplete = onComplete)

    private fun enqueueString(
        data: String,
        requireAck: Boolean,
        onComplete: ((Boolean) -> Unit)?,
    ): Boolean {
        Log.d(TAG, "enqueueString: data='$data' (${data.toByteArray(Charsets.UTF_8).size} bytes) requireAck=$requireAck")

        if (bluetoothGatt == null) {
            Log.w(TAG, "enqueueString: no active GATT connection, aborting")
            return false
        }
        if (writableCharacteristic == null) {
            Log.w(TAG, "enqueueString: writableCharacteristic is null — services may not have been discovered yet, aborting")
            return false
        }
        if (!hasConnectPermission()) {
            Log.w(TAG, "enqueueString: missing BLUETOOTH_CONNECT permission, aborting")
            return false
        }

        val bytes = data.toByteArray(Charsets.UTF_8)
        val chunkSize = negotiatedMtu - 3
        val chunks = if (bytes.size <= chunkSize) {
            listOf(bytes)
        } else {
            val parts = mutableListOf<ByteArray>()
            var offset = 0
            while (offset < bytes.size) {
                val end = minOf(offset + chunkSize, bytes.size)
                parts.add(bytes.copyOfRange(offset, end))
                offset = end
            }
            parts
        }

        // The completion callback fires once for the whole message — attach it to the last chunk.
        chunks.forEachIndexed { index, chunk ->
            val isLast = index == chunks.lastIndex
            writeQueue.addLast(
                QueuedWrite(
                    bytes = chunk,
                    requireAck = requireAck,
                    onComplete = if (isLast) onComplete else null,
                ),
            )
        }
        Log.d(TAG, "enqueueString: enqueued ${chunks.size} chunk(s), queue size=${writeQueue.size} chunkSize=$chunkSize")

        bluetoothGatt?.let { drainWriteQueue(it) }
        return true
    }

    private fun drainWriteQueue(gatt: BluetoothGatt) {
        if (isWritePending || isDescriptorWritePending || writeQueue.isEmpty()) {
            if (isDescriptorWritePending && writeQueue.isNotEmpty()) {
                Log.d(TAG, "drainWriteQueue: waiting for CCCD descriptor write to complete before writing characteristic")
            }
            return
        }

        val char = writableCharacteristic ?: run {
            Log.w(TAG, "drainWriteQueue: writableCharacteristic is null, clearing queue")
            failPendingWrites()
            return
        }
        if (!hasConnectPermission()) {
            Log.w(TAG, "drainWriteQueue: missing BLUETOOTH_CONNECT permission, clearing queue")
            failPendingWrites()
            return
        }

        val item = writeQueue.removeFirst()
        val bytes = item.bytes
        // requireAck forces an acknowledged write so delivery is confirmed via onCharacteristicWrite.
        // Only possible if the characteristic advertises the WRITE property; otherwise fall back to
        // no-response (best effort) and signal completion right after submission.
        val supportsWrite = char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0
        val supportsNoResponse =
            char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
        val writeType = when {
            item.requireAck && supportsWrite -> BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            supportsNoResponse -> BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            else -> BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        if (item.requireAck && writeType != BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) {
            Log.w(TAG, "drainWriteQueue: requireAck requested but characteristic lacks WRITE property; using no-response (delivery cannot be confirmed)")
        }

        Log.d(TAG, "drainWriteQueue: writing ${bytes.size} bytes uuid=${char.uuid} writeType=$writeType requireAck=${item.requireAck} remaining=${writeQueue.size}")

        try {
            val success = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val result = gatt.writeCharacteristic(char, bytes, writeType)
                Log.d(TAG, "drainWriteQueue: writeCharacteristic result=$result")
                result == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                char.value = bytes
                @Suppress("DEPRECATION")
                char.writeType = writeType
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(char)
            }

            if (success) {
                writeRetryCount = 0
                // For WRITE_TYPE_DEFAULT, wait for onCharacteristicWrite (which carries the ACK
                // and resolves onComplete) before sending the next chunk.
                // For WRITE_TYPE_NO_RESPONSE, no callback comes — resolve completion best-effort
                // and drain immediately.
                if (writeType == BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) {
                    isWritePending = true
                    inFlightWrite = item
                } else {
                    item.onComplete?.let { cb -> mainHandler.post { cb(true) } }
                    // Small delay between no-response writes to avoid flooding the GATT
                    mainHandler.postDelayed({ drainWriteQueue(gatt) }, 10L)
                }
                Log.d(TAG, "drainWriteQueue: write submitted successfully")
            } else {
                writeRetryCount++
                if (writeRetryCount > maxWriteRetries) {
                    Log.e(TAG, "drainWriteQueue: write failed after $maxWriteRetries retries, dropping ${bytes.size} bytes and clearing queue")
                    item.onComplete?.let { cb -> mainHandler.post { cb(false) } }
                    failPendingWrites()
                    writeRetryCount = 0
                } else {
                    Log.w(TAG, "drainWriteQueue: write failed (attempt $writeRetryCount/$maxWriteRetries), scheduling retry in 300ms")
                    writeQueue.addFirst(item)
                    mainHandler.postDelayed({ drainWriteQueue(gatt) }, 300L)
                }
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "drainWriteQueue: SecurityException: ${e.message}", e)
            writeRetryCount++
            if (writeRetryCount > maxWriteRetries) {
                Log.e(TAG, "drainWriteQueue: SecurityException persisted after $maxWriteRetries retries, clearing queue")
                item.onComplete?.let { cb -> mainHandler.post { cb(false) } }
                failPendingWrites()
                writeRetryCount = 0
            } else {
                writeQueue.addFirst(item)
                mainHandler.postDelayed({ drainWriteQueue(gatt) }, 300L)
            }
        }
    }

    // Resolves all queued (and in-flight) completion callbacks with false. Called when writes are
    // abandoned (retries exhausted) or the link drops, so callers stop waiting immediately instead
    // of blocking on a response that will never come.
    private fun failPendingWrites() {
        // Invoked directly (not posted): all callers run on the main thread, and closeGatt clears
        // the handler queue right after, which would otherwise drop posted callbacks.
        inFlightWrite?.onComplete?.invoke(false)
        inFlightWrite = null
        if (writeQueue.isNotEmpty()) {
            val pending = writeQueue.toList()
            writeQueue.clear()
            pending.forEach { q -> q.onComplete?.invoke(false) }
        }
    }

    public fun release() {
        Log.d(TAG, "release: releasing resources")
        cancelReconnect()
        stopScan()
        closeGatt()
        unregisterPairingReceiver()
        unregisterBondStateReceiver()
    }

    private fun closeGatt() {
        try {
            if (bluetoothGatt != null) {
                bluetoothGatt?.close()
                Log.d(TAG, "closeGatt: GATT closed")
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "closeGatt: SecurityException: ${e.message}")
        }
        bluetoothGatt = null
        writableCharacteristic = null
        connectedAddress = null
        negotiatedMtu = 23
        discoverServicesStarted = false
        // Resolve any pending completion callbacks as failures before clearing the queue, so a
        // caller awaiting an ACK is released immediately when the link drops.
        failPendingWrites()
        writeQueue.clear()
        isWritePending = false
        isDescriptorWritePending = false
        writeRetryCount = 0
        mainHandler.removeCallbacksAndMessages(null)
    }

    private fun safeDeviceName(device: BluetoothDevice): String? {
        if (!hasConnectPermission()) return null
        return try {
            device.name
        } catch (e: SecurityException) {
            null
        }
    }

    private fun hasScanPermission(): Boolean {
        return when {
            // Android 12+: requires BLUETOOTH_SCAN runtime permission
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                val granted = ContextCompat.checkSelfPermission(
                    context, Manifest.permission.BLUETOOTH_SCAN,
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) Log.w(TAG, "hasScanPermission: BLUETOOTH_SCAN not granted")
                granted
            }
            // Android 6–11: requires ACCESS_FINE_LOCATION to receive BLE scan results
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M -> {
                val granted = ContextCompat.checkSelfPermission(
                    context, Manifest.permission.ACCESS_FINE_LOCATION,
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) Log.w(TAG, "hasScanPermission: ACCESS_FINE_LOCATION not granted (required for BLE on Android 6-11)")
                granted
            }
            // Android 5 and below: normal BLUETOOTH permission is auto-granted
            else -> true
        }
    }

    private fun hasConnectPermission(): Boolean {
        // BLUETOOTH_CONNECT is a runtime permission only on Android 12+
        // On older versions the legacy BLUETOOTH normal permission covers connecting and is auto-granted
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.BLUETOOTH_CONNECT,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) Log.w(TAG, "hasConnectPermission: BLUETOOTH_CONNECT not granted")
        return granted
    }
}
