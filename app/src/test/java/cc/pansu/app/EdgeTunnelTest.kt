package cc.pansu.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong

class EdgeTunnelTest {

    @Test
    fun publicIpv4FilterBlocksPrivateAndMalformedAddresses() {
        val allowed = listOf("172.64.152.5", "104.18.41.169", "1.1.1.1", "8.8.8.8", "172.32.0.1")
        for (ip in allowed) {
            assertTrue("Expected $ip to be allowed", EdgeNodePool.isAllowedPublicIpv4(ip))
        }

        val blocked = listOf(
            "",
            "127.0.0.1",
            "10.0.0.1",
            "172.16.0.1",
            "172.31.255.255",
            "192.168.1.1",
            "169.254.169.254",
            "100.64.0.1",
            "198.18.0.234",
            "0.0.0.0",
            "224.0.0.1",
            "255.255.255.255",
            "01.2.3.4",
            "104.18.41.256",
            "pansu.cc",
            "::1",
        )
        for (ip in blocked) {
            assertFalse("Expected $ip to be blocked", EdgeNodePool.isAllowedPublicIpv4(ip))
        }
    }

    @Test
    fun parseRemoteNodeFeedIgnoresCommentsDuplicatesAndPrivateIps() {
        val raw = """
            # Remote edge nodes for PanOS
            172.64.152.5 # SIN/HKG
            127.0.0.1
            10.0.0.8
            104.18.41.169,CT
            172.64.152.5
            invalid-host
            104.17.211.91
        """.trimIndent()
        assertEquals(
            listOf("172.64.152.5", "104.18.41.169", "104.17.211.91"),
            EdgeNodePool.parseRemoteNodeFeed(raw),
        )
    }

    @Test
    fun poolRanksByRttDiversifiesPrefixesAndFailsOverOnCooldown() {
        val now = AtomicLong(1_000_000L)
        val rtts = mapOf(
            "172.64.152.5" to 65L,
            "172.64.145.202" to 70L, // same /16 as fastest
            "104.18.41.169" to 95L, // different /16
            "104.17.211.91" to null, // dead / 1034
        )
        val pool = EdgeNodePool(
            seedIps = listOf("172.64.152.5", "172.64.145.202", "104.18.41.169", "104.17.211.91"),
            cnameHosts = emptyList(),
            remoteFeedHost = "",
            clock = { now.get() },
            dnsResolver = { listOf("104.21.16.1") },
            prober = { ip, _, _, _ -> rtts[ip] },
        )
        try {
            pool.refreshBlocking(force = true)
            val ordered = pool.orderedCandidates(limit = 4)
            // First two must be diverse /16 prefixes: 172.64.152.5 (65ms) then 104.18.41.169 (95ms).
            assertEquals("172.64.152.5", ordered[0])
            assertEquals("104.18.41.169", ordered[1])

            // Failing the active primary immediately cools it down and promotes 104.18.41.169 / 172.64.145.202.
            pool.markFailure("172.64.152.5")
            val afterFail = pool.orderedCandidates(limit = 3)
            assertFalse("Cooled IP must not stay first", afterFail[0] == "172.64.152.5")
            assertTrue(afterFail.contains("172.64.145.202"))
            assertTrue(afterFail.contains("104.18.41.169"))

            // Failing every candidate must still return native DNS fallback (never empty).
            for (ip in listOf("172.64.145.202", "104.18.41.169", "104.17.211.91", "104.21.16.1")) {
                pool.markFailure(ip)
            }
            val failSafe = pool.orderedCandidates(limit = 3)
            assertTrue("Fail-safe fallback must never be empty", failSafe.isNotEmpty())
            assertEquals("104.21.16.1", failSafe[0])
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun seedWarmIpPromotesCachedHealthyNodeImmediately() {
        val pool = EdgeNodePool(
            seedIps = listOf("104.18.41.169", "104.17.211.91"),
            cnameHosts = emptyList(),
            remoteFeedHost = "",
            dnsResolver = { emptyList() },
            prober = { _, _, _, _ -> null },
        )
        try {
            pool.seedWarmIp("172.64.152.5", 45L)
            pool.seedWarmIp("127.0.0.1", 1L) // must be ignored (anti-SSRF)
            val ordered = pool.orderedCandidates(limit = 3)
            assertEquals("172.64.152.5", ordered[0])
            assertFalse(ordered.contains("127.0.0.1"))
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun parseConnectRequestLineValidatesHostPortAndRejectsRawIp() {
        assertEquals("pansu.cc" to 443, LocalConnectProxy.parseConnectRequestLine("CONNECT pansu.cc:443 HTTP/1.1"))
        assertEquals("www.pansu.cc" to 443, LocalConnectProxy.parseConnectRequestLine("CONNECT WWW.PANSU.CC:443 HTTP/1.1"))
        assertNull(LocalConnectProxy.parseConnectRequestLine("GET https://pansu.cc/ HTTP/1.1"))
        assertNull(LocalConnectProxy.parseConnectRequestLine("CONNECT 127.0.0.1:443 HTTP/1.1"))
        assertNull(LocalConnectProxy.parseConnectRequestLine("CONNECT pansu.cc:abc HTTP/1.1"))
    }

    @Test
    fun decodeChunkedBytesHandlesUtf8AndMultiChunkPayloads() {
        val part1 = "{\"version\":\"1.1.1\",\"notes\":\"修复线路"
        val part2 = "连接失败\"}"
        val b1 = part1.toByteArray(Charsets.UTF_8)
        val b2 = part2.toByteArray(Charsets.UTF_8)
        val wire = java.io.ByteArrayOutputStream().apply {
            write("${b1.size.toString(16)};ext=1\r\n".toByteArray(Charsets.US_ASCII))
            write(b1)
            write("\r\n".toByteArray(Charsets.US_ASCII))
            write("${b2.size.toString(16)}\r\n".toByteArray(Charsets.US_ASCII))
            write(b2)
            write("\r\n0\r\n\r\n".toByteArray(Charsets.US_ASCII))
        }.toByteArray()
        assertEquals(part1 + part2, String(EdgeNodePool.decodeChunkedBytes(wire), Charsets.UTF_8))

        val plain = "plain-not-chunked".toByteArray(Charsets.UTF_8)
        assertEquals("plain-not-chunked", String(EdgeNodePool.decodeChunkedBytes(plain), Charsets.UTF_8))
    }

    @Test
    fun localConnectProxyRacesFailedPrimaryToHealthySecondaryAndRelaysBytes() {
        assertTrue(LocalConnectProxy.IPV4_LOOPBACK is Inet4Address)
        assertEquals("127.0.0.1", LocalConnectProxy.IPV4_LOOPBACK.hostAddress)

        val echoServer = ServerSocket(0, 8, LocalConnectProxy.IPV4_LOOPBACK)
        val echoPort = echoServer.localPort
        val echoThread = Thread {
            try {
                val s = echoServer.accept()
                s.use { sock ->
                    val buf = ByteArray(128)
                    val n = sock.getInputStream().read(buf)
                    if (n > 0) {
                        sock.getOutputStream().write(buf, 0, n)
                        sock.getOutputStream().flush()
                    }
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val pool = EdgeNodePool(
            seedIps = listOf("172.64.152.5", "104.18.41.169"),
            cnameHosts = emptyList(),
            remoteFeedHost = "",
            dnsResolver = { emptyList() },
            prober = { _, _, _, _ -> null },
        )

        val proxy = LocalConnectProxy(
            pool = pool,
            allowedPort = 443,
            dialConnectTimeoutMs = 1000,
            raceStaggerMs = 60L,
            dialer = { ip, _, timeoutMs ->
                if (ip == "172.64.152.5") {
                    throw IOException("simulated dead edge node")
                }
                val s = Socket()
                s.connect(InetSocketAddress(LocalConnectProxy.IPV4_LOOPBACK, echoPort), timeoutMs)
                s
            },
        )

        try {
            val proxyPort = proxy.start()
            assertTrue(proxyPort > 0)
            // Regression guard: must strictly bind IPv4 127.0.0.1 (never Android's IPv6 ::1 default).
            assertEquals("127.0.0.1", proxy.bindHost)
            assertTrue("Loopback self-check must pass on 127.0.0.1", proxy.verifyLoopbackReachable())

            // 1. Non-443 port must be rejected with 403 Forbidden.
            Socket(LocalConnectProxy.IPV4_LOOPBACK, proxyPort).use { client ->
                client.soTimeout = 2000
                client.getOutputStream().write("CONNECT pansu.cc:80 HTTP/1.1\r\nHost: pansu.cc:80\r\n\r\n".toByteArray())
                client.getOutputStream().flush()
                val resp = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.US_ASCII)).readLine().orEmpty()
                assertTrue("Expected 403 Forbidden, got: $resp", resp.contains("403"))
            }

            // 2. Non-CONNECT method must be rejected with 405 Method Not Allowed.
            Socket(LocalConnectProxy.IPV4_LOOPBACK, proxyPort).use { client ->
                client.soTimeout = 2000
                client.getOutputStream().write("GET http://pansu.cc/ HTTP/1.1\r\nHost: pansu.cc\r\n\r\n".toByteArray())
                client.getOutputStream().flush()
                val resp = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.US_ASCII)).readLine().orEmpty()
                assertTrue("Expected 405 Method Not Allowed, got: $resp", resp.contains("405"))
            }

            // 3. Valid CONNECT pansu.cc:443 races past failed 172.64.152.5 onto healthy 104.18.41.169 and relays bytes.
            Socket(LocalConnectProxy.IPV4_LOOPBACK, proxyPort).use { client ->
                client.soTimeout = 3000
                val out = client.getOutputStream()
                val inp = client.getInputStream()
                out.write("CONNECT pansu.cc:443 HTTP/1.1\r\nHost: pansu.cc:443\r\n\r\n".toByteArray())
                out.flush()
                val statusLine = LocalConnectProxy.readConnectHeaderBlock(inp)
                assertNotNull(statusLine)
                assertTrue("Expected 200 Connection Established, got: $statusLine", statusLine!!.contains("200"))

                val payload = "PANOS-TUNNEL-OK"
                out.write(payload.toByteArray(Charsets.UTF_8))
                out.flush()
                val echoed = ByteArray(payload.length)
                var readTotal = 0
                while (readTotal < echoed.size) {
                    val n = inp.read(echoed, readTotal, echoed.size - readTotal)
                    if (n <= 0) break
                    readTotal += n
                }
                assertEquals(payload, String(echoed, 0, readTotal, Charsets.UTF_8))
                assertEquals("104.18.41.169", proxy.activeTargetIp)
            }
        } finally {
            proxy.close()
            pool.shutdown()
            echoServer.close()
            echoThread.join(1000)
        }
    }
}
