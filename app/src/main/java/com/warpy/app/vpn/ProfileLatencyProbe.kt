package com.warpy.app.vpn

import com.warpy.app.vpn.session.HttpTunnelValidator
import com.warpy.app.vpn.session.TunnelValidationRequest
import com.warpy.app.vpn.session.TunnelValidator
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal object ProfileLatencyProbe {
    const val MAX_DURATION_MILLIS = 16_000L

    suspend fun measure(
        proxy: LocalProxyConfig,
        index: Int,
        validator: TunnelValidator = HttpTunnelValidator(),
    ): Int {
        val user = proxy.forOutbound("profile_$index")
        for (url in listOf("https://www.gstatic.com/generate_204", "https://cp.cloudflare.com/generate_204")) {
            currentCoroutineContext().ensureActive()
            val started = System.nanoTime()
            val result = validator.validate(
                TunnelValidationRequest(
                    proxy = user,
                    url = url,
                    fallbackUrls = emptyList(),
                    maxAttempts = 1,
                    connectTimeoutMillis = 2_000,
                    readTimeoutMillis = 6_000,
                ),
            )
            if (result.isValid) return ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1).toInt()
        }
        throw IOException("Profile check failed on both destinations")
    }
}
