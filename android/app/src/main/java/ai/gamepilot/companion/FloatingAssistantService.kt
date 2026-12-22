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
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.animation.ValueAnimator
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

class FloatingAssistantService : Service() {
    private lateinit var windowManager: WindowManager
    private var orbView: View? = null
    private var panel: LinearLayout? = null
    private var statusText: TextView? = null
    private var wordQueueText: TextView? = null
    private var moveText: TextView? = null
    private var trainingButton: TextView? = null
    private var analyzeTrainingButton: TextView? = null
    private var performanceReportButton: TextView? = null
    private var cursorButton: TextView? = null
    private var cursorEnabled = true
    private var markMoveButtons: LinearLayout? = null
    private var expanded = false
    private var pulseAnimator: ValueAnimator? = null
    private var currentStatus = "GAMEPILOT is ready."

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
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
                return
            }
            val incomingQueue = intent?.getStringExtra(ScreenCaptureService.EXTRA_WORD_QUEUE)
            if (incomingQueue != null) wordQueueText?.text = incomingQueue
            val incomingStatus = intent?.getStringExtra(ScreenCaptureService.EXTRA_ANALYSIS_MESSAGE)
            if (incomingStatus == null) return
            currentStatus = incomingStatus
            val hasMove = intent?.getBooleanExtra(ScreenCaptureService.EXTRA_HAS_MOVE, false) == true
            val movePrefs = getSharedPreferences(MainActivity.MOVE_PREFS, MODE_PRIVATE)
            if (hasMove && intent != null) {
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
            } else if (intent?.hasExtra(ScreenCaptureService.EXTRA_HAS_MOVE) == true) {
                movePrefs.edit().putBoolean(MainActivity.MOVE_VALID, false).apply()
                moveText?.text = "No verified move is ready. Review the scan reason above."
                moveText?.setTextColor(Color.rgb(255, 190, 120))
                moveText?.visibility = View.VISIBLE
            }
            statusText?.text = currentStatus
            val recording = currentStatus.contains("Training started", true) || currentStatus.contains("Training recording active", true) || currentStatus.contains("Manual move marker saved", true) || currentStatus.contains("Move labeled:", true)
            trainingButton?.text = if (recording) "■  Stop & Save Training" else "●  Record My Level"
            markMoveButtons?.visibility = if (recording) View.VISIBLE else View.GONE
            analyzeTrainingButton?.visibility = if (!recording && currentStatus.contains("Training saved locally", true)) View.VISIBLE else View.GONE
            updatePulse(currentStatus)
            val moveSent = currentStatus.contains("action ", true) && currentStatus.contains("sent", true)
            if (moveSent) moveText?.visibility = View.VISIBLE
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
        val params = WindowManager.LayoutParams(
            dp(58), dp(58), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(180)
        }
        orb.setOnTouchListener(object : View.OnTouchListener {
            private var downX = 0
            private var downY = 0
            private var touchX = 0f
            private var touchY = 0f
            private var dragged = false
            override fun onTouch(view: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = params.x; downY = params.y
                        touchX = event.rawX; touchY = event.rawY
                        dragged = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - touchX).toInt()
                        val dy = (event.rawY - touchY).toInt()
                        if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > dp(5)) dragged = true
                        params.x = downX + dx
                        params.y = downY + dy
                        windowManager.updateViewLayout(orb, params)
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
        wordQueueText = TextView(this).apply {
            text = "WORD QUEUE  0/0\nWaiting for target words..."
            textSize = 11f
            setTextColor(Color.rgb(190, 220, 255))
            setPadding(0, dp(6), 0, dp(8))
            maxLines = 10
        }
        moveText = TextView(this).apply {
            text = "➜  POINTER MOVE — waiting for result"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(95, 235, 170))
            visibility = View.GONE
        }
        val autoPlay = TextView(this).apply {
            text = "▶  START AUTO SOLVE"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(11), dp(10), dp(11))
            background = GradientDrawable().apply {
                setColor(Color.rgb(20, 125, 90))
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener {
                // Hide the overlay before capture so it cannot obscure the game board.
                togglePanel()
                // Use a transparent permission host so the launcher screen never covers the game.
                startActivity(Intent(this@FloatingAssistantService, CapturePermissionActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            }
        }
        cursorButton = TextView(this).apply {
            text = "🖱  Screen cursor: ON"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(44, 76, 112))
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener {
                cursorEnabled = !cursorEnabled
                text = if (cursorEnabled) "🖱  Screen cursor: ON" else "🖱  Screen cursor: OFF"
                sendBroadcast(Intent(GamePilotAccessibilityService.ACTION_SET_CURSOR_VISIBILITY)
                    .setPackage(packageName)
                    .putExtra(GamePilotAccessibilityService.EXTRA_CURSOR_ENABLED, cursorEnabled))
                currentStatus = if (cursorEnabled) "Visible cursor feedback enabled. A pointer will follow each verified swipe." else "Visible cursor feedback hidden. Screen gestures remain controlled by the Touch Bridge."
                statusText?.text = currentStatus
            }
        }
        val confirmSuggestedMove = TextView(this).apply {
            text = "✓  CONFIRM SUGGESTED MOVE"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(35, 105, 145))
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener {
                val accessibilityManager = getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
                val bridgeEnabled = accessibilityManager
                    .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                    .any { info ->
                        val service = info.resolveInfo?.serviceInfo
                        service?.packageName == packageName &&
                            service.name.endsWith("GamePilotAccessibilityService")
                    }
                if (!bridgeEnabled) {
                    currentStatus = "Touch Bridge is OFF. Enable GAMEPILOT AI in Android Accessibility settings first."
                    statusText?.text = currentStatus
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    return@setOnClickListener
                }
                val move = getSharedPreferences(MainActivity.MOVE_PREFS, MODE_PRIVATE)
                if (!move.getBoolean(MainActivity.MOVE_VALID, false)) {
                    currentStatus = "No saved suggestion. Run Capture + Analyze first to get a verified move."
                    statusText?.text = currentStatus
                    return@setOnClickListener
                }
                sendBroadcast(Intent(GamePilotAccessibilityService.ACTION_EXECUTE_SWIPE).setPackage(packageName)
                    .putExtra(GamePilotAccessibilityService.EXTRA_START_X, move.getFloat("sx", -1f))
                    .putExtra(GamePilotAccessibilityService.EXTRA_START_Y, move.getFloat("sy", -1f))
                    .putExtra(GamePilotAccessibilityService.EXTRA_END_X, move.getFloat("ex", -1f))
                    .putExtra(GamePilotAccessibilityService.EXTRA_END_Y, move.getFloat("ey", -1f)))
                currentStatus = "Confirmed move sent. Waiting for Android Touch Bridge result..."
                statusText?.text = currentStatus
                moveText?.visibility = View.VISIBLE
            }
        }
        val stopAutoSolve = TextView(this).apply {
            text = "■  STOP AUTO SOLVE"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(150, 55, 55))
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener {
                stopService(Intent(this@FloatingAssistantService, ScreenCaptureService::class.java))
                currentStatus = "Auto Solve stopped from the floating control."
                statusText?.text = currentStatus
                moveText?.visibility = View.GONE
            }
        }
        trainingButton = TextView(this).apply {
            text = "●  Record My Level"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(11), dp(10), dp(11))
            background = GradientDrawable().apply {
                setColor(Color.rgb(35, 86, 155))
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener {
                if (currentStatus.contains("Training started", true) ||
                    currentStatus.contains("Training recording active", true) || currentStatus.contains("Move labeled:", true)) {
                    startService(Intent(this@FloatingAssistantService, TrainingRecorderService::class.java)
                        .setAction(TrainingRecorderService.ACTION_STOP_TRAINING))
                } else {
                    togglePanel()
                    startActivity(Intent(this@FloatingAssistantService, CapturePermissionActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        putExtra(CapturePermissionActivity.EXTRA_TRAINING_MODE, true)
                    })
                }
            }
        }
        analyzeTrainingButton = TextView(this).apply {
            text = "◎  Analyze Saved Training"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(92, 74, 145))
                cornerRadius = dp(10).toFloat()
            }
            visibility = View.GONE
            setOnClickListener {
                currentStatus = "Analyzing selected training frames. Internet upload starts only after this tap."
                statusText?.text = currentStatus
                if (Build.VERSION.SDK_INT >= 26) {
                    startForegroundService(Intent(this@FloatingAssistantService, TrainingBoardAnalysisService::class.java))
                } else {
                    startService(Intent(this@FloatingAssistantService, TrainingBoardAnalysisService::class.java))
                }
            }
        }
        performanceReportButton = TextView(this).apply {
            text = "▤  Performance Report"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(48, 83, 112))
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener {
                val report = LiveMoveVerificationJournal.buildReport(filesDir)
                val count = report.optInt("verifiedMoveCount", 0)
                val levels = report.optInt("levelsTracked", 0)
                val average = if (report.isNull("averageBoardConfidence")) {
                    "N/A"
                } else String.format(java.util.Locale.US, "%.0f%%", report.optDouble("averageBoardConfidence") * 100.0)
                val levelReport = LevelProgressTracker.buildReport(this@FloatingAssistantService)
                val completions = levelReport.optInt("completionDetections", 0)
                val transitions = levelReport.optInt("verifiedLevelTransitions", 0)
                val failures = levelReport.optInt("failedOrUnverifiedTransitions", 0)
                val summary = "Local performance report: $count verified moves across $levels level labels. Average board confidence: $average. Level progression: $completions completion detections, $transitions verified next-level transitions, $failures failed/unverified transitions. Evidence only; no automatic replay is authorized."
                currentStatus = summary
                statusText?.text = summary
            }
        }
        val recoveryButton = TextView(this).apply {
            text = "↻  Saved Session / Recovery"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(78, 78, 92))
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener {
                currentStatus = SessionRecoveryStore.summary(this@FloatingAssistantService)
                statusText?.text = currentStatus
            }
        }
        markMoveButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            val directions = listOf("←" to "left", "→" to "right", "↑" to "up", "↓" to "down")
            directions.forEach { (label, direction) ->
                val directionButton = TextView(this@FloatingAssistantService).apply {
                    text = label
                    textSize = 18f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                    setPadding(dp(8), dp(10), dp(8), dp(10))
                    background = GradientDrawable().apply {
                        setColor(Color.rgb(105, 82, 35))
                        cornerRadius = dp(9).toFloat()
                    }
                    setOnClickListener {
                        startService(Intent(this@FloatingAssistantService, TrainingRecorderService::class.java)
                            .setAction(TrainingRecorderService.ACTION_MARK_MANUAL_MOVE)
                            .putExtra(TrainingRecorderService.EXTRA_MOVE_DIRECTION, direction))
                    }
                }
                addView(directionButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(5)
                })
            }
        }
        val close = TextView(this).apply {
            text = "Hide panel"
            textSize = 11f
            setTextColor(Color.rgb(145, 185, 235))
            setPadding(0, dp(8), 0, 0)
            setOnClickListener { togglePanel() }
        }
        card.addView(title)
        card.addView(statusText)
        card.addView(wordQueueText)
        card.addView(moveText)
        card.addView(cursorButton)
        card.addView(confirmSuggestedMove)
        card.addView(autoPlay)
        card.addView(stopAutoSolve)
        card.addView(trainingButton)
        card.addView(analyzeTrainingButton)
        card.addView(performanceReportButton)
        card.addView(recoveryButton)
        card.addView(markMoveButtons)
        card.addView(close)
        panel = card
        orbView = orb
        windowManager.addView(orb, params)
        updatePulse(currentStatus)
    }

    private fun togglePanel() {
        val card = panel ?: return
        if (!expanded) {
            val p = WindowManager.LayoutParams(
                dp(250), WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = dp(12)
                y = dp(100)
            }
            card.tag = p
            windowManager.addView(card, p)
            expanded = true
        } else {
            try { windowManager.removeView(card) } catch (_: Exception) { }
            expanded = false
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
}