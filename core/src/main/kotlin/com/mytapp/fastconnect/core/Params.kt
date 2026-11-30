package com.mytapp.fastconnect.core

/**
 * Parameters for the `CONFIG` message.
 *
 * Neutral by design — this deliberately does NOT reference the app's `TapInfoResponse` or any
 * other app model. Hosts map their own holders onto this class.
 *
 * @property volumeShown displayed volume
 * @property stepsForward motor steps forward
 * @property stepsBackward motor steps backward
 * @property tick sensor tick
 * @property adjustSeconds adjustment in seconds; serialized as `round(adjustSeconds * 1000)` ms
 * @property cupDist cup distance
 * @property ledColor LED color in any accepted form (see [MessageBuilder]); normalized to `RRGGBB`
 * @property clientTimeout client timeout
 * @property useHallPositioning whether hall-effect positioning is used; serialized as `1`/`0`
 * @property integration event integration mode (field 10)
 * @property comMode which links the board talks on (field 11)
 * @property bleGroup BLE peer group (field 12)
 * @property liquidMl liquid volume stored in flash, used after a reset until the first
 *   `INIT_SERVING` (field 13)
 * @property rfidHex whether RFID tags are reported in hex; serialized as `1`/`0` (field 14)
 * @property foamMs foam time stored in flash, in milliseconds (field 15)
 *
 * Fields 10–15 are optional in the firmware protocol but are **always sent**: a missing field
 * would keep whatever is in the board's flash. A host that does not set them therefore writes
 * the defaults below to the tap.
 *
 * Numeric fields are stored by the board as unsigned 16-bit; values above 65535 are sent as
 * 65535 (see [MessageBuilder.buildConfig]).
 */
public data class ConfigParams(
    val volumeShown: Int,
    val stepsForward: Int,
    val stepsBackward: Int,
    val tick: Int,
    val adjustSeconds: Double,
    val cupDist: Int,
    val ledColor: String,
    val clientTimeout: Int,
    val useHallPositioning: Boolean,
    val integration: IntegrationMode = IntegrationMode.NONE,
    val comMode: ComMode = ComMode.BLE_AND_UART,
    val bleGroup: BleGroup = BleGroup.OFF,
    val liquidMl: Int = 400,
    val rfidHex: Boolean = false,
    val foamMs: Int = 2000,
)

/** `CONFIG` field 10 (`integration`). Only [ZIGPOS] turns on the firmware's Zig integration. */
public enum class IntegrationMode(public val protocolValue: Int) {
    NONE(0),
    SMARTPOS(1),
    ZIGPOS(2),
}

/** `CONFIG` field 11 (`com_mode`). The firmware accepts only these four values. */
public enum class ComMode(public val protocolValue: Int) {
    /** UART only (mT10x / mTx). */
    UART_ONLY(0),

    /** Bluetooth peripheral only (SmartPos / POS). */
    BLE_ONLY(1),

    /** Bluetooth and UART at the same time. */
    BLE_AND_UART(2),

    /** Persistent BLE central link to the Linux hub. */
    BLE_HUB(3),
}

/**
 * `CONFIG` field 12 (`ble_group`): `0` (off) or one letter from `A` to `O`, which the firmware
 * appends to the peer-name prefix.
 */
public enum class BleGroup(public val protocolValue: String) {
    OFF("0"),
    A("A"), B("B"), C("C"), D("D"), E("E"), F("F"), G("G"), H("H"),
    I("I"), J("J"), K("K"), L("L"), M("M"), N("N"), O("O"),
}

/**
 * Parameters for the `INIT_SERVING` message.
 *
 * @property liquid liquid volume
 * @property foam foam volume
 * @property foamDecayMinutes minutes until foam decays
 * @property foamMsAfterDecay milliseconds of foam dispensing after decay
 */
public data class ServingParams(
    val liquid: Int,
    val foam: Int,
    val foamDecayMinutes: Int,
    val foamMsAfterDecay: Int,
)
