package ai.gamepilot.companion

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(28, 36, 28, 28)
            setBackgroundColor(0xFF080D18.toInt())
        }

        fun heading(text: String, size: Float): TextView = TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(0xFFF4F7FF.toInt())
            setPadding(0, 12, 0, 12)
        }

        status = heading("Bridge is ready. Grant permissions to continue.", 14f)
        root.addView(heading("GAMEPILOT AI", 26f))
        root.addView(heading("ANDROID COMPANION · EARLY ACCESS", 11f))
        root.addView(status)

        val captureButton = Button(this).apply {
            text = "Allow screen capture"
            setOnClickListener {
                val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CAPTURE)
            }
        }
        root.addView(captureButton, matchWidth())

        val accessibilityButton = Button(this).apply {
            text = "Enable touch bridge"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
        root.addView(accessibilityButton, matchWidth())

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

        val tapButton = Button(this).apply {
            text = "Send one test tap"
            setOnClickListener { sendTestTap() }
        }
        root.addView(tapButton, matchWidth())

        root.addView(heading(
            "Privacy: screen capture starts only after Android's system consent dialog. Touch actions require you to enable the accessibility service and press the test button here.",
            12f
        ))
        setContentView(root)
        refreshStatus()
    }

    private fun matchWidth() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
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
            status.text = "Screen capture permission granted. Capturing one frame…"
        } else if (requestCode == REQUEST_CAPTURE) {
            status.text = "Screen capture was not approved."
        }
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

    private fun refreshStatus() {
        val screenshot = java.io.File(cacheDir, ScreenCaptureService.SCREENSHOT_NAME)
        if (screenshot.exists()) status.text = "Latest screenshot saved locally: ${screenshot.length()} bytes."
    }

    companion object { private const val REQUEST_CAPTURE = 4102 }
}
