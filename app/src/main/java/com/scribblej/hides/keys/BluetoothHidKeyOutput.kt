package com.scribblej.hides.keys

import android.util.Log
import android.view.KeyEvent
import com.scribblej.hides.hid.HidKeyTranslator
import com.scribblej.hides.hid.HidKeyboardState
import com.scribblej.hides.hid.KeyboardReport

/**
 * Sends key events to a paired host as HID keyboard reports. The 6-key rollover state machine
 * lives in [HidKeyboardState] (pure Kotlin, unit-tested). This class just translates Android
 * KeyEvents into state actions and emits a report when state changes.
 *
 * Modifier keycodes themselves are dropped — Android's KeyCharacterMap synthesizes metaState
 * correctly on the non-modifier events, which is where the HID modifier byte comes from.
 *
 * [onSendFailed] is invoked when the underlying BluetoothHidDevice.sendReport returns false —
 * usually meaning the L2CAP/HIDP channel is dead even though Android's profile state still
 * says connected. Hook used by HidRelayManager to trigger a connection reconcile.
 */
class BluetoothHidKeyOutput(
    private val sender: KeyboardReport.KeyboardDataSender,
    private val onSendFailed: () -> Unit = {},
) : KeyOutput {

    private val state = HidKeyboardState()
    private var lastFailLogMs = 0L

    override fun sendKey(event: KeyEvent) {
        if (HidKeyTranslator.isModifierKey(event.keyCode)) return
        val usage = HidKeyTranslator.usageFromKeyCode(event.keyCode) ?: return
        val modifier = HidKeyTranslator.modifierFromMetaState(event.metaState)
        val action = when (event.action) {
            KeyEvent.ACTION_DOWN -> HidKeyboardState.Action.DOWN
            KeyEvent.ACTION_UP   -> HidKeyboardState.Action.UP
            else -> return
        }
        if (state.apply(action, usage, modifier)) emit()
    }

    /** Clear all held keys + modifiers and emit a zero report. Call when switching outputs. */
    fun releaseAll() {
        state.reset()
        emit()
    }

    private fun emit() {
        val ok = sender.sendKeyboard(
            state.modifier,
            state.held[0], state.held[1], state.held[2],
            state.held[3], state.held[4], state.held[5],
        )
        if (!ok) {
            // Throttle: in a typing burst, every char fails. Log first, then call back at most
            // once per second so we don't spam the reconcile path.
            val now = System.currentTimeMillis()
            if (now - lastFailLogMs > 1000L) {
                lastFailLogMs = now
                Log.w(TAG, "sendKeyboard returned false — peer may have dropped, reconciling")
                onSendFailed()
            }
        }
    }

    companion object {
        private const val TAG = "BluetoothHidKeyOutput"
    }
}
