package ai.gamepilot.companion

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle

/**
 * Transparent host for Android's screen-capture consent dialog.
 * It lets Auto Play restart capture without foregrounding the app's launcher UI
 * or replacing the game that the user is currently viewing.
 */
class CapturePermissionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawableResource(android.R.color.transparent)
        window.setDimAmount(0f)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CAPTURE)
        overridePendingTransition(0, 0)
    }

    @Deprecated("Deprecated by Android; retained for broad device compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CAPTURE && resultCode == RESULT_OK && data != null) {
            val trainingMode = intent.getBooleanExtra(EXTRA_TRAINING_MODE, false)
            val serviceIntent = if (trainingMode) {
                Intent(this, TrainingRecorderService::class.java).apply {
                    putExtra(TrainingRecorderService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(TrainingRecorderService.EXTRA_RESULT_DATA, data)
                }
            } else {
                Intent(this, ScreenCaptureService::class.java).apply {
                    putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, data)
                    putExtra(ScreenCaptureService.EXTRA_AUTONOMOUS, intent.getBooleanExtra(EXTRA_AUTONOMOUS, true))
                    putExtra(ScreenCaptureService.EXTRA_TARGET_WORDS_ONLY, intent.getBooleanExtra(ScreenCaptureService.EXTRA_TARGET_WORDS_ONLY, false))
                    putExtra(ScreenCaptureService.EXTRA_PUZZLE_GRID_ONLY, intent.getBooleanExtra(ScreenCaptureService.EXTRA_PUZZLE_GRID_ONLY, false))
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
            else startService(serviceIntent)
        }
        finish()
        overridePendingTransition(0, 0)
    }

    companion object {
        const val EXTRA_TRAINING_MODE = "training_mode"
        const val EXTRA_AUTONOMOUS = "autonomous_mode"
        private const val REQUEST_CAPTURE = 5103
    }
}
