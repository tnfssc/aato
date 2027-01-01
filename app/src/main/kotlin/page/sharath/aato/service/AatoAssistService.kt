package page.sharath.aato.service

import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.util.Log
import android.view.View
import page.sharath.aato.AatoApp
import page.sharath.aato.ui.MainActivity
import page.sharath.aato.ui.SummonActivity

/**
 * Digital Assistant role registration so holding the Power button (or assistant corner swipe)
 * summons aato directly over whatever app is open.
 */
class AatoAssistService : VoiceInteractionService() {
    companion object {
        private const val TAG = "AatoAssistService"

        fun isDefaultAssistant(ctx: Context): Boolean {
            val rm = ctx.getSystemService(RoleManager::class.java)
            val heldByRole = runCatching {
                rm?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true
            }.getOrDefault(false)
            if (heldByRole) return true
            val secureAssistant = runCatching {
                Settings.Secure.getString(ctx.contentResolver, "assistant")
            }.getOrNull().orEmpty()
            return secureAssistant.startsWith("${ctx.packageName}/")
        }

        fun buildRequestAssistantIntent(ctx: Context): Intent {
            val rm = ctx.getSystemService(RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT) && !rm.isRoleHeld(RoleManager.ROLE_ASSISTANT)) {
                return rm.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT)
            }
            return Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)
        }
    }

    override fun onReady() {
        super.onReady()
        Log.d(TAG, "AatoAssistService ready")
    }
}

class AatoAssistSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = AatoAssistSession(this)
}

/**
 * Minimal RecognitionService companion required by Android's `AssistantRoleBehavior` and
 * `VoiceInteractionManagerService` so aato qualifies as a full Digital Assistant role holder
 * triggered by holding the Power button.
 */
class AatoRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        runCatching { listener?.error(SpeechRecognizer.ERROR_RECOGNIZER_BUSY) }
    }

    override fun onCancel(listener: Callback?) = Unit

    override fun onStopListening(listener: Callback?) {
        runCatching { listener?.endOfSpeech() }
    }
}

class AatoAssistSession(context: Context) : VoiceInteractionSession(context) {
    override fun onCreateContentView(): View = View(context)

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        if (AatoControlManager.isDeviceLocked(context)) {
            Log.d("AatoAssistSession", "Blocked on lockscreen")
            hide()
            return
        }
        val targetChat = AatoApp.instance.chats.chats.value.firstOrNull { it.pendingAsk }?.id
            ?: AatoApp.instance.chats.activeChatId.value
        if (MainActivity.isForeground) {
            AatoApp.instance.chats.selectChat(targetChat)
            hide()
            return
        }

        if (AatoApp.instance.prefs.powerButtonSkydiveVoice && AatoLiveVoiceService.startLive(context)) {
            hide()
            return
        }

        val intent = Intent(context, SummonActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(SummonActivity.EXTRA_START_VOICE, AatoApp.instance.prefs.powerButtonSkydiveVoice)
        }
        // Android 15/16 requires startAssistantActivity() from VoiceInteractionSession to avoid BAL blocks
        val launched = runCatching {
            startAssistantActivity(intent)
            true
        }.onFailure { err ->
            Log.w("AatoAssistSession", "startAssistantActivity failed, falling back", err)
        }.getOrDefault(false)
        if (!launched) {
            runCatching { context.startActivity(intent) }
                .onFailure { Log.e("AatoAssistSession", "Fallback startActivity failed", it) }
        }
        hide()
    }
}
