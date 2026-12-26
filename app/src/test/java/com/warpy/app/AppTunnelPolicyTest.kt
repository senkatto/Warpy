package com.warpy.app

import com.warpy.app.model.AppSettings
import com.warpy.app.model.AppTunnelMode
import com.warpy.app.vpn.appTunnelPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AppTunnelPolicyTest {
    private val self = "com.warpy.app"

    @Test
    fun includeUsesExactSelectedPackagesAndTheVpnOwner() {
        val apps = mutableSetOf("org.browser", self)
        val policy = AppSettings(appTunnelMode = AppTunnelMode.Include, tunneledApps = apps).appTunnelPolicy()
        apps += "org.other"
        val rules = mutableMapOf<String, Boolean>()
        policy.applyTo(self) { pkg, include -> rules[pkg] = include; true }
        assertEquals(mapOf("org.browser" to true, self to true), rules)
    }

    @Test
    fun exclusionDoesNotAddWarpyAndUnexpectedErrorsAbortEstablishment() {
        val policy = AppSettings(appTunnelMode = AppTunnelMode.Exclude, tunneledApps = setOf("org.other", self)).appTunnelPolicy()
        val rules = mutableMapOf<String, Boolean>()
        policy.applyTo(self) { pkg, include -> rules[pkg] = include; true }
        assertEquals(mapOf("org.other" to false), rules)
        assertFailsWith<SecurityException> { policy.applyTo(self) { _, _ -> throw SecurityException() } }
    }

    @Test
    fun missingOrSelfOnlyAllowListNeverTurnsIntoAnUnrestrictedVpn() {
        for (apps in listOf(emptySet(), setOf(self), setOf("uninstalled"))) {
            val policy = AppSettings(appTunnelMode = AppTunnelMode.Include, tunneledApps = apps).appTunnelPolicy()
            assertFailsWith<IllegalStateException> { policy.applyTo(self) { pkg, _ -> pkg == self } }
        }
    }
}
