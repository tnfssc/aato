package page.sharath.aato.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BankingCompatibilityCoreTest {

    @Test
    fun accessibilityCodecPreservesOtherServicesWhenAddingAndRemoving() {
        val talkback = "com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService"
        val aatoPkg = "page.sharath.aato"
        val aatoCls = "page.sharath.aato.service.AatoAccessibilityService"

        val added = AccessibilityListCodec.addService(talkback, aatoPkg, aatoCls)
        assertEquals("$talkback:$aatoPkg/$aatoCls", added)
        assertTrue(AccessibilityListCodec.containsService(added, aatoPkg, aatoCls))

        // Idempotent add even when shorthand form already exists
        val withShort = "$talkback:$aatoPkg/.service.AatoAccessibilityService"
        assertTrue(AccessibilityListCodec.containsService(withShort, aatoPkg, aatoCls))
        val deduped = AccessibilityListCodec.addService(withShort, aatoPkg, aatoCls)
        assertEquals("$talkback:$aatoPkg/$aatoCls", deduped)

        // Remove leaves TalkBack intact
        val removed = AccessibilityListCodec.removeService(withShort, aatoPkg, aatoCls)
        assertTrue(removed.removed)
        assertTrue(removed.hasRemainingServices)
        assertEquals(talkback, removed.updatedValue)

        // Removing sole service empties list cleanly
        val soleRemoved = AccessibilityListCodec.removeService("$aatoPkg/$aatoCls", aatoPkg, aatoCls)
        assertTrue(soleRemoved.removed)
        assertFalse(soleRemoved.hasRemainingServices)
        assertEquals("", soleRemoved.updatedValue)
    }

    @Test
    fun codecWorksForNotificationListenersToo() {
        val wearOs = "com.google.android.wearable.app/com.google.android.clockwork.companion.NotificationListener"
        val aatoPkg = "page.sharath.aato"
        val aatoNotifCls = "page.sharath.aato.service.AatoNotificationListener"

        val added = AccessibilityListCodec.addService(wearOs, aatoPkg, aatoNotifCls)
        assertEquals("$wearOs:$aatoPkg/$aatoNotifCls", added)
        assertTrue(AccessibilityListCodec.containsService(added, aatoPkg, aatoNotifCls))

        val removed = AccessibilityListCodec.removeService(added, aatoPkg, aatoNotifCls)
        assertTrue(removed.removed)
        assertTrue(removed.hasRemainingServices)
        assertEquals(wearOs, removed.updatedValue)
    }

    @Test
    fun bankingMatcherCoversGlobalBankingAppsAndAvoidsFalsePositives() {
        val expectedBanking = listOf(
            "com.emiratesnbd.android",
            "com.emiratesnbd.mobilebanking",
            "ae.wio.personal",
            "ae.uaepass.mainapp",
            "com.snapwork.hdfc",
            "com.csam.icici.bank.imobile",
            "com.sbi.lotusintouch",
            "com.phonepe.app",
            "com.google.android.apps.nbu.paisa.user",
            "com.ocbc.mobile",
            "com.dbs.sg.dbsmbanking",
            "sg.gov.ndi.singpass",
            "com.revolut.revolut",
            "com.chase.sig.android",
            "com.infonow.bofa",
            "com.acme.mobilebanking",
            "com.local.bank.app",
            "com.google.android.apps.authenticator2",
        )
        for (pkg in expectedBanking) {
            assertTrue("Expected banking match for $pkg", BankingAppMatcher.isProtected(pkg))
        }

        // Label-based detection for unknown local banks
        assertTrue(BankingAppMatcher.isProtected("com.xyz.app", appLabel = "ENBD X"))
        assertTrue(BankingAppMatcher.isProtected("com.xyz.finance", appLabel = "First Abu Dhabi Bank"))

        val nonBanking = listOf(
            "com.whatsapp",
            "com.android.settings",
            "com.spotify.music",
            "com.example.powerbank.monitor",
            "com.example.wordbank.trainer",
            "com.example.mediaplayer",
            "page.sharath.aato",
            "page.sharath.aato.dev",
        )
        for (pkg in nonBanking) {
            assertFalse("Unexpected banking match for $pkg", BankingAppMatcher.isProtected(pkg))
        }
    }

    @Test
    fun bankingMatcherHonorsUserOverrides() {
        val customApp = "com.custom.acmeapp"
        assertFalse(BankingAppMatcher.isProtected(customApp))
        assertTrue(
            BankingAppMatcher.isProtected(
                packageName = customApp,
                extraProtected = setOf(customApp),
            ),
        )
        assertFalse(
            BankingAppMatcher.isProtected(
                packageName = "com.emiratesnbd.android",
                excluded = setOf("com.emiratesnbd.android"),
            ),
        )
    }

    @Test
    fun bankingGuardPolicyAutoPausesWhenIdleAndOffersOptionWhenLive() {
        val bank = "com.emiratesnbd.android"

        // 1. Idle + auto-pause ON -> AUTO_PAUSE
        val idleAutoPause = BankingGuardPolicy.evaluate(
            packageName = bank,
            isProtectedBankingApp = true,
            isLiveSession = false,
            autoPauseEnabled = true,
            hideOverlayEnabled = true,
        )
        assertEquals(BankingGuardPolicy.Action.AUTO_PAUSE, idleAutoPause.action)
        assertTrue(idleAutoPause.shouldHideIdleOverlay)
        assertFalse(idleAutoPause.shouldShowLivePrompt)

        // 2. Live + banking app -> OFFER_LIVE_PAUSE (never silently kills live session!)
        val liveOffer = BankingGuardPolicy.evaluate(
            packageName = bank,
            isProtectedBankingApp = true,
            isLiveSession = true,
            autoPauseEnabled = true,
            hideOverlayEnabled = true,
        )
        assertEquals(BankingGuardPolicy.Action.OFFER_LIVE_PAUSE, liveOffer.action)
        assertTrue(liveOffer.shouldShowLivePrompt)
        assertFalse(liveOffer.shouldClearDismissal)

        // 3. Live + dismissed for this exact banking app -> respects dismissal
        val liveDismissed = BankingGuardPolicy.evaluate(
            packageName = bank,
            isProtectedBankingApp = true,
            isLiveSession = true,
            autoPauseEnabled = true,
            hideOverlayEnabled = true,
            dismissedForPackage = bank,
        )
        assertEquals(BankingGuardPolicy.Action.KEEP_LIVE_DISMISSED, liveDismissed.action)
        assertFalse(liveDismissed.shouldShowLivePrompt)

        // 4. Transitioning Live -> Idle on banking app without dismissal -> AUTO_PAUSE
        val endedLive = BankingGuardPolicy.evaluate(
            packageName = bank,
            isProtectedBankingApp = true,
            isLiveSession = false,
            autoPauseEnabled = true,
            hideOverlayEnabled = true,
            dismissedForPackage = null,
        )
        assertEquals(BankingGuardPolicy.Action.AUTO_PAUSE, endedLive.action)

        // 5. Leaving banking app -> CLEAR resets dismissal
        val leftBank = BankingGuardPolicy.evaluate(
            packageName = "com.whatsapp",
            isProtectedBankingApp = false,
            isLiveSession = true,
            autoPauseEnabled = true,
            hideOverlayEnabled = true,
            dismissedForPackage = bank,
        )
        assertEquals(BankingGuardPolicy.Action.CLEAR, leftBank.action)
        assertTrue(leftBank.shouldClearDismissal)
        assertFalse(leftBank.shouldShowLivePrompt)

        // 6. Idle + auto-pause OFF + hideOverlay ON -> HIDE_IDLE_OVERLAY only (opt-in auto-pause)
        val idleHideOnly = BankingGuardPolicy.evaluate(
            packageName = bank,
            isProtectedBankingApp = true,
            isLiveSession = false,
            autoPauseEnabled = false,
            hideOverlayEnabled = true,
        )
        assertEquals(BankingGuardPolicy.Action.HIDE_IDLE_OVERLAY, idleHideOnly.action)
        assertTrue(idleHideOnly.shouldHideIdleOverlay)
        assertFalse(idleHideOnly.shouldShowLivePrompt)

        // 7. Strict UPI latch app registry covers GPay India and honors exclusions
        val gpay = BankingAppMatcher.GPAY_INDIA_PACKAGE
        assertTrue(BankingAppMatcher.isStrictLatchApp(gpay))
        assertTrue(BankingAppMatcher.isProtected(gpay))
        assertFalse(BankingAppMatcher.isStrictLatchApp(gpay, excluded = setOf(gpay)))
        assertFalse(BankingAppMatcher.isStrictLatchApp("com.whatsapp"))
    }
}
