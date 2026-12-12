package com.pigsaypig.airmouse

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import com.pigsaypig.airmouse.core.MotionEngine
import com.pigsaypig.airmouse.core.MotionSettings

/**
 * Runs the sensors and the [MotionEngine] on a background thread and sends
 * the resulting actions through [HidController]. Owned by [HidService].
 */
object MotionController : SensorEventListener {

    private const val PREFS = "motion"
    private const val SAMPLE_US = 5_000 // 200 Hz

    val settings = MotionSettings()

    private var appContext: Context? = null
    private var sensorManager: SensorManager? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var sensorsOn = false

    /** Moves the pointer / sends gestures to the host. */
    var pointing = false
        set(value) {
            field = value
            updateSensors()
            onSensorThread { engine.pointing = value }
            HidController.log(if (value) "Pointing ON" else "Pointing paused")
        }

    /** Sensors on for the tuning screen, without needing pointing. */
    var monitoring = false
        set(value) { field = value; updateSensors() }

    private val sink = object : MotionEngine.Sink {
        override fun move(dx: Int, dy: Int) {
            var x = dx
            var y = dy
            while (x != 0 || y != 0) {
                val cx = x.coerceIn(-127, 127)
                val cy = y.coerceIn(-127, 127)
                HidController.send(0, cx, cy, 0, quiet = true)
                x -= cx; y -= cy
            }
        }

        override fun click(button: Int) {
            HidController.send(button, 0, 0, 0, quiet = true)
            handler?.postDelayed({ HidController.send(0, 0, 0, 0, quiet = true) }, 30)
        }

        override fun scroll(steps: Int) {
            HidController.send(0, 0, 0, steps, quiet = true)
        }

        override fun center() {
            HidController.sendAbsolute(0.5f, 0.5f)
        }
    }

    val engine = MotionEngine(settings, sink)

    fun init(ctx: Context) {
        if (appContext != null) return
        appContext = ctx.applicationContext
        sensorManager = ctx.getSystemService(SensorManager::class.java)
        load()
    }

    fun shutdown() {
        pointing = false
        monitoring = false
        updateSensors()
    }

    /** Runs [r] on the sensor thread (or right away if sensors are off). */
    fun onSensorThread(r: () -> Unit) {
        val h = handler
        if (h != null) h.post(r) else r()
    }

    // ----------------------------------------------------- UI-side actions

    fun clickFromScreen(button: Int) {
        HidController.send(button, 0, 0, 0)
        HidController.postDelayed(30) { HidController.send(0, 0, 0, 0, quiet = true) }
    }

    /** Tells the engine a finger is on the screen (screen taps jolt the watch like a pinch). */
    fun onScreenTouch(ev: android.view.MotionEvent) {
        val now = android.os.SystemClock.elapsedRealtimeNanos() / 1_000_000.0
        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> engine.setTouch(true, now)
            android.view.MotionEvent.ACTION_UP,
            android.view.MotionEvent.ACTION_CANCEL -> engine.setTouch(false, now)
        }
    }

    fun scrollFromCrown(steps: Int) {
        HidController.send(0, 0, 0, steps, quiet = true)
    }

    // ------------------------------------------------------------- sensors

    private fun updateSensors() {
        val sm = sensorManager ?: return
        val want = pointing || monitoring
        if (want && !sensorsOn) {
            val t = HandlerThread("airmouse-sensors", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY)
            t.start()
            thread = t
            handler = Handler(t.looper)
            val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            val grav = sm.getDefaultSensor(Sensor.TYPE_GRAVITY)
            if (gyro == null || accel == null) {
                HidController.log("Gyro or accelerometer missing", HidController.Level.FAIL)
            }
            gyro?.let { sm.registerListener(this, it, SAMPLE_US, handler) }
            accel?.let { sm.registerListener(this, it, SAMPLE_US, handler) }
            grav?.let { sm.registerListener(this, it, 10_000, handler) }
            sensorsOn = true
        } else if (!want && sensorsOn) {
            sm.unregisterListener(this)
            thread?.quitSafely()
            thread = null
            handler = null
            sensorsOn = false
        }
        // Keep the CPU awake while pointing so the screen dimming can't stall tracking.
        val ctx = appContext ?: return
        if (pointing) {
            if (wakeLock == null) {
                wakeLock = ctx.getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "airmouse:pointing")
                    .apply { setReferenceCounted(false); acquire(60 * 60 * 1000L) }
            }
        } else {
            wakeLock?.let { if (it.isHeld) it.release() }
            wakeLock = null
        }
    }

    override fun onSensorChanged(e: SensorEvent) {
        val tMs = e.timestamp / 1_000_000.0
        val v = e.values
        when (e.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> engine.onGyro(tMs, v[0], v[1], v[2])
            Sensor.TYPE_ACCELEROMETER -> engine.onAccel(tMs, v[0], v[1], v[2])
            Sensor.TYPE_GRAVITY -> engine.onGravity(v[0], v[1], v[2])
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // ------------------------------------------------------------ settings

    // Keys carry a "v2" suffix where meaning or units changed, so old saved
    // values (e.g. the flick threshold in rad/s) are never misread.
    fun load() {
        val p = appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE) ?: return
        settings.speed = p.getFloat("speed", settings.speed)
        settings.invertX = p.getBoolean("invertX", settings.invertX)
        settings.invertY = p.getBoolean("invertY", settings.invertY)
        settings.invertScroll = p.getBoolean("invertScroll", settings.invertScroll)
        settings.pinchEnabled = p.getBoolean("pinchEnabled", settings.pinchEnabled)
        settings.pinchThreshold = p.getFloat("pinchThreshold", settings.pinchThreshold)
        settings.pinchMaxGyro = p.getFloat("pinchMaxGyro_v2", settings.pinchMaxGyro)
        settings.pinchMinCos = p.getFloat("pinchMinCos_v2", settings.pinchMinCos)
        settings.pinchDir = if (p.getBoolean("pinchDirSet_v2", false)) floatArrayOf(
            p.getFloat("pinchDirX_v2", 0f), p.getFloat("pinchDirY_v2", 0f), p.getFloat("pinchDirZ_v2", 1f)
        ) else null
        settings.burstWindowMs = p.getInt("burstWindowMs_v2", settings.burstWindowMs)
        settings.scrollAngleDeg = p.getFloat("scrollAngleDeg_v2", settings.scrollAngleDeg)
        settings.scrollRate = p.getFloat("scrollRate_v2", settings.scrollRate)
    }

    fun save() {
        val p = appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE) ?: return
        val dir = settings.pinchDir
        p.edit()
            .putFloat("speed", settings.speed)
            .putBoolean("invertX", settings.invertX)
            .putBoolean("invertY", settings.invertY)
            .putBoolean("invertScroll", settings.invertScroll)
            .putBoolean("pinchEnabled", settings.pinchEnabled)
            .putFloat("pinchThreshold", settings.pinchThreshold)
            .putFloat("pinchMaxGyro_v2", settings.pinchMaxGyro)
            .putFloat("pinchMinCos_v2", settings.pinchMinCos)
            .putBoolean("pinchDirSet_v2", dir != null)
            .putFloat("pinchDirX_v2", dir?.get(0) ?: 0f)
            .putFloat("pinchDirY_v2", dir?.get(1) ?: 0f)
            .putFloat("pinchDirZ_v2", dir?.get(2) ?: 1f)
            .putInt("burstWindowMs_v2", settings.burstWindowMs)
            .putFloat("scrollAngleDeg_v2", settings.scrollAngleDeg)
            .putFloat("scrollRate_v2", settings.scrollRate)
            .remove("turnThreshold").remove("doubleWindowMs").remove("scrollStep")
            .apply()
    }
}
