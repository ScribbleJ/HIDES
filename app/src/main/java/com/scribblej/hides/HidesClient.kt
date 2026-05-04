package com.scribblej.hides

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Client-side wrapper around [IHidesService]. Binds to HIDES and surfaces device list +
 * active-target state as Kotlin StateFlows for Compose / ViewModel consumption.
 *
 * Used by HIDES's own control panel UI. Third-party clients can use this verbatim by copying
 * the three .aidl files plus this file into their app — the only HIDES-specific class
 * referenced from outside the AIDL is [HidesDevice], which is generated from
 * `HidesDevice.aidl` (the @Parcelize impl is in HidesDevice.kt — that file or an equivalent
 * also needs to be copied).
 */
class HidesClient(private val context: Context) {

    data class State(
        val bound: Boolean = false,
        val apiVersion: Int = -1,
        val pairedDevices: List<HidesDevice> = emptyList(),
        val activeDevice: HidesDevice? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var service: IHidesService? = null
    private var listenerRegistered = false

    private val listener = object : IHidesStateListener.Stub() {
        override fun onDeviceStateChanged(device: HidesDevice) {
            _state.update { s ->
                val active = if (device.connectionState == android.bluetooth.BluetoothProfile.STATE_DISCONNECTED) {
                    if (s.activeDevice?.address == device.address) null else s.activeDevice
                } else device
                s.copy(activeDevice = active)
            }
            // The state-changed device may have a different connectionState than the one in
            // pairedDevices; refresh the list too.
            refreshPairedList()
        }

        override fun onDeviceListChanged() {
            refreshPairedList()
        }

        override fun onDeviceUnreachable(address: String) {
            // v1 stub — backoff isn't wired up yet, this won't fire.
            Log.d(TAG, "onDeviceUnreachable $address")
        }

        override fun onDeviceReachable(address: String) {
            Log.d(TAG, "onDeviceReachable $address")
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = IHidesService.Stub.asInterface(binder) ?: return
            service = svc
            try {
                _state.update { it.copy(bound = true, apiVersion = svc.apiVersion) }
                svc.registerStateListener(listener)
                listenerRegistered = true
                refreshPairedList()
            } catch (e: RemoteException) {
                Log.w(TAG, "onServiceConnected: registerStateListener failed", e)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            listenerRegistered = false
            _state.update { State() }
        }
    }

    fun bind() {
        if (service != null) return
        val intent = Intent(HidesService.ACTION_BIND).apply { setPackage(context.packageName) }
        val ok = context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        if (!ok) {
            Log.w(TAG, "bindService returned false — service not found?")
            try { context.unbindService(connection) } catch (_: Throwable) {}
        }
    }

    fun unbind() {
        val svc = service
        if (svc != null && listenerRegistered) {
            try { svc.unregisterStateListener(listener) } catch (_: RemoteException) {}
            listenerRegistered = false
        }
        if (service != null) {
            try { context.unbindService(connection) } catch (_: IllegalArgumentException) {}
        }
        service = null
        _state.update { State() }
    }

    fun acquire(address: String) {
        try { service?.acquireDevice(address) } catch (e: RemoteException) {
            Log.w(TAG, "acquire failed", e)
        }
    }

    fun release(address: String) {
        try { service?.releaseDevice(address) } catch (e: RemoteException) {
            Log.w(TAG, "release failed", e)
        }
    }

    fun typeString(address: String, text: String): Boolean = try {
        service?.typeString(address, text) ?: false
    } catch (e: RemoteException) {
        Log.w(TAG, "typeString failed", e)
        false
    }

    fun sendKeyboard(address: String, modifier: Int, keys: ByteArray): Boolean = try {
        service?.sendKeyboard(address, modifier, keys) ?: false
    } catch (e: RemoteException) {
        Log.w(TAG, "sendKeyboard failed", e)
        false
    }

    fun sendMouse(address: String, buttons: Int, dx: Int, dy: Int, wheel: Int): Boolean = try {
        service?.sendMouse(address, buttons, dx, dy, wheel) ?: false
    } catch (e: RemoteException) {
        Log.w(TAG, "sendMouse failed", e)
        false
    }

    private fun refreshPairedList() {
        val svc = service ?: return
        try {
            val devices = svc.listPairedDevices()
            _state.update { it.copy(pairedDevices = devices) }
        } catch (e: RemoteException) {
            Log.w(TAG, "listPairedDevices failed", e)
        }
    }

    private companion object {
        const val TAG = "HidesClient"
    }
}
