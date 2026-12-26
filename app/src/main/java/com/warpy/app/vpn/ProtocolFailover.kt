package com.warpy.app.vpn

import com.warpy.app.model.AppSettings
import com.warpy.app.model.Protocol
import com.warpy.app.model.reserveIndices
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

internal data class FailoverPlan(val indices: List<Int>) {
    val tags = indices.map { "profile_$it" }
    val primaryTag = tags.first()

    suspend fun tryAlternatives(
        current: String,
        returnToPreferred: Boolean,
        probe: suspend (String) -> Boolean,
        select: suspend (String) -> Boolean,
        verify: suspend (String) -> Boolean,
    ): Boolean = coroutineScope {
        if (current !in tags) return@coroutineScope false
        val candidates = if (returnToPreferred) listOf(primaryTag) else tags
        // Probe in small batches, but keep the user's order even if a later server responds first.
        for (batch in (candidates - current).chunked(3)) {
            val checks = batch.associateWith { tag -> async { probe(tag) } }
            try {
                for ((target, result) in checks) {
                    if (!result.await() || !select(target)) continue
                    if (verify(target)) return@coroutineScope true
                    check(select(current)) { "Failed to restore VPN outbound" }
                }
            } finally {
                checks.values.forEach { it.cancel() }
            }
        }
        false
    }
}

internal fun AppSettings.failoverPlan(): FailoverPlan? {
    if (!stabilityModeEnabled || profile == null) return null
    val indices = (listOfNotNull(activeProfileIndex, sameServerBackup()) + reserveIndices())
        .distinct().filter { profiles[it].server.isNotBlank() && profiles[it].port in 1..65535 }
    return if (indices.size > 1 && indices.first() == activeProfileIndex) FailoverPlan(indices) else null
}

private fun AppSettings.sameServerBackup(): Int? {
    val selected = profile ?: return null
    if (selected.protocol != Protocol.Vless || selected.server.isBlank()) return null
    val candidates = profiles.indices.filter { index ->
        val candidate = profiles[index]
        candidate.protocol == Protocol.Hysteria2 && candidate.group == selected.group &&
            candidate.server.equals(selected.server, ignoreCase = true)
    }
    // An optional Gecko profile must not displace the existing Salamander backup.
    val backup = candidates.singleOrNull() ?: candidates.singleOrNull { index ->
        profiles[index].hysteria2ObfsType != "gecko"
    }?.takeIf { profiles[it].hysteria2ObfsType == "salamander" } ?: return null
    return backup.takeIf { profiles[it].password.isNotBlank() }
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
