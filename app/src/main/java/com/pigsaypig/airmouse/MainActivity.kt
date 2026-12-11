package com.pigsaypig.airmouse

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Phase 0: Bluetooth HID feasibility test.
 *
 * Checks, step by step and on screen, whether this watch can act as a
 * Bluetooth mouse: HID Device profile available -> app registered ->
 * host connects -> mouse reports move the pointer.
 */
@SuppressLint("MissingPermission")
class MainActivity : Activity() {

    private val tag = "AirMouseTest"
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var logView: TextView
    private lateinit var statusView: TextView
    private lateinit var deviceList: LinearLayout

    private var adapter: BluetoothAdapter? = null
    private var hid: BluetoothHidDevice? = null
    private var host: BluetoothDevice? = null
    private var registered = false

    // ---- HID mouse report descriptor (report ID 1: 3 buttons, X, Y, wheel) ----
    private val reportId = 1
    private val mouseDescriptor = byteArrayOf(
        0x05, 0x01,             // Usage Page (Generic Desktop)
        0x09, 0x02,             // Usage (Mouse)
        0xA1.toByte(), 0x01,    // Collection (Application)
        0x85.toByte(), 0x01,    //   Report ID (1)
        0x09, 0x01,             //   Usage (Pointer)
        0xA1.toByte(), 0x00,    //   Collection (Physical)
        0x05, 0x09,             //     Usage Page (Buttons)
        0x19, 0x01,             //     Usage Minimum (1)
        0x29, 0x03,             //     Usage Maximum (3)
        0x15, 0x00,             //     Logical Minimum (0)
        0x25, 0x01,             //     Logical Maximum (1)
        0x95.toByte(), 0x03,    //     Report Count (3)
        0x75, 0x01,             //     Report Size (1)
        0x81.toByte(), 0x02,    //     Input (Data, Var, Abs)
        0x95.toByte(), 0x01,    //     Report Count (1)
        0x75, 0x05,             //     Report Size (5)
        0x81.toByte(), 0x03,    //     Input (Const) padding
        0x05, 0x01,             //     Usage Page (Generic Desktop)
        0x09, 0x30,             //     Usage (X)
        0x09, 0x31,             //     Usage (Y)
        0x09, 0x38,             //     Usage (Wheel)
        0x15, 0x81.toByte(),    //     Logical Minimum (-127)
        0x25, 0x7F,             //     Logical Maximum (127)
        0x75, 0x08,             //     Report Size (8)
        0x95.toByte(), 0x03,    //     Report Count (3)
        0x81.toByte(), 0x06,    //     Input (Data, Var, Rel)
        0xC0.toByte(),          //   End Collection
        0xC0.toByte()           // End Collection
    )

    // ------------------------------------------------------------------ UI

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
            text = "Air Mouse\nHID test"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        })
        statusView = TextView(this).apply {
            text = "Starting…"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.YELLOW)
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
        root.addView(button("Disconnect") { disconnect() })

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

        log("Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT}), ${android.os.Build.MODEL}")
        checkSensors()

        val needed = arrayOf(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_ADVERTISE
        ).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isEmpty()) startHid() else requestPermissions(needed.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        val denied = perms.filterIndexed { i, _ -> results.getOrNull(i) != PackageManager.PERMISSION_GRANTED }
        if (denied.isNotEmpty()) {
            fail("Permission denied: ${denied.joinToString { it.substringAfterLast('.') }}")
            if (Manifest.permission.BLUETOOTH_CONNECT in denied) return
        } else {
            log("OK  Bluetooth permissions granted")
        }
        startHid()
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun log(msg: String) {
        Log.i(tag, msg)
        val t = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        runOnUiThread { logView.append("$t $msg\n") }
    }

    private fun status(msg: String, color: Int = Color.YELLOW) = runOnUiThread {
        statusView.text = msg
        statusView.setTextColor(color)
    }

    private fun fail(msg: String) {
        log("FAIL $msg")
        status(msg, Color.RED)
    }

    // ------------------------------------------------------------- Sensors

    private fun checkSensors() {
        val sm = getSystemService(SensorManager::class.java)
        val gyro = sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        val accel = sm?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
            ?: sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        fun info(s: Sensor?) = if (s == null) "missing" else {
            val hz = if (s.minDelay > 0) 1_000_000 / s.minDelay else 0
            "${s.name} (max ${hz} Hz)"
        }
        log("Gyro: ${info(gyro)}")
        log("Accel: ${info(accel)}")
    }

    // ----------------------------------------------------------------- HID

    private fun startHid() {
        val bt = getSystemService(BluetoothManager::class.java)?.adapter
        if (bt == null) { fail("No Bluetooth adapter"); return }
        adapter = bt
        if (!bt.isEnabled) { fail("Bluetooth is off — turn it on and reopen"); return }
        log("OK  Bluetooth on (${bt.name})")

        val requested = try {
            bt.getProfileProxy(this, profileListener, BluetoothProfile.HID_DEVICE)
        } catch (e: Exception) {
            log("getProfileProxy threw: $e"); false
        }
        if (!requested) {
            fail("HID Device profile NOT supported on this watch")
            return
        }
        log("..  HID profile requested, waiting…")
        status("Waiting for HID profile…")
        handler.postDelayed({
            if (hid == null) fail("HID profile never connected (likely disabled on this watch)")
        }, 6000)
    }

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            hid = proxy as BluetoothHidDevice
            log("OK  HID Device profile connected")
            registerMouse()
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            hid = null
            registered = false
            fail("HID profile disconnected")
        }
    }

    private fun registerMouse() {
        val h = hid ?: return
        val sdp = BluetoothHidDeviceAppSdpSettings(
            "Watch Air Mouse",
            "Pixel Watch air mouse",
            "pigsaypig",
            BluetoothHidDevice.SUBCLASS1_MOUSE,
            mouseDescriptor
        )
        val ok = try {
            h.registerApp(sdp, null, null, mainExecutor, hidCallback)
        } catch (e: Exception) {
            log("registerApp threw: $e"); false
        }
        if (ok) log("..  registerApp sent, waiting…") else fail("registerApp refused")
    }

    private val hidCallback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, isRegistered: Boolean) {
            registered = isRegistered
            if (isRegistered) {
                log("OK  Registered as Bluetooth mouse")
                status("Ready. Pair or connect a device", Color.GREEN)
                pluggedDevice?.let { log("..  Host remembered: ${label(it)}") }
            } else {
                fail("Mouse app unregistered")
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            val s = when (state) {
                BluetoothProfile.STATE_CONNECTED -> "CONNECTED"
                BluetoothProfile.STATE_CONNECTING -> "connecting"
                BluetoothProfile.STATE_DISCONNECTING -> "disconnecting"
                else -> "disconnected"
            }
            log("..  ${label(device)}: $s")
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    host = device
                    log("OK  Host connected. Try the Nudge button")
                    status("Connected: ${label(device)}", Color.GREEN)
                }
                BluetoothProfile.STATE_DISCONNECTED -> if (host == device) {
                    host = null
                    status("Disconnected", Color.YELLOW)
                }
            }
        }

        override fun onGetReport(device: BluetoothDevice, type: Byte, id: Byte, bufferSize: Int) {
            log("..  Host asked for report (type $type id $id)")
            hid?.replyReport(device, type, id, ByteArray(4))
        }

        override fun onSetProtocol(device: BluetoothDevice, protocol: Byte) {
            log("..  Host set protocol $protocol")
        }
    }

    private fun label(d: BluetoothDevice): String = d.name ?: d.address

    // ------------------------------------------------------------- Pairing

    private fun makeDiscoverable() {
        val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
            .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120)
        try {
            startActivity(intent)
            log("..  Asked to be discoverable for 120 s")
        } catch (e: ActivityNotFoundException) {
            log("WARN No discoverable dialog on this watch")
        } catch (e: Exception) {
            log("WARN Discoverable request failed: $e")
        }
        handler.postDelayed({
            val mode = try { adapter?.scanMode } catch (e: Exception) { null }
            if (mode == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE) {
                log("OK  Watch is discoverable. Pair it from your device's Bluetooth settings")
            } else {
                log("WARN Not discoverable (scan mode $mode). Try 'Paired devices' instead")
            }
        }, 5000)
    }

    private fun showBonded() {
        deviceList.removeAllViews()
        val bonded = try { adapter?.bondedDevices.orEmpty() } catch (e: Exception) { emptySet() }
        if (bonded.isEmpty()) {
            log("..  No paired devices")
            return
        }
        log("..  ${bonded.size} paired device(s). Tap one to connect as mouse")
        bonded.forEach { d ->
            deviceList.addView(button("→ ${label(d)}") { connectTo(d) })
        }
    }

    private fun connectTo(d: BluetoothDevice) {
        val h = hid
        if (h == null || !registered) { fail("Mouse not registered yet"); return }
        val ok = try { h.connect(d) } catch (e: Exception) { log("connect threw: $e"); false }
        log(if (ok) "..  Connecting to ${label(d)}…" else "FAIL connect() refused for ${label(d)}")
    }

    private fun disconnect() {
        val h = hid ?: return
        host?.let { h.disconnect(it) }
    }

    // ------------------------------------------------------------- Reports

    private fun send(buttons: Int, dx: Int, dy: Int, wheel: Int): Boolean {
        val h = hid
        val d = host
        if (h == null || d == null) { log("WARN Not connected to a host"); return false }
        val report = byteArrayOf(
            buttons.toByte(),
            dx.coerceIn(-127, 127).toByte(),
            dy.coerceIn(-127, 127).toByte(),
            wheel.coerceIn(-127, 127).toByte()
        )
        val ok = h.sendReport(d, reportId, report)
        if (!ok) log("FAIL sendReport returned false")
        return ok
    }

    private fun nudge() {
        if (send(0, 40, 0, 0)) log("OK  Sent move right. Did the pointer move?")
    }

    private fun drawSquare() {
        if (host == null) { log("WARN Not connected to a host"); return }
        val steps = listOf(10 to 0, 0 to 10, -10 to 0, 0 to -10)
        var t = 0L
        steps.forEach { (dx, dy) ->
            repeat(15) {
                handler.postDelayed({ send(0, dx, dy, 0) }, t)
                t += 15
            }
        }
        log("..  Drawing a square")
    }

    private fun click() {
        if (send(1, 0, 0, 0)) {
            handler.postDelayed({ send(0, 0, 0, 0) }, 40)
            log("OK  Sent left click")
        }
    }

    private fun scroll(amount: Int) {
        if (send(0, 0, 0, amount)) log("OK  Sent scroll")
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try {
            hid?.unregisterApp()
            adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid)
        } catch (_: Exception) {}
        super.onDestroy()
    }
}
