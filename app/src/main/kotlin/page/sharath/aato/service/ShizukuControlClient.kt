package page.sharath.aato.service

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.DeadObjectException
import android.os.IBinder
import android.os.RemoteException
import android.util.Base64
import android.util.Log
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import page.sharath.aato.AatoApp
import page.sharath.aato.BuildConfig
import page.sharath.aato.core.MidChainGuard
import page.sharath.aato.core.SetOfMarkLayout
import page.sharath.aato.core.StructuralUiSettle
import page.sharath.aato.core.SurfaceDriver
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Client-side lifecycle & RPC wrapper around [ShizukuControlService] (UID 2000 `UiAutomation`
 * Shizuku UserService).
 *
 * When enabled (`prefs.shizukuControlEnabled`), Aato controls the device entirely via Shizuku's
 * privileged `UiAutomation` process and NEVER enables `AatoAccessibilityService`.
 */
object ShizukuControlClient {
    private const val TAG = "ShizukuControlClient"
    private val bindLock = Any()

    @Volatile
    private var service: IShizukuControlService? = null

    @Volatile
    private var boundArgs: Shizuku.UserServiceArgs? = null

    @Volatile
    private var bindLatch: CountDownLatch? = null

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = binder?.takeIf { it.pingBinder() }?.let { IShizukuControlService.Stub.asInterface(it) }
            synchronized(bindLock) {
                service = svc
                _connected.value = svc != null
                bindLatch?.countDown()
            }
            Log.i(TAG, "ShizukuControlService connected: ${svc != null}")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            synchronized(bindLock) {
                service = null
                _connected.value = false
            }
            Log.i(TAG, "ShizukuControlService disconnected")
        }
    }

    fun isShizukuPermitted(): Boolean = runCatching {
        Shizuku.pingBinder() &&
            !Shizuku.isPreV11() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /** True when Shizuku is running and authorized for Aato. */
    fun isReady(): Boolean = isShizukuPermitted()

    fun ensureService(ctx: Context, timeoutMs: Long = 4_500L): IShizukuControlService? {
        if (AatoControlManager.isDeviceLocked(ctx)) return null
        if (!isShizukuPermitted()) return null

        val existing = service
        if (existing != null && runCatching { existing.asBinder().pingBinder() }.getOrDefault(false)) {
            return existing
        }

        val latch: CountDownLatch
        val args: Shizuku.UserServiceArgs
        synchronized(bindLock) {
            val again = service
            if (again != null && runCatching { again.asBinder().pingBinder() }.getOrDefault(false)) {
                return again
            }
            service = null
            _connected.value = false
            latch = CountDownLatch(1)
            bindLatch = latch
            args = Shizuku.UserServiceArgs(
                ComponentName(ctx.packageName, ShizukuControlService::class.java.name),
            )
                .daemon(false)
                .processNameSuffix("shizuku_ctrl")
                .debuggable(BuildConfig.DEBUG)
                .version(BuildConfig.VERSION_CODE)
            boundArgs = args
        }

        val bindRequested = runCatching {
            Shizuku.bindUserService(args, connection)
            true
        }.onFailure { err ->
            Log.w(TAG, "Shizuku.bindUserService failed", err)
        }.getOrDefault(false)

        if (!bindRequested) return null
        runCatching { latch.await(timeoutMs.coerceIn(500L, 10_000L), TimeUnit.MILLISECONDS) }
        return service?.takeIf { runCatching { it.asBinder().pingBinder() }.getOrDefault(false) }
    }

    /** Disconnects `UiAutomation` inside the remote UserService so `accessibility_enabled` returns to `0`. */
    fun disconnectAutomationIfConnected() {
        val svc = service ?: return
        runCatching { svc.disconnectAutomation() }
            .onFailure { Log.w(TAG, "disconnectAutomation RPC failed", it) }
    }

    fun unbindAndStop() {
        val args = synchronized(bindLock) {
            val a = boundArgs
            boundArgs = null
            service = null
            _connected.value = false
            a
        }
        if (args != null) {
            runCatching { Shizuku.unbindUserService(args, connection, true) }
        }
    }

    private fun isRecoverableRpcFailure(t: Throwable): Boolean {
        if (t is DeadObjectException || t is RemoteException) return true
        val msg = t.message.orEmpty().lowercase(Locale.ROOT)
        return msg.contains("uiautomation") ||
            msg.contains("already registered") ||
            msg.contains("not connected") ||
            msg.contains("error while connecting") ||
            msg.contains("empty response") ||
            msg.contains("returned null")
    }

    /**
     * Executes an AIDL call against [ShizukuControlService] with one-shot self-healing:
     * if Binder dies, returns an empty/null payload, or `UiAutomation` is wedged in
     * `AccessibilityManagerService` (e.g. HarmonyOS / Android 12 disconnect race), unbinds &
     * kills the wedged UserService process so `system_server` clears its `DeathRecipient`,
     * rebinds a fresh UserService, and retries once.
     */
    fun <T> callWithRecovery(
        ctx: Context,
        opName: String,
        block: (IShizukuControlService) -> T,
    ): T {
        val svc = requireService(ctx)
        return try {
            block(svc)
        } catch (t: Throwable) {
            if (!isRecoverableRpcFailure(t) || AatoControlManager.isDeviceLocked(ctx) || !isShizukuPermitted()) {
                throw t
            }
            Log.w(TAG, "$opName failed (${t.javaClass.simpleName}: ${t.message}); restarting ShizukuControlService to recover")
            unbindAndStop()
            runCatching { Thread.sleep(250L) }
            val fresh = requireService(ctx)
            block(fresh)
        }
    }

    // -------------------------------------------------------------------------
    // High-level typed wrappers mapping Binder JSON/ByteArray <-> SurfaceDriver
    // -------------------------------------------------------------------------

    fun getState(ctx: Context): SurfaceDriver.SurfaceState {
        return runCatching {
            callWithRecovery(ctx, "getState") { svc ->
                val raw = svc.stateJson
                if (raw.isNullOrBlank()) {
                    throw IllegalStateException("Shizuku getState returned empty response")
                }
                parseState(JSONObject(raw))
            }
        }.getOrElse {
            SurfaceDriver.SurfaceState("unknown", "", "", 0, 1080, 2400, false)
        }
    }

    fun snapshot(ctx: Context, includeAll: Boolean): SurfaceDriver.Snapshot {
        val raw = callWithRecovery(ctx, "snapshot") { svc ->
            val out = svc.captureSnapshotJson(includeAll, ctx.packageName)
            if (out.isNullOrBlank()) {
                throw IllegalStateException("Shizuku snapshot returned empty response")
            }
            out
        }
        val json = JSONObject(raw)
        val state = parseState(json.getJSONObject("state"))
        val blocked = json.optBoolean("blockedByPolicy", false)
        val notice = if (json.has("policyNotice") && !json.isNull("policyNotice")) {
            json.optString("policyNotice")
        } else {
            null
        }
        val elArr = json.optJSONArray("elements")
        val elements = ArrayList<SurfaceDriver.ElementInfo>(elArr?.length() ?: 0)
        if (elArr != null) {
            for (i in 0 until elArr.length()) {
                val o = elArr.getJSONObject(i)
                elements.add(
                    SurfaceDriver.ElementInfo(
                        ref = o.optString("ref"),
                        className = o.optString("className"),
                        text = o.optString("text"),
                        contentDesc = o.optString("contentDesc"),
                        viewId = o.optString("viewId"),
                        bounds = SurfaceDriver.Bounds(
                            o.optInt("left"),
                            o.optInt("top"),
                            o.optInt("right"),
                            o.optInt("bottom"),
                        ),
                        clickable = o.optBoolean("clickable"),
                        editable = o.optBoolean("editable"),
                        scrollable = o.optBoolean("scrollable"),
                        checkable = o.optBoolean("checkable"),
                        checked = o.optBoolean("checked"),
                        password = o.optBoolean("password"),
                        sensitive = o.optBoolean("sensitive"),
                        enabled = o.optBoolean("enabled", true),
                        focused = o.optBoolean("focused"),
                        hint = o.optString("hint"),
                        stateDesc = o.optString("stateDesc"),
                        windowLayer = o.optInt("windowLayer"),
                        windowType = o.optString("windowType", "APPLICATION"),
                        stableUid = o.optString("stableUid"),
                        scrollAxes = o.optString("scrollAxes"),
                    ),
                )
            }
        }
        return SurfaceDriver.Snapshot(
            state = state,
            elements = elements,
            elapsedMs = json.optDouble("elapsedMs", 0.0),
            rawNodeCount = json.optInt("rawNodeCount", 0),
            blockedByPolicy = blocked,
            policyNotice = notice,
            droppedByBudget = json.optInt("droppedByBudget", 0),
        )
    }

    fun screenshot(
        ctx: Context,
        scratchDir: File,
        maxWidth: Int,
        quality: Int,
    ): SurfaceDriver.ScreenshotData {
        val snap = runCatching { snapshot(ctx, includeAll = false) }.getOrNull()
        val rawBytes = runCatching {
            callWithRecovery(ctx, "screenshot") { svc ->
                val bytes = svc.captureScreenshotJpeg(maxWidth, quality)
                if (bytes == null || bytes.isEmpty()) {
                    throw IllegalStateException("Shizuku screenshot returned empty response")
                }
                bytes
            }
        }.getOrNull()
        if (rawBytes == null || rawBytes.isEmpty()) {
            return SurfaceDriver.ScreenshotData(
                mimeType = "image/jpeg",
                base64 = "",
                width = 0,
                height = 0,
                error = "Shizuku screenshot failed (screen may be locked or protected by FLAG_SECURE)",
                snapshotText = snap?.toCompactLegend(),
            )
        }
        val finalBytes = annotateWithSetOfMark(rawBytes, snap, quality)
        val savedPath = runCatching {
            scratchDir.mkdirs()
            val f = File(scratchDir, "shot_${System.currentTimeMillis()}.jpg")
            f.writeBytes(finalBytes)
            f.absolutePath
        }.getOrNull()
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(finalBytes, 0, finalBytes.size, opts)
        return SurfaceDriver.ScreenshotData(
            mimeType = "image/jpeg",
            base64 = Base64.encodeToString(finalBytes, Base64.NO_WRAP),
            width = opts.outWidth.coerceAtLeast(1),
            height = opts.outHeight.coerceAtLeast(1),
            savedPath = savedPath,
            snapshotText = snap?.toCompactLegend(),
        )
    }

    private fun annotateWithSetOfMark(
        jpegBytes: ByteArray,
        snap: SurfaceDriver.Snapshot?,
        quality: Int,
    ): ByteArray {
        if (snap == null || snap.elements.isEmpty()) return jpegBytes
        return runCatching {
            val opts = BitmapFactory.Options().apply { inMutable = true }
            val bm = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts) ?: return jpegBytes
            try {
                val textSizePx = (bm.width * 0.022f).coerceIn(11f, 18f)
                val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    textSize = textSizePx
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    textAlign = Paint.Align.CENTER
                }
                val fm = textPaint.fontMetrics
                val lineH = (fm.descent - fm.ascent).coerceAtLeast(textSizePx)
                val charW = textPaint.measureText("0").coerceAtLeast(textSizePx * 0.56f)
                val layout = SetOfMarkLayout.plan(
                    elements = snap.elements,
                    origWidth = snap.state.width,
                    origHeight = snap.state.height,
                    bitmapWidth = bm.width,
                    bitmapHeight = bm.height,
                    charWidthPx = charW,
                    lineHeightPx = lineH,
                )
                if (layout.placed.isEmpty()) return jpegBytes
                val canvas = Canvas(bm)
                val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.argb(215, 16, 185, 129)
                    style = Paint.Style.FILL
                }
                val baselineOff = -(fm.ascent + fm.descent) / 2f
                for (p in layout.placed) {
                    val tr = p.tagRect
                    val rect = RectF(tr.left, tr.top, tr.right, tr.bottom)
                    canvas.drawRoundRect(rect, 4f, 4f, bgPaint)
                    canvas.drawText(p.ref, rect.centerX(), rect.centerY() + baselineOff, textPaint)
                }
                val out = ByteArrayOutputStream()
                bm.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(40, 95), out)
                out.toByteArray()
            } finally {
                bm.recycle()
            }
        }.getOrDefault(jpegBytes)
    }

    fun zoomScreenshot(
        ctx: Context,
        scratchDir: File,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        maxWidth: Int,
        quality: Int,
    ): SurfaceDriver.ScreenshotData {
        val bytes = runCatching {
            callWithRecovery(ctx, "zoomScreenshot") { svc ->
                val out = svc.captureZoomScreenshotJpeg(x1, y1, x2, y2, maxWidth, quality)
                if (out == null || out.isEmpty()) {
                    throw IllegalStateException("Shizuku zoom screenshot returned empty response")
                }
                out
            }
        }.getOrNull()
        if (bytes == null || bytes.isEmpty()) {
            return SurfaceDriver.ScreenshotData(
                mimeType = "image/jpeg",
                base64 = "",
                width = 0,
                height = 0,
                error = "Shizuku zoom screenshot failed",
            )
        }
        val savedPath = runCatching {
            scratchDir.mkdirs()
            val f = File(scratchDir, "zoom_${System.currentTimeMillis()}.jpg")
            f.writeBytes(bytes)
            f.absolutePath
        }.getOrNull()
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        return SurfaceDriver.ScreenshotData(
            mimeType = "image/jpeg",
            base64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
            width = opts.outWidth.coerceAtLeast(1),
            height = opts.outHeight.coerceAtLeast(1),
            savedPath = savedPath,
        )
    }

    fun peekWindowGuardState(ctx: Context): MidChainGuard.WindowGuardState? {
        val svc = ensureService(ctx, timeoutMs = 1_500L) ?: return null
        return runCatching {
            val raw = svc.peekWindowGuardStateJson()
            if (raw.isNullOrBlank()) return@runCatching null
            val j = JSONObject(raw)
            MidChainGuard.WindowGuardState(
                activePackage = j.optString("activePackage"),
                topWindowPackage = j.optString("topWindowPackage"),
                highestNonImeLayer = j.optInt("highestNonImeLayer"),
                hasSystemDialog = j.optBoolean("hasSystemDialog"),
                hasHigherLayerPopup = j.optBoolean("hasHigherLayerPopup"),
                windowCount = j.optInt("windowCount"),
            )
        }.getOrNull()
    }

    fun waitForAppLaunch(ctx: Context, targetPackage: String): StructuralUiSettle.LaunchResult? {
        val svc = ensureService(ctx, timeoutMs = 2_000L) ?: return null
        return runCatching {
            val raw = svc.waitForAppLaunchJson(targetPackage, 5_000L)
            if (raw.isNullOrBlank()) return@runCatching null
            val j = JSONObject(raw)
            StructuralUiSettle.LaunchResult(
                targetReached = j.optBoolean("targetReached", j.optBoolean("ready")),
                ready = j.optBoolean("ready"),
                settled = j.optBoolean("settled"),
                stage = j.optString("stage", "ready"),
                elapsedMs = j.optLong("elapsedMs", 0L),
                samples = j.optInt("samples", 1),
                finalPackage = j.optString("finalPackage", targetPackage),
            )
        }.getOrNull()
    }

    fun requireService(ctx: Context): IShizukuControlService {
        if (AatoControlManager.isDeviceLocked(ctx)) {
            throw IllegalStateException("Device is locked — Aato does not operate on the lockscreen.")
        }
        return ensureService(ctx)
            ?: throw IllegalStateException(
                "Shizuku is not running or authorized. Open Shizuku, tap Start, and retry.",
            )
    }

    private fun parseState(j: JSONObject): SurfaceDriver.SurfaceState = SurfaceDriver.SurfaceState(
        packageName = j.optString("packageName"),
        activityName = j.optString("activityName"),
        appLabel = j.optString("appLabel"),
        displayId = j.optInt("displayId", 0),
        width = j.optInt("width", 1080).coerceAtLeast(1),
        height = j.optInt("height", 2400).coerceAtLeast(1),
        imeVisible = j.optBoolean("imeVisible", false),
    )
}
