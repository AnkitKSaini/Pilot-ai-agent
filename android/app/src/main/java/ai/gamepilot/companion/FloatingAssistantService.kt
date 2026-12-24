package ai.gamepilot.companion

import android.app.Service
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.animation.ValueAnimator
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class FloatingAssistantService : Service() {
    private lateinit var windowManager: WindowManager
    private var orbView: View? = null
    private var orbLayoutParams: WindowManager.LayoutParams? = null
    private var panel: View? = null
    private var statusText: TextView? = null
    private var wordQueueText: TextView? = null
    private var metricsText: TextView? = null
    private var diagnosticsText: TextView? = null
    private var moveText: TextView? = null
    private var cursorButton: TextView? = null
    private var cursorEnabled = true
    private var expanded = false
    private var pulseAnimator: ValueAnimator? = null
    private var currentStatus = "GAMEPILOT is ready."

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_HIDE_OVERLAYS) {
                hideOverlaysForGesture()
                return
            }
            if (intent?.action == GamePilotAccessibilityService.ACTION_GESTURE_RESULT) {
                val ok = intent.getBooleanExtra(GamePilotAccessibilityService.EXTRA_GESTURE_SUCCESS, false)
                currentStatus = intent.getStringExtra(GamePilotAccessibilityService.EXTRA_GESTURE_MESSAGE)
                    ?: if (ok) "Screen gesture completed." else "Screen gesture failed."
                statusText?.text = currentStatus
                if (ok) getSharedPreferences(MainActivity.MOVE_PREFS, MODE_PRIVATE).edit()
                    .putBoolean(MainActivity.MOVE_VALID, false).apply()
                moveText?.text = if (ok) "✓  CURSOR MOVE COMPLETED" else "⚠  CURSOR MOVE NOT COMPLETED"
                moveText?.setTextColor(if (ok) Color.rgb(95, 235, 170) else Color.rgb(255, 170, 110))
                moveText?.visibility = View.VISIBLE
                updatePulse(currentStatus)
                restoreOrbAfterGesture()
                return
            }
            val incomingQueue = intent?.getStringExtra(ScreenCaptureService.EXTRA_WORD_QUEUE)
            if (incomingQueue != null) wordQueueText?.text = incomingQueue
            val incomingMetrics = intent?.getStringExtra(ScreenCaptureService.EXTRA_SESSION_METRICS)
            if (incomingMetrics != null) metricsText?.text = incomingMetrics
            val incomingDebug = intent?.getStringExtra(ScreenCaptureService.EXTRA_DEBUG_DETAILS)
            if (incomingDebug != null) diagnosticsText?.text = incomingDebug
            val incomingStatus = intent?.getStringExtra(ScreenCaptureService.EXTRA_ANALYSIS_MESSAGE)
            if (incomingStatus == null) return
            currentStatus = incomingStatus
            val hasMove = intent.getBooleanExtra(ScreenCaptureService.EXTRA_HAS_MOVE, false)
            val movePrefs = getSharedPreferences(MainActivity.MOVE_PREFS, MODE_PRIVATE)
            if (hasMove) {
                movePrefs.edit()
                    .putBoolean(MainActivity.MOVE_VALID, true)
                    .putFloat("sx", intent.getFloatExtra(ScreenCaptureService.EXTRA_START_X, -1f))
                    .putFloat("sy", intent.getFloatExtra(ScreenCaptureService.EXTRA_START_Y, -1f))
                    .putFloat("ex", intent.getFloatExtra(ScreenCaptureService.EXTRA_END_X, -1f))
                    .putFloat("ey", intent.getFloatExtra(ScreenCaptureService.EXTRA_END_Y, -1f))
                    .apply()
                val word = intent.getStringExtra(ScreenCaptureService.EXTRA_MOVE_LABEL)
                moveText?.text = if (word.isNullOrBlank()) "✓  SUGGESTED MOVE READY — tap Confirm" else "✓  SUGGESTED WORD: $word"
                moveText?.setTextColor(Color.rgb(95, 235, 170))
                moveText?.visibility = View.VISIBLE
            } else if (intent.hasExtra(ScreenCaptureService.EXTRA_HAS_MOVE)) {
                movePrefs.edit().putBoolean(MainActivity.MOVE_VALID, false).apply()
                moveText?.text = "No verified move is ready. Review the scan reason above."
                moveText?.setTextColor(Color.rgb(255, 190, 120))
                moveText?.visibility = View.VISIBLE
            }
            statusText?.text = currentStatus
            updatePulse(currentStatus)
            if (currentStatus.contains("stopped", true) || currentStatus.contains("paused", true)) {
                if (!hasMove) moveText?.visibility = View.GONE
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        createOverlay()
        val filter = IntentFilter(ScreenCaptureService.ACTION_ANALYSIS_RESULT).apply {
            addAction(GamePilotAccessibilityService.ACTION_GESTURE_RESULT)
            addAction(ACTION_HIDE_OVERLAYS)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else {
            @Suppress("DEPRECATION")
            registerReceiver(statusReceiver, filter)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY
    override fun onBind(intent: Intent?): IBinder? = null

    private fun createOverlay() {
        val orb = TextView(this).apply {
            text = "➤"
            textSize = 15f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(22, 92, 190))
                setStroke(dp(2), Color.rgb(95, 205, 255))
            }
            elevation = dp(10).toFloat()
            setOnClickListener { togglePanel() }
        }
        val orbParams = WindowManager.LayoutParams(
            dp(58), dp(58), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(180)
        }
        orbLayoutParams = orbParams
        orb.setOnTouchListener(object : View.OnTouchListener {
            private var downX = 0
            private var downY = 0
            private var touchX = 0f
            private var touchY = 0f
            private var dragged = false
            override fun onTouch(view: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = orbParams.x; downY = orbParams.y
                        touchX = event.rawX; touchY = event.rawY
                        dragged = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - touchX).toInt()
                        val dy = (event.rawY - touchY).toInt()
                        if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > dp(5)) dragged = true
                        orbParams.x = downX + dx
                        orbParams.y = downY + dy
                        windowManager.updateViewLayout(orb, orbParams)
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!dragged) togglePanel()
                        return true
                    }
                }
                return false
            }
        })

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.rgb(12, 20, 38))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.rgb(48, 116, 190))
            }
            elevation = dp(12).toFloat()
        }
        val title = TextView(this).apply {
            text = "GAMEPILOT AI  •  LIVE"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(120, 210, 255))
        }
        statusText = TextView(this).apply {
            text = currentStatus
            textSize = 12f
            setTextColor(Color.WHITE)
            setPadding(0, dp(8), 0, dp(8))
        }
        metricsText = TextView(this).apply {
            text = "SESSION  •  MOVES 0  •  WORDS 0/0  •  TIME 0m 0s"
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(110, 220, 185))
            setPadding(0, dp(4), 0, dp(7))
            maxLines = 2
        }
        wordQueueText = TextView(this).apply {
            text = "WORD QUEUE  0/0\nWaiting for target words..."
            textSize = 11f
            setTextColor(Color.rgb(190, 220, 255))
            setPadding(0, dp(6), 0, dp(8))
            maxLines = 10
        }
        diagnosticsText = TextView(this).apply {
            text = "LOCAL WORD SEARCH DEBUG\\nWaiting for first scan..."
            textSize = 10f
            setTextColor(Color.rgb(170, 205, 235))
            setPadding(0, dp(6), 0, dp(8))
            maxLines = 18
        }
        moveText = TextView(this).apply {
            text = "➜  POINTER MOVE — waiting for result"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(95, 235, 170))
            visibility = View.GONE
        }

        val openGame = actionButton("OPEN WORD SEARCH EXPLORER", Color.rgb(45, 85, 145)) {
            val gameIntent = packageManager.getLaunchIntentForPackage(WORD_SEARCH_PACKAGE)
            if (gameIntent == null) {
                showStatus("Word Search Explorer is not installed. Install it from Google Play first.")
            } else {
                togglePanel()
                gameIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(gameIntent)
                showStatus("Word Search Explorer opened. Start a level, then capture the visible board.")
            }
        }
        val captureAnalyze = actionButton("CAPTURE + ANALYZE CURRENT GAME", Color.rgb(45, 85, 145)) {
            togglePanel()
            startActivity(Intent(this, CapturePermissionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(CapturePermissionActivity.EXTRA_AUTONOMOUS, false)
            })
            currentStatus = "Requesting screen capture for a manual board analysis."
        }
        val touchBridge = actionButton("ENABLE TOUCH BRIDGE", Color.rgb(75, 80, 125)) {
            togglePanel()
            currentStatus = "Enable GAMEPILOT AI under Android Accessibility settings, then return to the game."
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }

        cursorButton = actionButton("🖱  SCREEN CURSOR: ON", Color.rgb(44, 76, 112)) {
            cursorEnabled = !cursorEnabled
            cursorButton?.text = if (cursorEnabled) "🖱  SCREEN CURSOR: ON" else "🖱  SCREEN CURSOR: OFF"
            sendBroadcast(Intent(GamePilotAccessibilityService.ACTION_SET_CURSOR_VISIBILITY)
                .setPackage(packageName)
                .putExtra(GamePilotAccessibilityService.EXTRA_CURSOR_ENABLED, cursorEnabled))
            showStatus(if (cursorEnabled) "Visible cursor feedback enabled." else "Visible cursor feedback hidden.")
        }
        val confirmSuggestedMove = actionButton("✓  CONFIRM SUGGESTED MOVE", Color.rgb(35, 105, 145)) {
            val accessibilityManager = getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
            val bridgeEnabled = accessibilityManager
                .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { info ->
                    val service = info.resolveInfo?.serviceInfo
                    service?.packageName == packageName &&
                        service.name.endsWith("GamePilotAccessibilityService")
                }
            if (!bridgeEnabled) {
                showStatus("Touch Bridge is OFF. Enable GAMEPILOT AI in Android Accessibility settings first.")
                togglePanel()
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return@actionButton
            }
            val move = getSharedPreferences(MainActivity.MOVE_PREFS, MODE_PRIVATE)
            if (!move.getBoolean(MainActivity.MOVE_VALID, false)) {
                showStatus("No saved suggestion. Capture + Analyze first to get a verified move.")
                return@actionButton
            }
            val sx = move.getFloat("sx", -1f)
            val sy = move.getFloat("sy", -1f)
            val ex = move.getFloat("ex", -1f)
            val ey = move.getFloat("ey", -1f)
            if (listOf(sx, sy, ex, ey).any { it !in 0f..1f }) {
                showStatus("Safety stop: swipe coordinates are invalid. No gesture was sent.")
                move.edit().putBoolean(MainActivity.MOVE_VALID, false).apply()
                return@actionButton
            }
            hideOverlaysForGesture()
            showStatus("Assistant overlays hidden. Preparing the game swipe...")
            moveText?.visibility = View.VISIBLE
            Handler(Looper.getMainLooper()).postDelayed({
                sendBroadcast(Intent(GamePilotAccessibilityService.ACTION_EXECUTE_SWIPE).setPackage(packageName)
                    .putExtra(GamePilotAccessibilityService.EXTRA_START_X, sx)
                    .putExtra(GamePilotAccessibilityService.EXTRA_START_Y, sy)
                    .putExtra(GamePilotAccessibilityService.EXTRA_END_X, ex)
                    .putExtra(GamePilotAccessibilityService.EXTRA_END_Y, ey))
                showStatus("Move sent with assistant overlays hidden. Waiting for Touch Bridge result...")
            }, 350L)
        }
        val autoPlay = actionButton("▶  START AUTO SOLVE", Color.rgb(20, 125, 90)) {
            togglePanel()
            startActivity(Intent(this, CapturePermissionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(CapturePermissionActivity.EXTRA_AUTONOMOUS, true)
            })
            currentStatus = "Requesting screen capture for Auto Solve."
        }
        val stopAutoSolve = actionButton("■  STOP AUTO SOLVE", Color.rgb(150, 55, 55)) {
            stopService(Intent(this, ScreenCaptureService::class.java))
            showStatus("Auto Solve stopped from the floating control.")
            moveText?.visibility = View.GONE
        }
        val close = TextView(this).apply {
            text = "Hide panel"
            textSize = 11f
            setTextColor(Color.rgb(145, 185, 235))
            setPadding(0, dp(8), 0, 0)
            setOnClickListener { togglePanel() }
        }

        title.setOnTouchListener(object : View.OnTouchListener {
            private var startX = 0
            private var startY = 0
            private var touchX = 0f
            private var touchY = 0f
            override fun onTouch(view: View, event: MotionEvent): Boolean {
                val params = card.tag as? WindowManager.LayoutParams ?: return false
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = params.x
                        startY = params.y
                        touchX = event.rawX
                        touchY = event.rawY
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = (startX - (event.rawX - touchX).toInt()).coerceAtLeast(0)
                        params.y = (startY + (event.rawY - touchY).toInt()).coerceAtLeast(0)
                        windowManager.updateViewLayout(card, params)
                        return true
                    }
                    MotionEvent.ACTION_UP -> return true
                }
                return false
            }
        })
        card.addView(title)
        card.addView(statusText)
        card.addView(metricsText)
        card.addView(diagnosticsText)
        card.addView(wordQueueText)
        card.addView(moveText)
        card.addView(openGame)
        card.addView(captureAnalyze)
        card.addView(touchBridge)
        card.addView(cursorButton)
        card.addView(confirmSuggestedMove)
        card.addView(autoPlay)
        card.addView(stopAutoSolve)
        card.addView(close)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(card, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        panel = scroll
        orbView = orb
        windowManager.addView(orb, orbParams)
        updatePulse(currentStatus)
    }

    private fun actionButton(label: String, color: Int, action: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                setColor(color)
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener { action() }
        }

    private fun showStatus(message: String) {
        currentStatus = message
        statusText?.text = message
        updatePulse(message)
    }

    private fun togglePanel() {
        val card = panel ?: return
        val panelIsAttached = card.parent != null
        if (!panelIsAttached) {
            val panelHeight = minOf(dp(500), (resources.displayMetrics.heightPixels * 0.76f).toInt())
            val p = WindowManager.LayoutParams(
                dp(276), panelHeight,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = dp(12)
                y = dp(60)
            }
            card.tag = p
            windowManager.addView(card, p)
            expanded = true
        } else {
            try { windowManager.removeView(card) } catch (_: Exception) { }
            expanded = false
        }
    }

    private fun hideOverlaysForGesture() {
        val card = panel
        try { if (card?.parent != null) windowManager.removeView(card) } catch (_: Exception) { }
        expanded = false
        try { orbView?.let { if (it.parent != null) windowManager.removeView(it) } } catch (_: Exception) { }
    }

    private fun restoreOrbAfterGesture() {
        val orb = orbView ?: return
        val params = orbLayoutParams ?: return
        if (orb.parent == null) {
            try { windowManager.addView(orb, params) } catch (_: Exception) { }
        }
    }

    private fun updatePulse(status: String) {
        val working = listOf("thinking", "scanning", "analyzing", "analysis", "working", "rescan")
            .any { status.contains(it, ignoreCase = true) }
        if (working && pulseAnimator == null) {
            pulseAnimator = ValueAnimator.ofFloat(1f, 1.14f).apply {
                duration = 720L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator()
                addUpdateListener { animator ->
                    val scale = animator.animatedValue as Float
                    orbView?.scaleX = scale
                    orbView?.scaleY = scale
                }
                start()
            }
        } else if (!working) {
            pulseAnimator?.cancel()
            pulseAnimator = null
            orbView?.scaleX = 1f
            orbView?.scaleY = 1f
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        try { unregisterReceiver(statusReceiver) } catch (_: Exception) { }
        try { panel?.let { if (it.parent != null) windowManager.removeView(it) } } catch (_: Exception) { }
        try { orbView?.let { if (it.parent != null) windowManager.removeView(it) } } catch (_: Exception) { }
        orbView = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_HIDE_OVERLAYS = "ai.gamepilot.companion.HIDE_OVERLAYS_FOR_GESTURE"
        private const val WORD_SEARCH_PACKAGE = "in.playsimple.wordsearch"
    }
}
