package page.sharath.aato.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PolicyGuardTest {
    @Test
    fun defaultPolicyHasNoUnaskedBlocks() {
        val guard = PolicyGuard()
        assertFalse(guard.isBlocked("com.x8bit.bitwarden"))
        assertFalse(guard.isBlocked("com.chase.sig.android"))
        assertNull(guard.checkActionAllowed("com.chase.sig.android", "Confirm Transfer", approvedForStep = false))
        assertEquals("Code 849201", guard.redactSensitiveText("Code 849201"))
    }

    @Test
    fun respectsExplicitUserBlockedPackages() {
        val guard = PolicyGuard(blockedPackages = setOf("com.example.secret"))
        assertEquals(PolicyGuard.AppTier.BLOCKED, guard.tierFor("com.example.secret"))
        assertNotNull(guard.checkActionAllowed("com.example.secret", "Open", approvedForStep = false))
        assertEquals(PolicyGuard.AppTier.ALLOWED, guard.tierFor("com.android.settings"))
    }
}
