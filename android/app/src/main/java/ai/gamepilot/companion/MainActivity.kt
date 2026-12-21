package ai.gamepilot.companion

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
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
    private lateinit var pairingCodeInput: EditText
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var devicePollInFlight = false
    private val devicePollRunnable = Runnable { pollDeviceConnection() }
    private var suggestedMove: FloatArray? = null
    private var requestedAutonomousMode = false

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

        status = heading("Ready. Enable the floating assistant, then start a session.", 14f)
        root.addView(heading("GAMEPILOT AI", 26f))
        root.addView(heading("AUTONOMOUS GAMEPLAY · EARLY ACCESS", 11f))
        root.addView(status)

        root.addView(heading("Connect to GAMEPILOT website", 16f))
        pairingCodeInput = EditText(this).apply {
            hint = "Enter 6-digit website pairing code"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(android.text.InputFilter.LengthFilter(6))
            setSingleLine()
        }
        root.addView(pairingCodeInput, matchWidth())
        root.addView(Button(this).apply {
            text = "Pair with website"
            setOnClickListener { pairWithWebsite() }
        }, matchWidth())

        root.addView(Button(this).apply {
            text = "Enable Floating Assistant"
            setOnClickListener { enableFloatingAssistant() }
        }, matchWidth())

        root.addView(Button(this).apply {
            text = "Capture + analyze Car Park 3D"
            setOnClickListener { requestScreenCapture(autonomous = false) }
        }, matchWidth())

        root.addView(Button(this).apply {
            text = "Start autonomous play"
            setOnClickListener {
                requestedAutonomousMode = true
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    status.text = "Allow Display over other apps, then tap Start autonomous play again."
                    enableFloatingAssistant()
                } else {
                    startFloatingAssistant()
                    status.text = "Requesting screen-capture permission for autonomous play."
                    requestScreenCapture(autonomous = true)
                }
            }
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
        if (!deviceToken().isNullOrBlank()) mainHandler.post(devicePollRunnable)
        val filter = IntentFilter(ScreenCaptureService.ACTION_ANALYSIS_RESULT)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(analysisReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else {
            @Suppress("DEPRECATION")
            registerReceiver(analysisReceiver, filter)
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(analysisReceiver) } catch (_: IllegalArgumentException) { }
        super.onDestroy()
    }

    private fun deviceToken(): String? =
        getSharedPreferences(DEVICE_PREFS, MODE_PRIVATE).getString(DEVICE_TOKEN, null)

    private fun pairWithWebsite() {
        val code = pairingCodeInput.text.toString().trim()
        if (!code.matches(Regex("\\d{6}"))) {
            status.text = "Enter the six-digit code displayed on the GAMEPILOT website."
            return
        }
        status.text = "Connecting securely to the website..."
        Thread {
            try {
                val response = requestDeviceApi("/api/device/pair", JSONObject().put("pairingCode", code), null)
                val token = response.optString("deviceToken")
                if (token.isBlank()) throw IllegalStateException("The server did not return a device token.")
                getSharedPreferences(DEVICE_PREFS, MODE_PRIVATE).edit().putString(DEVICE_TOKEN, token).apply()
                runOnUiThread {
                    pairingCodeInput.text.clear()
                    status.text = "Website paired successfully. Keeping the connection alive while GAMEPILOT is active."
                    mainHandler.removeCallbacks(devicePollRunnable)
                    mainHandler.post(devicePollRunnable)
                }
            } catch (error: Exception) {
                runOnUiThread { status.text = "Pairing failed: " + (error.message ?: "Please generate a new website code.") }
            }
        }.start()
    }

    private fun pollDeviceConnection() {
        val token = deviceToken()
        if (token.isNullOrBlank() || devicePollInFlight) return
        devicePollInFlight = true
        Thread {
            var message = "Website connection active."
            try {
                requestDeviceApi(
                    "/api/device/heartbeat",
                    JSONObject().put("appVersion", "0.1.0")
                        .put("gamePackage", TARGET_GAME_PACKAGE)
                        .put("status", "connected"),
                    token
                )
                val commandResponse = requestDeviceApi("/api/device/command", null, token)
                val command = commandResponse.optJSONObject("command")
                if (command?.optString("type") == "request_status") {
                    message = "Website requested status. GAMEPILOT Android companion is online."
                    requestDeviceApi(
                        "/api/device/event",
                        JSONObject().put("type", "command-acknowledged").put("message", message),
                        token
                    )
                }
            } catch (error: Exception) {
                message = "Website connection check failed: " + (error.message ?: "Network unavailable.")
            } finally {
                runOnUiThread {
                    status.text = message
                    devicePollInFlight = false
                    mainHandler.postDelayed(devicePollRunnable, DEVICE_POLL_INTERVAL_MS)
                }
            }
        }.start()
    }

    private fun requestDeviceApi(path: String, body: JSONObject?, token: String?): JSONObject {
        val connection = URL(API_BASE_URL + path).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = if (body == null) "GET" else "POST"
            connection.connectTimeout = 12000
            connection.readTimeout = 15000
            connection.setRequestProperty("Accept", "application/json")
            if (token != null) connection.setRequestProperty("Authorization", "Bearer " + token)
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val responseCode = connection.responseCode
            val stream = if (responseCode in 200..299) connection.inputStream else connection.errorStream
            val response = JSONObject(stream.bufferedReader().use { it.readText() })
            if (responseCode !in 200..299) {
                throw IllegalStateException(response.optString("message", "Server returned HTTP " + responseCode))
            }
            return response
        } finally {
            connection.disconnect()
        }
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
            val gameIntent = packageManager.getLaunchIntentForPackage(TARGET_GAME_PACKAGE)
            if (gameIntent != null) {
                startActivity(gameIntent)
                status.text = if (requestedAutonomousMode) {
                    "Car Park 3D opened. Floating Assistant is active; the agent will scan, decide, act, and verify supported moves."
                } else {
                    "Car Park 3D opened. GAMEPILOT will analyze the screen in a few seconds."
                }
            } else {
                status.text = "Open Car Park 3D now. GAMEPILOT is waiting to capture the game screen."
            }
        } else if (requestCode == REQUEST_CAPTURE) {
            requestedAutonomousMode = false
            status.text = "Screen capture was not approved. No gameplay actions were performed."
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
        private const val API_BASE_URL = "https://gamepilot-ai-api.onrender.com"
        private const val DEVICE_PREFS = "gamepilot_device_connection"
        private const val DEVICE_TOKEN = "device_token"
        private const val DEVICE_POLL_INTERVAL_MS = 12000L
    }
}