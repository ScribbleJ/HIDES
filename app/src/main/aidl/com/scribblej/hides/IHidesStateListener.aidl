package com.scribblej.hides;

import com.scribblej.hides.HidesDevice;

/**
 * Callbacks delivered by HIDES to a registered client. All methods are oneway: HIDES does
 * not block on the client's processing.
 *
 * Listeners are auto-cleaned when the client's binder dies (linkToDeath).
 */
oneway interface IHidesStateListener {

    /**
     * A device's connection state changed. The full updated [HidesDevice] is delivered so
     * clients don't have to re-query.
     */
    void onDeviceStateChanged(in HidesDevice device);

    /**
     * The set of paired devices changed (a host was paired or unpaired from the system). The
     * client should re-query [IHidesService#listPairedDevices] if it caches the list.
     *
     * Also fired immediately on listener registration so a client can prime its cache without
     * a separate sync round-trip.
     */
    void onDeviceListChanged();

    /**
     * HIDES has crossed into slow-retry for a held device — repeated reconnect attempts have
     * failed and the device is no longer being aggressively pursued. Sends will keep returning
     * false. HIDES will keep trying on a slow cadence (~60s) and on user/BT events. Use this
     * to surface "still trying, not working" in client UI.
     */
    void onDeviceUnreachable(String address);

    /**
     * A previously-unreachable device returned. Sends to it should now succeed.
     */
    void onDeviceReachable(String address);
}
