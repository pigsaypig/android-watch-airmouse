package com.pigsaypig.airmouse

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.pigsaypig.airmouse.HidController.Level

/**
 * Phase 0b: Bluetooth HID test screen. The HID registration itself lives in
 * [HidController], kept alive by the [HidService] foreground service.
 */
@SuppressLint("MissingPermission")
class MainActivity : Activity(), HidController.Listener {

    private lateinit var logView: TextView
    private lateinit var statusView: TextView
    private lateinit var deviceList: LinearLayout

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
        root.addView(TextView(this).apply {
            text = "Air Mouse\nHID test v0.2"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        })
        statusView = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 8)
        }
        root.addView(statusView)

        root.addView(button("1. Make discoverable") { makeDiscoverable() })
        root.addView(button("2. Paired devices") { showBonded() })
        deviceList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(deviceList)
        root.addView(button("Nudge right →") { nudge() })
        root.addView(button("Draw square") { drawSquare() })
        root.addView(button("Left click") { click() })
        root.addView(button("Scroll down") { scroll(-3) })
        root.addView(button("Disconnect") { HidController.disconnect() })
        root.addView(button("Re-register mouse") { HidController.register() })
        root.addView(button("Stop service") { HidService.stop(this) })

        root.addView(TextView(this).apply {
            text = "— Log —"
            gravity = Gravity.CENTER
            setTextColor(Color.GRAY)
            setPadding(0, 16, 0, 4)
        })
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
        scroll.requestFocus() // lets the crown scroll the page

        if (HidController.history.isEmpty()) {
            HidController.log("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MODEL}")
            logSensors()
        }

        val wanted = mutableListOf(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_ADVERTISE
        )
        if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        val needed = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isEmpty()) HidService.start(this) else requestPermissions(needed.toTypedArray(), 1)
    }

    override fun onStart() {
        super.onStart()
        logView.text = HidController.history.joinToString("\n", postfix = "\n")
        HidController.listener = this
    }

    override fun onStop() {
        if (HidController.listener === this) HidController.listener = null
        super.onStop()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        val denied = perms.filterIndexed { i, _ -> results.getOrNull(i) != PackageManager.PERMISSION_GRANTED }
        if (denied.isNotEmpty()) {
            HidController.log("Permission denied: ${denied.joinToString { it.substringAfterLast('.') }}", Level.WARN)
        }
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
            HidService.start(this)
        } else {
            onStatus("Bluetooth permission needed", Level.FAIL)
        }
    }

    // ----------------------------------------------------- Listener (UI)

    override fun onLog(line: String) {
        logView.append("$line\n")
    }

    override fun onStatus(text: String, level: Level) {
        statusView.text = text
        statusView.setTextColor(
            when (level) {
                Level.OK -> Color.GREEN
                Level.FAIL -> Color.RED
                else -> Color.YELLOW
            }
        )
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    // ------------------------------------------------------------ Sensors

    private fun logSensors() {
        val sm = getSystemService(SensorManager::class.java) ?: return
        fun info(type: Int, name: String) {
            val s = sm.getDefaultSensor(type)
            val desc = if (s == null) "missing" else {
                val hz = if (s.minDelay > 0) 1_000_000 / s.minDelay else 0
                "${s.name} (max $hz Hz)"
            }
            HidController.log("$name: $desc")
        }
        info(Sensor.TYPE_GYROSCOPE, "Gyro")
        info(Sensor.TYPE_GYROSCOPE_UNCALIBRATED, "Gyro raw")
        info(Sensor.TYPE_ACCELEROMETER, "Accel raw")
        info(Sensor.TYPE_LINEAR_ACCELERATION, "Linear accel")
        info(Sensor.TYPE_GAME_ROTATION_VECTOR, "Game rotation")
    }

    // ------------------------------------------------------------ Pairing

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
        HidController.postDelayed(6000) {
            val mode = try { HidController.adapter?.scanMode } catch (e: Exception) { null }
            if (mode == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE) {
                HidController.log("Watch is discoverable. Pair it from the PC now", Level.OK)
            } else {
                HidController.log("Not discoverable (scan mode $mode)", Level.WARN)
            }
        }
    }

    private fun showBonded() {
        deviceList.removeAllViews()
        val bonded = try { HidController.adapter?.bondedDevices.orEmpty() } catch (e: Exception) { emptySet() }
        if (bonded.isEmpty()) {
            HidController.log("No paired devices")
            return
        }
        HidController.log("${bonded.size} paired device(s). Tap one to connect")
        bonded.forEach { d ->
            deviceList.addView(button("→ ${HidController.label(d)}") { HidController.connect(d) })
        }
    }

    // ------------------------------------------------------------ Reports

    private fun nudge() {
        if (HidController.send(0, 40, 0, 0)) HidController.log("Sent move right. Did the pointer move?", Level.OK)
    }

    private fun drawSquare() {
        if (HidController.host == null) { HidController.log("Not connected to a host", Level.WARN); return }
        val steps = listOf(10 to 0, 0 to 10, -10 to 0, 0 to -10)
        var t = 0L
        steps.forEach { (dx, dy) ->
            repeat(15) {
                HidController.postDelayed(t) { HidController.send(0, dx, dy, 0) }
                t += 15
            }
        }
        HidController.log("Drawing a square")
    }

    private fun click() {
        if (HidController.send(1, 0, 0, 0)) {
            HidController.postDelayed(40) { HidController.send(0, 0, 0, 0) }
            HidController.log("Sent left click", Level.OK)
        }
    }

    private fun scroll(amount: Int) {
        if (HidController.send(0, 0, 0, amount)) HidController.log("Sent scroll", Level.OK)
    }
}
