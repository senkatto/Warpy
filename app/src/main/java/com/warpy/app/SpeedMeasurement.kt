package com.warpy.app

import com.warpy.app.model.SpeedTestState
import com.warpy.app.vpn.awaitStatusCode
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

internal val SpeedTestState.hasResults: Boolean
    get() = !running && (downloadText != "—" || uploadText != "—" || pingText != "—")

internal fun SpeedTestState.cancelled(): SpeedTestState =
    copy(running = false, stage = "Отменено", liveMbps = 0f, errorText = "Отменено")

internal fun medianPing(samples: List<Long>): Long? {
    if (samples.isEmpty()) return null
    val sorted = samples.sorted()
    return (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2
}

internal suspend fun measureHttpPing(
    client: OkHttpClient,
    urls: List<String> = listOf(
        "https://cp.cloudflare.com/generate_204",
        "https://www.gstatic.com/generate_204",
        "https://cp.cloudflare.com/generate_204",
    ),
): Long? {
    val probe = client.newBuilder().callTimeout(2, TimeUnit.SECONDS).build()
    val samples = mutableListOf<Long>()
    for (url in urls) {
        val start = System.nanoTime()
        try {
            if (probe.newCall(Request.Builder().url(url).build()).awaitStatusCode() == 204) {
                val elapsed = (System.nanoTime() - start) / 1_000_000L
                samples += elapsed
            }
        } catch (_: IOException) {
            // Ping and transfer servers can fail independently.
        }
    }
    return medianPing(samples)
}

private val downloadUrls = listOf(
    "https://speed.cloudflare.com/__down?bytes=50000000",
    "https://proof.ovh.net/files/100Mb.dat",
    "https://ash-speed.hetzner.com/100MB.bin",
)

internal suspend fun measureTransfer(
    client: OkHttpClient,
    upload: Boolean,
    urls: List<String> = if (upload) listOf("https://speed.cloudflare.com/__up") else downloadUrls,
    streams: Int = if (upload) 4 else 6,
    durationMillis: Long = 7_000L,
    onProgress: (Double) -> Unit,
): Double = coroutineScope {
    val start = System.nanoTime()
    val deadline = start + durationMillis * 1_000_000L
    val total = AtomicLong()
    val workers = List(streams) { index ->
        launch(Dispatchers.IO) {
            var source = index
            var body = if (upload) ByteArray(32 * 1024) else ByteArray(0)
            val buffer = if (upload) ByteArray(0) else ByteArray(64 * 1024)
            while (isActive && System.nanoTime() < deadline) {
                val base = urls[source % urls.size]
                val separator = if ('?' in base) "&" else "?"
                val requestAt = System.nanoTime()
                val request = Request.Builder()
                    .url("$base${separator}stream=$index&run=$requestAt")
                    .header("Cache-Control", "no-store")
                try {
                    if (upload) {
                        val call = client.newCall(request.post(body.toRequestBody()).build())
                        if (call.awaitStatusCode() !in 200..299) throw IOException("Upload rejected")
                        val now = System.nanoTime()
                        if (now >= deadline) break
                        total.addAndGet(body.size.toLong())
                        val elapsed = (now - requestAt) / 1_000_000L
                        if (elapsed < 400 && body.size < 1024 * 1024) body = ByteArray(body.size * 2)
                        if (elapsed > 800 && body.size > 8192) body = ByteArray(body.size / 2)
                    } else {
                        client.newCall(request.build()).awaitStatusCode { response ->
                            if (!response.isSuccessful) throw IOException("Download rejected")
                            if (response.body?.contentType()?.subtype == "html") throw IOException("Unexpected login page")
                            val input = response.body?.byteStream() ?: throw IOException("No body")
                            var received = false
                            while (isActive && System.nanoTime() < deadline) {
                                val read = input.read(buffer)
                                if (read < 0 || System.nanoTime() >= deadline) break
                                total.addAndGet(read.toLong())
                                received = true
                            }
                            if (!received) throw IOException("Empty download")
                        }
                    }
                } catch (_: IOException) {
                    source++
                    delay(150)
                }
            }
        }
    }
    try {
        var previous = start
        var previousBytes = 0L
        while (isActive) {
            val left = (deadline - System.nanoTime()) / 1_000_000L
            if (left <= 0L) break
            delay(minOf(250L, left))
            val now = System.nanoTime()
            val bytes = total.get()
            onProgress((bytes - previousBytes) * 1e9 / (now - previous).coerceAtLeast(1L))
            previous = now
            previousBytes = bytes
        }
    } finally {
        workers.forEach { it.cancel() }
    }
    val bytes = total.get()
    if (bytes <= 0L) throw IOException("No measured traffic")
    bytes * 1000.0 / durationMillis
}
