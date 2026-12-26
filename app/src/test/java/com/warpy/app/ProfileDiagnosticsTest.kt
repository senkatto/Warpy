package com.warpy.app

import com.warpy.app.model.AppSettings
import com.warpy.app.model.Diagnostics
import com.warpy.app.model.Protocol
import com.warpy.app.model.VpnProfile
import com.warpy.app.model.VpnStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProfileDiagnosticsTest {
    private val settings = AppSettings(
        profiles = listOf(
            VpnProfile("Private primary", Protocol.Vless, "private.example", 443),
            VpnProfile("Private backup", Protocol.Hysteria2, "private.example", 2443, password = "secret"),
        ),
    )
    private val connected = Diagnostics(status = VpnStatus.Connected, runtimeProfileIndex = 1, message = "private.example")

    @Test
    fun `report separates live and preferred profile and omits endpoint details`() {
        val events = listOf("100|connected|secret", "200|error|private.example", "300|secret|connected", "malformed")
        val report = diagnosticReport(settings, connected, 123, events)
        assertEquals(1, settings.runtimeProfileIndex(connected))
        assertTrue("selectedProtocol=VLESS" in report)
        assertTrue("activeProtocol=Hysteria2" in report)
        assertTrue("onBackup=true" in report)
        assertTrue("lastVerifiedAtMs=123" in report)
        assertTrue("event=100 connected" in report)
        assertTrue("event=200 error" in report)
        assertFalse(report.contains("private", ignoreCase = true))
        assertFalse("secret" in report)
    }

    @Test
    fun `stale or invalid runtime index is not presented as an active profile`() {
        val states = listOf(
            connected.copy(status = VpnStatus.Connecting),
            connected.copy(status = VpnStatus.Idle),
            connected.copy(runtimeProfileIndex = 9),
            connected.copy(runtimeProfileIndex = null),
        )
        for (state in states) {
            assertNull(settings.runtimeProfileIndex(state))
            val report = diagnosticReport(settings, state, 123, emptyList())
            assertFalse("onBackup=" in report)
            assertFalse("lastVerifiedAtMs=" in report)
            assertFalse("activeProtocol=Hysteria2" in report)
        }
    }

    @Test
    fun `unsupported QR lengths fall back to copying the profile`() {
        assertNull(profileQrMatrix("vless://" + "a".repeat(4_000), 720))
        assertNull(profileQrMatrix("", 720))
        assertNotNull(profileQrMatrix("vless://test.example#Мой", 720))
    }
}
