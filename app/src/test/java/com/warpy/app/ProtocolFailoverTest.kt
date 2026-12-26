package com.warpy.app

import com.warpy.app.model.AppSettings
import com.warpy.app.model.Protocol
import com.warpy.app.model.VpnProfile
import com.warpy.app.vpn.LocalProxyConfig
import com.warpy.app.vpn.PrimaryRecoveryChecks
import com.warpy.app.vpn.FailoverPlan
import com.warpy.app.vpn.SingBoxConfigBuilder
import com.warpy.app.vpn.failoverPlan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

class ProtocolFailoverTest {
    private val vless = VpnProfile("main", Protocol.Vless, "vpn.example", 443, uuid = "test")
    private val hy = VpnProfile("backup", Protocol.Hysteria2, "VPN.example", 2443, password = "test")
    private val settings = AppSettings(profiles = listOf(hy, vless), activeProfileIndex = 1)

    @Test
    fun `Gecko preserves the Salamander backup in either import order`() {
        val regular = hy.copy(hysteria2ObfsType = "salamander", hysteria2ObfsPassword = "secret")
        val gecko = regular.copy(port = 2445, hysteria2ObfsType = "gecko")
        assertEquals(FailoverPlan(listOf(1, 0)), settings.copy(profiles = listOf(regular, vless, gecko)).failoverPlan())
        assertEquals(FailoverPlan(listOf(1, 2)), settings.copy(profiles = listOf(gecko, vless, regular)).failoverPlan())
        assertNull(settings.copy(profiles = listOf(gecko, vless, gecko)).failoverPlan())
        val config = JSONObject(SingBoxConfigBuilder.build(AppSettings(profiles = listOf(gecko))))
        assertEquals("gecko", config.getJSONArray("outbounds").getJSONObject(0).getJSONObject("obfs").getString("type"))
    }

    @Test
    fun `only pair one same server and group with preferred VLESS`() {
        assertEquals(FailoverPlan(listOf(1, 0)), settings.failoverPlan())
        assertNull(settings.copy(stabilityModeEnabled = false).failoverPlan())
        assertNull(settings.copy(activeProfileIndex = 0).failoverPlan())
        assertNull(settings.copy(profiles = listOf(hy.copy(group = "other"), vless)).failoverPlan())
        assertNull(settings.copy(profiles = listOf(hy.copy(server = "other"), vless)).failoverPlan())
        assertNull(settings.copy(profiles = listOf(hy, vless, hy.copy(port = 8443))).failoverPlan())
        assertNull(settings.copy(profiles = listOf(hy.copy(password = ""), vless)).failoverPlan())
    }

    @Test
    fun `selector keeps primary default and probes each transport independently`() {
        val config = JSONObject(SingBoxConfigBuilder.build(
            settings.copy(profiles = listOf(hy, vless, hy.copy(server = "unrelated"))),
            localProxy = LocalProxyConfig(18888, "probe", "test"),
        ))
        val outbounds = config.getJSONArray("outbounds")
        val selector = (0 until outbounds.length()).map(outbounds::getJSONObject).single { it.getString("tag") == "proxy" }
        assertEquals("profile_1", selector.getString("default"))
        assertEquals(2, selector.getJSONArray("outbounds").length())
        assertFalse(config.toString().contains("unrelated"))
        val users = config.getJSONArray("inbounds").getJSONObject(1).getJSONArray("users")
        val rules = config.getJSONObject("route").getJSONArray("rules")
        for ((i, tag) in listOf("profile_1", "profile_0").withIndex()) {
            val rule = rules.getJSONObject(i)
            assertEquals(tag, rule.getString("outbound"))
            assertEquals("health-proxy-in", rule.getJSONArray("inbound").getString(0))
            assertEquals(users.getJSONObject(i + 1).getString("username"), rule.getJSONArray("auth_user").getString(0))
        }
        assertEquals("proxy", rules.getJSONObject(2).getString("outbound"))
    }

    @Test
    fun `unreachable server falls through to approved profiles in order without widening the selector`() {
        val remote = vless.copy(server = "other.example")
        val remoteHy = hy.copy(server = "other.example")
        val unrelated = vless.copy(server = "unrelated.example")
        val chosen = settings.copy(
            profiles = listOf(hy, vless, unrelated, remoteHy, remote),
            reserveProfiles = listOf(vless, hy, remote, remoteHy, remote),
        )
        val root = JSONObject(SingBoxConfigBuilder.build(chosen, localProxy = LocalProxyConfig(18888, "probe", "test")))
        val outbounds = root.getJSONArray("outbounds")
        val selector = (0 until outbounds.length()).map(outbounds::getJSONObject).single { it.getString("tag") == "proxy" }
        val tags = listOf("profile_1", "profile_0", "profile_4", "profile_3")
        val ordered = selector.getJSONArray("outbounds")
        assertEquals(tags, (0 until ordered.length()).map(ordered::getString))
        assertEquals(5, root.getJSONArray("inbounds").getJSONObject(1).getJSONArray("users").length())
        assertFalse(root.toString().contains("unrelated.example"))
        assertFalse(SingBoxConfigBuilder.build(chosen.copy(stabilityModeEnabled = false)).contains("other.example"))
        val directBackup = chosen.copy(activeProfileIndex = 0, reserveProfiles = listOf(remote))
        assertEquals(listOf(0, 4), directBackup.failoverPlan()?.indices)
    }

    @Test
    fun `dead pair and bad VPN path fall through to the next verified server`() = runBlocking {
        val plan = FailoverPlan(listOf(1, 0, 4, 3))
        val selected = mutableListOf<String>()
        assertTrue(plan.tryAlternatives("profile_1", false,
            probe = { it != "profile_0" },
            select = { selected.add(it) },
            verify = { it == "profile_3" },
        ))
        assertEquals(listOf("profile_4", "profile_1", "profile_3"), selected)
        selected.clear()
        assertTrue(plan.tryAlternatives("profile_3", false,
            probe = { it == "profile_4" },
            select = { selected.add(it) },
            verify = { true },
        ))
        assertEquals(listOf("profile_4"), selected)
    }

    @Test
    fun `unsuccessful return restores the live backup without trying a third profile`() = runBlocking {
        val plan = FailoverPlan(listOf(1, 0, 4, 3))
        val selected = mutableListOf<String>()
        assertFalse(plan.tryAlternatives("profile_4", true,
            probe = { assertEquals("profile_1", it); true },
            select = { selected.add(it) },
            verify = { false },
        ))
        assertEquals(listOf("profile_1", "profile_4"), selected)
        assertFalse(plan.tryAlternatives("profile_99", false,
            probe = { error("unexpected probe") },
            select = { error("unexpected selection") },
            verify = { error("unexpected verification") },
        ))
    }

    @Test
    fun `transient recovery is insufficient to leave backup`() {
        val checks = PrimaryRecoveryChecks()
        listOf(true, true, false, true, true).forEach { assertFalse(checks.record(it)) }
        assertTrue(checks.record(true))
        assertFalse(checks.record(true))
    }
}
