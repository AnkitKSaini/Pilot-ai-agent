package ai.gamepilot.companion

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var status: TextView
    private var autonomousMode = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(28, 36, 28, 28)
            setBackgroundColor(0xFF080D18.toInt())
        }
        val title = TextView(this).apply {
            text = "GAMEPILOT AI"
            textSize = 26f
            setTextColor(0xFFF4F7FF.toInt())
            setPadding(0, 12, 0, 12)
        }
        status = TextView(this).apply {
            text = "Floating Assistant controls your supported game sessions."
            textSize = 14f
            setTextColor(0xFFD5E2F5.toInt())
            setPadding(0, 12, 0, 20)
        }
        val enableButton = Button(this).apply {
            text = "ENABLE FLOATING ASSISTANT"
            setOnClickListener { enableFloatingAssistant() }
        }
        root.addView(title)
        root.addView(status)
        root.addView(enableButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        setContentView(root)
        if (intent?.action == ACTION_START_AUTOPLAY) startAutonomousPlay()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent?.action == ACTION_START_AUTOPLAY) startAutonomousPlay()
    }

    override fun onResume() {
        super.onResume()
        if (::status.isInitialized && Settings.canDrawOverlays(this)) {
            status.text = "Floating Assistant permission is enabled. Open a supported game and use the blue AI icon."
        }
    }

    private fun enableFloatingAssistant() {
        if (!Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            status.text = "Allow Display over other apps for GAMEPILOT AI, then return here."
            return
        }
        startService(Intent(this, FloatingAssistantService::class.java))
        status.text = "Floating Assistant enabled. Use its blue AI icon to open the controls."
    }

    private fun startAutonomousPlay() {
        autonomousMode = true
        if (!Settings.canDrawOverlays(this)) {
            status.text = "Enable Display over other apps first."
            enableFloatingAssistant()
            return
        }
        startService(Intent(this, FloatingAssistantService::class.java))
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CAPTURE)
    }

    @Deprecated("Deprecated by Android; retained for broad device compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CAPTURE) return
        if (resultCode == RESULT_OK && data != null) {
            val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
                putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, data)
                putExtra(ScreenCaptureService.EXTRA_AUTONOMOUS, autonomousMode)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
            else startService(serviceIntent)
            status.text = "Screen capture started. Keep the supported game visible and unobstructed."
        } else {
            status.text = "Screen capture permission was not granted. No game action was performed."
        }
        autonomousMode = false
    }

    companion object {
        const val ACTION_START_AUTOPLAY = "ai.gamepilot.companion.START_AUTOPLAY"
        const val MOVE_PREFS = "gamepilot_suggested_move"
        const val MOVE_VALID = "move_valid"
        private const val REQUEST_CAPTURE = 4102
    }
}
