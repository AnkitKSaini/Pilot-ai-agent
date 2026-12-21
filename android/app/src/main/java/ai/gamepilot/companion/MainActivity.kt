package ai.gamepilot.companion

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.projection.MediaProjectionManager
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

    private val analysisReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            status.text = intent?.getStringExtra(ScreenCaptureService.EXTRA_ANALYSIS_MESSAGE) ?: "Analysis finished."
            suggestedMove = if (intent?.getBooleanExtra(ScreenCaptureService.EXTRA_HAS_MOVE, false) == true) {
                floatArrayOf(
                    intent.getFloatExtra(ScreenCaptureService.EXTRA_START_X, 0f),
                    intent.getFloatExtra(ScreenCaptureService.EXTRA_START_Y, 0f),
                    intent.getFloatExtra(ScreenCaptureService.EXTRA_END_X, 0f),
                    intent.getFloatExtra(ScreenCaptureService.EXTRA_END_Y, 0f)
                )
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

        status = heading("Ready. Grant permissions to analyze Car Park 3D.", 14f)
        root.addView(heading("GAMEPILOT AI", 26f))
        root.addView(heading("LIVE GAME VISION · EARLY ACCESS", 11f))
        root.addView(status)

        root.addView(Button(this).apply {
            text = "Capture + analyze Car Park 3D"
            setOnClickListener {
                val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CAPTURE)
            }
        }, matchWidth())

        root.addView(Button(this).apply {
            text = "Enable touch bridge"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }, matchWidth())

        root.addView(Button(this).apply {
            text = "Confirm and execute suggested move"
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
            "Approve screen capture, GAMEPILOT opens Car Park 3D, analyzes one frame, then suggests a swipe. You must confirm before a swipe is sent. Vision requires GEMINI_API_KEY on the server.",
            12f
        ))
        setContentView(root)
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(ScreenCaptureService.ACTION_ANALYSIS_RESULT)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(analysisReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else {
            @Suppress("DEPRECATION")
            registerReceiver(analysisReceiver, filter)
        }
    }

    override fun onStop() {
        try { unregisterReceiver(analysisReceiver) } catch (_: IllegalArgumentException) { }
        super.onStop()
    }

    private fun matchWidth() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    )

    @Deprecated("Deprecated by Android; retained for broad device compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CAPTURE && resultCode == RESULT_OK && data != null) {
            val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
                putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, data)
            }
            startForegroundService(serviceIntent)
            val gameIntent = packageManager.getLaunchIntentForPackage(TARGET_GAME_PACKAGE)
            if (gameIntent != null) {
                startActivity(gameIntent)
                status.text = "Car Park 3D opened. GAMEPILOT will analyze the screen in a few seconds."
            } else {
                status.text = "Open Car Park 3D now. GAMEPILOT is waiting to capture the game screen."
            }
        } else if (requestCode == REQUEST_CAPTURE) {
            status.text = "Screen capture was not approved."
        }
    }

    private fun executeSuggestedMove() {
        val move = suggestedMove
        if (move == null) {
            status.text = "No safe move is available. Capture and analyze the game first."
            return
        }
        sendBroadcast(Intent(GamePilotAccessibilityService.ACTION_EXECUTE_SWIPE).apply {
            setPackage(packageName)
            putExtra(GamePilotAccessibilityService.EXTRA_START_X, move[0])
            putExtra(GamePilotAccessibilityService.EXTRA_START_Y, move[1])
            putExtra(GamePilotAccessibilityService.EXTRA_END_X, move[2])
            putExtra(GamePilotAccessibilityService.EXTRA_END_Y, move[3])
        })
        suggestedMove = null
        status.text = "Move sent. Capture the next frame to verify the result."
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
        private const val REQUEST_CAPTURE = 4102
        private const val TARGET_GAME_PACKAGE = "com.nostel.parking.car"
    }
}
