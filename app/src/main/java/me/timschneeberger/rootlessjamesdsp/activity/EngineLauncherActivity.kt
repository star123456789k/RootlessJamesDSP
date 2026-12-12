package me.timschneeberger.rootlessjamesdsp.activity

import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.getSystemService
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.service.RootAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.service.RootlessAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.utils.ActiveProfileManager
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.RoutingObserver
import me.timschneeberger.rootlessjamesdsp.utils.SdkCheck
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.isRoot
import me.timschneeberger.rootlessjamesdsp.utils.sdkAbove
import org.koin.android.ext.android.inject
import timber.log.Timber

/**
 * Helper activity to launch the rootless foreground service
 * from the TileService or resume capture when an active profile connects
 */
class EngineLauncherActivity : BaseActivity() {
    private lateinit var capturePermissionLauncher: ActivityResultLauncher<Intent>
    private val routingObserver: RoutingObserver by inject()
    private val activeProfileManager: ActiveProfileManager by inject()

    override val disableAppTheme: Boolean = true
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }

        if (isRoot()) {
            // Root
            RootAudioProcessorService.startServiceEnhanced(this)
            finishSilently()
            return
        }

        sdkAbove(Build.VERSION_CODES.Q) {
            val directMode = prefsApp.get<String>(R.string.key_processing_mode).toIntOrNull() == 2
            val privilegedLoopback = prefsApp.get<Boolean>(R.string.key_privileged_loopback)
            val forceCaptureRequest = intent.getBooleanExtra(EXTRA_FORCE_CAPTURE_REQUEST, false)
            val currentDevice = routingObserver.refreshCurrentDevice()
            val shouldCaptureNow = activeProfileManager.shouldBeActiveForDevice(currentDevice)

            if (directMode || privilegedLoopback || (!forceCaptureRequest && !shouldCaptureNow)) {
                RootlessAudioProcessorService.start(this, null)
                finishSilently()
                return
            }

            // If projection token available, start immediately
            // Note: Android >=14 doesn't allow token reuse
            if(app.mediaProjectionStartIntent != null && !SdkCheck.isUpsideDownCake) {
                Timber.d("Reusing old projection token to start service")
                RootlessAudioProcessorService.start(this, app.mediaProjectionStartIntent)
                finishSilently()
                return
            }

            setFinishOnTouchOutside(false)

            capturePermissionLauncher = registerForActivityResult(
                ActivityResultContracts.StartActivityForResult()
            ) { result ->
                if (result.resultCode == RESULT_OK) {
                    app.mediaProjectionStartIntent = result.data
                    Timber.d("Using new projection token to start service")

                    RootlessAudioProcessorService.start(this, result.data)
                } else {
                    Timber.w("Screen capture permission denied or cancelled")
                    sendLocalBroadcast(Intent(Constants.ACTION_CAPTURE_PERMISSION_DENIED))
                }
                finishSilently()
            }

            try {
                // Force full default-display capture on Android 14+ so the consent dialog
                // cannot default to "Single app" mode and starve AudioPlaybackCapture.
                val projectionManager = getSystemService<MediaProjectionManager>()
                val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    projectionManager?.createScreenCaptureIntent(
                        MediaProjectionConfig.createConfigForDefaultDisplay()
                    )
                } else {
                    projectionManager?.createScreenCaptureIntent()
                }
                if (captureIntent != null) {
                    capturePermissionLauncher.launch(captureIntent)
                } else {
                    sendLocalBroadcast(Intent(Constants.ACTION_CAPTURE_PERMISSION_DENIED))
                    finishSilently()
                }
            } catch (ex: Exception) {
                Timber.e(ex, "Failed to launch screen capture intent")
                sendLocalBroadcast(Intent(Constants.ACTION_CAPTURE_PERMISSION_DENIED))
                finishSilently()
            }
        }
    }

    private fun finishSilently() {
        finishAndRemoveTask()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        const val EXTRA_FORCE_CAPTURE_REQUEST = "force_capture_request"
    }
}