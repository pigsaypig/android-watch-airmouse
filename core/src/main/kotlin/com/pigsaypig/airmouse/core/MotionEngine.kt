package com.pigsaypig.airmouse.core

import kotlin.math.abs
import kotlin.math.asin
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
    /**
     * Watch on the right wrist with the crown toward the elbow. Flips the
     * forearm axis (affects up/down pointing only).
     */
    var rightHand: Boolean = false,

    var pinchEnabled: Boolean = true,
    /** Sample-to-sample accelerometer change (m/s²) that starts a pinch candidate. */
    var pinchThreshold: Float = 4.0f,
    /** Extra wrist rotation a pinch may add on top of pointing motion (rad/s). */
    var pinchMaxGyro: Float = 2.5f,
    /** Calibrated jolt direction (unit vector, device frame) or null = no direction check. */
    var pinchDir: FloatArray? = null,
    /** Minimum |cos| between a jolt and [pinchDir]. */
    var pinchMinCos: Float = 0.6f,
    // Optional strict pinch filters. All off = the simple v0.3 detector
    // (jolt above threshold while the arm isn't swinging fast), which worked best.
    /** Jolt must be [MotionEngine.SPIKE_RATIO]x the recent arm-movement level. */
    var strictSpike: Boolean = false,
    /** Jolt must die down within [MotionEngine.PINCH_SETTLE_MS]. */
    var strictShort: Boolean = false,
    /** Pinch may add at most [pinchMaxGyro] of wrist rotation. */
    var strictWrist: Boolean = false,
    /** Jolt must match the calibrated direction ([pinchDir]). */
    var strictDirection: Boolean = false,
    /** Max gap between two pinches for a right-click (ms). */
    var doubleWindowMs: Int = 350,

    var scrollEnabled: Boolean = true,
    /** Watch face tilted toward the ceiling by this much (degrees) scrolls down. */
    var scrollCeilingDeg: Float = 70f,
    /** Watch face tilted toward the floor by this much (degrees) scrolls up. */
    var scrollFloorDeg: Float = 35f,
    /** Scroll speed at the start angle (wheel notches per second). Rises with angle. */
    var scrollRate: Float = 6f,
)

/** Per-candidate pinch features, for the tuning readout. */
data class PinchEvent(
    val peak: Float,
    /** Rotation the jolt added above the pre-jolt wrist motion (rad/s). */
    val gyroDelta: Float,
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
 * Z out of the screen. The forearm lies along X (crown toward the hand) or
 * -X ([MotionSettings.rightHand]). Pointer motion is measured relative to
 * gravity so it works with any grip.
 *
 * Scrolling uses the direction the watch face points: neutral is the face
 * pointing sideways (horizontal). Tilting it toward the ceiling past an angle
 * scrolls down, toward the floor scrolls up, for as long as it is held.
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
        const val MIDDLE = 4

        const val OUTPUT_INTERVAL_MS = 10.0
        /** Motion is held this long before sending so a pinch can cancel it. */
        const val OUTPUT_DELAY_MS = 35.0
        /** A pinch candidate is judged over this window. */
        const val PINCH_EVENT_MS = 60.0
        /** The jolt must have died down to below half the threshold by this time. */
        const val PINCH_SETTLE_MS = 40.0
        const val PINCH_REFRACTORY_MS = 150.0
        /**
         * A pinch must stand out from the arm's own recent movement: its jolt has
         * to be this many times the background level just before it.
         */
        const val SPIKE_RATIO = 4f
        /** Background level smoothing per 200 Hz sample (≈170 ms time constant). */
        const val BG_ALPHA = 0.03f
        /** Pre-jolt wrist motion is averaged over this window. */
        const val GYRO_BASE_MS = 50.0
        /** Simple detector: no pinch while the arm swings faster than this (rad/s), as in v0.3. */
        const val SIMPLE_MAX_GYRO = 4f
        const val FREEZE_AFTER_PINCH_MS = 150.0

        const val SCROLL_DWELL_MS = 180.0
        const val SCROLL_STOP_FRACTION = 0.6f
        const val SCROLL_MAX_FACTOR = 3f
        const val FREEZE_AFTER_SCROLL_MS = 250.0
        /** Scroll arms only after the face has been near neutral this long. */
        const val SCROLL_ARM_MS = 300.0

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

        /**
         * Extra rotation allowed during a pinch. Calibration is done with the arm
         * still, so keep a generous floor: pointing adds its own wobble.
         */
        fun suggestMaxGyro(gyroDeltas: List<Float>): Float =
            if (gyroDeltas.isEmpty()) 2.5f else (gyroDeltas.max() * 2f).coerceIn(1.5f, 6f)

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

        /** p-th percentile (0..1) of [values], 0 if empty. */
        fun percentile(values: List<Float>, p: Float): Float {
            if (values.isEmpty()) return 0f
            val sorted = values.sorted()
            return sorted[((sorted.size - 1) * p).toInt().coerceIn(0, sorted.size - 1)]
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
                scrolling = false
                scrollArmed = false
                scrollCandidateT = -1.0
                neutralSince = -1.0
            }
            field = value
        }

    // -------------------------------------------------------------- stats

    @Volatile var pinchCount = 0; private set
    @Volatile var rejectedCount = 0; private set
    @Volatile var leftClicks = 0; private set
    @Volatile var rightClicks = 0; private set
    /** Rejections by reason, for the readout. */
    val rejections = java.util.concurrent.ConcurrentHashMap<String, Int>()
    @Volatile var lastEvent: PinchEvent? = null; private set
    /** Decaying peak of accel change while not pinching (m/s²). */
    @Volatile var noiseLevel = 0f; private set
    /** Recent accel-change level from arm movement (m/s²), what a pinch must stand out from. */
    @Volatile var backgroundLevel = 0f; private set
    /** Max accel change since [resetRecentPeak]. */
    @Volatile var recentPeak = 0f; private set
    /** Watch face elevation (degrees, + = toward ceiling), NaN if unknown. */
    @Volatile var faceElevationDeg = Float.NaN; private set
    @Volatile var scrolling = false; private set
    @Volatile var scrollArmed = false; private set

    fun resetRecentPeak() { recentPeak = 0f }

    // Calibration: record every jolt above [calibrationMin].
    class CalibSample(val peak: Float, val gyroDelta: Float, val dir: FloatArray)

    var calibrating = false
        set(value) {
            field = value
            if (value) calibrationSamples.clear()
        }
    var calibrationMin = 1f
    val calibrationSamples = ArrayList<CalibSample>()

    /** While true, every accel-change value is recorded (to measure arm-motion noise). */
    var collectingNoise = false
        set(value) {
            field = value
            if (value) noiseSamples.clear()
        }
    val noiseSamples = ArrayList<Float>()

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

    // Recent wrist-rotation history (~200 Hz; 64 samples ≈ 320 ms).
    private val gyroT = DoubleArray(64)
    private val gyroM = FloatArray(64)
    private var gyroPos = 0

    // Pinch candidate being judged.
    private var inEvent = false
    private var eventStart = 0.0
    private var eventPeak = 0f
    private val eventPeakVec = FloatArray(3)
    private var eventGyroPeak = 0f
    private var eventGyroBase = 0f
    private var eventBg = 0f
    private var eventLastBig = 0.0
    private var bg = 0f
    private var refractoryUntil = -1.0

    // Click decision: a single pinch waits for a possible second one.
    private var pendingLeft = false
    private var leftDeadline = 0.0

    // Scroll.
    private var scrollCandidateT = -1.0
    private var neutralSince = -1.0
    private var scrollDir = 0
    private var scrollAcc = 0f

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
        pendingLeft = false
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
            if (d > max(thr * 0.5f, eventBg * 2f)) eventLastBig = tMs
            if (lastGyroMag > eventGyroPeak) eventGyroPeak = lastGyroMag
            if (tMs - eventStart >= PINCH_EVENT_MS) finishEvent()
        } else {
            if (d < settings.pinchThreshold) noiseLevel = max(d, noiseLevel * NOISE_DECAY)
        }
        if (collectingNoise) noiseSamples.add(d)

        if (touchSuppressed(tMs)) {
            pendingLeft = false
            inEvent = false
        } else if (!inEvent && tMs >= refractoryUntil && d > thr &&
            (calibrating || (settings.pinchEnabled && !scrolling))
        ) {
            when {
                calibrating -> startEvent(tMs, d, vx, vy, vz)
                settings.strictSpike && d <= SPIKE_RATIO * bg -> {
                    // Strong enough, but no stronger than the arm's own movement right now.
                    reject("in movement", PinchEvent(d, 0f, -1f, "in movement"))
                    refractoryUntil = tMs + PINCH_REFRACTORY_MS
                }
                !settings.strictWrist && lastGyroMag > SIMPLE_MAX_GYRO -> {
                    reject("arm swinging", PinchEvent(d, lastGyroMag, -1f, "arm swinging"))
                    refractoryUntil = tMs + PINCH_REFRACTORY_MS
                }
                else -> startEvent(tMs, d, vx, vy, vz)
            }
        }

        // Background level of arm movement, frozen while a candidate is judged.
        if (!inEvent) {
            bg += BG_ALPHA * (d - bg)
            backgroundLevel = bg
        }

        tick(tMs)
    }

    private fun startEvent(t: Double, d: Float, vx: Float, vy: Float, vz: Float) {
        inEvent = true
        eventStart = t
        eventPeak = d
        eventPeakVec[0] = vx; eventPeakVec[1] = vy; eventPeakVec[2] = vz
        eventGyroPeak = lastGyroMag
        eventLastBig = t
        eventBg = bg
        // Wrist motion just before the jolt: the pinch is judged on what it adds.
        var sum = 0f
        var n = 0
        for (i in gyroT.indices) {
            if (gyroT[i] < t && gyroT[i] >= t - GYRO_BASE_MS) { sum += gyroM[i]; n++ }
        }
        eventGyroBase = if (n > 0) sum / n else 0f
        // Tentatively hold the pointer: whatever this turns out to be, it jolted the watch.
        if (!calibrating) freeze(t, FREEZE_AFTER_PINCH_MS)
    }

    private fun finishEvent() {
        inEvent = false
        refractoryUntil = eventStart + PINCH_REFRACTORY_MS
        val dir = normalized(eventPeakVec) ?: floatArrayOf(0f, 0f, 1f)
        val gyroDelta = max(0f, eventGyroPeak - eventGyroBase)

        if (calibrating) {
            calibrationSamples.add(CalibSample(eventPeak, gyroDelta, dir))
            lastEvent = PinchEvent(eventPeak, gyroDelta, -1f, "calib")
            return
        }

        val ref = settings.pinchDir
        val match = if (ref != null) abs(dot(dir, ref)) else -1f
        val verdict = when {
            settings.strictShort && eventLastBig - eventStart > PINCH_SETTLE_MS -> "too long"
            settings.strictWrist && gyroDelta > settings.pinchMaxGyro -> "wrist moved"
            settings.strictDirection && ref != null && match < settings.pinchMinCos -> "wrong direction"
            else -> "pinch"
        }
        lastEvent = PinchEvent(eventPeak, gyroDelta, match, verdict)
        if (verdict != "pinch") {
            reject(verdict, null)
            return
        }
        pinchCount++
        if (pendingLeft && eventStart <= leftDeadline) {
            pendingLeft = false
            emitClick(RIGHT)
        } else {
            pendingLeft = true
            leftDeadline = eventStart + settings.doubleWindowMs
        }
    }

    private fun reject(reason: String, event: PinchEvent?) {
        rejectedCount++
        rejections.merge(reason, 1, Int::plus)
        if (event != null) lastEvent = event
    }

    private fun emitClick(button: Int) {
        if (!pointing) return
        if (button == LEFT) leftClicks++ else rightClicks++
        sink.click(button)
    }

    /** Sends a pending single pinch as a left click once no second pinch came. */
    private fun tick(t: Double) {
        if (pendingLeft && !inEvent && t > leftDeadline) {
            pendingLeft = false
            emitClick(LEFT)
        }
    }

    /** Calibrated gyroscope sample (rad/s). Drives pointer and scroll output. */
    fun onGyro(tMs: Double, wx: Float, wy: Float, wz: Float) {
        val dt = if (lastGyroT < 0) 0f else ((tMs - lastGyroT) / 1000.0).toFloat().coerceIn(0f, 0.05f)
        lastGyroT = tMs
        lastGyroMag = sqrt(wx * wx + wy * wy + wz * wz)
        if (inEvent && lastGyroMag > eventGyroPeak) eventGyroPeak = lastGyroMag
        gyroT[gyroPos] = tMs
        gyroM[gyroPos] = lastGyroMag
        gyroPos = (gyroPos + 1) % gyroT.size

        // Horizontal axis perpendicular to the forearm: h = up × f = (0, up.z, -up.y) for f = +X.
        val hn = hypot(up[1], up[2])
        if (hn > 0.3f) { h1 = up[2] / hn; h2 = -up[1] / hn }
        // Yaw/pitch of the forearm direction, with roll (wx) removed.
        val armSign = if (settings.rightHand) -1f else 1f
        val yaw = wy * up[1] + wz * up[2]
        val pitch = armSign * (wy * h1 + wz * h2)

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

    private fun handleScroll(t: Double, dt: Float) {
        // Elevation of the screen normal: +90° face to ceiling, 0 sideways, -90° floor.
        val elev = Math.toDegrees(asin(up[2].coerceIn(-1f, 1f).toDouble())).toFloat()
        faceElevationDeg = elev
        if (!pointing || !settings.scrollEnabled) {
            scrolling = false
            return
        }
        val ceil = settings.scrollCeilingDeg
        val floor = settings.scrollFloorDeg
        val inNeutral = elev < ceil * SCROLL_STOP_FRACTION && elev > -floor * SCROLL_STOP_FRACTION

        // Arm only after the face has sat near neutral for a moment, so starting
        // with the face up (looking at the watch) doesn't scroll straight away.
        if (touchSuppressed(t)) {
            scrolling = false
            scrollArmed = false
            scrollCandidateT = -1.0
            neutralSince = -1.0
            return
        }
        if (inNeutral) {
            if (neutralSince < 0) neutralSince = t
            if (t - neutralSince >= SCROLL_ARM_MS) scrollArmed = true
        } else {
            neutralSince = -1.0
        }

        if (!scrolling) {
            val dir = when {
                elev > ceil -> -1   // face to ceiling: scroll down
                elev < -floor -> 1  // face to floor: scroll up
                else -> 0
            }
            if (dir != 0 && scrollArmed) {
                if (scrollCandidateT < 0) scrollCandidateT = t
                if (t - scrollCandidateT >= SCROLL_DWELL_MS) {
                    scrolling = true
                    scrollDir = if (settings.invertScroll) -dir else dir
                    scrollAcc = 1f // first notch right away
                    pendingLeft = false
                }
            } else {
                scrollCandidateT = -1.0
            }
        } else if (inNeutral) {
            scrolling = false
            scrollCandidateT = -1.0
            freeze(t, FREEZE_AFTER_SCROLL_MS)
        }

        if (scrolling) {
            freeze(t, FREEZE_AFTER_SCROLL_MS)
            val beyond = if (elev > 0) elev - ceil else -elev - floor
            val factor = min(1f + max(0f, beyond) / 30f, SCROLL_MAX_FACTOR)
            scrollAcc += settings.scrollRate * factor * dt
            while (scrollAcc >= 1f) {
                scrollAcc -= 1f
                sink.scroll(scrollDir)
            }
        }
    }
}
