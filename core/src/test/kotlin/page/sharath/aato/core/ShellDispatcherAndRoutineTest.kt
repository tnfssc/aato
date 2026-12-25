package page.sharath.aato.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class ShellDispatcherAndRoutineTest {
    private class RecordingDriver : SurfaceDriver {
        val calls = mutableListOf<String>()
        var clipboardText: String = "OTP-9921"
        var deviceInfoJson: String = """{"battery":88,"wifi":true}"""
        var activeNotifsJson: String = """[{"key":"k1","app":"WhatsApp","text":"On my way"}]"""
        var nextScreenshot: SurfaceDriver.ScreenshotData =
            SurfaceDriver.ScreenshotData("image/jpeg", "AAAA", 540, 1200, savedPath = "/tmp/s.jpg")

        override fun getState() = SurfaceDriver.SurfaceState(
            packageName = "com.android.settings",
            activityName = ".Settings",
            appLabel = "Settings",
            displayId = 0,
            width = 1080,
            height = 2400,
            imeVisible = false,
        )

        override fun snapshot(includeAll: Boolean): SurfaceDriver.Snapshot {
            calls.add("snapshot:$includeAll")
            return SurfaceDriver.Snapshot(
                state = getState(),
                elements = listOf(
                    SurfaceDriver.ElementInfo(
                        ref = "@e1",
                        className = "android.widget.TextView",
                        text = "Network & internet",
                        contentDesc = "Wi-Fi and mobile",
                        viewId = "com.android.settings:id/network_row",
                        bounds = SurfaceDriver.Bounds(0, 200, 1080, 320),
                        clickable = true,
                    ),
                    SurfaceDriver.ElementInfo(
                        ref = "@e2",
                        className = "android.widget.Button",
                        text = "Battery",
                        contentDesc = "Battery usage",
                        viewId = "com.android.settings:id/battery_btn",
                        bounds = SurfaceDriver.Bounds(0, 340, 1080, 460),
                        clickable = true,
                    ),
                ),
                elapsedMs = 14.2,
                rawNodeCount = 12,
            )
        }

        override fun screenshot(maxWidth: Int, quality: Int): SurfaceDriver.ScreenshotData {
            calls.add("screenshot:$maxWidth:$quality")
            return nextScreenshot
        }

        override fun tapRef(ref: String, longPress: Boolean): String {
            calls.add("tapRef:$ref:$longPress")
            return "Tapped $ref"
        }

        override fun clickRef(ref: String): String {
            calls.add("clickRef:$ref")
            return "Clicked $ref"
        }

        override fun tapPoint(x: Int, y: Int, longPress: Boolean): String {
            calls.add("tapPoint:$x,$y:$longPress")
            return "Tapped ($x,$y)"
        }

        override fun typeInto(ref: String, text: String, clear: Boolean, submit: Boolean): String {
            calls.add("type:$ref:$text:$clear:$submit")
            return "Typed $text"
        }

        override fun swipe(direction: String, distanceRatio: Float, durationMs: Long): String {
            calls.add("swipe:$direction:$durationMs")
            return "Swiped $direction"
        }

        override fun swipeCoords(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String {
            calls.add("swipeCoords:$x1,$y1,$x2,$y2:$durationMs")
            return "Swiped coords"
        }

        override fun pressKey(key: String): String {
            calls.add("key:$key")
            return "Pressed $key"
        }

        override fun openApp(nameOrPackage: String): String {
            calls.add("openApp:$nameOrPackage")
            return "Opened $nameOrPackage"
        }

        override fun openUrl(url: String): String {
            calls.add("openUrl:$url")
            return "Opened $url"
        }

        override fun listApps(query: String?) = listOf(SurfaceDriver.AppInfo("com.android.settings", "Settings"))

        override fun waitFor(ms: Long?, text: String?, packageName: String?): String {
            calls.add("wait:$ms:$text:$packageName")
            return "Waited ${ms ?: 0}ms"
        }

        override fun queryData(source: String, args: List<String>) =
            SurfaceDriver.DataQueryResult("[]\n")

        override fun tapText(query: String, exact: Boolean, scroll: Boolean): String {
            calls.add("tapText:$query:$exact:$scroll")
            return "Tapped text \"$query\""
        }

        override fun scrollToText(query: String, direction: String, maxSwipes: Int): String {
            calls.add("scrollToText:$query:$direction:$maxSwipes")
            return "Found \"$query\""
        }

        override fun readClipboard(): String {
            calls.add("readClipboard")
            return clipboardText
        }

        override fun writeClipboard(text: String): String {
            calls.add("writeClipboard:$text")
            clipboardText = text
            return "Clipboard updated"
        }

        override fun getDeviceInfo(): String {
            calls.add("getDeviceInfo")
            return deviceInfoJson
        }

        override fun openSettingsPanel(panel: String): String {
            calls.add("settings:$panel")
            return "Opened settings panel $panel"
        }

        override fun openIntent(uri: String, packageName: String?): String {
            calls.add("intent:$uri:$packageName")
            return "Opened intent $uri"
        }

        override fun getActiveNotifications(): String {
            calls.add("getActiveNotifications")
            return activeNotifsJson
        }

        override fun replyNotification(key: String, text: String): String {
            calls.add("replyNotification:$key:$text")
            return "Replied to $key"
        }
    }

    @Test
    fun phoneCliFindTapTextScrollToAndSnapFlagWork() {
        val driver = RecordingDriver()

        val findByDesc = PhoneCli.dispatchPhone(driver, listOf("find", "wi-fi"))
        assertEquals(0, findByDesc.exitCode)
        assertTrue(findByDesc.stdout.contains("@e1"))
        assertTrue(findByDesc.stdout.contains("#network_row"))
        assertFalse(findByDesc.stdout.contains("@e2"))

        val findById = PhoneCli.dispatchPhone(driver, listOf("find", "battery_btn"))
        assertEquals(0, findById.exitCode)
        assertTrue(findById.stdout.contains("@e2"))

        val tapText = PhoneCli.dispatchPhone(driver, listOf("tap_text", "Network", "&", "internet", "--exact", "--scroll", "--snap"))
        assertEquals(0, tapText.exitCode)
        assertTrue(tapText.stdout.contains("Tapped text \"Network & internet\""))
        assertTrue(tapText.stdout.contains("<untrusted_screen_data"))
        assertTrue(driver.calls.contains("tapText:Network & internet:true:true"))
        assertTrue(driver.calls.contains("wait:320:null:null"))

        val scrollTo = PhoneCli.dispatchPhone(driver, listOf("scroll_to", "About", "phone", "--dir", "down", "--max", "8"))
        assertEquals(0, scrollTo.exitCode)
        assertTrue(driver.calls.contains("scrollToText:About phone:down:8"))

        // Verify --snap works on tap, click, type, swipe, scroll, open, key
        val snapTap = PhoneCli.dispatchPhone(driver, listOf("tap", "@e1", "--snap"))
        assertEquals(0, snapTap.exitCode)
        assertTrue(snapTap.stdout.contains("<untrusted_screen_data"))

        val snapClick = PhoneCli.dispatchPhone(driver, listOf("click", "@e2", "--snap"))
        assertEquals(0, snapClick.exitCode)
        assertTrue(snapClick.stdout.contains("<untrusted_screen_data"))

        val snapType = PhoneCli.dispatchPhone(driver, listOf("type", "@e1", "hello", "world", "--snap"))
        assertEquals(0, snapType.exitCode)
        assertTrue(snapType.stdout.contains("<untrusted_screen_data"))

        val snapOpen = PhoneCli.dispatchPhone(driver, listOf("open", "Settings", "--snap"))
        assertEquals(0, snapOpen.exitCode)
        assertTrue(snapOpen.stdout.contains("<untrusted_screen_data"))

        val snapKey = PhoneCli.dispatchPhone(driver, listOf("key", "back", "--snap"))
        assertEquals(0, snapKey.exitCode)
        assertTrue(snapKey.stdout.contains("<untrusted_screen_data"))
    }

    @Test
    fun phoneCliSettingsIntentClipboardNotifReplyScrollInversionAndDataCommandsWork() {
        val driver = RecordingDriver()

        val settings = PhoneCli.dispatchPhone(driver, listOf("settings", "wifi"))
        assertEquals(0, settings.exitCode)
        assertTrue(driver.calls.contains("settings:wifi"))

        val intent = PhoneCli.dispatchPhone(driver, listOf("intent", "geo:35.68,139.76", "--pkg", "com.google.android.apps.maps"))
        assertEquals(0, intent.exitCode)
        assertTrue(driver.calls.contains("intent:geo:35.68,139.76:com.google.android.apps.maps"))

        val clipGet = PhoneCli.dispatchPhone(driver, listOf("clipboard", "get"))
        assertEquals(0, clipGet.exitCode)
        assertEquals("OTP-9921\n", clipGet.stdout)

        val clipSet = PhoneCli.dispatchPhone(driver, listOf("clipboard", "set", "Copied", "text"))
        assertEquals(0, clipSet.exitCode)
        assertEquals("Copied text", driver.clipboardText)

        val notifReply = PhoneCli.dispatchPhone(driver, listOf("notif_reply", "k1", "See", "you", "soon"))
        assertEquals(0, notifReply.exitCode)
        assertTrue(driver.calls.contains("replyNotification:k1:See you soon"))

        // Scroll inversion: `scroll down` drags finger `up`; `scroll up` drags finger `down`; `scroll right` -> `left`
        PhoneCli.dispatchPhone(driver, listOf("scroll", "down"))
        PhoneCli.dispatchPhone(driver, listOf("scroll", "up"))
        PhoneCli.dispatchPhone(driver, listOf("scroll", "right"))
        assertTrue(driver.calls.contains("swipe:up:420"))
        assertTrue(driver.calls.contains("swipe:down:420"))
        assertTrue(driver.calls.contains("swipe:left:420"))

        // Data subcommands: clipboard, device, active_notifs
        val dataClip = PhoneCli.dispatchData(driver, listOf("clipboard"))
        assertEquals("Copied text\n", dataClip.stdout)

        val dataDevice = PhoneCli.dispatchData(driver, listOf("device"))
        assertTrue(dataDevice.stdout.contains("\"battery\":88"))

        val dataActiveNotifs = PhoneCli.dispatchData(driver, listOf("active_notifs"))
        assertTrue(dataActiveNotifs.stdout.contains("WhatsApp"))

        // json sum & count helpers
        val sampleJson = """[{"amount":12.50},{"amount":84.50},{"amount":3.00}]"""
        val sumRes = PhoneCli.dispatchJson(listOf("sum", "amount"), sampleJson)
        assertEquals(0, sumRes.exitCode)
        assertEquals("100.00\n", sumRes.stdout)

        val countRes = PhoneCli.dispatchJson(listOf("count"), sampleJson)
        assertEquals(0, countRes.exitCode)
        assertEquals("3\n", countRes.stdout)
    }

    @Test
    fun phoneCliDistinguishesTransientScreenshotErrorFromFlagSecure() {
        val driver = RecordingDriver()

        // Transient rate-limit error must return exitCode 1 with retry hint, NOT [FLAG_SECURE]
        driver.nextScreenshot = SurfaceDriver.ScreenshotData(
            mimeType = "image/jpeg",
            base64 = "",
            width = 0,
            height = 0,
            isFlagSecureBlack = false,
            error = "ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT",
        )
        val transientRes = PhoneCli.dispatchPhone(driver, listOf("screenshot"))
        assertEquals(1, transientRes.exitCode)
        assertNull(transientRes.screenshot)
        assertFalse(transientRes.stdout.contains("[FLAG_SECURE]"))
        assertTrue(transientRes.stderr.contains("ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT"))
        assertTrue(transientRes.stderr.contains("retry"))

        // Genuine FLAG_SECURE must return [FLAG_SECURE] notice
        driver.nextScreenshot = SurfaceDriver.ScreenshotData(
            mimeType = "image/jpeg",
            base64 = "",
            width = 540,
            height = 1200,
            isFlagSecureBlack = true,
            notice = "Protected banking screen",
        )
        val secureRes = PhoneCli.dispatchPhone(driver, listOf("screenshot"))
        assertEquals(0, secureRes.exitCode)
        assertNull(secureRes.screenshot)
        assertTrue(secureRes.stdout.startsWith("[FLAG_SECURE]"))
        assertTrue(secureRes.stdout.contains("Protected banking screen"))
    }

    @Test
    fun memoryStoreEditSearchSkillMatchingAndStarterSkillsWork() {
        val dir = Files.createTempDirectory("aato-memory-v1-test")
        try {
            val store = MemoryStore(dir)
            store.writeText("notes/budget.md", "# Budget\nFood: $40.00\nFood: $40.00\nRent: $1200.00\n")

            // Ambiguous edit fails cleanly
            val ambig = store.editText("notes/budget.md", "Food: $40.00", "Food: $55.00", replaceAll = false)
            assertTrue(ambig.startsWith("ERROR:"))
            assertTrue(ambig.contains("2 locations"))

            // replaceAll replaces both preserving literal $ sign
            val allRes = store.editText("notes/budget.md", "Food: $40.00", "Food: $55.00", replaceAll = true)
            assertFalse(allRes.startsWith("ERROR:"))
            assertEquals(2, store.readText("notes/budget.md").split("Food: $55.00").size - 1)

            // Single unique edit
            val singleRes = store.editText("notes/budget.md", "Rent: $1200.00", "Rent: $1250.00")
            assertFalse(singleRes.startsWith("ERROR:"))
            assertTrue(store.readText("notes/budget.md").contains("Rent: $1250.00"))

            // Missing file returns clean ERROR
            assertTrue(store.editText("notes/missing.md", "a", "b").startsWith("ERROR:"))

            // Case-insensitive search
            val hits = store.search("rent", pathPrefix = "notes/")
            assertTrue(hits.contains("/memory/notes/budget.md:4: Rent: $1250.00"))

            // Auto skill matching by package segment and app label
            store.writeText("skills/settings.md", "# Settings Skill\nUse phone settings wifi directly.\n")
            val matched = store.findMatchingSkill("com.android.settings", "Settings")
            assertNotNull(matched)
            assertEquals("/memory/skills/settings.md", matched!!.first)
            assertTrue(matched.second.contains("phone settings wifi"))

            // Starter skills
            assertEquals(3, MemoryStore.STARTER_SKILLS.size)
            assertTrue(store.installStarterSkill("expense-tracker"))
            assertTrue(store.installStarterSkill("travel-bookings.md"))
            assertTrue(store.installStarterSkill("morning-brief"))
            assertFalse(store.installStarterSkill("nonexistent-skill"))
            assertTrue(store.readText("skills/expense-tracker.md").contains("Expense Tracker Playbook"))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun routineStoreSeedsPersistsMatchesEnforcesCooldownAndRendersTemplates() {
        val dir = Files.createTempDirectory("aato-routine-test")
        try {
            val file = dir.resolve("routines.json").toFile()
            val store = RoutineStore(file)

            // Seeds 4 starter routines: Nightly Dream enabled by default, others disabled by default
            val initial = store.list()
            assertEquals(4, initial.size)
            assertTrue(initial.first { it.id == RoutineStore.ID_NIGHTLY_DREAM }.enabled)
            assertTrue(initial.filter { it.id != RoutineStore.ID_NIGHTLY_DREAM }.all { !it.enabled })
            assertTrue(file.exists())

            // Disabled rules never match
            val t0 = 1_700_000_000_000L
            assertTrue(
                store.matchNotification("com.chase.sig.android", "Chase", "Card Alert", "Spent $84.50 at Omakase Sushi", t0).isEmpty()
            )

            // Enable Auto Expense Logger & verify regex match + template rendering
            assertTrue(store.setEnabled("auto-expense-logger", true))
            val matches = store.matchNotification(
                pkg = "com.chase.sig.android",
                appLabel = "Chase",
                title = "Card Alert",
                text = "Spent $84.50 at Omakase Sushi",
                nowMs = t0,
            )
            assertEquals(1, matches.size)
            val (rule, prompt) = matches[0]
            assertEquals("auto-expense-logger", rule.id)
            assertTrue(prompt.contains("Chase"))
            assertTrue(prompt.contains("Card Alert"))
            assertTrue(prompt.contains("Spent $84.50 at Omakase Sushi"))
            assertFalse(prompt.contains("{{app}}"))
            assertFalse(prompt.contains("{{title}}"))
            assertFalse(prompt.contains("{{text}}"))

            // Mark triggered and verify cooldown enforcement (2 minutes for Auto Expense Logger)
            assertTrue(store.markTriggered("auto-expense-logger", t0))
            assertTrue(
                "Must respect cooldown window",
                store.matchNotification("com.chase.sig.android", "Chase", "Card Alert", "Spent $12.00 at Cafe", t0 + 60_000L).isEmpty()
            )
            assertEquals(
                "Must match again after cooldown expires",
                1,
                store.matchNotification("com.chase.sig.android", "Chase", "Card Alert", "Spent $12.00 at Cafe", t0 + 180_000L).size
            )

            // Custom rule with packageFilter + atomic reload persistence
            val custom = RoutineRule(
                id = "otp-watcher",
                name = "VIP Slack Ping",
                description = "Alerts on urgent Slack messages",
                enabled = true,
                triggerType = TriggerType.NOTIFICATION,
                packageFilter = "com.Slack",
                textPattern = "urgent|sev1",
                promptTemplate = "Check Slack alert from {{app}}: {{title}} - {{text}}",
                cooldownMinutes = 5,
                quietMode = false,
            )
            store.upsert(custom)

            // Reload brand-new store from disk to prove atomic JSON persistence
            val reloaded = RoutineStore(file)
            assertEquals(5, reloaded.list().size)
            assertTrue(reloaded.get("auto-expense-logger")!!.enabled)
            assertEquals(t0, reloaded.get("auto-expense-logger")!!.lastTriggeredAtMs)

            // Package filter blocks non-Slack packages
            assertTrue(
                reloaded.matchNotification("com.other.chat", "Other", "URGENT", "sev1 outage", t0 + 500_000L).isEmpty()
            )
            val slackMatches = reloaded.matchNotification("com.Slack", "Slack", "Incidents", "SEV1 database down", t0 + 500_000L)
            assertEquals(1, slackMatches.size)
            assertEquals("Check Slack alert from Slack: Incidents - SEV1 database down", slackMatches[0].second)

            // Daily schedule check
            reloaded.setEnabled("morning-brief", true)
            assertEquals(1, reloaded.dueScheduledRoutines(8, 0, t0 + 500_000L).size)
            assertEquals(0, reloaded.dueScheduledRoutines(9, 0, t0 + 500_000L).size)

            // Delete custom rule
            assertTrue(reloaded.delete("otp-watcher"))
            assertNull(reloaded.get("otp-watcher"))
            assertEquals(4, RoutineStore(file).list().size)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
