package page.sharath.aato.service

import android.app.Notification
import android.app.RemoteInput
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import page.sharath.aato.AatoApp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Passively captures incoming notifications (including MessagingStyle multi-message alerts),
 * tracks live replyable notifications (`active_notifs` / `notif_reply`), feeds Aato's local
 * private NotificationLedger, and evaluates proactive notification-triggered routines.
 */
class AatoNotificationListener : NotificationListenerService() {
    data class ActiveNotif(
        val key: String,
        val pkg: String,
        val app: String,
        val title: String,
        val text: String,
        val postTime: Long,
        val replyAction: Notification.Action?,
        val replyInput: RemoteInput?,
    )

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        _connected.value = true
        activeMap.clear()
        // Seed currently active non-ongoing notifications without firing proactive routines on stale history
        runCatching {
            activeNotifications?.forEach { captureIfRelevant(it, triggerRoutines = false) }
        }
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        activeMap.clear()
        _connected.value = false
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        captureIfRelevant(sbn, triggerRoutines = true)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        activeMap.remove(sbn.key)
    }

    private fun captureIfRelevant(sbn: StatusBarNotification, triggerRoutines: Boolean) {
        val app = AatoApp.instance
        if (!app.prefs.notificationsEnabled) return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName || pkg == "android" || pkg == "com.android.systemui") return
        if (app.policy.isBlocked(pkg)) return

        val n = sbn.notification ?: return
        // Skip noisy ongoing/media/foreground/group-summary notifications so real alerts stay clean
        val skipFlags = Notification.FLAG_ONGOING_EVENT or
            Notification.FLAG_FOREGROUND_SERVICE or
            Notification.FLAG_GROUP_SUMMARY
        if ((n.flags and skipFlags) != 0) return

        val extras = n.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        val msgLines = extractMessagingLines(extras)
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty().trim()
        val plainText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty().trim()
        val text = msgLines.ifBlank { bigText.ifBlank { plainText } }
        if (title.isBlank() && text.isBlank()) return

        val appLabel = runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)

        val (replyAction, replyInput) = findReplyAction(n)
        activeMap[sbn.key] = ActiveNotif(
            key = sbn.key,
            pkg = pkg,
            app = appLabel,
            title = app.policy.redactSensitiveText(title),
            text = app.policy.redactSensitiveText(text).take(600),
            postTime = sbn.postTime,
            replyAction = replyAction,
            replyInput = replyInput,
        )

        app.ledger.record(pkg, appLabel, title, text, sbn.postTime)

        if (triggerRoutines && app.prefs.getApiKey().isNotBlank()) {
            val matches = runCatching {
                app.routines.matchNotification(pkg, appLabel, title, text, sbn.postTime)
            }.getOrDefault(emptyList())
            for ((rule, renderedPrompt) in matches) {
                app.routines.markTriggered(rule.id, sbn.postTime)
                AatoAgentService.sendPrompt(
                    context = applicationContext,
                    prompt = renderedPrompt,
                    chatId = "routine_${rule.id}",
                    resumingFromBackground = true,
                )
            }
        }
    }

    private fun extractMessagingLines(extras: Bundle): String {
        val rawMsgs = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                extras.getParcelableArray(Notification.EXTRA_MESSAGES, Parcelable::class.java)
            } else {
                @Suppress("DEPRECATION")
                extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            }
        }.getOrNull() ?: return ""
        val messages = runCatching {
            Notification.MessagingStyle.Message.getMessagesFromBundleArray(rawMsgs)
        }.getOrNull() ?: return ""
        if (messages.isEmpty()) return ""
        return messages.takeLast(8).mapNotNull { m ->
            val body = m.text?.toString()?.trim().orEmpty()
            if (body.isEmpty()) return@mapNotNull null
            val sender = m.senderPerson?.name?.toString()?.trim().orEmpty()
            if (sender.isNotEmpty()) "$sender: $body" else body
        }.joinToString("\n")
    }

    private fun findReplyAction(n: Notification): Pair<Notification.Action?, RemoteInput?> {
        val actions = n.actions ?: return null to null
        for (a in actions) {
            val ri = a.remoteInputs?.firstOrNull()
            if (ri != null && a.actionIntent != null) {
                return a to ri
            }
        }
        return null to null
    }

    companion object {
        @Volatile
        var instance: AatoNotificationListener? = null
            private set

        private val _connected = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = _connected.asStateFlow()

        private val activeMap = ConcurrentHashMap<String, ActiveNotif>()

        fun listActiveJson(): String {
            if (!connected.value && activeMap.isEmpty()) {
                return "[]"
            }
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
            val arr = JSONArray()
            val sorted = activeMap.values.sortedByDescending { it.postTime }.take(50)
            for (item in sorted) {
                arr.put(
                    JSONObject()
                        .put("key", item.key)
                        .put("time", fmt.format(Date(item.postTime)))
                        .put("app", item.app)
                        .put("pkg", item.pkg)
                        .put("title", item.title)
                        .put("text", item.text)
                        .put("canReply", item.replyAction != null && item.replyInput != null)
                )
            }
            return arr.toString(2)
        }

        fun replyToKey(key: String, text: String): String {
            val svc = instance
                ?: return "Error: Notification Listener is not enabled. Enable Notifs in Aato Settings."
            val trimmedText = text.trim()
            if (trimmedText.isEmpty()) return "Error: reply text cannot be empty."
            val notif = activeMap[key]
                ?: activeMap.values.firstOrNull { it.key.endsWith(key) || it.pkg == key }
                ?: return "Error: active notification not found for key '$key' (run `data active_notifs` to see live keys)"
            val action = notif.replyAction
            val input = notif.replyInput
            val pendingIntent = action?.actionIntent
            if (action == null || input == null || pendingIntent == null) {
                return "Error: notification from ${notif.app} does not support inline reply."
            }
            return runCatching {
                val results = Bundle().apply {
                    putCharSequence(input.resultKey, trimmedText)
                }
                val fillIn = Intent()
                RemoteInput.addResultsToIntent(arrayOf(input), fillIn, results)
                pendingIntent.send(svc.applicationContext, 0, fillIn)
                "Replied to ${notif.app} (${notif.title.ifBlank { notif.pkg }})"
            }.getOrElse { t ->
                "Failed to reply to ${notif.app}: ${t.message ?: t.javaClass.simpleName}"
            }
        }
    }
}
