package com.mytapp.fastconnect.android

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * Intercepts the system pairing request and answers it automatically with a fixed PIN, so the user
 * never sees the pairing dialog. Intended for devices that always pair with the same PIN.
 *
 * Only `PAIRING_VARIANT_PIN` (legacy numeric PIN entry) is handled — that is the variant such
 * devices advertise. Passkey-confirmation variants cannot be answered programmatically by a
 * non-system app and are left for the system to handle.
 *
 * Registered by [BleConnectionManager] with a high-priority IntentFilter for
 * [BluetoothDevice.ACTION_PAIRING_REQUEST]; the broadcast is ordered, so [abortBroadcast] can
 * suppress the system dialog.
 */
public class PairingReceiver(
    private val pin: String,
) : BroadcastReceiver() {

    public companion object {
        private const val TAG = "PairingReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BluetoothDevice.ACTION_PAIRING_REQUEST) return

        val device: BluetoothDevice? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
        if (device == null) {
            Log.w(TAG, "onReceive: pairing request without device, ignoring")
            return
        }

        val variant = intent.getIntExtra(
            BluetoothDevice.EXTRA_PAIRING_VARIANT,
            BluetoothDevice.ERROR,
        )
        Log.d(TAG, "onReceive: pairing request from ${device.address} variant=$variant")

        if (variant != BluetoothDevice.PAIRING_VARIANT_PIN) {
            Log.d(TAG, "onReceive: variant=$variant not a fixed-PIN variant, letting system handle it")
            return
        }

        try {
            val accepted = device.setPin(pin.toByteArray())
            Log.d(TAG, "onReceive: setPin accepted=$accepted for ${device.address}")
            // Suppress the system pairing dialog (ordered broadcast).
            abortBroadcast()
        } catch (e: SecurityException) {
            Log.e(TAG, "onReceive: SecurityException on setPin: ${e.message}")
        }
    }
}
