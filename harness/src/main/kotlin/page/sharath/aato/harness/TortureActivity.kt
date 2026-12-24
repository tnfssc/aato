package page.sharath.aato.harness

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Real-world Android automation torture-test harness simulating exact failure modes from
 * HDFC Bank, Noon, Careem, Flutter, React Native, and WebView apps.
 *
 * Launch with `--es mode <mode>`:
 *  - `bank_obscured`: `filterTouchesWhenObscured = true` buttons + scroll (HDFC Bank / Careem tapjacking guard)
 *  - `sticky_feed`: vertical scroll list (40 items) + sticky bottom nav bar + bottom tab tap (Noon / Careem)
 *  - `horizontal_carousel`: horizontal scrollable strip inside vertical page
 *  - `nested_hidden`: non-clickable text inside clickable card + `IMPORTANT_FOR_ACCESSIBILITY_NO` button
 *  - `webview_app`: real Android WebView with scrollable HTML transactions, search input, and button
 *  - `canvas_vision`: pure Canvas-drawn buttons with ZERO accessibility nodes (tests coordinate accuracy!)
 *  - `search_input`: search bar + IME submit
 */
class TortureActivity : Activity() {
    companion object {
        private const val TAG = "AatoHarness"
    }

    private lateinit var rootBox: FrameLayout
    private lateinit var statusBanner: TextView
    private val events = mutableListOf<JSONObject>()
    private var currentMode = "bank_obscured"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        rootBox = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#F5F6FA"))
        }
        setContentView(rootBox)
        handleModeIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleModeIntent(intent)
    }

    private fun handleModeIntent(intent: Intent?) {
        currentMode = intent?.getStringExtra("mode")?.ifBlank { "bank_obscured" } ?: "bank_obscured"
        events.clear()
        writeEventsFile()
        renderMode(currentMode)
    }

    private fun record(event: String, detail: String = "", obscuredFlags: Int = 0) {
        val obj = JSONObject()
            .put("mode", currentMode)
            .put("event", event)
            .put("detail", detail)
            .put("obscuredFlags", obscuredFlags)
            .put("ts", System.currentTimeMillis())
        events.add(obj)
        Log.i(TAG, obj.toString())
        writeEventsFile()
        runOnUiThread {
            if (::statusBanner.isInitialized) {
                statusBanner.text = "[$currentMode] $event: $detail"
            }
        }
    }

    private fun writeEventsFile() {
        runCatching {
            val arr = JSONArray()
            events.forEach { arr.put(it) }
            File(filesDir, "harness_events.json").writeText(arr.toString(2))
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun renderMode(mode: String) {
        rootBox.removeAllViews()
        statusBanner = TextView(this).apply {
            text = "[$mode] READY"
            textSize = 14f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#111827"))
            setPadding(dp(16), dp(42), dp(16), dp(14))
        }

        val content: View = when (mode) {
            "bank_obscured" -> buildBankObscuredScreen()
            "sticky_feed" -> buildStickyFeedScreen()
            "horizontal_carousel" -> buildHorizontalCarouselScreen()
            "nested_hidden" -> buildNestedHiddenScreen()
            "webview_app" -> buildWebViewScreen()
            "canvas_vision" -> buildCanvasVisionScreen()
            "search_input" -> buildSearchInputScreen()
            "a11y_scroll_fallback" -> buildA11yScrollFallbackScreen()
            else -> buildBankObscuredScreen()
        }

        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(statusBanner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        rootBox.addView(page, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    /**
     * Case 1: Banking Tapjacking Protection (`filterTouchesWhenObscured = true`, like HDFC Bank / Careem / Noon).
     * Logs BOTH obscured touch rejections AND clean successful taps/scrolls!
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun buildBankObscuredScreen(): View {
        val scroll = object : ScrollView(this) {
            override fun onFilterTouchEventForSecurity(event: MotionEvent): Boolean {
                val flags = event.flags and (MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)
                if (flags != 0 && event.actionMasked == MotionEvent.ACTION_DOWN) {
                    record("OBSCURED_TOUCH_BLOCKED", "ScrollView dropped obscured touch (flags=$flags)", flags)
                    return false
                }
                return super.onFilterTouchEventForSecurity(event)
            }
        }.apply {
            filterTouchesWhenObscured = true
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(40))
        }

        val heading = TextView(this).apply {
            text = "HDFC Secure Banking"
            textSize = 22f
            setTextColor(Color.parseColor("#111827"))
            setPadding(0, 0, 0, dp(12))
        }
        col.addView(heading)

        val btn = object : Button(this) {
            override fun onFilterTouchEventForSecurity(event: MotionEvent): Boolean {
                val flags = event.flags and (MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)
                if (flags != 0 && event.actionMasked == MotionEvent.ACTION_DOWN) {
                    record("OBSCURED_TOUCH_BLOCKED", "Button dropped obscured touch (flags=$flags)", flags)
                    return false
                }
                return super.onFilterTouchEventForSecurity(event)
            }
        }.apply {
            text = "View Statement"
            filterTouchesWhenObscured = true
            setOnClickListener {
                record("BANK_BUTTON_CLICKED", "View Statement opened cleanly")
                text = "Statement Opened ✓"
            }
        }
        col.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)).apply { bottomMargin = dp(16) })

        for (i in 1..30) {
            val row = TextView(this).apply {
                text = "Transaction #$i · Merchant $i · USD ${10 + i}.00"
                textSize = 16f
                setTextColor(Color.parseColor("#1F2937"))
                setBackgroundColor(Color.WHITE)
                setPadding(dp(16), dp(18), dp(16), dp(18))
                filterTouchesWhenObscured = true
                setOnClickListener {
                    record("BANK_ROW_CLICKED", "Row #$i")
                }
            }
            col.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })
        }

        scroll.addView(col)
        scroll.viewTreeObserver.addOnScrollChangedListener {
            if (currentMode == "bank_obscured" && scroll.scrollY > dp(300)) {
                if (events.none { it.optString("event") == "BANK_SCROLLED" }) {
                    record("BANK_SCROLLED", "scrollY=${scroll.scrollY}")
                }
            }
        }
        return scroll
    }

    /**
     * Case 2: Noon / Careem style layout — scrollable feed with tall sticky bottom checkout bar & bottom tabs.
     */
    private fun buildStickyFeedScreen(): View {
        val outer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val scroll = ScrollView(this).apply {
            filterTouchesWhenObscured = true
        }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
        }
        for (i in 1..40) {
            val item = TextView(this).apply {
                text = "Noon Item #$i · AED ${i * 15}"
                textSize = 16f
                setTextColor(Color.parseColor("#111827"))
                setBackgroundColor(Color.WHITE)
                setPadding(dp(16), dp(18), dp(16), dp(18))
                setOnClickListener { record("FEED_ITEM_CLICKED", "Item #$i") }
            }
            list.addView(item, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })
        }
        scroll.addView(list)
        scroll.viewTreeObserver.addOnScrollChangedListener {
            if (currentMode == "sticky_feed" && scroll.scrollY > dp(400)) {
                if (events.none { it.optString("event") == "FEED_SCROLLED" }) {
                    record("FEED_SCROLLED", "scrollY=${scroll.scrollY}")
                }
            }
        }

        // Tall fixed non-scrollable bottom bar (like Noon Cart + Bottom Nav covering bottom ~160dp)
        val stickyFooter = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#18181B"))
            setPadding(dp(16), dp(14), dp(16), dp(28))
            isClickable = true
        }
        val promo = TextView(this).apply {
            text = "Free Express Delivery · Min order AED 50"
            setTextColor(Color.parseColor("#A1A1AA"))
            textSize = 13f
            setPadding(0, 0, 0, dp(12))
        }
        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("Home", "Categories", "Orders", "Account").forEach { name ->
            val tab = Button(this).apply {
                text = name
                filterTouchesWhenObscured = true
                setOnClickListener { record("BOTTOM_TAB_CLICKED", name) }
            }
            tabRow.addView(tab, LinearLayout.LayoutParams(0, dp(52), 1f))
        }
        stickyFooter.addView(promo)
        stickyFooter.addView(tabRow)

        outer.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        outer.addView(stickyFooter, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return outer
    }

    /** Case 3: Horizontal Carousel inside vertical feed. */
    private fun buildHorizontalCarouselScreen(): View {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(24), dp(16), dp(24))
        }
        val label = TextView(this).apply {
            text = "Careem Services Carousel"
            textSize = 18f
            setTextColor(Color.parseColor("#111827"))
            setPadding(0, 0, 0, dp(12))
        }
        val hScroll = HorizontalScrollView(this).apply { filterTouchesWhenObscured = true }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val names = listOf("Rides", "Food", "Groceries", "DineOut", "Pay", "Laundry", "Cleaning", "Pharmacy", "Flowers", "Gifts")
        names.forEachIndexed { idx, n ->
            val card = Button(this).apply {
                text = n
                setOnClickListener { record("CAROUSEL_CLICKED", n) }
            }
            row.addView(card, LinearLayout.LayoutParams(dp(150), dp(120)).apply { rightMargin = dp(12) })
        }
        hScroll.addView(row)
        hScroll.viewTreeObserver.addOnScrollChangedListener {
            if (currentMode == "horizontal_carousel" && hScroll.scrollX > dp(200)) {
                if (events.none { it.optString("event") == "CAROUSEL_SCROLLED" }) {
                    record("CAROUSEL_SCROLLED", "scrollX=${hScroll.scrollX}")
                }
            }
        }
        outer.addView(label)
        outer.addView(hScroll)
        return outer
    }

    /** Case 4 & 5: Non-clickable child inside clickable parent + IMPORTANT_FOR_ACCESSIBILITY_NO button (React Native pattern). */
    private fun buildNestedHiddenScreen(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
        }
        // Clickable card with non-clickable inner TextView
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(18), dp(20), dp(18), dp(20))
            isClickable = true
            setOnClickListener { record("NESTED_CARD_CLICKED", "Order #8841") }
        }
        card.addView(TextView(this).apply {
            text = "Order #8841 · Delivered"
            textSize = 16f
            setTextColor(Color.parseColor("#111827"))
            isClickable = false
        })
        col.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(20) })

        // IMPORTANT_FOR_ACCESSIBILITY_NO container + button (common in RN/hybrid apps)
        val hiddenWrap = FrameLayout(this).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val hiddenBtn = Button(this).apply {
            text = "Download Invoice PDF"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setOnClickListener { record("HIDDEN_VIEW_CLICKED", "Download Invoice PDF") }
        }
        hiddenWrap.addView(hiddenBtn, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)))
        col.addView(hiddenWrap)
        return col
    }

    /** Case 6: Real WebView with HTML button, search input, and scrollable list (HDFC Bank / hybrid apps). */
    @SuppressLint("SetJavaScriptEnabled")
    private fun buildWebViewScreen(): View {
        val wv = WebView(this).apply {
            filterTouchesWhenObscured = true
            settings.javaScriptEnabled = true
            addJavascriptInterface(
                object {
                    @JavascriptInterface
                    fun onEvent(name: String, detail: String) {
                        record(name, detail)
                    }
                },
                "HarnessBridge",
            )
        }
        val rowsHtml = (1..30).joinToString("") { i ->
            "<div class='row' onclick=\"HarnessBridge.onEvent('WEBVIEW_ROW_CLICKED','WebTx #$i')\">Web Transaction #$i — \$${i * 12}.50</div>"
        }
        val html = """
            <!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
            <style>
              body{font-family:sans-serif;margin:0;padding:16px;background:#f5f6fa;color:#111}
              input{width:100%;box-sizing:border-box;padding:14px;font-size:16px;border-radius:12px;border:1px solid #cbd5e1;margin-bottom:12px}
              button{width:100%;padding:16px;font-size:16px;font-weight:600;border:0;border-radius:12px;background:#111827;color:#fff;margin-bottom:16px}
              .row{background:#fff;padding:18px;border-radius:12px;margin-bottom:10px;font-size:16px}
            </style></head><body>
              <input id="q" placeholder="Filter transactions" oninput="HarnessBridge.onEvent('WEBVIEW_TYPED', this.value)" />
              <button onclick="HarnessBridge.onEvent('WEBVIEW_BUTTON_CLICKED','Export CSV'); this.innerText='Exported ✓'">Export CSV</button>
              $rowsHtml
              <script>
                window.addEventListener('scroll', () => {
                  if (window.scrollY > 350 && !window._scrolled) {
                    window._scrolled = true;
                    HarnessBridge.onEvent('WEBVIEW_SCROLLED', 'scrollY=' + Math.round(window.scrollY));
                  }
                });
              </script>
            </body></html>
        """.trimIndent()
        wv.loadDataWithBaseURL("https://harness.local/", html, "text/html", "utf-8", null)
        return wv
    }

    /** Case 8: Pure Canvas-drawn target buttons with ZERO accessibility nodes (tests Vision coordinate accuracy!). */
    @SuppressLint("ClickableViewAccessibility")
    private fun buildCanvasVisionScreen(): View {
        return object : View(this) {
            private val p = Paint(Paint.ANTI_ALIAS_FLAG)
            private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textAlign = Paint.Align.CENTER
                textSize = 44f
            }
            private val targetRect = RectF()
            private var hit = false

            init {
                filterTouchesWhenObscured = true
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }

            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                canvas.drawColor(Color.parseColor("#0F172A"))
                // Draw a crisp emerald target button in the lower-right quadrant (x=58%..92%, y=62%..74%)
                targetRect.set(width * 0.58f, height * 0.62f, width * 0.92f, height * 0.74f)
                p.color = if (hit) Color.parseColor("#10B981") else Color.parseColor("#EF4444")
                canvas.drawRoundRect(targetRect, 28f, 28f, p)
                canvas.drawText(if (hit) "HIT ✓" else "PAY NOW", targetRect.centerX(), targetRect.centerY() + 14f, tp)
            }

            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    val flags = event.flags and (MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)
                    if (flags != 0) {
                        record("OBSCURED_TOUCH_BLOCKED", "Canvas dropped obscured touch", flags)
                        return false
                    }
                    if (targetRect.contains(event.x, event.y)) {
                        hit = true
                        invalidate()
                        record("CANVAS_TARGET_HIT", "x=${event.x.toInt()},y=${event.y.toInt()}")
                    } else {
                        record("CANVAS_MISS", "x=${event.x.toInt()},y=${event.y.toInt()} target=${targetRect.toShortString()}")
                    }
                    return true
                }
                return super.onTouchEvent(event)
            }
        }
    }

    /** Case 9: Search input + IME Enter submit. */
    private fun buildSearchInputScreen(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(20))
        }
        val input = EditText(this).apply {
            hint = "Search restaurants on Careem"
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            isSingleLine = true
            filterTouchesWhenObscured = true
            setOnEditorActionListener { v, _, _ ->
                record("SEARCH_SUBMITTED", v.text.toString())
                true
            }
        }
        val goBtn = Button(this).apply {
            text = "Search"
            setOnClickListener { record("SEARCH_SUBMITTED", input.text.toString()) }
        }
        col.addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)).apply { bottomMargin = dp(12) })
        col.addView(goBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)))
        return col
    }

    /** Case 8: Scroll container that rejects touch drags (simulating locked/custom OEM scroll views) and only responds to ACTION_SCROLL_FORWARD. */
    @SuppressLint("ClickableViewAccessibility")
    private fun buildA11yScrollFallbackScreen(): View {
        val scroll = object : ScrollView(this) {
            override fun onInterceptTouchEvent(ev: MotionEvent?): Boolean = false
            override fun onTouchEvent(ev: MotionEvent?): Boolean = true // swallows raw swipe drag!
            override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
                if (action == android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) {
                    scrollBy(0, dp(650))
                    record("A11Y_FALLBACK_SCROLLED", "scrollY=$scrollY")
                    return true
                }
                return super.performAccessibilityAction(action, arguments)
            }
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(40))
        }
        for (i in 1..30) {
            col.addView(TextView(this).apply {
                text = "Locked Feed Row #$i"
                textSize = 16f
                setTextColor(Color.parseColor("#111827"))
                setBackgroundColor(Color.WHITE)
                setPadding(dp(16), dp(20), dp(16), dp(20))
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })
        }
        scroll.addView(col)
        return scroll
    }
}
