package com.warpy.app

import com.warpy.app.model.AppSettings
import com.warpy.app.model.Protocol
import com.warpy.app.model.VpnProfile
import com.warpy.app.vpn.LocalProxyConfig
import com.warpy.app.vpn.PrimaryRecoveryChecks
import com.warpy.app.vpn.ProtocolPair
import com.warpy.app.vpn.SingBoxConfigBuilder
import com.warpy.app.vpn.protocolPair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.json.JSONObject

class ProtocolFailoverTest {
    private val vless = VpnProfile("main", Protocol.Vless, "vpn.example", 443, uuid = "test")
    private val hy = VpnProfile("backup", Protocol.Hysteria2, "VPN.example", 2443, password = "test")
    private val settings = AppSettings(profiles = listOf(hy, vless), activeProfileIndex = 1)

    @Test
    fun `Gecko preserves the Salamander backup in either import order`() {
        val regular = hy.copy(hysteria2ObfsType = "salamander", hysteria2ObfsPassword = "secret")
        val gecko = regular.copy(port = 2445, hysteria2ObfsType = "gecko")
        assertEquals(ProtocolPair(1, 0), settings.copy(profiles = listOf(regular, vless, gecko)).protocolPair())
        assertEquals(ProtocolPair(1, 2), settings.copy(profiles = listOf(gecko, vless, regular)).protocolPair())
        assertNull(settings.copy(profiles = listOf(gecko, vless, gecko)).protocolPair())
        val config = JSONObject(SingBoxConfigBuilder.build(AppSettings(profiles = listOf(gecko))))
        assertEquals("gecko", config.getJSONArray("outbounds").getJSONObject(0).getJSONObject("obfs").getString("type"))
    }

    @Test
    fun `only pair one same server and group with preferred VLESS`() {
        assertEquals(ProtocolPair(1, 0), settings.protocolPair())
        assertNull(settings.copy(stabilityModeEnabled = false).protocolPair())
        assertNull(settings.copy(activeProfileIndex = 0).protocolPair())
        assertNull(settings.copy(profiles = listOf(hy.copy(group = "other"), vless)).protocolPair())
        assertNull(settings.copy(profiles = listOf(hy.copy(server = "other"), vless)).protocolPair())
        assertNull(settings.copy(profiles = listOf(hy, vless, hy.copy(port = 8443))).protocolPair())
        assertNull(settings.copy(profiles = listOf(hy.copy(password = ""), vless)).protocolPair())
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
    fun `transient recovery is insufficient to leave backup`() {
        val checks = PrimaryRecoveryChecks()
        listOf(true, true, false, true, true).forEach { assertFalse(checks.record(it)) }
        assertTrue(checks.record(true))
        assertFalse(checks.record(true))
    }
}
