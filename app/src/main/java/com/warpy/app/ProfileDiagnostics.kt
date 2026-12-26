package com.warpy.app

import com.warpy.app.model.AppSettings
import com.warpy.app.model.Diagnostics
import com.warpy.app.model.Protocol
import com.warpy.app.model.VpnStatus
import com.warpy.app.vpn.WarpyService

internal fun Protocol.label(): String = when (this) {
    Protocol.Vless -> "VLESS"
    Protocol.Hysteria2 -> "Hysteria2"
    Protocol.Trojan -> "Trojan"
    Protocol.Vmess -> "VMess"
    Protocol.Shadowsocks -> "Shadowsocks"
    Protocol.Socks -> "SOCKS"
    Protocol.WireGuard -> "WireGuard"
    Protocol.Tuic -> "TUIC"
    Protocol.Hysteria -> "Hysteria"
    Protocol.Naive -> "Naive"
}

internal fun AppSettings.runtimeProfileIndex(diagnostics: Diagnostics): Int? =
    diagnostics.runtimeProfileIndex?.takeIf { diagnostics.status == VpnStatus.Connected && it in profiles.indices }

internal fun diagnosticReport(
    settings: AppSettings,
    diagnostics: Diagnostics,
    lastVerifiedAt: Long,
    events: List<String>,
): String = buildString {
    val runtimeIndex = settings.runtimeProfileIndex(diagnostics)
    val runtime = runtimeIndex?.let { settings.profiles[it] }
    appendLine("Warpy diagnostics")
    appendLine("status=${diagnostics.status}")
    appendLine("selectedProtocol=${settings.profile?.protocol?.label().orEmpty()}")
    appendLine("activeProtocol=${runtime?.protocol?.label().orEmpty()}")
    if (runtimeIndex != null) appendLine("onBackup=${runtimeIndex != settings.activeProfileIndex}")
    if (runtimeIndex != null && lastVerifiedAt > 0) appendLine("lastVerifiedAtMs=$lastVerifiedAt")
    appendLine("speed=${diagnostics.speedText}")
    appendLine("ping=${diagnostics.pingText}")
    appendLine("uptime=${diagnostics.uptimeText}")
    appendLine("mtu=${settings.mtu.takeIf { it > 0 } ?: "auto"}")
    appendLine("stability=${settings.stabilityModeEnabled}")
    appendLine("cellularRescue=${settings.cellularRescueEnabled}")
    appendLine("autoStartOnBoot=${settings.autoStartOnBoot}")
    appendLine("adBlock=${settings.adBlockEnabled}")
    appendLine("blockQuic=${settings.blockQuic}")
    appendLine("bypassLan=${settings.bypassLan}")
    appendLine("appTunnel=${settings.appTunnelMode} selected=${settings.tunneledApps.size}")
    appendLine("siteTunnel=${settings.siteTunnelMode} selected=${settings.tunneledSites.size}")
    // Free-form service messages can contain endpoint details. Export only known state transitions.
    for (event in events) {
        val parts = event.split('|', limit = 3)
        if (parts.size < 3) continue
        val timestamp = parts[0].toLongOrNull() ?: continue
        when (val status = parts[1]) {
            WarpyService.STATUS_CONNECTING, WarpyService.STATUS_CONNECTED,
            WarpyService.STATUS_STOPPED, WarpyService.STATUS_ERROR -> appendLine("event=$timestamp $status")
        }
    }
}
