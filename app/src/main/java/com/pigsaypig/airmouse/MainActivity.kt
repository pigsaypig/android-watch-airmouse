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
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.pigsaypig.airmouse.core.MotionEngine
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sign

/**
 * Main screen, two modes:
 *  - Air: hold = start/pause pointing, tap = left click.
 *  - Trackpad: drag = move, tap = left, double tap = right, two-finger tap = middle.
 * Crown scrolls in both. Swipe-to-dismiss is off (it would fight dragging);
 * press the crown to leave.
 */
@SuppressLint("SetTextI18n", "ClickableViewAccessibility")
class MainActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var connView: TextView
    private lateinit var modeView: TextView
    private lateinit var hintView: TextView
    private lateinit var pad: FrameLayout
    private lateinit var modeButton: Button
    private var crownAcc = 0f

    // Trackpad finger tracking.
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var twoFinger = false
    private var twoFingerDownT = 0L
    private var twoFingerMoved = false
    private val slop by lazy { ViewConfiguration.get(this).scaledTouchSlop.toFloat() }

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
            textSize = 12f
            setOnClickListener { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) }
        }
        modeButton = Button(this).apply {
            isAllCaps = false
            textSize = 12f
            setOnClickListener {
                MotionController.trackpadMode = !MotionController.trackpadMode
                MotionController.save()
                performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                refresh()
            }
        }

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            // Keep the text clear of the bottom button row.
            setPadding(side, side, side, (dm.heightPixels * 0.24f).toInt())
            addView(connView)
            addView(modeView)
            addView(hintView)
        }

        // Bottom row: mode switch bottom-left, Settings bottom-right. The screen is
        // round, so the pair sits near the bottom edge pulled in from the sides.
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(modeButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = 6 })
            addView(settings, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = 6 })
        }

        pad = FrameLayout(this).apply {
            addView(column, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            ))
            addView(bottomRow, FrameLayout.LayoutParams(
                (dm.widthPixels * 0.62f).toInt(), FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = (dm.heightPixels * 0.07f).toInt() })
            isFocusable = true
            isFocusableInTouchMode = true
        }

        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true

            // Air mode: tap = click right away.
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (!MotionController.trackpadMode && HidController.isConnected) {
                    MotionController.clickFromScreen(MotionEngine.LEFT)
                }
                return true
            }

            // Trackpad mode: tap waits briefly to tell it from a double tap.
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (MotionController.trackpadMode && !dragging) MotionController.clickFromScreen(MotionEngine.LEFT)
                return true
            }

            override fun onDoubleTap(e: MotionEvent) = true

            // Right click only when the second tap lifts without dragging, so a quick
            // re-touch to keep moving the pointer isn't a right click.
            override fun onDoubleTapEvent(e: MotionEvent): Boolean {
                if (MotionController.trackpadMode && e.actionMasked == MotionEvent.ACTION_UP && !dragging) {
                    MotionController.clickFromScreen(MotionEngine.RIGHT)
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (MotionController.trackpadMode) return
                MotionController.pointing = !MotionController.pointing
                pad.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                refresh()
            }
        })
        pad.setOnTouchListener { _, ev ->
            if (MotionController.trackpadMode) trackpadTouch(ev)
            detector.onTouchEvent(ev)
            true
        }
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

    /** Finger movement → pointer movement, plus two-finger tap → middle click. */
    private fun trackpadTouch(ev: MotionEvent) {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x; downY = ev.y
                lastX = ev.x; lastY = ev.y
                dragging = false
                twoFinger = false
                MotionController.trackpadReset()
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (ev.pointerCount == 2 && !dragging) {
                twoFinger = true
                twoFingerMoved = false
                twoFingerDownT = ev.eventTime
            }
            MotionEvent.ACTION_MOVE -> {
                if (twoFinger) {
                    if (hypot(ev.x - downX, ev.y - downY) > slop * 2) twoFingerMoved = true
                    return
                }
                if (!dragging && hypot(ev.x - downX, ev.y - downY) > slop) {
                    dragging = true
                    lastX = ev.x; lastY = ev.y
                }
                if (dragging) {
                    MotionController.trackpadMove(ev.x - lastX, ev.y - lastY)
                    lastX = ev.x; lastY = ev.y
                }
            }
            MotionEvent.ACTION_POINTER_UP -> if (twoFinger && !twoFingerMoved &&
                ev.eventTime - twoFingerDownT < 400
            ) {
                MotionController.clickFromScreen(MotionEngine.MIDDLE)
                twoFingerMoved = true // only once per gesture
            }
        }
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
        MotionController.clearTouch()
        super.onPause()
    }

    override fun onDestroy() {
        if (isFinishing) MotionController.pointing = false
        super.onDestroy()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        MotionController.onScreenTouch(ev)
        return super.dispatchTouchEvent(ev)
    }

    private val refreshLoop = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 500)
        }
    }

    private fun refresh() {
        modeButton.text = if (MotionController.trackpadMode) "Air" else "Trackpad"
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
        when {
            MotionController.trackpadMode -> {
                modeView.text = "TRACKPAD"
                modeView.setTextColor(Color.rgb(130, 180, 255))
                hintView.text = "Drag = move · Tap = click\n2× tap = right · 2 fingers = middle\nCrown = scroll"
            }
            MotionController.pointing && MotionController.engine.scrolling -> {
                modeView.text = "SCROLLING"
                modeView.setTextColor(Color.CYAN)
                hintView.text = "Turn face back sideways to stop"
            }
            MotionController.pointing -> {
                modeView.text = "POINTING"
                modeView.setTextColor(Color.GREEN)
                hintView.text = "Pinch = click · 2× pinch = right\nFace up = scroll down · down = up\nHold screen = pause"
            }
            else -> {
                modeView.text = "PAUSED"
                modeView.setTextColor(Color.YELLOW)
                hintView.text = "Hold screen to start pointing\nTap = click · Crown = scroll"
            }
        }
    }

    // Crown → scroll wheel on the host.
    override fun onGenericMotionEvent(ev: MotionEvent): Boolean {
        if (ev.action == MotionEvent.ACTION_SCROLL && ev.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)) {
            crownAcc += ev.getAxisValue(MotionEvent.AXIS_SCROLL)
            while (abs(crownAcc) >= 1f) {
                val step = sign(crownAcc)
                crownAcc -= step
                MotionController.scrollFromCrown(step.toInt())
            }
            return true
        }
        return super.onGenericMotionEvent(ev)
    }

    // A side button, if the system passes it to apps, = middle click.
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_STEM_1 || keyCode == KeyEvent.KEYCODE_STEM_2 ||
            keyCode == KeyEvent.KEYCODE_STEM_3
        ) {
            if (event.repeatCount == 0) MotionController.clickFromScreen(MotionEngine.MIDDLE)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
