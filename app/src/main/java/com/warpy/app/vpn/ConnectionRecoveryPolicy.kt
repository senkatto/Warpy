package com.warpy.app.vpn

internal data class UpstreamIdentity(
    val networkHandle: Long,
    val interfaceName: String?,
    val dnsServers: List<String> = emptyList(),
    val isMetered: Boolean? = null,
    val ipv4Addresses: Set<String> = emptySet(),
    val defaultRoutes: Set<String> = emptySet(),
    val isValidated: Boolean = false,
    val wifiAtRisk: Boolean = false,
)

internal fun UpstreamIdentity.hasSameConnection(other: UpstreamIdentity?): Boolean =
    other != null && networkHandle == other.networkHandle && interfaceName == other.interfaceName &&
        ipv4Addresses == other.ipv4Addresses && defaultRoutes == other.defaultRoutes

internal fun isUsablePhysicalNetwork(
    hasInternet: Boolean,
    isValidated: Boolean,
    isSuspended: Boolean,
    isVpn: Boolean,
    isBlocked: Boolean,
): Boolean =
    isHandoverCandidatePhysicalNetwork(
        hasInternet = hasInternet,
        isSuspended = isSuspended,
        isVpn = isVpn,
        isBlocked = isBlocked,
    ) && isValidated

internal fun isHandoverCandidatePhysicalNetwork(
    hasInternet: Boolean,
    isSuspended: Boolean,
    isVpn: Boolean,
    isBlocked: Boolean,
    hasDefaultRoute: Boolean = true,
    isCaptivePortal: Boolean = false,
): Boolean = hasInternet && hasDefaultRoute && !isSuspended && !isVpn && !isBlocked && !isCaptivePortal

internal fun physicalNetworkPriority(
    isValidated: Boolean,
    hasEthernet: Boolean,
    hasWifi: Boolean,
    hasCellular: Boolean,
    isMetered: Boolean,
    isCurrent: Boolean,
    isSystemPreferred: Boolean = false,
    wifiProbeFailed: Boolean = false,
): Int {
    val transportPriority = when {
        hasEthernet -> 300
        hasWifi -> 200
        hasCellular -> 100
        else -> 0
    }
    return (if (isValidated) 1_000 else 0) +
        (if (isSystemPreferred) 500 else 0) +
        (if (isValidated && hasWifi && wifiProbeFailed) -700 else 0) +
        transportPriority +
        (if (isMetered) 0 else 20) +
        (if (isCurrent) 5 else 0)
}

internal fun shouldRetryCommandHandshake(failedAttempts: Int, elapsedMillis: Long): Boolean =
    failedAttempts < MAX_COMMAND_HANDSHAKE_ATTEMPTS && elapsedMillis < COMMAND_HANDSHAKE_TIMEOUT_MS

internal const val WATCHDOG_RECOVERY = "background-watchdog"

internal fun shouldTryCellularRescue(
    reason: String,
    stabilityMode: Boolean,
    enabled: Boolean,
    observedWifi: UpstreamIdentity,
    current: UpstreamIdentity?,
): Boolean = enabled && stabilityMode && reason == WATCHDOG_RECOVERY &&
    !observedWifi.wifiAtRisk && observedWifi == current

internal fun weakWifiSignal(rssi: Int, wasWeak: Boolean): Boolean = when {
    rssi !in -126..-1 -> wasWeak
    wasWeak -> rssi < -70
    else -> rssi <= -78
}

internal fun tunnelWatchdogIntervalMillis(
    isInteractive: Boolean,
    consecutiveFailures: Int,
    wifiAtRisk: Boolean = false,
    successfulChecks: Int = 0,
): Long = when {
    consecutiveFailures > 0 -> 2_000L
    wifiAtRisk && successfulChecks == 0 -> 1_000L
    wifiAtRisk && successfulChecks < 4 -> 6_000L
    wifiAtRisk || isInteractive -> 30_000L
    else -> 5 * 60_000L
}

internal const val NETWORK_CHANGE_DEBOUNCE_MS = 350L
internal const val MAX_COMMAND_HANDSHAKE_ATTEMPTS = 20
internal const val COMMAND_HANDSHAKE_RETRY_DELAY_MS = 100L
private const val COMMAND_HANDSHAKE_TIMEOUT_MS = 5_000L
