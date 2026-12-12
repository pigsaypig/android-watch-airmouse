package com.pigsaypig.airmouse

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.pigsaypig.airmouse.core.MotionEngine
import kotlin.math.abs
import kotlin.math.sign

/**
 * Main pad. Tap = left click, hold = start/pause pointing, crown = scroll.
 */
@SuppressLint("SetTextI18n", "ClickableViewAccessibility")
class MainActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var connView: TextView
    private lateinit var modeView: TextView
    private lateinit var hintView: TextView
    private lateinit var pad: FrameLayout
    private var crownAcc = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val dm = resources.displayMetrics
        val side = (dm.widthPixels * 0.12f).toInt()

        connView = TextView(this).apply {
            textSize = 12f
            gravity = Gravity.CENTER
        }
        modeView = TextView(this).apply {
            textSize = 22f
            gravity = Gravity.CENTER
            setPadding(0, 12, 0, 12)
        }
        hintView = TextView(this).apply {
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(Color.LTGRAY)
        }
        val settings = Button(this).apply {
            text = "Settings"
            isAllCaps = false
            setOnClickListener { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) }
        }

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(side, side, side, side)
            addView(connView)
            addView(modeView)
            addView(hintView)
            addView(settings, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = 16 })
        }

        pad = FrameLayout(this).apply {
            addView(column, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            ))
            isFocusable = true
            isFocusableInTouchMode = true
        }
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (HidController.isConnected) {
                    MotionController.clickFromScreen(MotionEngine.LEFT)
                    pad.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                MotionController.pointing = !MotionController.pointing
                pad.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                refresh()
            }
        })
        pad.setOnTouchListener { _, ev -> detector.onTouchEvent(ev) }
        setContentView(pad)
        pad.requestFocus()

        val wanted = mutableListOf(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_ADVERTISE
        )
        if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        val needed = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isEmpty()) HidService.start(this) else requestPermissions(needed.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
            HidService.start(this)
        } else {
            connView.text = "Bluetooth permission needed"
            connView.setTextColor(Color.RED)
        }
    }

    override fun onResume() {
        super.onResume()
        pad.requestFocus()
        ui.post(refreshLoop)
    }

    override fun onPause() {
        ui.removeCallbacksAndMessages(null)
        super.onPause()
    }

    override fun onDestroy() {
        // Leaving the app (swipe away) pauses pointing so the arm can move freely.
        if (isFinishing) MotionController.pointing = false
        super.onDestroy()
    }

    private val refreshLoop = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 500)
        }
    }

    private fun refresh() {
        val host = HidController.hostName
        when {
            host != null -> {
                connView.text = host
                connView.setTextColor(Color.GREEN)
            }
            HidController.registered -> {
                connView.text = "Not connected\nSettings → Devices"
                connView.setTextColor(Color.YELLOW)
            }
            else -> {
                connView.text = "Starting Bluetooth…"
                connView.setTextColor(Color.YELLOW)
            }
        }
        if (MotionController.pointing && MotionController.engine.scrolling) {
            modeView.text = "SCROLLING"
            modeView.setTextColor(Color.CYAN)
            hintView.text = "Turn wrist back to stop"
        } else if (MotionController.pointing) {
            modeView.text = "POINTING"
            modeView.setTextColor(Color.GREEN)
            hintView.text = "Pinch = click · 2× = right · 5× = centre\nHold wrist turned = scroll\nHold screen = pause"
        } else {
            modeView.text = "PAUSED"
            modeView.setTextColor(Color.YELLOW)
            hintView.text = "Hold screen to start pointing\nTap = click · Crown = scroll"
        }
    }

    // Crown → scroll wheel on the host.
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        MotionController.onScreenTouch(ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun onGenericMotionEvent(ev: MotionEvent): Boolean {
        if (ev.action == MotionEvent.ACTION_SCROLL && ev.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)) {
            crownAcc += ev.getAxisValue(MotionEvent.AXIS_SCROLL)
            while (abs(crownAcc) >= 1f) {
                val step = sign(crownAcc)
                crownAcc -= step
                // Direction is a first guess; flip here if the crown scrolls backwards.
                MotionController.scrollFromCrown(step.toInt())
            }
            return true
        }
        return super.onGenericMotionEvent(ev)
    }
}
