package com.scribblej.hides;

import com.scribblej.hides.HidesDevice;
import com.scribblej.hides.IHidesStateListener;

/**
 * HIDES (HID Emulation Service) — bind to this from a client app to send HID reports
 * (keyboard, mouse, typed strings) to any host paired with the phone.
 *
 * Binding intent action: "com.scribblej.hides.action.BIND".
 *
 * Allowlisting: client packages must be approved via the HIDES control panel before report
 * methods will succeed. An unapproved call returns false (or, for void methods, throws
 * SecurityException) and HIDES posts a notification asking the user to approve.
 *
 * Threading: methods are synchronous on the calling binder thread. A single mutex inside
 * HIDES serializes the underlying HID send path so concurrent client calls cannot interleave
 * report bytes. Sends to a connected host are fast (microseconds-to-milliseconds).
 * [#typeString] blocks for the duration of typing and may take seconds for long strings —
 * call it from a worker thread if you can't tolerate a blocking call.
 *
 * Lifecycle: see [#sendKeyboard]/[#acquireDevice] javadoc for the implicit-vs-explicit
 * acquire model. The simple "bind, call sendKeyboard" recipe Just Works — clients that
 * don't care about lifecycle never need to think about acquire/release.
 */
interface IHidesService {

    /**
     * The version of this AIDL surface as understood by the running HIDES service. Increments
     * monotonically on additive surface changes. Clients should compare against the value
     * they were compiled against and gracefully degrade (or refuse to operate) if the running
     * service is older.
     *
     * Wire-stable. Never removed or repurposed.
     */
    int getApiVersion();

    // ---- Discovery -------------------------------------------------------------------

    /**
     * All HID-capable hosts currently paired with the phone, regardless of connection
     * state. Each [HidesDevice#connectionState] reflects the live state at call time.
     */
    List<HidesDevice> listPairedDevices();

    /**
     * Subset of [#listPairedDevices] whose state is STATE_CONNECTED right now.
     */
    List<HidesDevice> listConnectedDevices();

    /**
     * Register for asynchronous device-state callbacks. Listener is auto-removed on client
     * binder death.
     *
     * On register, HIDES asynchronously fires:
     *   1. [IHidesStateListener#onDeviceListChanged] so the client can prime its paired-list
     *      cache without a separate query.
     *   2. [IHidesStateListener#onDeviceStateChanged] for the currently active host (if any).
     *      Without this bootstrap dispatch a freshly-bound client would see no active device
     *      until the next state transition, which may be never.
     *
     * Calling [#acquireDevice] requires a registered listener for the calling PID — the
     * listener's binder is the linkToDeath anchor used to release holds on client crash.
     * Methods that don't need an anchor ([#sendKeyboard]/[#sendMouse]/[#typeString]) work
     * without registering.
     */
    void registerStateListener(IHidesStateListener listener);

    /**
     * Stop receiving callbacks. Idempotent. Listeners are also auto-removed on binder death,
     * so an exiting client doesn't strictly need to call this.
     */
    void unregisterStateListener(IHidesStateListener listener);

    // ---- Lifecycle (explicit; optional — sends auto-acquire) -------------------------

    /**
     * Hold an interest in [address] for the calling client. HIDES will initiate a connection
     * if the device isn't already connected and keep it connected as long as ≥1 client holds
     * an interest in it. Idempotent per (calling client, device): repeated calls don't stack
     * — one [#releaseDevice] drops the hold regardless of how many [#acquireDevice] calls
     * preceded it.
     *
     * Use when your client wants the connection alive without sending: pre-warming, passive
     * listening for state changes, foreground-app pin. Plain sending clients don't need this
     * — sends auto-acquire (see [#sendKeyboard]).
     *
     * Acquiring an unpaired or unknown address is a no-op (no connection attempt). State
     * listeners will not fire for unknown addresses.
     */
    void acquireDevice(String address);

    /**
     * Drop this client's hold on [address]. When all holds across all clients drop to zero,
     * HIDES disconnects the device. Idempotent. Releasing a device this client never
     * acquired is a no-op.
     */
    void releaseDevice(String address);

    // ---- Reports ---------------------------------------------------------------------

    /**
     * Send a single HID keyboard report to [address]. 6-key rollover.
     *
     * Implicit acquire: this call extends a per-(client, device) idle timer (target ~30s).
     * The hold lapses when the timer expires or when the client's binder dies. So the simple
     * recipe "bind; loop { sendKeyboard(...) }" keeps the device held during active use and
     * lets it disconnect naturally when the client goes quiet.
     *
     * @param address target device's MAC, as returned by [#listPairedDevices].
     * @param modifier HID modifier byte (Ctrl/Shift/Alt/GUI bits).
     * @param keys up to 6 HID Usage IDs of currently-pressed keys (0 = empty slot).
     * @return true if the report was queued onto a live HID channel. False means either:
     *   the device wasn't STATE_CONNECTED at call time, or the underlying sendReport
     *   rejected the report (the phantom-state reconcile fires automatically in that case;
     *   a follow-up send after onDeviceStateChanged → CONNECTED will succeed).
     */
    boolean sendKeyboard(String address, int modifier, in byte[] keys);

    /**
     * Send a single HID mouse report to [address]. Implicit acquire (see [#sendKeyboard]).
     *
     * @param buttons bitfield: bit 0 = left, bit 1 = right, bit 2 = middle.
     * @param dx X-axis delta (-127..127).
     * @param dy Y-axis delta (-127..127).
     * @param wheel scroll wheel delta (-127..127).
     */
    boolean sendMouse(String address, int buttons, int dx, int dy, int wheel);

    /**
     * Type [text] to [address] as a sequence of paced key events using the Android virtual
     * keyboard layout. ASCII letters, digits, and standard punctuation are handled.
     *
     * Blocks the calling binder thread for the typing duration (~12ms per character). For a
     * 30-character password, expect ~400ms. Call from a worker thread if you can't block.
     *
     * Implicit acquire (see [#sendKeyboard]).
     *
     * @return true on full successful send. False if the device wasn't connected at the
     *   start, the connection dropped mid-string, or the input contained chars the virtual
     *   keyboard layout couldn't synthesize.
     */
    boolean typeString(String address, String text);
}
