package page.sharath.aato.driver

import android.Manifest
import android.app.NotificationManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.Telephony
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import page.sharath.aato.AatoApp
import page.sharath.aato.core.SurfaceDriver
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Opt-in read-only local Android data connectors (`data notifications|calendar|contacts|sms|device`).
 * Always respects user toggles, runtime permissions, and PolicyGuard redaction.
 */
class AndroidDataConnectors(private val context: Context) {
    private val app get() = AatoApp.instance

    fun query(source: String, args: List<String>): SurfaceDriver.DataQueryResult {
        val flags = parseFlags(args)
        return when (source.lowercase()) {
            "notifications", "notifs" -> queryNotifications(flags)
            "calendar", "cal" -> queryCalendar(flags)
            "contacts" -> queryContacts(flags)
            "sms" -> querySms(flags)
            "device" -> SurfaceDriver.DataQueryResult(getDeviceInfo() + "\n")
            else -> SurfaceDriver.DataQueryResult(
                stdout = "",
                stderr = "Unknown data source: $source (use notifications|calendar|contacts|sms|device)\n",
                exitCode = 1,
            )
        }
    }

    fun getDeviceInfo(): String {
        val batteryIntent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val bm = runCatching { context.getSystemService(BatteryManager::class.java) }.getOrNull()
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val batteryPct = when {
            level >= 0 && scale > 0 -> (level * 100) / scale
            else -> bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 } ?: -1
        }
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL ||
            (bm?.isCharging == true)

        val network = runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val active = cm?.activeNetwork
            val caps = active?.let { cm.getNetworkCapabilities(it) }
            when {
                caps == null -> "offline"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                else -> "online"
            }
        }.getOrDefault("unknown")

        val nm = runCatching { context.getSystemService(NotificationManager::class.java) }.getOrNull()
        val filter = runCatching {
            nm?.currentInterruptionFilter ?: NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        }.getOrDefault(NotificationManager.INTERRUPTION_FILTER_UNKNOWN)
        val dnd = filter != NotificationManager.INTERRUPTION_FILTER_ALL &&
            filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        val dndMode = when (filter) {
            NotificationManager.INTERRUPTION_FILTER_ALL -> "off"
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "priority"
            NotificationManager.INTERRUPTION_FILTER_NONE -> "total_silence"
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> "alarms_only"
            else -> "unknown"
        }

        val pm = runCatching { context.getSystemService(PowerManager::class.java) }.getOrNull()
        val powerSaver = pm?.isPowerSaveMode == true

        val am = runCatching { context.getSystemService(AudioManager::class.java) }.getOrNull()
        val mediaPct = am?.let {
            val max = it.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            (it.getStreamVolume(AudioManager.STREAM_MUSIC) * 100) / max
        } ?: -1
        val ringPct = am?.let {
            val max = it.getStreamMaxVolume(AudioManager.STREAM_RING).coerceAtLeast(1)
            (it.getStreamVolume(AudioManager.STREAM_RING) * 100) / max
        } ?: -1
        val ringerMode = when (am?.ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> "silent"
            AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
            AudioManager.RINGER_MODE_NORMAL -> "normal"
            else -> "unknown"
        }

        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        return JSONObject()
            .put("batteryPct", batteryPct)
            .put("charging", charging)
            .put("network", network)
            .put("dnd", dnd)
            .put("dndMode", dndMode)
            .put("powerSaver", powerSaver)
            .put("mediaVolumePct", mediaPct)
            .put("ringVolumePct", ringPct)
            .put("ringerMode", ringerMode)
            .put("locale", Locale.getDefault().toLanguageTag())
            .put("timezone", TimeZone.getDefault().id)
            .put("localTime", fmt.format(Date()))
            .toString(2)
    }

    private fun queryNotifications(flags: Map<String, String>): SurfaceDriver.DataQueryResult {
        if (!app.prefs.notificationsEnabled) {
            return SurfaceDriver.DataQueryResult("", "Notification Ledger is disabled in Settings.\n", 1)
        }
        val sinceMs = parseSinceMs(flags["since"])
        val limit = flags["limit"]?.toIntOrNull() ?: 60
        val records = app.ledger.query(
            sinceMs = sinceMs,
            appQuery = flags["app"],
            textQuery = flags["query"] ?: flags["pos"],
            limit = limit,
        )
        val notifGranted = page.sharath.aato.service.AatoControlManager.isNotificationAccessGranted(context)
        if (notifGranted && !page.sharath.aato.service.AatoNotificationListener.connected.value) {
            page.sharath.aato.service.AatoControlManager.syncNotificationListenerBinding(context)
        }
        if (records.isEmpty() && !page.sharath.aato.service.AatoNotificationListener.connected.value && !notifGranted) {
            return SurfaceDriver.DataQueryResult("[]\n(Note: Notification Listener is not enabled yet — enable Notifs in Aato Settings to capture incoming alerts.)\n")
        }
        return SurfaceDriver.DataQueryResult(app.ledger.formatJson(records) + "\n")
    }

    private fun queryCalendar(flags: Map<String, String>): SurfaceDriver.DataQueryResult {
        if (!app.prefs.calendarEnabled) {
            return SurfaceDriver.DataQueryResult("", "Calendar connector is disabled in Settings.\n", 1)
        }
        if (!hasPerm(Manifest.permission.READ_CALENDAR)) {
            return SurfaceDriver.DataQueryResult("", "READ_CALENDAR permission not granted. Enable Calendar in Aato Settings.\n", 1)
        }
        val days = flags["days"]?.toLongOrNull() ?: 14L
        val now = System.currentTimeMillis()
        val start = now - TimeUnit.DAYS.toMillis(days)
        val end = now + TimeUnit.DAYS.toMillis(days)
        val queryFilter = flags["query"] ?: flags["pos"]
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

        val arr = JSONArray()
        val projection = arrayOf(
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.DESCRIPTION,
            CalendarContract.Instances.STATUS,
        )
        val uriBuilder = CalendarContract.Instances.CONTENT_URI.buildUpon()
        ContentUris.appendId(uriBuilder, start)
        ContentUris.appendId(uriBuilder, end)
        context.contentResolver.query(
            uriBuilder.build(),
            projection,
            null,
            null,
            "${CalendarContract.Instances.BEGIN} ASC",
        )?.use { c ->
            while (c.moveToNext() && arr.length() < 80) {
                val status = c.getInt(5)
                if (status == CalendarContract.Events.STATUS_CANCELED) continue
                val title = c.getString(0).orEmpty()
                val dtStart = c.getLong(1)
                val dtEnd = c.getLong(2)
                val loc = c.getString(3).orEmpty()
                val desc = app.policy.redactSensitiveText(c.getString(4).orEmpty().take(240))
                if (!queryFilter.isNullOrBlank() &&
                    !title.contains(queryFilter, ignoreCase = true) &&
                    !loc.contains(queryFilter, ignoreCase = true) &&
                    !desc.contains(queryFilter, ignoreCase = true)
                ) continue
                arr.put(
                    JSONObject()
                        .put("title", title)
                        .put("start", fmt.format(Date(dtStart)))
                        .put("end", if (dtEnd > 0) fmt.format(Date(dtEnd)) else "")
                        .put("location", loc)
                        .put("description", desc)
                )
            }
        }
        return SurfaceDriver.DataQueryResult(arr.toString(2) + "\n")
    }

    private fun queryContacts(flags: Map<String, String>): SurfaceDriver.DataQueryResult {
        if (!app.prefs.contactsEnabled) {
            return SurfaceDriver.DataQueryResult("", "Contacts connector is disabled in Settings.\n", 1)
        }
        if (!hasPerm(Manifest.permission.READ_CONTACTS)) {
            return SurfaceDriver.DataQueryResult("", "READ_CONTACTS permission not granted.\n", 1)
        }
        val q = flags["query"] ?: flags["pos"] ?: ""
        val byName = LinkedHashMap<String, Pair<MutableList<String>, MutableList<String>>>()
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
            ),
            null,
            null,
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC",
        )?.use { c ->
            while (c.moveToNext() && byName.size < 80) {
                val name = c.getString(0).orEmpty().trim()
                val num = c.getString(1).orEmpty().trim()
                if (q.isNotBlank() && !name.contains(q, ignoreCase = true) && !num.contains(q)) continue
                val entry = byName.getOrPut(name) { mutableListOf<String>() to mutableListOf<String>() }
                if (num.isNotEmpty() && !entry.first.contains(num)) entry.first.add(num)
            }
        }
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Email.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Email.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Email.ADDRESS,
            ),
            null,
            null,
            "${ContactsContract.CommonDataKinds.Email.DISPLAY_NAME} ASC",
        )?.use { c ->
            while (c.moveToNext() && byName.size < 80) {
                val name = c.getString(0).orEmpty().trim()
                val email = c.getString(1).orEmpty().trim()
                if (q.isNotBlank() && !name.contains(q, ignoreCase = true) && !email.contains(q, ignoreCase = true)) continue
                val entry = byName.getOrPut(name) { mutableListOf<String>() to mutableListOf<String>() }
                if (email.isNotEmpty() && !entry.second.contains(email)) entry.second.add(email)
            }
        }
        val arr = JSONArray()
        for ((name, pair) in byName.entries.take(50)) {
            val o = JSONObject().put("name", name)
            if (pair.first.isNotEmpty()) o.put("phone", pair.first.joinToString(", "))
            if (pair.second.isNotEmpty()) o.put("email", pair.second.joinToString(", "))
            arr.put(o)
        }
        return SurfaceDriver.DataQueryResult(arr.toString(2) + "\n")
    }

    private fun querySms(flags: Map<String, String>): SurfaceDriver.DataQueryResult {
        if (!app.prefs.smsEnabled) {
            return SurfaceDriver.DataQueryResult("", "SMS connector is disabled in Settings.\n", 1)
        }
        if (!hasPerm(Manifest.permission.READ_SMS)) {
            return SurfaceDriver.DataQueryResult("", "READ_SMS permission not granted. Enable SMS in Aato Settings.\n", 1)
        }
        val limit = flags["limit"]?.toIntOrNull() ?: 40
        val sinceMs = parseSinceMs(flags["since"])
        val q = flags["query"] ?: flags["pos"]
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val arr = JSONArray()
        val sel = if (sinceMs != null) "${Telephony.Sms.DATE} >= ?" else null
        val selArgs = if (sinceMs != null) arrayOf(sinceMs.toString()) else null
        context.contentResolver.query(
            Telephony.Sms.Inbox.CONTENT_URI,
            arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
            sel,
            selArgs,
            "${Telephony.Sms.DATE} DESC",
        )?.use { c ->
            while (c.moveToNext() && arr.length() < limit) {
                val sender = c.getString(0).orEmpty()
                val body = app.policy.redactSensitiveText(c.getString(1).orEmpty())
                val date = c.getLong(2)
                if (!q.isNullOrBlank() &&
                    !sender.contains(q, ignoreCase = true) &&
                    !body.contains(q, ignoreCase = true)
                ) continue
                arr.put(
                    JSONObject()
                        .put("time", fmt.format(Date(date)))
                        .put("from", sender)
                        .put("body", body.take(400))
                )
            }
        }
        return SurfaceDriver.DataQueryResult(arr.toString(2) + "\n")
    }

    private fun hasPerm(perm: String): Boolean =
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED

    private fun parseFlags(args: List<String>): Map<String, String> {
        val map = mutableMapOf<String, String>()
        val pos = mutableListOf<String>()
        var i = 0
        while (i < args.size) {
            val a = args[i]
            if (a.startsWith("--") && i + 1 < args.size) {
                map[a.removePrefix("--")] = args[++i]
            } else {
                pos.add(a)
            }
            i++
        }
        if (pos.isNotEmpty()) map["pos"] = pos.joinToString(" ")
        return map
    }

    private fun parseSinceMs(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        val m = Regex("^(\\d+)([dhm])$", RegexOption.IGNORE_CASE).matchEntire(raw.trim()) ?: return null
        val n = m.groupValues[1].toLong()
        val unitMs = when (m.groupValues[2].lowercase()) {
            "d" -> TimeUnit.DAYS.toMillis(n)
            "h" -> TimeUnit.HOURS.toMillis(n)
            "m" -> TimeUnit.MINUTES.toMillis(n)
            else -> return null
        }
        return System.currentTimeMillis() - unitMs
    }
}
