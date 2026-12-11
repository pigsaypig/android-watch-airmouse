package com.pigsaypig.airmouse.core

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sqrt

/** User-tunable settings. Units noted per field. */
class MotionSettings(
    /** Pointer speed multiplier. */
    var speed: Float = 1.0f,
    var invertX: Boolean = false,
    var invertY: Boolean = false,
    var invertScroll: Boolean = false,
    var pinchEnabled: Boolean = true,
    /** Sample-to-sample accelerometer change (m/s²) that counts as a pinch. */
    var pinchThreshold: Float = 4.0f,
    /** Forearm roll rate (rad/s) that counts as a scroll wrist-turn. */
    var turnThreshold: Float = 6.0f,
    /** Max gap between two pinches for a right-click (ms). */
    var doubleWindowMs: Int = 300,
    /** Wheel notches per wrist-turn. */
    var scrollStep: Int = 1,
)

/**
 * Turns watch gyro + accelerometer samples into mouse actions.
 *
 * Pure Kotlin (no Android types) so it can be unit tested on the JVM.
 *
 * Device axes (Wear OS): X toward 3 o'clock (crown), Y toward 12 o'clock,
 * Z out of the screen. The forearm is assumed to lie along X. Pointer motion
 * is measured relative to gravity so it works palm-down or thumb-up; rotation
 * around the forearm (roll) is excluded from pointing and used for scrolling.
 */
class MotionEngine(val settings: MotionSettings, private val sink: Sink) {

    interface Sink {
        fun move(dx: Int, dy: Int)
        fun click(button: Int)
        fun scroll(steps: Int)
    }

    companion object {
        const val LEFT = 1
        const val RIGHT = 2

        const val OUTPUT_INTERVAL_MS = 10.0
        /** Motion is held this long before sending so a pinch can cancel it. */
        const val OUTPUT_DELAY_MS = 35.0
        const val PINCH_RING_MS = 60.0
        const val PINCH_REFRACTORY_MS = 150.0
        const val FREEZE_AFTER_PINCH_MS = 150.0
        /** Pinches are ignored while the arm is swinging faster than this (rad/s). */
        const val PINCH_MAX_GYRO = 4.0f
        const val TURN_QUIET_RATE = 1.5f
        const val TURN_QUIET_MS = 150.0
        const val TURN_RETURN_IGNORE_MS = 700.0
        const val FREEZE_AFTER_TURN_MS = 150.0
        const val DEADZONE = 0.02f
        const val SMOOTHING = 0.5f
        /**
         * Counts per radian at speed 1.0. Strictly linear (no acceleration):
         * the same wrist angle always moves the pointer the same distance.
         */
        const val GAIN = 1500f
        const val NOISE_DECAY = 0.9965f
        const val GRAVITY_LP = 0.05f
        /** Ignore pinches / freeze pointer this long after a finger leaves the screen. */
        const val TOUCH_SUPPRESS_MS = 200.0

        /**
         * Picks a pinch threshold between the resting noise and the weakest
         * of the (up to 5) strongest calibration pinches. Null if too few.
         */
        fun suggestPinchThreshold(noise: Float, peaks: List<Float>): Float? {
            if (peaks.size < 3) return null
            val weakest = peaks.sortedDescending().take(5).last()
            if (weakest <= noise * 1.5f) return null
            return max(noise * 1.8f, noise + 0.4f * (weakest - noise))
        }
    }

    // ------------------------------------------------------------ control

    /** When false, nothing is sent to the host (stats still update). */
    var pointing = false
        set(value) {
            if (field != value) resetMotion()
            field = value
        }

    // -------------------------------------------------------------- stats

    @Volatile var pinchCount = 0; private set
    @Volatile var turnCount = 0; private set
    @Volatile var lastPinchPeak = 0f; private set
    @Volatile var lastTurnPeak = 0f; private set
    /** Decaying peak of accel change while not pinching (m/s²). */
    @Volatile var noiseLevel = 0f; private set
    /** Max accel change since [resetRecentPeak]. */
    @Volatile var recentPeak = 0f; private set
    @Volatile var lastRoll = 0f; private set
    /** Time between the last two detected pinches (ms), -1 if none yet. */
    @Volatile var lastPinchGapMs = -1.0; private set
    private var lastPinchT = -1e9

    // ------------------------------------------------------ screen touch

    /** A finger on the watch screen jolts the watch: no pinches, no motion. */
    @Volatile private var touchDown = false
    @Volatile private var touchSuppressUntil = -1.0

    /** Call on touch down/up. [nowMs] must use the sensor clock (elapsedRealtime). */
    fun setTouch(down: Boolean, nowMs: Double) {
        touchDown = down
        if (!down) touchSuppressUntil = nowMs + TOUCH_SUPPRESS_MS
    }

    private fun touchSuppressed(t: Double) = touchDown || t < touchSuppressUntil

    fun resetRecentPeak() { recentPeak = 0f }

    // Calibration: collect individual pinch peaks above [calibrationMin].
    var calibrating = false
        set(value) {
            field = value
            if (value) { calibrationPeaks.clear(); calibInPeak = false }
        }
    var calibrationMin = 1f
    val calibrationPeaks = ArrayList<Float>()
    private var calibInPeak = false
    private var calibPeakStart = 0.0
    private var calibPeakMax = 0f

    // -------------------------------------------------------------- state

    private val up = floatArrayOf(0f, 0f, 1f)
    private var gravitySensorSeen = false
    private val prevAccel = FloatArray(3)
    private var hasPrevAccel = false
    private var lastGyroMag = 0f

    private var inPinch = false
    private var pinchStart = 0.0
    private var pinchPeakTmp = 0f
    private var pinchRefractoryUntil = -1.0
    private var pendingClick = false
    private var clickDeadline = 0.0

    private var turnLocked = false
    private var quietStart = -1.0
    private var lastTurnT = -1e9
    private var lastTurnSign = 0
    private var turnPeakTmp = 0f

    private var lastGyroT = -1.0
    private var h1 = 1f
    private var h2 = 0f
    private var smYaw = 0f
    private var smPitch = 0f
    private var fracX = 0f
    private var fracY = 0f
    private var lastOutT = -1e9
    private var freezeUntil = -1.0

    private class Pending(val t: Double, val dx: Int, val dy: Int)
    private val pending = ArrayDeque<Pending>()

    private fun resetMotion() {
        pending.clear()
        fracX = 0f; fracY = 0f
        smYaw = 0f; smPitch = 0f
        pendingClick = false
    }

    // ------------------------------------------------------------- inputs

    /** TYPE_GRAVITY sample (m/s², pointing "up" in device frame). */
    fun onGravity(x: Float, y: Float, z: Float) {
        gravitySensorSeen = true
        setUp(x, y, z)
    }

    private fun setUp(x: Float, y: Float, z: Float) {
        val n = sqrt(x * x + y * y + z * z)
        if (n < 1e-3f) return
        up[0] = x / n; up[1] = y / n; up[2] = z / n
    }

    /** Raw accelerometer sample. [tMs] = sensor timestamp in ms. */
    fun onAccel(tMs: Double, x: Float, y: Float, z: Float) {
        if (!gravitySensorSeen) {
            // Fallback gravity estimate: low-pass of raw accel.
            setUp(
                up[0] * 9.81f + GRAVITY_LP * (x - up[0] * 9.81f),
                up[1] * 9.81f + GRAVITY_LP * (y - up[1] * 9.81f),
                up[2] * 9.81f + GRAVITY_LP * (z - up[2] * 9.81f)
            )
        }
        if (!hasPrevAccel) {
            prevAccel[0] = x; prevAccel[1] = y; prevAccel[2] = z
            hasPrevAccel = true
            return
        }
        val dx = x - prevAccel[0]; val dy = y - prevAccel[1]; val dz = z - prevAccel[2]
        prevAccel[0] = x; prevAccel[1] = y; prevAccel[2] = z
        val d = sqrt(dx * dx + dy * dy + dz * dz)

        if (d > recentPeak) recentPeak = d
        if (calibrating) trackCalibration(tMs, d)

        if (inPinch) {
            if (d > pinchPeakTmp) pinchPeakTmp = d
            if (tMs - pinchStart > PINCH_RING_MS) {
                inPinch = false
                lastPinchPeak = pinchPeakTmp
            }
        } else if (d < settings.pinchThreshold) {
            noiseLevel = max(d, noiseLevel * NOISE_DECAY)
        }

        val turning = turnLocked || abs(lastRoll) > settings.turnThreshold * 0.5f
        if (touchSuppressed(tMs)) {
            pendingClick = false
        } else if (!inPinch && !calibrating && settings.pinchEnabled && tMs >= pinchRefractoryUntil &&
            d > settings.pinchThreshold && !turning && lastGyroMag < PINCH_MAX_GYRO
        ) {
            onPinch(tMs, d)
        }
        tick(tMs)
    }

    private fun trackCalibration(t: Double, d: Float) {
        if (calibInPeak) {
            if (d > calibPeakMax) calibPeakMax = d
            if (t - calibPeakStart > 200.0) {
                calibInPeak = false
                calibrationPeaks.add(calibPeakMax)
            }
        } else if (d > calibrationMin) {
            calibInPeak = true
            calibPeakStart = t
            calibPeakMax = d
        }
    }

    private fun onPinch(t: Double, d: Float) {
        pinchCount++
        if (lastPinchT > -1e8) lastPinchGapMs = t - lastPinchT
        lastPinchT = t
        inPinch = true
        pinchStart = t
        pinchPeakTmp = d
        pinchRefractoryUntil = t + PINCH_REFRACTORY_MS
        // Throw away motion caused by the pinch itself and hold still briefly.
        pending.clear()
        fracX = 0f; fracY = 0f; smYaw = 0f; smPitch = 0f
        freezeUntil = max(freezeUntil, t + FREEZE_AFTER_PINCH_MS)

        if (pendingClick && t <= clickDeadline) {
            pendingClick = false
            if (pointing) sink.click(RIGHT)
        } else {
            pendingClick = true
            clickDeadline = t + settings.doubleWindowMs
        }
    }

    private fun tick(t: Double) {
        if (pendingClick && t > clickDeadline) {
            pendingClick = false
            if (pointing) sink.click(LEFT)
        }
    }

    /** Calibrated gyroscope sample (rad/s). Drives pointer output. */
    fun onGyro(tMs: Double, wx: Float, wy: Float, wz: Float) {
        val dt = if (lastGyroT < 0) 0f else ((tMs - lastGyroT) / 1000.0).toFloat().coerceIn(0f, 0.05f)
        lastGyroT = tMs
        lastGyroMag = sqrt(wx * wx + wy * wy + wz * wz)

        // Forearm axis f = +X. Roll = rotation around the forearm.
        val roll = wx
        lastRoll = roll
        // Horizontal axis perpendicular to the forearm: h = up × f = (0, up.z, -up.y)
        val hn = hypot(up[1], up[2])
        if (hn > 0.3f) { h1 = up[2] / hn; h2 = -up[1] / hn }
        // Yaw/pitch of the forearm direction, with roll removed (w_perp = (0, wy, wz)).
        val yaw = wy * up[1] + wz * up[2]
        val pitch = wy * h1 + wz * h2

        handleTurn(tMs, roll, yaw, pitch)
        tick(tMs)

        if (!pointing) return

        if (touchSuppressed(tMs)) {
            pending.clear()
            fracX = 0f; fracY = 0f
            smYaw = 0f; smPitch = 0f
        } else if (tMs < freezeUntil) {
            smYaw = 0f; smPitch = 0f
        } else {
            smYaw += SMOOTHING * (yaw - smYaw)
            smPitch += SMOOTHING * (pitch - smPitch)
            // Stillness gate: below the noise floor send nothing, above it pass
            // the full rate (no subtraction, so slow and fast moves stay equal).
            val still = hypot(smYaw, smPitch) < DEADZONE
            val y = if (still) 0f else smYaw
            val p = if (still) 0f else smPitch
            val gain = settings.speed * GAIN
            fracX += -y * gain * dt * (if (settings.invertX) -1f else 1f)
            fracY += p * gain * dt * (if (settings.invertY) -1f else 1f)
        }

        if (tMs - lastOutT >= OUTPUT_INTERVAL_MS) {
            lastOutT = tMs
            val ix = fracX.toInt()
            val iy = fracY.toInt()
            fracX -= ix; fracY -= iy
            if (ix != 0 || iy != 0) pending.addLast(Pending(tMs, ix, iy))
        }
        while (pending.isNotEmpty() && pending.first().t <= tMs - OUTPUT_DELAY_MS) {
            val p = pending.removeFirst()
            sink.move(p.dx, p.dy)
        }
    }


    private fun handleTurn(t: Double, roll: Float, yaw: Float, pitch: Float) {
        val absRoll = abs(roll)
        if (absRoll > settings.turnThreshold * 0.5f) {
            pending.clear()
            fracX = 0f; fracY = 0f
            freezeUntil = max(freezeUntil, t + FREEZE_AFTER_TURN_MS)
        }
        if (turnLocked) {
            if (absRoll > turnPeakTmp) turnPeakTmp = absRoll
            if (absRoll < TURN_QUIET_RATE) {
                if (quietStart < 0) quietStart = t
                if (t - quietStart >= TURN_QUIET_MS) {
                    turnLocked = false
                    lastTurnPeak = turnPeakTmp
                }
            } else {
                quietStart = -1.0
            }
            return
        }
        if (absRoll > settings.turnThreshold && absRoll > 1.5f * hypot(yaw, pitch)) {
            val s = if (roll > 0) 1 else -1
            turnLocked = true
            quietStart = -1.0
            turnPeakTmp = absRoll
            freezeUntil = max(freezeUntil, t + FREEZE_AFTER_TURN_MS)
            if (lastTurnSign == -s && t - lastTurnT < TURN_RETURN_IGNORE_MS) {
                // Wrist coming back from the previous turn: no scroll.
                lastTurnSign = 0
                return
            }
            turnCount++
            lastTurnT = t
            lastTurnSign = s
            // Left wrist, crown toward hand: turning outward (face → down) is roll < 0 → scroll up.
            var steps = if (roll < 0) settings.scrollStep else -settings.scrollStep
            if (settings.invertScroll) steps = -steps
            if (pointing) sink.scroll(steps)
        }
    }
}
