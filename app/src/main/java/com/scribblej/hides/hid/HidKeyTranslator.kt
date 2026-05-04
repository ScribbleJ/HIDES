package com.scribblej.hides.hid

import android.view.KeyEvent

/**
 * Android KeyEvent keycode → HID Usage ID (Keyboard/Keypad page 0x07) translation.
 *
 * Pure integer API so the whole thing is unit-testable without an Android runtime — the tests
 * use the compile-time KeyEvent.KEYCODE_* constants directly.
 *
 * Modifier keys (shift/ctrl/alt/gui) are intentionally NOT in the keycode map — they belong in
 * the HID modifier byte, not the 6-key rollover array. Use [modifierFromMetaState] for that.
 */
object HidKeyTranslator {

    /** Returns the HID Usage ID for [keyCode], or null if it's unmapped or a modifier key. */
    fun usageFromKeyCode(keyCode: Int): Int? = keyMap[keyCode]

    /** True if this is a shift/ctrl/alt/meta key — don't put it in the held-keys array. */
    fun isModifierKey(keyCode: Int): Boolean = keyCode in modifierKeys

    /**
     * Derive the HID modifier byte from an Android KeyEvent.metaState bitfield. Left/right
     * variants map to distinct HID bits; if only the aggregate "-ON" bit is set (without
     * left/right), default to the left variant.
     */
    fun modifierFromMetaState(metaState: Int): Int {
        var m = 0
        m = m or pick(metaState, KeyEvent.META_SHIFT_LEFT_ON, KeyEvent.META_SHIFT_RIGHT_ON, KeyEvent.META_SHIFT_ON, LSHIFT, RSHIFT)
        m = m or pick(metaState, KeyEvent.META_CTRL_LEFT_ON,  KeyEvent.META_CTRL_RIGHT_ON,  KeyEvent.META_CTRL_ON,  LCTRL,  RCTRL)
        m = m or pick(metaState, KeyEvent.META_ALT_LEFT_ON,   KeyEvent.META_ALT_RIGHT_ON,   KeyEvent.META_ALT_ON,   LALT,   RALT)
        m = m or pick(metaState, KeyEvent.META_META_LEFT_ON,  KeyEvent.META_META_RIGHT_ON,  KeyEvent.META_META_ON,  LGUI,   RGUI)
        return m
    }

    // HID modifier byte bits.
    const val LCTRL  = 0x01
    const val LSHIFT = 0x02
    const val LALT   = 0x04
    const val LGUI   = 0x08
    const val RCTRL  = 0x10
    const val RSHIFT = 0x20
    const val RALT   = 0x40
    const val RGUI   = 0x80

    private fun pick(meta: Int, leftMask: Int, rightMask: Int, aggMask: Int, leftBit: Int, rightBit: Int): Int {
        val left  = meta and leftMask  != 0
        val right = meta and rightMask != 0
        val agg   = meta and aggMask   != 0
        var out = 0
        if (left)  out = out or leftBit
        if (right) out = out or rightBit
        if (agg && !left && !right) out = out or leftBit
        return out
    }

    private val modifierKeys = setOf(
        KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT,
        KeyEvent.KEYCODE_CTRL_LEFT,  KeyEvent.KEYCODE_CTRL_RIGHT,
        KeyEvent.KEYCODE_ALT_LEFT,   KeyEvent.KEYCODE_ALT_RIGHT,
        KeyEvent.KEYCODE_META_LEFT,  KeyEvent.KEYCODE_META_RIGHT,
    )

    private val keyMap: Map<Int, Int> = buildMap {
        // Letters
        for (i in 0..25) put(KeyEvent.KEYCODE_A + i, 0x04 + i)

        // Digits 1..9 then 0
        put(KeyEvent.KEYCODE_1, 0x1E); put(KeyEvent.KEYCODE_2, 0x1F); put(KeyEvent.KEYCODE_3, 0x20)
        put(KeyEvent.KEYCODE_4, 0x21); put(KeyEvent.KEYCODE_5, 0x22); put(KeyEvent.KEYCODE_6, 0x23)
        put(KeyEvent.KEYCODE_7, 0x24); put(KeyEvent.KEYCODE_8, 0x25); put(KeyEvent.KEYCODE_9, 0x26)
        put(KeyEvent.KEYCODE_0, 0x27)

        // Whitespace + editing
        put(KeyEvent.KEYCODE_ENTER,       0x28)
        put(KeyEvent.KEYCODE_ESCAPE,      0x29)
        put(KeyEvent.KEYCODE_DEL,         0x2A) // Android "DEL" = backspace
        put(KeyEvent.KEYCODE_TAB,         0x2B)
        put(KeyEvent.KEYCODE_SPACE,       0x2C)

        // Punctuation (US layout)
        put(KeyEvent.KEYCODE_MINUS,         0x2D)
        put(KeyEvent.KEYCODE_EQUALS,        0x2E)
        put(KeyEvent.KEYCODE_LEFT_BRACKET,  0x2F)
        put(KeyEvent.KEYCODE_RIGHT_BRACKET, 0x30)
        put(KeyEvent.KEYCODE_BACKSLASH,     0x31)
        put(KeyEvent.KEYCODE_SEMICOLON,     0x33)
        put(KeyEvent.KEYCODE_APOSTROPHE,    0x34)
        put(KeyEvent.KEYCODE_GRAVE,         0x35)
        put(KeyEvent.KEYCODE_COMMA,         0x36)
        put(KeyEvent.KEYCODE_PERIOD,        0x37)
        put(KeyEvent.KEYCODE_SLASH,         0x38)
        put(KeyEvent.KEYCODE_CAPS_LOCK,     0x39)

        // F-keys
        for (i in 0..11) put(KeyEvent.KEYCODE_F1 + i, 0x3A + i)

        // Navigation
        put(KeyEvent.KEYCODE_SYSRQ,        0x46) // Android SYSRQ = PrintScreen
        put(KeyEvent.KEYCODE_SCROLL_LOCK,  0x47)
        put(KeyEvent.KEYCODE_BREAK,        0x48) // Pause
        put(KeyEvent.KEYCODE_INSERT,       0x49)
        put(KeyEvent.KEYCODE_MOVE_HOME,    0x4A)
        put(KeyEvent.KEYCODE_PAGE_UP,      0x4B)
        put(KeyEvent.KEYCODE_FORWARD_DEL,  0x4C)
        put(KeyEvent.KEYCODE_MOVE_END,     0x4D)
        put(KeyEvent.KEYCODE_PAGE_DOWN,    0x4E)

        // Arrows
        put(KeyEvent.KEYCODE_DPAD_RIGHT, 0x4F)
        put(KeyEvent.KEYCODE_DPAD_LEFT,  0x50)
        put(KeyEvent.KEYCODE_DPAD_DOWN,  0x51)
        put(KeyEvent.KEYCODE_DPAD_UP,    0x52)
    }
}
