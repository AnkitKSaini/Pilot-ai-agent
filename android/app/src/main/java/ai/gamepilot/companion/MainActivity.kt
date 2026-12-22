package ai.gamepilot.companion

import android.app.Activity
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var xInput: EditText
    private lateinit var yInput: EditText
    private var suggestedMove: FloatArray? = null
    private var requestedAutonomousMode = false
    private var gesturePending = false

    private val analysisReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == GamePilotAccessibilityService.ACTION_GESTURE_RESULT) {
                gesturePending = false
                val succeeded = intent.getBooleanExtra(GamePilotAccessibilityService.EXTRA_GESTURE_SUCCESS, false)
                status.text = intent.getStringExtra(GamePilotAccessibilityService.EXTRA_GESTURE_MESSAGE)
                    ?: if (succeeded) "Swipe completed." else "Swipe failed. Analyze the board again."
                if (succeeded) {
                    suggestedMove = null
                    getSharedPreferences(MOVE_PREFS, MODE_PRIVATE).edit().putBoolean(MOVE_VALID, false).apply()
                }
                return
            }
            status.text = intent?.getStringExtra(ScreenCaptureService.EXTRA_ANALYSIS_MESSAGE) ?: "Analysis finished."
            suggestedMove = if (intent?.getBooleanExtra(ScreenCaptureService.EXTRA_HAS_MOVE, false) == true) {
                floatArrayOf(
                    intent.getFloatExtra(ScreenCaptureService.EXTRA_START_X, 0f),
                    intent.getFloatExtra(ScreenCaptureService.EXTRA_START_Y, 0f),
                    intent.getFloatExtra(ScreenCaptureService.EXTRA_END_X, 0f),
                    intent.getFloatExtra(ScreenCaptureService.EXTRA_END_Y, 0f)
                ).also { move ->
                    getSharedPreferences(MOVE_PREFS, MODE_PRIVATE).edit()
                        .putBoolean(MOVE_VALID, true)
                        .putFloat("sx", move[0]).putFloat("sy", move[1])
                        .putFloat("ex", move[2]).putFloat("ey", move[3]).apply()
                }
            } else null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(28, 36, 28, 28)
            setBackgroundColor(0xFF080D18.toInt())
        }
        fun heading(text: String, size: Float) = TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(0xFFF4F7FF.toInt())
            setPadding(0, 12, 0, 12)
        }

        status = heading("Ready. Enable the floating assistant, then start a session.", 14f)
        root.addView(heading("GAMEPILOT AI", 26f))
        root.addView(heading("AUTONOMOUS GAMEPLAY · EARLY ACCESS", 11f))
        root.addView(status)

        root.addView(Button(this).apply {
            text = "Enable Floating Assistant"
            setOnClickListener { enableFloatingAssistant() }
        }, matchWidth())

        root.addView(Button(this).apply {
            text = "Capture + analyze current game"
            setOnClickListener { requestScreenCapture(autonomous = false) }
        }, matchWidth())

        root.addView(Button(this).apply {
            text = "Open Word Search Explorer"
            setOnClickListener { openWordSearchExplorer() }
        }, matchWidth())

        root.addView(Button(this).apply {
            text = "▶  Auto Play"
            setOnClickListener { startAutonomousPlay() }
        }, matchWidth())

        root.addView(Button(this).apply {
            text = "Stop autonomous session"
            setOnClickListener {
                stopService(Intent(this@MainActivity, ScreenCaptureService::class.java))
                stopService(Intent(this@MainActivity, FloatingAssistantService::class.java))
                suggestedMove = null
                status.text = "Stop requested. GAMEPILOT session and floating assistant have been stopped."
            }
        }, matchWidth())

        root.addView(Button(this).apply {
            text = "Enable touch bridge"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }, matchWidth())

        root.addView(Button(this).apply {
            text = "Confirm and execute suggested move (manual)"
            setOnClickListener { executeSuggestedMove() }
        }, matchWidth())

        root.addView(heading("Manual test tap (screen pixels)", 16f))
        xInput = EditText(this).apply {
            hint = "X coordinate"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setSingleLine()
        }
        yInput = EditText(this).apply {
            hint = "Y coordinate"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setSingleLine()
        }
        root.addView(xInput, matchWidth())
        root.addView(yInput, matchWidth())
        root.addView(Button(this).apply {
            text = "Send one test tap"
            setOnClickListener { sendTestTap() }
        }, matchWidth())

        root.addView(heading(
            "The floating assistant shows live session status and move confirmation indicators. Autonomous mode executes supported, high-confidence puzzle moves and verifies each move against a fresh board scan. It stops if the board is unclear, an action cannot be verified, the touch bridge is unavailable, or a safety limit is reached. You can stop the session at any time.",
            12f
        ))
        setContentView(root)
        val filter = IntentFilter(ScreenCaptureService.ACTION_ANALYSIS_RESULT).apply {
            addAction(GamePilotAccessibilityService.ACTION_GESTURE_RESULT)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(analysisReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else {
            @Suppress("DEPRECATION")
            registerReceiver(analysisReceiver, filter)
        }
        if (intent?.action == ACTION_START_AUTOPLAY) startAutonomousPlay()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent?.action == ACTION_START_AUTOPLAY) startAutonomousPlay()
    }

    private fun startAutonomousPlay() {
        requestedAutonomousMode = true
        if (!Settings.canDrawOverlays(this)) {
            status.text = "Allow Display over other apps, then tap Auto Play again."
            enableFloatingAssistant()
        } else {
            startFloatingAssistant()
            status.text = "Requesting screen-capture permission for Auto Play."
            requestScreenCapture(autonomous = true)
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(analysisReceiver) } catch (_: IllegalArgumentException) { }
        super.onDestroy()
    }

    private fun matchWidth() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun enableFloatingAssistant() {
        if (!Settings.canDrawOverlays(this)) {
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            startActivity(intent)
            status.text = "In Settings, allow GAMEPILOT AI to Display over other apps. Return here and tap Start autonomous play."
        } else {
            startFloatingAssistant()
            status.text = "Floating Assistant enabled. Its blue AI icon should now be visible."
        }
    }

    private fun startFloatingAssistant() {
        if (Settings.canDrawOverlays(this)) {
            startService(Intent(this, FloatingAssistantService::class.java))
        }
    }

    private fun requestScreenCapture(autonomous: Boolean) {
        requestedAutonomousMode = autonomous
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CAPTURE)
    }

    @Deprecated("Deprecated by Android; retained for broad device compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CAPTURE && resultCode == RESULT_OK && data != null) {
            if (Settings.canDrawOverlays(this)) startFloatingAssistant()
            val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
                putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, data)
                putExtra(ScreenCaptureService.EXTRA_AUTONOMOUS, requestedAutonomousMode)
            }
            startForegroundService(serviceIntent)
            status.text = if (requestedAutonomousMode) {
                "Screen capture is active. Open Word Search Explorer manually; GAMEPILOT will analyze the visible game only."
            } else {
                "Screen capture is active. Open the supported game you want to analyze."
            }
        } else if (requestCode == REQUEST_CAPTURE) {
            requestedAutonomousMode = false
            status.text = "Screen capture was not approved. No gameplay actions were performed."
        }
    }

    private fun openWordSearchExplorer() {
        val gameIntent = packageManager.getLaunchIntentForPackage(WORD_SEARCH_PACKAGE)
        if (gameIntent != null) {
            startActivity(gameIntent)
            status.text = "Word Search Explorer opened. Start a puzzle, then use Capture + analyze current game or Auto Play."
        } else {
            status.text = "Word Search Explorer is not installed. Install it from Google Play, then try again."
        }
    }

    private fun executeSuggestedMove() {
        if (gesturePending) {
            status.text = "A swipe is already being processed. Please wait for its result."
            return
        }
        val move = suggestedMove
        if (move == null) {
            status.text = "No safe move is available. Capture and analyze the game first."
            return
        }
        val accessibilityManager = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val bridgeEnabled = accessibilityManager
            .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { info ->
                val service = info.resolveInfo?.serviceInfo
                service?.packageName == packageName &&
                    service.name.endsWith("GamePilotAccessibilityService")
            }
        if (!bridgeEnabled) {
            status.text = "Touch Bridge is OFF. Enable GAMEPILOT AI under Android Accessibility settings, then try again."
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        gesturePending = true
        status.text = "Sending the suggested word swipe. Waiting for Touch Bridge confirmation..."
        sendBroadcast(Intent(GamePilotAccessibilityService.ACTION_EXECUTE_SWIPE).apply {
            setPackage(packageName)
            putExtra(GamePilotAccessibilityService.EXTRA_START_X, move[0])
            putExtra(GamePilotAccessibilityService.EXTRA_START_Y, move[1])
            putExtra(GamePilotAccessibilityService.EXTRA_END_X, move[2])
            putExtra(GamePilotAccessibilityService.EXTRA_END_Y, move[3])
        })
    }

    private fun sendTestTap() {
        val x = xInput.text.toString().toFloatOrNull()
        val y = yInput.text.toString().toFloatOrNull()
        if (x == null || y == null || x < 0 || y < 0) {
            status.text = "Enter valid non-negative X and Y pixel coordinates."
            return
        }
        sendBroadcast(Intent(GamePilotAccessibilityService.ACTION_TEST_TAP).apply {
            setPackage(packageName)
            putExtra(GamePilotAccessibilityService.EXTRA_X, x)
            putExtra(GamePilotAccessibilityService.EXTRA_Y, y)
        })
        status.text = "Tap request sent. If the touch bridge is enabled, it will perform one tap."
    }

    companion object {
        const val ACTION_START_AUTOPLAY = "ai.gamepilot.companion.START_AUTOPLAY"
        const val MOVE_PREFS = "gamepilot_suggested_move"
        const val MOVE_VALID = "move_valid"
        private const val REQUEST_CAPTURE = 4102
        private const val WORD_SEARCH_PACKAGE = "in.playsimple.wordsearch"
    }
}