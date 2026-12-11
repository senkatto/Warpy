package com.warpy.app.vpn.session

import com.warpy.app.vpn.LocalProxyConfig
import com.warpy.app.vpn.awaitStatusCode
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request

internal data class TunnelValidationRequest(
    val proxy: LocalProxyConfig?,
    val maxAttempts: Int,
    val connectTimeoutMillis: Int,
    val readTimeoutMillis: Int,
    val retryDelayMillis: Long = 750L,
    val url: String = DEFAULT_TUNNEL_VALIDATION_URL,
    val fallbackUrls: List<String> = listOf(DEFAULT_TUNNEL_VALIDATION_FALLBACK_URL),
    val vpnNetwork: (() -> VpnProbeNetwork?)? = null,
)

internal data class VpnProbeNetwork(
    val socketFactory: SocketFactory,
    val resolve: (String) -> List<InetAddress>,
)

internal data class TunnelValidationAttempt(
    val statusCode: Int? = null,
    val failure: String? = null,
)

internal data class TunnelValidationResult(
    val isValid: Boolean,
    val attempts: List<TunnelValidationAttempt>,
) {
    val lastFailure: String?
        get() = attempts.lastOrNull { it.failure != null }?.failure
}

internal fun interface TunnelValidator {
    suspend fun validate(request: TunnelValidationRequest): TunnelValidationResult
}

internal data class SessionPathChecks(
    val proxy: TunnelValidationResult?,
    val vpn: TunnelValidationResult?,
) {
    val failedPath: String?
        get() = when {
            proxy?.isValid == false -> "local proxy"
            vpn?.isValid != true -> "Android VPN data path"
            else -> null
        }

    val isValid: Boolean get() = failedPath == null
}

internal suspend fun TunnelValidator.validateSession(
    request: TunnelValidationRequest,
    vpnNetwork: (() -> VpnProbeNetwork?)?,
): SessionPathChecks {
    if (vpnNetwork == null) return SessionPathChecks(null, null)
    val proxy = validate(request)
    val vpn = if (proxy.isValid) {
        validate(request.copy(proxy = null, vpnNetwork = vpnNetwork))
    } else {
        null
    }
    return SessionPathChecks(proxy, vpn)
}

internal class HttpTunnelValidator : TunnelValidator {
    override suspend fun validate(request: TunnelValidationRequest): TunnelValidationResult {
        require(request.maxAttempts > 0) { "maxAttempts must be positive" }
        require(request.connectTimeoutMillis > 0) { "connectTimeoutMillis must be positive" }
        require(request.readTimeoutMillis > 0) { "readTimeoutMillis must be positive" }
        val validationUrls = (listOf(request.url) + request.fallbackUrls).distinct()
        require(validationUrls.isNotEmpty()) { "at least one validation URL is required" }

        val proxy = request.proxy
        val vpnNetwork = request.vpnNetwork
        require((proxy != null) xor (vpnNetwork != null)) { "A probe must use exactly one network path" }
        val builder = OkHttpClient.Builder()
        if (proxy != null) {
            val authorization = proxy.basicAuthorization()
            builder.proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxy.port)))
                .proxyAuthenticator { _, response ->
                    response.request.newBuilder()
                        .header("Proxy-Authorization", authorization)
                        .build()
                }
        }
        val base = builder
            .connectTimeout(request.connectTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(request.readTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
            .callTimeout(
                (request.connectTimeoutMillis + request.readTimeoutMillis).toLong(),
                TimeUnit.MILLISECONDS,
            )
            .followRedirects(false)
            .build()
        val attempts = mutableListOf<TunnelValidationAttempt>()

        val attemptCount = maxOf(request.maxAttempts, validationUrls.size)
        repeat(attemptCount) { attemptIndex ->
            currentCoroutineContext().ensureActive()
            try {
                // Android can replace the TUN while the proxy check or DNS lookup is in flight.
                val client = if (vpnNetwork == null) base else {
                    val network = checkNotNull(vpnNetwork()) { "Android VPN interface is unavailable" }
                    base.newBuilder()
                        .proxy(Proxy.NO_PROXY)
                        .socketFactory(network.socketFactory)
                        .dns(object : Dns {
                            override fun lookup(hostname: String): List<InetAddress> = network.resolve(hostname)
                        })
                        .build()
                }
                val validationUrl = validationUrls[attemptIndex % validationUrls.size]
                val code = client.newCall(
                    Request.Builder().url(validationUrl).get().build(),
                ).awaitStatusCode()
                attempts += TunnelValidationAttempt(statusCode = code)
                if (code == 204) {
                    return TunnelValidationResult(isValid = true, attempts = attempts)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                attempts += TunnelValidationAttempt(
                    failure = error.message.orEmpty().ifBlank { error.toString() }.take(180),
                )
            }
            if (attemptIndex + 1 < attemptCount && request.retryDelayMillis > 0L) {
                delay(request.retryDelayMillis)
            }
        }

        return TunnelValidationResult(isValid = false, attempts = attempts)
    }
}

private fun LocalProxyConfig.basicAuthorization(): String {
    val credentials = "$username:$password".toByteArray(Charsets.UTF_8)
    return "Basic ${Base64.getEncoder().encodeToString(credentials)}"
}

private const val DEFAULT_TUNNEL_VALIDATION_URL = "https://cp.cloudflare.com/generate_204"
private const val DEFAULT_TUNNEL_VALIDATION_FALLBACK_URL = "https://www.gstatic.com/generate_204"
