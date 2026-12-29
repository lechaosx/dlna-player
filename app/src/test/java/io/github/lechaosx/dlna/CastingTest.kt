package io.github.lechaosx.dlna

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import javax.xml.parsers.DocumentBuilderFactory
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

    @Test fun prefersEnabledHttpSubtitlesOverFirstAvailable() {
        val extras = mapOf(
            "subs" to arrayOf("file:///local.srt", "$base/en.srt", "$base/cs.srt"),
            "subs.enable" to arrayOf("$base/cs.srt"),
        )
        assertEquals(listOf("$base/cs.srt", "$base/en.srt"), subtitleTracks(extras::get))
        assertEquals(listOf("$base/en.srt"), subtitleTracks(mapOf("subtitleUrl" to "$base/en.srt")::get))
        assertTrue(subtitleTracks { null }.isEmpty())
    }

    @Test fun relaysSessionSubtitlesAndConvertsUtf8WebVtt() {
        val srt = "1\n00:00:01,000 --> 00:00:02,200\nČas\n\n2\n00:01:02,020 --> 00:01:03,000\nHello"
        val vtt = "WEBVTT\r\n\r\nid\r\n00:01.000 --> 00:02.200 line:0\r\nČas\r\n\r\n01:02.020 --> 00:01:03.000\r\nHello"
        for (text in listOf(srt, vtt)) {
            val path = if (text == srt) "/captions.srt" else "/captions.vtt"
            var fetched = false
            server.createContext(path) { exchange ->
                fetched = true
                val body = text.toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            StreamProxy(host, host, client, "$base/video.mp4", title = "Movie",
                subtitle = "$base$path?token=hidden").use { proxy ->
                assertFalse(fetched)
                val url = URL(requireNotNull(proxy.subtitleUrl))
                assertEquals(URL(proxy.url).path.substringBeforeLast('.') + ".srt", url.file)
                val head = url.openConnection() as java.net.HttpURLConnection
                head.requestMethod = "HEAD"
                assertEquals(srt.toByteArray().size, head.contentLength)
                assertEquals(srt, url.readText())
                val wrong = URL(url, "/other/video.srt").openConnection() as java.net.HttpURLConnection
                assertEquals(404, wrong.responseCode)
            }
        }
    }

    @Test fun badSubtitlesLeaveVideoPlayable() {
        server.createContext("/movie.mp4") { exchange ->
            exchange.sendResponseHeaders(200, 3)
            exchange.responseBody.use { it.write("abc".toByteArray()) }
        }
        StreamProxy(host, host, client, "$base/movie.mp4", title = "Movie", subtitle = "$base/missing").use {
            val missing = URL(requireNotNull(it.subtitleUrl)).openConnection() as java.net.HttpURLConnection
            assertEquals(404, missing.responseCode)
            assertEquals("abc", URL(it.url).readText())
        }
        StreamProxy(host, host, client, "$base/movie.mp4", title = "Movie", subtitle = "file:///test").use {
            assertNull(it.subtitleUrl)
        }
    }


    @Test fun stoppingWhileBufferingClosesTheUpstreamSocket() {
        java.net.ServerSocket(0, 1, host).use { origin ->
            origin.soTimeout = 3000
            val source = "http://127.0.0.1:${origin.localPort}/clip.mp4"
            val proxy = StreamProxy(host, host, client, source, title = "Clip")
            val tv = java.util.concurrent.CompletableFuture.supplyAsync {
                URL(proxy.url).openStream().use { it.read() }
            }
            origin.accept().use { socket ->
                socket.soTimeout = 3000
                val input = socket.getInputStream().bufferedReader()
                while (!input.readLine().isNullOrEmpty()) {}
                socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\na".toByteArray())
                assertEquals('a'.code, tv.get(3, java.util.concurrent.TimeUnit.SECONDS))
                proxy.close()
                assertEquals(-1, input.read())
            }
        }
    }

    @Test fun resumesInterruptedRangeWithoutRepeatingBytesOrExtendingTheRequestedEnd() {
        val ranges = mutableListOf<String>()
        server.createContext("/clip.mp4") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            ranges += range
            val start = range.substringAfter('=').substringBefore('-').toInt()
            exchange.responseHeaders.add("Content-Range", "bytes $start-4/6")
            exchange.sendResponseHeaders(206, 5L - start)
            exchange.responseBody.write("abcde".substring(start, if (start == 1) 3 else start + 1).toByteArray())
            exchange.responseBody.flush()
            if (start == 1) Thread.sleep(400)
            exchange.close()
        }
        val short = client.newBuilder().readTimeout(300, java.util.concurrent.TimeUnit.MILLISECONDS).build()
        StreamProxy(host, host, short, "$base/clip.mp4", title = "Clip").use { proxy ->
            val connection = URL(proxy.url).openConnection()
            connection.setRequestProperty("Range", "bytes=1-4")
            assertEquals("bcde", connection.inputStream.bufferedReader().use { it.readText() })
        }
        assertEquals(listOf("bytes=1-4", "bytes=3-4", "bytes=4-4"), ranges)
    }

    @Test fun rejectsMismatchedRangeAfterPrematureEnd() {
        var requests = 0
        server.createContext("/clip.mp4") { exchange ->
            requests++
            exchange.responseHeaders.add("Accept-Ranges", "bytes")
            if (requests > 1) exchange.responseHeaders.add("Content-Range", "bytes 0-3/4")
            exchange.sendResponseHeaders(if (requests == 1) 200 else 206, 4)
            exchange.responseBody.write((if (requests == 1) "ab" else "abcd").toByteArray())
            exchange.responseBody.flush()
            exchange.close()
        }
        StreamProxy(host, host, client, "$base/clip.mp4", title = "Clip").use { proxy ->
            assertEquals("ab", URL(proxy.url).readText())
        }
        assertEquals(2, requests)
    }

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
                    exchange.responseHeaders.remove("Accept-Ranges")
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
            assertEquals("Streaming", head.getHeaderField("transferMode.dlna.org"))
            assertEquals("DLNA.ORG_TLAG=*", head.getHeaderField("realTimeInfo.dlna.org"))
            assertTrue(head.getHeaderField("contentFeatures.dlna.org").orEmpty().startsWith("DLNA.ORG_OP=01;"))
            val partial = url.openConnection() as java.net.HttpURLConnection
            partial.setRequestProperty("Range", "bytes=3-")
            assertEquals(206, partial.responseCode)
            assertEquals(head.getHeaderField("contentFeatures.dlna.org"), partial.getHeaderField("contentFeatures.dlna.org"))
            assertEquals("bytes", partial.getHeaderField("Accept-Ranges"))
            assertEquals("bytes 3-5/6", partial.getHeaderField("Content-Range"))
            assertEquals("def", partial.inputStream.bufferedReader().use { it.readText() })
            val invalid = url.openConnection() as java.net.HttpURLConnection
            invalid.setRequestProperty("Range", "bytes=8-")
            assertEquals(416, invalid.responseCode)
            assertNull(invalid.getHeaderField("contentFeatures.dlna.org"))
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
            assertEquals("Video", proxy.title)
            assertNull(URL(proxy.url).openConnection().getHeaderField("contentFeatures.dlna.org"))
        }
    }

    @Test fun usesCallerTitleBeforeProbingAndPrefersUtf8DispositionToUrl() {
        val requests = mutableListOf<String>()
        server.createContext("/trailer.mp4") { exchange ->
            requests += exchange.requestMethod
            exchange.responseHeaders.add("Content-Disposition",
                "attachment; filename=trailer.mp4; filename*=UTF-8''%C4%8Cas%20A+B.mp4")
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        val source = "$base/trailer.mp4"
        StreamProxy(host, host, client, source, title = "A & B").use {
            assertEquals("A & B", it.title)
        }
        assertTrue(requests.isEmpty())
        StreamProxy(host, host, client, source).use { assertEquals("Čas A+B", it.title) }
        assertEquals(listOf("HEAD"), requests)
    }

    @Test fun readsFilenameAndTypeTogetherAndFallsBackToReadableUrl() {
        var probes = 0
        server.createContext("/movie") { exchange ->
            probes++
            exchange.responseHeaders.add("Content-Disposition", """inline; filename="One; Two.mkv"""")
            exchange.responseHeaders.add("Content-Type", "video/x-matroska")
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        StreamProxy(host, host, client, "$base/movie").use {
            assertEquals("One; Two", it.title)
            assertEquals("video/x-matroska", it.mime)
        }
        assertEquals(1, probes)
        StreamProxy(host, host, client, "$base/A%20Movie.mp4?token=hidden").use {
            assertEquals("A Movie", it.title)
        }
        val signed = "$base/A%20Movie.mp4?token=hidden"
        StreamProxy(host, host, client, signed, title = signed).use {
            assertEquals("A Movie", it.title)
        }
        StreamProxy(host, host, client, "$base/0123456789abcdef0123456789abcdef.mkv").use {
            assertEquals("Video", it.title)
        }
    }

    @Test fun allowsSlowStartupAndTransientPollFailures() = runTest {
        val states = buildList {
            for (state in listOf("TRANSITIONING", "LG_TRANSITIONING", "PAUSED_PLAYBACK")) {
                repeat(81) { add(state) }
            }
            addAll(listOf("PLAYING", "PAUSED_PLAYBACK", "UNAVAILABLE", "PLAYING", "STOPPED"))
        }.iterator()
        server.createContext("/transport") { exchange ->
            val state = if (states.hasNext()) states.next() else "STOPPED"
            val body = "<Envelope><CurrentTransportState>$state</CurrentTransportState></Envelope>".toByteArray()
            exchange.responseHeaders.add("Connection", "close")
            exchange.sendResponseHeaders(if (state == "UNAVAILABLE") 503 else 200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        val tv = DlnaRenderer("LG", "lg", host, client, "urn:schemas-upnp-org:service:AVTransport:1",
            okhttp3.Request.Builder().url("$base/transport").build().url)
        var playing = false
        assertTrue(tv.monitor { playing = true })
        assertTrue(playing)
        assertFalse(states.hasNext())
        assertFalse(tv.monitor { fail("Stopped TV reported as playing") })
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
        val title = "A & B <Čas> 🎞"
        server.createContext("/video.mp4") { exchange ->
            exchange.responseHeaders.add("Accept-Ranges", "bytes")
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        StreamProxy(host, host, client, "$base/video.mp4").use { proxy ->
            renderer.play(proxy.url, proxy.mime, title, proxy.features, "$base/video.srt")
        }
        assertTrue(requests[4].contains("http-get:*:video/mp4:DLNA.ORG_OP=01;"))
        val parser = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
        val envelope = parser.parse(requests.last { "<CurrentURIMetaData>" in it }.byteInputStream())
        val metadata = envelope.getElementsByTagName("CurrentURIMetaData").item(0).textContent
        val didl = parser.parse(metadata.byteInputStream())
        assertEquals(title, didl.getElementsByTagName("dc:title").item(0).textContent)
        val resource = didl.getElementsByTagName("res").item(0) as org.w3c.dom.Element
        assertEquals("$base/video.srt", resource.getAttributeNS("http://www.pv.com/pvns/", "subtitleFileUri"))
        assertEquals("SRT", resource.getAttributeNS("http://www.pv.com/pvns/", "subtitleFileType"))
    }
}
