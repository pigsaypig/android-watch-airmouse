package com.pigsaypig.airmouse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parses the HID descriptor so a malformed one is caught before anyone re-pairs. */
class HidReportsTest {

    /** Bits per report ID, and collection balance, from a minimal HID item parser. */
    private fun parse(desc: ByteArray): Pair<Map<Int, Int>, Int> {
        val bits = HashMap<Int, Int>()
        var reportId = 0
        var size = 0
        var count = 0
        var depth = 0
        var maxDepth = 0
        var i = 0
        while (i < desc.size) {
            val prefix = desc[i].toInt() and 0xFF
            val len = when (prefix and 0x03) { 3 -> 4; else -> prefix and 0x03 }
            var value = 0
            for (k in 0 until len) value = value or ((desc[i + 1 + k].toInt() and 0xFF) shl (8 * k))
            when (prefix and 0xFC) {
                0x84 -> reportId = value
                0x74 -> size = value
                0x94 -> count = value
                0x80 -> bits[reportId] = (bits[reportId] ?: 0) + size * count // Input
                0xA0 -> { depth++; maxDepth = maxOf(maxDepth, depth) }
                0xC0 -> { depth--; assertTrue("unbalanced End Collection at $i", depth >= 0) }
            }
            i += 1 + len
        }
        assertEquals("collections not closed", 0, depth)
        return bits to maxDepth
    }

    @Test
    fun descriptorIsWellFormed() {
        val (bits, depth) = parse(HidReports.descriptor)
        assertEquals(2, depth)
        assertEquals(setOf(HidReports.REL_ID, HidReports.ABS_ID), bits.keys)
        bits.forEach { (id, b) -> assertEquals("report $id not whole bytes", 0, b % 8) }
        assertEquals(HidReports.REL_SIZE * 8, bits[HidReports.REL_ID])
        assertEquals(HidReports.ABS_SIZE * 8, bits[HidReports.ABS_ID])
    }

    @Test
    fun reportOneIsUnchanged() {
        // Byte-for-byte the v0.1 relative mouse collection (pairs made before stay valid).
        val v01 = intArrayOf(
            0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x85, 0x01, 0x09, 0x01, 0xA1, 0x00,
            0x05, 0x09, 0x19, 0x01, 0x29, 0x03, 0x15, 0x00, 0x25, 0x01,
            0x95, 0x03, 0x75, 0x01, 0x81, 0x02, 0x95, 0x01, 0x75, 0x05, 0x81, 0x03,
            0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x38,
            0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x03, 0x81, 0x06, 0xC0, 0xC0
        ).map { it.toByte() }
        assertEquals(v01, HidReports.descriptor.take(v01.size))
    }

    @Test
    fun reportBuildersMatchSizes() {
        assertEquals(HidReports.REL_SIZE, HidReports.relative(1, 5, -5, 1).size)
        assertEquals(HidReports.ABS_SIZE, HidReports.absolute(0.5f, 0.5f).size)
        assertEquals(HidReports.REL_SIZE, HidReports.sizeOf(HidReports.REL_ID))
        assertEquals(HidReports.ABS_SIZE, HidReports.sizeOf(HidReports.ABS_ID))
    }

    @Test
    fun centerIsMidRangeLittleEndian() {
        val r = HidReports.absolute(0.5f, 0.5f)
        val x = (r[1].toInt() and 0xFF) or ((r[2].toInt() and 0xFF) shl 8)
        val y = (r[3].toInt() and 0xFF) or ((r[4].toInt() and 0xFF) shl 8)
        assertEquals(16383, x)
        assertEquals(16383, y)
        assertEquals(0, r[0].toInt())
    }
}
