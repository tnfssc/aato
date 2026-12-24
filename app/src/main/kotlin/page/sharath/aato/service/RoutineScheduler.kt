package page.sharath.aato.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import page.sharath.aato.AatoApp
import page.sharath.aato.core.RoutineRule
import page.sharath.aato.core.TriggerType
import java.util.Calendar
import kotlin.math.abs

/**
 * Lightweight Doze-friendly scheduler for daily [TriggerType.DAILY_SCHEDULE] routines.
 * Uses `AlarmManager.setAndAllowWhileIdle` (zero exact-alarm permission required) and re-arms
 * itself automatically whenever routines change or after each trigger fires.
 */
object RoutineScheduler {
    const val ACTION_ROUTINE_TICK = "page.sharath.aato.ACTION_ROUTINE_TICK"
    const val EXTRA_ROUTINE_ID = "routine_id"
    private const val REQ_CODE_NEXT_ALARM = 5901

    fun sync(context: Context) {
        val appContext = context.applicationContext
        val am = appContext.getSystemService(AlarmManager::class.java) ?: return
        val scheduled = AatoApp.instance.routines.list().filter {
            it.enabled && it.triggerType == TriggerType.DAILY_SCHEDULE
        }
        if (scheduled.isEmpty()) {
            cancelAll(appContext)
            return
        }

        val nowMs = System.currentTimeMillis()
        var bestRule: RoutineRule? = null
        var bestTriggerMs = Long.MAX_VALUE
        for (rule in scheduled) {
            val nextMs = computeNextTriggerMs(rule.scheduleHour, rule.scheduleMinute, nowMs)
            if (nextMs < bestTriggerMs) {
                bestTriggerMs = nextMs
                bestRule = rule
            }
        }
        val target = bestRule ?: return
        val pi = buildPendingIntent(appContext, target.id)
        runCatching {
            am.cancel(pi)
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, bestTriggerMs, pi)
        }
    }

    fun cancelAll(context: Context) {
        val appContext = context.applicationContext
        val am = appContext.getSystemService(AlarmManager::class.java) ?: return
        runCatching { am.cancel(buildPendingIntent(appContext, "")) }
    }

    private fun buildPendingIntent(context: Context, routineId: String): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            REQ_CODE_NEXT_ALARM,
            Intent(context, RoutineAlarmReceiver::class.java)
                .setAction(ACTION_ROUTINE_TICK)
                .putExtra(EXTRA_ROUTINE_ID, routineId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun computeNextTriggerMs(hour: Int, minute: Int, nowMs: Long): Long {
        val cal = Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
            set(Calendar.MINUTE, minute.coerceIn(0, 59))
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        // Add 30s buffer so an alarm that just fired doesn't immediately re-trigger in the same minute
        if (cal.timeInMillis <= nowMs + 30_000L) {
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return cal.timeInMillis
    }
}

class RoutineAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != RoutineScheduler.ACTION_ROUTINE_TICK) return
        val app = AatoApp.instance
        val nowMs = System.currentTimeMillis()
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val nowHour = cal.get(Calendar.HOUR_OF_DAY)
        val nowMinute = cal.get(Calendar.MINUTE)

        val due = linkedMapOf<String, Pair<RoutineRule, String>>()
        for (pair in app.routines.dueScheduledRoutines(nowHour, nowMinute, nowMs)) {
            due[pair.first.id] = pair
        }

        // Account for Android Doze jitter (setAndAllowWhileIdle may wake a few minutes after target minute)
        val targetId = intent.getStringExtra(RoutineScheduler.EXTRA_ROUTINE_ID).orEmpty()
        if (targetId.isNotBlank() && !due.containsKey(targetId)) {
            val rule = app.routines.get(targetId)
            if (rule != null && rule.enabled && rule.triggerType == TriggerType.DAILY_SCHEDULE) {
                val nowTotalMin = nowHour * 60 + nowMinute
                val schedTotalMin = rule.scheduleHour * 60 + rule.scheduleMinute
                val delta = abs(nowTotalMin - schedTotalMin).let { minOf(it, 1440 - it) }
                if (delta <= 45) {
                    app.routines.dueScheduledRoutines(rule.scheduleHour, rule.scheduleMinute, nowMs)
                        .firstOrNull { it.first.id == rule.id }
                        ?.let { due[it.first.id] = it }
                }
            }
        }

        if (app.prefs.getApiKey().isNotBlank()) {
            for ((rule, prompt) in due.values) {
                app.routines.markTriggered(rule.id, nowMs)
                AatoAgentService.sendPrompt(
                    context = context.applicationContext,
                    prompt = prompt,
                    chatId = "routine_${rule.id}",
                    resumingFromBackground = true,
                )
            }
        }

        // Re-arm for the next scheduled routine
        RoutineScheduler.sync(context.applicationContext)
    }
}
