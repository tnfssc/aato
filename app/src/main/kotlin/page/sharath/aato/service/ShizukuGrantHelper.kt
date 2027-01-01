package page.sharath.aato.service

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import page.sharath.aato.AatoApp
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.Executors

/**
 * Optional 1-tap Shizuku integration for:
 * 1. **Zero-Accessibility Screen Control (recommended for Google Pay India v356+)**: requests
 *    Shizuku permission so [ShizukuControlClient] can run a privileged `UiAutomation` UserService
 *    without ever enabling `AatoAccessibilityService`.
 * 2. **On-Demand Mode (`WRITE_SECURE_SETTINGS`)**: grants `WRITE_SECURE_SETTINGS` once on-device
 *    without a PC (persists across reboots, so the user can stop Shizuku & Wireless Debugging afterward).
 */
object ShizukuGrantHelper {
    private const val TAG = "ShizukuGrantHelper"
    private const val REQ_CODE_GRANT = 4198
    private const val REQ_CODE_CONTROL = 4199
    private const val SHIZUKU_PKG = "moe.shizuku.privileged.api"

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
     * Requests Shizuku permission (if needed), binds [ShizukuControlClient] to verify the
     * Zero-Accessibility `UiAutomation` UserService works live, disables & hides
     * `AatoAccessibilityService` in `PackageManager`, and enables `shizukuControlEnabled`.
     */
    fun enableZeroAccessibilityMode(
        ctx: Context,
        onComplete: (success: Boolean, message: String) -> Unit,
    ) {
        val appCtx = ctx.applicationContext
        withShizukuPermission(appCtx, REQ_CODE_CONTROL, onComplete) {
            ioExec.execute {
                val result = runCatching {
                    val svc = ShizukuControlClient.ensureService(appCtx, timeoutMs = 5_000L)
                        ?: return@runCatching false to "Could not bind Shizuku UserService — make sure Shizuku is running."
                    val pong = runCatching { svc.ping() }.getOrNull().orEmpty()
                    if (!pong.startsWith("pong")) {
                        return@runCatching false to "Shizuku UserService ping failed."
                    }
                    // Also grant WRITE_SECURE_SETTINGS opportunistically so we can cleanly clear
                    // any leftover entry in enabled_accessibility_services before disabling the component.
                    if (!AatoControlManager.hasSecureSettingsPermission(appCtx)) {
                        runCatching {
                            runShizukuCommand(
                                arrayOf(
                                    "pm",
                                    "grant",
                                    appCtx.packageName,
                                    "android.permission.WRITE_SECURE_SETTINGS",
                                ),
                            )
                        }
                    }
                    val hadA11yEnabled = AatoAccessibilityService.connected.value ||
                        AatoControlManager.isServiceEnabledInSettings(appCtx)
                    AatoApp.instance.prefs.shizukuControlEnabled = true
                    AatoApp.instance.prefs.bankingPausedByUser = false
                    AatoApp.instance.prefs.bankingPausedReasonApp = ""
                    AatoControlManager.disableService(appCtx, disableComponent = true)
                    AatoControlManager.cancelPausedNotification(appCtx)
                    runCatching { svc.disconnectAutomation() }

                    val gpayNote = if (hadA11yEnabled && AatoControlManager.isGPayIndiaInstalled(appCtx)) {
                        " Reboot once to clear GPay's prior latch — after that, GPay UPI will stay unblocked."
                    } else {
                        " Accessibility is permanently off & hidden."
                    }
                    true to "Zero-Accessibility Mode active ($pong).$gpayNote"
                }.getOrElse { err ->
                    Log.w(TAG, "Failed to enable Zero-Accessibility Shizuku Mode", err)
                    false to (err.message ?: "Shizuku control setup failed")
                }
                mainHandler.post { onComplete(result.first, result.second) }
            }
        }
    }

    fun requestAndGrantWriteSecureSettings(
        ctx: Context,
        onComplete: (success: Boolean, message: String) -> Unit,
    ) {
        val appCtx = ctx.applicationContext
        if (AatoControlManager.hasSecureSettingsPermission(appCtx)) {
            onComplete(true, "Already granted")
            return
        }
        withShizukuPermission(appCtx, REQ_CODE_GRANT, onComplete) {
            executePmGrantAsync(appCtx, onComplete)
        }
    }

    private fun withShizukuPermission(
        appCtx: Context,
        reqCode: Int,
        onComplete: (success: Boolean, message: String) -> Unit,
        onGranted: () -> Unit,
    ) {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            onComplete(false, "Shizuku isn't running — open Shizuku and start it first.")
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

    private fun executePmGrantAsync(
        ctx: Context,
        onComplete: (success: Boolean, message: String) -> Unit,
    ) {
        ioExec.execute {
            val result = runCatching {
                val (exitCode, errText) = runShizukuCommand(
                    arrayOf(
                        "pm",
                        "grant",
                        ctx.packageName,
                        "android.permission.WRITE_SECURE_SETTINGS",
                    ),
                )
                val grantedNow = AatoControlManager.hasSecureSettingsPermission(ctx)
                if (grantedNow || exitCode == 0) {
                    val prefs = AatoApp.instance.prefs
                    prefs.onDemandControlEnabled = true
                    AatoControlManager.disableService(ctx, disableComponent = prefs.deepBankingShieldEnabled)
                    true to "Granted! On-Demand Mode enabled — you can turn Shizuku & Wireless Debugging off."
                } else {
                    false to (errText.ifBlank { "pm grant exited with code $exitCode" })
                }
            }.getOrElse { err ->
                Log.w(TAG, "Shizuku pm grant failed", err)
                false to (err.message ?: "Shizuku grant failed")
            }

            mainHandler.post {
                onComplete(result.first, result.second)
            }
        }
    }
}
