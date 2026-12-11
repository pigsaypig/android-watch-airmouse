package com.pigsaypig.airmouse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MotionEngineTest {

    private class Recorder : MotionEngine.Sink {
        var dx = 0
        var dy = 0
        val clicks = ArrayList<Int>()
        val scrolls = ArrayList<Int>()
        override fun move(dx: Int, dy: Int) { this.dx += dx; this.dy += dy }
        override fun click(button: Int) { clicks += button }
        override fun scroll(steps: Int) { scrolls += steps }
    }

    private lateinit var rec: Recorder
    private lateinit var eng: MotionEngine
    private var t = 0.0

    /** 200 Hz: one gyro + one accel sample every 5 ms. Watch face up, palm down. */
    private fun step(
        wx: Float = 0f, wy: Float = 0f, wz: Float = 0f,
        ax: Float = 0f, ay: Float = 0f, az: Float = 9.81f,
    ) {
        t += 5.0
        eng.onAccel(t, ax, ay, az)
        eng.onGyro(t, wx, wy, wz)
    }

    private fun still(ms: Int) = repeat(ms / 5) { step() }

    private fun pinch() {
        step(az = 9.81f + 8f) // sharp spike
        step()
    }

    @Before
    fun setUp() {
        rec = Recorder()
        eng = MotionEngine(MotionSettings(), rec)
        eng.onGravity(0f, 0f, 9.81f)
        eng.pointing = true
        still(100)
    }

    @Test
    fun turningLeftMovesPointerLeft() {
        repeat(100) { step(wz = 0.5f) } // 0.5 s, CCW seen from above = turn left
        still(100)
        assertTrue("dx=${rec.dx}", rec.dx < -100)
        assertTrue("dy=${rec.dy}", kotlin.math.abs(rec.dy) < 5)
    }

    @Test
    fun pointingDownMovesPointerDown() {
        // Rotation about +Y (toward 12 o'clock / left of user) tips the hand down.
        repeat(100) { step(wy = 0.5f) }
        still(100)
        assertTrue("dy=${rec.dy}", rec.dy > 100)
    }

    @Test
    fun invertXFlipsDirection() {
        eng.settings.invertX = true
        repeat(100) { step(wz = 0.5f) }
        still(100)
        assertTrue(rec.dx > 100)
    }

    @Test
    fun restingNoiseDoesNotMove() {
        repeat(400) { i -> step(wz = if (i % 2 == 0) 0.01f else -0.01f) }
        assertEquals(0, rec.dx)
        assertEquals(0, rec.dy)
    }

    @Test
    fun slowMotionAccumulatesFractions() {
        // 0.05 rad/s for 2 s: less than 1 count per report, must still add up.
        repeat(400) { step(wz = 0.05f) }
        still(100)
        assertTrue("dx=${rec.dx}", rec.dx < -30)
    }

    @Test
    fun singlePinchIsLeftClickAfterWindow() {
        pinch()
        still(100)
        assertTrue(rec.clicks.isEmpty()) // still waiting for a possible 2nd pinch
        still(300)
        assertEquals(listOf(MotionEngine.LEFT), rec.clicks)
    }

    @Test
    fun doublePinchIsRightClick() {
        pinch()
        still(180)
        pinch()
        still(500)
        assertEquals(listOf(MotionEngine.RIGHT), rec.clicks)
    }

    @Test
    fun twoSlowPinchesAreTwoLeftClicks() {
        pinch()
        still(500)
        pinch()
        still(500)
        assertEquals(listOf(MotionEngine.LEFT, MotionEngine.LEFT), rec.clicks)
    }

    @Test
    fun pinchCancelsJerkMotion() {
        // Pointer motion that coincides with the pinch must not reach the host.
        repeat(4) { step(wz = 2f) }
        step(wz = 2f, az = 9.81f + 8f)
        repeat(10) { step(wz = 2f) } // within freeze window
        still(100)
        assertEquals(0, rec.dx)
        assertEquals(1, eng.pinchCount)
    }

    @Test
    fun noClicksWhenNotPointing() {
        eng.pointing = false
        pinch()
        still(500)
        assertTrue(rec.clicks.isEmpty())
        assertEquals(1, eng.pinchCount)
    }

    @Test
    fun outwardTurnScrollsUpOnceAndReturnIsIgnored() {
        repeat(20) { step(wx = -9f) } // outward flick
        repeat(10) { step() }
        repeat(20) { step(wx = 9f) }  // coming back
        still(400)
        assertEquals(listOf(1), rec.scrolls)
        assertTrue(rec.clicks.isEmpty())
        assertEquals(0, rec.dx)
    }

    @Test
    fun inwardTurnScrollsDown() {
        repeat(20) { step(wx = 9f) }
        still(400)
        assertEquals(listOf(-1), rec.scrolls)
    }

    @Test
    fun repeatedTurnsScrollRepeatedly() {
        repeat(3) {
            repeat(20) { step(wx = -9f) }
            still(300)
            repeat(10) { step(wx = 3f) } // slow return, below threshold
            still(800)
        }
        assertEquals(listOf(1, 1, 1), rec.scrolls)
    }

    @Test
    fun pinchDuringTurnIgnored() {
        repeat(5) { step(wx = -9f) }
        step(wx = -9f, az = 9.81f + 8f)
        still(500)
        assertEquals(0, eng.pinchCount)
    }

    @Test
    fun thumbUpOrientationStillMapsYawToHorizontal() {
        // Face pointing sideways: gravity along device Y.
        eng.onGravity(0f, 9.81f, 0f)
        repeat(100) {
            t += 5.0
            eng.onAccel(t, 0f, 9.81f, 0f)
            eng.onGyro(t, 0f, 0.5f, 0f) // rotation about vertical
        }
        repeat(20) { t += 5.0; eng.onAccel(t, 0f, 9.81f, 0f); eng.onGyro(t, 0f, 0f, 0f) }
        assertTrue("dx=${rec.dx}", kotlin.math.abs(rec.dx) > 100)
        assertTrue("dy=${rec.dy}", kotlin.math.abs(rec.dy) < 5)
    }

    @Test
    fun screenTouchIsNotAPinchAndFreezesPointer() {
        eng.setTouch(true, t)
        step(wz = 2f, az = 9.81f + 15f) // finger presses screen
        repeat(20) { step(wz = 2f) }
        eng.setTouch(false, t)
        step(wz = 2f, az = 9.81f - 15f) // finger lifts: jolt
        repeat(10) { step(wz = 2f) }    // still inside the 200 ms suppress window
        still(600)
        assertTrue(rec.clicks.isEmpty())
        assertEquals(0, eng.pinchCount)
        assertEquals(0, rec.dx)
    }

    @Test
    fun touchDropsPendingClick() {
        pinch()
        still(50)
        eng.setTouch(true, t)
        still(100)
        eng.setTouch(false, t)
        still(500)
        assertTrue(rec.clicks.isEmpty())
    }

    @Test
    fun pinchesWorkAgainAfterTouch() {
        eng.setTouch(true, t)
        still(50)
        eng.setTouch(false, t)
        still(300)
        pinch()
        still(500)
        assertEquals(listOf(MotionEngine.LEFT), rec.clicks)
    }

    @Test
    fun fastOutSlowBackReturnsToStart() {
        // 0.5 rad right quickly (2 rad/s), then back slowly (0.25 rad/s).
        repeat(50) { step(wz = -2f) }
        still(100)
        val out = rec.dx
        assertTrue("out=$out", out > 500)
        repeat(400) { step(wz = 0.25f) }
        still(100)
        assertTrue("net=${rec.dx} out=$out", kotlin.math.abs(rec.dx) <= out * 0.03)
    }

    @Test
    fun distanceIsProportionalToAngleNotSpeed() {
        repeat(50) { step(wz = 2f) }    // 0.5 rad fast
        still(100)
        val fast = -rec.dx
        rec.dx = 0
        repeat(400) { step(wz = 0.25f) } // 0.5 rad slow
        still(100)
        val slow = -rec.dx
        assertTrue("fast=$fast slow=$slow", kotlin.math.abs(fast - slow) <= fast * 0.03)
    }

    @Test
    fun suggestThreshold() {
        assertNull(MotionEngine.suggestPinchThreshold(0.5f, listOf(5f, 6f)))
        val thr = MotionEngine.suggestPinchThreshold(0.5f, listOf(5f, 6f, 7f, 8f, 9f))
        assertNotNull(thr)
        assertTrue(thr!! > 1f && thr < 5f)
    }
}
