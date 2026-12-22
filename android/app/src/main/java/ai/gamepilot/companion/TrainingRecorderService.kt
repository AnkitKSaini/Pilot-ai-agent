package ai.gamepilot.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * Local-only recorder for a user-operated training level.
 * It stores periodic screenshots and timestamps; it does not claim to record raw touch input.
 */
class TrainingRecorderService : Service() {
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var worker: HandlerThread? = null
    private var handler: Handler? = null
    private var sessionDir: File? = null
    private var startedAt = 0L
    private var frameCount = 0
    private var lastFrameAt = 0L
    private var recording = false
    private val timeline = JSONArray()
    private val actionEvents = JSONArray()
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_TRAINING) {
            finishRecording("Stopped by user")
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_MARK_MANUAL_MOVE) {
            recordManualMoveMarker(intent.getStringExtra(EXTRA_MOVE_DIRECTION)?.lowercase())
            return START_NOT_STICKY
        }
        if (recording) return START_NOT_STICKY
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val resultData = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultData == null) {
            broadcastStatus("Training recorder could not start: screen-capture permission data is missing.")
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            startForegroundNotification()
            val root = File(filesDir, "training").apply { mkdirs() }
            sessionDir = File(root, "level-" + System.currentTimeMillis()).apply { mkdirs() }
            startedAt = SystemClock.elapsedRealtime()
            frameCount = 0
            lastFrameAt = 0L
            while (timeline.length() > 0) timeline.remove(0)
            while (actionEvents.length() > 0) actionEvents.remove(0)
            recording = true

            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, resultData)
            worker = HandlerThread("gamepilot-training-recorder").also { it.start() }
            handler = Handler(worker!!.looper)

            val metrics = resources.displayMetrics
            val width = metrics.widthPixels.coerceAtLeast(1)
            val height = metrics.heightPixels.coerceAtLeast(1)
            reader = ImageReader.newInstance(width, height, android.graphics.PixelFormat.RGBA_8888, 2)
            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { finishRecording("Screen capture stopped") }
            }, handler)

            reader?.setOnImageAvailableListener({ source ->
                val image = source.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val now = SystemClock.elapsedRealtime()
                    if (!recording || frameCount >= MAX_FRAMES || (lastFrameAt != 0L && now - lastFrameAt < CAPTURE_INTERVAL_MS)) return@setOnImageAvailableListener
                    lastFrameAt = now
                    val plane = image.planes[0]
                    val pixelStride = plane.pixelStride
                    val rowPadding = plane.rowStride - pixelStride * width
                    val paddedWidth = width + rowPadding / pixelStride
                    val padded = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
                    plane.buffer.rewind()
                    padded.copyPixelsFromBuffer(plane.buffer)
                    val full = Bitmap.createBitmap(padded, 0, 0, width, height)
                    padded.recycle()
                    val scale = minOf(1f, MAX_IMAGE_DIMENSION.toFloat() / maxOf(width, height))
                    val bitmap = if (scale < 1f) Bitmap.createScaledBitmap(
                        full, (width * scale).toInt().coerceAtLeast(1),
                        (height * scale).toInt().coerceAtLeast(1), true
                    ).also { full.recycle() } else full

                    val index = frameCount + 1
                    val fileName = "frame-" + index.toString().padStart(4, '0') + ".jpg"
                    val output = File(sessionDir, fileName)
                    FileOutputStream(output).use { bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
                    bitmap.recycle()
                    frameCount = index
                    timeline.put(JSONObject()
                        .put("frame", index)
                        .put("file", fileName)
                        .put("elapsedMs", (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L))
                        .put("timestamp", System.currentTimeMillis()))
                    attachFollowingFrameToPendingMoves(index)
                    persistManifest("recording")
                    if (frameCount >= MAX_FRAMES) handler?.post { finishRecording("Frame limit reached") }
                    broadcastStatus("Training recording active • " + frameCount + " snapshots saved locally.")
                } catch (error: Exception) {
                    android.util.Log.e(TAG, "Could not save training frame", error)
                    finishRecording("Recording stopped because a screenshot could not be saved.")
                } finally {
                    image.close()
                }
            }, handler)

            display = projection?.createVirtualDisplay(
                "GAMEPILOT_TRAINING", width, height, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader?.surface, null, handler
            )
            broadcastStatus("Training started. Play one level manually; screenshots are saved only on this device.")
        } catch (error: Exception) {
            android.util.Log.e(TAG, "Training recorder startup failed", error)
            finishRecording("Training recorder failed to start: " + (error.message ?: "unknown error"))
        }
        return START_NOT_STICKY
    }


    private fun recordManualMoveMarker(direction: String?) {
        if (!recording) {
            broadcastStatus("No active training session. Start Record My Level first.")
            return
        }
        val allowedDirections = setOf("left", "right", "up", "down")
        if (direction !in allowedDirections) {
            broadcastStatus("Choose a move direction: left, right, up, or down.")
            return
        }
        val event = JSONObject()
            .put("event", "user-labeled-manual-move")
            .put("direction", direction)
            .put("labelSource", "user-confirmed")
            .put("frameCountBefore", frameCount)
            .put("frameCountAfter", JSONObject.NULL)
            .put("elapsedMs", (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L))
            .put("timestamp", System.currentTimeMillis())
            .put("inputDetails", "Direction was selected by the user; raw touch coordinates and vehicle identity are not captured.")
        actionEvents.put(event)
        persistManifest("recording")
        broadcastStatus("Move labeled: " + direction + " • waiting for the next screenshot to pair the transition.")
    }

    private fun attachFollowingFrameToPendingMoves(frameNumber: Int) {
        for (index in 0 until actionEvents.length()) {
            val event = actionEvents.optJSONObject(index) ?: continue
            if (event.isNull("frameCountAfter") && frameNumber > event.optInt("frameCountBefore")) {
                event.put("frameCountAfter", frameNumber)
                event.put("afterFramePairedAt", System.currentTimeMillis())
            }
        }
    }

    private fun persistManifest(state: String) {
        val dir = sessionDir ?: return
        try {
            val manifest = JSONObject()
                .put("schemaVersion", 1)
                .put("state", state)
                .put("captureType", "periodic-screen-snapshots")
                .put("touchInputRecorded", false)
                .put("startedAt", startedAt.let { System.currentTimeMillis() - (SystemClock.elapsedRealtime() - it) })
                .put("frameCount", frameCount)
                .put("frames", timeline)
                .put("manualActionEvents", actionEvents)
            FileOutputStream(File(dir, "training-session.json")).use {
                it.write(manifest.toString(2).toByteArray(Charsets.UTF_8))
            }
        } catch (error: Exception) {
            android.util.Log.w(TAG, "Could not update training manifest", error)
        }
    }

    private fun finishRecording(reason: String) {
        if (!recording && projection == null) {
            stopSelf()
            return
        }
        recording = false
        persistManifest("saved")
        try {
            val dir = sessionDir
            if (dir != null && frameCount > 0) {
                val profile = TrainingProfileAnalyzer.analyze(dir)
                broadcastStatus("Training profile created: " + profile.optInt("distinctVisualStates") + " visual states analyzed. Action learning still needs labeled moves.")
            }
        } catch (error: Exception) {
            android.util.Log.e(TAG, "Training profile analysis failed", error)
            broadcastStatus("Training screenshots were saved, but visual-state analysis could not be completed.")
        }
        display?.release(); display = null
        reader?.close(); reader = null
        projection?.stop(); projection = null
        worker?.quitSafely(); worker = null
        handler = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        broadcastStatus("Training saved locally: " + frameCount + " screenshots. " + reason)
        stopSelf()
    }

    private fun startForegroundNotification() {
        val channelId = "gamepilot_training"
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
            NotificationChannel(channelId, "GAMEPILOT training recorder", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = Notification.Builder(this, channelId)
            .setContentTitle("GAMEPILOT AI • Training")
            .setContentText("Saving gameplay snapshots on this device")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(
            NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        ) else startForeground(NOTIFICATION_ID, notification)
    }

    private fun broadcastStatus(message: String) {
        sendBroadcast(Intent(ScreenCaptureService.ACTION_ANALYSIS_RESULT)
            .setPackage(packageName)
            .putExtra(ScreenCaptureService.EXTRA_ANALYSIS_MESSAGE, message))
    }

    override fun onDestroy() {
        if (recording) finishRecording("Recorder service closed")
        super.onDestroy()
    }

    companion object {
        const val EXTRA_RESULT_CODE = "training_result_code"
        const val EXTRA_RESULT_DATA = "training_result_data"
        const val ACTION_STOP_TRAINING = "ai.gamepilot.companion.STOP_TRAINING"
        const val ACTION_MARK_MANUAL_MOVE = "ai.gamepilot.companion.MARK_MANUAL_MOVE"
        const val EXTRA_MOVE_DIRECTION = "training_move_direction"
        private const val TAG = "GamePilotTraining"
        private const val NOTIFICATION_ID = 73
        private const val CAPTURE_INTERVAL_MS = 5000L
        private const val MAX_FRAMES = 120
        private const val MAX_IMAGE_DIMENSION = 1280
        private const val JPEG_QUALITY = 65
    }
}
