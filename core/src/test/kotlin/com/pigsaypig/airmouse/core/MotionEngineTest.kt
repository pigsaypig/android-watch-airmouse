package com.pigsaypig.airmouse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class MotionEngineTest {

    private class Recorder : MotionEngine.Sink {
        var dx = 0
        var dy = 0
        val clicks = ArrayList<Int>()
        val scrolls = ArrayList<Int>()
        var centers = 0
        override fun move(dx: Int, dy: Int) { this.dx += dx; this.dy += dy }
        override fun click(button: Int) { clicks += button }
        override fun scroll(steps: Int) { scrolls += steps }
        override fun center() { centers++ }
    }

    private lateinit var rec: Recorder
    private lateinit var eng: MotionEngine
    private var t = 0.0
    /** Current "up" (gravity) vector in device frame, m/s². */
    private var g = floatArrayOf(0f, 0f, 9.81f)

    /** 200 Hz: one gravity + accel + gyro sample every 5 ms. */
    private fun step(
        wx: Float = 0f, wy: Float = 0f, wz: Float = 0f,
        jolt: FloatArray? = null,
    ) {
        t += 5.0
        eng.onGravity(g[0], g[1], g[2])
        val a = if (jolt == null) g else floatArrayOf(g[0] + jolt[0], g[1] + jolt[1], g[2] + jolt[2])
        eng.onAccel(t, a[0], a[1], a[2])
        eng.onGyro(t, wx, wy, wz)
    }

    private fun still(ms: Int) = repeat(ms / 5) { step() }

    /** A sharp, short tap (default along Z, like a pinch). */
    private fun pinch(dir: FloatArray = floatArrayOf(0f, 0f, 8f)) {
        step(jolt = dir)
        step()
    }

    /** Wrist roll from face-up, in degrees (negative = outward on a left wrist). */
    private fun roll(deg: Double) {
        val r = Math.toRadians(deg)
        g = floatArrayOf(0f, (9.81 * sin(r)).toFloat(), (9.81 * cos(r)).toFloat())
    }

    @Before
    fun setUp() {
        rec = Recorder()
        eng = MotionEngine(MotionSettings(), rec)
        g = floatArrayOf(0f, 0f, 9.81f)
        eng.pointing = true
        still(1200) // past the neutral-learning grace period
    }

    // ------------------------------------------------------------ pointer

    @Test
    fun turningLeftMovesPointerLeft() {
        repeat(100) { step(wz = 0.5f) } // CCW seen from above = turn left
        still(100)
        assertTrue("dx=${rec.dx}", rec.dx < -100)
        assertTrue("dy=${rec.dy}", abs(rec.dy) < 5)
    }

    @Test
    fun pointingDownMovesPointerDown() {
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
        repeat(400) { step(wz = 0.05f) }
        still(100)
        assertTrue("dx=${rec.dx}", rec.dx < -30)
    }

    @Test
    fun fastOutSlowBackReturnsToStart() {
        repeat(50) { step(wz = -2f) }
        still(100)
        val out = rec.dx
        assertTrue("out=$out", out > 500)
        repeat(400) { step(wz = 0.25f) }
        still(100)
        assertTrue("net=${rec.dx} out=$out", abs(rec.dx) <= out * 0.03)
    }

    @Test
    fun thumbUpOrientationStillMapsYawToHorizontal() {
        // Start pointing in a thumb-up pose (face sideways): gravity along device Y.
        eng.pointing = false
        g = floatArrayOf(0f, 9.81f, 0f)
        eng.pointing = true
        still(1200)
        repeat(100) { step(wy = 0.5f) } // rotation about vertical
        still(100)
        assertTrue("dx=${rec.dx}", abs(rec.dx) > 100)
        assertTrue("dy=${rec.dy}", abs(rec.dy) < 5)
    }

    // ------------------------------------------------------- pinch bursts

    private fun burst(n: Int, gapMs: Int = 200) {
        repeat(n) { i ->
            pinch()
            if (i < n - 1) still(gapMs - 10)
        }
        still(600)
    }

    @Test fun onePinchIsLeftClick() { burst(1); assertEquals(listOf(MotionEngine.LEFT), rec.clicks) }

    @Test fun twoPinchesAreRightClick() { burst(2); assertEquals(listOf(MotionEngine.RIGHT), rec.clicks) }

    @Test fun threePinchesDoNothing() { burst(3); assertTrue(rec.clicks.isEmpty()); assertEquals(0, rec.centers) }

    @Test fun fourPinchesDoNothing() { burst(4); assertTrue(rec.clicks.isEmpty()); assertEquals(0, rec.centers) }

    @Test fun fivePinchesCenter() { burst(5); assertTrue(rec.clicks.isEmpty()); assertEquals(1, rec.centers) }

    @Test fun sixPinchesStillCenter() { burst(6); assertTrue(rec.clicks.isEmpty()); assertEquals(1, rec.centers) }

    @Test
    fun leftClickWaitsForBurstToEnd() {
        pinch()
        still(100)
        assertTrue(rec.clicks.isEmpty())
        still(400)
        assertEquals(listOf(MotionEngine.LEFT), rec.clicks)
    }

    @Test
    fun twoSlowPinchesAreTwoLeftClicks() {
        burst(1)
        burst(1)
        assertEquals(listOf(MotionEngine.LEFT, MotionEngine.LEFT), rec.clicks)
    }

    @Test
    fun pinchCancelsJerkMotion() {
        repeat(4) { step(wz = 2f) }
        step(wz = 2f, jolt = floatArrayOf(0f, 0f, 8f))
        repeat(10) { step(wz = 2f) }
        still(100)
        assertEquals(0, rec.dx)
        assertEquals(1, eng.pinchCount)
    }

    @Test
    fun noClicksWhenNotPointing() {
        eng.pointing = false
        pinch()
        still(600)
        assertTrue(rec.clicks.isEmpty())
        assertEquals(1, eng.pinchCount)
    }

    // ----------------------------------------------- pinch rejection rules

    @Test
    fun joltAfterOtherActivityIsRejected() {
        repeat(10) { i -> step(jolt = floatArrayOf(0f, 0f, if (i % 2 == 0) 3f else 0f)) }
        pinch()
        still(600)
        assertEquals(0, eng.pinchCount)
        assertEquals("busy before", eng.lastEvent?.verdict)
    }

    @Test
    fun longShakeIsRejected() {
        repeat(14) { i -> step(jolt = floatArrayOf(0f, 0f, if (i % 2 == 0) 8f else 0f)) }
        still(600)
        assertEquals(0, eng.pinchCount)
        assertEquals("too long", eng.lastEvent?.verdict)
    }

    @Test
    fun joltWithWristRotationIsRejected() {
        step(wx = 5f)
        step(wx = 5f, jolt = floatArrayOf(0f, 0f, 8f))
        repeat(4) { step(wx = 5f) }
        still(600)
        assertEquals(0, eng.pinchCount)
        assertEquals("wrist moved", eng.lastEvent?.verdict)
    }

    @Test
    fun joltInWrongDirectionIsRejected() {
        eng.settings.pinchDir = floatArrayOf(0f, 0f, 1f)
        pinch(floatArrayOf(8f, 0f, 0f))
        still(600)
        assertEquals(0, eng.pinchCount)
        assertEquals("wrong direction", eng.lastEvent?.verdict)
        pinch(floatArrayOf(0f, 0f, -8f)) // opposite sign is the same axis: fine
        still(600)
        assertEquals(1, eng.pinchCount)
    }

    // -------------------------------------------------------- screen touch

    @Test
    fun screenTouchIsNotAPinchAndFreezesPointer() {
        eng.setTouch(true, t)
        step(wz = 2f, jolt = floatArrayOf(0f, 0f, 15f))
        repeat(20) { step(wz = 2f) }
        eng.setTouch(false, t)
        step(wz = 2f, jolt = floatArrayOf(0f, 0f, -15f))
        repeat(10) { step(wz = 2f) }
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
        still(600)
        assertTrue(rec.clicks.isEmpty())
    }

    // -------------------------------------------------------------- scroll

    @Test
    fun holdingWristOutwardKeepsScrollingUpUntilBack() {
        roll(-50.0)
        still(1000)
        val n = rec.scrolls.size
        assertTrue("n=$n", n in 4..12)
        assertTrue(rec.scrolls.all { it == 1 })
        roll(0.0)
        still(1000)
        assertEquals(n, rec.scrolls.size) // stopped
        assertEquals(0, rec.dx)
        assertEquals(0, rec.dy)
    }

    @Test
    fun holdingWristInwardScrollsDown() {
        roll(50.0)
        still(1000)
        assertTrue(rec.scrolls.isNotEmpty())
        assertTrue(rec.scrolls.all { it == -1 })
    }

    @Test
    fun furtherTurnScrollsFaster() {
        roll(-40.0); still(2000)
        val slow = rec.scrolls.size
        roll(0.0); still(1000)
        rec.scrolls.clear()
        roll(-90.0); still(2000)
        assertTrue("slow=$slow fast=${rec.scrolls.size}", rec.scrolls.size > slow * 1.5)
    }

    @Test
    fun briefWristFlickDoesNotScroll() {
        roll(-60.0); still(100)
        roll(0.0); still(1000)
        assertTrue(rec.scrolls.isEmpty())
    }

    @Test
    fun smallTiltDoesNotScroll() {
        roll(-20.0)
        still(3000)
        assertTrue(rec.scrolls.isEmpty())
    }

    @Test
    fun neutralIsLearnedNotAssumed() {
        // Pointing pose is thumb-up (face sideways): that is neutral, not a scroll.
        eng.pointing = false
        roll(-90.0)
        eng.pointing = true
        still(3000)
        assertTrue(rec.scrolls.isEmpty())
        // Turning further outward (face down) scrolls up.
        roll(-150.0)
        still(1000)
        assertTrue(rec.scrolls.isNotEmpty())
        assertTrue(rec.scrolls.all { it == 1 })
    }

    @Test
    fun invertScroll() {
        eng.settings.invertScroll = true
        roll(-50.0)
        still(1000)
        assertTrue(rec.scrolls.isNotEmpty())
        assertTrue(rec.scrolls.all { it == -1 })
    }

    @Test
    fun noPinchesWhileScrolling() {
        roll(-50.0)
        still(500)
        val before = eng.pinchCount
        pinch()
        still(600)
        assertEquals(before, eng.pinchCount)
        assertTrue(rec.clicks.isEmpty())
    }

    // --------------------------------------------------------- calibration

    @Test
    fun suggestThreshold() {
        assertNull(MotionEngine.suggestPinchThreshold(0.5f, listOf(5f, 6f)))
        val thr = MotionEngine.suggestPinchThreshold(0.5f, listOf(5f, 6f, 7f, 8f, 9f))
        assertNotNull(thr)
        assertTrue(thr!! > 1f && thr < 5f)
    }

    @Test
    fun suggestDirectionFromConsistentPinches() {
        val dirs = listOf(
            floatArrayOf(0.1f, 0f, 1f), floatArrayOf(-0.1f, 0.1f, -1f),
            floatArrayOf(0f, -0.1f, 1f), floatArrayOf(0.05f, 0.05f, 1f),
        ).map { MotionEngine.normalized(it)!! }
        val r = MotionEngine.suggestDirection(dirs)
        assertNotNull(r)
        assertTrue(abs(r!!.first[2]) > 0.95f)
        assertTrue(r.second in 0.5f..0.9f)
    }

    @Test
    fun noDirectionFromScatteredPinches() {
        val dirs = listOf(floatArrayOf(1f, 0f, 0f), floatArrayOf(0f, 1f, 0f), floatArrayOf(0f, 0f, 1f))
        assertNull(MotionEngine.suggestDirection(dirs))
    }

    @Test
    fun calibrationRecordsPinchFeatures() {
        eng.calibrationMin = 1f
        eng.calibrating = true
        repeat(5) { pinch(); still(300) }
        eng.calibrating = false
        assertEquals(5, eng.calibrationSamples.size)
        assertTrue(eng.calibrationSamples.all { abs(it.dir[2]) > 0.9f })
        assertTrue(rec.clicks.isEmpty())
    }
}
