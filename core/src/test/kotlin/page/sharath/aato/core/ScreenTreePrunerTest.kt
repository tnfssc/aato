package page.sharath.aato.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenTreePrunerTest {
    private var idSeq = 1L
    private fun nextId(): Long = idSeq++

    private fun legacyRawDfs400(windows: List<ScreenTreePruner.RawWindow>, sw: Int, sh: Int): SurfaceDriver.Snapshot {
        val out = mutableListOf<SurfaceDriver.ElementInfo>()
        var refIdx = 0
        for (win in windows) {
            if (win.kind == ScreenTreePruner.WindowKind.ACCESSIBILITY_OVERLAY) continue
            val root = win.root ?: continue
            val stack = ArrayDeque<ScreenTreePruner.RawScreenNode>()
            stack.addLast(root)
            while (stack.isNotEmpty()) {
                val n = stack.removeLast()
                for (c in n.children.size - 1 downTo 0) stack.addLast(n.children[c])
                if (!n.visibleToUser) continue
                val l = n.bounds.left.coerceIn(0, sw)
                val t = n.bounds.top.coerceIn(0, sh)
                val r = n.bounds.right.coerceIn(0, sw)
                val b = n.bounds.bottom.coerceIn(0, sh)
                if (r - l < 4 || b - t < 4) continue
                val txt = n.text.ifEmpty { n.hint }
                val hasLabel = txt.isNotEmpty() || n.contentDesc.isNotEmpty()
                val meaningful = n.editable || n.checkable || n.scrollable ||
                    (n.clickable && (hasLabel || n.viewId.isNotEmpty() || n.children.isEmpty()))
                if (!meaningful && !hasLabel) continue
                if (r - l > sw * 0.92 && b - t > sh * 0.85 && !n.scrollable && !hasLabel && !n.editable) continue
                refIdx++
                out.add(
                    SurfaceDriver.ElementInfo(
                        ref = "@e$refIdx",
                        className = n.className,
                        text = txt,
                        contentDesc = n.contentDesc,
                        viewId = n.viewId,
                        bounds = SurfaceDriver.Bounds(l, t, r, b),
                        clickable = n.clickable,
                        editable = n.editable,
                        scrollable = n.scrollable,
                        checkable = n.checkable,
                        checked = n.checked,
                    ),
                )
                if (out.size >= 400) break
            }
        }
        val state = SurfaceDriver.SurfaceState("com.demo", "Main", "Demo", 0, sw, sh, false)
        return SurfaceDriver.Snapshot(state, out, 5.0, out.size)
    }

    @Test
    fun collapsesClickableCardChildrenWhilePreservingNestedInteractiveControls() {
        val card = ScreenTreePruner.RawScreenNode(
            identityHash = nextId(),
            className = "android.widget.LinearLayout",
            viewId = "com.android.settings:id/row_dark_theme",
            bounds = SurfaceDriver.Bounds(0, 600, 1080, 760),
            clickable = true,
            children = listOf(
                ScreenTreePruner.RawScreenNode(
                    identityHash = nextId(),
                    className = "android.widget.TextView",
                    text = "Dark theme",
                    bounds = SurfaceDriver.Bounds(48, 620, 600, 680),
                ),
                ScreenTreePruner.RawScreenNode(
                    identityHash = nextId(),
                    className = "android.widget.TextView",
                    text = "Will never turn off automatically",
                    bounds = SurfaceDriver.Bounds(48, 685, 760, 735),
                ),
                // Duplicate subtitle that repeats title should not bloat the card label.
                ScreenTreePruner.RawScreenNode(
                    identityHash = nextId(),
                    className = "android.widget.TextView",
                    text = "Dark theme",
                    bounds = SurfaceDriver.Bounds(48, 620, 600, 680),
                ),
                ScreenTreePruner.RawScreenNode(
                    identityHash = nextId(),
                    className = "android.widget.Switch",
                    viewId = "android:id/switch_widget",
                    bounds = SurfaceDriver.Bounds(900, 640, 1032, 720),
                    clickable = true,
                    checkable = true,
                    checked = true,
                ),
            ),
        )
        val win = ScreenTreePruner.RawWindow(
            windowId = 1,
            packageName = "com.android.settings",
            kind = ScreenTreePruner.WindowKind.APPLICATION,
            layer = 10,
            isActive = true,
            isFocused = true,
            root = card,
        )

        val res = ScreenTreePruner.prune(listOf(win), 1080, 2400)
        // Only 2 elements emitted: the merged clickable card + its nested Switch (4 raw -> 2).
        assertEquals(2, res.elements.size)
        val cardEl = res.elements[0].element
        val switchEl = res.elements[1].element
        assertEquals("Dark theme · Will never turn off automatically", cardEl.text)
        assertTrue(switchEl.checkable && switchEl.checked)
        assertEquals(3, res.stats.collapsedCardChildren)
    }

    @Test
    fun priorityBudgetProtectsBottomButtonsFromListStarvation() {
        val listCards = (1..120).map { idx ->
            val y = 200 + (idx % 12) * 140
            ScreenTreePruner.RawScreenNode(
                identityHash = nextId(),
                className = "android.widget.FrameLayout",
                viewId = "com.shop:id/item_$idx",
                bounds = SurfaceDriver.Bounds(24, y, 1056, y + 120),
                clickable = true,
                children = listOf(
                    ScreenTreePruner.RawScreenNode(
                        identityHash = nextId(),
                        className = "android.widget.TextView",
                        text = "Product Item #$idx",
                        bounds = SurfaceDriver.Bounds(40, y + 10, 700, y + 55),
                    ),
                    ScreenTreePruner.RawScreenNode(
                        identityHash = nextId(),
                        className = "android.widget.TextView",
                        text = "In stock · Free delivery",
                        bounds = SurfaceDriver.Bounds(40, y + 60, 700, y + 105),
                    ),
                    ScreenTreePruner.RawScreenNode(
                        identityHash = nextId(),
                        className = "android.widget.TextView",
                        text = "$${idx + 9}.99",
                        bounds = SurfaceDriver.Bounds(820, y + 20, 1020, y + 70),
                    ),
                ),
            )
        }
        val bottomPayBtn = ScreenTreePruner.RawScreenNode(
            identityHash = nextId(),
            className = "android.widget.Button",
            text = "Proceed to Checkout",
            viewId = "com.shop:id/btn_checkout",
            bounds = SurfaceDriver.Bounds(48, 2180, 1032, 2320),
            clickable = true,
            enabled = true,
        )
        val root = ScreenTreePruner.RawScreenNode(
            identityHash = nextId(),
            className = "android.widget.LinearLayout",
            bounds = SurfaceDriver.Bounds(0, 0, 1080, 2400),
            children = listCards + bottomPayBtn,
        )
        val win = ScreenTreePruner.RawWindow(
            windowId = 1,
            packageName = "com.shop",
            kind = ScreenTreePruner.WindowKind.APPLICATION,
            layer = 10,
            isActive = true,
            isFocused = true,
            root = root,
        )

        val legacy = legacyRawDfs400(listOf(win), 1080, 2400)
        // Legacy 400-node DFS fills up on the first 100 cards x 4 nodes = 400 and STARVES the bottom checkout button!
        assertFalse(legacy.elements.any { it.text == "Proceed to Checkout" })

        val pruned = ScreenTreePruner.prune(listOf(win), 1080, 2400)
        assertTrue(pruned.elements.size <= ScreenTreePruner.DEFAULT_MAX_INTERACTIVE + ScreenTreePruner.DEFAULT_MAX_CONTEXT)
        assertTrue(pruned.elements.any { it.element.text == "Proceed to Checkout" })
    }

    @Test
    fun skipsImeKeyboardWindowButPreservesGboardSettingsAppAndHigherLayerDialogs() {
        val appWin = ScreenTreePruner.RawWindow(
            windowId = 1,
            packageName = "com.google.android.inputmethod.latin",
            kind = ScreenTreePruner.WindowKind.APPLICATION,
            layer = 10,
            isActive = true,
            isFocused = true,
            root = ScreenTreePruner.RawScreenNode(
                identityHash = nextId(),
                className = "android.widget.TextView",
                text = "Gboard Settings",
                bounds = SurfaceDriver.Bounds(40, 120, 600, 200),
                clickable = true,
            ),
        )
        val imeKeys = (1..26).map { idx ->
            ScreenTreePruner.RawScreenNode(
                identityHash = nextId(),
                className = "android.widget.Button",
                text = ('a' + idx - 1).toString(),
                bounds = SurfaceDriver.Bounds((idx % 10) * 100, 1700 + (idx / 10) * 140, (idx % 10) * 100 + 95, 1820 + (idx / 10) * 140),
                clickable = true,
            )
        }
        val imeWin = ScreenTreePruner.RawWindow(
            windowId = 2,
            packageName = "com.google.android.inputmethod.latin",
            kind = ScreenTreePruner.WindowKind.INPUT_METHOD,
            layer = 20,
            root = ScreenTreePruner.RawScreenNode(
                identityHash = nextId(),
                className = "android.widget.FrameLayout",
                bounds = SurfaceDriver.Bounds(0, 1600, 1080, 2400),
                children = imeKeys,
            ),
        )
        val dialogWin = ScreenTreePruner.RawWindow(
            windowId = 3,
            packageName = "com.android.permissioncontroller",
            kind = ScreenTreePruner.WindowKind.SYSTEM,
            layer = 30,
            isFocused = true,
            root = ScreenTreePruner.RawScreenNode(
                identityHash = nextId(),
                className = "android.widget.Button",
                text = "Allow",
                bounds = SurfaceDriver.Bounds(200, 1300, 880, 1420),
                clickable = true,
            ),
        )

        val res = ScreenTreePruner.prune(listOf(appWin, imeWin, dialogWin), 1080, 2400)
        assertTrue(res.stats.imeWindowSkipped)
        assertTrue(res.hasHigherLayerPopup)
        assertEquals("Allow", res.elements.first().element.text)
        assertTrue(res.elements.any { it.element.text == "Gboard Settings" })
        assertFalse(res.elements.any { it.element.text == "q" })
    }

    @Test
    fun preservesOnOffSubtitlesAndStateDescAndZeroBoundsCardGrandchildren() {
        val locationRow = ScreenTreePruner.RawScreenNode(
            identityHash = nextId(),
            className = "android.widget.LinearLayout",
            bounds = SurfaceDriver.Bounds(0, 400, 1080, 560),
            clickable = true,
            stateDesc = "On",
            children = listOf(
                ScreenTreePruner.RawScreenNode(
                    identityHash = nextId(),
                    className = "android.widget.TextView",
                    text = "Location",
                    bounds = SurfaceDriver.Bounds(48, 420, 400, 470),
                ),
                ScreenTreePruner.RawScreenNode(
                    identityHash = nextId(),
                    className = "android.widget.TextView",
                    text = "On",
                    bounds = SurfaceDriver.Bounds(48, 480, 200, 530),
                ),
                // Zero-bounds wrapper containing a visible Switch grandchild.
                ScreenTreePruner.RawScreenNode(
                    identityHash = nextId(),
                    className = "android.widget.FrameLayout",
                    bounds = SurfaceDriver.Bounds(0, 0, 0, 0),
                    children = listOf(
                        ScreenTreePruner.RawScreenNode(
                            identityHash = nextId(),
                            className = "android.widget.Switch",
                            bounds = SurfaceDriver.Bounds(900, 440, 1030, 520),
                            clickable = true,
                            checkable = true,
                            checked = true,
                        ),
                    ),
                ),
            ),
        )
        val offlineRow = ScreenTreePruner.RawScreenNode(
            identityHash = nextId(),
            className = "android.widget.LinearLayout",
            bounds = SurfaceDriver.Bounds(0, 600, 1080, 740),
            clickable = true,
            stateDesc = "Off",
            children = listOf(
                ScreenTreePruner.RawScreenNode(
                    identityHash = nextId(),
                    className = "android.widget.TextView",
                    text = "Offline maps",
                    bounds = SurfaceDriver.Bounds(48, 620, 420, 670),
                ),
            ),
        )
        val nullRootIme = ScreenTreePruner.RawWindow(
            windowId = 99,
            packageName = "com.google.android.inputmethod.latin",
            kind = ScreenTreePruner.WindowKind.INPUT_METHOD,
            layer = 30,
            root = null,
        )
        val win = ScreenTreePruner.RawWindow(
            windowId = 1,
            packageName = "com.android.settings",
            kind = ScreenTreePruner.WindowKind.APPLICATION,
            layer = 10,
            isActive = true,
            isFocused = true,
            root = ScreenTreePruner.RawScreenNode(
                identityHash = nextId(),
                className = "android.widget.FrameLayout",
                bounds = SurfaceDriver.Bounds(0, 0, 1080, 2400),
                children = listOf(locationRow, offlineRow),
            ),
        )

        val res = ScreenTreePruner.prune(listOf(win, nullRootIme), 1080, 2400)
        assertTrue(res.stats.imeWindowSkipped)
        assertEquals(3, res.elements.size)
        val locEl = res.elements.first { it.element.text.startsWith("Location") }.element
        assertEquals("Location · On", locEl.text)
        assertTrue(res.elements.any { it.element.checkable && it.element.checked })
        val offlineEl = res.elements.first { it.element.text == "Offline maps" }.element
        assertTrue(offlineEl.toCompactLine(1080, 2400).contains("Offline maps · Off"))
    }

    @Test
    fun benchmarkTokenAndCharReductionAgainstLegacy400NodeDump() {
        // Build 4 realistic dense Android screens: Settings, Video Feed, Shopping Checkout, Chat + IME
        val scenarios = listOf(
            "settings_dense" to buildDenseCardScreen("com.android.settings", cardCount = 45, childrenPerCard = 3, withIme = false),
            "feed_cards" to buildDenseCardScreen("com.google.android.youtube", cardCount = 35, childrenPerCard = 4, withIme = false),
            "checkout_list" to buildDenseCardScreen("com.shop.app", cardCount = 60, childrenPerCard = 3, withIme = false),
            "chat_with_ime" to buildDenseCardScreen("com.whatsapp", cardCount = 30, childrenPerCard = 3, withIme = true),
        )

        var totalLegacyChars = 0
        var totalPrunedChars = 0
        var totalLegacyNodes = 0
        var totalPrunedNodes = 0

        for ((name, windows) in scenarios) {
            val legacySnap = legacyRawDfs400(windows, 1080, 2400)
            val legacyText = legacySnap.toCompactText()

            val pruned = ScreenTreePruner.prune(windows, 1080, 2400)
            val prunedSnap = SurfaceDriver.Snapshot(
                state = legacySnap.state,
                elements = pruned.elements.map { it.element },
                elapsedMs = 3.0,
                rawNodeCount = pruned.stats.rawNodesVisited,
            )
            val prunedText = prunedSnap.toCompactText()

            val reductionPct = (1.0 - prunedText.length.toDouble() / legacyText.length.toDouble()) * 100.0
            println(
                "PR2_BENCHMARK scenario=$name legacy_nodes=${legacySnap.elements.size} pruned_nodes=${prunedSnap.elements.size} legacy_chars=${legacyText.length} pruned_chars=${prunedText.length} reduction_pct=${"%.1f".format(reductionPct)} collapsed=${pruned.stats.collapsedCardChildren}",
            )
            totalLegacyChars += legacyText.length
            totalPrunedChars += prunedText.length
            totalLegacyNodes += legacySnap.elements.size
            totalPrunedNodes += prunedSnap.elements.size
            assertTrue("Expected bottom action to survive in $name", prunedSnap.elements.any { it.text == "Continue" })
        }

        val overallReductionPct = (1.0 - totalPrunedChars.toDouble() / totalLegacyChars.toDouble()) * 100.0
        println(
            "PR2_BENCHMARK_TOTAL legacy_nodes=$totalLegacyNodes pruned_nodes=$totalPrunedNodes legacy_chars=$totalLegacyChars pruned_chars=$totalPrunedChars overall_reduction_pct=${"%.1f".format(overallReductionPct)}",
        )
        assertTrue("Expected >= 40% token/char reduction overall, got ${"%.1f".format(overallReductionPct)}%", overallReductionPct >= 40.0)
    }

    private fun buildDenseCardScreen(
        pkg: String,
        cardCount: Int,
        childrenPerCard: Int,
        withIme: Boolean,
    ): List<ScreenTreePruner.RawWindow> {
        val cards = (1..cardCount).map { i ->
            val y = 180 + (i % 14) * 130
            val kids = (1..childrenPerCard).map { c ->
                ScreenTreePruner.RawScreenNode(
                    identityHash = nextId(),
                    className = "android.widget.TextView",
                    text = when (c) {
                        1 -> "Card Title #$i"
                        2 -> "Subtitle info for row $i"
                        3 -> "2h ago · Verified"
                        else -> "Extra metadata badge $i-$c"
                    },
                    bounds = SurfaceDriver.Bounds(40, y + c * 22, 960, y + c * 22 + 20),
                )
            }
            ScreenTreePruner.RawScreenNode(
                identityHash = nextId(),
                className = "android.widget.LinearLayout",
                viewId = "$pkg:id/card_$i",
                bounds = SurfaceDriver.Bounds(16, y, 1064, y + 115),
                clickable = true,
                children = kids,
            )
        }
        val bottomCta = ScreenTreePruner.RawScreenNode(
            identityHash = nextId(),
            className = "android.widget.Button",
            text = "Continue",
            viewId = "$pkg:id/btn_continue",
            bounds = SurfaceDriver.Bounds(48, 2200, 1032, 2320),
            clickable = true,
            enabled = true,
        )
        val appWin = ScreenTreePruner.RawWindow(
            windowId = 1,
            packageName = pkg,
            kind = ScreenTreePruner.WindowKind.APPLICATION,
            layer = 10,
            isActive = true,
            isFocused = true,
            root = ScreenTreePruner.RawScreenNode(
                identityHash = nextId(),
                className = "android.widget.FrameLayout",
                bounds = SurfaceDriver.Bounds(0, 0, 1080, 2400),
                children = cards + bottomCta,
            ),
        )
        if (!withIme) return listOf(appWin)
        val imeKeys = (1..32).map { k ->
            ScreenTreePruner.RawScreenNode(
                identityHash = nextId(),
                className = "android.widget.Button",
                text = "k$k",
                bounds = SurfaceDriver.Bounds((k % 10) * 100, 1650 + (k / 10) * 150, (k % 10) * 100 + 90, 1780 + (k / 10) * 150),
                clickable = true,
            )
        }
        val imeWin = ScreenTreePruner.RawWindow(
            windowId = 2,
            packageName = "com.google.android.inputmethod.latin",
            kind = ScreenTreePruner.WindowKind.INPUT_METHOD,
            layer = 20,
            root = ScreenTreePruner.RawScreenNode(
                identityHash = nextId(),
                className = "android.widget.FrameLayout",
                bounds = SurfaceDriver.Bounds(0, 1600, 1080, 2400),
                children = imeKeys,
            ),
        )
        return listOf(appWin, imeWin)
    }

    @Test
    fun dense64SquareBoardAndToolbarsRetainAllSquaresAndSurfaceBudgetDrops() {
        val topBar = listOf(
            ScreenTreePruner.RawScreenNode(nextId(), "android.view.View", contentDesc = "Back", bounds = SurfaceDriver.Bounds(0, 148, 127, 274), clickable = true),
            ScreenTreePruner.RawScreenNode(nextId(), "android.view.View", contentDesc = "Settings", bounds = SurfaceDriver.Bounds(955, 148, 1080, 274), clickable = true),
        )
        val moveBar = (1..6).map { i ->
            ScreenTreePruner.RawScreenNode(nextId(), "android.view.View", text = "m$i", bounds = SurfaceDriver.Bounds(i * 120, 2040, i * 120 + 100, 2160), clickable = true)
        }
        val bottomBar = listOf("Options", "Resign", "Hint", "Undo").mapIndexed { idx, label ->
            ScreenTreePruner.RawScreenNode(nextId(), "android.view.View", text = label, bounds = SurfaceDriver.Bounds(idx * 270, 2190, (idx + 1) * 270, 2337), clickable = true)
        }
        val files = "abcdefgh"
        val squares = mutableListOf<ScreenTreePruner.RawScreenNode>()
        for (rank in 8 downTo 1) {
            val row = 8 - rank
            val top = 770 + row * 135
            for (fIdx in 0 until 8) {
                val left = fIdx * 135
                val sq = "${files[fIdx]}$rank"
                val desc = when (rank) {
                    1 -> "White Piece on $sq"
                    8 -> "Black Piece on $sq"
                    else -> "$sq, empty"
                }
                squares.add(
                    ScreenTreePruner.RawScreenNode(
                        identityHash = nextId(),
                        className = "android.view.View",
                        contentDesc = desc,
                        bounds = SurfaceDriver.Bounds(left, top, left + 135, top + 135),
                        clickable = true,
                    ),
                )
            }
        }
        val win = ScreenTreePruner.RawWindow(
            windowId = 1,
            packageName = "com.chess",
            kind = ScreenTreePruner.WindowKind.APPLICATION,
            layer = 10,
            isActive = true,
            isFocused = true,
            root = ScreenTreePruner.RawScreenNode(
                identityHash = nextId(),
                className = "android.widget.FrameLayout",
                bounds = SurfaceDriver.Bounds(0, 0, 1080, 2400),
                children = topBar + squares + moveBar + bottomBar,
            ),
        )
        val pruned = ScreenTreePruner.prune(listOf(win), 1080, 2400)
        assertEquals(0, pruned.stats.droppedByBudget)
        assertTrue(pruned.elements.any { it.element.contentDesc == "White Piece on e1" })
        assertTrue(pruned.elements.any { it.element.contentDesc == "White Piece on h1" })

        val snap = SurfaceDriver.Snapshot(
            state = SurfaceDriver.SurfaceState("com.chess", "", "Chess", 0, 1080, 2400, false),
            elements = pruned.elements.map { it.element },
            elapsedMs = 8.1,
            rawNodeCount = pruned.stats.rawNodesVisited,
            droppedByBudget = pruned.stats.droppedByBudget,
        )
        val legend = snap.toCompactLegend()
        assertTrue("Full 8x8 board legend must preserve Rank 1 squares", legend.contains("White Piece on h1"))
        assertFalse("76-element board should not truncate in legend", legend.contains("more elements"))

        val truncatedSnap = snap.copy(droppedByBudget = 5)
        assertTrue(truncatedSnap.toCompactText().contains("+5 more elements pruned by budget"))
        assertTrue(truncatedSnap.toCompactLegend().contains("+5 more elements pruned by budget"))
        assertTrue(truncatedSnap.toCompactLegend(maxElements = 50).contains("+31 more elements;"))

        // End-to-end prune over >96 interactive nodes (105 nodes) must report droppedByBudget = 9
        val dense105 = (1..105).map { i ->
            ScreenTreePruner.RawScreenNode(
                identityHash = nextId(),
                className = "android.widget.Button",
                text = "Cell $i",
                bounds = SurfaceDriver.Bounds((i % 5) * 200, 300 + (i / 5) * 80, (i % 5) * 200 + 180, 370 + (i / 5) * 80),
                clickable = true,
            )
        }
        val denseWin = ScreenTreePruner.RawWindow(
            windowId = 9,
            packageName = "com.demo.grid",
            kind = ScreenTreePruner.WindowKind.APPLICATION,
            layer = 10,
            isActive = true,
            isFocused = true,
            root = ScreenTreePruner.RawScreenNode(
                identityHash = nextId(),
                className = "android.widget.FrameLayout",
                bounds = SurfaceDriver.Bounds(0, 0, 1080, 2400),
                children = dense105,
            ),
        )
        val densePruned = ScreenTreePruner.prune(listOf(denseWin), 1080, 2400)
        assertEquals(96, densePruned.stats.keptInteractive)
        assertEquals(9, densePruned.stats.droppedByBudget)
        val denseSnap = SurfaceDriver.Snapshot(
            state = SurfaceDriver.SurfaceState("com.demo.grid", "", "Grid", 0, 1080, 2400, false),
            elements = densePruned.elements.map { it.element },
            elapsedMs = 6.2,
            rawNodeCount = densePruned.stats.rawNodesVisited,
            droppedByBudget = densePruned.stats.droppedByBudget,
        )
        assertTrue(denseSnap.toCompactText().contains("+9 more elements pruned by budget"))
        assertTrue(denseSnap.toCompactLegend().contains("+9 more elements pruned by budget"))
        assertTrue(denseSnap.toCompactLegend(maxElements = 50).contains("+55 more elements;"))
    }

    @Test
    fun preservesNarrowBottomCornerSystemUiPipMenuWhileSkippingFullWidthNavBar() {
        val launcherWin = ScreenTreePruner.RawWindow(
            windowId = 1,
            packageName = "com.google.android.apps.nexuslauncher",
            kind = ScreenTreePruner.WindowKind.APPLICATION,
            layer = 5,
            isActive = true,
            isFocused = true,
            root = ScreenTreePruner.RawScreenNode(
                identityHash = nextId(),
                className = "android.widget.TextView",
                text = "YouTube",
                bounds = SurfaceDriver.Bounds(40, 400, 240, 600),
                clickable = true,
            ),
        )
        val navBarWin = ScreenTreePruner.RawWindow(
            windowId = 2,
            packageName = "com.android.systemui",
            kind = ScreenTreePruner.WindowKind.SYSTEM,
            layer = 20,
            isFocused = false,
            bounds = SurfaceDriver.Bounds(0, 2280, 1080, 2400),
            root = ScreenTreePruner.RawScreenNode(
                identityHash = nextId(),
                className = "android.widget.ImageView",
                contentDesc = "Navigation Bar",
                bounds = SurfaceDriver.Bounds(0, 2280, 1080, 2400),
                clickable = true,
            ),
        )
        val pipMenuWin = ScreenTreePruner.RawWindow(
            windowId = 3,
            packageName = "com.android.systemui",
            kind = ScreenTreePruner.WindowKind.SYSTEM,
            layer = 25,
            isFocused = false,
            bounds = SurfaceDriver.Bounds(620, 2110, 1060, 2360),
            root = ScreenTreePruner.RawScreenNode(
                identityHash = nextId(),
                className = "android.widget.ImageView",
                contentDesc = "Close",
                bounds = SurfaceDriver.Bounds(980, 2120, 1050, 2190),
                clickable = true,
            ),
        )
        val pruned = ScreenTreePruner.prune(listOf(launcherWin, navBarWin, pipMenuWin), 1080, 2400)
        assertTrue("Floating PiP Close control must survive SystemUI bar filter", pruned.elements.any { it.element.contentDesc == "Close" })
        assertFalse("Full-width bottom navigation bar should still be skipped", pruned.elements.any { it.element.contentDesc == "Navigation Bar" })
    }
}
