package ai.gamepilot.companion

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Path
import android.os.Build
import android.view.accessibility.AccessibilityEvent

class GamePilotAccessibilityService : AccessibilityService() {
    private val gestureReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_TEST_TAP -> {
                    val x = intent.getFloatExtra(EXTRA_X, -1f)
                    val y = intent.getFloatExtra(EXTRA_Y, -1f)
                    if (x >= 0 && y >= 0) dispatchPath(Path().apply { moveTo(x, y) }, 90)
                }
                ACTION_EXECUTE_TAP -> {
                    val x = intent.getFloatExtra(EXTRA_X, -1f)
                    val y = intent.getFloatExtra(EXTRA_Y, -1f)
                    if (x in 0f..1f && y in 0f..1f) {
                        val w = resources.displayMetrics.widthPixels.toFloat()
                        val h = resources.displayMetrics.heightPixels.toFloat()
                        dispatchPath(Path().apply { moveTo(x * w, y * h) }, 90)
                    }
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
                        dispatchPath(path, 420)
                    }
                }
            }
        }
    }

    private fun dispatchPath(path: Path, duration: Long) {
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration)).build()
        dispatchGesture(gesture, null, null)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        val filter = IntentFilter().apply {
            addAction(ACTION_TEST_TAP)
            addAction(ACTION_EXECUTE_SWIPE)
            addAction(ACTION_EXECUTE_TAP)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(gestureReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else {
            @Suppress("DEPRECATION")
            registerReceiver(gestureReceiver, filter)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit
    override fun onDestroy() {
        try { unregisterReceiver(gestureReceiver) } catch (_: IllegalArgumentException) { }
        super.onDestroy()
    }

    companion object {
        const val ACTION_TEST_TAP = "ai.gamepilot.companion.TEST_TAP"
        const val ACTION_EXECUTE_SWIPE = "ai.gamepilot.companion.EXECUTE_SWIPE"
        const val ACTION_EXECUTE_TAP = "ai.gamepilot.companion.EXECUTE_TAP"
        const val EXTRA_X = "tap_x"
        const val EXTRA_Y = "tap_y"
        const val EXTRA_START_X = "start_x"
        const val EXTRA_START_Y = "start_y"
        const val EXTRA_END_X = "end_x"
        const val EXTRA_END_Y = "end_y"
    }
}
