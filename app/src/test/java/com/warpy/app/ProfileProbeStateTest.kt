package com.warpy.app

import com.warpy.app.model.AppSettings
import com.warpy.app.model.Protocol
import com.warpy.app.model.VpnProfile
import com.warpy.app.vpn.SingBoxConfigBuilder
import com.warpy.app.vpn.LocalProxyConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.json.JSONObject

class ProfileProbeStateTest {
    @Test
    fun `cancelled checks are not negative results and cannot extend another result`() {
        val success = ProfileProbeResult(ProfileProbeStatus.Available, 93, checkedAtMillis = 100)
        val results = mapOf(
            1 to success,
            2 to ProfileProbeResult(ProfileProbeStatus.Checking),
            3 to ProfileProbeResult(ProfileProbeStatus.Unavailable),
        ).completedProbes()
        assertEquals(setOf(1, 3), results.keys)
        assertTrue(results.getValue(1).isFresh(101))
        assertFalse(results.getValue(1).isFresh(180_100))
        assertFalse(results.getValue(3).isFresh(101))
    }

    @Test
    fun `missing latency does not declare a live session unavailable`() {
        assertEquals(ProfileProbeStatus.NoMeasurement, connectedProbeResult(null).status)
        assertEquals(ProfileProbeResult(ProfileProbeStatus.Available, 64), connectedProbeResult(64))
    }

    @Test
    fun `independent probes select a physical interface and only dial requested profiles`() {
        val profile = VpnProfile(name = "test", protocol = Protocol.Vless, server = "192.0.2.1", port = 443)
        val root = JSONObject(SingBoxConfigBuilder.buildProbe(
            AppSettings(profiles = listOf(profile, profile.copy(server = "192.0.2.2"))),
            LocalProxyConfig(10080, "session", "test-secret"), listOf(1),
        ))
        assertTrue(root.getJSONObject("route").getBoolean("auto_detect_interface"))
        assertFalse(root.has("experimental"))
        val inbound = root.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("http", inbound.getString("type"))
        assertEquals("127.0.0.1", inbound.getString("listen"))
        assertEquals(1, inbound.getJSONArray("users").length())
        val route = root.getJSONObject("route")
        val rules = route.getJSONArray("rules")
        assertEquals("session-profile_1", rules.getJSONObject(0).getJSONArray("auth_user").getString(0))
        assertEquals("profile_1", rules.getJSONObject(0).getString("outbound"))
        assertEquals("block", rules.getJSONObject(1).getString("outbound"))
        assertEquals("block", route.getString("final"))
        assertEquals("profile_1", root.getJSONArray("outbounds").getJSONObject(0).getString("tag"))
        assertFalse(root.toString().contains("profile_0"))
    }
}
