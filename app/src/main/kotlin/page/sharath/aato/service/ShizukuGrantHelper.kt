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
 * Optional 1-tap Shizuku integration for granting `WRITE_SECURE_SETTINGS` directly on-device
 * without a PC. Once granted, `WRITE_SECURE_SETTINGS` persists across reboots so the user can
 * even stop Shizuku and disable Wireless Debugging afterward.
 */
object ShizukuGrantHelper {
    private const val TAG = "ShizukuGrantHelper"
    private const val REQ_CODE_GRANT = 4198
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

    fun requestAndGrantWriteSecureSettings(
        ctx: Context,
        onComplete: (success: Boolean, message: String) -> Unit,
    ) {
        val appCtx = ctx.applicationContext
        if (AatoControlManager.hasSecureSettingsPermission(appCtx)) {
            onComplete(true, "Already granted")
            return
        }
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            onComplete(false, "Shizuku isn't running — open Shizuku and start it first.")
            return
        }
        val hasShizukuPerm = runCatching {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        if (hasShizukuPerm) {
            executePmGrantAsync(appCtx, onComplete)
            return
        }

        val listener = object : Shizuku.OnRequestPermissionResultListener {
            override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                if (requestCode != REQ_CODE_GRANT) return
                runCatching { Shizuku.removeRequestPermissionResultListener(this) }
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    executePmGrantAsync(appCtx, onComplete)
                } else {
                    mainHandler.post {
                        onComplete(false, "Shizuku permission denied.")
                    }
                }
            }
        }
        runCatching {
            Shizuku.addRequestPermissionResultListener(listener)
            Shizuku.requestPermission(REQ_CODE_GRANT)
        }.onFailure { err ->
            runCatching { Shizuku.removeRequestPermissionResultListener(listener) }
            onComplete(false, err.message ?: "Failed to request Shizuku permission")
        }
    }

    private fun executePmGrantAsync(
        ctx: Context,
        onComplete: (success: Boolean, message: String) -> Unit,
    ) {
        ioExec.execute {
            val result = runCatching {
                val cmd = arrayOf(
                    "pm",
                    "grant",
                    ctx.packageName,
                    "android.permission.WRITE_SECURE_SETTINGS",
                )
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
                val grantedNow = AatoControlManager.hasSecureSettingsPermission(ctx)
                if (grantedNow || exitCode == 0) {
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
