package com.scribblej.hides.typing

import android.view.KeyCharacterMap
import com.scribblej.hides.keys.KeyOutput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Translates a String to a sequence of paced KeyEvents and feeds them into [KeyOutput].
 *
 * Uses [KeyCharacterMap.VIRTUAL_KEYBOARD] — the same map Android uses for virtual-keyboard input —
 * so US-ASCII (letters, digits, punctuation, shifted symbols) "just works" without any custom
 * char→keycode mapping. The HID layer then turns each KeyEvent into a scancode + modifier byte.
 *
 * [getEvents] returns null if *any* char in the input isn't representable. For the v1 use case
 * (ASCII passwords) that won't happen; we return null in that case so callers can surface an error.
 */
object StringTyper {

    /**
     * Type [text] into [output], pacing events with [delayMs] between each.
     *
     * @return true if the full string was typed, false if [KeyCharacterMap] couldn't synthesize it.
     */
    suspend fun type(text: String, output: KeyOutput, delayMs: Long = 12L): Boolean =
        withContext(Dispatchers.Default) {
            val kcm = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
            val events = kcm.getEvents(text.toCharArray()) ?: return@withContext false
            for (event in events) {
                output.sendKey(event)
                delay(delayMs)
            }
            true
        }
}
