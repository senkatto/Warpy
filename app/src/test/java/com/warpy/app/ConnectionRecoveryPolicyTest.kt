package com.warpy.app

import com.warpy.app.vpn.COMMAND_HANDSHAKE_RETRY_DELAY_MS
import com.warpy.app.vpn.MAX_COMMAND_HANDSHAKE_ATTEMPTS
import com.warpy.app.vpn.NETWORK_CHANGE_DEBOUNCE_MS
import com.warpy.app.vpn.UpstreamIdentity
import com.warpy.app.vpn.WATCHDOG_RECOVERY
import com.warpy.app.vpn.shouldTryCellularRescue
import com.warpy.app.vpn.hasSameConnection
import com.warpy.app.vpn.isHandoverCandidatePhysicalNetwork
import com.warpy.app.vpn.isUsablePhysicalNetwork
import com.warpy.app.vpn.physicalNetworkPriority
import com.warpy.app.vpn.shouldRetryCommandHandshake
import com.warpy.app.vpn.tunnelWatchdogIntervalMillis
import com.warpy.app.vpn.weakWifiSignal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConnectionRecoveryPolicyTest {
    @Test
    fun `strong wifi rescue only runs on the same connection after an opted in watchdog failure`() {
        val wifi = UpstreamIdentity(12, "wlan0", isValidated = true)
        assertTrue(shouldTryCellularRescue(WATCHDOG_RECOVERY, true, true, wifi, wifi))
        assertFalse(shouldTryCellularRescue(WATCHDOG_RECOVERY, true, false, wifi, wifi))
        assertFalse(shouldTryCellularRescue(WATCHDOG_RECOVERY, false, true, wifi, wifi))
        assertFalse(shouldTryCellularRescue("screen-on", true, true, wifi, wifi))
        assertFalse(shouldTryCellularRescue(WATCHDOG_RECOVERY, true, true, wifi, null))
        assertFalse(shouldTryCellularRescue(WATCHDOG_RECOVERY, true, true, wifi, wifi.copy(networkHandle = 13)))
        val weak = wifi.copy(wifiAtRisk = true)
        assertFalse(shouldTryCellularRescue(WATCHDOG_RECOVERY, true, true, weak, weak))
    }

    @Test
    fun `a gradual fade starts early checks and a small bounce does not end them`() {
        var weak = false
        val changes = listOf(-63, -72, -79, -76, -81, -72, -68).map { rssi ->
            weak = weakWifiSignal(rssi, weak)
            weak
        }
        assertEquals(listOf(false, false, true, true, true, true, false), changes)
        assertFalse(weakWifiSignal(Int.MIN_VALUE, false))
        assertFalse(weakWifiSignal(-127, false))
        assertTrue(tunnelWatchdogIntervalMillis(false, 0, wifiAtRisk = true) <= 2_000L)
        assertTrue(tunnelWatchdogIntervalMillis(false, 1, wifiAtRisk = true) <= 5_000L)
    }

    @Test
    fun `only proven wifi failure lets validated cellular beat preferred validated wifi`() {
        val healthy = physicalNetworkPriority(true, false, true, false, false, true, true)
        val failed = physicalNetworkPriority(true, false, true, false, false, true, true, wifiProbeFailed = true)
        val ready = physicalNetworkPriority(true, false, false, true, true, false)
        val pending = physicalNetworkPriority(false, false, false, true, true, false, true)
        assertTrue(healthy > ready)
        assertTrue(ready > failed)
        assertTrue(failed > pending)
    }

    @Test
    fun `healthy screen off tunnel uses at most twelve scheduled probes an hour`() {
        val interval = tunnelWatchdogIntervalMillis(isInteractive = false, consecutiveFailures = 0)
        assertEquals(12L, 3_600_000L / interval)
    }

    @Test
    fun `interactive and failed tunnels keep prompt watchdog recovery`() {
        assertEquals(30_000L, tunnelWatchdogIntervalMillis(true, 0))
        assertEquals(2_000L, tunnelWatchdogIntervalMillis(false, 1))
        assertEquals(2_000L, tunnelWatchdogIntervalMillis(true, 1))
        assertEquals(2_000L, tunnelWatchdogIntervalMillis(false, 1, wifiAtRisk = true, successfulChecks = 4))
    }

    @Test
    fun `only a validated usable physical network is accepted`() {
        assertTrue(
            isUsablePhysicalNetwork(
                hasInternet = true,
                isValidated = true,
                isSuspended = false,
                isVpn = false,
                isBlocked = false,
            ),
        )

        assertFalse(isUsablePhysicalNetwork(true, false, false, false, false))
        assertFalse(isUsablePhysicalNetwork(true, true, true, false, false))
        assertFalse(isUsablePhysicalNetwork(true, true, false, true, false))
        assertFalse(isUsablePhysicalNetwork(true, true, false, false, true))
    }

    @Test
    fun `handover accepts an internet network before Android validation completes`() {
        assertTrue(isHandoverCandidatePhysicalNetwork(true, false, false, false))
        assertFalse(isHandoverCandidatePhysicalNetwork(false, false, false, false))
        assertFalse(isHandoverCandidatePhysicalNetwork(true, true, false, false))
        assertFalse(isHandoverCandidatePhysicalNetwork(true, false, true, false))
        assertFalse(isHandoverCandidatePhysicalNetwork(true, false, false, true))
        assertFalse(isHandoverCandidatePhysicalNetwork(true, false, false, false, hasDefaultRoute = false))
        assertFalse(isHandoverCandidatePhysicalNetwork(true, false, false, false, isCaptivePortal = true))
    }

    @Test
    fun `network identity tracks handle DNS and metered state`() {
        val wifiBeforeSleep = UpstreamIdentity(
            networkHandle = 151L,
            interfaceName = "wlan0",
            dnsServers = listOf("192.168.1.1"),
            isMetered = false,
        )
        val wifiAfterSleep = UpstreamIdentity(152L, "wlan0")

        assertFalse(wifiBeforeSleep == wifiAfterSleep)
        assertFalse(wifiBeforeSleep == wifiBeforeSleep.copy(dnsServers = listOf("1.1.1.1")))
        assertFalse(wifiBeforeSleep == wifiBeforeSleep.copy(isMetered = true))
    }

    @Test
    fun `DNS and metering updates do not reset the physical connection`() {
        val wifi = UpstreamIdentity(151L, "wlan0", listOf("192.168.1.1"), false)
        assertTrue(wifi.hasSameConnection(wifi.copy(dnsServers = listOf("1.1.1.1"))))
        assertTrue(wifi.hasSameConnection(wifi.copy(isMetered = true)))
        assertFalse(wifi.hasSameConnection(wifi.copy(networkHandle = 152L)))
        assertFalse(wifi.hasSameConnection(wifi.copy(interfaceName = "rmnet0")))
        assertFalse(wifi.hasSameConnection(null))
    }

    @Test
    fun `renewed wifi address or gateway invalidates the existing tunnel path`() {
        val wifi = UpstreamIdentity(
            151L,
            "wlan0",
            ipv4Addresses = setOf("192.168.1.8/24"),
            defaultRoutes = setOf("0.0.0.0/0:192.168.1.1", "::/0:fe80::1"),
            isValidated = true,
        )
        assertFalse(wifi.hasSameConnection(wifi.copy(ipv4Addresses = setOf("192.168.1.9/24"))))
        assertFalse(wifi.hasSameConnection(wifi.copy(defaultRoutes = setOf("0.0.0.0/0:192.168.1.2"))))
        assertTrue(wifi.hasSameConnection(wifi.copy(isValidated = false, isMetered = true)))
    }

    @Test
    fun `validated wifi wins over cellular and current network breaks equal ties`() {
        val cellular = physicalNetworkPriority(
            isValidated = true,
            hasEthernet = false,
            hasWifi = false,
            hasCellular = true,
            isMetered = true,
            isCurrent = true,
        )
        val wifi = physicalNetworkPriority(
            isValidated = true,
            hasEthernet = false,
            hasWifi = true,
            hasCellular = false,
            isMetered = false,
            isCurrent = false,
        )
        val currentWifi = physicalNetworkPriority(true, false, true, false, false, true)
        val otherWifi = physicalNetworkPriority(true, false, true, false, false, false)

        assertTrue(wifi > cellular)
        assertTrue(currentWifi > otherWifi)
        assertTrue(
            physicalNetworkPriority(true, false, false, true, true, false) >
                physicalNetworkPriority(false, false, true, false, false, false),
        )
    }

    @Test
    fun `validated network wins while an unvalidated handover remains usable`() {
        val validatedCellular = physicalNetworkPriority(true, false, false, true, true, false)
        val pendingWifi = physicalNetworkPriority(false, false, true, false, false, true)

        assertTrue(isHandoverCandidatePhysicalNetwork(true, false, false, false))
        assertTrue(validatedCellular > pendingWifi)
    }

    @Test
    fun `system preferred cellular beats fading validated wifi during handover`() {
        val fadingWifi = physicalNetworkPriority(
            isValidated = true,
            hasEthernet = false,
            hasWifi = true,
            hasCellular = false,
            isMetered = false,
            isCurrent = true,
        )
        val preferredCellular = physicalNetworkPriority(
            isValidated = true,
            hasEthernet = false,
            hasWifi = false,
            hasCellular = true,
            isMetered = true,
            isCurrent = false,
            isSystemPreferred = true,
        )

        assertTrue(preferredCellular > fadingWifi)
    }

    @Test
    fun `network callback bursts use a short debounce window`() {
        assertEquals(350L, NETWORK_CHANGE_DEBOUNCE_MS)
    }

    @Test
    fun `command handshake retries are bounded by attempts and elapsed time`() {
        assertTrue(shouldRetryCommandHandshake(failedAttempts = 1, elapsedMillis = 0L))
        assertTrue(
            shouldRetryCommandHandshake(
                failedAttempts = MAX_COMMAND_HANDSHAKE_ATTEMPTS - 1,
                elapsedMillis = 4_999L,
            ),
        )
        assertFalse(shouldRetryCommandHandshake(MAX_COMMAND_HANDSHAKE_ATTEMPTS, 0L))
        assertFalse(shouldRetryCommandHandshake(1, 5_000L))
        assertEquals(100L, COMMAND_HANDSHAKE_RETRY_DELAY_MS)
    }
}
