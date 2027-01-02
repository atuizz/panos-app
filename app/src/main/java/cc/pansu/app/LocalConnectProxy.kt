package cc.pansu.app

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

/**
 * Minimal loopback-only HTTP CONNECT transparent tunnel for WebView `ProxyController`.
 *
 * - Strictly binds to 127.0.0.1 on an ephemeral port (unreachable from external networks).
 * - Only allows `CONNECT <host>:443` (or configured test port); preserves end-to-end TLS
 *   certificate verification inside Chromium WebView without MITM or POST body loss.
 * - For `pansu.cc` / `www.pansu.cc`, performs Happy-Eyeballs staggered racing across healthy
 *   candidate edge IPs from [EdgeNodePool], automatically failing over on timeout or reset.
 * - For any other external HTTPS host (on older WebViews without reverse bypass), resolves DNS
 *   with strict anti-SSRF filtering and forwards transparently.
 */
class LocalConnectProxy(
    private val pool: EdgeNodePool,
    private val allowedPort: Int = 443,
    private val dialConnectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val raceStaggerMs: Long = DEFAULT_RACE_STAGGER_MS,
    private val targetHosts: Set<String> = EdgeNodePool.TARGET_HOSTS,
    private val dialer: (String, Int, Int) -> Socket = { ip, port, timeoutMs -> defaultDial(ip, port, timeoutMs) },
    private val externalResolver: (String) -> List<String> = { host -> EdgeNodePool.resolvePublicIpv4List(host) },
) : Closeable {

    private val running = AtomicBoolean(false)
    private val lastActiveTargetIp = AtomicReference<String?>(null)
    private val executor: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "panos-proxy-worker").apply { isDaemon = true }
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    val port: Int
        get() = serverSocket?.localPort ?: -1

    val bindHost: String
        get() = serverSocket?.inetAddress?.hostAddress.orEmpty()

    val isRunning: Boolean
        get() = running.get() && port > 0 && serverSocket?.isClosed == false

    val activeTargetIp: String?
        get() = lastActiveTargetIp.get()

    fun start(): Int {
        if (isRunning) return port
        // Explicitly bind IPv4 127.0.0.1: on Android AOSP libcore, InetAddress.getLoopbackAddress()
        // returns IPv6 ::1 which rejects WebView ProxyController connections to 127.0.0.1.
        val ss = ServerSocket(0, 64, IPV4_LOOPBACK)
        check(ss.inetAddress is Inet4Address) {
            "Expected IPv4 loopback bind, got ${ss.inetAddress}"
        }
        serverSocket = ss
        running.set(true)
        executor.execute { acceptLoop(ss) }
        return ss.localPort
    }

    /**
     * Active loopback self-check proving 127.0.0.1:<port> actually accepts IPv4 TCP connections
     * and responds before WebView ProxyController is pointed at it.
     */
    fun verifyLoopbackReachable(timeoutMs: Int = 800): Boolean {
        val listenPort = port
        if (!running.get() || listenPort <= 0) return false
        var sock: Socket? = null
        return try {
            sock = Socket()
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress(IPV4_LOOPBACK, listenPort), timeoutMs)
            sock.soTimeout = timeoutMs
            val out = sock.getOutputStream()
            out.write("PING / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()
            val statusLine = readConnectHeaderBlock(sock.getInputStream())
            statusLine?.startsWith("HTTP/1.1 405") == true
        } catch (_: Exception) {
            false
        } finally {
            closeQuietly(sock)
        }
    }

    /**
     * Called when WebView reports a main-frame error (e.g. TLS reset after TCP connect).
     * Cools down the last dialed target IP so the next retry immediately picks a fresh node.
     */
    fun reportMainFrameError() {
        val ip = lastActiveTargetIp.getAndSet(null)
        if (!ip.isNullOrBlank()) {
            pool.markFailure(ip)
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        executor.shutdownNow()
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get() && !ss.isClosed) {
            val client = try {
                ss.accept()
            } catch (_: Exception) {
                break
            }
            executor.execute { handleClient(client) }
        }
    }

    private fun handleClient(client: Socket) {
        var upstream: Socket? = null
        try {
            client.tcpNoDelay = true
            client.soTimeout = HEADER_READ_TIMEOUT_MS
            val requestLine = readConnectHeaderBlock(client.getInputStream())
            if (requestLine == null) {
                writeHttpError(client.getOutputStream(), "400 Bad Request")
                return
            }

            val parsed = parseConnectRequestLine(requestLine)
            if (parsed == null) {
                val method = requestLine.substringBefore(' ').uppercase(Locale.ROOT)
                if (method != "CONNECT") {
                    writeHttpError(client.getOutputStream(), "405 Method Not Allowed")
                } else {
                    writeHttpError(client.getOutputStream(), "400 Bad Request")
                }
                return
            }

            val (host, targetPort) = parsed
            if (targetPort != allowedPort) {
                writeHttpError(client.getOutputStream(), "403 Forbidden")
                return
            }

            val dialed = if (host in targetHosts) {
                dialTargetWithRace(targetPort)
            } else {
                dialExternalSafe(host, targetPort)
            }
            if (dialed == null) {
                writeHttpError(client.getOutputStream(), "502 Bad Gateway")
                return
            }

            upstream = dialed.socket
            upstream.tcpNoDelay = true
            client.soTimeout = 0
            upstream.soTimeout = 0

            val out = client.getOutputStream()
            out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()

            relayBidirectional(client, upstream)
        } catch (_: Exception) {
            // Connection closed or reset cleanly by peer.
        } finally {
            closeQuietly(upstream)
            closeQuietly(client)
        }
    }

    private data class DialResult(val ip: String, val socket: Socket)

    private fun dialTargetWithRace(targetPort: Int): DialResult? {
        val candidates = pool.orderedCandidates(limit = 4)
        if (candidates.isEmpty()) return null

        // Race first two diverse candidates using staggered Happy Eyeballs.
        val primary = candidates[0]
        if (candidates.size == 1) {
            return tryDialSingleTarget(primary, targetPort)?.also { lastActiveTargetIp.set(it.ip) }
        }
        val secondary = candidates[1]
        val raced = racePair(primary, secondary, targetPort)
        if (raced != null) {
            lastActiveTargetIp.set(raced.ip)
            return raced
        }

        // Sequential fallback across remaining candidates.
        for (i in 2 until candidates.size) {
            val res = tryDialSingleTarget(candidates[i], targetPort)
            if (res != null) {
                lastActiveTargetIp.set(res.ip)
                return res
            }
        }
        return null
    }

    private fun racePair(firstIp: String, secondIp: String, targetPort: Int): DialResult? {
        val firstStart = System.nanoTime()
        val f1: Future<DialResult?> = executor.submit(Callable { tryDialSingleTarget(firstIp, targetPort) })
        // Give the primary candidate a short head start before launching the second candidate.
        try {
            val early = f1.get(raceStaggerMs, TimeUnit.MILLISECONDS)
            if (early != null) {
                return early
            }
            // Primary failed fast: dial secondary directly without waiting.
            return tryDialSingleTarget(secondIp, targetPort)
        } catch (_: java.util.concurrent.TimeoutException) {
            // Primary still handshaking: start secondary in parallel and take whichever connects first.
        } catch (_: Exception) {
            return tryDialSingleTarget(secondIp, targetPort)
        }

        val winner = AtomicReference<DialResult?>(null)
        val abandoned = AtomicBoolean(false)
        val raceLock = ReentrantLock()
        val doneCond = raceLock.newCondition()
        val f2: Future<DialResult?> = executor.submit(Callable { tryDialSingleTarget(secondIp, targetPort) })

        fun signalDone() {
            raceLock.lock()
            try {
                doneCond.signalAll()
            } finally {
                raceLock.unlock()
            }
        }

        fun watch(f: Future<DialResult?>) {
            executor.execute {
                val res = try {
                    f.get()
                } catch (_: Exception) {
                    null
                }
                if (res != null) {
                    if (abandoned.get() || !winner.compareAndSet(null, res)) {
                        closeQuietly(res.socket)
                    } else {
                        signalDone()
                    }
                } else {
                    signalDone()
                }
            }
        }
        watch(f1)
        watch(f2)

        val deadlineMs = System.currentTimeMillis() + dialConnectTimeoutMs + 250L
        raceLock.lock()
        try {
            while (winner.get() == null && (!f1.isDone || !f2.isDone)) {
                val waitMs = deadlineMs - System.currentTimeMillis()
                if (waitMs <= 0L) break
                try {
                    doneCond.await(waitMs, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            if (winner.get() == null) {
                abandoned.set(true)
            }
        } finally {
            raceLock.unlock()
        }

        val won = winner.get()
        if (won == null) {
            f1.cancel(true)
            f2.cancel(true)
        } else {
            val elapsedMs = ((System.nanoTime() - firstStart) / 1_000_000L).coerceAtLeast(1L)
            pool.markSuccess(won.ip, elapsedMs)
        }
        return won
    }

    private fun tryDialSingleTarget(ip: String, targetPort: Int): DialResult? {
        return try {
            val startNs = System.nanoTime()
            val sock = dialer(ip, targetPort, dialConnectTimeoutMs)
            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            pool.markSuccess(ip, elapsedMs)
            DialResult(ip = ip, socket = sock)
        } catch (_: Exception) {
            pool.markFailure(ip)
            null
        }
    }

    private fun dialExternalSafe(host: String, targetPort: Int): DialResult? {
        val ips = try {
            externalResolver(host).filter { EdgeNodePool.isAllowedPublicIpv4(it) }
        } catch (_: Exception) {
            emptyList()
        }
        for (ip in ips.take(2)) {
            try {
                val sock = dialer(ip, targetPort, dialConnectTimeoutMs)
                return DialResult(ip = ip, socket = sock)
            } catch (_: Exception) {
                // Try next external A record.
            }
        }
        return null
    }

    private fun relayBidirectional(client: Socket, upstream: Socket) {
        val upToClient = executor.submit {
            pump(upstream.getInputStream(), client.getOutputStream(), client)
        }
        try {
            pump(client.getInputStream(), upstream.getOutputStream(), upstream)
        } finally {
            try {
                upToClient.get(1500, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                upToClient.cancel(true)
            }
        }
    }

    private fun pump(input: InputStream, output: OutputStream, destSocket: Socket) {
        val buf = ByteArray(16 * 1024)
        try {
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                output.write(buf, 0, n)
                output.flush()
            }
        } catch (_: Exception) {
            // Peer closed or reset.
        } finally {
            try {
                destSocket.shutdownOutput()
            } catch (_: Exception) {
            }
        }
    }

    private fun writeHttpError(out: OutputStream, status: String) {
        try {
            out.write("HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()
        } catch (_: Exception) {
        }
    }

    private fun closeQuietly(sock: Socket?) {
        if (sock == null) return
        try {
            sock.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val HEADER_READ_TIMEOUT_MS = 5000
        private const val MAX_HEADER_BYTES = 8192
        private const val DEFAULT_CONNECT_TIMEOUT_MS = 3000
        private const val DEFAULT_RACE_STAGGER_MS = 220L

        // Guaranteed IPv4 127.0.0.1 without DNS lookup (avoids Android's IPv6 ::1 loopback default).
        val IPV4_LOOPBACK: InetAddress = InetAddress.getByAddress("127.0.0.1", byteArrayOf(127, 0, 0, 1))

        fun defaultDial(ip: String, port: Int, timeoutMs: Int): Socket {
            val socket = Socket()
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(ip, port), timeoutMs)
            return socket
        }

        internal fun readConnectHeaderBlock(input: InputStream): String? {
            val buf = ByteArray(MAX_HEADER_BYTES)
            var len = 0
            while (len < buf.size) {
                val b = input.read()
                if (b == -1) return null
                buf[len++] = b.toByte()
                if (len >= 4 &&
                    buf[len - 4] == '\r'.code.toByte() &&
                    buf[len - 3] == '\n'.code.toByte() &&
                    buf[len - 2] == '\r'.code.toByte() &&
                    buf[len - 1] == '\n'.code.toByte()
                ) {
                    val headerText = String(buf, 0, len, Charsets.US_ASCII)
                    return headerText.substringBefore("\r\n")
                }
            }
            return null
        }

        internal fun parseConnectRequestLine(line: String): Pair<String, Int>? {
            val parts = line.trim().split(' ')
            if (parts.size < 3) return null
            if (!parts[0].equals("CONNECT", ignoreCase = true)) return null
            val authority = parts[1].trim()
            if (authority.isEmpty() || authority.startsWith("[")) return null
            val colonIdx = authority.lastIndexOf(':')
            if (colonIdx <= 0 || colonIdx == authority.lastIndex) return null
            val host = authority.substring(0, colonIdx).lowercase(Locale.ROOT)
            val port = authority.substring(colonIdx + 1).toIntOrNull() ?: return null
            if (port !in 1..65535) return null
            // Reject raw IPv4 literals on CONNECT target so only named domains pass through.
            if (host.all { it in '0'..'9' || it == '.' }) return null
            return host to port
        }
    }
}
