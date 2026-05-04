package com.scribblej.hides.hid

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.MainThread
import androidx.preference.PreferenceManager
import com.scribblej.hides.keys.BluetoothHidKeyOutput
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Singleton that owns HID-peripheral lifecycle: registering the SDP profile, tracking the target
 * device, reconciling "should I be connected" with [HidDataSender]. Exposes a [keyOutput] that
 * callers (UI, intent service) drive directly — sends are dropped silently while disconnected.
 *
 * Adapted from TapStrapApp's HidRelayManager. Differences:
 *   - No TapController coupling. This app is the sole consumer, so there's no install/uninstall
 *     dance for output sinks.
 *   - keyOutput is always present; the Bluetooth send path checks connectedDevice internally.
 */
object HidRelayManager {

    private const val TAG = "HidRelayManager"
    const val PREF_ENABLED = "hid_output_enabled"
    const val PREF_TARGET_MAC = "hid_target_mac"
    private const val RECONCILE_INTERVAL_MS = 3_000L

    private val sender: HidDataSender = HidDataSender.getInstance()
    private var appContext: Context? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    /** KeyEvent → HID report sink. Always wired to [sender]; safe to call when disconnected. */
    val keyOutput: BluetoothHidKeyOutput = BluetoothHidKeyOutput(sender) {
        // Send returned false → either we have no device or the underlying socket is dead.
        // Force a reconcile against the real profile state on the main thread; if it's a
        // phantom-connected case, the synthesized disconnect will clear our flag so the next
        // reconcile() can re-attempt the connection.
        mainHandler.post { onSendFailed() }
    }

    data class State(
        val enabled: Boolean = false,
        val targetMac: String? = null,
        val targetName: String? = null,
        val appRegistered: Boolean = false,
        val connected: Boolean = false,
        val connecting: Boolean = false,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    // MAC we've already fired requestConnect for. Only cleared on explicit retarget/toggle —
    // prevents automatic retry loops on DISCONNECTED, which with the Android HID stack caused
    // a self-inflicted flap (a second requestConnect during CONNECTING returns HID_DevConnect=9
    // with "connection already in progress" and the whole attempt aborts).
    private var requestedMac: String? = null

    private val profileListener = object : HidDataSender.ProfileListener {
        override fun onServiceStateChanged(proxy: BluetoothProfile?) {
            Log.d(TAG, "onServiceStateChanged: proxy=${proxy != null}")
            reconcile()
        }
        override fun onConnectionStateChanged(device: BluetoothDevice, connectionState: Int) {
            Log.d(TAG, "onConnectionStateChanged: ${device.address} state=$connectionState")
            val connected  = connectionState == BluetoothProfile.STATE_CONNECTED
            val connecting = connectionState == BluetoothProfile.STATE_CONNECTING
            // Only mirror events for the currently chosen target. Events for other devices
            // (e.g. an incoming host connection that reconcile is about to kick) must not
            // pollute our flags — otherwise a CONNECTED followed by DISCONNECTED for a non-
            // target device leaves connected=true forever (the DISCONNECTED branch falls
            // through the same predicate that admitted the CONNECTED).
            _state.update {
                if (device.address == it.targetMac) it.copy(
                    connected = connected,
                    connecting = connecting,
                    targetName = safeName(device) ?: it.targetName
                ) else it
            }
            if (connectionState == BluetoothProfile.STATE_DISCONNECTED) {
                keyOutput.releaseAll()
                if (device.address == requestedMac) requestedMac = null
            }
            reconcile()
        }
        override fun onAppStatusChanged(registered: Boolean) {
            Log.d(TAG, "onAppStatusChanged: registered=$registered")
            _state.update { it.copy(appRegistered = registered) }
            reconcile()
        }
    }

    // Periodic poll: while we believe we're connected, ask the BluetoothHidDevice profile what
    // it actually thinks. If it disagrees, HidDataSender synthesizes a disconnect callback,
    // which propagates here and triggers the reconnect path. Cheap and only runs while
    // connected.
    private val reconcileTick = object : Runnable {
        override fun run() {
            if (_state.value.connected) {
                sender.reconcileConnectionState()
            }
            mainHandler.postDelayed(this, RECONCILE_INTERVAL_MS)
        }
    }

    @MainThread
    fun register(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        sender.register(ctx, profileListener)
        reloadFromPrefs()
        mainHandler.postDelayed(reconcileTick, RECONCILE_INTERVAL_MS)
    }

    @MainThread
    fun unregister() {
        val ctx = appContext ?: return
        mainHandler.removeCallbacks(reconcileTick)
        keyOutput.releaseAll()
        sender.unregister(ctx, profileListener)
        appContext = null
    }

    @MainThread
    private fun onSendFailed() {
        // Don't bother reconciling if we already know we're disconnected (the HID profile
        // dropped us cleanly between the time the typing intent was queued and now).
        if (!_state.value.connected) return
        sender.reconcileConnectionState()
    }

    @MainThread
    fun setEnabled(enabled: Boolean) {
        val ctx = appContext ?: return
        PreferenceManager.getDefaultSharedPreferences(ctx)
            .edit().putBoolean(PREF_ENABLED, enabled).apply()
        requestedMac = null
        _state.update { it.copy(enabled = enabled) }
        reconcile()
    }

    @MainThread
    fun setTarget(mac: String?) {
        val ctx = appContext ?: return
        PreferenceManager.getDefaultSharedPreferences(ctx)
            .edit().putString(PREF_TARGET_MAC, mac ?: "").apply()
        val name = mac?.let { safeName(remoteDevice(it)) }
        requestedMac = null
        _state.update {
            // When the target changes to a different device, the old connected/connecting flags
            // refer to the previous host and must NOT be inherited — otherwise reconcile() sees
            // connected=true and skips requestConnect on the new target, while sends still leak
            // through HidDataSender's stale connectedDevice to the old host.
            if (it.targetMac != mac) it.copy(
                targetMac = mac, targetName = name,
                connected = false, connecting = false,
            ) else it.copy(targetMac = mac, targetName = name)
        }
        reconcile()
    }

    private fun reloadFromPrefs() {
        val ctx = appContext ?: return
        val prefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        val enabled = prefs.getBoolean(PREF_ENABLED, false)
        val macRaw = prefs.getString(PREF_TARGET_MAC, "")
        val mac = macRaw?.takeIf { it.isNotBlank() }
        val name = mac?.let { safeName(remoteDevice(it)) }
        _state.update { it.copy(enabled = enabled, targetMac = mac, targetName = name) }
        reconcile()
    }

    @MainThread
    private fun reconcile() {
        val s = _state.value
        val wantMac: String? = if (s.enabled) s.targetMac else null
        val canInitiate = s.appRegistered

        when {
            wantMac != null && canInitiate &&
                    !s.connected && !s.connecting &&
                    wantMac != requestedMac -> {
                val dev = remoteDevice(wantMac)
                if (dev != null) {
                    Log.d(TAG, "requestConnect $wantMac")
                    sender.requestConnect(dev)
                    requestedMac = wantMac
                }
            }
            wantMac == null && (sender.isConnected || requestedMac != null) -> {
                Log.d(TAG, "requestConnect(null) — user disabled or cleared target")
                sender.requestConnect(null)
                requestedMac = null
            }
        }
    }

    private fun remoteDevice(mac: String?): BluetoothDevice? {
        if (mac.isNullOrBlank()) return null
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return null
        return try { adapter.getRemoteDevice(mac) } catch (e: IllegalArgumentException) { null }
    }

    @Suppress("MissingPermission")
    private fun safeName(device: BluetoothDevice?): String? {
        if (device == null) return null
        return try { device.name ?: device.address } catch (e: SecurityException) { device.address }
    }
}
