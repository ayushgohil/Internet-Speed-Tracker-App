package com.ayush.netpulse.ui.tools

import android.os.SystemClock
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import javax.net.ssl.HttpsURLConnection

internal object NetworkTests {
    private const val HOST = "speed.cloudflare.com"
    enum class Budget(val label: String, val downloadBytes: Int, val uploadBytes: Int, val stageMillis: Long) {
        LOW("Quick", 8_000_000, 2_000_000, 3500),
        STANDARD("Standard", 150_000_000, 50_000_000, 8000),
        EXTENDED("Extended", 350_000_000, 150_000_000, 15000);
        val maxMb get() = (downloadBytes + uploadBytes) / 1_000_000
    }
    data class Transfer(val mbps: Double, val bytes: Long)
    data class Progress(val stage: String, val mbps: Double = 0.0, val fraction: Float = 0f, val bytes: Long = 0)

    data class Latency(val samples: List<Double>, val attempts: Int) {
        val average: Double? get() = samples.takeIf { it.isNotEmpty() }?.average()
        val jitter: Double? get() = samples.zipWithNext { a, b -> kotlin.math.abs(a - b) }
            .takeIf { it.isNotEmpty() }?.average()
    }
    data class Speed(val downloadMbps: Double, val uploadMbps: Double, val bytes: Long = 0)

    /** TCP connect latency, not ICMP ping. DNS resolution is measured separately. */
    suspend fun latency(): Latency = withContext(Dispatchers.IO) {
        val samples = mutableListOf<Double>()
        repeat(5) {
            ensureActive()
            try {
                Socket().use { socket ->
                    val ip = InetAddress.getByName(HOST)
                    val start = SystemClock.elapsedRealtimeNanos()
                    socket.connect(InetSocketAddress(ip, 443), 2500)
                    samples.add((SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0)
                }
            } catch (e: IOException) { android.util.Log.w("NetPulseNetwork", "Latency attempt failed", e) }
        }
        Latency(samples, 5)
    }

    suspend fun dns(): Pair<Long, List<String>> = withContext(Dispatchers.IO) {
        val start = SystemClock.elapsedRealtime()
        val addresses = InetAddress.getAllByName(HOST).mapNotNull { it.hostAddress }
        (SystemClock.elapsedRealtime() - start) to addresses
    }

    /** Sequential bounded HTTPS transfers. Duration is a soft target, byte caps are hard payload limits. */
    suspend fun speed(
        budget: Budget = Budget.STANDARD,
        onProgress: (Progress) -> Unit = {}
    ): Speed = withContext(Dispatchers.IO) {
        fun connection(path: String) = (URL("https://$HOST$path").openConnection() as HttpsURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 5000
            useCaches = false
            instanceFollowRedirects = false
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("Accept", "*/*")
            setRequestProperty("User-Agent", "NetPulse (Android; https://github.com/ayushgohil/Internet-Speed-Tracker-App)")
        }
        val buffer = ByteArray(64 * 1024)
        // Noncompressible payload prevents an intermediary from artificially inflating results.
        java.util.Random().nextBytes(buffer)
        suspend fun transfer(upload: Boolean, cap: Int): Transfer {
            val stage = if (upload) "Upload" else "Download"
            val start = SystemClock.elapsedRealtimeNanos()
            var bytes = 0L
            var confirmed = 0L
            var reserved = 0L
            var requestNumber = 0
            var failures = 0
            var lastFailure: IOException? = null
            var tick = start
            var tickBytes = 0L
            var smooth = 0.0
            fun elapsed() = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000
            fun publish(force: Boolean = false) {
                val now = SystemClock.elapsedRealtimeNanos()
                val interval = now - tick
                if (interval >= 80_000_000L || force) {
                    if (interval >= 20_000_000L && bytes > tickBytes) {
                        val rate = throughputMbps(bytes - tickBytes, interval)
                        smooth = if (smooth == 0.0) rate else smooth * .55 + rate * .45
                        tick = now
                        tickBytes = bytes
                    }
                    onProgress(Progress(stage, smooth, stageProgress(bytes, cap, elapsed(), budget.stageMillis), bytes))
                }
            }
            onProgress(Progress(stage))
            while (reserved < cap && elapsed() < budget.stageMillis + 15_000 && (lastFailure != null || confirmed == 0L || elapsed() < budget.stageMillis)) {
                ensureActive()
                // Bounded requests limit the amount committed to any individual HTTP transfer.
                val chunk = minOf((cap - reserved).toInt(), requestBytes(upload, smooth, budget.stageMillis - elapsed()), if (failures > 0) 500_000 else Int.MAX_VALUE)
                // Reserve the full attempted request, including failed/partially sent payload.
                reserved += chunk
                requestNumber++
                android.util.Log.i("NetPulseNetwork", "$stage request #$requestNumber: $chunk bytes")
                val conn = connection(if (upload) "/__up" else "/__down?bytes=$chunk")
                val before = bytes
                try {
                    if (upload) {
                        conn.requestMethod = "POST"
                        conn.doOutput = true
                        conn.setFixedLengthStreamingMode(chunk)
                        conn.setRequestProperty("Content-Type", "application/octet-stream")
                        conn.outputStream.use { out ->
                            while (bytes - before < chunk) {
                                ensureActive()
                                if (elapsed() >= budget.stageMillis + 15_000) throw SocketTimeoutException("Upload timed out")
                                val count = minOf(buffer.size.toLong(), chunk - (bytes - before)).toInt()
                                out.write(buffer, 0, count)
                                bytes += count
                                publish()
                            }
                        }
                        val status = conn.responseCode
                        if (status !in 200..299) throw httpFailure(conn, stage, status, requestNumber, chunk)
                        confirmed += bytes - before
                    } else {
                        val status = conn.responseCode
                        if (status != 200) throw httpFailure(conn, stage, status, requestNumber, chunk)
                        conn.inputStream.use { input ->
                            while (bytes - before < chunk) {
                                ensureActive()
                                if (elapsed() >= budget.stageMillis + 15_000) throw SocketTimeoutException("Download timed out")
                                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), chunk - (bytes - before)).toInt())
                                if (count < 0) break
                                bytes += count
                                publish()
                                if (elapsed() >= budget.stageMillis && bytes > 0) break
                            }
                        }
                        if (bytes == before) throw IOException("Empty download")
                        confirmed += bytes - before
                    }
                    failures = 0
                    lastFailure = null
                } catch (e: IOException) {
                    ensureActive()
                    lastFailure = e
                    android.util.Log.w("NetPulseNetwork", "$stage request failed", e)
                    if (!isRetryable(e) || ++failures > 2) throw e
                } finally { conn.disconnect() }
                if (lastFailure != null && failures > 0) {
                    // Do not spend more than the consented budget or retry indefinitely.
                    if (reserved >= cap || elapsed() >= budget.stageMillis + 15_000) break
                    delay(250L * failures)
                    continue
                }
                failures = 0
                publish(true)
            }
            ensureActive()
            if (lastFailure != null) throw lastFailure
            if (confirmed == 0L) throw IOException("$stage: no successful transfer")
            val result = throughputMbps(confirmed, SystemClock.elapsedRealtimeNanos() - start)
            onProgress(Progress(stage, result, 1f, bytes))
            return Transfer(result, bytes)
        }
        val down = transfer(false, budget.downloadBytes)
        val up = transfer(true, budget.uploadBytes)
        Speed(down.mbps, up.mbps, down.bytes + up.bytes)
    }

    internal class HttpFailure(
        stage: String, val status: Int, requestNumber: Int = 0, chunk: Int = 0, ray: String? = null
    ) : IOException("$stage endpoint returned HTTP $status" +
        (if (requestNumber > 0) " on request #$requestNumber ($chunk bytes)" else "") +
        (if (!ray.isNullOrBlank()) "; Ray ID: $ray" else ""))

    private fun httpFailure(conn: HttpsURLConnection, stage: String, status: Int, requestNumber: Int, chunk: Int): HttpFailure {
        val ray = conn.getHeaderField("cf-ray")
        val server = conn.getHeaderField("server")
        val mitigation = conn.getHeaderField("cf-mitigated")
        val retryAfter = conn.getHeaderField("retry-after")
        val body = try {
            conn.errorStream?.use { stream ->
                val buffer = ByteArray(2048)
                val count = stream.read(buffer)
                if (count > 0) String(buffer, 0, count, Charsets.UTF_8)
                    .replace(Regex("[\\r\\n\\t]+"), " ") else ""
            }.orEmpty()
        } catch (_: IOException) { "[error body unavailable]" }
        android.util.Log.w("NetPulseNetwork",
            "$stage request #$requestNumber ($chunk bytes): HTTP $status; cf-ray=$ray; server=$server; cf-mitigated=$mitigation; retry-after=$retryAfter; body=$body")
        return HttpFailure(stage, status, requestNumber, chunk, ray)
    }

    internal fun isRetryable(error: IOException): Boolean = when (error) {
        is SSLException -> false
        is HttpFailure -> error.status == 408 || error.status == 429 || error.status in 500..599
        else -> true
    }

    internal class NetworkGuard(private var original: Int?, private val graceMillis: Long = 1500) {
        private var changedAt: Long? = null
        fun check(current: Int?, now: Long) {
            if (original == null && current != null) original = current
            if (current != null && current == original) { changedAt = null; return }
            val since = changedAt ?: now.also { changedAt = it }
            check(now - since < graceMillis) { "Connection changed or disconnected" }
        }
    }

    // Choose roughly one second of payload per request, bounded to limit upload overshoot.
    internal fun requestBytes(upload: Boolean, mbps: Double, remainingMillis: Long): Int {
        val maximum = if (upload) 2_000_000 else 10_000_000
        if (!mbps.isFinite() || mbps <= 0) return if (upload) 1_000_000 else 5_000_000
        val seconds = (remainingMillis / 1000.0).coerceIn(.1, 1.0)
        return (mbps * 125_000 * seconds).coerceIn(64_000.0, maximum.toDouble()).toInt()
    }

    internal fun stageProgress(bytes: Long, cap: Int, elapsed: Long, duration: Long): Float =
        maxOf(bytes.toFloat() / cap.coerceAtLeast(1), elapsed.toFloat() / duration.coerceAtLeast(1)).coerceIn(0f, 1f)

    internal fun throughputMbps(bytes: Long, nanos: Long): Double =
        bytes.coerceAtLeast(0) * 8000.0 / nanos.coerceAtLeast(1)
}
