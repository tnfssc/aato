package page.sharath.aato.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReliabilityFixesTest {

    @Test
    fun structuralSettleWaitsThroughSlow800msTransitionAndIgnoresClockChurn() {
        // Fake virtual clock simulating a realistic 800ms multi-frame screen transition (ticks every 150ms)
        // plus a slow initial 350ms backend delay where the UI hasn't changed yet.
        var clockMs = 1_000L
        val transitions = listOf(
            1_000L to "loading_0",
            1_350L to "loading_25pct",
            1_500L to "loading_50pct",
            1_650L to "loading_75pct",
            1_800L to "settled_final_screen",
        )
        val beforeDigest = "loading_0"
        val budget = StructuralUiSettle.budgetForAction("tap")

        val res = StructuralUiSettle.waitUntilSettled(
            budget = budget,
            beforeDigest = beforeDigest,
            nowMs = { clockMs },
            sleepMs = { dt -> clockMs += dt },
            observeDigest = { transitions.last { it.first <= clockMs }.second },
        )

        assertTrue("Expected slow 800ms screen transition to settle cleanly", res.settled)
        assertEquals("settled_final_screen", res.finalDigest)
        assertTrue(res.changedFromBefore)
        // Old fixed 320ms wait would have read at 1320ms ("loading_40pct") -> premature double-tap!
        assertTrue("Expected settle elapsed >= 800ms, got ${res.elapsedMs}ms", res.elapsedMs >= 800L)
        assertTrue("Expected settle elapsed <= maxWaitMs", res.elapsedMs <= budget.maxWaitMs)

        // Verify clock time churn does NOT break structural stability, while real % progress DOES change digest.
        val snap1 = SurfaceDriver.Snapshot(
            state = SurfaceDriver.SurfaceState("com.app", "Main", "App", 0, 1080, 2400, false),
            elements = listOf(
                SurfaceDriver.ElementInfo("@e1", "android.widget.TextView", "10:34 AM", bounds = SurfaceDriver.Bounds(20, 10, 200, 60)),
                SurfaceDriver.ElementInfo("@e2", "android.widget.TextView", "Syncing 40%", bounds = SurfaceDriver.Bounds(100, 500, 600, 560)),
            ),
            elapsedMs = 3.0,
            rawNodeCount = 2,
        )
        val snapClockChanged = snap1.copy(
            elements = listOf(
                snap1.elements[0].copy(text = "10:35 AM", focused = true),
                snap1.elements[1],
            ),
        )
        val snapPercentChanged = snap1.copy(
            elements = listOf(
                snap1.elements[0],
                snap1.elements[1].copy(text = "Syncing 100%"),
            ),
        )
        assertEquals(
            StructuralUiSettle.computeSnapshotDigest(snap1),
            StructuralUiSettle.computeSnapshotDigest(snapClockChanged),
        )
        assertNotEquals(
            StructuralUiSettle.computeSnapshotDigest(snap1),
            StructuralUiSettle.computeSnapshotDigest(snapPercentChanged),
        )
    }

    @Test
    fun structuralSettleFastScreenBeatsLegacy320msSleep() {
        // Screen updates at t=40ms with a window-state event -> should settle well under legacy 320ms.
        var clockMs = 1_000L
        val eventTimeMs = 1_040L
        val resWithEvent = StructuralUiSettle.waitUntilSettled(
            budget = StructuralUiSettle.budgetForAction("tap"),
            beforeDigest = "before_screen",
            nowMs = { clockMs },
            sleepMs = { dt -> clockMs += dt },
            lastEventChangeMs = { if (clockMs >= eventTimeMs) eventTimeMs else 0L },
            observeDigest = { if (clockMs >= eventTimeMs) "after_screen" else "before_screen" },
        )
        assertTrue(resWithEvent.settled)
        assertEquals("after_screen", resWithEvent.finalDigest)
        assertTrue(resWithEvent.changedFromBefore)
        assertTrue("Expected fast settle < 320ms with event, got ${resWithEvent.elapsedMs}ms", resWithEvent.elapsedMs < 320L)

        // Content-only fast change (no window event) should also settle faster than legacy 320ms.
        clockMs = 2_000L
        val resNoEvent = StructuralUiSettle.waitUntilSettled(
            budget = StructuralUiSettle.budgetForAction("tap"),
            beforeDigest = "before_screen",
            nowMs = { clockMs },
            sleepMs = { dt -> clockMs += dt },
            observeDigest = { if (clockMs >= 2_040L) "after_screen" else "before_screen" },
        )
        assertTrue(resNoEvent.settled)
        assertEquals("after_screen", resNoEvent.finalDigest)
        assertTrue("Expected fast settle < 320ms without event, got ${resNoEvent.elapsedMs}ms", resNoEvent.elapsedMs < 320L)
    }

    @Test
    fun midChainGuardAbortsOnSystemDialogAndUnexpectedSwitchWhileAllowingAutofillPopups() {
        val baseWin = MidChainGuard.WindowGuardState(
            activePackage = "com.shop.app",
            topWindowPackage = "com.shop.app",
            highestNonImeLayer = 10,
            hasSystemDialog = false,
            hasHigherLayerPopup = false,
            windowCount = 1,
        )
        val autofillOrDropdownPopup = baseWin.copy(
            topWindowPackage = "com.shop.app",
            highestNonImeLayer = 15,
            hasHigherLayerPopup = true,
            windowCount = 2,
        )
        val permissionDialog = baseWin.copy(
            topWindowPackage = "com.android.permissioncontroller",
            highestNonImeLayer = 25,
            hasSystemDialog = true,
            hasHigherLayerPopup = true,
            windowCount = 2,
        )
        val adBounce = baseWin.copy(
            activePackage = "com.android.chrome",
            topWindowPackage = "com.android.chrome",
        )

        val tapCmd = listOf("phone", "tap", "@e4")
        val typeCmd = listOf("phone", "type", "@focused", "hello")
        val tapTextCmd = listOf("phone", "tap_text", "Confirm")
        val openCmd = listOf("phone", "open", "Settings")

        // App-internal popup (e.g. Autofill dropdown after tapping EditText) must NOT abort typing.
        assertNull(MidChainGuard.evaluateStepTransition(tapCmd, typeCmd, baseWin, autofillOrDropdownPopup))

        // System permission dialog even after `phone open` -> MUST abort before typing/tapping.
        val permAbort = MidChainGuard.evaluateStepTransition(openCmd, typeCmd, baseWin, permissionDialog)
        assertTrue(permAbort is MidChainGuard.AbortReason.SystemDialogAppeared)

        // Unexpected bounce to Chrome after `phone tap` before blind `phone type` -> MUST abort.
        val bounceAbort = MidChainGuard.evaluateStepTransition(tapCmd, typeCmd, baseWin, adBounce)
        assertTrue(bounceAbort is MidChainGuard.AbortReason.UnexpectedPackageSwitch)

        // Package switch before self-checking `phone tap_text` (e.g. share sheet) -> allowed.
        assertNull(MidChainGuard.evaluateStepTransition(tapCmd, tapTextCmd, baseWin, adBounce))

        // Intentional app switch via `phone open` (no system dialog) -> allowed to continue.
        assertNull(MidChainGuard.evaluateStepTransition(openCmd, typeCmd, baseWin, adBounce))

        // Normal screen without interruption -> allowed to continue.
        assertNull(MidChainGuard.evaluateStepTransition(tapCmd, typeCmd, baseWin, baseWin))

        // Unfocused SystemUI floating overlay (e.g. PiP controls) must NOT classify as blocking system dialog,
        // so `phone tap @ePip && phone wait 350 && phone tap_text "Close" --snap` completes without abort.
        assertFalse(MidChainGuard.isBlockingSystemDialog(ScreenTreePruner.WindowKind.SYSTEM, "com.android.systemui", isFocused = false))
        assertTrue(MidChainGuard.isBlockingSystemDialog(ScreenTreePruner.WindowKind.SYSTEM, "com.android.systemui", isFocused = true))
        assertTrue(MidChainGuard.isBlockingSystemDialog(ScreenTreePruner.WindowKind.SYSTEM, "com.android.permissioncontroller", isFocused = false))
        val pipMenuAppeared = baseWin.copy(
            topWindowPackage = "com.android.systemui",
            highestNonImeLayer = 25,
            hasSystemDialog = MidChainGuard.isBlockingSystemDialog(ScreenTreePruner.WindowKind.SYSTEM, "com.android.systemui", isFocused = false),
            hasHigherLayerPopup = true,
            windowCount = 2,
        )
        assertNull(MidChainGuard.evaluateStepTransition(listOf("phone", "wait", "350"), listOf("phone", "tap_text", "Close", "--snap"), baseWin, pipMenuAppeared))
    }

    @Test
    fun liveTargetResolverSnapsOffTargetClicksToNearbyButtonAndIgnoresScrollableContainers() {
        val recyclerView = SurfaceDriver.ElementInfo(
            ref = "@e1",
            className = "androidx.recyclerview.widget.RecyclerView",
            text = "",
            bounds = SurfaceDriver.Bounds(0, 200, 1080, 2200),
            clickable = false,
            scrollable = true,
            windowLayer = 10,
        )
        val saveBtn = SurfaceDriver.ElementInfo(
            ref = "@e2",
            className = "android.widget.Button",
            text = "Save",
            viewId = "com.app:id/btn_save",
            bounds = SurfaceDriver.Bounds(432, 1140, 648, 1260), // norm x: 400..600, y: 475..525
            clickable = true,
            enabled = true,
            windowLayer = 10,
            stableUid = "u_001122334455",
        )
        val elements = listOf(recyclerView, saveBtn)

        // Slightly off-target tap at (640, 500) -> 40 norm units right of Save button -> snaps cleanly to Save, NEVER to RecyclerView!
        val snapped = LiveTargetResolver.snapCoordinate(640, 500, elements, 1080, 2400)
        assertNotNull(snapped)
        assertEquals(LiveTargetResolver.SnapStrategy.NEAREST_INTERACTIVE, snapped!!.strategy)
        assertEquals("@e2", snapped.element.ref)
        assertEquals(540, snapped.pixelCenterX)
        assertEquals(1200, snapped.pixelCenterY)

        // Exact hit inside Save button -> EXACT_HIT (keeps caller's coordinates untouched).
        val exactHit = LiveTargetResolver.snapCoordinate(500, 500, elements, 1080, 2400)
        assertNotNull(exactHit)
        assertEquals(LiveTargetResolver.SnapStrategy.EXACT_HIT, exactHit!!.strategy)

        // Tap far away on empty canvas at (100, 100) -> returns null so raw tap passes through untouched.
        assertNull(LiveTargetResolver.snapCoordinate(100, 100, elements, 1080, 2400))

        // Drifted ref recovery by stableUid even when ref index changed from @e2 to @e9.
        val shiftedBtn = saveBtn.copy(ref = "@e9", bounds = SurfaceDriver.Bounds(432, 1340, 648, 1460))
        val recovered = LiveTargetResolver.resolveDriftedRef("u_001122334455", "btn_save", "Save", listOf(recyclerView, shiftedBtn), 1080, 2400)
        assertNotNull(recovered)
        assertEquals(LiveTargetResolver.SnapStrategy.STABLE_UID, recovered!!.strategy)
        assertEquals(1400, recovered.pixelCenterY)

        // Direct tap on a DISABLED button MUST return EXACT_HIT and never snap sideways onto an enabled neighbor!
        val disabledSave = SurfaceDriver.ElementInfo(
            ref = "@e10",
            className = "android.widget.Button",
            text = "Save",
            bounds = SurfaceDriver.Bounds(540, 2000, 900, 2120), // norm x: 500..833, y: 833..883
            clickable = true,
            enabled = false,
            windowLayer = 10,
        )
        val enabledDelete = SurfaceDriver.ElementInfo(
            ref = "@e11",
            className = "android.widget.Button",
            text = "Delete",
            bounds = SurfaceDriver.Bounds(140, 2000, 500, 2120), // norm x: 130..463 (37 norm units away!)
            clickable = true,
            enabled = true,
            windowLayer = 10,
        )
        val disabledTap = LiveTargetResolver.snapCoordinate(600, 860, listOf(disabledSave, enabledDelete), 1080, 2400)
        assertNotNull(disabledTap)
        assertEquals(LiveTargetResolver.SnapStrategy.EXACT_HIT, disabledTap!!.strategy)
        assertEquals("@e10", disabledTap.element.ref)

        // Repeated list "Delete" buttons with identical stableUid/viewId/label must NOT hijack Row 1 when Row 4 scrolled off-screen!
        val row1Delete = SurfaceDriver.ElementInfo(
            ref = "@e21",
            className = "android.widget.Button",
            text = "Delete",
            viewId = "com.app:id/btn_delete",
            bounds = SurfaceDriver.Bounds(860, 300, 1020, 420),
            clickable = true,
            stableUid = "u_same_delete",
        )
        val row2Delete = row1Delete.copy(ref = "@e22", bounds = SurfaceDriver.Bounds(860, 600, 1020, 720))
        val row4OldBounds = SurfaceDriver.Bounds(860, 1400, 1020, 1520)
        assertNull(
            LiveTargetResolver.resolveDriftedRef(
                expectedUid = "u_same_delete",
                expectedViewId = "com.app:id/btn_delete",
                expectedLabel = "Delete",
                liveElements = listOf(row1Delete, row2Delete),
                screenWidth = 1080,
                screenHeight = 2400,
                expectedBounds = row4OldBounds,
            ),
        )
    }

    @Test
    fun benchmarkStructuralSettleAndReliabilityOutcomes() {
        // Compare fixed 320ms wait vs StructuralUiSettle across 10 simulated slow screens (400ms..1100ms).
        var fixed320Premature = 0
        var structuralPremature = 0
        val delays = listOf(100L, 180L, 250L, 420L, 550L, 680L, 760L, 850L, 950L, 1080L)
        for (delay in delays) {
            if (320L < delay) fixed320Premature++
            var now = 0L
            val res = StructuralUiSettle.waitUntilSettled(
                budget = StructuralUiSettle.budgetForAction("tap"),
                beforeDigest = "before",
                nowMs = { now },
                sleepMs = { dt -> now += dt },
                observeDigest = { if (now < delay) "in_flight_$now" else "settled_done" },
            )
            if (res.finalDigest != "settled_done") structuralPremature++
        }
        println("PR3_BENCHMARK scenarios=${delays.size} fixed320_premature=$fixed320Premature structural_premature=$structuralPremature")
        assertEquals(7, fixed320Premature)
        assertEquals(0, structuralPremature)
    }
}
