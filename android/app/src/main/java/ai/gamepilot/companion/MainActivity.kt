package ai.gamepilot.companion

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var overlayStatus: TextView
    private lateinit var bridgeStatus: TextView
    private lateinit var xInput: EditText
    private lateinit var yInput: EditText
    private var suggestedMove: FloatArray? = null
    private var requestedAutonomousMode = false

    private val analysisReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            status.text = intent?.getStringExtra(ScreenCaptureService.EXTRA_ANALYSIS_MESSAGE)
                ?: "Analysis finished."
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
        window.statusBarColor = Color.rgb(7, 12, 24)
        window.navigationBarColor = Color.rgb(7, 12, 24)
        window.decorView.systemUiVisibility = 0

        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            setPadding(dp(18), dp(12), dp(18), dp(28))
            addView(page)
        }

        page.addView(topBar())
        page.addView(heroCard(), spaced())
        page.addView(sectionLabel("YOUR CONTROL CENTER"), spaced(22))
        page.addView(statusCard())
        page.addView(sectionLabel("QUICK ACTIONS"), spaced(22))
        page.addView(actionCard())
        page.addView(sectionLabel("CONNECTIONS"), spaced(22))
        page.addView(connectionCard())
        page.addView(sectionLabel("MANUAL CONTROL"), spaced(22))
        page.addView(manualCard())
        page.addView(safetyNote(), spaced(22))

        status = findStatusText(page)
        overlayStatus = findViewByTag(page, "overlay_status")
        bridgeStatus = findViewByTag(page, "bridge_status")
        xInput = findViewByTag(page, "x_input") as EditText
        yInput = findViewByTag(page, "y_input") as EditText

        setContentView(scroll)
        val filter = IntentFilter(ScreenCaptureService.ACTION_ANALYSIS_RESULT)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(analysisReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(analysisReceiver, filter)
        }
        refreshConnectionStatus()
    }

    override fun onResume() {
        super.onResume()
        if (::overlayStatus.isInitialized) refreshConnectionStatus()
    }

    override fun onDestroy() {
        try { unregisterReceiver(analysisReceiver) } catch (_: IllegalArgumentException) { }
        super.onDestroy()
    }

    private fun topBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val mark = TextView(this@MainActivity).apply {
            text = "GP"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = rounded(BLUE, 15)
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
        }
        addView(mark)
        val brand = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(11), 0, 0, 0)
            addView(label("GAMEPILOT AI", 15f, WHITE, true))
            addView(label("PERSONAL GAME ASSISTANT", 9f, MUTED, true))
        }
        addView(brand, LinearLayout.LayoutParams(0, -2, 1f))
        addView(label("BETA", 10f, CYAN, true).apply {
            setPadding(dp(11), dp(7), dp(11), dp(7))
            background = rounded(0xFF102A40.toInt(), 30)
        })
    }

    private fun heroCard(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(22), dp(20), dp(20))
        background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFF142C50.toInt(), 0xFF101A31.toInt(), 0xFF111827.toInt())
        ).apply { cornerRadius = dp(22).toFloat(); setStroke(dp(1), 0xFF29466C.toInt()) }
        addView(label("PLAY SMARTER.", 27f, WHITE, true))
        addView(label("LET AI FIND THE NEXT MOVE.", 16f, CYAN, true).apply {
            setPadding(0, dp(2), 0, dp(8))
        })
        addView(label(
            "Your AI companion for supported puzzle games. Scan the board, review a move, and stay in control.",
            13f, 0xFFB7C6DA.toInt(), false
        ))
        addView(space(15))
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(label("●  CAR PARK 3D", 11f, 0xFF8EEBC3.toInt(), true),
                LinearLayout.LayoutParams(0, -2, 1f))
            addView(label("SUPPORTED GAME", 9f, MUTED, true))
        })
    }

    private fun statusCard(): View = card().apply {
        addView(label("LIVE SESSION", 11f, CYAN, true))
        status = label("Ready when you are. Start by scanning your game screen.", 14f, WHITE, false)
        status.tag = "session_status"
        status.setPadding(0, dp(10), 0, dp(2))
        addView(status)
        addView(label("GAMEPILOT will stop when the board or next action is uncertain.", 11f, MUTED, false)
            .apply { setPadding(0, dp(8), 0, 0) })
    }

    private fun actionCard(): View = card().apply {
        addView(primaryButton("✦   ANALYZE GAME SCREEN") {
            requestScreenCapture(autonomous = false)
        })
        addView(space(10))
        addView(secondaryButton("▶   START AUTONOMOUS SESSION") {
            startAutonomousSession()
        })
        addView(space(10))
        addView(secondaryButton("Ⅱ   STOP SESSION") {
            stopService(Intent(this@MainActivity, ScreenCaptureService::class.java))
            suggestedMove = null
            status.text = "Stop requested. Screen capture and autonomous actions are stopping."
        })
        addView(label("Autonomous play is limited to supported, high-confidence moves.", 11f, MUTED, false)
            .apply { setPadding(2, dp(12), 2, 0) })
    }

    private fun connectionCard(): View = card().apply {
        addView(connectionRow("Floating AI assistant", "overlay_status"))
        addView(space(12))
        addView(secondaryButton("ENABLE FLOATING ASSISTANT") { enableFloatingAssistant() })
        addView(space(18))
        addView(connectionRow("Touch bridge", "bridge_status"))
        addView(space(12))
        addView(secondaryButton("OPEN ACCESSIBILITY SETTINGS") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        addView(label("Touch access is used only for the game actions you request. Android controls this permission.", 11f, MUTED, false)
            .apply { setPadding(0, dp(12), 0, 0) })
    }

    private fun manualCard(): View = card().apply {
        addView(label("SUGGESTED MOVE", 11f, CYAN, true))
        addView(label("Review the AI result before executing a move.", 13f, WHITE, false)
            .apply { setPadding(0, dp(7), 0, dp(13)) })
        addView(primaryButton("✓   CONFIRM AND EXECUTE MOVE") { executeSuggestedMove() })
        addView(space(18))
        addView(label("DEVELOPER TEST — SINGLE TAP", 10f, MUTED, true))
        addView(label("Screen pixel coordinates", 11f, MUTED, false).apply {
            setPadding(0, dp(6), 0, dp(8))
        })
        val inputs = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(numberInput("X", "x_input"), LinearLayout.LayoutParams(0, dp(48), 1f))
            addView(spaceWidth(10))
            addView(numberInput("Y", "y_input"), LinearLayout.LayoutParams(0, dp(48), 1f))
        }
        addView(inputs)
        addView(space(10))
        addView(secondaryButton("SEND ONE TEST TAP") { sendTestTap() })
    }

    private fun connectionRow(title: String, tagName: String): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(label(title, 13f, WHITE, true), LinearLayout.LayoutParams(0, -2, 1f))
            val value = label("Checking…", 11f, MUTED, true)
            value.tag = tagName
            addView(value)
        }

    private fun safetyNote(): View = TextView(this).apply {
        text = "SAFETY FIRST\nGAMEPILOT is an assistive agent, not a universal game bot. It may decline unclear boards, unsupported levels, or unverified actions. You can stop a session at any time."
        textSize = 11f
        setTextColor(MUTED)
        setLineSpacing(dp(4).toFloat(), 1f)
        setPadding(dp(4), dp(4), dp(4), dp(12))
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(17), dp(16), dp(17))
        background = rounded(CARD, 18).apply { setStroke(dp(1), BORDER) }
    }

    private fun sectionLabel(value: String): View = label(value, 10f, MUTED, true)

    private fun label(value: String, size: Float, color: Int, bold: Boolean): TextView =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = true
        }

    private fun primaryButton(value: String, action: () -> Unit): Button = makeButton(value, true, action)
    private fun secondaryButton(value: String, action: () -> Unit): Button = makeButton(value, false, action)

    private fun makeButton(value: String, primary: Boolean, action: () -> Unit) = Button(this).apply {
        text = value
        textSize = 12f
        isAllCaps = false
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(if (primary) Color.WHITE else 0xFFDCE9FA.toInt())
        background = rounded(if (primary) BLUE else 0xFF1A2940.toInt(), 12).apply {
            if (!primary) setStroke(dp(1), 0xFF304766.toInt())
        }
        minHeight = dp(50)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        stateListAnimator = null
        setOnClickListener { action() }
        layoutParams = LinearLayout.LayoutParams(-1, dp(50))
    }

    private fun numberInput(hintText: String, viewTag: String) = EditText(this).apply {
        hint = hintText
        tag = viewTag
        textSize = 14f
        setTextColor(WHITE)
        setHintTextColor(MUTED)
        inputType = android.text.InputType.TYPE_CLASS_NUMBER
        setSingleLine()
        background = rounded(0xFF0B1424.toInt(), 10).apply { setStroke(dp(1), BORDER) }
        setPadding(dp(12), 0, dp(12), 0)
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun space(height: Int) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(height))
    }

    private fun spaceWidth(width: Int) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(width), 1)
    }

    private fun spaced(top: Int = 14) = LinearLayout.LayoutParams(-1, -2).apply {
        topMargin = dp(top)
    }

    private fun matchWidth() = LinearLayout.LayoutParams(-1, -2)
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun findStatusText(root: ViewGroup): TextView = findTagged(root, "session_status")
    private fun findViewByTag(root: ViewGroup, tagName: String): TextView =
        findTagged(root, tagName)

    private fun findTagged(root: ViewGroup, tagName: String): TextView {
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            if (child is TextView && child.tag == tagName) return child
            if (child is ViewGroup) {
                try { return findTagged(child, tagName) } catch (_: IllegalStateException) { }
            }
        }
        throw IllegalStateException("Missing view tag: $tagName")
    }

    private fun refreshConnectionStatus() {
        val overlayEnabled = Settings.canDrawOverlays(this)
        overlayStatus.text = if (overlayEnabled) "● ENABLED" else "○ NOT ENABLED"
        overlayStatus.setTextColor(if (overlayEnabled) 0xFF8EEBC3.toInt() else 0xFFFFC477.toInt())
        val bridgeEnabled = isAccessibilityServiceEnabled()
        bridgeStatus.text = if (bridgeEnabled) "● ENABLED" else "○ NOT ENABLED"
        bridgeStatus.setTextColor(if (bridgeEnabled) 0xFF8EEBC3.toInt() else 0xFFFFC477.toInt())
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val expected = ComponentName(this, GamePilotAccessibilityService::class.java).flattenToString()
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    private fun enableFloatingAssistant() {
        if (!Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        } else {
            startService(Intent(this, FloatingAssistantService::class.java))
            status.text = "Floating assistant started. Its AI bubble should now be visible."
        }
        refreshConnectionStatus()
    }

    private fun startAutonomousSession() {
        if (!Settings.canDrawOverlays(this)) {
            status.text = "First allow Display over other apps, then return and start the session again."
            enableFloatingAssistant()
            return
        }
        if (!isAccessibilityServiceEnabled()) {
            status.text = "Enable the GAMEPILOT touch bridge in Accessibility settings, then return here."
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        startService(Intent(this, FloatingAssistantService::class.java))
        requestScreenCapture(autonomous = true)
    }

    private fun requestScreenCapture(autonomous: Boolean) {
        requestedAutonomousMode = autonomous
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CAPTURE)
    }

    @Deprecated("Deprecated by Android; retained for broad device compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            requestedAutonomousMode = false
            status.text = "Screen sharing was not approved. No gameplay action was performed."
            return
        }
        if (Settings.canDrawOverlays(this)) startService(Intent(this, FloatingAssistantService::class.java))
        val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
            putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, data)
            putExtra(ScreenCaptureService.EXTRA_AUTONOMOUS, requestedAutonomousMode)
        }
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(serviceIntent) else startService(serviceIntent)
        val gameIntent = packageManager.getLaunchIntentForPackage(TARGET_GAME_PACKAGE)
        if (gameIntent != null) {
            startActivity(gameIntent)
            status.text = if (requestedAutonomousMode) {
                "Car Park 3D opened. GAMEPILOT is scanning and will verify each supported move."
            } else {
                "Car Park 3D opened. GAMEPILOT will analyze the screen shortly."
            }
        } else {
            status.text = "Open Car Park 3D now. GAMEPILOT is waiting for the game screen."
        }
    }

    private fun executeSuggestedMove() {
        val move = suggestedMove
        if (move == null) {
            status.text = "No safe move is available yet. Analyze the game screen first."
            return
        }
        if (!isAccessibilityServiceEnabled()) {
            status.text = "Enable the GAMEPILOT touch bridge before executing a move."
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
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
        if (!isAccessibilityServiceEnabled()) {
            status.text = "Enable the GAMEPILOT touch bridge before sending a test tap."
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        sendBroadcast(Intent(GamePilotAccessibilityService.ACTION_TEST_TAP).apply {
            setPackage(packageName)
            putExtra(GamePilotAccessibilityService.EXTRA_X, x)
            putExtra(GamePilotAccessibilityService.EXTRA_Y, y)
        })
        status.text = "One test tap was requested. Check the game screen."
    }

    companion object {
        private const val REQUEST_CAPTURE = 4102
        private const val TARGET_GAME_PACKAGE = "com.nostel.parking.car"
        private const val BG = 0xFF080E1B.toInt()
        private const val CARD = 0xFF111D30.toInt()
        private const val BORDER = 0xFF253954.toInt()
        private const val BLUE = 0xFF246BCE.toInt()
        private const val CYAN = 0xFF75D8FF.toInt()
        private const val WHITE = 0xFFF4F7FF.toInt()
        private const val MUTED = 0xFF91A2BA.toInt()
    }
}
