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
    private val tapReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_TEST_TAP) return
            val x = intent.getFloatExtra(EXTRA_X, -1f)
            val y = intent.getFloatExtra(EXTRA_Y, -1f)
            if (x < 0 || y < 0) return
            val path = Path().apply { moveTo(x, y) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 90))
                .build()
            dispatchGesture(gesture, null, null)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        val filter = IntentFilter(ACTION_TEST_TAP)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(tapReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(tapReceiver, filter)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onDestroy() {
        try { unregisterReceiver(tapReceiver) } catch (_: IllegalArgumentException) { }
        super.onDestroy()
    }

    companion object {
        const val ACTION_TEST_TAP = "ai.gamepilot.companion.TEST_TAP"
        const val EXTRA_X = "tap_x"
        const val EXTRA_Y = "tap_y"
    }
}
