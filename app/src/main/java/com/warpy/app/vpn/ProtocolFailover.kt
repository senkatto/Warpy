package com.warpy.app.vpn

import com.warpy.app.model.AppSettings
import com.warpy.app.model.Protocol

internal data class ProtocolPair(val primary: Int, val backup: Int) {
    val primaryTag = "profile_$primary"
    val backupTag = "profile_$backup"

    fun alternate(current: String?): String? = when (current) {
        primaryTag -> backupTag
        backupTag -> primaryTag
        else -> null
    }
}

internal fun AppSettings.protocolPair(): ProtocolPair? {
    val selected = profile ?: return null
    if (!stabilityModeEnabled || selected.protocol != Protocol.Vless || selected.server.isBlank()) return null
    val candidates = profiles.indices.filter { index ->
        val candidate = profiles[index]
        candidate.protocol == Protocol.Hysteria2 && candidate.group == selected.group &&
            candidate.server.equals(selected.server, ignoreCase = true)
    }
    // An optional Gecko profile must not displace the existing Salamander backup.
    val backup = candidates.singleOrNull() ?: candidates.singleOrNull { index ->
        profiles[index].hysteria2ObfsType != "gecko"
    }?.takeIf { profiles[it].hysteria2ObfsType == "salamander" } ?: return null
    if (profiles[backup].password.isBlank() || profiles[backup].port !in 1..65535) return null
    return ProtocolPair(activeProfileIndex, backup)
}

internal fun LocalProxyConfig.forOutbound(tag: String) = copy(username = "$username-$tag")

internal class PrimaryRecoveryChecks {
    private var successes = 0

    fun record(healthy: Boolean): Boolean {
        successes = if (healthy) successes + 1 else 0
        if (successes < 3) return false
        successes = 0
        return true
    }
}
