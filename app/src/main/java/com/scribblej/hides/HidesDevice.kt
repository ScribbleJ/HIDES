package com.scribblej.hides

import android.bluetooth.BluetoothProfile
import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/**
 * A HID host device known to HIDES. Crosses the AIDL boundary between HIDES and clients.
 *
 * [address] is the BT MAC. Treat it as an opaque handle — clients pass it back to HIDES per
 * call but should not parse or display it directly; use [name] for UI.
 *
 * [connectionState] is one of [BluetoothProfile.STATE_DISCONNECTED], [STATE_CONNECTING],
 * [STATE_CONNECTED], or [STATE_DISCONNECTING] — the same constants the Android BT framework
 * uses, so client code that already speaks BT doesn't need a translation layer.
 */
@Parcelize
data class HidesDevice(
    val address: String,
    val name: String,
    val connectionState: Int,
) : Parcelable
