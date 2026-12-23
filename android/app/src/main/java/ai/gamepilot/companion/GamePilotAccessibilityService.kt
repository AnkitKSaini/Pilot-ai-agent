package ai.gamepilot.companion

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Path
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.WindowManager
import android.view.View
import android.widget.TextView
import android.view.accessibility.AccessibilityEvent

class GamePilotAccessibilityService : AccessibilityService() {
    private var cursorView: TextView? = null
    private var cursorAnimator: ValueAnimator? = null
    private var cursorEnabled = true
    private val overlayWindowManager by lazy { getSystemService(WINDOW_SERVICE) as WindowManager }
    private val gestureReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_TEST_TAP -> {
                    val x = intent.getFloatExtra(EXTRA_X, -1f)
                    val y = intent.getFloatExtra(EXTRA_Y, -1f)
                    if (x >= 0 && y >= 0) {
                        val cursorShown = showCursorMovement(x, y, x, y)
                        dispatchPath(Path().apply { moveTo(x, y) }, 90, "Test tap", cursorShown)
                    }
                    else sendGestureResult(false, "Test tap coordinates were invalid.")
                }
                ACTION_SET_CURSOR_VISIBILITY -> {
                    cursorEnabled = intent.getBooleanExtra(EXTRA_CURSOR_ENABLED, true)
                }
                ACTION_EXECUTE_TAP -> {
                    val x = intent.getFloatExtra(EXTRA_X, -1f)
                    val y = intent.getFloatExtra(EXTRA_Y, -1f)
                    if (x in 0f..1f && y in 0f..1f) {
                        val w = resources.displayMetrics.widthPixels.toFloat()
                        val h = resources.displayMetrics.heightPixels.toFloat()
                        val cursorShown = showCursorMovement(x * w, y * h, x * w, y * h)
                        dispatchPath(Path().apply { moveTo(x * w, y * h) }, 90, "Game tap", cursorShown)
                    } else sendGestureResult(false, "Game tap coordinates were invalid.")
                }
                ACTION_EXECUTE_SWIPE -> {
                    val sx = intent.getFloatExtra(EXTRA_START_X, -1f)
                    val sy = intent.getFloatExtra(EXTRA_START_Y, -1f)
                    val ex = intent.getFloatExtra(EXTRA_END_X, -1f)
                    val ey = intent.getFloatExtra(EXTRA_END_Y, -1f)
                    if (listOf(sx, sy, ex, ey).all { it in 0f..1f }) {
                        val w = resources.displayMetrics.widthPixels.toFloat()
                        val h = resources.displayMetrics.heightPixels.toFloat()
                        val path = Path().apply { moveTo(sx * w, sy * h); lineTo(ex * w, ey * h) }
                        val cursorShown = showCursorMovement(sx * w, sy * h, ex * w, ey * h)
                        dispatchPath(path, 420, "Suggested word swipe", cursorShown)
                    } else sendGestureResult(false, "Suggested swipe coordinates were invalid.")
                }
            }
        }
    }

    private fun showCursorMovement(startX: Float, startY: Float, endX: Float, endY: Float): Boolean {
        if (!cursorEnabled) return false
        try {
            cursorAnimator?.cancel()
            cursorView?.let { if (it.parent != null) overlayWindowManager.removeView(it) }
            val pointer = TextView(this).apply {
                text = "➤"
                textSize = 25f
                setTextColor(Color.WHITE)
                setShadowLayer(5f, 1f, 2f, Color.BLACK)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0xAA1266CC.toInt())
                    setStroke(2, 0xFF9BE7FF.toInt())
                }
                elevation = 20f
            }
            val params = WindowManager.LayoutParams(
                42, 42,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = startX.toInt().coerceAtLeast(0)
                y = startY.toInt().coerceAtLeast(0)
            }
            cursorView = pointer
            overlayWindowManager.addView(pointer, params)
            cursorAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 460L
                addUpdateListener { animator ->
                    val progress = animator.animatedValue as Float
                    params.x = (startX + (endX - startX) * progress).toInt().coerceAtLeast(0)
                    params.y = (startY + (endY - startY) * progress).toInt().coerceAtLeast(0)
                    try { overlayWindowManager.updateViewLayout(pointer, params) } catch (_: Exception) { }
                }
                start()
            }
            pointer.postDelayed({
                try { if (pointer.parent != null) overlayWindowManager.removeView(pointer) } catch (_: Exception) { }
                if (cursorView === pointer) cursorView = null
            }, 850L)
            return true
        } catch (error: Exception) {
            android.util.Log.e("GamePilotCursor", "Could not display screen pointer overlay", error)
            return false
        }
    }

    private fun dispatchPath(path: Path, duration: Long, label: String, cursorShown: Boolean = false) {
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration)).build()
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                sendGestureResult(true, "$label completed by Touch Bridge." + if (cursorShown) " Pointer was visible." else " Pointer overlay was unavailable or disabled.")
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                sendGestureResult(false, "$label was cancelled by Android. No success was recorded.")
            }
        }, null)
        if (!accepted) sendGestureResult(false, "$label was rejected. Check that the game is visible and Touch Bridge is enabled.")
    }

    private fun sendGestureResult(success: Boolean, message: String) {
        sendBroadcast(Intent(ACTION_GESTURE_RESULT).setPackage(packageName)
            .putExtra(EXTRA_GESTURE_SUCCESS, success)
            .putExtra(EXTRA_GESTURE_MESSAGE, message))
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        val filter = IntentFilter().apply {
            addAction(ACTION_TEST_TAP)
            addAction(ACTION_EXECUTE_SWIPE)
            addAction(ACTION_EXECUTE_TAP)
            addAction(ACTION_SET_CURSOR_VISIBILITY)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(gestureReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else {
            @Suppress("DEPRECATION")
            registerReceiver(gestureReceiver, filter)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val observedPackage = event?.packageName?.toString()
        if (!observedPackage.isNullOrBlank() && observedPackage != packageName) {
            foregroundPackageName = observedPackage
        }
    }
    override fun onInterrupt() = Unit
    override fun onDestroy() {
        foregroundPackageName = null
        try { unregisterReceiver(gestureReceiver) } catch (_: IllegalArgumentException) { }
        cursorAnimator?.cancel()
        try { cursorView?.let { if (it.parent != null) overlayWindowManager.removeView(it) } } catch (_: Exception) { }
        cursorView = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        var foregroundPackageName: String? = null
            private set

        const val ACTION_TEST_TAP = "ai.gamepilot.companion.TEST_TAP"
        const val ACTION_EXECUTE_SWIPE = "ai.gamepilot.companion.EXECUTE_SWIPE"
        const val ACTION_EXECUTE_TAP = "ai.gamepilot.companion.EXECUTE_TAP"
        const val ACTION_GESTURE_RESULT = "ai.gamepilot.companion.GESTURE_RESULT"
        const val ACTION_SET_CURSOR_VISIBILITY = "ai.gamepilot.companion.SET_CURSOR_VISIBILITY"
        const val EXTRA_CURSOR_ENABLED = "cursor_enabled"
        const val EXTRA_GESTURE_SUCCESS = "gesture_success"
        const val EXTRA_GESTURE_MESSAGE = "gesture_message"
        const val EXTRA_X = "tap_x"
        const val EXTRA_Y = "tap_y"
        const val EXTRA_START_X = "start_x"
        const val EXTRA_START_Y = "start_y"
        const val EXTRA_END_X = "end_x"
        const val EXTRA_END_Y = "end_y"
    }
}
