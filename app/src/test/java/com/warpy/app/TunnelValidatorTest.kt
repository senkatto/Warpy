package com.warpy.app

import com.warpy.app.vpn.LocalProxyConfig
import com.warpy.app.vpn.session.HttpTunnelValidator
import com.warpy.app.vpn.session.TunnelValidationRequest
import com.warpy.app.vpn.session.VpnProbeNetwork
import com.warpy.app.vpn.session.validateSession
import java.net.InetAddress
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy

class TunnelValidatorTest {
    @Test
    fun `healthy local proxy cannot hide a broken Android VPN data path`() = runBlocking {
        MockWebServer().use { proxy ->
            MockWebServer().use { tun ->
                proxy.enqueue(MockResponse().setResponseCode(204))
                tun.enqueue(MockResponse().setResponseCode(503))
                proxy.start()
                tun.start()

                val result = HttpTunnelValidator().validateSession(
                    request(proxy.port).copy(url = "http://probe.warpy.test:${tun.port}/generate_204"),
                    { VpnProbeNetwork(SocketFactory.getDefault()) { listOf(InetAddress.getLoopbackAddress()) } },
                )

                assertFalse(result.isValid)
                assertEquals("Android VPN data path", result.failedPath)
                assertEquals(1, proxy.requestCount)
                val requestOnTun = checkNotNull(tun.takeRequest(1, TimeUnit.SECONDS))
                assertEquals("/generate_204", requestOnTun.path)
                assertEquals(null, requestOnTun.getHeader("Proxy-Authorization"))
            }
        }
    }

    @Test
    fun `a replaced Android network is reacquired before retrying instead of probing the retired TUN`() = runBlocking {
        MockWebServer().use { proxy ->
            MockWebServer().use { tun ->
                proxy.enqueue(MockResponse().setResponseCode(204))
                tun.enqueue(MockResponse().setResponseCode(204))
                var previous = true
                val result = HttpTunnelValidator().validateSession(
                    request(proxy.port).copy(
                        url = "http://probe.warpy.test:${tun.port}/generate_204",
                        maxAttempts = 2,
                        retryDelayMillis = 0L,
                    ),
                ) {
                    if (previous) {
                        previous = false
                        VpnProbeNetwork(SocketFactory.getDefault()) { throw java.net.UnknownHostException("Retired TUN") }
                    } else {
                        VpnProbeNetwork(SocketFactory.getDefault()) { listOf(InetAddress.getLoopbackAddress()) }
                    }
                }
                assertTrue(result.isValid)
                assertEquals(1, proxy.requestCount)
                assertEquals(1, tun.requestCount)
                assertEquals(listOf(null, 204), result.vpn?.attempts?.map { it.statusCode })
            }
        }
    }

    @Test
    fun `a gap between two TUNs cannot send a probe on the physical default`() = runBlocking {
        MockWebServer().use { proxy ->
            MockWebServer().use { destination ->
                proxy.enqueue(MockResponse().setResponseCode(204))
                destination.enqueue(MockResponse().setResponseCode(204))
                val result = HttpTunnelValidator().validateSession(
                    request(proxy.port).copy(url = destination.url("/").toString()),
                ) { null }
                assertFalse(result.isValid)
                assertEquals(0, destination.requestCount)
            }
        }
    }

    @Test
    fun `missing Android VPN network does not fall back to the default network`() = runBlocking {
        MockWebServer().use { proxy ->
            proxy.start()
            val result = HttpTunnelValidator().validateSession(request(proxy.port), null)
            assertFalse(result.isValid)
            assertEquals("Android VPN data path", result.failedPath)
            assertEquals(0, proxy.requestCount)
        }
    }

    @Test
    fun `tunnel validation tries Cloudflare before the Google fallback`() {
        val defaults = TunnelValidationRequest(
            proxy = LocalProxyConfig(port = 1234, username = "warpy", password = "test"),
            maxAttempts = 1,
            connectTimeoutMillis = 1000,
            readTimeoutMillis = 1000,
        )
        assertEquals("https://cp.cloudflare.com/generate_204", defaults.url)
        assertEquals(listOf("https://www.gstatic.com/generate_204"), defaults.fallbackUrls)
    }

    @Test
    fun `login page or redirect is not confirmation of tunnel health`() = runBlocking {
        MockWebServer().use { proxy ->
            proxy.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "http://portal.test/"))
            proxy.enqueue(MockResponse().setResponseCode(200).setBody("Sign in to Wi-Fi"))
            proxy.start()
            val result = HttpTunnelValidator().validate(
                request(proxy.port).copy(
                    fallbackUrls = listOf("http://fallback.warpy.test/generate_204"),
                    retryDelayMillis = 0L,
                ),
            )
            assertFalse(result.isValid)
            assertEquals(listOf(302, 200), result.attempts.map { it.statusCode })
        }
    }

    @Test
    fun `watchdog checks the independent fallback before declaring tunnel failure`() = runBlocking {
        MockWebServer().use { proxy ->
            proxy.enqueue(MockResponse().setResponseCode(503))
            proxy.enqueue(MockResponse().setResponseCode(204))
            proxy.start()
            val result = HttpTunnelValidator().validate(
                request(proxy.port).copy(
                    fallbackUrls = listOf("http://fallback.warpy.test/generate_204"),
                    retryDelayMillis = 0L,
                ),
            )
            assertTrue(result.isValid)
            assertEquals(listOf(503, 204), result.attempts.map { it.statusCode })
            assertTrue(proxy.takeRequest().requestLine.contains("probe.warpy.test"))
            assertTrue(proxy.takeRequest().requestLine.contains("fallback.warpy.test"))
        }
    }

    @Test
    fun `validates through the authenticated local proxy`() = runBlocking {
        MockWebServer().use { proxy ->
            proxy.enqueue(
                MockResponse()
                    .setResponseCode(407)
                    .addHeader("Proxy-Authenticate", "Basic realm=\"Warpy\""),
            )
            proxy.enqueue(MockResponse().setResponseCode(204))
            proxy.start()

            val result = HttpTunnelValidator().validate(request(proxy.port))

            assertTrue(result.isValid)
            assertEquals(204, result.attempts.single().statusCode)
            assertEquals(null, proxy.takeRequest().getHeader("Proxy-Authorization"))
            assertEquals(expectedAuthorization(), proxy.takeRequest().getHeader("Proxy-Authorization"))
        }
    }

    @Test
    fun `retries a rejected response and reports only final success`() = runBlocking {
        MockWebServer().use { proxy ->
            proxy.enqueue(MockResponse().setResponseCode(503))
            proxy.enqueue(MockResponse().setResponseCode(204))
            proxy.start()

            val result = HttpTunnelValidator().validate(
                request(proxy.port).copy(maxAttempts = 2, retryDelayMillis = 1L),
            )

            assertTrue(result.isValid)
            assertEquals(listOf(503, 204), result.attempts.map { it.statusCode })
            assertEquals(2, proxy.requestCount)
        }
    }

    @Test
    fun `uses a fallback URL after the primary probe fails`() = runBlocking {
        MockWebServer().use { proxy ->
            proxy.enqueue(MockResponse().setResponseCode(503))
            proxy.enqueue(MockResponse().setResponseCode(204))
            proxy.start()

            val result = HttpTunnelValidator().validate(
                request(proxy.port).copy(
                    maxAttempts = 2,
                    retryDelayMillis = 1L,
                    url = "https://primary.warpy.test/generate_204",
                    fallbackUrls = listOf("http://fallback.warpy.test/generate_204"),
                ),
            )

            assertTrue(result.isValid)
            assertTrue(proxy.takeRequest().requestLine.contains("primary.warpy.test"))
            assertTrue(proxy.takeRequest().requestLine.contains("fallback.warpy.test"))
        }
    }

    @Test
    fun `returns a typed failure after the bounded attempts`() = runBlocking {
        MockWebServer().use { proxy ->
            proxy.enqueue(MockResponse().setResponseCode(503))
            proxy.enqueue(MockResponse().setResponseCode(502))
            proxy.start()

            val result = HttpTunnelValidator().validate(
                request(proxy.port).copy(maxAttempts = 2, retryDelayMillis = 1L),
            )

            assertFalse(result.isValid)
            assertEquals(listOf(503, 502), result.attempts.map { it.statusCode })
        }
    }

    @Test
    fun `cancelling validation closes the stalled proxy call promptly`() = runBlocking {
        MockWebServer().use { proxy ->
            proxy.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            proxy.start()
            val validation = async(Dispatchers.IO) {
                HttpTunnelValidator().validate(
                    request(proxy.port).copy(
                        connectTimeoutMillis = 30_000,
                        readTimeoutMillis = 30_000,
                    ),
                )
            }
            proxy.takeRequest(2, TimeUnit.SECONDS)

            val elapsedMillis = measureTimeMillis { validation.cancelAndJoin() }

            assertTrue(elapsedMillis < 1_000L, "Cancellation took ${elapsedMillis}ms")
        }
    }

    private fun request(port: Int): TunnelValidationRequest = TunnelValidationRequest(
        proxy = LocalProxyConfig(port, USERNAME, PASSWORD),
        maxAttempts = 1,
        connectTimeoutMillis = 2_000,
        readTimeoutMillis = 2_000,
        url = "http://probe.warpy.test/generate_204",
        fallbackUrls = emptyList(),
    )

    private fun expectedAuthorization(): String {
        val credentials = "$USERNAME:$PASSWORD".toByteArray(Charsets.UTF_8)
        return "Basic ${Base64.getEncoder().encodeToString(credentials)}"
    }

    private companion object {
        const val USERNAME = "test-user"
        const val PASSWORD = "test-password"
    }
}
