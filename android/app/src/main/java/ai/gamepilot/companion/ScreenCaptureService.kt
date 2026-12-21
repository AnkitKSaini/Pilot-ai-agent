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
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

class ScreenCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var worker: HandlerThread? = null
    private var captureReady = false
    private var frameHandled = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startCaptureNotification()
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val resultData = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultData == null) { stopSelf(); return START_NOT_STICKY }

        try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, resultData)
            worker = HandlerThread("gamepilot-screen-capture").also { it.start() }
            val handler = Handler(worker!!.looper)
            val metrics = resources.displayMetrics
            val width = metrics.widthPixels.coerceAtLeast(1)
            val height = metrics.heightPixels.coerceAtLeast(1)
            reader = ImageReader.newInstance(width, height, android.graphics.PixelFormat.RGBA_8888, 2)

            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { cleanup() }
            }, handler)

            reader?.setOnImageAvailableListener({ imageReader ->
                if (!captureReady || frameHandled) {
                    imageReader.acquireLatestImage()?.close()
                    return@setOnImageAvailableListener
                }
                val image = imageReader.acquireLatestImage() ?: return@setOnImageAvailableListener
                frameHandled = true
                try {
                    val plane = image.planes[0]
                    val pixelStride = plane.pixelStride
                    val rowPadding = plane.rowStride - pixelStride * width
                    val padded = Bitmap.createBitmap(width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888)
                    plane.buffer.rewind()
                    padded.copyPixelsFromBuffer(plane.buffer)
                    val bitmap = Bitmap.createBitmap(padded, 0, 0, width, height)
                    padded.recycle()

                    FileOutputStream(File(cacheDir, SCREENSHOT_NAME)).use {
                        bitmap.compress(Bitmap.CompressFormat.PNG, 90, it)
                    }
                    val bytes = ByteArrayOutputStream().use { output ->
                        bitmap.compress(Bitmap.CompressFormat.JPEG, 82, output)
                        output.toByteArray()
                    }
                    bitmap.recycle()
                    Thread {
                        analyzeScreenshot(bytes)
                        stopCapture()
                    }.start()
                } catch (error: Exception) {
                    android.util.Log.e("GamePilotCapture", "Screenshot processing failed", error)
                    sendAnalysisResult("Screenshot processing failed: " + error.message, null)
                    stopCapture()
                } finally {
                    image.close()
                }
            }, handler)

            display = projection?.createVirtualDisplay(
                "GAMEPILOT_SCREEN", width, height, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader?.surface, null, handler
            )
            // The activity launches Car Park 3D immediately after starting this service.
            // OnePlus/OxygenOS may briefly show a Game Engine / HyperBoost overlay after launch.
            // Wait longer so the captured frame is more likely to contain gameplay, not the launch banner.
            handler.postDelayed({ captureReady = true }, 12000)
        } catch (error: Exception) {
            android.util.Log.e("GamePilotCapture", "Screen capture failed", error)
            sendAnalysisResult("Screen capture failed: " + error.message, null)
            stopCapture()
        }
        return START_NOT_STICKY
    }

    private fun analyzeScreenshot(bytes: ByteArray) {
        var connection: HttpURLConnection? = null
        try {
            val body = JSONObject()
                .put("mimeType", "image/jpeg")
                .put("imageBase64", Base64.encodeToString(bytes, Base64.NO_WRAP))
                .toString()
            connection = (URL(API_BASE_URL + "/api/game/analyze").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 20000
                readTimeout = 45000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val stream = if (connection.responseCode in 200..299) connection.inputStream else connection.errorStream
            val json = JSONObject(stream.bufferedReader().use { it.readText() })
            if (!json.optBoolean("success")) {
                sendAnalysisResult(json.optString("message", "Analysis unavailable."), null)
                return
            }
            val confidence = json.optDouble("confidence", 0.0)
            val action = json.optJSONObject("action")
            val swipe = if (json.optBoolean("isGameScreen") && action?.optString("type") == "swipe" && confidence >= 0.65) {
                floatArrayOf(
                    action.getDouble("startX").toFloat(), action.getDouble("startY").toFloat(),
                    action.getDouble("endX").toFloat(), action.getDouble("endY").toFloat()
                )
            } else null
            val observation = json.optString("observation", "No observation.")
            val message = observation + " (confidence: " + (confidence * 100).toInt() + "%). " +
                if (swipe == null) "No safe move was suggested." else "A move is ready for your confirmation."
            sendAnalysisResult(message, swipe)
        } catch (error: Exception) {
            android.util.Log.e("GamePilotVision", "Analysis request failed", error)
            sendAnalysisResult("Could not reach GAMEPILOT vision API: " + error.message, null)
        } finally {
            connection?.disconnect()
        }
    }

    private fun sendAnalysisResult(message: String, swipe: FloatArray?) {
        val intent = Intent(ACTION_ANALYSIS_RESULT).setPackage(packageName)
            .putExtra(EXTRA_ANALYSIS_MESSAGE, message)
        if (swipe != null) {
            intent.putExtra(EXTRA_HAS_MOVE, true)
                .putExtra(EXTRA_START_X, swipe[0]).putExtra(EXTRA_START_Y, swipe[1])
                .putExtra(EXTRA_END_X, swipe[2]).putExtra(EXTRA_END_Y, swipe[3])
        }
        sendBroadcast(intent)
    }

    private fun startCaptureNotification() {
        val channelId = "gamepilot_capture"
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
            NotificationChannel(channelId, "GAMEPILOT screen capture", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = Notification.Builder(this, channelId)
            .setContentTitle("GAMEPILOT AI")
            .setContentText("Capturing one game frame with your permission")
            .setSmallIcon(android.R.drawable.ic_menu_camera).build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(72, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else startForeground(72, notification)
    }

    private fun stopCapture() {
        display?.release(); display = null
        reader?.close(); reader = null
        projection?.stop(); projection = null
        worker?.quitSafely(); worker = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanup() {
        display?.release(); display = null
        reader?.close(); reader = null
        projection = null
        worker?.quitSafely(); worker = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() { cleanup(); super.onDestroy() }

    companion object {
        const val EXTRA_RESULT_CODE = "capture_result_code"
        const val EXTRA_RESULT_DATA = "capture_result_data"
        const val SCREENSHOT_NAME = "gamepilot-latest-screen.png"
        const val ACTION_ANALYSIS_RESULT = "ai.gamepilot.companion.ANALYSIS_RESULT"
        const val EXTRA_ANALYSIS_MESSAGE = "analysis_message"
        const val EXTRA_HAS_MOVE = "has_move"
        const val EXTRA_START_X = "start_x"
        const val EXTRA_START_Y = "start_y"
        const val EXTRA_END_X = "end_x"
        const val EXTRA_END_Y = "end_y"
        private const val API_BASE_URL = "https://gamepilot-ai-api.onrender.com"
    }
}
