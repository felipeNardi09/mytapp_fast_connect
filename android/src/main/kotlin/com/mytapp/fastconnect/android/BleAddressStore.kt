package com.mytapp.fastconnect.android

/**
 * Persistence seam for the last-connected device address, used by auto-reconnect
 * ([BleConnectionManager.reconnectToSavedDevice]).
 *
 * The library ships an in-memory default ([InMemoryAddressStore]) which is enough to recover from
 * a transient link drop within the same process, but does NOT survive process death. A host that
 * wants to reconnect after an app restart should provide its own implementation backed by
 * persistent storage (DataStore, SharedPreferences, etc.) via [BleConfig.addressStore].
 */
public interface BleAddressStore {
    /** Returns the saved address, or null if none is stored. */
    public fun load(): String?

    /** Persists [address] as the last-connected device. */
    public fun save(address: String)

    /** Clears any saved address (e.g. after an explicit user disconnect). */
    public fun clear()
}

/** Default [BleAddressStore]: keeps the address in memory only (lost on process death). */
public class InMemoryAddressStore : BleAddressStore {
    @Volatile
    private var address: String? = null

    override fun load(): String? = address

    override fun save(address: String) {
        this.address = address
    }

    override fun clear() {
        this.address = null
    }
}
