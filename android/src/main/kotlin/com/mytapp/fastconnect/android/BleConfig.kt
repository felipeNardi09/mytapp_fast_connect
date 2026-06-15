package com.mytapp.fastconnect.android

/**
 * Tunables for [BleConnectionManager]. Defaults reproduce the reference app's connection behavior:
 * MTU 512, explicit bonding before connect, auto-reconnect with a 1 s settle delay, and a 2 s
 * watchdog on the CCCD descriptor write.
 *
 * @property requestedMtu ATT MTU requested right after connecting. Payload per write is MTU − 3.
 * @property bondBeforeConnect When true, [BleConnectionManager.connect] creates a persistent bond
 *   ([android.bluetooth.BluetoothDevice.createBond]) before opening the GATT, then connects once
 *   the device reaches `BOND_BONDED` (or falls back to a direct connect if bonding fails). When
 *   false, it connects directly via on-demand pairing.
 * @property pairingPin When non-null, a high-priority [PairingReceiver] is registered to auto-answer
 *   the system pairing dialog with this fixed PIN (only the `PAIRING_VARIANT_PIN` variant). Use for
 *   devices that always pair with the same PIN. Null leaves pairing to the system UI.
 * @property autoReconnect When true, an unexpected disconnect schedules a reconnect to the saved
 *   address (see [BleConnectionManager.reconnectToSavedDevice]) using `autoConnect=true`.
 * @property reconnectDelayMs Settle delay before an auto-reconnect attempt.
 * @property descriptorWriteTimeoutMs If `onDescriptorWrite` never fires after a CCCD write, the
 *   write-queue gate is force-released after this timeout so writes can never deadlock.
 * @property addressStore Where the last-connected address is persisted for auto-reconnect.
 */
public data class BleConfig(
    val requestedMtu: Int = 512,
    val bondBeforeConnect: Boolean = true,
    val pairingPin: String? = null,
    val autoReconnect: Boolean = true,
    val reconnectDelayMs: Long = 1_000L,
    val descriptorWriteTimeoutMs: Long = 2_000L,
    val addressStore: BleAddressStore = InMemoryAddressStore(),
)
