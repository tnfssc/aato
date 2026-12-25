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
}
