package com.warpy.app.vpn

import com.warpy.app.BuildConfig
import com.warpy.app.model.AppSettings
import com.warpy.app.model.AppTunnelMode
import com.warpy.app.model.Protocol
import com.warpy.app.model.VpnProfile
import com.warpy.app.vpn.generated.CoreContract
import org.json.JSONArray
import org.json.JSONObject

internal fun AppSettings.tunnelSelectionError(): String? = when {
    appTunnelMode == AppTunnelMode.Include && tunneledApps.none(String::isNotBlank) ->
        "Выберите приложения для туннелирования"
    siteTunnelMode == AppTunnelMode.Include && tunneledSites.none(String::isNotBlank) ->
        "Добавьте сайты для туннелирования"
    else -> null
}

object SingBoxConfigBuilder {
    internal const val UNKNOWN_OWNER = "[unattributed]"
    private const val AD_RULE_SET_TAG = "warpy-ads"
    private const val TCP_CONNECT_TIMEOUT = "10s"
    private const val TCP_KEEP_ALIVE = "30s"
    private const val TCP_KEEP_ALIVE_INTERVAL = "15s"

    fun build(
        settings: AppSettings,
        dynamicMtu: Int = CoreContract.Android.defaultMtu,
        filesDir: String = "",
        localProxy: LocalProxyConfig? = null,
        appUids: Set<Int> = emptySet(),
    ): String {
        settings.tunnelSelectionError()?.let { throw IllegalArgumentException(it) }
        val inbounds = JSONArray().put(tunInbound(settings, dynamicMtu))
        val plan = settings.failoverPlan()
        val indices = plan?.indices ?: listOf(settings.activeProfileIndex)
        val probes = if (localProxy != null && plan != null) {
            plan.tags.associateWith(localProxy::forOutbound)
        } else emptyMap()
        localProxy?.let { inbounds.put(localHealthProxyInbound(it, probes.values)) }

        val outbounds = JSONArray()
        val outboundTags = JSONArray()
        val endpoints = JSONArray()

        for (index in indices) {
            val prof = settings.profiles.getOrNull(index) ?: continue
            val tag = "profile_$index"
            if (prof.protocol == Protocol.WireGuard) {
                endpoints.put(prof.toWireGuardEndpoint(tag))
            } else {
                outbounds.put(prof.toOutbound(tag))
            }
            outboundTags.put(tag)
        }

        outbounds.put(
            JSONObject()
                .put("type", "selector")
                .put("tag", CoreContract.Tags.proxy)
                .put("outbounds", outboundTags)
                .put("default", "profile_${settings.activeProfileIndex}")
                .put("interrupt_exist_connections", true)
        )

        outbounds.put(JSONObject(mapOf("type" to "direct", "tag" to CoreContract.Tags.direct)))
        outbounds.put(JSONObject(mapOf("type" to "block", "tag" to CoreContract.Tags.block)))

        val tunneledSites = settings.tunneledSites.filter(String::isNotBlank).sorted().toJsonArray()
        return JSONObject()
            .put("log", JSONObject(mapOf("level" to if (BuildConfig.DEBUG) "debug" else "warn")))
            .put("dns", dns(settings, tunneledSites))
            .put("inbounds", inbounds)
            .put("outbounds", outbounds)
            .apply { if (endpoints.length() > 0) put("endpoints", endpoints) }
            .put("route", route(settings, filesDir, indices, tunneledSites, localProxy, probes, appUids))
            .toString(2)
    }

    fun buildProbe(
        settings: AppSettings,
        proxy: LocalProxyConfig,
        profileIndices: List<Int> = settings.profiles.indices.toList(),
    ): String {
        val outbounds = JSONArray()
        val probes = profileIndices.associate { index ->
            val tag = "profile_$index"
            tag to proxy.forOutbound(tag)
        }
        val endpoints = JSONArray()
        profileIndices.forEach { index ->
            val profile = settings.profiles[index]
            val tag = "profile_$index"
            if (profile.protocol == Protocol.WireGuard) {
                endpoints.put(profile.toWireGuardEndpoint(tag))
            } else {
                outbounds.put(profile.toOutbound(tag))
            }
        }
        outbounds.put(JSONObject(mapOf("type" to "direct", "tag" to CoreContract.Tags.direct)))
        outbounds.put(JSONObject(mapOf("type" to "block", "tag" to CoreContract.Tags.block)))

        return JSONObject()
            .put("log", JSONObject(mapOf("level" to "warn")))
            .put("inbounds", JSONArray().put(localHealthProxyInbound(proxy, probes.values, includeDefault = false)))
            .put(
                "dns",
                JSONObject()
                    .put(
                        "servers",
                        JSONArray().put(
                            JSONObject()
                                .put("type", CoreContract.Android.localDnsType)
                                .put("tag", "probe-dns"),
                        ),
                    )
                    .put("final", "probe-dns")
                    .put("strategy", CoreContract.Dns.strategy),
            )
            .put("outbounds", outbounds)
            .apply { if (endpoints.length() > 0) put("endpoints", endpoints) }
            .put(
                "route",
                JSONObject()
                    .put("auto_detect_interface", true)
                    .put("rules", proxyRules(null, probes))
                    .put("final", CoreContract.Tags.block)
                    .put(
                        "default_domain_resolver",
                        JSONObject()
                            .put("server", "probe-dns")
                            .put("strategy", CoreContract.Dns.strategy),
                    ),
            )
            .toString(2)
    }

    private fun tunInbound(
        settings: AppSettings,
        dynamicMtu: Int = CoreContract.Android.defaultMtu,
    ): JSONObject = JSONObject()
        .put("type", "tun")
        .put("tag", CoreContract.Tags.tun)
        .put("interface_name", CoreContract.Android.interfaceName)
        .put("address", CoreContract.Android.addresses.toJsonArray())
        .put("mtu", if (settings.mtu <= 0) dynamicMtu else settings.mtu.coerceIn(1280, 1500))
        .put("auto_route", true)
        .put("strict_route", CoreContract.Android.strictRoute)
        .put("stack", CoreContract.Android.stack)
        .put("sniff", true)
        .put("sniff_override_destination", true)
        .apply {
            val packages = settings.tunneledApps
                .filter(String::isNotBlank)
                .fold(JSONArray()) { array, packageName -> array.put(packageName) }
            when {
                packages.length() == 0 -> Unit
                settings.appTunnelMode == AppTunnelMode.Include -> put("include_package", packages)
                settings.appTunnelMode == AppTunnelMode.Exclude -> put("exclude_package", packages)
                else -> Unit
            }
        }

    private fun localHealthProxyInbound(
        config: LocalProxyConfig,
        probes: Collection<LocalProxyConfig>,
        includeDefault: Boolean = true,
    ): JSONObject = JSONObject()
        .put("type", "http")
        .put("tag", "health-proxy-in")
        .put("listen", "127.0.0.1")
        .put("listen_port", config.port)
        .put(
            "users",
            JSONArray().apply {
                val users = if (includeDefault) listOf(config) + probes else probes
                require(users.isNotEmpty() && users.all { it.username.isNotBlank() && it.password.isNotBlank() })
                for (user in users) {
                    put(JSONObject().put("username", user.username).put("password", user.password))
                }
            },
        )

    private fun dns(settings: AppSettings, tunneledSites: JSONArray): JSONObject {
        val rules = JSONArray()
        val remoteServer = JSONObject()
            .put("type", "https")
            .put("tag", CoreContract.Tags.remoteDns)
            .put("server", CoreContract.Dns.remoteServer)
            .put("server_port", CoreContract.Dns.remotePort)
            .put("path", CoreContract.Dns.remotePath)
            .put(
                "tls",
                JSONObject()
                    .put("enabled", true)
                    .put("server_name", CoreContract.Dns.remoteTlsServerName),
            )
            .put("detour", CoreContract.Tags.proxy)
        if (settings.adBlockEnabled) {
            rules.put(
                JSONObject()
                    .put("rule_set", JSONArray().put(AD_RULE_SET_TAG))
                    .put("server", CoreContract.Tags.block)
            )
        }
        val siteServer = when (settings.siteTunnelMode) {
            AppTunnelMode.Include -> CoreContract.Tags.remoteDns
            AppTunnelMode.Exclude -> CoreContract.Android.localDnsTag
            AppTunnelMode.All -> null
        }
        val hasSiteRules = tunneledSites.length() > 0 && siteServer != null
        if (hasSiteRules) {
            rules.put(
                JSONObject()
                    .put("domain_suffix", tunneledSites)
                    .put("action", "route")
                    .put("server", siteServer),
            )
        }
        val finalServer = if (hasSiteRules && settings.siteTunnelMode == AppTunnelMode.Include) {
            CoreContract.Android.localDnsTag
        } else {
            CoreContract.Tags.remoteDns
        }

        return JSONObject()
            .put(
                "servers",
                JSONArray()
                    .put(remoteServer)
                    .put(
                        JSONObject()
                            .put("type", CoreContract.Android.localDnsType)
                            .put("tag", CoreContract.Android.localDnsTag),
                    )
                    .put(JSONObject(mapOf("tag" to CoreContract.Tags.block, "address" to "rcode://success")))
            )
            .put("rules", rules)
            .put("final", finalServer)
            .put("strategy", CoreContract.Dns.strategy)
    }

    // A loopback listener is reachable from other Android apps, including excluded ones.
    // Only the session's named checks may reach an outbound. Never fall through to site rules.
    private fun proxyRules(
        localProxy: LocalProxyConfig?,
        probes: Map<String, LocalProxyConfig>,
    ): JSONArray {
        val rules = JSONArray()
        val users = if (localProxy == null) probes else probes + (CoreContract.Tags.proxy to localProxy)
        if (users.isEmpty()) return rules
        for ((tag, user) in users) {
            rules.put(
                JSONObject()
                    .put("inbound", JSONArray().put("health-proxy-in"))
                    .put("auth_user", JSONArray().put(user.username))
                    .put("outbound", tag),
            )
        }
        return rules.put(
            JSONObject()
                .put("inbound", JSONArray().put("health-proxy-in"))
                .put("outbound", CoreContract.Tags.block),
        )
    }

    private fun JSONArray.enforceAppScope(mode: AppTunnelMode, uids: Set<Int>) {
        if (mode == AppTunnelMode.All || uids.isEmpty()) return
        // Android's resolver can send DNS on behalf of applications with a separate UID.
        // Intercept it locally before the owner guard, even during TUN pre-matching.
        put(JSONObject().put("inbound", CoreContract.Tags.tun).put("port", 53).put("action", "hijack-dns"))
        val tun = JSONObject().put("inbound", CoreContract.Tags.tun)
        val ids = JSONArray(uids.toList())
        if (mode == AppTunnelMode.Include) {
            val outside = JSONObject().put("user_id", ids).put("invert", true)
            put(JSONObject().put("type", "logical").put("mode", "and")
                .put("rules", JSONArray().put(tun).put(outside)).put("action", "reject"))
        } else {
            put(tun.put("user_id", ids).put("action", "reject"))
            // Android may withhold the owner of a connection outside our VPN scope.
            put(JSONObject().put("inbound", CoreContract.Tags.tun)
                .put("package_name", UNKNOWN_OWNER).put("action", "reject"))
        }
    }

    private fun route(
        settings: AppSettings,
        filesDir: String,
        indices: List<Int>,
        tunneledSites: JSONArray,
        localProxy: LocalProxyConfig?,
        probes: Map<String, LocalProxyConfig>,
        appUids: Set<Int>,
    ): JSONObject {
        val rules = proxyRules(localProxy, probes)
        rules.enforceAppScope(settings.appTunnelMode, appUids)
        rules.put(JSONObject().put("protocol", "dns").put("action", "hijack-dns"))
        rules.put(
            JSONObject()
                .put("ip_cidr", JSONArray().put("::/0"))
                .put("outbound", CoreContract.Tags.block),
        )
        if (settings.bypassLan) {
            rules.put(JSONObject().put("ip_is_private", true).put("outbound", CoreContract.Tags.direct))
        }
        if (settings.adBlockEnabled) {
            rules.put(
                JSONObject()
                    .put("rule_set", JSONArray().put(AD_RULE_SET_TAG))
                    .put("outbound", CoreContract.Tags.block),
            )
        }
        if (tunneledSites.length() > 0) {
            when (settings.siteTunnelMode) {
                AppTunnelMode.Include -> rules.put(
                    JSONObject()
                        .put("domain_suffix", tunneledSites)
                        .put("outbound", CoreContract.Tags.proxy),
                )
                AppTunnelMode.Exclude -> rules.put(
                    JSONObject()
                        .put("domain_suffix", tunneledSites)
                        .put("outbound", CoreContract.Tags.direct),
                )
                AppTunnelMode.All -> Unit
            }
        }
        // The sing-box Naive outbound is TCP-only. Reject browser QUIC immediately so
        // clients fall back to HTTP/2 instead of retrying an unsupported UDP path.
        val blockQuic = settings.blockQuic || indices.any { settings.profiles.getOrNull(it)?.protocol == Protocol.Naive }
        if (!CoreContract.Routing.blockQuicOnlyWhenEnabled || blockQuic) {
            rules.put(
                JSONObject()
                    .put("network", "udp")
                    .put("port", 443)
                    .put("outbound", CoreContract.Tags.block),
            )
        }

        return JSONObject()
            .put("rules", rules)
            .apply {
                val ruleSets = ruleSets(settings, filesDir)
                if (ruleSets.length() > 0) put("rule_set", ruleSets)
            }
            .put(
                "final",
                if (settings.siteTunnelMode == AppTunnelMode.Include) {
                    CoreContract.Tags.direct
                } else {
                    CoreContract.Tags.proxy
                },
            )
            .put(
                "default_domain_resolver",
                JSONObject()
                    .put("server", CoreContract.Android.localDnsTag)
                    .put("strategy", CoreContract.Dns.strategy),
            )
            .put("auto_detect_interface", true)
    }

    private fun ruleSets(settings: AppSettings, filesDir: String): JSONArray {
        val ruleSets = JSONArray()
        if (settings.adBlockEnabled && filesDir.isNotBlank()) {
            ruleSets.put(
                JSONObject()
                    .put("type", "local")
                    .put("format", "source")
                    .put("tag", AD_RULE_SET_TAG)
                    .put("path", "$filesDir/warpy-ads.json")
            )
        }
        return ruleSets
    }

    private fun VpnProfile.toOutbound(customTag: String = "profile"): JSONObject = when (protocol) {
        Protocol.Vless -> JSONObject()
            .put("type", "vless")
            .put("tag", customTag)
            .put("server", server)
            .put("server_port", port)
            .put("uuid", uuid)
            .put("flow", flow.takeIf { it.isNotBlank() })
            .put(
                "packet_encoding",
                when (packetEncoding.trim().lowercase()) {
                    "none" -> "" // sing-box uses an explicit empty string to disable packet encoding.
                    "packetaddr" -> "packetaddr"
                    else -> "xudp"
                },
            )
            .put("tls", tlsForVless())
            .apply {
                if (multiplex) {
                    put("multiplex", JSONObject().put("enabled", true))
                }
                transportForProfile(transport, path, host, serviceName, xhttpMode)?.let {
                    put("transport", it)
                }
            }
            .withTcpDialDefaults()

        Protocol.Trojan -> JSONObject()
            .put("type", "trojan")
            .put("tag", customTag)
            .put("server", server)
            .put("server_port", port)
            .put("password", password)
            .put("tls", tlsForTrojan())
            .apply {
                if (multiplex) {
                    put("multiplex", JSONObject().put("enabled", true))
                }
                transportForProfile(transport, path, host, serviceName, xhttpMode)?.let {
                    put("transport", it)
                }
            }
            .withTcpDialDefaults()


        Protocol.Hysteria2 -> JSONObject()
            .put("type", "hysteria2")
            .put("tag", customTag)
            .put("server", server)
            .put("password", password)
            .put("tls", tlsForHysteria2())
            .apply {
                if (hysteria2ServerPorts.isBlank()) {
                    put("server_port", port)
                } else {
                    put("server_ports", listJson(hysteria2ServerPorts))
                }
                if (hysteria2ServerPorts.isNotBlank() || hysteria2HopInterval.isNotBlank()) {
                    put("hop_interval", hysteria2HopInterval.ifBlank { "10s" })
                    if (hysteria2HopIntervalMax.isNotBlank()) put("hop_interval_max", hysteria2HopIntervalMax)
                }
                if (hysteria2UpMbps > 0) put("up_mbps", hysteria2UpMbps)
                if (hysteria2DownMbps > 0) put("down_mbps", hysteria2DownMbps)

                if (hysteria2ObfsType.isNotBlank() && hysteria2ObfsPassword.isNotBlank()) {
                    put(
                        "obfs",
                        JSONObject()
                            .put("type", hysteria2ObfsType)
                            .put("password", hysteria2ObfsPassword)
                    )
                }
            }

        Protocol.Vmess -> JSONObject()
            .put("type", "vmess")
            .put("tag", customTag)
            .put("server", server)
            .put("server_port", port)
            .put("uuid", uuid)
            .put("security", encryption.ifBlank { "auto" })
            .put("alter_id", alterId)
            .put(
                "packet_encoding",
                when (val encoding = packetEncoding.trim().lowercase()) {
                    "none" -> ""
                    "packetaddr", "xudp" -> encoding
                    else -> null
                },
            )
            .put("tls", tlsForGeneric())
            .apply {
                transportForProfile(transport, path, host, serviceName, xhttpMode)?.let {
                    put("transport", it)
                }
            }
            .withTcpDialDefaults()

        Protocol.Shadowsocks -> JSONObject()
            .put("type", "shadowsocks")
            .put("tag", customTag)
            .put("server", server)
            .put("server_port", port)
            .put("method", encryption)
            .put("password", password)
            .apply {
                if (plugin.isNotBlank()) put("plugin", plugin)
                if (pluginOptions.isNotBlank()) put("plugin_opts", pluginOptions)
            }
            .withTcpDialDefaults()

        Protocol.Socks -> JSONObject()
            .put("type", "socks")
            .put("tag", customTag)
            .put("server", server)
            .put("server_port", port)
            .put("version", "5")
            .put("username", username.takeIf { it.isNotBlank() })
            .put("password", password.takeIf { it.isNotBlank() })
            .withTcpDialDefaults()

        Protocol.WireGuard -> error("WireGuard must be configured as an endpoint")

        Protocol.Tuic -> JSONObject()
            .put("type", "tuic")
            .put("tag", customTag)
            .put("server", server)
            .put("server_port", port)
            .put("uuid", uuid)
            .put("password", password)
            .put("congestion_control", congestionControl.ifBlank { "cubic" })
            .put("udp_relay_mode", udpRelayMode.ifBlank { "native" })
            .put("tls", tlsForGeneric(required = true))

        Protocol.Hysteria -> JSONObject()
            .put("type", "hysteria")
            .put("tag", customTag)
            .put("server", server)
            .put("server_port", port)
            .put("auth_str", password.takeIf { it.isNotBlank() })
            .put("obfs", hysteria2ObfsPassword.takeIf { it.isNotBlank() })
            .put("up_mbps", hysteria2UpMbps.takeIf { it > 0 })
            .put("down_mbps", hysteria2DownMbps.takeIf { it > 0 })
            .put("tls", tlsForGeneric(required = true))

        Protocol.Naive -> JSONObject()
            .put("type", "naive")
            .put("tag", customTag)
            .put("server", server)
            .put("server_port", port)
            .put("username", username)
            .put("password", password)
            .put("quic", naiveQuic)
            .put("tls", tlsForNaive())
            .withTcpDialDefaults()
    }

    private fun JSONObject.withTcpDialDefaults(): JSONObject =
        put("connect_timeout", TCP_CONNECT_TIMEOUT)
            .put("tcp_keep_alive", TCP_KEEP_ALIVE)
            .put("tcp_keep_alive_interval", TCP_KEEP_ALIVE_INTERVAL)

    private fun VpnProfile.toWireGuardEndpoint(customTag: String): JSONObject {
        val peer = JSONObject()
            .put("address", server)
            .put("port", port)
            .put("public_key", peerPublicKey)
            .put("allowed_ips", JSONArray().put("0.0.0.0/0").put("::/0"))
            .put("pre_shared_key", preSharedKey.takeIf { it.isNotBlank() })
            .put("reserved", reservedBytes(reserved))
        return JSONObject()
            .put("type", "wireguard")
            .put("tag", customTag)
            .put("address", splitValues(localAddress))
            .put("private_key", privateKey)
            .put("peers", JSONArray().put(peer))
            .put("mtu", mtu.takeIf { it > 0 })
    }

    private fun VpnProfile.tlsForGeneric(required: Boolean = false): JSONObject? {
        val enabled = required || security.equals("tls", true)
        if (!enabled) return null
        return JSONObject()
            .put("enabled", true)
            .put("server_name", sni.ifBlank { server })
            .put("insecure", allowInsecure)
            .put("utls", JSONObject().put("enabled", true).put("fingerprint", fingerprint))
            .apply {
                if (alpn.isNotEmpty()) put("alpn", alpn.toJsonArray())
            }
    }

    private fun VpnProfile.tlsForNaive(): JSONObject = JSONObject()
        .put("enabled", true)
        .put("server_name", sni.ifBlank { server })
        .put("insecure", allowInsecure)

    private fun splitValues(value: String): JSONArray = value
        .split(',', ';')
        .map(String::trim)
        .filter(String::isNotBlank)
        .fold(JSONArray()) { array, item -> array.put(item) }

    private fun reservedBytes(value: String): JSONArray? {
        if (value.isBlank()) return null
        val bytes = value.split(',', ';')
            .mapNotNull { it.trim().toIntOrNull()?.takeIf { byte -> byte in 0..255 } }
        return bytes.takeIf { it.size == 3 }?.fold(JSONArray()) { array, byte -> array.put(byte) }
    }

    private fun VpnProfile.tlsForVless(): JSONObject {
        val tls = JSONObject()
            .put("enabled", security.equals("tls", true) || security.equals("reality", true))
            .put("server_name", sni.ifBlank { server })
            .put("insecure", allowInsecure)
            .put("utls", JSONObject().put("enabled", true).put("fingerprint", fingerprint))

        if (alpn.isNotEmpty()) tls.put("alpn", alpn.toJsonArray())

        if (security.equals("reality", true)) {
            tls.put(
                "reality",
                JSONObject()
                    .put("enabled", true)
                    .put("public_key", publicKey)
                    .put("short_id", shortId)
            )
        }
        return tls
    }

    private fun VpnProfile.tlsForHysteria2(): JSONObject = JSONObject()
        .put("enabled", true)
        .put("server_name", sni.ifBlank { server })
        .put("insecure", allowInsecure)
        .put("alpn", (alpn.ifEmpty { listOf("h3") }).toJsonArray())

    private fun VpnProfile.tlsForTrojan(): JSONObject = JSONObject()
        .put("enabled", true)
        .put("server_name", sni.ifBlank { server })
        .put("insecure", allowInsecure)
        .put("utls", JSONObject().put("enabled", true).put("fingerprint", fingerprint))
        .apply {
            if (alpn.isNotEmpty()) put("alpn", alpn.toJsonArray())
            if (security.equals("reality", true)) {
                put(
                    "reality",
                    JSONObject()
                        .put("enabled", true)
                        .put("public_key", publicKey)
                        .put("short_id", shortId),
                )
            }
        }

    private fun transportForProfile(
        transport: String,
        path: String,
        host: String,
        serviceName: String,
        xhttpMode: String,
    ): JSONObject? {
        if (transport.isBlank()) return null
        val normalizedTransport = when (val value = transport.trim().lowercase()) {
            "h2" -> "http"
            "http-upgrade", "http_upgrade" -> "httpupgrade"
            "splithttp", "split-http", "split_http" -> "xhttp"
            else -> value
        }
        return when (normalizedTransport) {
            "tcp", "raw" -> null
            "ws" -> JSONObject()
                .put("type", "ws")
                .put("path", path.ifBlank { "/" })
                .apply {
                    if (host.isNotBlank()) {
                        put("headers", JSONObject().put("Host", host))
                    }
                }
            "grpc" -> JSONObject()
                .put("type", "grpc")
                .put("service_name", serviceName)
            "xhttp" -> JSONObject()
                .put("type", "xhttp")
                .put("mode", xhttpMode.ifBlank { CoreContract.Android.xhttpDefaultMode }.lowercase())
                .put("path", path.ifBlank { "/" })
                .apply {
                    if (host.isNotBlank()) {
                        put("host", host)
                    }
                }
            "http" -> JSONObject()
                .put("type", "http")
                .put("path", path.ifBlank { "/" })
                .apply {
                    if (host.isNotBlank()) put("host", JSONArray().put(host))
                }
            "httpupgrade" -> JSONObject()
                .put("type", "httpupgrade")
                .put("path", path.ifBlank { "/" })
                .apply {
                    if (host.isNotBlank()) put("host", host)
                }
            else -> throw IllegalArgumentException("Unsupported transport: $transport")
        }
    }

    private fun Iterable<String>.toJsonArray(): JSONArray =
        fold(JSONArray()) { array, value -> array.put(value) }

    private fun listJson(value: String): JSONArray =
        value.split(',', ';')
            .map(String::trim)
            .filter(String::isNotEmpty)
            .fold(JSONArray()) { array, item -> array.put(item) }
}
