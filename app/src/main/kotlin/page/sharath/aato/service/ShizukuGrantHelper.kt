package page.sharath.aato.service

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.Executors

/**
 * Shizuku authorization and connection helper.
 *
 * aato uses Shizuku's UID 2000 `UiAutomation` UserService exclusively for screen control —
 * zero Accessibility Service, zero overlay windows, zero banking/UPI reboot latches.
 */
object ShizukuGrantHelper {
    private const val TAG = "ShizukuGrantHelper"
    private const val REQ_CODE_CONTROL = 4199
    const val SHIZUKU_PKG = "moe.shizuku.privileged.api"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExec = Executors.newSingleThreadExecutor()

    enum class Status {
        NOT_INSTALLED,
        INSTALLED_NOT_RUNNING,
        READY,
    }

    fun status(ctx: Context): Status {
        val running = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (running) return Status.READY
        val installed = runCatching {
            ctx.packageManager.getPackageInfo(SHIZUKU_PKG, 0)
            true
        }.getOrDefault(false)
        return if (installed) Status.INSTALLED_NOT_RUNNING else Status.NOT_INSTALLED
    }

    fun hasShizukuPermission(): Boolean = runCatching {
        Shizuku.pingBinder() &&
            !Shizuku.isPreV11() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /**
     * Requests Shizuku permission (if needed), binds [ShizukuControlClient] to verify live
     * `UiAutomation` connectivity, opportunistically grants `WRITE_SECURE_SETTINGS` (for 1-tap
     * Hide Developer Options), and activates the Notification Shade Dock.
     */
    fun connectShizuku(
        ctx: Context,
        onComplete: (success: Boolean, message: String) -> Unit,
    ) {
        val appCtx = ctx.applicationContext
        withShizukuPermission(appCtx, REQ_CODE_CONTROL, onComplete) {
            ioExec.execute {
                val result = runCatching {
                    val svc = ShizukuControlClient.ensureService(appCtx, timeoutMs = 5_000L)
                        ?: return@runCatching false to "Could not bind Shizuku service — make sure Shizuku is running."
                    val pong = runCatching { svc.ping() }.getOrNull().orEmpty()
                    if (!pong.startsWith("pong")) {
                        return@runCatching false to "Shizuku service ping failed."
                    }
                    grantWriteSecureSettingsSync(appCtx)
                    runCatching { svc.disconnectAutomation() }
                    AatoControlManager.requestTileRefresh(appCtx)
                    AatoShadeController.sync(appCtx)
                    true to "Connected via Shizuku ($pong)."
                }.getOrElse { err ->
                    Log.w(TAG, "Failed to connect Shizuku control", err)
                    false to (err.message ?: "Shizuku connection failed")
                }
                mainHandler.post { onComplete(result.first, result.second) }
            }
        }
    }

    fun grantWriteSecureSettingsSync(ctx: Context): Boolean {
        if (AatoControlManager.hasSecureSettingsPermission(ctx)) return true
        if (!hasShizukuPermission()) return false
        return runCatching {
            val (exitCode, _) = runShizukuCommand(
                arrayOf(
                    "pm",
                    "grant",
                    ctx.packageName,
                    "android.permission.WRITE_SECURE_SETTINGS",
                ),
            )
            AatoControlManager.hasSecureSettingsPermission(ctx) || exitCode == 0
        }.getOrDefault(false)
    }

    private fun withShizukuPermission(
        appCtx: Context,
        reqCode: Int,
        onComplete: (success: Boolean, message: String) -> Unit,
        onGranted: () -> Unit,
    ) {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            onComplete(false, "Shizuku isn't running — open Shizuku and tap Start first.")
            return
        }
        val hasPerm = runCatching {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        if (hasPerm) {
            onGranted()
            return
        }

        val listener = object : Shizuku.OnRequestPermissionResultListener {
            override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                if (requestCode != reqCode) return
                runCatching { Shizuku.removeRequestPermissionResultListener(this) }
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    onGranted()
                } else {
                    mainHandler.post {
                        onComplete(false, "Shizuku permission denied.")
                    }
                }
            }
        }
        runCatching {
            Shizuku.addRequestPermissionResultListener(listener)
            Shizuku.requestPermission(reqCode)
        }.onFailure { err ->
            runCatching { Shizuku.removeRequestPermissionResultListener(listener) }
            onComplete(false, err.message ?: "Failed to request Shizuku permission")
        }
    }

    private fun runShizukuCommand(cmd: Array<String>): Pair<Int, String> {
        val newProcessMethod = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java,
        ).apply { isAccessible = true }
        val proc = newProcessMethod.invoke(null, cmd, null, null) as Process
        val errText = runCatching {
            BufferedReader(InputStreamReader(proc.errorStream)).readText().trim()
        }.getOrDefault("")
        val exitCode = proc.waitFor()
        return exitCode to errText
    }
}
