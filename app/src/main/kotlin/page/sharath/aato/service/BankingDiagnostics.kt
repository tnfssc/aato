package page.sharath.aato.service

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import android.view.accessibility.AccessibilityManager

/**
 * Real-time device preflight scanner showing every signal that strict banking / RASP SDKs
 * (ENBD X, OCBC, DBS, HDFC, ICICI, SBI YONO, Promon SHIELD, Appdome, Zimperium, DexGuard)
 * inspect on launch.
 */
object BankingDiagnostics {

    enum class Severity { PASS, WARN, FAIL }

    data class CheckItem(
        val id: String,
        val title: String,
        val detail: String,
        val severity: Severity,
    )

    data class Report(
        val items: List<CheckItem>,
        val aatoSideloaded: Boolean,
        val installerPackage: String?,
        val gpayIndiaInstalled: Boolean = false,
        val strictUpiAppsInstalled: List<String> = emptyList(),
    ) {
        val blockerCount: Int get() = items.count { it.severity == Severity.FAIL }
        val warningCount: Int get() = items.count { it.severity == Severity.WARN }
    }

    private val TRUSTED_STORES = setOf(
        "com.android.vending",
        "com.sec.android.app.samsungapps",
        "com.huawei.appmarket",
        "com.amazon.venezia",
    )

    fun scan(ctx: Context): Report {
        val items = mutableListOf<CheckItem>()
        val pm = ctx.packageManager
        val am = ctx.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager

        // 1. Aato Accessibility Service (active & PackageManager component visibility)
        val aatoA11yActive = AatoAccessibilityService.connected.value || AatoControlManager.isServiceEnabledInSettings(ctx)
        val aatoA11yCompEnabled = AatoControlManager.isAccessibilityComponentEnabled(ctx)
        items.add(
            when {
                aatoA11yActive -> CheckItem(
                    id = "aato_a11y",
                    title = "Aato Screen Control",
                    detail = "Enabled — strict banking apps block active Accessibility Services",
                    severity = Severity.FAIL,
                )
                aatoA11yCompEnabled -> CheckItem(
                    id = "aato_a11y",
                    title = "Aato Screen Control",
                    detail = "Off, but manifest component is still visible to sideload scanners",
                    severity = Severity.WARN,
                )
                else -> CheckItem(
                    id = "aato_a11y",
                    title = "Aato Screen Control",
                    detail = "Off & component hidden from installed Accessibility queries",
                    severity = Severity.PASS,
                )
            },
        )

        // 2. Aato Notification Listener (OTP / notification access check)
        val aatoNotifActive = AatoNotificationListener.connected.value || AatoControlManager.isNotificationAccessGranted(ctx)
        val aatoNotifCompEnabled = AatoControlManager.isNotificationComponentEnabled(ctx)
        items.add(
            when {
                aatoNotifActive -> CheckItem(
                    id = "aato_notif",
                    title = "Aato Notification Listener",
                    detail = "Active — some banks flag third-party notification access",
                    severity = Severity.WARN,
                )
                aatoNotifCompEnabled -> CheckItem(
                    id = "aato_notif",
                    title = "Aato Notification Listener",
                    detail = "Off (component visible)",
                    severity = Severity.PASS,
                )
                else -> CheckItem(
                    id = "aato_notif",
                    title = "Aato Notification Listener",
                    detail = "Off & component hidden",
                    severity = Severity.PASS,
                )
            },
        )

        // 3. Aato Floating Overlay
        val overlayAttached = AatoAccessibilityService.instance?.overlay?.isAnyOverlayAttached() == true
        items.add(
            CheckItem(
                id = "aato_overlay",
                title = "Aato Floating Overlay",
                detail = if (overlayAttached) "Currently attached (auto-hides over banking apps & lockscreen)" else "Detached & clean",
                severity = if (overlayAttached) Severity.WARN else Severity.PASS,
            ),
        )

        // 4. Other enabled third-party Accessibility Services on the phone
        val otherEnabledA11y = runCatching {
            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .mapNotNull { info ->
                    val pkg = info.resolveInfo?.serviceInfo?.packageName.orEmpty()
                    if (pkg.isBlank() || pkg == ctx.packageName || isSystemPkg(ctx, pkg)) null
                    else appLabel(ctx, pkg)
                }
                .distinct()
        }.getOrDefault(emptyList())
        items.add(
            if (otherEnabledA11y.isEmpty()) {
                CheckItem(
                    id = "other_a11y",
                    title = "Other Accessibility apps",
                    detail = "None enabled",
                    severity = Severity.PASS,
                )
            } else {
                CheckItem(
                    id = "other_a11y",
                    title = "Other Accessibility apps (${otherEnabledA11y.size})",
                    detail = "Active: ${otherEnabledA11y.take(3).joinToString(", ")}",
                    severity = Severity.FAIL,
                )
            },
        )

        // 5. Other sideloaded installed Accessibility apps (even if toggled OFF!)
        val otherSideloadedA11y = runCatching {
            am.installedAccessibilityServiceList
                .mapNotNull { info ->
                    val pkg = info.resolveInfo?.serviceInfo?.packageName.orEmpty()
                    if (pkg.isBlank() || pkg == ctx.packageName || isSystemPkg(ctx, pkg)) return@mapNotNull null
                    val installer = runCatching { pm.getInstallSourceInfo(pkg).installingPackageName }.getOrNull()
                    if (installer != null && installer in TRUSTED_STORES) null else appLabel(ctx, pkg)
                }
                .distinct()
        }.getOrDefault(emptyList())
        if (otherSideloadedA11y.isNotEmpty()) {
            items.add(
                CheckItem(
                    id = "other_sideloaded_a11y",
                    title = "Other sideloaded Accessibility apps",
                    detail = "Visible to strict banks: ${otherSideloadedA11y.take(3).joinToString(", ")}",
                    severity = Severity.WARN,
                ),
            )
        }

        // 6. Active VPN (ENBD X and several MENA/EU banks block active VPNs)
        val vpnActive = runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }.getOrDefault(false)
        items.add(
            CheckItem(
                id = "vpn",
                title = "VPN connection",
                detail = if (vpnActive) "Active — banks like ENBD X frequently block active VPNs" else "Not active",
                severity = if (vpnActive) Severity.WARN else Severity.PASS,
            ),
        )

        // 7. Developer Options & USB Debugging
        val devOpts = runCatching {
            Settings.Global.getInt(ctx.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
        }.getOrDefault(false)
        val adbOn = runCatching {
            Settings.Global.getInt(ctx.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
        }.getOrDefault(false)
        items.add(
            when {
                adbOn -> CheckItem(
                    id = "dev_opts",
                    title = "USB Debugging & Developer Options",
                    detail = "Enabled — turn off after granting permissions if your bank checks ADB",
                    severity = Severity.WARN,
                )
                devOpts -> CheckItem(
                    id = "dev_opts",
                    title = "Developer Options",
                    detail = "Enabled — some banks flag Developer Options",
                    severity = Severity.WARN,
                )
                else -> CheckItem(
                    id = "dev_opts",
                    title = "Developer Options & USB Debugging",
                    detail = "Off",
                    severity = Severity.PASS,
                )
            },
        )

        val installer = runCatching { pm.getInstallSourceInfo(ctx.packageName).installingPackageName }.getOrNull()
        val sideloaded = installer == null || installer !in TRUSTED_STORES
        val gpayInstalled = AatoControlManager.isGPayIndiaInstalled(ctx)
        val strictUpiApps = AatoControlManager.installedStrictUpiApps(ctx).map { it.second }

        // 8. Google Pay India (v356+) UPI reboot-latch check
        if (gpayInstalled) {
            val prefs = page.sharath.aato.AatoApp.instance.prefs
            val shizukuZeroA11y = prefs.shizukuControlEnabled && ShizukuControlClient.isShizukuPermitted()
            val hasSecure = AatoControlManager.hasSecureSettingsPermission(ctx)
            val onDemandOn = hasSecure && prefs.onDemandControlEnabled
            items.add(
                0,
                when {
                    shizukuZeroA11y && !aatoA11yActive && !aatoA11yCompEnabled -> CheckItem(
                        id = "gpay_india_upi",
                        title = "Google Pay India · Zero-A11y safe",
                        detail = "Shizuku UiAutomation controls the screen without ever enabling Accessibility. If GPay latched earlier, one final reboot clears it permanently.",
                        severity = Severity.PASS,
                    )
                    aatoA11yActive -> CheckItem(
                        id = "gpay_india_upi",
                        title = "Google Pay India · UPI reboot-latch risk",
                        detail = "GPay 356+ latches active Accessibility Services until a full reboot. Switch to Zero-Accessibility Mode (Shizuku) below and reboot once.",
                        severity = Severity.FAIL,
                    )
                    onDemandOn && !aatoA11yCompEnabled -> CheckItem(
                        id = "gpay_india_upi",
                        title = "Google Pay India · Hidden while idle",
                        detail = "Off & hidden while idle. Note: GPay 356+ may re-latch after an On-Demand task enables Accessibility — use Zero-Accessibility Mode (Shizuku) to avoid reboots.",
                        severity = Severity.WARN,
                    )
                    !aatoA11yCompEnabled -> CheckItem(
                        id = "gpay_india_upi",
                        title = "Google Pay India · Hidden & paused",
                        detail = "Aato Accessibility is off & hidden. Reboot once if GPay already showed the reboot prompt.",
                        severity = Severity.PASS,
                    )
                    else -> CheckItem(
                        id = "gpay_india_upi",
                        title = "Google Pay India · Component visible",
                        detail = "Enable Zero-Accessibility Mode (Shizuku) or Banking Safe to hide Aato's Accessibility component.",
                        severity = Severity.WARN,
                    )
                },
            )
        }

        return Report(
            items = items,
            aatoSideloaded = sideloaded,
            installerPackage = installer,
            gpayIndiaInstalled = gpayInstalled,
            strictUpiAppsInstalled = strictUpiApps,
        )
    }

    private fun isSystemPkg(ctx: Context, pkg: String): Boolean {
        if (pkg.startsWith("com.android.") || pkg.startsWith("com.google.android.marvin.")) return true
        return runCatching {
            val ai = ctx.packageManager.getApplicationInfo(pkg, 0)
            (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
        }.getOrDefault(false)
    }

    private fun appLabel(ctx: Context, pkg: String): String = runCatching {
        val ai = ctx.packageManager.getApplicationInfo(pkg, 0)
        ctx.packageManager.getApplicationLabel(ai).toString()
    }.getOrDefault(pkg)
}
