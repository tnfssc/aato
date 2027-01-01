package page.sharath.aato.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import page.sharath.aato.AatoApp
import page.sharath.aato.data.StreamStore

/**
 * Handles Notification Shade actions without switching away from the user's current app:
 * - `ACTION_SHADE_ASK`: inline `RemoteInput` prompt from the persistent Shade Dock
 * - `ACTION_STEER`: inline `RemoteInput` mid-run steering from the Live Progress notification
 * - `ACTION_STOP`: immediately stops the active run
 * - `ACTION_CHOICE`: resumes a paused `ask` or `notify` card with a quick button tap
 * - `ACTION_INLINE_REPLY`: inline `RemoteInput` reply on any chat / automation notification
 */
class AatoActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_STOP = "page.sharath.aato.ACTION_STOP"
        const val ACTION_CHOICE = "page.sharath.aato.ACTION_CHOICE"
        const val ACTION_INLINE_REPLY = "page.sharath.aato.ACTION_INLINE_REPLY"
        const val ACTION_SHADE_ASK = "page.sharath.aato.ACTION_SHADE_ASK"
        const val ACTION_STEER = "page.sharath.aato.ACTION_STEER"
        const val EXTRA_CHOICE_TEXT = "choice_text"
        const val EXTRA_CHAT_ID = "chat_id"
        const val KEY_INLINE_REPLY = "key_inline_reply"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val chatId = intent?.getStringExtra(EXTRA_CHAT_ID)?.takeIf { it.isNotBlank() }
        when (intent?.action) {
            ACTION_STOP -> AatoAgentService.stopActiveRun(context)

            ACTION_SHADE_ASK -> {
                val prompt = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(KEY_INLINE_REPLY)
                    ?.toString()
                    ?.trim()
                    .orEmpty()
                if (prompt.isNotEmpty()) {
                    val targetChatId = chatId ?: AatoApp.instance.chats.activeChatId.value
                    // Clear RemoteInput spinner immediately by refreshing the dock before live takes over
                    AatoShadeController.hideForActiveRun(context)
                    AatoAgentService.sendPrompt(
                        context = context,
                        prompt = prompt,
                        chatId = targetChatId,
                        resumingFromBackground = true,
                    )
                } else {
                    AatoShadeController.sync(context)
                }
            }

            ACTION_STEER -> {
                val steerMsg = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(KEY_INLINE_REPLY)
                    ?.toString()
                    ?.trim()
                    .orEmpty()
                if (steerMsg.isNotEmpty()) {
                    val targetChatId = chatId
                        ?: AatoApp.instance.liveState.value.runningChatId
                        ?: AatoApp.instance.chats.activeChatId.value
                    AatoAgentService.sendPrompt(
                        context = context,
                        prompt = steerMsg,
                        chatId = targetChatId,
                        resumingFromBackground = true,
                    )
                }
            }

            ACTION_CHOICE -> {
                val choice = intent.getStringExtra(EXTRA_CHOICE_TEXT)?.trim().orEmpty()
                if (choice.isNotEmpty()) {
                    AatoAgentService.cancelChatNotification(context, chatId)
                    val isApprove = choice.contains("approve", ignoreCase = true) ||
                        choice.contains("confirm", ignoreCase = true) ||
                        choice.contains("continue", ignoreCase = true) ||
                        choice.contains("yes", ignoreCase = true)
                    val promptMsg = if (choice.equals("Continue", ignoreCase = true)) {
                        "Done — continue from the current screen."
                    } else {
                        choice
                    }
                    AatoAgentService.sendPrompt(
                        context = context,
                        prompt = promptMsg,
                        chatId = chatId,
                        approveNextAction = isApprove,
                        resumingFromBackground = true,
                    )
                }
            }

            ACTION_INLINE_REPLY -> {
                val reply = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(KEY_INLINE_REPLY)
                    ?.toString()
                    ?.trim()
                    .orEmpty()
                if (reply.isNotEmpty()) {
                    val targetChatId = chatId ?: AatoApp.instance.chats.activeChatId.value
                    AatoApp.instance.chats.resolveAllAsks(targetChatId)
                    AatoApp.instance.chats.append(
                        targetChatId,
                        StreamStore.Entry(
                            kind = StreamStore.Kind.USER,
                            body = reply,
                        ),
                    )
                    // Instantly re-post compact MessagingStyle with setOnlyAlertOnce(true) to clear RemoteInput spinner
                    AatoAgentService.repostInlineReplyFeedback(context, targetChatId)
                    AatoAgentService.sendPrompt(
                        context = context,
                        prompt = reply,
                        chatId = targetChatId,
                        approveNextAction = true,
                        resumingFromBackground = true,
                        alreadyAppended = true,
                    )
                }
            }
        }
    }
}
