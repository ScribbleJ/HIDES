package com.scribblej.hides.hid

/**
 * Pure state machine for the 6-key rollover HID keyboard report. No Android deps — all logic
 * is testable directly.
 */
class HidKeyboardState(private val maxKeys: Int = 6) {

    val held: IntArray = IntArray(maxKeys)
    var modifier: Int = 0

    enum class Action { DOWN, UP }

    /** Apply a key event. Returns true if [held]/[modifier] changed and a report should be emitted. */
    fun apply(action: Action, usage: Int, newModifier: Int): Boolean {
        val modifierChanged = modifier != newModifier
        modifier = newModifier
        val slotsChanged = when (action) {
            Action.DOWN -> {
                if (held.contains(usage)) false
                else {
                    val slot = held.indexOf(0)
                    if (slot < 0) false  // 6-key rollover overflow
                    else { held[slot] = usage; true }
                }
            }
            Action.UP -> {
                val slot = held.indexOf(usage)
                if (slot < 0) false
                else { held[slot] = 0; true }
            }
        }
        return slotsChanged || modifierChanged
    }

    /** Clear all state. Callers typically follow with an emit of a zero report. */
    fun reset() {
        for (i in held.indices) held[i] = 0
        modifier = 0
    }
}
