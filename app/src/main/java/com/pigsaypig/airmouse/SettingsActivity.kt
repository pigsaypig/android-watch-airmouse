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
        root.addView(stepper("Double-pinch ms", { s.doubleWindowMs.toFloat() }, { s.doubleWindowMs = it.toInt() },
            25f, 150f, 600f) { it.toInt().toString() })

        // ---- Pointer
        root.addView(section("Pointer"))
        root.addView(stepper("Speed", { s.speed }, { s.speed = it }, 0.1f, 0.2f, 4f) {
            String.format(Locale.US, "%.1fx", it)
        })
        root.addView(toggle("Invert left/right", { s.invertX }) { s.invertX = it })
        root.addView(toggle("Invert up/down", { s.invertY }) { s.invertY = it })

        // ---- Scroll
        root.addView(section("Wrist-turn scroll"))
        root.addView(stepper("Turn threshold", { s.turnThreshold }, { s.turnThreshold = it },
            0.5f, 2f, 20f) { String.format(Locale.US, "%.1f", it) })
        root.addView(stepper("Notches per turn", { s.scrollStep.toFloat() }, { s.scrollStep = it.toInt() },
            1f, 1f, 10f) { it.toInt().toString() })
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
        ui.removeCallbacksAndMessages(null)
        if (calibrating) endCalibration(null)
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
            liveView.text = String.format(
                Locale.US,
                "noise  %5.2f\npinch  %5.2f / thr %.2f\npinches %d  gap %d ms\nturn   %5.1f / thr %.1f\nturns  %d",
                eng.noiseLevel, eng.lastPinchPeak, s.pinchThreshold, eng.pinchCount, eng.lastPinchGapMs.toInt(),
                eng.lastTurnPeak, s.turnThreshold, eng.turnCount
            )
            ui.postDelayed(this, 250)
        }
    }

    // ------------------------------------------------------- calibration

    private fun calibrate() {
        if (calibrating) return
        calibrating = true
        calibView.text = "Rest your arm and hold still…"
        MotionController.onSensorThread { eng.resetRecentPeak() }
        ui.postDelayed({
            if (!calibrating) return@postDelayed
            val noise = eng.recentPeak
            calibView.text = "Now pinch firmly 5 times\n(noise ${fmt(noise)})"
            MotionController.onSensorThread {
                eng.calibrationMin = maxOf(noise * 2f, 0.5f)
                eng.calibrating = true
            }
            ui.postDelayed({
                if (!calibrating) return@postDelayed
                MotionController.onSensorThread {
                    val peaks = ArrayList(eng.calibrationPeaks)
                    eng.calibrating = false
                    ui.post {
                        if (calibrating) endCalibration(MotionEngine.suggestPinchThreshold(noise, peaks), noise, peaks)
                    }
                }
            }, 7000)
        }, 2500)
    }

    private fun endCalibration(thr: Float?, noise: Float = 0f, peaks: List<Float> = emptyList()) {
        calibrating = false
        MotionController.onSensorThread { eng.calibrating = false }
        val peakText = peaks.sortedDescending().take(5).joinToString(" ") { fmt(it) }
        if (thr != null) {
            s.pinchThreshold = thr
            MotionController.save()
            refreshers.forEach { it() }
            calibView.text = "Threshold set to ${fmt(thr)}"
            HidController.log("Calibrated: noise ${fmt(noise)}, peaks [$peakText] → thr ${fmt(thr)}", Level.OK)
        } else if (peaks.isNotEmpty() || noise > 0f) {
            calibView.text = "Not enough clear pinches. Try again"
            HidController.log("Calibration failed: noise ${fmt(noise)}, peaks [$peakText]", Level.WARN)
        } else {
            calibView.text = ""
        }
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
