package page.sharath.aato.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StructuralUiSettleTest {

    @Test
    fun waitUntilSettledObservedWaitsPastLoadingOnlySpinnerBeforeSettling() {
        var clockMs = 1_000L
        val res = StructuralUiSettle.waitUntilSettledObserved(
            budget = StructuralUiSettle.budgetForAction("tap"),
            beforeDigest = "initial_button",
            nowMs = { clockMs },
            sleepMs = { dt -> clockMs += dt },
            observe = {
                when {
                    clockMs < 1_700L -> StructuralUiSettle.DigestObservation(
                        digest = "spinner_screen",
                        packageName = "com.shop.app",
                        interactiveCount = 0,
                        meaningfulCount = 1,
                        hasLoadingIndicator = true,
                    )
                    else -> StructuralUiSettle.DigestObservation(
                        digest = "deals_loaded",
                        packageName = "com.shop.app",
                        interactiveCount = 2,
                        meaningfulCount = 8,
                        hasLoadingIndicator = false,
                    )
                }
            },
        )
        assertTrue("Expected settle after spinner finishes", res.settled)
        assertEquals("deals_loaded", res.finalDigest)
        assertTrue("Must not settle prematurely during 700ms spinner (elapsed=${res.elapsedMs})", res.elapsedMs >= 700L)
    }

    @Test
    fun waitForAppLaunchNavigatesColdStartSplashAndSpinnerThenSettles() {
        var clockMs = 0L
        val res = StructuralUiSettle.waitForAppLaunch(
            targetPackage = "com.food.app",
            budget = StructuralUiSettle.LaunchBudget(
                targetAppearTimeoutMs = 3_500L,
                totalTimeoutMs = 6_000L,
                pollIntervalMs = 75L,
                postReadyQuietMs = 180L,
                postReadyMaxMs = 900L,
            ),
            nowMs = { clockMs },
            sleepMs = { dt -> clockMs += dt },
            observe = {
                when {
                    // 0..750ms: still on aato / launcher while process starts
                    clockMs < 750L -> StructuralUiSettle.DigestObservation(
                        digest = "aato_chat",
                        packageName = "page.sharath.aato",
                        interactiveCount = 3,
                        meaningfulCount = 5,
                    )
                    // 750..1650ms: target app logo-only splash (0 interactive, 0 meaningful text)
                    clockMs < 1_650L -> StructuralUiSettle.DigestObservation(
                        digest = "food_splash",
                        packageName = "com.food.app",
                        interactiveCount = 0,
                        meaningfulCount = 0,
                    )
                    // 1650..2750ms: target app loading spinner (0 interactive)
                    clockMs < 2_750L -> StructuralUiSettle.DigestObservation(
                        digest = "food_spinner",
                        packageName = "com.food.app",
                        interactiveCount = 0,
                        meaningfulCount = 1,
                        hasLoadingIndicator = true,
                    )
                    // 2750ms+: real interactive feed mounted
                    else -> StructuralUiSettle.DigestObservation(
                        digest = "food_feed",
                        packageName = "com.food.app",
                        interactiveCount = 4,
                        meaningfulCount = 9,
                    )
                }
            },
        )
        assertTrue(res.targetReached)
        assertTrue(res.ready)
        assertTrue(res.settled)
        assertEquals("ready_settled", res.stage)
        assertEquals("com.food.app", res.finalPackage)
        assertTrue("Expected wait >= 2750ms, got ${res.elapsedMs}", res.elapsedMs >= 2_750L)
        assertTrue("Expected prompt settle <= 3300ms, got ${res.elapsedMs}", res.elapsedMs <= 3_300L)
    }

    @Test
    fun waitForAppLaunchExitsFastOnWarmLaunchAndRespectsCancellation() {
        var clockMs = 0L
        val warm = StructuralUiSettle.waitForAppLaunch(
            targetPackage = "com.fast.app",
            nowMs = { clockMs },
            sleepMs = { dt -> clockMs += dt },
            observe = {
                StructuralUiSettle.DigestObservation(
                    digest = "fast_ready",
                    packageName = "com.fast.app",
                    interactiveCount = 5,
                    meaningfulCount = 10,
                )
            },
        )
        assertTrue(warm.settled)
        assertEquals("ready_settled", warm.stage)
        assertTrue("Expected warm launch <= 350ms, got ${warm.elapsedMs}", warm.elapsedMs <= 350L)

        var cancelled = false
        var cClock = 0L
        val cancelRes = StructuralUiSettle.waitForAppLaunch(
            targetPackage = "com.never.app",
            isCancelled = { cancelled },
            nowMs = { cClock },
            sleepMs = { dt ->
                cClock += dt
                if (cClock >= 150L) cancelled = true
            },
            observe = {
                StructuralUiSettle.DigestObservation(digest = "launcher", packageName = "com.launcher")
            },
        )
        assertFalse(cancelRes.targetReached)
        assertEquals("cancelled", cancelRes.stage)
    }

    @Test
    fun progressBarStateDescChurnDoesNotMutateDigest() {
        val base = StructuralUiSettle.DigestNode(
            windowType = "APPLICATION",
            windowLayer = 1,
            className = "android.widget.ProgressBar",
            viewId = "id/pb",
            text = "",
            contentDesc = "",
            stateDesc = "12%",
            normLeft = 0,
            normTop = 100,
            normRight = 1000,
            normBottom = 120,
            clickable = false,
            editable = false,
            scrollable = false,
            checkable = false,
            checked = false,
            enabled = true,
        )
        val d1 = StructuralUiSettle.computeNodesDigest("com.app", listOf(base))
        val d2 = StructuralUiSettle.computeNodesDigest("com.app", listOf(base.copy(stateDesc = "78%")))
        assertEquals(d1, d2)

        val chrono = base.copy(
            className = "android.widget.Chronometer",
            text = "00:12",
            contentDesc = "12 seconds",
            stateDesc = "",
        )
        assertEquals(
            StructuralUiSettle.computeNodesDigest("com.app", listOf(chrono)),
            StructuralUiSettle.computeNodesDigest("com.app", listOf(chrono.copy(text = "00:45", contentDesc = "45 seconds"))),
        )
    }

    @Test
    fun tickerWithInteractiveButtonsDoesNotBlockSettle() {
        var clockMs = 1_000L
        val res = StructuralUiSettle.waitUntilSettledObserved(
            budget = StructuralUiSettle.budgetForAction("tap"),
            beforeDigest = "before",
            nowMs = { clockMs },
            sleepMs = { dt -> clockMs += dt },
            lastEventChangeMs = { 1_020L },
            observe = {
                StructuralUiSettle.DigestObservation(
                    digest = "after_stable",
                    packageName = "com.app",
                    interactiveCount = 4,
                    meaningfulCount = 10,
                    hasLoadingIndicator = true,
                )
            },
        )
        assertTrue("Expected settle when interactive content is present alongside a progress bar", res.settled)
        assertTrue("Expected fast settle < 400ms, got ${res.elapsedMs}ms", res.elapsedMs < 400L)
    }
}
