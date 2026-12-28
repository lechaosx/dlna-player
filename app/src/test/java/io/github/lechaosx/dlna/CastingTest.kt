package io.github.lechaosx.dlna

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import okhttp3.OkHttpClient
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class CastingTest {
    private val host = InetAddress.getByName("127.0.0.1")
    private val server = HttpServer.create(InetSocketAddress(host, 0), 0).apply { start() }
    private val base = "http://127.0.0.1:${server.address.port}"
    private val client = OkHttpClient()

    @After fun shutdown() = server.stop(0)

    @Test fun forwardsRangesAndMetadataOnlyToTheCurrentSession() {
        server.createContext("/video.mkv") { exchange ->
            exchange.responseHeaders.add("Content-Type", "video/x-matroska")
            exchange.responseHeaders.add("Accept-Ranges", "bytes")
            when {
                exchange.requestMethod == "HEAD" -> {
                    exchange.responseHeaders.add("Content-Length", "6")
                    exchange.sendResponseHeaders(200, -1)
                }
                exchange.requestHeaders.getFirst("Range") == "bytes=3-" -> {
                    exchange.responseHeaders.add("Content-Range", "bytes 3-5/6")
                    exchange.sendResponseHeaders(206, 3)
                    exchange.responseBody.write("def".toByteArray())
                }
                exchange.requestHeaders.containsKey("Range") -> {
                    exchange.responseHeaders.add("Content-Range", "bytes */6")
                    exchange.sendResponseHeaders(416, -1)
                }
                else -> {
                    exchange.sendResponseHeaders(200, 6)
                    exchange.responseBody.write("abcdef".toByteArray())
                }
            }
            exchange.close()
        }
        StreamProxy(host, host, client, "$base/video.mkv").use { proxy ->
            val url = URL(proxy.url)
            assertEquals("abcdef", url.readText())
            val head = url.openConnection() as java.net.HttpURLConnection
            head.requestMethod = "HEAD"
            assertEquals(6L, head.contentLengthLong)
            assertEquals("video/x-matroska", head.contentType)
            val partial = url.openConnection() as java.net.HttpURLConnection
            partial.setRequestProperty("Range", "bytes=3-")
            assertEquals(206, partial.responseCode)
            assertEquals("bytes", partial.getHeaderField("Accept-Ranges"))
            assertEquals("bytes 3-5/6", partial.getHeaderField("Content-Range"))
            assertEquals("def", partial.inputStream.bufferedReader().use { it.readText() })
            val invalid = url.openConnection() as java.net.HttpURLConnection
            invalid.setRequestProperty("Range", "bytes=8-")
            assertEquals(416, invalid.responseCode)
            assertEquals("bytes */6", invalid.getHeaderField("Content-Range"))
            val other = URL(url, "/other").openConnection() as java.net.HttpURLConnection
            assertEquals(404, other.responseCode)
        }
    }

    @Test fun identifiesExtensionlessStream() {
        server.createContext("/hash/0") { exchange ->
            exchange.responseHeaders.add("Content-Type", "video/x-matroska")
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        StreamProxy(host, host, client, "$base/hash/0", "video/*").use { proxy ->
            assertEquals("video/x-matroska", proxy.mime)
            assertTrue(proxy.url.endsWith(".mkv"))
        }
    }

    @Test fun allowsSlowStartupAndTransientPollFailures() = runTest {
        var polls = 0
        server.createContext("/transport") { exchange ->
            polls++
            val state = when (polls) {
                in 1..12 -> "TRANSITIONING"
                13, 15 -> "PLAYING"
                else -> "STOPPED"
            }
            val body = "<Envelope><CurrentTransportState>$state</CurrentTransportState></Envelope>".toByteArray()
            exchange.sendResponseHeaders(if (polls == 14) 503 else 200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        val tv = DlnaRenderer("LG", "lg", host, client, "urn:schemas-upnp-org:service:AVTransport:1",
            okhttp3.Request.Builder().url("$base/transport").build().url)
        var playing = false
        assertTrue(tv.monitor { playing = true })
        assertTrue(playing)
        assertTrue(polls >= 16)
    }

    @Test fun stopsAndRetriesOnlyWhenTheRendererRejectsTheTransition() {
        val actions = mutableListOf<String>()
        val faults = mutableListOf(701, null, 714, 701, 701)
        server.createContext("/transport") { exchange ->
            val action = exchange.requestHeaders.getFirst("SOAPAction").substringAfter('#').trim('"')
            actions += action
            val fault = if (action == "SetAVTransportURI") faults.removeAt(0) else null
            val body = if (fault == null) "<Envelope/>" else """
                <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><s:Fault><detail>
                  <UPnPError xmlns="urn:schemas-upnp-org:control-1-0"><errorCode>$fault</errorCode></UPnPError>
                </detail></s:Fault></s:Body></s:Envelope>
            """
            exchange.sendResponseHeaders(if (fault == null) 200 else 500, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        val tv = DlnaRenderer("LG", "lg", host, client, "urn:schemas-upnp-org:service:AVTransport:1",
            okhttp3.Request.Builder().url("$base/transport").build().url)
        tv.play("$base/video.mp4", "video/mp4")
        assertEquals(listOf("SetAVTransportURI", "Stop", "SetAVTransportURI", "Play"), actions)
        actions.clear()
        assertThrows(java.io.IOException::class.java) { tv.play("$base/video.mp4", "video/mp4") }
        assertEquals(listOf("SetAVTransportURI"), actions)
        actions.clear()
        assertThrows(java.io.IOException::class.java) { tv.play("$base/video.mp4", "video/mp4") }
        assertEquals(listOf("SetAVTransportURI", "Stop", "SetAVTransportURI"), actions)
    }

    @Test fun allowsLoadingMediaToExceedThePollingTimeout() {
        var paused = true
        server.createContext("/transport") { exchange ->
            Thread.sleep(200)
            val response = if (paused) "<Envelope><errorCode>701</errorCode></Envelope>" else "<Envelope/>"
            exchange.sendResponseHeaders(if (paused) 500 else 200, response.length.toLong())
            paused = false
            exchange.responseBody.use { it.write(response.toByteArray()) }
        }
        val shortTimeout = client.newBuilder().callTimeout(100, java.util.concurrent.TimeUnit.MILLISECONDS).build()
        val tv = DlnaRenderer("LG", "lg", host, shortTimeout, "urn:schemas-upnp-org:service:AVTransport:1",
            okhttp3.Request.Builder().url("$base/transport").build().url)
        tv.play("$base/video.mp4", "video/mp4")
        assertThrows(java.io.IOException::class.java) { tv.state() }
    }

    @Test fun discoversAndControlsRenderer() {
        server.createContext("/device.xml") { exchange ->
            val xml = """
                <root xmlns="urn:schemas-upnp-org:device-1-0"><device>
                  <UDN>uuid:123</UDN><friendlyName>LG TV</friendlyName>
                  <serviceList><service>
                    <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                    <controlURL>transport</controlURL>
                  </service></serviceList>
                </device></root>
            """.trimIndent().toByteArray()
            exchange.sendResponseHeaders(200, xml.size.toLong())
            exchange.responseBody.use { it.write(xml) }
        }
        val actions = mutableListOf<String>()
        val requests = mutableListOf<String>()
        server.createContext("/transport") { exchange ->
            actions += exchange.requestHeaders.getFirst("SOAPAction").substringAfter('#').trim('"')
            requests += exchange.requestBody.bufferedReader().readText()
            val response = "<Envelope><Body><CurrentTransportState>PLAYING</CurrentTransportState></Body></Envelope>".toByteArray()
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        val reply = "HTTP/1.1 200 OK\r\nLoCaTion: $base/device.xml\r\n\r\n"
        val renderer = requireNotNull(rendererFrom(reply, host, client))
        assertEquals("LG TV", renderer.name)
        assertEquals("uuid:123", renderer.id)
        renderer.play("$base/video.mp4", "video/mp4")
        assertEquals("PLAYING", renderer.state())
        renderer.stop()
        assertEquals(listOf("SetAVTransportURI", "Play", "GetTransportInfo", "Stop"), actions)
        assertTrue(requests.first().contains("<CurrentURI>$base/video.mp4</CurrentURI>"))
        assertTrue(requests.first().contains("http-get:*:video/mp4:*"))
        assertTrue(requests.first().contains("&lt;dc:title&gt;Video&lt;/dc:title&gt;"))
    }
}
