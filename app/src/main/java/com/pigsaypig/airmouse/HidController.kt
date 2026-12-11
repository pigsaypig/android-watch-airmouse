package com.pigsaypig.airmouse

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Owns the Bluetooth HID Device registration. Lives in the app process and is
 * driven by [HidService], so the registration survives the activity going to
 * the background (Android unregisters HID apps that are not foreground).
 */
@SuppressLint("MissingPermission")
object HidController {

    private const val TAG = "AirMouse"
    private const val REPORT_ID = 1
    private const val MAX_RETRIES = 5

    enum class Level { INFO, OK, WARN, FAIL }

    interface Listener {
        fun onLog(line: String)
        fun onStatus(text: String, level: Level)
    }

    var listener: Listener? = null
        set(value) {
            field = value
            value?.onStatus(statusText, statusLevel)
        }

    val history = ArrayList<String>()
    private var statusText = "Starting…"
    private var statusLevel = Level.INFO

    private val handler = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    var adapter: BluetoothAdapter? = null
        private set
    @Volatile private var hid: BluetoothHidDevice? = null
    @Volatile var host: BluetoothDevice? = null
        private set
    @Volatile var registered = false
        private set
    private var running = false
    private var retries = 0

    // HID mouse report descriptor (report ID 1: 3 buttons, X, Y, wheel)
    private val mouseDescriptor = byteArrayOf(
        0x05, 0x01, 0x09, 0x02, 0xA1.toByte(), 0x01,
        0x85.toByte(), 0x01,
        0x09, 0x01, 0xA1.toByte(), 0x00,
        0x05, 0x09, 0x19, 0x01, 0x29, 0x03, 0x15, 0x00, 0x25, 0x01,
        0x95.toByte(), 0x03, 0x75, 0x01, 0x81.toByte(), 0x02,
        0x95.toByte(), 0x01, 0x75, 0x05, 0x81.toByte(), 0x03,
        0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x38,
        0x15, 0x81.toByte(), 0x25, 0x7F, 0x75, 0x08, 0x95.toByte(), 0x03,
        0x81.toByte(), 0x06,
        0xC0.toByte(), 0xC0.toByte()
    )

    // ------------------------------------------------------------- logging

    fun log(msg: String, level: Level = Level.INFO) {
        val prefix = when (level) {
            Level.INFO -> ".. "; Level.OK -> "OK "; Level.WARN -> "WARN"; Level.FAIL -> "FAIL"
        }
        val t = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "$t $prefix $msg"
        Log.i(TAG, line)
        handler.post {
            history.add(line)
            if (history.size > 300) history.removeAt(0)
            listener?.onLog(line)
        }
    }

    private fun status(text: String, level: Level) {
        handler.post {
            statusText = text
            statusLevel = level
            listener?.onStatus(text, level)
        }
    }

    private fun fail(msg: String) {
        log(msg, Level.FAIL)
        status(msg, Level.FAIL)
    }

    // ------------------------------------------------------------ lifecycle

    fun start(ctx: Context) {
        if (running) return
        running = true
        retries = 0
        appContext = ctx.applicationContext
        val bt = ctx.getSystemService(BluetoothManager::class.java)?.adapter
        if (bt == null) { fail("No Bluetooth adapter"); return }
        adapter = bt
        if (!bt.isEnabled) { fail("Bluetooth is off. Turn it on and reopen"); return }
        log("Bluetooth on (${bt.name})", Level.OK)

        val requested = try {
            bt.getProfileProxy(appContext, profileListener, BluetoothProfile.HID_DEVICE)
        } catch (e: Exception) {
            log("getProfileProxy threw: $e"); false
        }
        if (!requested) { fail("HID Device profile NOT supported"); return }
        log("HID profile requested, waiting…")
        status("Waiting for HID profile…", Level.INFO)
        handler.postDelayed({
            if (running && hid == null) fail("HID profile never connected")
        }, 6000)
    }

    fun stop() {
        if (!running) return
        running = false
        handler.removeCallbacksAndMessages(null)
        try {
            host?.let { hid?.disconnect(it) }
            hid?.unregisterApp()
            adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid)
        } catch (_: Exception) {}
        hid = null
        host = null
        registered = false
        log("Stopped")
        status("Stopped", Level.WARN)
    }

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            hid = proxy as BluetoothHidDevice
            log("HID Device profile connected", Level.OK)
            register()
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            hid = null
            registered = false
            fail("HID profile disconnected")
        }
    }

    /** Registers (or re-registers) the mouse with the Bluetooth stack. */
    fun register() {
        val h = hid ?: run { log("HID profile not ready", Level.WARN); return }
        val ctx = appContext ?: return
        val sdp = BluetoothHidDeviceAppSdpSettings(
            "Watch Air Mouse", "Pixel Watch air mouse", "pigsaypig",
            BluetoothHidDevice.SUBCLASS1_MOUSE, mouseDescriptor
        )
        val ok = try {
            h.registerApp(sdp, null, null, ctx.mainExecutor, hidCallback)
        } catch (e: Exception) {
            log("registerApp threw: $e"); false
        }
        if (ok) log("registerApp sent, waiting…") else fail("registerApp refused")
    }

    private val hidCallback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, isRegistered: Boolean) {
            registered = isRegistered
            if (isRegistered) {
                retries = 0
                log("Registered as Bluetooth mouse", Level.OK)
                status("Ready. Pair or connect a device", Level.OK)
                pluggedDevice?.let { log("Last host: ${label(it)}") }
                reconnectLastHost(pluggedDevice)
            } else {
                host = null
                log("Mouse app unregistered", Level.WARN)
                if (running && retries < MAX_RETRIES) {
                    retries++
                    status("Re-registering ($retries)…", Level.WARN)
                    handler.postDelayed({ if (running && !registered) register() }, 1500)
                } else {
                    status("Mouse app unregistered", Level.FAIL)
                }
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            val s = when (state) {
                BluetoothProfile.STATE_CONNECTED -> "CONNECTED"
                BluetoothProfile.STATE_CONNECTING -> "connecting"
                BluetoothProfile.STATE_DISCONNECTING -> "disconnecting"
                else -> "disconnected"
            }
            log("${label(device)}: $s")
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    host = device
                    log("Host connected", Level.OK)
                    appContext?.getSharedPreferences("hid", Context.MODE_PRIVATE)?.edit()
                        ?.putString("lastHost", device.address)?.apply()
                    status("Connected: ${label(device)}", Level.OK)
                }
                BluetoothProfile.STATE_DISCONNECTED -> if (host == device || host == null) {
                    host = null
                    if (registered) status("Ready. Pair or connect a device", Level.OK)
                }
            }
        }

        override fun onGetReport(device: BluetoothDevice, type: Byte, id: Byte, bufferSize: Int) {
            log("Host asked for report (type $type id $id)")
            hid?.replyReport(device, type, id, ByteArray(4))
        }

        override fun onSetProtocol(device: BluetoothDevice, protocol: Byte) {
            log("Host set protocol $protocol")
        }

        override fun onVirtualCableUnplug(device: BluetoothDevice) {
            log("${label(device)} unplugged (unpaired) us", Level.WARN)
        }
    }

    /** Reconnects to the most recently used host after (re)registration. */
    private fun reconnectLastHost(plugged: BluetoothDevice?) {
        if (host != null) return
        val addr = appContext?.getSharedPreferences("hid", Context.MODE_PRIVATE)?.getString("lastHost", null)
        val target = plugged ?: try {
            adapter?.bondedDevices?.firstOrNull { it.address == addr }
        } catch (e: Exception) { null }
        if (target != null) {
            log("Reconnecting to ${label(target)}…")
            connect(target)
        }
    }

    val isConnected get() = host != null
    val hostName: String? get() = host?.let { label(it) }

    fun label(d: BluetoothDevice): String = try { d.name ?: d.address } catch (e: Exception) { d.address }

    // ----------------------------------------------------------- connecting

    fun connect(d: BluetoothDevice) {
        val h = hid
        if (h == null || !registered) { fail("Mouse not registered yet"); return }
        val ok = try { h.connect(d) } catch (e: Exception) { log("connect threw: $e"); false }
        if (ok) log("Connecting to ${label(d)}…") else log("connect() refused for ${label(d)}", Level.FAIL)
    }

    fun disconnect() {
        val h = hid ?: return
        host?.let { h.disconnect(it) }
    }

    // -------------------------------------------------------------- reports

    private var lastFailLog = 0L

    /** Sends one mouse report. Quiet mode (fast path) never floods the log. */
    fun send(buttons: Int, dx: Int, dy: Int, wheel: Int, quiet: Boolean = false): Boolean {
        val h = hid
        val d = host
        if (h == null || d == null) {
            if (!quiet) log("Not connected to a host", Level.WARN)
            return false
        }
        val report = byteArrayOf(
            buttons.toByte(),
            dx.coerceIn(-127, 127).toByte(),
            dy.coerceIn(-127, 127).toByte(),
            wheel.coerceIn(-127, 127).toByte()
        )
        val ok = try { h.sendReport(d, REPORT_ID, report) } catch (e: Exception) { false }
        if (!ok) {
            val now = System.currentTimeMillis()
            if (!quiet || now - lastFailLog > 5000) {
                lastFailLog = now
                log("sendReport failed", Level.FAIL)
            }
        }
        return ok
    }

    fun postDelayed(delayMs: Long, r: () -> Unit) = handler.postDelayed(r, delayMs)
}
