package com.warpy.app

import com.warpy.app.model.SpeedTestState
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy

class SpeedMeasurementTest {
    private val client = OkHttpClient.Builder().followRedirects(false).build()

    @Test
    fun `latency uses the median and keeps valid samples`() {
        assertEquals(55L, medianPing(listOf(55, 2, 1900)))
        assertEquals(60L, medianPing(listOf(80, 40)))
        assertEquals(30L, medianPing(listOf(30)))
        assertEquals(null, medianPing(emptyList()))
    }

    @Test
    fun `interruption keeps completed measurements`() {
        val result = SpeedTestState(running = true, pingText = "55", downloadText = "23", liveMbps = 1f).cancelled()
        assertTrue(result.hasResults)
        assertEquals("55", result.pingText)
        assertEquals("23", result.downloadText)
        assertEquals("—", result.uploadText)
        assertEquals(0f, result.liveMbps)
    }

    @Test
    fun `a captive page is not a successful download`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setBody("<html>sign in</html>"))
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val urls = listOf(server.url("/").toString())
            withTimeout(2_000) {
                assertFailsWith<IOException> {
                    measureTransfer(client, false, urls, streams = 1, durationMillis = 350) {}
                }
            }
        }
        Unit
    }

    @Test
    fun `one bad ping does not invalidate a good sample`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(503))
            val ping = measureHttpPing(client, List(3) { server.url("/$it").toString() })
            assertTrue(ping != null && ping >= 0)
        }
    }

    @Test
    fun `a captive page is not a ping and missing ping still shows transfers`() = runBlocking {
        MockWebServer().use { server ->
            repeat(3) { server.enqueue(MockResponse().setBody("login")) }
            assertEquals(null, measureHttpPing(client, List(3) { server.url("/").toString() }))
        }
        assertTrue(SpeedTestState(downloadText = "5 Мбит/с").hasResults)
        assertFalse(SpeedTestState(running = true, pingText = "4 мс").hasResults)
        assertFalse(SpeedTestState().hasResults)
    }

    @Test
    fun `downloads rotate away from an unresponsive source within the stage`() = runBlocking {
        MockWebServer().use { blocked ->
            MockWebServer().use { healthy ->
                blocked.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
                healthy.enqueue(MockResponse().setBody("x".repeat(8192)))
                healthy.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
                val urls = listOf(blocked.url("/").toString(), healthy.url("/").toString())
                val speed = withTimeout(3_000) {
                    measureTransfer(client, false, urls, streams = 2, durationMillis = 600) {}
                }
                assertTrue(speed > 0)
                assertTrue(healthy.requestCount > 0)
            }
        }
    }

    @Test
    fun `no acknowledged upload fails rather than reporting zero success`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val urls = listOf(server.url("/").toString())
            withTimeout(2_000) {
                assertFailsWith<IOException> {
                    measureTransfer(client, true, urls, streams = 1, durationMillis = 350) {}
                }
            }
        }
        Unit
    }

    @Test
    fun `closing the dialog stops active requests without waiting for read timeout`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val urls = listOf(server.url("/").toString())
            val job = async(Dispatchers.IO) {
                measureTransfer(client, false, urls, streams = 1, durationMillis = 7_000) {}
            }
            checkNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            withTimeout(1_000) { job.cancelAndJoin() }
            assertTrue(job.isCancelled)
        }
    }
}
