package com.pigsaypig.airmouse.core

/**
 * HID report descriptor and report builders.
 *
 * Report 1: relative mouse (3 buttons, X, Y, wheel), unchanged since v0.1.
 * Report 2: absolute pointer (16-bit X/Y, 0..32767). Currently unused (the
 *           centre gesture was dropped); kept so hosts paired with v0.4
 *           don't have to re-pair.
 *
 * Hosts cache the descriptor at pairing: changing it requires re-pairing.
 */
object HidReports {
    const val REL_ID = 1
    const val ABS_ID = 2
    const val REL_SIZE = 4
    const val ABS_SIZE = 5
    const val ABS_MAX = 32767

    val descriptor: ByteArray = bytes(
        // ---- Report 1: relative mouse
        0x05, 0x01,       // Usage Page (Generic Desktop)
        0x09, 0x02,       // Usage (Mouse)
        0xA1, 0x01,       // Collection (Application)
        0x85, REL_ID,     //   Report ID (1)
        0x09, 0x01,       //   Usage (Pointer)
        0xA1, 0x00,       //   Collection (Physical)
        0x05, 0x09,       //     Usage Page (Buttons)
        0x19, 0x01,       //     Usage Minimum (1)
        0x29, 0x03,       //     Usage Maximum (3)
        0x15, 0x00,       //     Logical Minimum (0)
        0x25, 0x01,       //     Logical Maximum (1)
        0x95, 0x03,       //     Report Count (3)
        0x75, 0x01,       //     Report Size (1)
        0x81, 0x02,       //     Input (Data, Var, Abs)
        0x95, 0x01,       //     Report Count (1)
        0x75, 0x05,       //     Report Size (5)
        0x81, 0x03,       //     Input (Const) padding
        0x05, 0x01,       //     Usage Page (Generic Desktop)
        0x09, 0x30,       //     Usage (X)
        0x09, 0x31,       //     Usage (Y)
        0x09, 0x38,       //     Usage (Wheel)
        0x15, 0x81,       //     Logical Minimum (-127)
        0x25, 0x7F,       //     Logical Maximum (127)
        0x75, 0x08,       //     Report Size (8)
        0x95, 0x03,       //     Report Count (3)
        0x81, 0x06,       //     Input (Data, Var, Rel)
        0xC0,             //   End Collection
        0xC0,             // End Collection

        // ---- Report 2: absolute pointer
        0x05, 0x01,       // Usage Page (Generic Desktop)
        0x09, 0x02,       // Usage (Mouse)
        0xA1, 0x01,       // Collection (Application)
        0x85, ABS_ID,     //   Report ID (2)
        0x09, 0x01,       //   Usage (Pointer)
        0xA1, 0x00,       //   Collection (Physical)
        0x05, 0x09,       //     Usage Page (Buttons)
        0x19, 0x01,       //     Usage Minimum (1)
        0x29, 0x03,       //     Usage Maximum (3)
        0x15, 0x00,       //     Logical Minimum (0)
        0x25, 0x01,       //     Logical Maximum (1)
        0x95, 0x03,       //     Report Count (3)
        0x75, 0x01,       //     Report Size (1)
        0x81, 0x02,       //     Input (Data, Var, Abs)
        0x95, 0x01,       //     Report Count (1)
        0x75, 0x05,       //     Report Size (5)
        0x81, 0x03,       //     Input (Const) padding
        0x05, 0x01,       //     Usage Page (Generic Desktop)
        0x09, 0x30,       //     Usage (X)
        0x09, 0x31,       //     Usage (Y)
        0x16, 0x00, 0x00, //     Logical Minimum (0)
        0x26, 0xFF, 0x7F, //     Logical Maximum (32767)
        0x75, 0x10,       //     Report Size (16)
        0x95, 0x02,       //     Report Count (2)
        0x81, 0x02,       //     Input (Data, Var, Abs)
        0xC0,             //   End Collection
        0xC0              // End Collection
    )

    /** Payload for report 1 (without the report ID byte). */
    fun relative(buttons: Int, dx: Int, dy: Int, wheel: Int) = byteArrayOf(
        buttons.toByte(),
        dx.coerceIn(-127, 127).toByte(),
        dy.coerceIn(-127, 127).toByte(),
        wheel.coerceIn(-127, 127).toByte()
    )

    /** Payload for report 2: position as fractions of the screen (0..1). */
    fun absolute(fx: Float, fy: Float): ByteArray {
        val x = (fx.coerceIn(0f, 1f) * ABS_MAX).toInt()
        val y = (fy.coerceIn(0f, 1f) * ABS_MAX).toInt()
        return byteArrayOf(0, (x and 0xFF).toByte(), (x shr 8).toByte(), (y and 0xFF).toByte(), (y shr 8).toByte())
    }

    fun sizeOf(reportId: Int) = when (reportId) {
        REL_ID -> REL_SIZE
        ABS_ID -> ABS_SIZE
        else -> 0
    }

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
}
