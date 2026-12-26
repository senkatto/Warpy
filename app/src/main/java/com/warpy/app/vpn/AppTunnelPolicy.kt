package com.warpy.app.vpn

import com.warpy.app.model.AppSettings
import com.warpy.app.model.AppTunnelMode

// Keep the app selection that produced the running configuration. A later settings
// edit, or an empty package iterator from the core, must not widen the VPN scope.
internal data class AppTunnelPolicy(val mode: AppTunnelMode, val packages: Set<String>) {
    fun applyTo(self: String, addPackage: (String, Boolean) -> Boolean) {
        if (mode == AppTunnelMode.All) return
        val include = mode == AppTunnelMode.Include
        var added = 0
        for (name in packages) {
            if (name.isBlank() || name == self) continue
            if (addPackage(name, include)) added++
        }
        if (include) {
            check(added > 0) { "Выберите установленное приложение для туннелирования" }
            // Warpy needs its own UID for the independent VPN data-path check.
            check(addPackage(self, true)) { "Не удалось применить правила VPN" }
        }
    }
}

internal fun AppSettings.appTunnelPolicy() = AppTunnelPolicy(appTunnelMode, tunneledApps.toSet())
