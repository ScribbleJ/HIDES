package com.scribblej.hides.keys

import android.view.KeyEvent

/** A sink for KeyEvents. The only impl in hid_typer is BluetoothHidKeyOutput. */
interface KeyOutput {
    fun sendKey(event: KeyEvent)
}
