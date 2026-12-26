package com.warpy.app.model

import com.warpy.app.data.connectionIdentity

internal const val MAX_RESERVE_PROFILES = 8

// Indices belong to a single runtime configuration. Resolve the saved connections
// against the current list so inserts and deletions cannot change the approved servers.
internal fun AppSettings.reserveIndices(): List<Int> = reserveProfiles.asSequence()
    .mapNotNull { approved ->
        val exact = profiles.indexOf(approved)
        if (exact >= 0) exact else {
            val identity = approved.connectionIdentity()
            profiles.indices.singleOrNull { profiles[it].connectionIdentity() == identity }
        }
    }
    .distinct()
    .take(MAX_RESERVE_PROFILES)
    .toList()

internal fun AppSettings.currentReserves(): List<VpnProfile> = reserveIndices().map(profiles::get)
