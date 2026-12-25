package page.sharath.aato.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ChatHistoryAndDreamTest {

    private fun seedTestChats(nowMs: Long): File {
        val root = Files.createTempDirectory("aato-history-test").toFile()
        root.deleteOnExit()

        val index = JSONArray()
            .put(
                JSONObject()
                    .put("id", "chat_goa")
                    .put("title", "Goa Villa Split")
                    .put("createdAtMs", nowMs - 6 * 3_600_000L)
                    .put("updatedAtMs", nowMs - 2 * 3_600_000L)
                    .put("preview", "Split ₹7,350 across 3 people")
                    .put("lastTargetPackage", "com.Splitwise.SplitwiseMobile"),
            )
            .put(
                JSONObject()
                    .put("id", "chat_old")
                    .put("title", "Old Dental Appointment")
                    .put("createdAtMs", nowMs - 10L * 86_400_000L)
                    .put("updatedAtMs", nowMs - 10L * 86_400_000L)
                    .put("preview", "Booked Dr. Rao at 4pm"),
            )
        File(root, "index.json").writeText(index.toString(2))

        val goaDir = File(root, "chat_goa").apply { mkdirs() }
        val goaMsgs = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "System prompt omitted from show"))
            .put(JSONObject().put("role", "user").put("content", "Split our Goa villa bills from HDFC SMS"))
            .put(
                JSONObject()
                    .put("role", "assistant")
                    .put("content", "")
                    .put(
                        "tool_calls",
                        JSONArray().put(
                            JSONObject()
                                .put("id", "call_sms_1")
                                .put("type", "function")
                                .put(
                                    "function",
                                    JSONObject()
                                        .put("name", "sh")
                                        .put("arguments", """{"command":"data sms --query HDFC"}"""),
                                ),
                        ),
                    ),
            )
            .put(
                JSONObject()
                    .put("role", "tool")
                    .put("tool_call_id", "call_sms_1")
                    .put("content", "HDFC Bank: Debited Rs 7350 at Beach House Goa"),
            )
            .put(
                JSONObject()
                    .put("role", "assistant")
                    .put("content", "Split ₹7,350 equally: ₹2,450 each for You, Rohan, and Meera."),
            )
        File(goaDir, "messages.json").writeText(goaMsgs.toString(2))

        val oldDir = File(root, "chat_old").apply { mkdirs() }
        val oldMsgs = JSONArray()
            .put(JSONObject().put("role", "user").put("content", "Remind me about Dr. Rao dentist visit"))
            .put(
                JSONObject()
                    .put("role", "assistant")
                    .put("content", "")
                    .put(
                        "tool_calls",
                        JSONArray().put(
                            JSONObject()
                                .put("id", "call_cal_1")
                                .put("type", "function")
                                .put(
                                    "function",
                                    JSONObject()
                                        .put("name", "sh")
                                        .put("arguments", """{"command":"data calendar --days 14"}"""),
                                ),
                        ),
                    ),
            )
            .put(
                JSONObject()
                    .put("role", "tool")
                    .put("tool_call_id", "call_cal_1")
                    .put("content", "Event: Dr. Rao Dental Clinic 16:00"),
            )
        File(oldDir, "messages.json").writeText(oldMsgs.toString(2))

        // Unindexed routine directory (e.g. routine_auto-expense-logger)
        val routineDir = File(root, "routine_auto-expense-logger").apply { mkdirs() }
        val rMsgs = JSONArray()
            .put(JSONObject().put("role", "user").put("content", "Log Uber ride ₹420"))
            .put(
                JSONObject()
                    .put("role", "assistant")
                    .put("content", "")
                    .put(
                        "tool_calls",
                        JSONArray().put(
                            JSONObject()
                                .put("id", "call_write_1")
                                .put("type", "function")
                                .put(
                                    "function",
                                    JSONObject()
                                        .put("name", "edit")
                                        .put("arguments", """{"path":"/memory/ledger/expenses.md","old":"","new":"Uber 420"}"""),
                                ),
                        ),
                    ),
            )
            .put(JSONObject().put("role", "tool").put("tool_call_id", "call_write_1").put("content", "Updated /memory/ledger/expenses.md"))
        File(routineDir, "messages.json").apply {
            writeText(rMsgs.toString(2))
            setLastModified(nowMs - 3_600_000L)
        }

        return root
    }

    @Test
    fun historyListShowSearchToolsAndRecentAcrossAllThreads() {
        val nowMs = 1_766_000_000_000L
        val root = seedTestChats(nowMs)

        // 1. list shows all threads including unindexed routine thread & marks current
        val listRes = ChatHistoryCli.dispatch(root, listOf("list"), currentChatId = "chat_goa", nowMs = nowMs)
        assertEquals(0, listRes.exitCode)
        assertTrue(listRes.stdout.contains("chat_goa [CURRENT]"))
        assertTrue(listRes.stdout.contains("chat_old"))
        assertTrue(listRes.stdout.contains("routine_auto-expense-logger"))

        // 2. list --since 24h excludes 10-day-old thread
        val list24h = ChatHistoryCli.dispatch(root, listOf("list", "--since", "24h"), nowMs = nowMs)
        assertEquals(0, list24h.exitCode)
        assertTrue(list24h.stdout.contains("chat_goa"))
        assertFalse(list24h.stdout.contains("chat_old"))

        // 3. show includes user messages, tool calls, and tool results (omitting system prompt)
        val showRes = ChatHistoryCli.dispatch(root, listOf("show", "chat_goa"), nowMs = nowMs)
        assertEquals(0, showRes.exitCode)
        assertFalse(showRes.stdout.contains("System prompt omitted"))
        assertTrue(showRes.stdout.contains("[#1 USER] Split our Goa villa bills"))
        assertTrue(showRes.stdout.contains("TOOL_CALL"))
        assertTrue(showRes.stdout.contains("data sms --query HDFC"))
        assertTrue(showRes.stdout.contains("Debited Rs 7350 at Beach House Goa"))

        // 4. show --tools only shows tool calls and results
        val showTools = ChatHistoryCli.dispatch(root, listOf("show", "chat_goa", "--tools"), nowMs = nowMs)
        assertEquals(0, showTools.exitCode)
        assertFalse(showTools.stdout.contains("[#1 USER]"))
        assertTrue(showTools.stdout.contains("TOOL_CALL"))
        assertTrue(showTools.stdout.contains("TOOL_RESULT"))

        // 5. search searches across ALL threads including OTHER threads & tool arguments/results
        val searchCross = ChatHistoryCli.dispatch(root, listOf("search", "Dr. Rao"), currentChatId = "chat_goa", nowMs = nowMs)
        assertEquals(0, searchCross.exitCode)
        assertTrue(searchCross.stdout.contains("chat_old"))
        assertTrue(searchCross.stdout.contains("Dental Clinic"))

        val searchToolsOnly = ChatHistoryCli.dispatch(root, listOf("search", "expenses.md", "--tools-only"), nowMs = nowMs)
        assertEquals(0, searchToolsOnly.exitCode)
        assertTrue(searchToolsOnly.stdout.contains("routine_auto-expense-logger"))
        assertTrue(searchToolsOnly.stdout.contains("TOOL_CALL"))

        // 6. tools lists tool calls paired with result previews across all threads
        val toolsRes = ChatHistoryCli.dispatch(root, listOf("tools", "--since", "24h"), nowMs = nowMs)
        assertEquals(0, toolsRes.exitCode)
        assertTrue(toolsRes.stdout.contains("data sms --query HDFC"))
        assertTrue(toolsRes.stdout.contains("Debited Rs 7350"))
        assertTrue(toolsRes.stdout.contains("expenses.md"))
        assertFalse(toolsRes.stdout.contains("data calendar"))

        // 7. recent builds the 24h nightly-dream digest
        val recentRes = ChatHistoryCli.dispatch(root, listOf("recent", "--since", "24h"), nowMs = nowMs)
        assertEquals(0, recentRes.exitCode)
        assertTrue(recentRes.stdout.contains("Recent Activity Digest"))
        assertTrue(recentRes.stdout.contains("Goa Villa Split"))
        assertTrue(recentRes.stdout.contains("Tool counts: sh×1"))
        assertFalse(recentRes.stdout.contains("Old Dental Appointment"))
    }

    @Test
    fun nightlyDreamRoutineEnabledByDefaultAndMigratesSafely() {
        val dir = Files.createTempDirectory("aato-routines-test").toFile()
        dir.deleteOnExit()
        val file = File(dir, "routines.json")

        // Brand-new store seeds Nightly Dream enabled by default at 2:00 AM
        val fresh = RoutineStore(file)
        val dream = fresh.get(RoutineStore.ID_NIGHTLY_DREAM)
        assertNotNull(dream)
        assertTrue(dream!!.enabled)
        assertEquals(TriggerType.DAILY_SCHEDULE, dream.triggerType)
        assertEquals(2, dream.scheduleHour)
        assertEquals(0, dream.scheduleMinute)
        assertTrue(dream.quietMode)
        assertTrue(dream.promptTemplate.contains("history recent --since 24h"))
        assertTrue(dream.promptTemplate.contains("/memory/skills/"))

        // Deleting Nightly Dream permanently keeps it deleted across reloads
        assertTrue(fresh.delete(RoutineStore.ID_NIGHTLY_DREAM))
        val reloaded = RoutineStore(file)
        assertEquals(null, reloaded.get(RoutineStore.ID_NIGHTLY_DREAM))

        // Upgrade migration: existing routines.json without marker auto-seeds Nightly Dream once
        val legacyDir = Files.createTempDirectory("aato-routines-legacy").toFile()
        legacyDir.deleteOnExit()
        val legacyFile = File(legacyDir, "routines.json")
        legacyFile.writeText(
            """[{"id":"morning-brief","name":"Morning Brief","description":"Brief","enabled":false,"triggerType":"DAILY_SCHEDULE","scheduleHour":8,"scheduleMinute":0,"promptTemplate":"Brief"}]""",
        )
        val migrated = RoutineStore(legacyFile)
        val migratedDream = migrated.get(RoutineStore.ID_NIGHTLY_DREAM)
        assertNotNull(migratedDream)
        assertTrue(migratedDream!!.enabled)
    }

    @Test
    fun utteranceFilterDropsParakeetFillersAndSupportsRunningStop() {
        assertEquals("", UtteranceFilter.clean("Uh."))
        assertEquals("", UtteranceFilter.clean("Hmm..."))
        assertEquals("", UtteranceFilter.clean("mm-hmm"))
        assertEquals("", UtteranceFilter.clean("a."))
        assertEquals("Yes", UtteranceFilter.clean("Yes"))
        assertEquals("Okay", UtteranceFilter.clean("Okay"))
        assertEquals("Open Gmail", UtteranceFilter.clean("Open Gmail"))

        assertFalse(UtteranceFilter.isQuickStopCommand("stop", agentRunning = false))
        assertTrue(UtteranceFilter.isQuickStopCommand("stop", agentRunning = true))
        assertTrue(UtteranceFilter.isQuickStopCommand("Cancel.", agentRunning = true))
        assertTrue(UtteranceFilter.isQuickStopCommand("stop aato", agentRunning = false))
    }
}
