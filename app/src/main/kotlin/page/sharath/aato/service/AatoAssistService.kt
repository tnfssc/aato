package page.sharath.aato.service

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import page.sharath.aato.AatoApp
import page.sharath.aato.ui.MainActivity
import page.sharath.aato.ui.SummonActivity

/**
 * Digital Assistant role registration so holding the Power button (or assistant swipe)
 * summons Aato's translucent bottom sheet directly over whatever app is open.
 */
class AatoAssistService : VoiceInteractionService()

class AatoAssistSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = AatoAssistSession(this)
}

class AatoAssistSession(context: Context) : VoiceInteractionSession(context) {
    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        if (AatoControlManager.isDeviceLocked(context)) {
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
        val a11y = AatoAccessibilityService.instance
        if (a11y != null) {
            a11y.overlay.openFloatingChatDrawer(targetChat, focusInput = true)
            hide()
            return
        }
        val intent = Intent(context, SummonActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        hide()
    }
}
