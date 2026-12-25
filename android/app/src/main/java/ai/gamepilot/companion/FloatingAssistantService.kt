package ai.gamepilot.companion

import android.app.Service
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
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
    private var copyStatusButton: TextView? = null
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
        copyStatusButton = actionButton("COPY MESSAGE", Color.rgb(48, 75, 112)) {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            val messageToCopy = listOf(statusText, metricsText, diagnosticsText, wordQueueText)
                .mapNotNull { view -> view?.text?.toString()?.takeIf { it.isNotBlank() } }
                .joinToString("\n\n")
            clipboard.setPrimaryClip(ClipData.newPlainText("GAMEPILOT AI full message", messageToCopy))
            copyStatusButton?.text = "COPIED ✓"
            Handler(Looper.getMainLooper()).postDelayed({
                copyStatusButton?.text = "COPY MESSAGE"
            }, 1400L)
        }.apply {
            textSize = 10f
            setPadding(dp(8), dp(7), dp(8), dp(7))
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
        val calibrateRegions = actionButton("▣  CALIBRATE WORD + GRID BOXES", Color.rgb(95, 85, 145)) {
            openCalibrationOverlay()
        }

        val scanWordGrid = actionButton("🔍  SCAN TARGET WORDS", Color.rgb(25, 115, 105)) {
            val calibration = getSharedPreferences(CALIBRATION_PREFS, MODE_PRIVATE)
            if (!calibration.getBoolean(CALIBRATION_READY, false)) {
                showStatus("Calibration required. Mark the Target Words box and Puzzle Grid box, then tap Save.")
                return@actionButton
            }
            calibration.edit()
                .putBoolean(ScreenCaptureService.EXTRA_TARGET_WORDS_VERIFIED, false)
                .putString(ScreenCaptureService.EXTRA_VERIFIED_TARGET_WORDS, "[]")
                .apply()
            togglePanel()
            startActivity(Intent(this, CapturePermissionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(CapturePermissionActivity.EXTRA_AUTONOMOUS, false)
                putExtra(ScreenCaptureService.EXTRA_TARGET_WORDS_ONLY, true)
            })
            currentStatus = "Requesting a Target Words Box-only scan. Puzzle Grid OCR will remain off."
            statusText?.text = currentStatus
        }

        val scanPuzzleGrid = actionButton("🔲  SCAN PUZZLE GRID", Color.rgb(35, 95, 135)) {
            val calibration = getSharedPreferences(CALIBRATION_PREFS, MODE_PRIVATE)
            val targetWordsVerified = calibration.getBoolean(ScreenCaptureService.EXTRA_TARGET_WORDS_VERIFIED, false)
            val targetWords = calibration.getString(ScreenCaptureService.EXTRA_VERIFIED_TARGET_WORDS, "[]").orEmpty()
            if (!calibration.getBoolean(CALIBRATION_READY, false)) {
                showStatus("Calibration required. Mark both boxes and tap Save before scanning the grid.")
                return@actionButton
            }
            if (!targetWordsVerified || targetWords == "[]") {
                showStatus("Scan and verify Target Words first. Puzzle Grid scan is locked until that succeeds.")
                return@actionButton
            }
            togglePanel()
            startActivity(Intent(this, CapturePermissionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(CapturePermissionActivity.EXTRA_AUTONOMOUS, false)
                putExtra(ScreenCaptureService.EXTRA_PUZZLE_GRID_ONLY, true)
            })
            currentStatus = "Requesting a separate Puzzle Grid Box-only scan. Target Words OCR, matching and swipe will remain off."
            statusText?.text = currentStatus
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
        card.addView(copyStatusButton)
        card.addView(moveText)
        card.addView(openGame)
        card.addView(captureAnalyze)
        card.addView(calibrateRegions)
        card.addView(scanWordGrid)
        card.addView(scanPuzzleGrid)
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

    private fun openCalibrationOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            showStatus("Allow Display over other apps for GAMEPILOT AI, then open calibration again.")
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        hideAssistantOverlaysForCalibration()
        val view = CalibrationOverlayView()
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        try {
            windowManager.addView(view, params)
            showStatus("Calibration opened. Mark Target Words Box first, then Puzzle Grid Box.")
        } catch (error: Exception) {
            restoreOrbAfterCalibration()
            showStatus("Could not open calibration overlay: " + (error.message ?: "unknown error"))
        }
    }

    private fun hideAssistantOverlaysForCalibration() {
        try { panel?.let { if (it.parent != null) windowManager.removeView(it) } } catch (_: Exception) { }
        expanded = false
        try { orbView?.let { if (it.parent != null) windowManager.removeView(it) } } catch (_: Exception) { }
    }

    private fun restoreOrbAfterCalibration() {
        val orb = orbView ?: return
        val params = orbLayoutParams ?: return
        if (orb.parent == null) {
            try { windowManager.addView(orb, params) } catch (_: Exception) { }
        }
    }

    private inner class CalibrationOverlayView : View(this) {
        private val target = RectF()
        private val grid = RectF()
        private val active = RectF()
        private var startX = 0f
        private var startY = 0f
        private var step = 0
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66000000 }
        private val targetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 190, 60); style = Paint.Style.STROKE; strokeWidth = dp(3).toFloat()
        }
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(60, 220, 150); style = Paint.Style.STROKE; strokeWidth = dp(3).toFloat()
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = dp(16).toFloat(); typeface = Typeface.DEFAULT_BOLD
        }
        private val buttonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(35, 65, 105) }
        private val smallPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = dp(13).toFloat(); typeface = Typeface.DEFAULT_BOLD
        }
        private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; style = Paint.Style.FILL
        }
        private val handleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(25, 105, 190); style = Paint.Style.STROKE; strokeWidth = dp(3).toFloat()
        }
        private var draggedRect: RectF? = null
        private var draggedCorner = -1
        private val cornerNames = arrayOf("TL", "TR", "BR", "BL")

        private fun drawCornerHandles(canvas: Canvas, rect: RectF) {
            val points = arrayOf(
                rect.left to rect.top, rect.right to rect.top,
                rect.right to rect.bottom, rect.left to rect.bottom
            )
            points.forEachIndexed { index, point ->
                canvas.drawCircle(point.first, point.second, dp(12).toFloat(), handlePaint)
                canvas.drawCircle(point.first, point.second, dp(12).toFloat(), handleRingPaint)
                canvas.drawText(cornerNames[index], point.first + dp(13), point.second - dp(10), smallPaint)
            }
        }

        private fun moveCorner(rect: RectF, corner: Int, x: Float, y: Float) {
            val minSize = dp(35).toFloat()
            when (corner) {
                0 -> { rect.left = x.coerceIn(0f, rect.right - minSize); rect.top = y.coerceIn(0f, rect.bottom - minSize) }
                1 -> { rect.right = x.coerceIn(rect.left + minSize, width.toFloat()); rect.top = y.coerceIn(0f, rect.bottom - minSize) }
                2 -> { rect.right = x.coerceIn(rect.left + minSize, width.toFloat()); rect.bottom = y.coerceIn(rect.top + minSize, height.toFloat()) }
                3 -> { rect.left = x.coerceIn(0f, rect.right - minSize); rect.bottom = y.coerceIn(rect.top + minSize, height.toFloat()) }
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fillPaint)
            if (target.width() > 1f && target.height() > 1f) {
                canvas.drawRect(target, targetPaint)
                canvas.drawText("1. TARGET WORDS", target.left, (target.top - dp(8)).coerceAtLeast(dp(24).toFloat()), textPaint)
            }
            if (grid.width() > 1f && grid.height() > 1f) {
                canvas.drawRect(grid, gridPaint)
                canvas.drawText("2. PUZZLE GRID", grid.left, (grid.top - dp(8)).coerceAtLeast(dp(24).toFloat()), textPaint)
            }
            if (active.width() > 1f && active.height() > 1f) canvas.drawRect(active, if (step == 0) targetPaint else gridPaint)
            if (step >= 2) {
                if (target.width() > 1f) drawCornerHandles(canvas, target)
                if (grid.width() > 1f) drawCornerHandles(canvas, grid)
            }
            val instruction = when (step) {
                0 -> "Drag around the complete TARGET WORDS box"
                1 -> "Now drag around the complete LETTER GRID"
                else -> "Drag any white corner handle to fine-tune a box, then SAVE"
            }
            canvas.drawText(instruction, dp(14).toFloat(), dp(34).toFloat(), textPaint)
            val top = height - dp(62).toFloat()
            val mid = width / 2f
            val buttonWidth = dp(112).toFloat()
            val buttonHeight = dp(44).toFloat()
            val leftButton = mid - dp(12).toFloat() - buttonWidth
            val rightButton = mid + dp(12).toFloat()
            canvas.drawRoundRect(leftButton, top, leftButton + buttonWidth, top + buttonHeight, dp(9).toFloat(), dp(9).toFloat(), buttonPaint)
            canvas.drawRoundRect(rightButton, top, rightButton + buttonWidth, top + buttonHeight, dp(9).toFloat(), dp(9).toFloat(), buttonPaint)
            canvas.drawText("RESET", leftButton + dp(30), top + dp(28), smallPaint)
            canvas.drawText("SAVE", rightButton + dp(36), top + dp(28), smallPaint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    draggedRect = null
                    draggedCorner = -1
                    if (step >= 2) {
                        val handleRadius = dp(34).toFloat()
                        val candidates = listOf(target, grid)
                        var bestDistance = Float.MAX_VALUE
                        candidates.forEach { candidate ->
                            if (candidate.width() > 1f && candidate.height() > 1f) {
                                val points = arrayOf(
                                    candidate.left to candidate.top, candidate.right to candidate.top,
                                    candidate.right to candidate.bottom, candidate.left to candidate.bottom
                                )
                                points.forEachIndexed { index, point ->
                                    val distance = kotlin.math.hypot((event.x - point.first).toDouble(), (event.y - point.second).toDouble()).toFloat()
                                    if (distance <= handleRadius && distance < bestDistance) {
                                        bestDistance = distance
                                        draggedRect = candidate
                                        draggedCorner = index
                                    }
                                }
                            }
                        }
                        if (draggedRect != null) return true
                    }
                    if (event.y >= height - dp(76)) {
                        val mid = width / 2f
                        val leftButtonStart = mid - dp(124).toFloat()
                        val leftButtonEnd = mid - dp(12).toFloat()
                        val rightButtonStart = mid + dp(12).toFloat()
                        val rightButtonEnd = mid + dp(124).toFloat()
                        if (event.x in leftButtonStart..leftButtonEnd) {
                            target.setEmpty(); grid.setEmpty(); active.setEmpty(); step = 0; invalidate()
                        } else if (event.x in rightButtonStart..rightButtonEnd && step >= 2 && target.width() > 2f && grid.width() > 2f) {
                            val saved = getSharedPreferences(CALIBRATION_PREFS, MODE_PRIVATE).edit()
                                .putBoolean(CALIBRATION_READY, true)
                                .putFloat("target_left", target.left / width)
                                .putFloat("target_top", target.top / height)
                                .putFloat("target_right", target.right / width)
                                .putFloat("target_bottom", target.bottom / height)
                                .putFloat("grid_left", grid.left / width)
                                .putFloat("grid_top", grid.top / height)
                                .putFloat("grid_right", grid.right / width)
                                .putFloat("grid_bottom", grid.bottom / height)
                                .commit()
                            if (saved) {
                                showStatus("Calibration saved. Both regions are stored on this device.")
                                try { windowManager.removeView(this) } catch (_: Exception) { }
                                restoreOrbAfterCalibration()
                            } else showStatus("Calibration could not be saved. Please try again.")
                        }
                        return true
                    }
                    startX = event.x; startY = event.y
                    active.set(startX, startY, startX, startY)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val selectedRect = draggedRect
                    if (selectedRect != null && draggedCorner >= 0) {
                        moveCorner(selectedRect, draggedCorner, event.x, event.y)
                    } else {
                        active.set(minOf(startX, event.x), minOf(startY, event.y), maxOf(startX, event.x), maxOf(startY, event.y))
                    }
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    val selectedRect = draggedRect
                    if (selectedRect != null && draggedCorner >= 0) {
                        moveCorner(selectedRect, draggedCorner, event.x, event.y)
                        draggedRect = null
                        draggedCorner = -1
                        invalidate()
                        return true
                    }
                    active.set(minOf(startX, event.x), minOf(startY, event.y), maxOf(startX, event.x), maxOf(startY, event.y))
                    if (active.width() < dp(35) || active.height() < dp(20)) {
                        active.setEmpty(); invalidate(); return true
                    }
                    if (step == 0) target.set(active) else if (step == 1) grid.set(active)
                    active.setEmpty()
                    step = (step + 1).coerceAtMost(2)
                    invalidate()
                    return true
                }
            }
            return true
        }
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
        const val CALIBRATION_PREFS = "gamepilot_word_search_calibration"
        const val CALIBRATION_READY = "calibration_ready"
        const val ACTION_HIDE_OVERLAYS = "ai.gamepilot.companion.HIDE_OVERLAYS_FOR_GESTURE"
        private const val WORD_SEARCH_PACKAGE = "in.playsimple.wordsearch"
    }
}
