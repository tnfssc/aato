package page.sharath.aato.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Contract for executing shell commands inside Aato's sandbox rooted at `/memory`.
 */
interface SandboxExecutor {
    data class ExecResult(
        val stdout: String,
        val stderr: String = "",
        val exitCode: Int = 0,
        val screenshot: SurfaceDriver.ScreenshotData? = null,
    )

    fun exec(command: String): ExecResult
    fun cancelActive() {}
}

/**
 * Shared command dispatcher for `phone ...` and `data ...` CLI subcommands.
 * Called directly by both pure-JVM tests and Android's local IPC shell shims.
 */
object PhoneCli {
    fun dispatchPhone(driver: SurfaceDriver, args: List<String>): SandboxExecutor.ExecResult {
        if (args.isEmpty()) {
            return SandboxExecutor.ExecResult(
                stdout = "",
                stderr = "Usage: phone <state|snap|find|screenshot|tap|longpress|click|tap_text|type|swipe|scroll|scroll_to|key|open|openurl|intent|settings|clipboard|notif_reply|apps|wait>\n",
                exitCode = 1,
            )
        }
        val sub = args[0]
        val rest = args.drop(1)
        val flags = mutableMapOf<String, String>()
        val pos = mutableListOf<String>()
        var i = 0
        while (i < rest.size) {
            val a = rest[i]
            when (a) {
                "--all", "--clear", "--submit", "--long", "--snap", "--exact", "--scroll" ->
                    flags[a.removePrefix("--")] = "true"
                "--text", "--app", "--ms", "--width", "--quality", "--dir", "--max", "--pkg" -> {
                    if (i + 1 < rest.size) {
                        flags[a.removePrefix("--")] = rest[++i]
                    }
                }
                else -> pos.add(a)
            }
            i++
        }

        val wantSnap = flags["snap"] == "true"
        fun withOptionalSnap(res: SandboxExecutor.ExecResult): SandboxExecutor.ExecResult {
            if (!wantSnap || res.exitCode != 0) return res
            driver.waitFor(ms = 320L)
            val snapText = driver.snapshot(includeAll = false).toCompactText()
            val merged = buildString {
                val base = res.stdout.trimEnd()
                if (base.isNotEmpty()) {
                    append(base)
                    append("\n\n")
                }
                append(snapText)
                append('\n')
            }
            return res.copy(stdout = merged)
        }

        return try {
            when (sub) {
                "state" -> {
                    val st = driver.getState()
                    val j = JSONObject()
                        .put("package", st.packageName)
                        .put("activity", st.activityName)
                        .put("app", st.appLabel)
                        .put("displayId", st.displayId)
                        .put("screen", "${st.width}x${st.height}")
                        .put("imeVisible", st.imeVisible)
                    SandboxExecutor.ExecResult(j.toString(2) + "\n")
                }
                "snap" -> {
                    val snap = driver.snapshot(includeAll = flags["all"] == "true")
                    SandboxExecutor.ExecResult(snap.toCompactText() + "\n")
                }
                "find" -> {
                    val query = pos.joinToString(" ").trim()
                    if (query.isEmpty()) {
                        SandboxExecutor.ExecResult("", "Usage: phone find <query...>\n", 1)
                    } else {
                        val snap = driver.snapshot(includeAll = flags["all"] == "true")
                        if (snap.blockedByPolicy) {
                            SandboxExecutor.ExecResult(snap.toCompactText() + "\n")
                        } else {
                            val sw = snap.state.width.coerceAtLeast(1)
                            val sh = snap.state.height.coerceAtLeast(1)
                            val matches = snap.elements.filter { e ->
                                e.text.contains(query, ignoreCase = true) ||
                                    e.contentDesc.contains(query, ignoreCase = true) ||
                                    e.viewId.contains(query, ignoreCase = true)
                            }
                            if (matches.isEmpty()) {
                                SandboxExecutor.ExecResult("(no matching elements for \"$query\")\n")
                            } else {
                                val out = matches.joinToString("\n") { e ->
                                    val flagsStr = buildString {
                                        if (e.clickable) append('C')
                                        if (e.editable) append('E')
                                        if (e.scrollable) append('S')
                                        if (e.checkable) append(if (e.checked) "K+" else "K-")
                                        if (e.password) append('P')
                                        if (e.sensitive) append('!')
                                    }
                                    val shortCls = e.className.substringAfterLast('.')
                                    val label = when {
                                        e.text.isNotBlank() && e.contentDesc.isNotBlank() &&
                                            !e.contentDesc.equals(e.text, ignoreCase = true) &&
                                            !e.text.contains(e.contentDesc, ignoreCase = true) -> "${e.text} (${e.contentDesc})"
                                        e.text.isNotBlank() -> e.text
                                        e.contentDesc.isNotBlank() -> e.contentDesc
                                        else -> ""
                                    }.replace('\n', ' ').take(140)
                                    val nx = (e.bounds.centerX * 1000) / sw
                                    val ny = (e.bounds.centerY * 1000) / sh
                                    val idShort = e.viewId.substringAfterLast('/')
                                    val idSuffix = if (idShort.isNotBlank()) " #$idShort" else ""
                                    "${e.ref} [$shortCls:$flagsStr] \"$label\" @($nx,$ny)$idSuffix"
                                }
                                SandboxExecutor.ExecResult(out + "\n")
                            }
                        }
                    }
                }
                "screenshot" -> {
                    val maxW = flags["width"]?.toIntOrNull() ?: 540
                    val q = flags["quality"]?.toIntOrNull() ?: 75
                    val shot = driver.screenshot(maxW, q)
                    if (!shot.error.isNullOrBlank()) {
                        SandboxExecutor.ExecResult(
                            stdout = "",
                            stderr = "Screenshot unavailable: ${shot.error}. Wait briefly and retry `phone screenshot`, or use `phone snap`.\n",
                            exitCode = 1,
                            screenshot = null,
                        )
                    } else if (shot.isFlagSecureBlack) {
                        SandboxExecutor.ExecResult(
                            stdout = "[FLAG_SECURE] ${shot.notice ?: "Screen pixels are hidden by the app's security policy. Rely on `phone snap`, `data` connectors, or call `ask` to hand control to the user."}\n",
                            screenshot = null,
                        )
                    } else {
                        val loc = shot.savedPath?.let { ", saved to $it" } ?: ""
                        SandboxExecutor.ExecResult(
                            stdout = "Screenshot captured (${shot.width}x${shot.height}$loc). Image attached below.\n",
                            screenshot = shot,
                        )
                    }
                }
                "tap", "longpress" -> {
                    val isLong = sub == "longpress" || flags["long"] == "true"
                    val res = when {
                        pos.size == 1 && pos[0].startsWith("@") ->
                            SandboxExecutor.ExecResult(driver.tapRef(pos[0], isLong) + "\n")
                        pos.size >= 2 -> {
                            val x = pos[0].toDoubleOrNull()?.toInt()
                            val y = pos[1].toDoubleOrNull()?.toInt()
                            if (x != null && y != null) {
                                SandboxExecutor.ExecResult(driver.tapPoint(x, y, isLong) + "\n")
                            } else {
                                SandboxExecutor.ExecResult("", "Usage: phone tap <@ref | x y> [--snap]\n", 1)
                            }
                        }
                        else -> SandboxExecutor.ExecResult("", "Usage: phone tap <@ref | x y> [--snap]\n", 1)
                    }
                    withOptionalSnap(res)
                }
                "click" -> {
                    val ref = pos.firstOrNull()?.takeIf { it.startsWith("@") }
                        ?: return SandboxExecutor.ExecResult("", "Usage: phone click <@ref> [--snap]\n", 1)
                    withOptionalSnap(SandboxExecutor.ExecResult(driver.clickRef(ref) + "\n"))
                }
                "tap_text" -> {
                    val query = pos.joinToString(" ").trim()
                    if (query.isEmpty()) {
                        SandboxExecutor.ExecResult("", "Usage: phone tap_text <query...> [--exact] [--scroll] [--snap]\n", 1)
                    } else {
                        val out = driver.tapText(
                            query = query,
                            exact = flags["exact"] == "true",
                            scroll = flags["scroll"] == "true",
                        )
                        withOptionalSnap(SandboxExecutor.ExecResult(out + "\n"))
                    }
                }
                "scroll_to" -> {
                    val query = pos.joinToString(" ").trim()
                    if (query.isEmpty()) {
                        SandboxExecutor.ExecResult("", "Usage: phone scroll_to <query...> [--dir up|down] [--max 5] [--snap]\n", 1)
                    } else {
                        val dir = flags["dir"]?.lowercase(Locale.ROOT)?.takeIf { it in setOf("up", "down", "left", "right") } ?: "up"
                        val maxSwipes = flags["max"]?.toIntOrNull()?.coerceIn(1, 20) ?: 5
                        val out = driver.scrollToText(query = query, direction = dir, maxSwipes = maxSwipes)
                        withOptionalSnap(SandboxExecutor.ExecResult(out + "\n"))
                    }
                }
                "type" -> {
                    val res = if (pos.isEmpty()) {
                        SandboxExecutor.ExecResult("", "Usage: phone type <@ref|@focused> <text...> [--clear] [--submit] [--snap]\n", 1)
                    } else {
                        val hasExplicitRef = pos[0].startsWith("@")
                        val ref = if (hasExplicitRef) pos[0] else "@focused"
                        val text = (if (hasExplicitRef) pos.drop(1) else pos).joinToString(" ")
                        if (text.isEmpty()) {
                            SandboxExecutor.ExecResult("", "Usage: phone type <@ref|@focused> <text...> [--clear] [--submit] [--snap]\n", 1)
                        } else {
                            val out = driver.typeInto(
                                ref = ref,
                                text = text,
                                clear = flags["clear"] == "true",
                                submit = flags["submit"] == "true",
                            )
                            SandboxExecutor.ExecResult(out + "\n")
                        }
                    }
                    withOptionalSnap(res)
                }
                "swipe", "scroll" -> {
                    val res = if (pos.size >= 4 && pos[0].toIntOrNull() != null) {
                        val x1 = pos[0].toInt()
                        val y1 = pos[1].toInt()
                        val x2 = pos[2].toInt()
                        val y2 = pos[3].toInt()
                        val dur = pos.getOrNull(4)?.toLongOrNull() ?: 420L
                        SandboxExecutor.ExecResult(driver.swipeCoords(x1, y1, x2, y2, dur) + "\n")
                    } else {
                        val rawDir = pos.getOrNull(0) ?: "up"
                        // `phone scroll down` (view content below) == `phone swipe up` (drag finger upward)
                        val dir = if (sub == "scroll") {
                            when (rawDir.lowercase(Locale.ROOT)) {
                                "down" -> "up"
                                "up" -> "down"
                                "right" -> "left"
                                "left" -> "right"
                                else -> rawDir
                            }
                        } else {
                            rawDir
                        }
                        val dur = pos.getOrNull(1)?.toLongOrNull() ?: 420L
                        SandboxExecutor.ExecResult(driver.swipe(dir, 0.55f, dur) + "\n")
                    }
                    withOptionalSnap(res)
                }
                "key" -> {
                    val key = pos.getOrNull(0)
                        ?: return SandboxExecutor.ExecResult("", "Usage: phone key <back|home|recents|notifications|enter> [--snap]\n", 1)
                    withOptionalSnap(SandboxExecutor.ExecResult(driver.pressKey(key) + "\n"))
                }
                "open" -> {
                    val target = pos.joinToString(" ")
                    val res = if (target.isBlank()) {
                        SandboxExecutor.ExecResult("", "Usage: phone open <app name or package> [--snap]\n", 1)
                    } else if (target.startsWith("http://") || target.startsWith("https://")) {
                        SandboxExecutor.ExecResult(driver.openUrl(target) + "\n")
                    } else {
                        SandboxExecutor.ExecResult(driver.openApp(target) + "\n")
                    }
                    withOptionalSnap(res)
                }
                "openurl" -> {
                    val url = pos.firstOrNull()
                        ?: return SandboxExecutor.ExecResult("", "Usage: phone openurl <url>\n", 1)
                    SandboxExecutor.ExecResult(driver.openUrl(url) + "\n")
                }
                "settings" -> {
                    val panel = pos.firstOrNull()?.lowercase(Locale.ROOT)
                        ?: return SandboxExecutor.ExecResult(
                            "",
                            "Usage: phone settings <wifi|bt|battery|location|display|app|notif|sound|accessibility>\n",
                            1,
                        )
                    SandboxExecutor.ExecResult(driver.openSettingsPanel(panel) + "\n")
                }
                "intent" -> {
                    val uri = pos.firstOrNull()
                        ?: return SandboxExecutor.ExecResult("", "Usage: phone intent <uri> [--pkg <pkg>]\n", 1)
                    SandboxExecutor.ExecResult(driver.openIntent(uri, packageName = flags["pkg"]) + "\n")
                }
                "clipboard" -> {
                    val action = pos.firstOrNull()?.lowercase(Locale.ROOT) ?: "get"
                    when (action) {
                        "get" -> {
                            val clip = driver.readClipboard()
                            SandboxExecutor.ExecResult(if (clip.isEmpty()) "(clipboard empty)\n" else "$clip\n")
                        }
                        "set" -> {
                            val text = pos.drop(1).joinToString(" ")
                            if (text.isEmpty()) {
                                SandboxExecutor.ExecResult("", "Usage: phone clipboard set <text...>\n", 1)
                            } else {
                                SandboxExecutor.ExecResult(driver.writeClipboard(text) + "\n")
                            }
                        }
                        else -> SandboxExecutor.ExecResult("", "Usage: phone clipboard [get | set <text...>]\n", 1)
                    }
                }
                "notif_reply" -> {
                    if (pos.size < 2) {
                        SandboxExecutor.ExecResult("", "Usage: phone notif_reply <key> <text...>\n", 1)
                    } else {
                        val key = pos[0]
                        val text = pos.drop(1).joinToString(" ")
                        SandboxExecutor.ExecResult(driver.replyNotification(key, text) + "\n")
                    }
                }
                "apps" -> {
                    val q = pos.joinToString(" ").ifBlank { null }
                    val apps = driver.listApps(q)
                    val out = apps.joinToString("\n") { "${it.label} (${it.packageName})" }
                    SandboxExecutor.ExecResult((if (out.isBlank()) "(no matching apps)" else out) + "\n")
                }
                "wait" -> {
                    val ms = pos.firstOrNull()?.toLongOrNull() ?: flags["ms"]?.toLongOrNull()
                    val out = driver.waitFor(ms = ms, text = flags["text"], packageName = flags["app"])
                    SandboxExecutor.ExecResult(out + "\n")
                }
                else -> SandboxExecutor.ExecResult("", "Unknown phone subcommand: $sub\n", 1)
            }
        } catch (t: Throwable) {
            SandboxExecutor.ExecResult("", "phone error: ${t.message ?: t.javaClass.simpleName}\n", 1)
        }
    }

    fun dispatchData(driver: SurfaceDriver, args: List<String>): SandboxExecutor.ExecResult {
        if (args.isEmpty()) {
            return SandboxExecutor.ExecResult(
                stdout = "",
                stderr = "Usage: data <notifications|calendar|contacts|sms|clipboard|device|active_notifs> [options]\n",
                exitCode = 1,
            )
        }
        val source = args[0]
        val rest = args.drop(1)
        return try {
            when (source) {
                "clipboard" -> {
                    val clip = driver.readClipboard()
                    val out = if (clip.isEmpty()) "" else if (clip.endsWith("\n")) clip else "$clip\n"
                    SandboxExecutor.ExecResult(out)
                }
                "device" -> {
                    val info = driver.getDeviceInfo()
                    val out = if (info.endsWith("\n")) info else "$info\n"
                    SandboxExecutor.ExecResult(out)
                }
                "active_notifs" -> {
                    val notifs = driver.getActiveNotifications()
                    val out = if (notifs.endsWith("\n")) notifs else "$notifs\n"
                    SandboxExecutor.ExecResult(out)
                }
                else -> {
                    val res = driver.queryData(source, rest)
                    SandboxExecutor.ExecResult(res.stdout, res.stderr, res.exitCode)
                }
            }
        } catch (t: Throwable) {
            SandboxExecutor.ExecResult("", "data error: ${t.message ?: t.javaClass.simpleName}\n", 1)
        }
    }

    /** Lightweight JSON helper (`json sum`, `json get`, `json filter`) so arithmetic never hallucinates even without external jq. */
    fun dispatchJson(args: List<String>, stdin: String): SandboxExecutor.ExecResult {
        if (args.isEmpty()) return SandboxExecutor.ExecResult(stdin)
        return try {
            when (args[0]) {
                "sum" -> {
                    val field = args.getOrNull(1)
                    val arr = JSONArray(stdin.trim())
                    var sum = 0.0
                    for (i in 0 until arr.length()) {
                        sum += if (field != null) arr.getJSONObject(i).optDouble(field, 0.0) else arr.optDouble(i, 0.0)
                    }
                    SandboxExecutor.ExecResult(String.format(Locale.ROOT, "%.2f\n", sum))
                }
                "count" -> {
                    val arr = JSONArray(stdin.trim())
                    SandboxExecutor.ExecResult("${arr.length()}\n")
                }
                else -> SandboxExecutor.ExecResult("", "Usage: json <sum [field]|count>\n", 1)
            }
        } catch (t: Throwable) {
            SandboxExecutor.ExecResult("", "json error: ${t.message}\n", 1)
        }
    }
}
