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
    fun bankingMatcherCoversGlobalBankingAppsAndAvoidsFalsePositives() {
        val expectedBanking = listOf(
            "com.snapwork.hdfc",
            "com.csam.icici.bank.imobile",
            "com.sbi.lotusintouch",
            "com.phonepe.app",
            "com.google.android.apps.nbu.paisa.user",
            "com.emiratesnbd.mobilebanking",
            "ae.wio.personal",
            "com.revolut.revolut",
            "com.chase.sig.android",
            "com.infonow.bofa",
            "com.acme.mobilebanking",
            "com.local.bank.app",
        )
        for (pkg in expectedBanking) {
            assertTrue("Expected banking match for $pkg", BankingAppMatcher.isProtected(pkg))
        }

        val nonBanking = listOf(
            "com.whatsapp",
            "com.android.settings",
            "com.spotify.music",
            "com.example.powerbank.monitor",
            "com.example.wordbank.trainer",
            "page.sharath.aato",
            "page.sharath.aato.dev",
        )
        for (pkg in nonBanking) {
            assertFalse("Unexpected banking match for $pkg", BankingAppMatcher.isProtected(pkg))
        }
    }

    @Test
    fun bankingMatcherHonorsUserOverrides() {
        val customBank = "com.custom.localcreditunion"
        assertFalse(BankingAppMatcher.isProtected(customBank))
        assertTrue(
            BankingAppMatcher.isProtected(
                packageName = customBank,
                extraProtected = setOf(customBank),
            ),
        )
        assertFalse(
            BankingAppMatcher.isProtected(
                packageName = "com.snapwork.hdfc",
                excluded = setOf("com.snapwork.hdfc"),
            ),
        )
    }
}
