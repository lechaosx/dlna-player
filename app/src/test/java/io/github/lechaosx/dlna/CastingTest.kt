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
