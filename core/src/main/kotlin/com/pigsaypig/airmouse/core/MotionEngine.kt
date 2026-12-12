package com.pigsaypig.airmouse.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** User-tunable settings. Units noted per field. */
class MotionSettings(
    /** Pointer speed multiplier. */
    var speed: Float = 1.0f,
    var invertX: Boolean = false,
    var invertY: Boolean = false,
    var invertScroll: Boolean = false,

    var pinchEnabled: Boolean = true,
    /** Sample-to-sample accelerometer change (m/s²) that starts a pinch candidate. */
    var pinchThreshold: Float = 4.0f,
    /** A pinch barely rotates the wrist: reject candidates with more rotation (rad/s). */
    var pinchMaxGyro: Float = 3.0f,
    /** Calibrated jolt direction (unit vector, device frame) or null = no direction check. */
    var pinchDir: FloatArray? = null,
    /** Minimum |cos| between a jolt and [pinchDir]. */
    var pinchMinCos: Float = 0.6f,
    /** Max gap between pinches in one burst (ms). */
    var burstWindowMs: Int = 350,

    /** Wrist turn from neutral (degrees) that starts scrolling. Stops at 60% of this. */
    var scrollAngleDeg: Float = 35f,
    /** Scroll speed at the start angle (wheel notches per second). Rises with angle. */
    var scrollRate: Float = 6f,
)

/** Per-candidate pinch features, for the tuning readout. */
data class PinchEvent(
    val peak: Float,
    val gyroPeak: Float,
    /** |cos| to the calibrated direction, or -1 if no direction is set. */
    val dirMatch: Float,
    val verdict: String,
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
        /** Put the pointer in the middle of the screen. */
        fun center()
    }

    companion object {
        const val LEFT = 1
        const val RIGHT = 2
        const val CENTER_PINCHES = 5

        const val OUTPUT_INTERVAL_MS = 10.0
        /** Motion is held this long before sending so a pinch can cancel it. */
        const val OUTPUT_DELAY_MS = 35.0
        /** A pinch candidate is judged over this window. */
        const val PINCH_EVENT_MS = 60.0
        /** The jolt must have died down to below half the threshold by this time. */
        const val PINCH_SETTLE_MS = 40.0
        const val PINCH_REFRACTORY_MS = 150.0
        /** Activity in this window before a candidate means it isn't an isolated tap. */
        const val PINCH_QUIET_BEFORE_MS = 100.0
        const val FREEZE_AFTER_PINCH_MS = 150.0

        const val SCROLL_DWELL_MS = 180.0
        const val SCROLL_STOP_FRACTION = 0.6f
        const val SCROLL_MAX_FACTOR = 3f
        const val FREEZE_AFTER_SCROLL_MS = 250.0
        /** Neutral wrist angle is learned only after pointing has run this long. */
        const val NEUTRAL_GRACE_MS = 1000.0
        /** Time constant of neutral adaptation (ms). */
        const val NEUTRAL_TAU_MS = 3000.0
        /** Gravity across the forearm must be at least this (fraction of g) to judge roll. */
        const val ROLL_MIN_COMPONENT = 0.35f

        /**
         * Counts per radian at speed 1.0. Strictly linear (no acceleration):
         * the same wrist angle always moves the pointer the same distance.
         */
        const val GAIN = 1500f
        const val DEADZONE = 0.02f
        const val SMOOTHING = 0.5f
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

        /** Max gyro allowed during a pinch: generous margin over what calibration saw. */
        fun suggestMaxGyro(gyroPeaks: List<Float>): Float =
            if (gyroPeaks.isEmpty()) 3f else (gyroPeaks.max() * 1.6f).coerceIn(1f, 6f)

        /**
         * Average jolt direction from calibration (sign-aligned), plus the minimum
         * |cos| to accept. Null when pinches don't share a clear direction.
         */
        fun suggestDirection(dirs: List<FloatArray>): Pair<FloatArray, Float>? {
            if (dirs.size < 3) return null
            val ref = dirs[0]
            val sum = FloatArray(3)
            for (d in dirs) {
                val s = if (dot(d, ref) < 0) -1f else 1f
                for (i in 0..2) sum[i] += s * d[i]
            }
            val mean = normalized(sum) ?: return null
            val cosines = dirs.map { abs(dot(it, mean)) }
            if (cosines.average() < 0.8) return null
            return mean to (cosines.min() - 0.15f).coerceIn(0.5f, 0.9f)
        }

        fun dot(a: FloatArray, b: FloatArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

        fun normalized(v: FloatArray): FloatArray? {
            val n = sqrt(dot(v, v))
            return if (n < 1e-6f) null else floatArrayOf(v[0] / n, v[1] / n, v[2] / n)
        }
    }

    // ------------------------------------------------------------ control

    /** When false, nothing is sent to the host (stats still update). */
    var pointing = false
        set(value) {
            if (field != value) {
                resetMotion()
                pointingStartT = Double.NaN // set on next gyro sample
                neutralRoll = Float.NaN
                scrolling = false
                scrollCandidateT = -1.0
            }
            field = value
        }

    // -------------------------------------------------------------- stats

    @Volatile var pinchCount = 0; private set
    @Volatile var rejectedCount = 0; private set
    @Volatile var lastEvent: PinchEvent? = null; private set
    @Volatile var lastBurst = 0; private set
    /** Decaying peak of accel change while not pinching (m/s²). */
    @Volatile var noiseLevel = 0f; private set
    /** Max accel change since [resetRecentPeak]. */
    @Volatile var recentPeak = 0f; private set
    /** Wrist roll relative to neutral (degrees), NaN if unknown. */
    @Volatile var rollOffsetDeg = Float.NaN; private set
    @Volatile var neutralRollDeg = Float.NaN; private set
    @Volatile var scrolling = false; private set

    fun resetRecentPeak() { recentPeak = 0f }

    // Calibration: record every jolt above [calibrationMin].
    class CalibSample(val peak: Float, val gyroPeak: Float, val dir: FloatArray)

    var calibrating = false
        set(value) {
            field = value
            if (value) calibrationSamples.clear()
        }
    var calibrationMin = 1f
    val calibrationSamples = ArrayList<CalibSample>()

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

    // -------------------------------------------------------------- state

    private val up = floatArrayOf(0f, 0f, 1f)
    private var gravitySensorSeen = false
    private val prevAccel = FloatArray(3)
    private var hasPrevAccel = false
    private var lastGyroMag = 0f

    // Recent accel-change history for the "quiet before" check (~200 Hz → 40 samples ≈ 200 ms).
    private val histT = DoubleArray(64)
    private val histD = FloatArray(64)
    private var histPos = 0

    // Pinch candidate being judged.
    private var inEvent = false
    private var eventStart = 0.0
    private var eventPeak = 0f
    private val eventPeakVec = FloatArray(3)
    private var eventGyroPeak = 0f
    private var eventPreMax = 0f
    private var eventLastBig = 0.0
    private var refractoryUntil = -1.0

    // Burst of pinches.
    private var burstCount = 0
    private var burstDeadline = 0.0

    // Scroll.
    private var pointingStartT = Double.NaN
    private var neutralRoll = Float.NaN // radians
    private var scrollCandidateT = -1.0
    private var scrollDir = 0
    private var scrollAcc = 0f
    private var lastScrollT = -1.0

    // Pointer.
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
        burstCount = 0
    }

    private fun freeze(t: Double, ms: Double) {
        pending.clear()
        fracX = 0f; fracY = 0f; smYaw = 0f; smPitch = 0f
        freezeUntil = max(freezeUntil, t + ms)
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
        val vx = x - prevAccel[0]; val vy = y - prevAccel[1]; val vz = z - prevAccel[2]
        prevAccel[0] = x; prevAccel[1] = y; prevAccel[2] = z
        val d = sqrt(vx * vx + vy * vy + vz * vz)
        if (d > recentPeak) recentPeak = d

        val thr = if (calibrating) calibrationMin else settings.pinchThreshold

        if (inEvent) {
            if (d > eventPeak) {
                eventPeak = d
                eventPeakVec[0] = vx; eventPeakVec[1] = vy; eventPeakVec[2] = vz
            }
            if (d > thr * 0.5f) eventLastBig = tMs
            if (lastGyroMag > eventGyroPeak) eventGyroPeak = lastGyroMag
            if (tMs - eventStart >= PINCH_EVENT_MS) finishEvent(tMs)
        } else if (d < settings.pinchThreshold) {
            noiseLevel = max(d, noiseLevel * NOISE_DECAY)
        }

        if (touchSuppressed(tMs)) {
            burstCount = 0
            inEvent = false
        } else if (!inEvent && tMs >= refractoryUntil && d > thr &&
            (calibrating || (settings.pinchEnabled && !scrolling))
        ) {
            startEvent(tMs, d, vx, vy, vz)
        }

        // History for the "quiet before" check (recorded after the start test).
        histT[histPos] = tMs
        histD[histPos] = d
        histPos = (histPos + 1) % histT.size

        tick(tMs)
    }

    private fun startEvent(t: Double, d: Float, vx: Float, vy: Float, vz: Float) {
        inEvent = true
        eventStart = t
        eventPeak = d
        eventPeakVec[0] = vx; eventPeakVec[1] = vy; eventPeakVec[2] = vz
        eventGyroPeak = lastGyroMag
        eventLastBig = t
        var pre = 0f
        for (i in histT.indices) {
            if (histT[i] < t && histT[i] >= t - PINCH_QUIET_BEFORE_MS && histD[i] > pre) pre = histD[i]
        }
        eventPreMax = pre
        // Tentatively hold the pointer: whatever this turns out to be, it jolted the watch.
        if (!calibrating) freeze(t, FREEZE_AFTER_PINCH_MS)
    }

    private fun finishEvent(t: Double) {
        inEvent = false
        refractoryUntil = eventStart + PINCH_REFRACTORY_MS
        val dir = normalized(eventPeakVec) ?: floatArrayOf(0f, 0f, 1f)

        if (calibrating) {
            calibrationSamples.add(CalibSample(eventPeak, eventGyroPeak, dir))
            lastEvent = PinchEvent(eventPeak, eventGyroPeak, -1f, "calib")
            return
        }

        val ref = settings.pinchDir
        val match = if (ref != null) abs(dot(dir, ref)) else -1f
        val thr = settings.pinchThreshold
        val verdict = when {
            eventPreMax > thr * 0.5f -> "busy before"
            eventLastBig - eventStart > PINCH_SETTLE_MS -> "too long"
            eventGyroPeak > settings.pinchMaxGyro -> "wrist moved"
            ref != null && match < settings.pinchMinCos -> "wrong direction"
            else -> "pinch"
        }
        lastEvent = PinchEvent(eventPeak, eventGyroPeak, match, verdict)
        if (verdict != "pinch") {
            rejectedCount++
            return
        }
        pinchCount++
        burstCount++
        burstDeadline = eventStart + settings.burstWindowMs
    }

    /** Ends a pinch burst once no further pinch came in time. */
    private fun tick(t: Double) {
        if (burstCount > 0 && !inEvent && t > burstDeadline) {
            val n = burstCount
            burstCount = 0
            lastBurst = n
            if (!pointing) return
            when {
                n == 1 -> sink.click(LEFT)
                n == 2 -> sink.click(RIGHT)
                n >= CENTER_PINCHES -> { sink.center(); resetNeutral() }
                else -> {} // 3–4: ignored
            }
        }
    }

    /** Calibrated gyroscope sample (rad/s). Drives pointer and scroll output. */
    fun onGyro(tMs: Double, wx: Float, wy: Float, wz: Float) {
        val dt = if (lastGyroT < 0) 0f else ((tMs - lastGyroT) / 1000.0).toFloat().coerceIn(0f, 0.05f)
        lastGyroT = tMs
        lastGyroMag = sqrt(wx * wx + wy * wy + wz * wz)
        if (inEvent && lastGyroMag > eventGyroPeak) eventGyroPeak = lastGyroMag

        // Horizontal axis perpendicular to the forearm: h = up × f = (0, up.z, -up.y)
        val hn = hypot(up[1], up[2])
        if (hn > 0.3f) { h1 = up[2] / hn; h2 = -up[1] / hn }
        // Yaw/pitch of the forearm direction, with roll (wx) removed.
        val yaw = wy * up[1] + wz * up[2]
        val pitch = wy * h1 + wz * h2

        if (pointing && pointingStartT.isNaN()) pointingStartT = tMs
        handleScroll(tMs, dt)
        tick(tMs)

        if (!pointing) return

        if (touchSuppressed(tMs) || scrolling) {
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

    // ------------------------------------------------------------- scroll

    /** Roll of the watch around the forearm, from gravity (radians), or NaN. */
    private fun currentRoll(): Float {
        if (hypot(up[1], up[2]) < ROLL_MIN_COMPONENT) return Float.NaN
        return atan2(up[1], up[2])
    }

    private fun wrap(a: Float): Float {
        var r = a
        while (r > PI) r -= (2 * PI).toFloat()
        while (r < -PI) r += (2 * PI).toFloat()
        return r
    }

    private fun handleScroll(t: Double, dt: Float) {
        val roll = currentRoll()
        if (roll.isNaN() || !pointing) {
            // Forearm near vertical (roll undefined) or not pointing: keep state, don't judge.
            rollOffsetDeg = if (roll.isNaN() || neutralRoll.isNaN()) Float.NaN
            else Math.toDegrees(wrap(roll - neutralRoll).toDouble()).toFloat()
            return
        }
        val startRad = Math.toRadians(settings.scrollAngleDeg.toDouble()).toFloat()
        val stopRad = startRad * SCROLL_STOP_FRACTION

        // Learn the neutral wrist angle: start after a grace period, then adapt slowly,
        // only while inside the neutral band and not scrolling.
        val sinceStart = t - pointingStartT
        if (sinceStart < NEUTRAL_GRACE_MS || touchSuppressed(t)) {
            neutralRoll = roll
        } else if (!scrolling && abs(wrap(roll - neutralRoll)) < stopRad) {
            val a = (dt * 1000.0 / NEUTRAL_TAU_MS).toFloat().coerceIn(0f, 1f)
            neutralRoll = wrap(neutralRoll + a * wrap(roll - neutralRoll))
        }
        neutralRollDeg = Math.toDegrees(neutralRoll.toDouble()).toFloat()

        val off = wrap(roll - neutralRoll)
        rollOffsetDeg = Math.toDegrees(off.toDouble()).toFloat()
        if (sinceStart < NEUTRAL_GRACE_MS || touchSuppressed(t)) {
            scrolling = false
            scrollCandidateT = -1.0
            return
        }

        if (!scrolling) {
            if (abs(off) > startRad) {
                if (scrollCandidateT < 0) scrollCandidateT = t
                if (t - scrollCandidateT >= SCROLL_DWELL_MS) {
                    scrolling = true
                    // Outward (face → down, roll < 0 on a left wrist) scrolls up (+wheel).
                    scrollDir = if (off < 0) 1 else -1
                    if (settings.invertScroll) scrollDir = -scrollDir
                    scrollAcc = 1f // first notch right away
                    burstCount = 0
                }
            } else {
                scrollCandidateT = -1.0
            }
        } else if (abs(off) < stopRad) {
            scrolling = false
            scrollCandidateT = -1.0
            freeze(t, FREEZE_AFTER_SCROLL_MS)
        }

        if (scrolling) {
            freeze(t, FREEZE_AFTER_SCROLL_MS)
            val beyond = max(0f, abs(off) - startRad)
            val factor = min(1f + beyond / Math.toRadians(30.0).toFloat(), SCROLL_MAX_FACTOR)
            scrollAcc += settings.scrollRate * factor * dt
            while (scrollAcc >= 1f) {
                scrollAcc -= 1f
                sink.scroll(scrollDir)
            }
        }
    }

    /** Re-learn the neutral wrist angle right now (e.g. after recentring). */
    fun resetNeutral() {
        val roll = currentRoll()
        if (!roll.isNaN()) neutralRoll = roll
    }
}
