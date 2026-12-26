package page.sharath.aato.ui

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import page.sharath.aato.service.AatoControlManager

/**
 * Lightweight transparent activity launched directly via `PendingIntent.getActivity` from the
 * "Control paused" notification. Using a real Activity instead of a BroadcastReceiver avoids
 * Android 12–16's notification trampoline block so zero-ADB / zero-Shizuku users can re-enable
 * Aato Control in 1 tap from the notification shade.
 */
class ResumeControlActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
        if (!AatoControlManager.isDeviceLocked(this)) {
            AatoControlManager.resumeControl(this)
        }
        finish()
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
