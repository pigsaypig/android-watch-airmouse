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

/**
 * Default pose: left wrist, crown toward the hand, thumb up, watch face pointing
 * left (sideways). In device axes: X = forward (hand), Z = left, Y = down, so
 * "up" (gravity reading) is (0, -g, 0). Rotation about world-up is -Y; tipping
 * the hand down is rotation about world-left (+Z).
 */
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
    private var g = floatArrayOf(0f, -9.81f, 0f)
    private var elev = 0.0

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

    private fun pinch(dir: FloatArray = floatArrayOf(0f, 0f, 8f)) {
        step(jolt = dir)
        step()
    }

    private fun setElevation(deg: Double) {
        elev = deg
        val r = Math.toRadians(deg)
        g = floatArrayOf(0f, (-9.81 * cos(r)).toFloat(), (9.81 * sin(r)).toFloat())
    }

    /** Turn the face toward [deg] gradually (a real wrist doesn't teleport). */
    private fun tiltTo(deg: Double, ms: Int = 200) {
        val from = elev
        val n = ms / 5
        for (i in 1..n) {
            setElevation(from + (deg - from) * i / n)
            step()
        }
    }

    @Before
    fun setUp() {
        rec = Recorder()
        // Ceiling angle lowered from the 80° default so the tests can use moderate tilts.
        eng = MotionEngine(MotionSettings(scrollCeilingDeg = 35f), rec)
        setElevation(0.0)
        eng.pointing = true
        still(600)
    }

    // ------------------------------------------------------------ pointer

    @Test
    fun turningLeftMovesPointerLeft() {
        repeat(100) { step(wy = -0.5f) } // CCW about world-up
        still(100)
        assertTrue("dx=${rec.dx}", rec.dx < -100)
        assertTrue("dy=${rec.dy}", abs(rec.dy) < 5)
    }

    @Test
    fun tippingHandDownMovesPointerDown() {
        repeat(100) { step(wz = 0.5f) }
        still(100)
        assertTrue("dy=${rec.dy}", rec.dy > 100)
        assertTrue("dx=${rec.dx}", abs(rec.dx) < 5)
    }

    @Test
    fun rightHandFlipsVerticalOnly() {
        eng.settings.rightHand = true
        repeat(100) { step(wz = 0.5f) }
        repeat(100) { step(wy = -0.5f) }
        still(100)
        assertTrue("dy=${rec.dy}", rec.dy < -100)
        assertTrue("dx=${rec.dx}", rec.dx < -100)
    }

    @Test
    fun palmDownGripStillPoints() {
        eng.settings.scrollEnabled = false
        setElevation(90.0) // face up
        still(200)
        repeat(100) { step(wz = 0.5f) } // about world-up = device +Z here
        still(100)
        assertTrue("dx=${rec.dx}", rec.dx < -100)
    }

    @Test
    fun restingNoiseDoesNotMove() {
        repeat(400) { i -> step(wy = if (i % 2 == 0) 0.01f else -0.01f) }
        assertEquals(0, rec.dx)
        assertEquals(0, rec.dy)
    }

    @Test
    fun fastOutSlowBackReturnsToStart() {
        repeat(50) { step(wy = 2f) }
        still(100)
        val out = rec.dx
        assertTrue("out=$out", out > 500)
        repeat(400) { step(wy = -0.25f) }
        still(100)
        assertTrue("net=${rec.dx} out=$out", abs(rec.dx) <= out * 0.03)
    }

    // -------------------------------------------------------------- clicks

    @Test
    fun onePinchIsLeftClick() {
        pinch(); still(600)
        assertEquals(listOf(MotionEngine.LEFT), rec.clicks)
    }

    @Test
    fun twoQuickPinchesAreRightClick() {
        pinch(); still(190); pinch(); still(600)
        assertEquals(listOf(MotionEngine.RIGHT), rec.clicks)
    }

    @Test
    fun manySeparatePinchesAllClick() {
        repeat(10) { pinch(); still(600) }
        assertEquals(List(10) { MotionEngine.LEFT }, rec.clicks)
    }

    @Test
    fun quickRunOfPinchesNeverGoesSilent() {
        repeat(4) { pinch(); still(190) } // right, right
        still(600)
        pinch(); still(600)               // a lone pinch still clicks
        assertEquals(listOf(MotionEngine.RIGHT, MotionEngine.RIGHT, MotionEngine.LEFT), rec.clicks)
    }

    @Test
    fun pinchWhileSweepingPointerIsAccepted() {
        // Steady 2 rad/s pointing motion: the pinch adds little on top of it.
        repeat(40) { step(wy = 2f) }
        step(wy = 2f, jolt = floatArrayOf(0f, 0f, 8f))
        repeat(20) { step(wy = 2.2f) }
        still(600)
        assertEquals(1, eng.pinchCount)
        assertEquals(listOf(MotionEngine.LEFT), rec.clicks)
    }

    @Test
    fun joltWithSuddenWristRotationIsRejected() {
        eng.settings.strictWrist = true
        still(100)
        step(wx = 6f, jolt = floatArrayOf(0f, 0f, 8f))
        repeat(4) { step(wx = 6f) }
        still(600)
        assertEquals(0, eng.pinchCount)
        assertEquals("wrist moved", eng.lastEvent?.verdict)
        assertEquals(1, eng.rejections["wrist moved"])
    }

    @Test
    fun pinchDuringOrdinaryArmMovementIsAccepted() {
        eng.settings.strictSpike = true
        // This is what "busy before" used to wrongly reject: arm motion jitter
        // right up to the pinch.
        repeat(60) { i -> step(wy = 1f, jolt = floatArrayOf(0f, if (i % 2 == 0) 1f else 0f, 0f)) }
        step(wy = 1f, jolt = floatArrayOf(0f, 0f, 8f))
        repeat(20) { i -> step(wy = 1f, jolt = floatArrayOf(0f, if (i % 2 == 0) 1f else 0f, 0f)) }
        still(600)
        assertEquals(1, eng.pinchCount)
        assertEquals(listOf(MotionEngine.LEFT), rec.clicks)
    }

    @Test
    fun joltLostInHeavyShakingIsRejected() {
        eng.settings.strictSpike = true
        repeat(60) { i -> step(jolt = floatArrayOf(0f, if (i % 2 == 0) 3.5f else 0f, 0f)) }
        step(jolt = floatArrayOf(0f, 0f, 8f))
        still(600)
        assertEquals(0, eng.pinchCount)
        assertEquals(1, eng.rejections["in movement"])
    }

    @Test
    fun manyPinchesDuringPointingAllClick() {
        eng.settings.strictSpike = true
        // The v0.5 bug: after a few clicks, clicks stopped. Pinch repeatedly
        // while sweeping the pointer around.
        repeat(8) { k ->
            repeat(80) { i -> step(wy = if (k % 2 == 0) 1.5f else -1.5f,
                jolt = floatArrayOf(0f, if (i % 2 == 0) 0.8f else 0f, 0f)) }
            step(jolt = floatArrayOf(0f, 0f, 8f))
            still(600)
        }
        assertEquals(List(8) { MotionEngine.LEFT }, rec.clicks)
    }

    @Test
    fun percentileOfNoise() {
        val v = (1..100).map { it.toFloat() }
        assertEquals(95f, MotionEngine.percentile(v, 0.95f), 1f)
        assertEquals(0f, MotionEngine.percentile(emptyList(), 0.95f))
    }

    @Test
    fun longShakeIsRejected() {
        eng.settings.strictShort = true
        repeat(14) { i -> step(jolt = floatArrayOf(0f, 0f, if (i % 2 == 0) 8f else 0f)) }
        still(600)
        assertEquals(0, eng.pinchCount)
        assertEquals("too long", eng.lastEvent?.verdict)
    }

    @Test
    fun joltInWrongDirectionIsRejected() {
        eng.settings.strictDirection = true
        eng.settings.pinchDir = floatArrayOf(0f, 0f, 1f)
        pinch(floatArrayOf(8f, 0f, 0f))
        still(600)
        assertEquals(0, eng.pinchCount)
        assertEquals("wrong direction", eng.lastEvent?.verdict)
        pinch(floatArrayOf(0f, 0f, -8f))
        still(600)
        assertEquals(1, eng.pinchCount)
    }

    @Test
    fun pinchCancelsJerkMotion() {
        repeat(4) { step(wy = 2f) }
        step(wy = 2f, jolt = floatArrayOf(0f, 0f, 8f))
        repeat(10) { step(wy = 2f) }
        still(100)
        assertEquals(0, rec.dx)
    }

    @Test
    fun noClicksWhenNotPointing() {
        eng.pointing = false
        pinch(); still(600)
        assertTrue(rec.clicks.isEmpty())
        assertEquals(1, eng.pinchCount)
    }

    @Test
    fun screenTouchIsNotAPinch() {
        eng.setTouch(true, t)
        step(jolt = floatArrayOf(0f, 0f, 15f))
        repeat(20) { step(wy = 2f) }
        eng.setTouch(false, t)
        step(jolt = floatArrayOf(0f, 0f, -15f))
        still(600)
        assertTrue(rec.clicks.isEmpty())
        assertEquals(0, eng.pinchCount)
        assertEquals(0, rec.dx)
    }

    @Test
    fun pinchesWorkAgainAfterTouch() {
        eng.setTouch(true, t); still(50); eng.setTouch(false, t); still(300)
        pinch(); still(600)
        assertEquals(listOf(MotionEngine.LEFT), rec.clicks)
    }

    // -------------------------------------------------------------- scroll

    @Test
    fun faceTowardCeilingScrollsDownWhileHeld() {
        tiltTo(50.0)
        still(1000)
        val n = rec.scrolls.size
        assertTrue("n=$n", n in 4..15)
        assertTrue(rec.scrolls.all { it == -1 })
        tiltTo(0.0)
        still(1000)
        val after = rec.scrolls.size
        still(1000)
        assertEquals(after, rec.scrolls.size) // stopped
        assertEquals(0, rec.dx)
        assertEquals(0, rec.dy)
    }

    @Test
    fun faceTowardFloorScrollsUp() {
        tiltTo(-50.0)
        still(1000)
        assertTrue(rec.scrolls.isNotEmpty())
        assertTrue(rec.scrolls.all { it == 1 })
    }

    @Test
    fun separateCeilingAndFloorAngles() {
        eng.settings.scrollCeilingDeg = 60f
        tiltTo(45.0); still(1000)
        assertTrue(rec.scrolls.isEmpty())
        tiltTo(0.0); still(500)
        tiltTo(-45.0); still(1000)
        assertTrue(rec.scrolls.isNotEmpty())
    }

    @Test
    fun furtherTiltScrollsFaster() {
        tiltTo(40.0); still(2000)
        val slow = rec.scrolls.size
        tiltTo(0.0); still(800)
        rec.scrolls.clear()
        tiltTo(85.0); still(2000)
        assertTrue("slow=$slow fast=${rec.scrolls.size}", rec.scrolls.size > slow * 1.5)
    }

    @Test
    fun smallTiltDoesNotScroll() {
        tiltTo(25.0); still(3000)
        tiltTo(-25.0); still(3000)
        assertTrue(rec.scrolls.isEmpty())
    }

    @Test
    fun briefTiltDoesNotScroll() {
        tiltTo(60.0, ms = 50); still(50)
        tiltTo(0.0, ms = 50); still(500)
        assertTrue(rec.scrolls.isEmpty())
    }

    @Test
    fun startingWithFaceUpDoesNotScrollUntilNeutralFirst() {
        eng.pointing = false
        setElevation(85.0) // looking at the watch while starting
        eng.pointing = true
        still(2000)
        assertTrue(rec.scrolls.isEmpty())
        tiltTo(0.0); still(500)  // into the pointing pose
        tiltTo(60.0); still(800) // now a deliberate tilt scrolls
        assertTrue(rec.scrolls.isNotEmpty())
    }

    @Test
    fun scrollCanBeTurnedOff() {
        eng.settings.scrollEnabled = false
        tiltTo(60.0); still(1000)
        assertTrue(rec.scrolls.isEmpty())
    }

    @Test
    fun invertScroll() {
        eng.settings.invertScroll = true
        tiltTo(50.0); still(1000)
        assertTrue(rec.scrolls.isNotEmpty())
        assertTrue(rec.scrolls.all { it == 1 })
    }

    @Test
    fun noPinchesWhileScrolling() {
        tiltTo(50.0); still(500)
        val before = eng.pinchCount
        pinch(); still(600)
        assertEquals(before, eng.pinchCount)
        assertTrue(rec.clicks.isEmpty())
    }

    // --------------------------------------------------------- calibration

    @Test
    fun defaultCeilingIs70AndFloorIs35() {
        val d = MotionSettings()
        assertEquals(70f, d.scrollCeilingDeg)
        assertEquals(35f, d.scrollFloorDeg)
        eng.settings.scrollCeilingDeg = 70f
        tiltTo(60.0); still(1000)
        assertTrue(rec.scrolls.isEmpty())
        tiltTo(78.0); still(1000)
        assertTrue(rec.scrolls.isNotEmpty())
    }

    // ------------------------------------------ simple (default) detector

    @Test
    fun strictFiltersAreOffByDefault() {
        val d = MotionSettings()
        assertTrue(!d.strictSpike && !d.strictShort && !d.strictWrist && !d.strictDirection)
    }

    @Test
    fun defaultDetectorAcceptsWhatStrictFiltersWouldReject() {
        // Each of these was rejected by a v0.4 filter; the simple detector clicks.
        eng.settings.pinchDir = floatArrayOf(0f, 0f, 1f)
        pinch(floatArrayOf(8f, 0f, 0f)); still(600)                  // "wrong direction"
        repeat(3) { step(jolt = floatArrayOf(0f, 0f, 8f)); step() }  // bouncy ≈ "too long"
        still(600)
        repeat(60) { i -> step(wy = 1f, jolt = floatArrayOf(0f, if (i % 2 == 0) 3.5f else 0f, 0f)) }
        step(wy = 1f, jolt = floatArrayOf(0f, 0f, 8f)); still(600) // "in movement"
        assertEquals(3, rec.clicks.size)
    }

    @Test
    fun simpleDetectorIgnoresJoltsWhileArmSwingsFast() {
        repeat(20) { step(wy = 5f) }
        step(wy = 5f, jolt = floatArrayOf(0f, 0f, 8f))
        repeat(20) { step(wy = 5f) }
        still(600)
        assertEquals(0, eng.pinchCount)
        assertEquals(1, eng.rejections["arm swinging"])
    }

    @Test
    fun suggestThreshold() {
        assertNull(MotionEngine.suggestPinchThreshold(0.5f, listOf(5f, 6f)))
        val thr = MotionEngine.suggestPinchThreshold(0.5f, listOf(5f, 6f, 7f, 8f, 9f))
        assertNotNull(thr)
        assertTrue(thr!! > 1f && thr < 5f)
    }

    @Test
    fun maxGyroHasGenerousFloor() {
        assertTrue(MotionEngine.suggestMaxGyro(listOf(0.1f, 0.2f)) >= 1.5f)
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
        assertTrue(rec.clicks.isEmpty())
    }
}
