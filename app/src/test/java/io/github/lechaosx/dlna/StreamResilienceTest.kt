package io.github.lechaosx.dlna

import com.sun.net.httpserver.HttpServer
import io.github.lechaosx.dlna.PlaybackLog.Event
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class StreamResilienceTest {
    private val host = InetAddress.getByName("127.0.0.1")
    private val client = OkHttpClient()

    @Test fun keepsStreamingWhenControlRequestsFailButMediaStillFlows() = runTest {
        val server = HttpServer.create(InetSocketAddress(host, 0), 0)
        val endpoint = "http://127.0.0.1:${server.address.port}/transport".toHttpUrl()
        val transport = DlnaRenderer.Service("urn:schemas-upnp-org:service:AVTransport:1", endpoint)
        val renderer = DlnaRenderer("Display", "1", host, client, transport)
        var polls = 0
        server.createContext("/transport") { exchange ->
            val poll = exchange.requestHeaders.getFirst("SOAPAction").contains("#GetTransportInfo")
            if (poll) polls++
            val state = if (polls >= 6) "ERROR_OCCURRED" else "PLAYING"
            val body = "<Envelope><CurrentTransportState>$state</CurrentTransportState></Envelope>".toByteArray()
            exchange.sendResponseHeaders(if (polls in 2..4) 503 else 200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val states = mutableListOf<String>()
            val events = mutableListOf<Event>()
            assertFalse(renderer.monitor(hasRecentProgress = { true }, onEvent = { event, _ -> events += event }) {
                states += it.state
            })
            assertEquals(listOf(Event.CONTROL_FAILED, Event.CONTROL_RECOVERED, Event.DEVICE_ERROR), events)
            assertEquals(listOf("PLAYING", "PLAYING"), states)
            polls = 0
            val stopped = runCatching { renderer.monitor(hasRecentProgress = { false }) {} }
            assertTrue(stopped.exceptionOrNull() is IOException)
            assertEquals(4, polls)
        } finally {
            server.stop(0)
        }
    }

    @Test fun countsOnlyRecentPositiveVideoReadsAsProgress() {
        val source = testVideoClient("clip".toByteArray())
        StreamProxy(host, host, source, "http://localhost/clip.mp4").use { proxy ->
            assertFalse(proxy.hasRecentProgress())
            assertEquals("clip", URL(proxy.url).readText())
            assertTrue(proxy.hasRecentProgress())
            val probe = URL(proxy.url).openConnection() as HttpURLConnection
            probe.setRequestProperty("Range", "bytes=4-")
            assertEquals(416, probe.responseCode)
            probe.disconnect()
            assertTrue(proxy.hasRecentProgress())
            assertFalse(proxy.hasRecentProgress(System.nanoTime() + TimeUnit.MINUTES.toNanos(1)))
        }
    }

    @Test fun resumesFromExactByteAfterUpstreamConnectionReset() {
        ServerSocket(0, 1, host).use { server ->
            server.soTimeout = 3000
            val source = "http://127.0.0.1:${server.localPort}/clip.mp4"
            StreamProxy(host, host, client, source, title = "Clip").use { proxy ->
                val received = CompletableFuture<String>()
                val tv = CompletableFuture.supplyAsync {
                    URL(proxy.url).openStream().use { input ->
                        received.complete(String(input.readNBytes(2)))
                        input.bufferedReader().readText()
                    }
                }
                server.accept().use { socket ->
                    socket.soTimeout = 3000
                    val request = socket.getInputStream().bufferedReader()
                    while (!request.readLine().isNullOrEmpty()) {}
                    socket.getOutputStream().write(
                        "HTTP/1.1 200 OK\r\nAccept-Ranges: bytes\r\nContent-Length: 4\r\n\r\ncl".toByteArray())
                    assertEquals("cl", received.get(3, TimeUnit.SECONDS))
                    socket.setSoLinger(true, 0)
                }
                server.accept().use { socket ->
                    socket.soTimeout = 3000
                    val headers = socket.getInputStream().bufferedReader().lineSequence().takeWhile { it.isNotEmpty() }.toList()
                    assertTrue(headers.contains("Range: bytes=2-3"))
                    socket.getOutputStream().write(
                        "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 2-3/4\r\nContent-Length: 2\r\n\r\nip".toByteArray())
                }
                assertEquals("ip", tv.get(3, TimeUnit.SECONDS))
            }
        }
    }
}
