package page.sharath.aato.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import page.sharath.aato.core.WindowScreenshotPlanner.RectI
import page.sharath.aato.core.WindowScreenshotPlanner.ScreenshotPlan
import page.sharath.aato.core.WindowScreenshotPlanner.WindowSpec
import page.sharath.aato.core.WindowScreenshotPlanner.WindowType

class WindowScreenshotPlannerTest {
    private val displayW = 1080
    private val displayH = 2400

    @Test
    fun overlappingFullScreenAppStatusBarAndDockedImeNeverExceedFullArea() {
        val windows = listOf(
            WindowSpec(1, WindowType.APPLICATION, 1, 0, RectI(0, 0, 1080, 2400), "com.android.settings"),
            WindowSpec(2, WindowType.SYSTEM, 2, 0, RectI(0, 0, 1080, 136), "com.android.systemui"),
            WindowSpec(3, WindowType.INPUT_METHOD, 3, 0, RectI(0, 1517, 1080, 2400), "com.google.android.inputmethod.latin"),
            WindowSpec(4, WindowType.SYSTEM, 4, 0, RectI(0, 2337, 1080, 2400), "com.android.systemui"),
        )
        val plan = WindowScreenshotPlanner.plan(windows, displayW, displayH, 0, maxWidth = 540)
        assertTrue(plan is ScreenshotPlan.UseWindowComposite)
        val composite = plan as ScreenshotPlan.UseWindowComposite
        assertEquals(1.0, composite.coverageRatio, 1e-6)
        assertEquals(540, composite.targetWidth)
        assertEquals(1200, composite.targetHeight)
        assertEquals(listOf(1, 2, 3, 4), composite.windows.map { it.id })
    }

    @Test
    fun overlappingHalfScreenDialogsFallBackWhenUnionIsBelowThreshold() {
        val windows = listOf(
            WindowSpec(10, WindowType.APPLICATION, 1, 0, RectI(0, 400, 1080, 1600), "com.example.app"),
            WindowSpec(11, WindowType.APPLICATION, 2, 0, RectI(0, 640, 1080, 1840), "com.example.app"),
        )
        val plan = WindowScreenshotPlanner.plan(windows, displayW, displayH, 0, maxWidth = 540)
        assertTrue(plan is ScreenshotPlan.FallbackToDisplay)
        val fallback = plan as ScreenshotPlan.FallbackToDisplay
        assertEquals("coverage_below_threshold", fallback.reason)
        assertEquals(0.60, fallback.coverageRatio, 1e-6)
    }

    @Test
    fun splitScreenPairWithSystemBarsPassesAndSortsBackToFront() {
        val windows = listOf(
            WindowSpec(30, WindowType.SYSTEM, 30, 0, RectI(0, 0, 1080, 120), "com.android.systemui"),
            WindowSpec(22, WindowType.APPLICATION, 12, 0, RectI(0, 1210, 1080, 2337), "com.example.bottom"),
            WindowSpec(21, WindowType.APPLICATION, 10, 0, RectI(0, 120, 1080, 1190), "com.example.top"),
            WindowSpec(25, WindowType.SPLIT_SCREEN_DIVIDER, 20, 0, RectI(0, 1190, 1080, 1210), "com.android.systemui"),
            WindowSpec(31, WindowType.SYSTEM, 31, 0, RectI(0, 2337, 1080, 2400), "com.android.systemui"),
        )
        val plan = WindowScreenshotPlanner.plan(windows, displayW, displayH, 0, maxWidth = 540)
        assertTrue(plan is ScreenshotPlan.UseWindowComposite)
        val composite = plan as ScreenshotPlan.UseWindowComposite
        assertTrue(composite.coverageRatio >= 0.99)
        assertEquals(listOf(21, 22, 30, 31), composite.windows.map { it.id })
    }

    @Test
    fun partialModalDialogFallsBackToDisplayCapture() {
        val windows = listOf(
            WindowSpec(5, WindowType.APPLICATION, 10, 0, RectI(80, 820, 1000, 1540), "com.google.android.permissioncontroller"),
            WindowSpec(6, WindowType.SYSTEM, 20, 0, RectI(0, 0, 1080, 120), "com.android.systemui"),
            WindowSpec(7, WindowType.SYSTEM, 21, 0, RectI(0, 2337, 1080, 2400), "com.android.systemui"),
        )
        val plan = WindowScreenshotPlanner.plan(windows, displayW, displayH, 0, maxWidth = 540)
        assertTrue(plan is ScreenshotPlan.FallbackToDisplay)
        val fallback = plan as ScreenshotPlan.FallbackToDisplay
        assertEquals("coverage_below_threshold", fallback.reason)
        assertTrue(fallback.coverageRatio < 0.45)
    }

    @Test
    fun accessibilityOverlaysDividersAndOtherDisplaysAreExcluded() {
        val windows = listOf(
            WindowSpec(1, WindowType.ACCESSIBILITY_OVERLAY, 100, 0, RectI(0, 0, 1080, 2400), "page.sharath.aato.dev"),
            WindowSpec(2, WindowType.SPLIT_SCREEN_DIVIDER, 50, 0, RectI(0, 1180, 1080, 1220), "com.android.systemui"),
            WindowSpec(3, WindowType.APPLICATION, 1, 2, RectI(0, 0, 1080, 2400), "com.example.virtual"),
        )
        val plan = WindowScreenshotPlanner.plan(windows, displayW, displayH, 0, maxWidth = 540)
        assertTrue(plan is ScreenshotPlan.FallbackToDisplay)
        val fallback = plan as ScreenshotPlan.FallbackToDisplay
        assertEquals("no_eligible_windows", fallback.reason)
        assertEquals(0.0, fallback.coverageRatio, 1e-6)
    }

    @Test
    fun dockedGboardOversizedBufferBottomAlignsToBounds() {
        val ime = WindowSpec(
            id = 40,
            type = WindowType.INPUT_METHOD,
            layer = 15,
            displayId = 0,
            bounds = RectI(0, 1517, 1080, 2400),
            packageName = "com.google.android.inputmethod.latin",
        )
        val placed = WindowScreenshotPlanner.computePlacement(
            window = ime,
            bufferWidth = 1080,
            bufferHeight = 2264,
            displayWidth = displayW,
            displayHeight = displayH,
        )
        assertEquals(RectI(0, 136, 1080, 2400), placed)
    }

    @Test
    fun floatingGboardFullWidthSurfaceAndTightBufferPlaceAccurately() {
        val floatingIme = WindowSpec(
            id = 41,
            type = WindowType.INPUT_METHOD,
            layer = 15,
            displayId = 0,
            bounds = RectI(200, 1100, 950, 1750),
            packageName = "com.google.android.inputmethod.latin",
        )
        val fullWidthPlaced = WindowScreenshotPlanner.computePlacement(
            window = floatingIme,
            bufferWidth = 1080,
            bufferHeight = 2264,
            displayWidth = displayW,
            displayHeight = displayH,
        )
        assertEquals(RectI(0, 136, 1080, 2400), fullWidthPlaced)

        val tightPlaced = WindowScreenshotPlanner.computePlacement(
            window = floatingIme,
            bufferWidth = 750,
            bufferHeight = 650,
            displayWidth = displayW,
            displayHeight = displayH,
        )
        assertEquals(RectI(200, 1100, 950, 1750), tightPlaced)
    }

    @Test
    fun dialogBufferWithDropShadowInsetsCentersAroundWindowBounds() {
        val dialog = WindowSpec(
            id = 50,
            type = WindowType.APPLICATION,
            layer = 10,
            displayId = 0,
            bounds = RectI(28, 900, 1052, 1413),
            packageName = "com.example.app",
        )
        val placed = WindowScreenshotPlanner.computePlacement(
            window = dialog,
            bufferWidth = 1192,
            bufferHeight = 681,
            displayWidth = displayW,
            displayHeight = displayH,
        )
        assertEquals(RectI(-56, 816, 1136, 1497), placed)
    }

    @Test
    fun mapToTargetRectProjectsFullScreenAndSplitScreenIntoScaledSpace() {
        val full = WindowScreenshotPlanner.mapToTargetRect(
            screenRect = RectI(0, 0, 1080, 2400),
            displayWidth = displayW,
            displayHeight = displayH,
            targetWidth = 540,
            targetHeight = 1200,
        )
        assertEquals(0f, full.left, 1e-4f)
        assertEquals(0f, full.top, 1e-4f)
        assertEquals(540f, full.right, 1e-4f)
        assertEquals(1200f, full.bottom, 1e-4f)

        val bottomPane = WindowScreenshotPlanner.mapToTargetRect(
            screenRect = RectI(0, 1210, 1080, 2337),
            displayWidth = displayW,
            displayHeight = displayH,
            targetWidth = 540,
            targetHeight = 1200,
        )
        assertEquals(0f, bottomPane.left, 1e-4f)
        assertEquals(605f, bottomPane.top, 1e-4f)
        assertEquals(540f, bottomPane.right, 1e-4f)
        assertEquals(1168.5f, bottomPane.bottom, 1e-4f)
    }

    @Test
    fun thinSystemBarChromeOnlyMatchesTopAndBottomSystemBars() {
        val statusBar = WindowSpec(1, WindowType.SYSTEM, 20, 0, RectI(0, 0, 1080, 136), "com.android.systemui")
        val navBar = WindowSpec(2, WindowType.SYSTEM, 21, 0, RectI(0, 2337, 1080, 2400), "com.android.systemui")
        val notifShade = WindowSpec(3, WindowType.SYSTEM, 25, 0, RectI(0, 0, 1080, 2400), "com.android.systemui")
        val volumePanel = WindowSpec(4, WindowType.SYSTEM, 26, 0, RectI(900, 600, 1060, 1400), "com.android.systemui")
        val pipMenuCorner = WindowSpec(6, WindowType.SYSTEM, 27, 0, RectI(620, 2110, 1060, 2360), "com.android.systemui")
        val appWin = WindowSpec(5, WindowType.APPLICATION, 1, 0, RectI(0, 0, 1080, 100), "com.example.app")

        assertTrue(WindowScreenshotPlanner.isThinSystemBarChrome(statusBar, displayW, displayH))
        assertTrue(WindowScreenshotPlanner.isThinSystemBarChrome(navBar, displayW, displayH))
        assertTrue(!WindowScreenshotPlanner.isThinSystemBarChrome(notifShade, displayW, displayH))
        assertTrue(!WindowScreenshotPlanner.isThinSystemBarChrome(volumePanel, displayW, displayH))
        assertTrue(!WindowScreenshotPlanner.isThinSystemBarChrome(pipMenuCorner, displayW, displayH))
        assertTrue(!WindowScreenshotPlanner.isThinSystemBarChrome(appWin, displayW, displayH))
    }

    @Test
    fun invalidBoundsNoUpscaleFullDisplayBufferAndEqualLayerTieBreak() {
        val app = WindowSpec(1, WindowType.APPLICATION, 5, 0, RectI(0, 0, 480, 800), "com.example.app")
        val invalid = WindowScreenshotPlanner.plan(listOf(app), 0, 800, 0, 540)
        assertTrue(invalid is ScreenshotPlan.FallbackToDisplay)
        assertEquals("invalid_display_bounds", (invalid as ScreenshotPlan.FallbackToDisplay).reason)

        val noUpscale = WindowScreenshotPlanner.plan(listOf(app), 480, 800, 0, 540)
        assertTrue(noUpscale is ScreenshotPlan.UseWindowComposite)
        val noUpscalePlan = noUpscale as ScreenshotPlan.UseWindowComposite
        assertEquals(480, noUpscalePlan.targetWidth)
        assertEquals(800, noUpscalePlan.targetHeight)

        val smallerBounds = WindowSpec(2, WindowType.APPLICATION, 5, 0, RectI(0, 120, 1080, 2337), "com.example.app")
        assertEquals(
            RectI(0, 0, 1080, 2400),
            WindowScreenshotPlanner.computePlacement(smallerBounds, 1080, 2400, displayW, displayH),
        )

        val tieA = WindowSpec(9, WindowType.APPLICATION, 10, 0, RectI(0, 0, 1080, 1200), "com.example.a")
        val tieB = WindowSpec(3, WindowType.APPLICATION, 10, 0, RectI(0, 1200, 1080, 2400), "com.example.b")
        val tiedPlan = WindowScreenshotPlanner.plan(listOf(tieA, tieB), displayW, displayH, 0, 540) as ScreenshotPlan.UseWindowComposite
        assertEquals(listOf(3, 9), tiedPlan.windows.map { it.id })
    }
}
