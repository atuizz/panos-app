package cc.pansu.app

import java.io.BufferedInputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class NodeMetrics(
    val ip: String,
    val rttMs: Long,
    val verifiedAtMs: Long,
)

/**
 * Pure-JVM candidate edge IP pool with real end-to-end TLS (SNI + hostname verification)
 * and `/healthz` verification to filter out Error 1034, hijacked hosts, and packet-loss nodes.
 *
 * Always includes system DNS resolution as a fail-safe fallback so the client never breaks
 * connectivity even if every optimized range changes.
 */
class EdgeNodePool(
    private val probeHost: String = DEFAULT_PROBE_HOST,
    private val probePath: String = DEFAULT_PROBE_PATH,
    private val seedIps: List<String> = DEFAULT_SEED_IPS,
    private val cnameHosts: List<String> = DEFAULT_CNAME_HOSTS,
    private val remoteFeedHost: String = DEFAULT_REMOTE_FEED_HOST,
    private val remoteFeedPath: String = DEFAULT_REMOTE_FEED_PATH,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val dnsResolver: (String) -> List<String> = { host -> resolvePublicIpv4List(host) },
    private val prober: (String, String, String, Int) -> Long? = { ip, host, path, timeoutMs ->
        probeHttpsEndpoint(ip, host, path, timeoutMs)
    },
    private val remoteFeedFetcher: (String, String, String, Int) -> String? = { ip, host, path, timeoutMs ->
        fetchTextViaEdgeIp(ip, host, path, timeoutMs)
    },
    private val onVerifiedBest: ((String, Long) -> Unit)? = null,
) {
    private val lock = Any()
    private val verified = ConcurrentHashMap<String, NodeMetrics>()
    private val cooldownUntil = ConcurrentHashMap<String, Long>()
    private val dynamicCandidates = ConcurrentHashMap.newKeySet<String>()
    private val refreshing = AtomicBoolean(false)
    private val lastRefreshAt = AtomicLong(0L)
    private val lastRemoteFeedAt = AtomicLong(0L)

    private val coordinatorExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "panos-edge-refresh").apply { isDaemon = true }
    }
    private val probeExecutor = Executors.newFixedThreadPool(PROBE_CONCURRENCY) { r ->
        Thread(r, "panos-edge-probe").apply { isDaemon = true }
    }

    fun triggerRefreshAsync(force: Boolean = false) {
        val now = clock()
        if (!force && now - lastRefreshAt.get() < REFRESH_MIN_INTERVAL_MS) {
            return
        }
        if (!refreshing.compareAndSet(false, true)) {
            return
        }
        coordinatorExecutor.execute {
            try {
                refreshBlocking(force)
            } finally {
                refreshing.set(false)
            }
        }
    }

    fun refreshBlocking(force: Boolean = false) {
        val now = clock()
        if (!force && now - lastRefreshAt.get() < REFRESH_MIN_INTERVAL_MS && verified.isNotEmpty()) {
            return
        }
        lastRefreshAt.set(now)

        val candidates = collectCandidates(now)
        if (candidates.isEmpty()) return

        val latch = CountDownLatch(candidates.size)
        for (ip in candidates) {
            probeExecutor.execute {
                try {
                    val rtt = prober(ip, probeHost, probePath, PROBE_TIMEOUT_MS)
                    if (rtt != null && rtt >= 0L) {
                        verified[ip] = NodeMetrics(ip = ip, rttMs = rtt, verifiedAtMs = clock())
                        cooldownUntil.remove(ip)
                    } else {
                        verified.remove(ip)
                    }
                } catch (_: Exception) {
                    verified.remove(ip)
                } finally {
                    latch.countDown()
                }
            }
        }
        try {
            latch.await(PROBE_BATCH_BUDGET_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        val best = verified.values.minByOrNull { it.rttMs }
        if (best != null) {
            try {
                onVerifiedBest?.invoke(best.ip, best.rttMs)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Seeds a recently verified IP from local cache for zero-wait cold starts while background
     * probing runs in parallel to confirm or replace it.
     */
    fun seedWarmIp(ip: String?, rttMs: Long = 200L) {
        if (!isAllowedPublicIpv4(ip)) return
        val cleanIp = ip!!.trim()
        verified.putIfAbsent(
            cleanIp,
            NodeMetrics(ip = cleanIp, rttMs = rttMs.coerceIn(1L, 5000L), verifiedAtMs = clock()),
        )
    }

    fun onNetworkChanged() {
        verified.clear()
        cooldownUntil.clear()
        lastRefreshAt.set(0L)
        triggerRefreshAsync(force = true)
    }

    fun markFailure(ip: String) {
        if (!isAllowedPublicIpv4(ip)) return
        verified.remove(ip)
        cooldownUntil[ip] = clock() + FAILURE_COOLDOWN_MS
        if (verified.isEmpty()) {
            triggerRefreshAsync(force = false)
        }
    }

    fun markSuccess(ip: String, rttMs: Long = 0L) {
        if (!isAllowedPublicIpv4(ip)) return
        cooldownUntil.remove(ip)
        val existing = verified[ip]
        if (existing == null || (rttMs > 0L && rttMs < existing.rttMs)) {
            verified[ip] = NodeMetrics(
                ip = ip,
                rttMs = if (rttMs > 0L) rttMs else existing?.rttMs ?: 150L,
                verifiedAtMs = clock(),
            )
        }
    }

    /**
     * Returns ordered public IPv4 candidates for dialing:
     * 1. Verified healthy nodes sorted by measured end-to-end RTT (diversified across /16 prefixes first)
     * 2. Remaining non-cooled seed & dynamic candidates
     * 3. System DNS native IPs as fail-safe fallback
     */
    fun orderedCandidates(limit: Int = 6): List<String> {
        val now = clock()
        val activeVerified = verified.values
            .filter { !isInCooldown(it.ip, now) }
            .sortedBy { it.rttMs }
            .map { it.ip }

        val result = ArrayList<String>(limit)
        val seen = HashSet<String>()

        // Prefer subnet diversity among verified nodes so racing doesn't hit two IPs in the same broken /16.
        appendDiverse(activeVerified, result, seen, limit)

        if (result.size < limit) {
            val freshSeeds = ArrayList<String>()
            for (ip in dynamicCandidates) {
                if (isAllowedPublicIpv4(ip) && !isInCooldown(ip, now)) freshSeeds.add(ip)
            }
            for (ip in seedIps) {
                if (isAllowedPublicIpv4(ip) && !isInCooldown(ip, now)) freshSeeds.add(ip)
            }
            appendDiverse(freshSeeds, result, seen, limit)
        }

        if (result.size < limit) {
            val nativeIps = safeResolve(probeHost)
            for (ip in nativeIps) {
                if (!isInCooldown(ip, now) && seen.add(ip)) {
                    result.add(ip)
                    if (result.size >= limit) break
                }
            }
        }

        // Fail-safe: if every single node was cooled down (e.g. brief airplane mode), reset cooldowns
        // and fall back to native DNS + seed IPs so recovery is immediate.
        if (result.isEmpty()) {
            cooldownUntil.clear()
            for (ip in safeResolve(probeHost)) {
                if (seen.add(ip)) {
                    result.add(ip)
                    if (result.size >= limit) break
                }
            }
            for (ip in seedIps) {
                if (isAllowedPublicIpv4(ip) && seen.add(ip)) {
                    result.add(ip)
                    if (result.size >= limit) break
                }
            }
        }
        return result
    }

    fun bestVerifiedSummary(): String {
        val now = clock()
        val best = verified.values
            .filter { !isInCooldown(it.ip, now) }
            .minByOrNull { it.rttMs }
        return if (best != null) "${best.ip} (${best.rttMs}ms)" else "fallback"
    }

    fun shutdown() {
        coordinatorExecutor.shutdownNow()
        probeExecutor.shutdownNow()
    }

    private fun collectCandidates(now: Long): List<String> {
        val ordered = LinkedHashSet<String>()

        // 1. Optional remote node feed (allows hot-deploying new optimized or dedicated relay IPs without APK update).
        maybeFetchRemoteFeed(now)
        for (ip in dynamicCandidates) {
            if (isAllowedPublicIpv4(ip) && !isInCooldown(ip, now)) {
                ordered.add(ip)
            }
        }

        // 2. Built-in multi-prefix seed IPs verified against pansu.cc (no Error 1034).
        for (ip in seedIps) {
            if (isAllowedPublicIpv4(ip) && !isInCooldown(ip, now)) {
                ordered.add(ip)
            }
        }

        // 3. Dynamic DNS supplement from active public CF optimization CNAMEs (still gated by TLS+/healthz probe!).
        for (cname in cnameHosts) {
            for (ip in safeResolve(cname).take(2)) {
                if (!isInCooldown(ip, now)) {
                    dynamicCandidates.add(ip)
                    ordered.add(ip)
                }
            }
        }

        // 4. Native system DNS resolution always competes fairly.
        for (ip in safeResolve(probeHost).take(2)) {
            if (!isInCooldown(ip, now)) {
                ordered.add(ip)
            }
        }

        return ordered.take(MAX_PROBE_CANDIDATES)
    }

    private fun maybeFetchRemoteFeed(now: Long) {
        if (remoteFeedHost.isBlank() || remoteFeedPath.isBlank()) return
        if (now - lastRemoteFeedAt.get() < REMOTE_FEED_INTERVAL_MS) return
        synchronized(lock) {
            if (now - lastRemoteFeedAt.get() < REMOTE_FEED_INTERVAL_MS) return
            lastRemoteFeedAt.set(now)
        }
        val dialIp = verified.values.minByOrNull { it.rttMs }?.ip
            ?: seedIps.firstOrNull { isAllowedPublicIpv4(it) }
            ?: return
        val body = try {
            remoteFeedFetcher(dialIp, remoteFeedHost, remoteFeedPath, REMOTE_FEED_TIMEOUT_MS)
        } catch (_: Exception) {
            null
        } ?: return
        val parsed = parseRemoteNodeFeed(body)
        if (parsed.isNotEmpty()) {
            dynamicCandidates.addAll(parsed)
        }
    }

    private fun safeResolve(host: String): List<String> {
        return try {
            dnsResolver(host).filter { isAllowedPublicIpv4(it) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun isInCooldown(ip: String, now: Long): Boolean {
        val until = cooldownUntil[ip] ?: return false
        if (now >= until) {
            cooldownUntil.remove(ip)
            return false
        }
        return true
    }

    companion object {
        val TARGET_HOSTS = setOf("pansu.cc", "www.pansu.cc")

        const val DEFAULT_PROBE_HOST = "pansu.cc"
        const val DEFAULT_PROBE_PATH = "/healthz"
        const val DEFAULT_REMOTE_FEED_HOST = "dl.pansu.cc"
        const val DEFAULT_REMOTE_FEED_PATH = "/downloads/edge-nodes.txt"

        private const val PROBE_CONCURRENCY = 6
        private const val PROBE_TIMEOUT_MS = 2800
        private const val PROBE_BATCH_BUDGET_MS = 3500L
        private const val REMOTE_FEED_TIMEOUT_MS = 2000
        private const val REFRESH_MIN_INTERVAL_MS = 45_000L
        private const val REMOTE_FEED_INTERVAL_MS = 30L * 60L * 1000L
        private const val FAILURE_COOLDOWN_MS = 120_000L
        private const val MAX_PROBE_CANDIDATES = 16
        private const val MAX_REMOTE_FEED_NODES = 12

        // Multi-prefix Cloudflare edge IPs empirically verified against https://pansu.cc/healthz
        // (zero Error 1034, covering SIN / HKG / SJC / LAX across China Telecom, Unicom & Mobile).
        val DEFAULT_SEED_IPS = listOf(
            "172.64.152.5",
            "104.18.41.169",
            "104.17.211.91",
            "172.64.145.202",
            "104.18.40.75",
            "104.17.105.172",
            "172.64.151.250",
            "104.16.244.253",
            "172.67.132.145",
        )

        val DEFAULT_CNAME_HOSTS = listOf(
            "saas.sin.fan",
            "cf.877774.xyz",
            "cf.090227.xyz",
        )

        fun appendDiverse(source: List<String>, dest: MutableList<String>, seen: MutableSet<String>, limit: Int) {
            if (dest.size >= limit || source.isEmpty()) return
            val usedPrefixes = HashSet<String>()
            for (existing in dest) {
                usedPrefixes.add(prefix16(existing))
            }
            val deferred = ArrayList<String>()
            for (ip in source) {
                if (ip in seen) continue
                val p16 = prefix16(ip)
                if (usedPrefixes.add(p16)) {
                    seen.add(ip)
                    dest.add(ip)
                    if (dest.size >= limit) return
                } else {
                    deferred.add(ip)
                }
            }
            for (ip in deferred) {
                if (seen.add(ip)) {
                    dest.add(ip)
                    if (dest.size >= limit) return
                }
            }
        }

        private fun prefix16(ip: String): String {
            val firstDot = ip.indexOf('.')
            if (firstDot <= 0) return ip
            val secondDot = ip.indexOf('.', firstDot + 1)
            return if (secondDot > 0) ip.substring(0, secondDot) else ip
        }

        fun parseRemoteNodeFeed(raw: String): List<String> {
            val out = LinkedHashSet<String>()
            for (line in raw.lineSequence()) {
                val clean = line.substringBefore('#').trim()
                if (clean.isEmpty()) continue
                val token = clean.split(' ', '\t', ',').firstOrNull()?.trim().orEmpty()
                if (isAllowedPublicIpv4(token)) {
                    out.add(token)
                    if (out.size >= MAX_REMOTE_FEED_NODES) break
                }
            }
            return out.toList()
        }

        /**
         * Strict public IPv4 validation blocking loopback, RFC1918, CGNAT, link-local,
         * multicast, reserved, and malformed inputs (anti-SSRF guardrail).
         */
        fun isAllowedPublicIpv4(raw: String?): Boolean {
            val s = raw?.trim().orEmpty()
            if (s.isEmpty() || s.length > 15) return false
            val parts = s.split('.')
            if (parts.size != 4) return false
            val octets = IntArray(4)
            for (i in 0 until 4) {
                val p = parts[i]
                if (p.isEmpty() || p.length > 3) return false
                if (p.length > 1 && p[0] == '0') return false
                for (ch in p) {
                    if (ch !in '0'..'9') return false
                }
                val v = p.toIntOrNull() ?: return false
                if (v !in 0..255) return false
                octets[i] = v
            }
            val a = octets[0]
            val b = octets[1]
            if (a == 0 || a == 10 || a == 127) return false
            if (a == 100 && b in 64..127) return false // CGNAT 100.64.0.0/10
            if (a == 169 && b == 254) return false // Link-local
            if (a == 172 && b in 16..31) return false // RFC1918
            if (a == 192 && b == 168) return false // RFC1918
            if (a == 198 && (b == 18 || b == 19)) return false // Benchmark / Fake-IP
            if (a >= 224) return false // Multicast & Reserved
            return true
        }

        fun resolvePublicIpv4List(host: String): List<String> {
            return try {
                InetAddress.getAllByName(host)
                    .filterIsInstance<Inet4Address>()
                    .mapNotNull { it.hostAddress }
                    .filter { isAllowedPublicIpv4(it) }
                    .distinct()
            } catch (_: Exception) {
                emptyList()
            }
        }

        /**
         * Full end-to-end HTTPS probe: TCP connect -> TLS handshake with SNI + hostname verification ->
         * HTTP/1.1 GET /healthz -> verify 200 OK & `"panos"` marker.
         */
        fun probeHttpsEndpoint(ip: String, host: String, path: String, timeoutMs: Int): Long? {
            val startNs = System.nanoTime()
            val response = executeHttpsGet(ip, host, path, timeoutMs, maxBodyBytes = 1024) ?: return null
            if (response.statusCode != 200) return null
            if (!response.body.contains("panos", ignoreCase = true)) return null
            return ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
        }

        fun fetchTextViaEdgeIp(ip: String, host: String, path: String, timeoutMs: Int): String? {
            val response = executeHttpsGet(ip, host, path, timeoutMs, maxBodyBytes = 4096) ?: return null
            return if (response.statusCode == 200) response.body else null
        }

        private data class SimpleHttpResponse(val statusCode: Int, val body: String)

        private fun executeHttpsGet(
            ip: String,
            host: String,
            path: String,
            timeoutMs: Int,
            maxBodyBytes: Int,
        ): SimpleHttpResponse? {
            var rawSocket: Socket? = null
            var sslSocket: SSLSocket? = null
            return try {
                rawSocket = Socket()
                rawSocket.tcpNoDelay = true
                rawSocket.connect(InetSocketAddress(ip, 443), timeoutMs)
                rawSocket.soTimeout = timeoutMs

                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                sslSocket = factory.createSocket(rawSocket, host, 443, true) as SSLSocket
                val params = sslSocket.sslParameters
                params.serverNames = listOf(SNIHostName(host))
                sslSocket.sslParameters = params
                sslSocket.soTimeout = timeoutMs
                sslSocket.startHandshake()

                val verifier = HttpsURLConnection.getDefaultHostnameVerifier()
                if (!verifier.verify(host, sslSocket.session)) {
                    return null
                }

                val req = buildString {
                    append("GET ").append(path).append(" HTTP/1.1\r\n")
                    append("Host: ").append(host).append("\r\n")
                    append("User-Agent: PanosAndroid/Probe\r\n")
                    append("Accept: */*\r\n")
                    append("Connection: close\r\n\r\n")
                }
                sslSocket.outputStream.write(req.toByteArray(Charsets.US_ASCII))
                sslSocket.outputStream.flush()

                val input = BufferedInputStream(sslSocket.inputStream, 4096)
                val buf = ByteArray(maxBodyBytes + 2048)
                var total = 0
                var headerEnd = -1
                var expectedContentLength = -1
                var headerText = ""
                while (total < buf.size) {
                    val n = input.read(buf, total, buf.size - total)
                    if (n <= 0) break
                    total += n
                    if (headerEnd < 0) {
                        headerEnd = findHeaderEnd(buf, total)
                        if (headerEnd > 0) {
                            headerText = String(buf, 0, headerEnd - 4, Charsets.US_ASCII)
                            expectedContentLength = parseContentLength(headerText)
                        }
                    }
                    if (headerEnd > 0 && expectedContentLength >= 0 && total - headerEnd >= expectedContentLength) {
                        break
                    }
                }
                if (total <= 0) return null
                val headerPart = if (headerEnd > 0) headerText else String(buf, 0, total, Charsets.US_ASCII)
                val firstLine = headerPart.lineSequence().firstOrNull().orEmpty()
                val tokens = firstLine.split(' ')
                val code = tokens.getOrNull(1)?.toIntOrNull() ?: return null
                val rawBodyBytes = if (headerEnd > 0 && total > headerEnd) {
                    val avail = total - headerEnd
                    val bodyLen = if (expectedContentLength >= 0) minOf(avail, expectedContentLength) else avail
                    buf.copyOfRange(headerEnd, headerEnd + bodyLen)
                } else {
                    ByteArray(0)
                }
                val bodyBytes = if (isChunkedTransferEncoding(headerPart)) {
                    decodeChunkedBytes(rawBodyBytes)
                } else {
                    rawBodyBytes
                }
                SimpleHttpResponse(statusCode = code, body = String(bodyBytes, Charsets.UTF_8))
            } catch (_: Exception) {
                null
            } finally {
                try {
                    sslSocket?.close()
                } catch (_: Exception) {
                }
                try {
                    rawSocket?.close()
                } catch (_: Exception) {
                }
            }
        }

        private fun findHeaderEnd(buf: ByteArray, length: Int): Int {
            for (i in 3 until length) {
                if (buf[i - 3] == '\r'.code.toByte() &&
                    buf[i - 2] == '\n'.code.toByte() &&
                    buf[i - 1] == '\r'.code.toByte() &&
                    buf[i] == '\n'.code.toByte()
                ) {
                    return i + 1
                }
            }
            return -1
        }

        private fun parseContentLength(headerPart: String): Int {
            for (line in headerPart.lineSequence()) {
                val idx = line.indexOf(':')
                if (idx <= 0) continue
                if (line.substring(0, idx).trim().equals("Content-Length", ignoreCase = true)) {
                    return line.substring(idx + 1).trim().toIntOrNull() ?: -1
                }
            }
            return -1
        }

        private fun isChunkedTransferEncoding(headerPart: String): Boolean {
            for (line in headerPart.lineSequence()) {
                val idx = line.indexOf(':')
                if (idx <= 0) continue
                if (line.substring(0, idx).trim().equals("Transfer-Encoding", ignoreCase = true)) {
                    return line.substring(idx + 1).contains("chunked", ignoreCase = true)
                }
            }
            return false
        }

        /**
         * Decodes HTTP/1.1 Transfer-Encoding: chunked payloads on raw bytes so multi-byte
         * UTF-8 responses (such as Chinese release notes in latest.json) stay intact.
         */
        internal fun decodeChunkedBytes(raw: ByteArray): ByteArray {
            val out = java.io.ByteArrayOutputStream(raw.size)
            var pos = 0
            while (pos < raw.size) {
                var crlf = -1
                var i = pos
                while (i + 1 < raw.size) {
                    if (raw[i] == '\r'.code.toByte() && raw[i + 1] == '\n'.code.toByte()) {
                        crlf = i
                        break
                    }
                    i++
                }
                if (crlf < 0) return raw
                val sizeToken = String(raw, pos, crlf - pos, Charsets.US_ASCII)
                    .substringBefore(';')
                    .trim()
                val chunkSize = sizeToken.toIntOrNull(16) ?: return raw
                pos = crlf + 2
                if (chunkSize == 0) {
                    return out.toByteArray()
                }
                if (chunkSize < 0 || pos + chunkSize > raw.size) return raw
                out.write(raw, pos, chunkSize)
                pos += chunkSize
                if (pos + 1 < raw.size && raw[pos] == '\r'.code.toByte() && raw[pos + 1] == '\n'.code.toByte()) {
                    pos += 2
                }
            }
            return if (out.size() > 0) out.toByteArray() else raw
        }
    }
}
