package com.pigsaypig.airmouse

import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.pigsaypig.airmouse.HidController.Level
import com.pigsaypig.airmouse.core.MotionEngine
import java.util.Locale

/**
 * Settings + live tuning + pairing + debug log. Turn the crown to scroll.
 */
@SuppressLint("MissingPermission", "SetTextI18n")
class SettingsActivity : Activity(), HidController.Listener {

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var logView: TextView
    private lateinit var statusView: TextView
    private lateinit var liveView: TextView
    private lateinit var calibView: TextView
    private lateinit var deviceList: LinearLayout
    private val refreshers = ArrayList<() -> Unit>()
    private var calibrating = false

    private val s get() = MotionController.settings
    private val eng get() = MotionController.engine

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val dm = resources.displayMetrics
        val sidePad = (dm.widthPixels * 0.12f).toInt()
        val topPad = (dm.heightPixels * 0.10f).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(sidePad, topPad, sidePad, topPad * 2)
        }

        root.addView(title("Settings"))
        statusView = TextView(this).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, 4, 0, 8)
        }
        root.addView(statusView)

        // ---- Live readout
        root.addView(section("Mode"))
        root.addView(toggle("Trackpad mode", { MotionController.trackpadMode }) { MotionController.trackpadMode = it })
        root.addView(stepper("Trackpad speed", { MotionController.trackpadSpeed }, { MotionController.trackpadSpeed = it },
            0.25f, 0.5f, 8f) { String.format(Locale.US, "%.2fx", it) })
        root.addView(toggle("Right-hand wearer", { s.rightHand }) { s.rightHand = it })
        root.addView(toggle("Buzz on click", { MotionController.hapticClicks }) { MotionController.hapticClicks = it })

        root.addView(section("Live sensor readout"))
        liveView = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.MONOSPACE
        }
        root.addView(liveView)

        // ---- Pinch
        root.addView(section("Pinch"))
        root.addView(button("Calibrate pinch") { calibrate() })
        calibView = TextView(this).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.YELLOW)
        }
        root.addView(calibView)
        root.addView(toggle("Pinch clicks", { s.pinchEnabled }) { s.pinchEnabled = it })
        root.addView(stepper("Pinch threshold", { s.pinchThreshold }, { s.pinchThreshold = it },
            0.25f, 0.5f, 30f) { String.format(Locale.US, "%.2f", it) })
        root.addView(stepper("Max wrist move", { s.pinchMaxGyro }, { s.pinchMaxGyro = it },
            0.25f, 0.5f, 8f) { String.format(Locale.US, "%.2f", it) })
        root.addView(stepper("Double-pinch ms", { s.doubleWindowMs.toFloat() }, { s.doubleWindowMs = it.toInt() },
            25f, 150f, 700f) { it.toInt().toString() })
        root.addView(section("Strict pinch checks\n(all off = simple, like v0.3)"))
        root.addView(toggle("Stand out from movement", { s.strictSpike }) { s.strictSpike = it })
        root.addView(toggle("Short tap only", { s.strictShort }) { s.strictShort = it })
        root.addView(toggle("Wrist still", { s.strictWrist }) { s.strictWrist = it })
        root.addView(toggle("Same direction", { s.strictDirection }) { s.strictDirection = it })
        root.addView(button("Clear direction check") {
            s.pinchDir = null
            MotionController.save()
            HidController.log("Pinch direction check off")
        })

        // ---- Pointer
        root.addView(section("Pointer"))
        root.addView(stepper("Speed", { s.speed }, { s.speed = it }, 0.1f, 0.2f, 4f) {
            String.format(Locale.US, "%.1fx", it)
        })
        root.addView(toggle("Invert left/right", { s.invertX }) { s.invertX = it })
        root.addView(toggle("Invert up/down", { s.invertY }) { s.invertY = it })

        // ---- Scroll
        root.addView(section("Tilt scroll"))
        root.addView(toggle("Tilt scroll", { s.scrollEnabled }) { s.scrollEnabled = it })
        root.addView(stepper("Face up angle\n(scroll down)", { s.scrollCeilingDeg }, { s.scrollCeilingDeg = it },
            5f, 10f, 85f) { "${it.toInt()}°" })
        root.addView(stepper("Face down angle\n(scroll up)", { s.scrollFloorDeg }, { s.scrollFloorDeg = it },
            5f, 10f, 85f) { "${it.toInt()}°" })
        root.addView(stepper("Scroll speed", { s.scrollRate }, { s.scrollRate = it },
            1f, 1f, 30f) { "${it.toInt()}/s" })
        root.addView(toggle("Invert scroll", { s.invertScroll }) { s.invertScroll = it })

        // ---- Devices
        root.addView(section("Devices"))
        root.addView(button("Make discoverable") { makeDiscoverable() })
        root.addView(button("Paired devices") { showBonded() })
        deviceList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(deviceList)
        root.addView(button("Disconnect") { HidController.disconnect() })

        // ---- Debug
        root.addView(section("Debug"))
        root.addView(button("Nudge right →") {
            if (HidController.send(0, 40, 0, 0)) HidController.log("Sent move right", Level.OK)
        })
        root.addView(button("Re-register mouse") { HidController.register() })
        root.addView(button("Log sensor info") { logSensors() })
        root.addView(button("Stop service") { HidService.stop(this); finishAffinity() })

        root.addView(section("Log"))
        logView = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.WHITE)
            setTextIsSelectable(true)
        }
        root.addView(logView)

        val scroll = ScrollView(this).apply {
            addView(root)
            isFocusable = true
            isFocusableInTouchMode = true
        }
        setContentView(scroll)
        scroll.requestFocus()
    }

    override fun onStart() {
        super.onStart()
        logView.text = HidController.history.joinToString("\n", postfix = "\n")
        HidController.listener = this
        MotionController.monitoring = true
        ui.post(liveTick)
    }

    override fun onStop() {
        MotionController.clearTouch()
        ui.removeCallbacksAndMessages(null)
        if (calibrating) endCalibration()
        MotionController.monitoring = false
        if (HidController.listener === this) HidController.listener = null
        MotionController.save()
        super.onStop()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        MotionController.onScreenTouch(ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun onLog(line: String) { logView.append("$line\n") }

    override fun onStatus(text: String, level: Level) {
        statusView.text = text
        statusView.setTextColor(
            when (level) { Level.OK -> Color.GREEN; Level.FAIL -> Color.RED; else -> Color.YELLOW }
        )
    }

    private val liveTick = object : Runnable {
        override fun run() {
            val e = eng.lastEvent
            val dir = s.pinchDir
            liveView.text = buildString {
                append(String.format(Locale.US, "noise %5.2f  movement %5.2f\n", eng.noiseLevel, eng.backgroundLevel))
                append("pinches ${eng.pinchCount}  clicks L${eng.leftClicks} R${eng.rightClicks}\n")
                append("rejected ${eng.rejectedCount}")
                if (eng.rejections.isNotEmpty()) {
                    append(": ")
                    append(eng.rejections.entries.joinToString(", ") { "${it.key} ${it.value}" })
                }
                append("\n")
                if (e != null) {
                    append(String.format(Locale.US, "jolt  %5.2f / thr %.2f\n", e.peak, s.pinchThreshold))
                    append(String.format(Locale.US, "wrist %5.2f / max %.2f\n", e.gyroDelta, s.pinchMaxGyro))
                    if (e.dirMatch >= 0) append(String.format(Locale.US, "match %5.2f / min %.2f\n", e.dirMatch, s.pinchMinCos))
                    else append("match  (no direction set)\n")
                    append("→ ${e.verdict}\n")
                }
                val strict = listOfNotNull(
                    "movement".takeIf { s.strictSpike }, "short".takeIf { s.strictShort },
                    "wrist".takeIf { s.strictWrist }, "direction".takeIf { s.strictDirection && dir != null },
                )
                append(if (strict.isEmpty()) "strict checks: none\n" else "strict: ${strict.joinToString()}\n")
                val el = eng.faceElevationDeg
                append(if (el.isNaN()) "face  --\n" else String.format(Locale.US,
                    "face %+4.0f° (up %.0f° / down %.0f°)\n", el, s.scrollCeilingDeg, s.scrollFloorDeg))
                append(when {
                    eng.scrolling -> "SCROLLING"
                    MotionController.pointing && !eng.scrollArmed -> "pointing (scroll arms at neutral)"
                    MotionController.pointing -> "pointing"
                    else -> "paused"
                })
            }
            ui.postDelayed(this, 250)
        }
    }

    // ------------------------------------------------------- calibration

    private fun calibrate() {
        if (calibrating) return
        calibrating = true
        // Phase 1: measure the jolts that ordinary pointing movement makes, so the
        // pinch threshold sits above them (resting noise is far too low).
        calibView.text = "Move your arm around\nlike pointing…"
        MotionController.onSensorThread { eng.collectingNoise = true }
        ui.postDelayed({
            if (!calibrating) return@postDelayed
            // Sample lists are only touched on the sensor thread.
            MotionController.onSensorThread {
                val noise = MotionEngine.percentile(ArrayList(eng.noiseSamples), 0.98f)
                eng.collectingNoise = false
                eng.calibrationMin = maxOf(noise * 2f, 0.5f)
                eng.calibrating = true
                ui.post { if (calibrating) pinchPhase(noise) }
            }
        }, 3500)
    }

    /** Phase 2: the user pinches 5 times while the arm is still. */
    private fun pinchPhase(noise: Float) {
        calibView.text = "Now hold still and\npinch firmly 5 times\n(movement ${fmt(noise)})"
        ui.postDelayed({
            if (!calibrating) return@postDelayed
            MotionController.onSensorThread {
                val samples = ArrayList(eng.calibrationSamples)
                eng.calibrating = false
                ui.post { if (calibrating) endCalibration(noise, samples) }
            }
        }, 7000)
    }

    private fun endCalibration(noise: Float = 0f, samples: List<MotionEngine.CalibSample>? = null) {
        calibrating = false
        MotionController.onSensorThread { eng.calibrating = false; eng.collectingNoise = false }
        if (samples == null) { calibView.text = ""; return }
        // The 5 strongest jolts are taken as the pinches.
        val top = samples.sortedByDescending { it.peak }.take(5)
        val peakText = top.joinToString(" ") { fmt(it.peak) }
        val thr = MotionEngine.suggestPinchThreshold(noise, top.map { it.peak })
        if (thr == null) {
            calibView.text = "Pinches didn't stand out\nfrom arm movement. Try again,\npinching firmly"
            HidController.log("Calibration failed: noise ${fmt(noise)}, peaks [$peakText]", Level.WARN)
            return
        }
        s.pinchThreshold = thr
        s.pinchMaxGyro = MotionEngine.suggestMaxGyro(top.map { it.gyroDelta })
        val dir = MotionEngine.suggestDirection(top.map { it.dir })
        s.pinchDir = dir?.first
        if (dir != null) s.pinchMinCos = dir.second
        MotionController.save()
        refreshers.forEach { it() }
        calibView.text = "Done. Threshold ${fmt(thr)}" +
            if (dir != null) "\nDirection check ON" else "\nNo clear direction"
        HidController.log(
            "Calibrated: noise ${fmt(noise)}, peaks [$peakText] → thr ${fmt(thr)}, " +
                "max wrist ${fmt(s.pinchMaxGyro)}, direction ${if (dir != null) "min ${fmt(dir.second)}" else "off"}",
            Level.OK
        )
    }

    private fun fmt(v: Float) = String.format(Locale.US, "%.2f", v)

    // ------------------------------------------------------------ widgets

    private fun title(text: String) = TextView(this).apply {
        this.text = text
        textSize = 16f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
    }

    private fun section(text: String) = TextView(this).apply {
        this.text = text
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(Color.rgb(130, 180, 255))
        setPadding(0, 20, 0, 4)
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun toggle(label: String, get: () -> Boolean, set: (Boolean) -> Unit): Button {
        val b = Button(this).apply { isAllCaps = false }
        val refresh = { b.text = "$label: ${if (get()) "ON" else "OFF"}" }
        refresh()
        refreshers += refresh
        b.setOnClickListener {
            set(!get())
            MotionController.save()
            refresh()
        }
        return b
    }

    private fun stepper(
        label: String, get: () -> Float, set: (Float) -> Unit,
        step: Float, min: Float, max: Float, format: (Float) -> String,
    ): LinearLayout {
        val value = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        }
        val refresh = { value.text = "$label\n${format(get())}" }
        refresh()
        refreshers += refresh
        fun change(delta: Float) {
            set((get() + delta).coerceIn(min, max))
            MotionController.save()
            refresh()
        }
        val minus = Button(this).apply { text = "−"; setOnClickListener { change(-step) } }
        val plus = Button(this).apply { text = "+"; setOnClickListener { change(step) } }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(minus, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(value, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 2f))
            addView(plus, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    // ------------------------------------------------------------ devices

    private fun makeDiscoverable() {
        val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
            .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120)
        try {
            startActivity(intent)
            HidController.log("Asked to be discoverable for 120 s")
        } catch (e: ActivityNotFoundException) {
            HidController.log("No discoverable dialog on this watch", Level.WARN)
        } catch (e: Exception) {
            HidController.log("Discoverable request failed: $e", Level.WARN)
        }
    }

    private fun showBonded() {
        deviceList.removeAllViews()
        val bonded = try { HidController.adapter?.bondedDevices.orEmpty() } catch (e: Exception) { emptySet() }
        if (bonded.isEmpty()) {
            HidController.log("No paired devices")
            return
        }
        bonded.forEach { d ->
            deviceList.addView(button("→ ${HidController.label(d)}") { HidController.connect(d) })
        }
    }

    private fun logSensors() {
        val sm = getSystemService(SensorManager::class.java) ?: return
        HidController.log("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MODEL}")
        listOf(
            Sensor.TYPE_GYROSCOPE to "Gyro",
            Sensor.TYPE_ACCELEROMETER to "Accel",
            Sensor.TYPE_GRAVITY to "Gravity",
        ).forEach { (type, name) ->
            val sensor = sm.getDefaultSensor(type)
            val hz = sensor?.let { if (it.minDelay > 0) 1_000_000 / it.minDelay else 0 }
            HidController.log("$name: ${sensor?.name ?: "missing"} ${hz?.let { "(max $it Hz)" } ?: ""}")
        }
    }
}
