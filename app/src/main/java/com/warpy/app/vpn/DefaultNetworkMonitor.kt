package com.warpy.app.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.net.Inet4Address
import java.net.InetAddress

internal interface NetworkObserver {
    fun start()
    fun stop()
    fun currentState(): PhysicalNetworkState? = null
    fun reportWifiFailure(observed: UpstreamIdentity, confirmedOutage: Boolean = false) = Unit
}

internal data class PhysicalNetworkState(
    val network: Network,
    val capabilities: NetworkCapabilities,
    val linkProperties: LinkProperties?,
    val wifiAtRisk: Boolean = false,
)

internal class DefaultNetworkMonitor(
    context: Context,
    private val onNetworkChanged: () -> Unit,
) : NetworkObserver {
    private val connectivity =
        context.getSystemService(ConnectivityManager::class.java)
            ?: error("ConnectivityManager unavailable")

    @Volatile
    private var activeState: PhysicalNetworkState? = null
    private val candidates = linkedMapOf<Network, Candidate>()
    private var preferredNetwork: Network? = null
    private var started = false
    private val handler = Handler(Looper.getMainLooper())
    private var requestedForWifi: Network? = null
    private var holdingForOutage = false
    private var cellularRequest: ConnectivityManager.NetworkCallback? = null
    private val expireFallback = Runnable {
        // Expiring the cellular request does not mean that Wi-Fi has recovered.
        updateCandidates { releaseCellularRequest() }
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = updateCandidates {
            Log.i(TAG, "Physical network available: $network")
            // Capabilities and links arrive in the following callbacks. Synchronous
            // queries here can return null or data from a later network state.
            candidates.getOrPut(network, ::Candidate)
        }

        override fun onCapabilitiesChanged(
            network: Network,
            capabilities: NetworkCapabilities,
        ) = updateCandidates {
            val candidate = candidates.getOrPut(network, ::Candidate)
            candidate.capabilities = capabilities
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            ) {
                candidate.weakSignal = weakWifiSignal(capabilities.signalStrength, candidate.weakSignal)
            }
        }

        override fun onLosing(network: Network, maxMsToLive: Int) = updateCandidates {
            val candidate = candidates[network] ?: return@updateCandidates
            candidate.losing = true
            handler.postDelayed({
                updateCandidates {
                    if (candidates[network] === candidate) candidate.losing = false
                }
            }, maxMsToLive.toLong().coerceIn(5_000L, 30_000L))
        }

        override fun onLinkPropertiesChanged(
            network: Network,
            properties: LinkProperties,
        ) = updateCandidates {
            candidates.getOrPut(network, ::Candidate).linkProperties = properties
        }

        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) = updateCandidates {
            candidates.getOrPut(network, ::Candidate).blocked = blocked
        }

        override fun onLost(network: Network) = updateCandidates {
            Log.i(TAG, "Physical network lost: $network")
            candidates.remove(network)
            if (requestedForWifi == network) releaseCellularRequest()
        }
    }

    private val preferredCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = updateCandidates {
            preferredNetwork = network
        }

        override fun onLost(network: Network) = updateCandidates {
            if (preferredNetwork == network) preferredNetwork = null
        }
    }

    private inline fun updateCandidates(update: () -> Unit) {
        synchronized(this) {
            if (!started) return
            update()
            publishBestNetwork()
        }
    }

    private fun publishBestNetwork() {
        val currentNetwork = activeState?.network
        val nextState = candidates
            .mapNotNull { (network, candidate) ->
                val capabilities = candidate.capabilities ?: return@mapNotNull null
                val atRisk = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    (candidate.weakSignal || candidate.losing ||
                        !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                if (!atRisk && !(holdingForOutage && requestedForWifi == network)) {
                    candidate.probeFailed = false
                    if (requestedForWifi == network) releaseCellularRequest()
                }
                PhysicalNetworkState(network, capabilities, candidate.linkProperties, atRisk)
                    .takeIf { it.isCandidate(candidate.blocked) }
            }
            .maxByOrNull { state ->
                physicalNetworkPriority(
                    isValidated = state.capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    hasEthernet = state.capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
                    hasWifi = state.capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                    hasCellular = state.capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                    isMetered = !state.capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                    isCurrent = state.network == currentNetwork,
                    isSystemPreferred = state.network == preferredNetwork,
                    wifiProbeFailed = candidates[state.network]?.probeFailed == true,
                )
            }

        val previousKey = activeState?.toIdentity()
        val nextKey = nextState?.toIdentity()
        activeState = nextState
        if (previousKey == nextKey) return

        if (nextState == null) {
            Log.i(TAG, "No physical internet network is available")
        } else {
            Log.i(
                TAG,
                "Selected physical network: ${nextState.network}, " +
                    "interface=${nextState.linkProperties?.interfaceName}",
            )
        }
        onNetworkChanged()
    }

    // Observing cellular networks does not bring up a dormant data connection.
    // Request one briefly, only after the actual VPN path on fading Wi-Fi failed.
    @Synchronized
    override fun reportWifiFailure(observed: UpstreamIdentity, confirmedOutage: Boolean) {
        val state = activeState ?: return
        if (!started || state.toIdentity() != observed || requestedForWifi == state.network) return
        if (!state.capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return
        if (!state.wifiAtRisk && !confirmedOutage) return
        releaseCellularRequest()
        holdingForOutage = !state.wifiAtRisk
        candidates[state.network]?.probeFailed = true
        requestedForWifi = state.network
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val lease = object : ConnectivityManager.NetworkCallback() {}
        runCatching {
            connectivity.requestNetwork(request, lease, handler)
            cellularRequest = lease
        }.onFailure { Log.w(TAG, "Mobile fallback unavailable", it) }
        handler.postDelayed(expireFallback, if (holdingForOutage) 120_000L else 60_000L)
        Log.i(TAG, "Checking cellular fallback after Wi-Fi tunnel failure")
        publishBestNetwork()
    }

    private fun releaseCellularRequest() {
        handler.removeCallbacks(expireFallback)
        requestedForWifi = null
        holdingForOutage = false
        cellularRequest?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
        cellularRequest = null
    }

    @Synchronized
    override fun start() {
        if (started) return
        started = true
        runCatching {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            // Keep every physical candidate available so a validated cellular network can
            // replace fading Wi-Fi before Android reports the old network as fully lost.
            connectivity.registerNetworkCallback(
                request,
                callback,
                Handler(Looper.getMainLooper()),
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                connectivity.registerBestMatchingNetworkCallback(
                    request,
                    preferredCallback,
                    Handler(Looper.getMainLooper()),
                )
            }
        }.onFailure {
            Log.e(TAG, "Failed to register physical network callback", it)
            stop()
            throw it
        }
    }

    override fun currentState(): PhysicalNetworkState? = activeState

    @Synchronized
    override fun stop() {
        if (!started) return
        started = false
        releaseCellularRequest()
        handler.removeCallbacksAndMessages(null)
        runCatching {
            connectivity.unregisterNetworkCallback(callback)
        }.onFailure {
            Log.e(TAG, "Failed to unregister physical network callback", it)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                connectivity.unregisterNetworkCallback(preferredCallback)
            }.onFailure {
                Log.e(TAG, "Failed to unregister preferred network callback", it)
            }
        }
        activeState = null
        preferredNetwork = null
        candidates.clear()
    }

    private data class Candidate(
        var capabilities: NetworkCapabilities? = null,
        var linkProperties: LinkProperties? = null,
        var blocked: Boolean = false,
        var weakSignal: Boolean = false,
        var losing: Boolean = false,
        var probeFailed: Boolean = false,
    )

    private companion object {
        const val TAG = "DefaultNetworkMonitor"
    }
}

internal fun selectPhysicalNetwork(connectivity: ConnectivityManager, current: Network? = null): Network? =
    connectivity.allNetworks
        .mapNotNull { network ->
            val caps = connectivity.getNetworkCapabilities(network) ?: return@mapNotNull null
            PhysicalNetworkState(network, caps, connectivity.getLinkProperties(network))
                .takeIf { it.isCandidate() }
        }
        .maxByOrNull { (network, caps) ->
            physicalNetworkPriority(
                isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                hasEthernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
                hasWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                hasCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                isMetered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                isCurrent = network == current,
            )
        }
        ?.network

internal fun PhysicalNetworkState.isCandidate(isBlocked: Boolean = false): Boolean =
    !linkProperties?.interfaceName.isNullOrBlank() && isHandoverCandidatePhysicalNetwork(
        hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
        isSuspended = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED),
        isVpn = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
        isBlocked = isBlocked,
        hasDefaultRoute = linkProperties?.routes.orEmpty().any { it.isDefaultRoute },
        isCaptivePortal = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
    )

internal fun PhysicalNetworkState.toIdentity(): UpstreamIdentity = UpstreamIdentity(
    networkHandle = network.networkHandle,
    interfaceName = linkProperties?.interfaceName,
    dnsServers = linkProperties?.dnsServers.orEmpty().mapNotNull(InetAddress::getHostAddress),
    isMetered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
    ipv4Addresses = linkProperties?.linkAddresses.orEmpty()
        .filter { it.address is Inet4Address }.map { it.toString() }.toSet(),
    defaultRoutes = linkProperties?.routes.orEmpty().filter { it.isDefaultRoute }
        .map { "${it.destination}:${it.gateway?.hostAddress.orEmpty()}" }.toSet(),
    isValidated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
    wifiAtRisk = wifiAtRisk,
)
