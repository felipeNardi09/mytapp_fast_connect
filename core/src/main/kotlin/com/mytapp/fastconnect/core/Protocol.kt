package com.mytapp.fastconnect.core

/**
 * Constants describing the mytapp_fast_connect wire protocol.
 *
 * The firmware and this library evolve together — [VERSION] is bumped whenever the set of
 * messages or their field layout changes in a way that is not backward compatible. It is NOT
 * the library's Maven version (see CHANGELOG.md / the semantic-versioning policy).
 */
public object Protocol {
    /**
     * Protocol version. Increment when the wire format changes incompatibly.
     *
     * v1 — CONFIG (9 fields) / INIT_SERVING / MANAGER_START / MANAGER_STOP, UTF-8,
     * `&`-terminated.
     * v2 — CONFIG grows to 15 fields: integration, com_mode, ble_group, liquid_ml, rfid_hex,
     * foam_ms.
     */
    public const val VERSION: Int = 2

    /** Largest value the board stores for a numeric `CONFIG` field (unsigned 16-bit). */
    public const val MAX_U16: Int = 65535

    /** Every outgoing message is terminated by this byte. */
    public const val TERMINATOR: Char = '&'

    /** Fallback LED color used when an input cannot be parsed. */
    public const val DEFAULT_LED_COLOR: String = "FFFFFF"
}
