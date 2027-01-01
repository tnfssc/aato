package page.sharath.aato.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import page.sharath.aato.AatoApp
import page.sharath.aato.R
import page.sharath.aato.ui.MainActivity
import page.sharath.aato.ui.SummonActivity

/**
 * Persistent, silent Notification Shade Command Center.
 *
 * Replaces all floating Accessibility / `SYSTEM_ALERT_WINDOW` overlays with a clean, zero-clutter
 * ongoing shade dock:
 * - Idle + Shizuku ready: `Ask` (inline `RemoteInput`), `Voice` (translucent voice sheet), `New`
 * - Idle + Shizuku stopped: `Open Shizuku` + `Open aato`
 * - Active run: automatically steps aside while `AatoAgentService`'s Promoted Live Update takes over
 *   (with inline `Steer` + `Stop`) so the shade never shows duplicate aato notifications.
 */
object AatoShadeController {
    const val CHANNEL_SHADE_DOCK = "aato_shade_dock_v2"
    private const val LEGACY_CHANNEL_SHADE_DOCK = "aato_shade_dock_v1"
    const val NOTIF_SHADE_DOCK_ID = 4100

    private const val REQ_OPEN_APP = 41001
    private const val REQ_SHADE_ASK = 41002
    private const val REQ_SHADE_VOICE = 41003
    private const val REQ_SHADE_NEW = 41004
    private const val REQ_OPEN_SHIZUKU = 41005

    fun ensureChannel(nm: NotificationManager) {
        runCatching { nm.deleteNotificationChannel(LEGACY_CHANNEL_SHADE_DOCK) }
        // IMPORTANCE_DEFAULT with null sound & no vibration keeps the dock expanded (so Ask / Voice / New
        // are visible immediately on a single shade pull-down) while staying 100% silent with zero heads-up.
        val channel = NotificationChannel(
            CHANNEL_SHADE_DOCK,
            "Quick shade dock",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "Silent persistent dock in your notification shade for Ask, Voice, and New chat."
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(channel)
    }

    fun hideForActiveRun(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.cancel(NOTIF_SHADE_DOCK_ID) }
    }

    fun cancel(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.cancel(NOTIF_SHADE_DOCK_ID) }
    }

    fun sync(ctx: Context) {
        val appCtx = ctx.applicationContext
        val app = AatoApp.instance
        val nm = appCtx.getSystemService(NotificationManager::class.java) ?: return

        if (!app.prefs.shadeDockEnabled || app.liveState.value.running || AatoLiveVoiceService.isActive) {
            runCatching { nm.cancel(NOTIF_SHADE_DOCK_ID) }
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(appCtx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        ensureChannel(nm)

        val shizukuReady = ShizukuControlClient.isReady()
        val hasPendingAsk = app.chats.chats.value.any { it.pendingAsk }
        val activeChatId = app.chats.activeChatId.value

        val openAppPi = PendingIntent.getActivity(
            appCtx,
            REQ_OPEN_APP,
            Intent(appCtx, MainActivity::class.java)
                .putExtra(AatoAgentService.EXTRA_CHAT_ID, activeChatId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val builder = NotificationCompat.Builder(appCtx, CHANNEL_SHADE_DOCK)
            .setSmallIcon(R.drawable.ic_aato_notification)
            .setColor(if (shizukuReady) 0xFF34D399.toInt() else 0xFFFBBF24.toInt())
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(openAppPi)

        if (shizukuReady) {
            val title = if (hasPendingAsk) "Waiting on you" else "Ready"
            val subtitle = if (hasPendingAsk) {
                "Tap to answer or ask something new"
            } else {
                "Ask or speak from any app"
            }
            builder
                .setContentTitle(title)
                .setContentText(subtitle)

            val remoteInput = RemoteInput.Builder(AatoActionReceiver.KEY_INLINE_REPLY)
                .setLabel("Ask aato…")
                .build()
            val askPi = PendingIntent.getBroadcast(
                appCtx,
                REQ_SHADE_ASK,
                Intent(appCtx, AatoActionReceiver::class.java)
                    .setAction(AatoActionReceiver.ACTION_SHADE_ASK)
                    .putExtra(AatoActionReceiver.EXTRA_CHAT_ID, activeChatId),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(
                NotificationCompat.Action.Builder(0, "Ask", askPi)
                    .addRemoteInput(remoteInput)
                    .setAllowGeneratedReplies(false)
                    .build(),
            )

            val hasMic = ContextCompat.checkSelfPermission(
                appCtx,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED
            val voicePi = if (hasMic) {
                PendingIntent.getForegroundService(
                    appCtx,
                    REQ_SHADE_VOICE,
                    Intent(appCtx, AatoLiveVoiceService::class.java)
                        .setAction(AatoLiveVoiceService.ACTION_START),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            } else {
                PendingIntent.getActivity(
                    appCtx,
                    REQ_SHADE_VOICE,
                    Intent(appCtx, SummonActivity::class.java)
                        .putExtra(SummonActivity.EXTRA_START_VOICE, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            }
            builder.addAction(0, "Live", voicePi)

            val newChatPi = PendingIntent.getActivity(
                appCtx,
                REQ_SHADE_NEW,
                Intent(appCtx, MainActivity::class.java)
                    .setAction(MainActivity.ACTION_SHORTCUT_NEW_CHAT)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(0, "New", newChatPi)
        } else {
            val installed = ShizukuGrantHelper.status(appCtx) != ShizukuGrantHelper.Status.NOT_INSTALLED
            builder
                .setContentTitle(if (installed) "Start Shizuku" else "Setup Shizuku")
                .setContentText(
                    if (installed) {
                        "Open Shizuku and tap Start to control apps"
                    } else {
                        "Install Shizuku to run zero-accessibility control"
                    },
                )

            val shizukuIntent = if (installed) {
                appCtx.packageManager.getLaunchIntentForPackage(ShizukuGrantHelper.SHIZUKU_PKG)
                    ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            } else {
                null
            }
            if (shizukuIntent != null) {
                val shizukuPi = PendingIntent.getActivity(
                    appCtx,
                    REQ_OPEN_SHIZUKU,
                    shizukuIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                builder.addAction(0, "Open Shizuku", shizukuPi)
            }
            builder.addAction(0, "Open aato", openAppPi)
        }

        runCatching { nm.notify(NOTIF_SHADE_DOCK_ID, builder.build()) }
    }
}
