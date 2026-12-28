package app.nearlane.android

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import app.nearlane.core.VideoStart
import app.nearlane.core.VideoState
import kotlinx.coroutines.launch

/**
 * Asks whether the Mac may have the camera or the screen, then starts [VideoService]. Android allows both only from
 * something on screen, so this stays until the service runs.
 */
class VideoActivity : ComponentActivity() {
    private var confirming by mutableStateOf(false)

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) begin() else refuse(VideoState.NO_PERMISSION) }
    private val projection = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { answer ->
        val consent = answer.data
        if (answer.resultCode == Activity.RESULT_OK && consent != null) begin(consent) else refuse(VideoState.DECLINED)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val video = nearlane.video
        val asking = video.state.value as? PhoneVideo.State.Asking ?: return finish()
        setContent {
            if (confirming) NearlaneTheme(Appearance.saved(this)) {
                AlertDialog(
                    onDismissRequest = { refuse(VideoState.DECLINED) },
                    title = { Title("Use this phone as a camera?") },
                    text = { Text("${nearlane.link.state.value.trust.mac?.name ?: "Your Mac"} is asking. It sees what the camera sees until you stop it. There is no sound.") },
                    confirmButton = { Pill("Start Camera", { confirming = false; camera() }, kind = Kind.PRIMARY) },
                    dismissButton = { Pill("Not Now", { refuse(VideoState.DECLINED) }) },
                )
            }
        }
        // Closes once the service has taken over, or when the Mac no longer wants it.
        lifecycleScope.launch { video.state.collect { if (it !is PhoneVideo.State.Asking) finish() } }
        // After a rotation the question is already open.
        if (savedInstanceState != null) { confirming = savedInstanceState.getBoolean(CONFIRMING); return }
        when {
            // Android asks this one itself, every time.
            asking.source == VideoStart.SCREEN -> projection.launch(screenQuestion())
            asking.offered -> camera()
            else -> confirming = true
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(CONFIRMING, confirming)
    }

    /** Newer versions of Android would otherwise suggest sharing a single app. */
    private fun screenQuestion(): Intent = getSystemService(MediaProjectionManager::class.java).run {
        if (Build.VERSION.SDK_INT >= 34) createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay()) else createScreenCaptureIntent()
    }

    private fun camera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) begin()
        else permission.launch(Manifest.permission.CAMERA)
    }

    private fun begin(consent: Intent? = null) = VideoService.start(this, consent)

    private fun refuse(reason: String) { nearlane.video.refuse(reason); finish() }

    companion object {
        private const val CONFIRMING = "confirming"
        fun intent(context: Context): Intent = Intent(context, VideoActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
