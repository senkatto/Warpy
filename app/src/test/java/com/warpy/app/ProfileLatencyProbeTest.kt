package com.warpy.app

import com.warpy.app.vpn.LocalProxyConfig
import com.warpy.app.vpn.ProfileLatencyProbe
import com.warpy.app.vpn.session.TunnelValidationResult
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

class ProfileLatencyProbeTest {
    private val proxy = LocalProxyConfig(3128, "temporary", "test-secret")

    @Test
    fun successfulPrimaryCheckDoesNotRequestFallback() = runBlocking {
        var requests = 0
        val delay = ProfileLatencyProbe.measure(proxy, 2) {
            requests++
            assertEquals(proxy.copy(username = "temporary-profile_2"), it.proxy)
            assertEquals(1, it.maxAttempts)
            assertTrue(it.fallbackUrls.isEmpty())
            TunnelValidationResult(true, emptyList())
        }
        assertTrue(delay > 0)
        assertEquals(1, requests)
    }

    @Test
    fun failedGoogleRequestUsesIndependentDestinationThroughSameProfile() = runBlocking {
        val urls = mutableListOf<String>()
        ProfileLatencyProbe.measure(proxy, 2) {
            urls += it.url
            assertEquals(proxy.copy(username = "temporary-profile_2"), it.proxy)
            TunnelValidationResult(urls.size == 2, emptyList())
        }
        assertEquals(listOf("https://www.gstatic.com/generate_204", "https://cp.cloudflare.com/generate_204"), urls)
    }

    @Test
    fun twoFailedDestinationsStillReportFailure() = runBlocking {
        var requests = 0
        assertFailsWith<IOException> {
            ProfileLatencyProbe.measure(proxy, 2) {
                requests++
                TunnelValidationResult(false, emptyList())
            }
        }
        assertEquals(2, requests)
    }

    @Test
    fun cancellationStopsFallback() = runBlocking {
        var requests = 0
        assertFailsWith<CancellationException> {
            ProfileLatencyProbe.measure(proxy, 2) {
                requests++
                throw CancellationException()
            }
        }
        assertEquals(1, requests)
    }
}
