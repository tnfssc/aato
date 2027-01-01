package page.sharath.aato.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Contract for executing shell commands inside aato's sandbox rooted at `/memory`.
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
                stderr = "Usage: phone <state|snap|find|screenshot|zoom|tap|longpress|click|tap_text|type|swipe|scroll|scroll_to|key|open|openurl|intent|settings|clipboard|notif_reply|apps|wait>\n",
                exitCode = 1,
            )
        }
        val sub = args[0]
        val rest = args.drop(1)
        val flags = mutableMapOf<String, String>()
        val pos = mutableListOf<String>()
        if (sub == "type") {
            // Restrict `phone type` flag parsing strictly to type's own flags (`--clear`, `--submit`, `--snap`)
            // and support `--` end-of-options so unrelated flags (`--dir`, `--text`) inside typed text are preserved.
            val typeFlags = setOf("--clear", "--submit", "--snap")
            val items = rest.toMutableList()
            val leadingEnd = items.indexOf("--")
            if (leadingEnd >= 0) {
                for (tok in items.subList(0, leadingEnd)) {
                    if (tok in typeFlags) flags[tok.removePrefix("--")] = "true" else pos.add(tok)
                }
                pos.addAll(items.subList(leadingEnd + 1, items.size))
            } else {
                // Consume trailing type flags first so `phone type @e1 "text" --clear --submit` works cleanly
                while (items.isNotEmpty() && items.last() in typeFlags) {
                    flags[items.removeAt(items.lastIndex).removePrefix("--")] = "true"
                }
                // Consume leading type flags (before or right after explicit @ref)
                var idx = 0
                if (idx < items.size && TextInputHelper.isExplicitTargetRef(items[idx])) {
                    pos.add(items[idx++])
                }
                while (idx < items.size && items[idx] in typeFlags) {
                    flags[items[idx++].removePrefix("--")] = "true"
                }
                while (idx < items.size) {
                    pos.add(items[idx++])
                }
            }
        } else {
            var i = 0
            while (i < rest.size) {
                val a = rest[i]
                when (a) {
                    "--all", "--clear", "--submit", "--long", "--snap", "--exact", "--scroll" ->
                        flags[a.removePrefix("--")] = "true"
                    "--text", "--app", "--ms", "--width", "--quality", "--dir", "--max", "--pkg", "--ref" -> {
                        if (i + 1 < rest.size) {
                            flags[a.removePrefix("--")] = rest[++i]
                        }
                    }
                    else -> pos.add(a)
                }
                i++
            }
        }

        val wantSnap = flags["snap"] == "true"
        val preActionDigest = if (wantSnap && sub != "wait") runCatching { driver.peekStructuralDigest() }.getOrNull() else null
        fun withOptionalSnap(res: SandboxExecutor.ExecResult, skipSettle: Boolean = false): SandboxExecutor.ExecResult {
            if (!wantSnap || res.exitCode != 0) return res
            val baseTrimmed = res.stdout.trimStart()
            if (baseTrimmed.startsWith("BLOCKED:") ||
                baseTrimmed.startsWith("Failed ") ||
                baseTrimmed.startsWith("Error:") ||
                baseTrimmed.startsWith("App not found:") ||
                baseTrimmed.startsWith("No launcher activity for") ||
                baseTrimmed.startsWith("Wait cancelled")
            ) {
                return res
            }
            if (!skipSettle) {
                driver.waitForUiSettle(actionKind = sub, beforeDigest = preActionDigest)
            }
            val snapText = formatSnapshotOutput(driver.snapshot(includeAll = false))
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
                    SandboxExecutor.ExecResult(formatSnapshotOutput(snap) + "\n")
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
                                val out = matches.joinToString("\n") { e -> e.toCompactLine(sw, sh) }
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
                        val legend = shot.snapshotText?.takeIf { it.isNotBlank() }
                            ?: runCatching {
                                driver.snapshot(includeAll = false)
                                    .takeIf { !it.blockedByPolicy && it.elements.isNotEmpty() }
                                    ?.toCompactLegend()
                            }.getOrNull()
                        val body = buildString {
                            append("Screenshot captured (${shot.width}x${shot.height}$loc). Image attached below.\n")
                            if (!legend.isNullOrBlank()) {
                                append('\n')
                                append(legend)
                                append('\n')
                            }
                        }
                        SandboxExecutor.ExecResult(
                            stdout = body,
                            screenshot = shot,
                        )
                    }
                }
                "zoom" -> {
                    val rawX1 = pos.getOrNull(0)?.toDoubleOrNull()?.toInt()
                    val rawY1 = pos.getOrNull(1)?.toDoubleOrNull()?.toInt()
                    val rawX2 = pos.getOrNull(2)?.toDoubleOrNull()?.toInt()
                    val rawY2 = pos.getOrNull(3)?.toDoubleOrNull()?.toInt()
                    if (rawX1 == null || rawY1 == null || rawX2 == null || rawY2 == null) {
                        SandboxExecutor.ExecResult("", "Usage: phone zoom <x1> <y1> <x2> <y2> [--width 720] [--quality 82]\n", 1)
                    } else {
                        val maxW = (flags["width"]?.toIntOrNull() ?: 720).coerceIn(120, 1440)
                        val q = (flags["quality"]?.toIntOrNull() ?: 82).coerceIn(30, 100)
                        val st = runCatching { driver.getState() }.getOrNull()
                        val r = AutoVisionHeuristics.computeZoomRegion(
                            x1 = rawX1,
                            y1 = rawY1,
                            x2 = rawX2,
                            y2 = rawY2,
                            origWidth = st?.width ?: 1000,
                            origHeight = st?.height ?: 1000,
                        )
                        val shot = driver.zoomScreenshot(r.x1, r.y1, r.x2, r.y2, maxW, q)
                        if (!shot.error.isNullOrBlank()) {
                            SandboxExecutor.ExecResult(
                                stdout = "",
                                stderr = "Zoom screenshot unavailable: ${shot.error}. Wait briefly and retry `phone zoom`, or use `phone screenshot`.\n",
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
                            val legend = shot.snapshotText?.takeIf { it.isNotBlank() }
                                ?: runCatching {
                                    AutoVisionHeuristics.formatZoomLegend(driver.snapshot(includeAll = false), r)
                                }.getOrNull()
                            val body = buildString {
                                append("Zoomed region (${r.x1},${r.y1})..(${r.x2},${r.y2}) in full-screen 0..1000 coordinates (${shot.width}x${shot.height}$loc). Tap coordinates directly using the global 0..1000 axes shown on the borders.\n")
                                if (!legend.isNullOrBlank()) {
                                    append('\n')
                                    append(legend)
                                    append('\n')
                                }
                            }
                            SandboxExecutor.ExecResult(
                                stdout = body,
                                screenshot = shot,
                            )
                        }
                    }
                }
                "tap", "longpress" -> {
                    val isLong = sub == "longpress" || flags["long"] == "true"
                    val res = when {
                        pos.size == 1 && pos[0].startsWith("@") -> {
                            val out = driver.tapRef(pos[0], isLong)
                            val failed = out.trimStart().startsWith("Error:", ignoreCase = true)
                            SandboxExecutor.ExecResult(out + "\n", exitCode = if (failed) 1 else 0)
                        }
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
                    val out = driver.clickRef(ref)
                    val failed = out.trimStart().startsWith("Error:", ignoreCase = true)
                    withOptionalSnap(SandboxExecutor.ExecResult(out + "\n", exitCode = if (failed) 1 else 0))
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
                    val explicitRef = flags["ref"]?.takeIf { it.startsWith("@") }
                    val posHasRef = explicitRef == null && pos.size >= 2 && pos[0].startsWith("@")
                    val targetRef = explicitRef ?: if (posHasRef) pos[0] else null
                    val query = (if (posHasRef) pos.drop(1) else pos).joinToString(" ").trim()
                    if (query.isEmpty()) {
                        SandboxExecutor.ExecResult("", "Usage: phone scroll_to [@ref] <query...> [--ref @ref] [--dir down|up|left|right] [--max 5] [--snap]\n", 1)
                    } else {
                        val rawDir = flags["dir"]?.lowercase(Locale.ROOT)?.takeIf { it in setOf("down", "up", "left", "right") } ?: "down"
                        val swipeDir = ScrollHelper.SwipeDirection.fromScrollArg(rawDir)?.wireName ?: "up"
                        val maxSwipes = flags["max"]?.toIntOrNull()?.coerceIn(1, 20) ?: 5
                        val out = driver.scrollToText(query = query, direction = swipeDir, maxSwipes = maxSwipes, ref = targetRef)
                        withOptionalSnap(SandboxExecutor.ExecResult(out + "\n"))
                    }
                }
                "type" -> {
                    val isClear = flags["clear"] == "true"
                    val isSubmit = flags["submit"] == "true"
                    val res = if (pos.isEmpty() && !isClear) {
                        SandboxExecutor.ExecResult("", "Usage: phone type <@ref|@focused> <text...> [--clear] [--submit] [--snap]\n", 1)
                    } else {
                        val hasExplicitRef = pos.isNotEmpty() && TextInputHelper.isExplicitTargetRef(pos[0])
                        val ref = if (hasExplicitRef) pos[0] else "@focused"
                        val text = (if (hasExplicitRef) pos.drop(1) else pos).joinToString(" ")
                        if (text.isEmpty() && !isClear) {
                            SandboxExecutor.ExecResult("", "Usage: phone type <@ref|@focused> <text...> [--clear] [--submit] [--snap]\n", 1)
                        } else {
                            val out = driver.typeInto(
                                ref = ref,
                                text = text,
                                clear = isClear,
                                submit = isSubmit,
                            )
                            val failed = out.startsWith("Failed ") || out.startsWith("Error:") || out.startsWith("BLOCKED:")
                            SandboxExecutor.ExecResult(
                                stdout = if (failed) "" else out + "\n",
                                stderr = if (failed) out + "\n" else "",
                                exitCode = if (failed) 1 else 0,
                            )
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
                        val flagRef = flags["ref"]?.takeIf { it.startsWith("@") }
                        val posRef = if (flagRef == null && pos.firstOrNull()?.startsWith("@") == true) pos[0] else null
                        val targetRef = flagRef ?: posRef
                        val dirArgs = if (posRef != null) pos.drop(1) else pos
                        val rawDir = dirArgs.getOrNull(0) ?: if (sub == "scroll") "down" else "up"
                        val mappedDir = if (sub == "scroll") {
                            ScrollHelper.SwipeDirection.fromScrollArg(rawDir)?.wireName ?: rawDir
                        } else {
                            ScrollHelper.SwipeDirection.fromSwipeArg(rawDir)?.wireName ?: rawDir
                        }
                        val dur = dirArgs.getOrNull(1)?.toLongOrNull() ?: 420L
                        val out = if (targetRef != null) {
                            driver.swipeRef(targetRef, mappedDir, dur)
                        } else {
                            driver.swipe(mappedDir, 0.55f, dur)
                        }
                        SandboxExecutor.ExecResult(out + "\n")
                    }
                    withOptionalSnap(res)
                }
                "key" -> {
                    val key = pos.getOrNull(0)
                        ?: return SandboxExecutor.ExecResult("", "Usage: phone key <back|home|recents|notifications|enter> [--snap]\n", 1)
                    val out = driver.pressKey(key)
                    val failed = out.startsWith("Failed ") || out.startsWith("Unsupported ") || out.startsWith("BLOCKED:")
                    val res = SandboxExecutor.ExecResult(
                        stdout = if (failed) "" else out + "\n",
                        stderr = if (failed) out + "\n" else "",
                        exitCode = if (failed) 1 else 0,
                    )
                    withOptionalSnap(res)
                }
                "open" -> {
                    val target = pos.joinToString(" ")
                    if (target.isBlank()) {
                        SandboxExecutor.ExecResult("", "Usage: phone open <app name or package> [--snap]\n", 1)
                    } else if (target.startsWith("http://") || target.startsWith("https://")) {
                        val out = driver.openUrl(target)
                        val failed = out.startsWith("Failed ") || out.startsWith("Error:") || out.startsWith("BLOCKED:")
                        withOptionalSnap(
                            SandboxExecutor.ExecResult(
                                stdout = if (failed) "" else out + "\n",
                                stderr = if (failed) out + "\n" else "",
                                exitCode = if (failed) 1 else 0,
                            ),
                        )
                    } else {
                        val out = driver.openApp(target)
                        val failed = out.startsWith("App not found:") ||
                            out.startsWith("No launcher activity for") ||
                            out.startsWith("Could not") ||
                            out.startsWith("Failed ") ||
                            out.startsWith("Error:") ||
                            out.startsWith("BLOCKED:")
                        val res = SandboxExecutor.ExecResult(
                            stdout = if (failed) "" else out + "\n",
                            stderr = if (failed) out + "\n" else "",
                            exitCode = if (failed) 1 else 0,
                        )
                        withOptionalSnap(res, skipSettle = out.contains("(ready"))
                    }
                }
                "openurl" -> {
                    val url = pos.firstOrNull()
                        ?: return SandboxExecutor.ExecResult("", "Usage: phone openurl <url> [--snap]\n", 1)
                    withOptionalSnap(SandboxExecutor.ExecResult(driver.openUrl(url) + "\n"))
                }
                "settings" -> {
                    val panel = pos.firstOrNull()?.lowercase(Locale.ROOT)
                        ?: return SandboxExecutor.ExecResult(
                            "",
                            "Usage: phone settings <wifi|bt|battery|location|display|app|notif|sound|accessibility> [--snap]\n",
                            1,
                        )
                    withOptionalSnap(SandboxExecutor.ExecResult(driver.openSettingsPanel(panel) + "\n"))
                }
                "intent" -> {
                    val uri = pos.firstOrNull()
                        ?: return SandboxExecutor.ExecResult("", "Usage: phone intent <uri> [--pkg <pkg>] [--snap]\n", 1)
                    withOptionalSnap(SandboxExecutor.ExecResult(driver.openIntent(uri, packageName = flags["pkg"]) + "\n"))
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
                    withOptionalSnap(SandboxExecutor.ExecResult(out + "\n"), skipSettle = true)
                }
                else -> SandboxExecutor.ExecResult("", "Unknown phone subcommand: $sub\n", 1)
            }
        } catch (t: Throwable) {
            SandboxExecutor.ExecResult("", "phone error: ${t.message ?: t.javaClass.simpleName}\n", 1)
        }
    }

    private fun formatSnapshotOutput(snap: SurfaceDriver.Snapshot): String {
        val base = snap.toCompactText()
        val assessment = AutoVisionHeuristics.assessSnapshotVisionNeed(snap)
        return if (assessment.recommendVision) {
            "$base\n[Vision hint: ${assessment.reason} — run phone screenshot or phone zoom x1 y1 x2 y2]"
        } else {
            base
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
