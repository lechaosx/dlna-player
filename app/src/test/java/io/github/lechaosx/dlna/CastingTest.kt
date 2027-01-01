package io.github.lechaosx.dlna

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import javax.xml.parsers.DocumentBuilderFactory
import okhttp3.OkHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class CastingTest {
    private val host = InetAddress.getByName("127.0.0.1")
    private val server = HttpServer.create(InetSocketAddress(host, 0), 0).apply { start() }
    private val base = "http://127.0.0.1:${server.address.port}"
    private val client = OkHttpClient()
    private val transport = DlnaRenderer.Service("urn:schemas-upnp-org:service:AVTransport:1",
        okhttp3.Request.Builder().url("$base/transport").build().url)

    @After fun shutdown() = server.stop(0)

    @Test fun preparationWaitsForVideoBytesAndReusesRangeMetadata() = runBlocking {
        java.net.ServerSocket(0, 1, host).use { origin ->
            origin.soTimeout = 3000
            val source = "http://127.0.0.1:${origin.localPort}/clip"
            val preparing = async(Dispatchers.IO) { prepareVideo(client, source) }
            origin.accept().use { socket ->
                socket.soTimeout = 3000
                val request = socket.getInputStream().bufferedReader().lineSequence().takeWhile { it.isNotEmpty() }.toList()
                socket.getOutputStream().write(("HTTP/1.1 206 Partial Content\r\nContent-Length: 1\r\n" +
                    "Content-Type: video/x-matroska\r\nContent-Range: bytes 0-0/1234\r\n\r\n").toByteArray())
                delay(150)
                assertFalse("Headers alone cannot start playback", preparing.isCompleted)
                assertTrue(request.first().startsWith("GET "))
                assertTrue("Range: bytes=0-0" in request)
                socket.getOutputStream().write(1)
                val headers = requireNotNull(preparing.await())
                assertEquals("video/x-matroska", headers["Content-Type"])
                assertEquals("bytes", headers["Accept-Ranges"])
            }
        }
    }

    @Test fun cancellingPreparationClosesTheBlockedSourceRead() = runBlocking {
        java.net.ServerSocket(0, 1, host).use { origin ->
            origin.soTimeout = 3000
            val source = "http://127.0.0.1:${origin.localPort}/clip"
            val preparing = async(Dispatchers.IO) { prepareVideo(client, source) }
            origin.accept().use { socket ->
                socket.soTimeout = 3000
                val input = socket.getInputStream().bufferedReader()
                while (!input.readLine().isNullOrEmpty()) {}
                socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n".toByteArray())
                delay(100)
                preparing.cancel()
                assertEquals(-1, input.read())
                preparing.join()
                assertTrue(preparing.isCancelled)
            }
        }
    }

    @Test fun preparationRejectsEmptyAndUnavailableVideo() = runBlocking {
        for (code in listOf(200, 503)) {
            server.createContext("/$code") { exchange ->
                exchange.sendResponseHeaders(code, -1)
                exchange.close()
            }
            assertNull(prepareVideo(client, "$base/$code"))
        }
    }

    @Test fun preparationFallsBackToAnOrdinaryReadWhenRangeIsRejected() = runBlocking {
        val requests = mutableListOf<String?>()
        server.createContext("/clip.mp4") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            requests += range
            if (range == null) {
                exchange.sendResponseHeaders(200, 4)
                exchange.responseBody.write("clip".toByteArray())
            } else exchange.sendResponseHeaders(416, -1)
            exchange.close()
        }
        assertNotNull(prepareVideo(client, "$base/clip.mp4"))
        assertEquals(listOf("bytes=0-0", null), requests)
    }

    @Test fun discoversDevicesAppearingLaterWithoutRepeatingRows() = runTest {
        val first = DlnaRenderer("First", "1", host, client, transport)
        val second = DlnaRenderer("Second", "2", host, client, transport)
        var attempt = 0
        val screens = scanDevices {
            when (++attempt) {
                1 -> emptyFlow()
                2 -> flowOf(first)
                else -> flowOf(first, second)
            }
        }.filter { it.isNotEmpty() }.take(3).toList()
        assertEquals(listOf(listOf(first), listOf(first), listOf(first, second)), screens)
        assertTrue(testScheduler.currentTime > 0)
    }

    @Test fun resumesSearchingAfterANetworkFailure() = runTest {
        val receiver = DlnaRenderer("First", "1", host, client, transport)
        var attempt = 0
        val found = scanDevices {
            if (++attempt == 1) flow { throw java.io.IOException("No network") } else flowOf(receiver)
        }.first { it.isNotEmpty() }
        assertEquals(listOf(receiver), found)
    }

    @Test fun onlyExplicitAudioSinksBlockSelection() = runTest {
        val description = """
            <root><friendlyName>Receiver</friendlyName>
              <service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                <controlURL>/transport</controlURL></service>
              <service><serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>
                <controlURL>/capabilities</controlURL></service>
            </root>
        """.trimIndent().toByteArray()
        server.createContext("/device") { exchange ->
            exchange.sendResponseHeaders(200, description.size.toLong())
            exchange.responseBody.use { it.write(description) }
        }
        var sink = ""
        server.createContext("/capabilities") { exchange ->
            val action = exchange.requestHeaders.getFirst("SOAPAction")
            val body = exchange.requestBody.bufferedReader().readText()
            val supported = action == "\"urn:schemas-upnp-org:service:ConnectionManager:1#GetProtocolInfo\"" &&
                "InstanceID" !in body && sink != "error"
            val xml = "<Envelope><Source>http-get:*:video/mp4:*</Source><Sink>$sink</Sink></Envelope>".toByteArray()
            exchange.sendResponseHeaders(if (supported) 200 else 500, xml.size.toLong())
            exchange.responseBody.use { it.write(xml) }
        }
        val audio = "http-get:*:audio/mpeg:*,http-get:*:audio/L16;rate=44100;channels=2:*"
        for (report in listOf(audio, "$audio,http-get:*:video/mp4:*", "$audio,http-get:*:*:*",
            "$audio,http-get:*:application/octet-stream:*", "$audio,bad", "http-get:*:audio/mpeg", "", "error")) {
            sink = report
            val receiver = requireNotNull(rendererFrom("Location: $base/device", host, client))
            assertEquals(report, report == audio, receiver.audioOnly)
        }
    }

    @Test fun pickerTitleUsesTheSuppliedTitleOrReadableVideoFilename() {
        assertEquals("Čas", videoTitle(" Čas ", "Movie.mkv"))
        assertEquals("Movie", videoTitle("https://example.com/token", "Movie.mkv"))
        assertEquals("My Clip", videoTitle(null, "My Clip.MP4"))
        assertNull(videoTitle(null, "0"))
        assertNull(videoTitle(null, "0123456789abcdef0123456789abcdef.mp4"))
    }

    @Test fun canSelectFirstTVWhileOtherRepliesArePending() = runTest {
        val first = DlnaRenderer("First", "1", host, client, transport)
        val candidates = flow {
            emit(first)
            delay(2000)
            emit(DlnaRenderer("Late", "2", host, client, transport))
        }
        assertSame(first, scanDevices { candidates }.first().single())
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun appendsUniqueDevicesAndExpiresMissingOnesAfterTwoMisses() = runTest {
        val first = DlnaRenderer("First", "1", host, client, transport)
        val second = DlnaRenderer("Second", "2", host, client, transport)
        var attempt = 0
        val screens = scanDevices {
            if (++attempt == 1) flowOf(first, first, second) else flowOf(second)
        }.take(5).toList()
        assertEquals(listOf(first), screens.first())
        assertTrue(screens.subList(1, 4).all { it == listOf(first, second) })
        assertEquals(listOf(second), screens.last())
    }

    @Test fun connectionTestSupportsPlaybackAndSeekingWithoutAnOriginServer() {
        val clip = "test video".toByteArray()
        StreamProxy(host, host, testVideoClient(clip), "$base/test.mp4").use { proxy ->
            assertTrue(proxy.features.startsWith("DLNA.ORG_OP=01;"))
            val url = URL(proxy.url)
            assertArrayEquals(clip, url.readBytes())
            val head = url.openConnection() as java.net.HttpURLConnection
            head.requestMethod = "HEAD"
            assertEquals(clip.size, head.contentLength)
            assertEquals("video/mp4", head.contentType)
            fun range(bytes: String) = (url.openConnection() as java.net.HttpURLConnection).apply {
                setRequestProperty("Range", "bytes=$bytes")
            }
            val partial = range("5-")
            assertEquals(206, partial.responseCode)
            assertEquals("bytes 5-9/10", partial.getHeaderField("Content-Range"))
            assertEquals("video", partial.inputStream.bufferedReader().readText())
            assertEquals("test", range("0-3").inputStream.bufferedReader().readText())
            assertEquals(416, range("10-").responseCode)
        }
    }

    @Test fun onlyShowsWaitingDuringBlockedVideoReads() {
        java.net.ServerSocket(0, 1, host).use { origin ->
            origin.soTimeout = 3000
            val source = "http://127.0.0.1:${origin.localPort}/clip.mp4"
            StreamProxy(host, host, client, source, title = "Clip").use { proxy ->
                val later = System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(1)
                assertEquals(StreamProxy.Source.READY, proxy.sourceState(later))
                val tv = java.util.concurrent.CompletableFuture.supplyAsync { URL(proxy.url).readText() }
                origin.accept().use { socket ->
                    socket.soTimeout = 3000
                    val input = socket.getInputStream().bufferedReader()
                    while (!input.readLine().isNullOrEmpty()) {}
                    assertEquals(StreamProxy.Source.READY, proxy.sourceState())
                    assertEquals(StreamProxy.Source.WAITING, proxy.sourceState(later))
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nclip".toByteArray())
                    assertEquals("clip", tv.get(3, java.util.concurrent.TimeUnit.SECONDS))
                    assertEquals(StreamProxy.Source.READY, proxy.sourceState(later))
                }
            }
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
            assertEquals(StreamProxy.Source.FAILED, proxy.sourceState())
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
            assertEquals(StreamProxy.Source.READY, proxy.sourceState())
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
            assertEquals("*", proxy.features)
            assertNull(URL(proxy.url).openConnection().getHeaderField("contentFeatures.dlna.org"))
        }
    }

    @Test fun advertisesByteSeekingWithSuppliedTitleAndVideoType() = runBlocking {
        server.createContext("/clip.mp4") { exchange ->
            if (exchange.requestMethod == "HEAD") {
                exchange.responseHeaders.add("Accept-Ranges", "bytes")
                exchange.sendResponseHeaders(200, -1)
            } else {
                exchange.sendResponseHeaders(200, 1)
                exchange.responseBody.write(0)
            }
            exchange.close()
        }
        val prepared = requireNotNull(prepareVideo(client, "$base/clip.mp4"))
        StreamProxy(host, host, client, "$base/clip.mp4", "video/mp4", "Clip", prepared).use { proxy ->
            assertTrue(proxy.features.startsWith("DLNA.ORG_OP=01;"))
            assertEquals("Clip", proxy.title)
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

    @Test fun repeatedPlayingTimeFreezesUntilPlaybackProgresses() {
        var now = 0L
        val controls = PlaybackControls { now }
        val tv = DlnaRenderer.Status("PLAYING", DlnaRenderer.Position(10_000, 90_000), null)
        var displayed = tv
        controls.onChange = { displayed = it }
        controls.report(tv)
        now += 5000
        controls.report(tv)
        assertEquals("BUFFERING", displayed.state)
        now += 5000
        controls.report(tv)
        assertEquals("BUFFERING", displayed.state)
        now += 3000
        controls.toggle()
        assertEquals("PAUSED_PLAYBACK", displayed.state)
        assertEquals(tv.position, displayed.position)
        controls.completed(controls.commands.tryReceive().getOrThrow(), true)
        controls.report(tv.copy(state = "PAUSED_PLAYBACK"))
        now += 5000
        controls.report(tv.copy(state = "PAUSED_PLAYBACK"))
        assertEquals("PAUSED_PLAYBACK", displayed.state)
        val resumed = tv.copy(position = DlnaRenderer.Position(12_000, 90_000))
        controls.report(resumed)
        assertEquals(resumed, displayed)
    }

    @Test fun lostStatusFreezesTheVisibleClockAndMatchingRecoveryResumesIt() {
        var now = 0L
        val controls = PlaybackControls { now }
        val tv = DlnaRenderer.Status("PLAYING", DlnaRenderer.Position(10_000, 90_000), null)
        var displayed = tv
        controls.onChange = { displayed = it }
        controls.report(tv)
        now += 9000
        controls.pollFailed()
        assertEquals(15_000L, displayed.position?.millis)
        assertEquals("WAITING_FOR_DEVICE", displayed.state)
        now += 7000
        val recovered = tv.copy(position = DlnaRenderer.Position(15_000, 90_000))
        controls.report(recovered)
        assertEquals(recovered, displayed)
        controls.send(DlnaRenderer.Command.Seek(45_000))
        now += 6000
        controls.pollFailed()
        assertEquals(45_000L, displayed.position?.millis)
        controls.toggle()
        controls.pollFailed()
        assertEquals("PAUSED_PLAYBACK", displayed.state)
    }

    @Test fun delayedDeviceRepliesCannotAdvanceJumpsPastOnePollOfEstimatedPlayback() {
        var now = 0L
        val controls = PlaybackControls { now }
        controls.report(DlnaRenderer.Status("PLAYING", DlnaRenderer.Position(10_000, 90_000), null))
        now += 30_000
        controls.send(DlnaRenderer.Command.Seek(10_000, relative = true))
        assertEquals(DlnaRenderer.Command.Seek(25_000), controls.commands.tryReceive().getOrNull())
    }

    @Test fun stoppingIgnoresLateTvReportsAndControlTaps() {
        val controls = PlaybackControls()
        val playing = DlnaRenderer.Status("PLAYING", null, null)
        val updates = mutableListOf<DlnaRenderer.Status>()
        controls.onChange = { updates += it }
        controls.report(playing)
        controls.close()
        controls.report(playing)
        controls.send(DlnaRenderer.Command.SetPaused(true))
        assertEquals(listOf(playing), updates)
        assertTrue(controls.commands.tryReceive().isFailure)
    }

    @Test fun reflectsTapsImmediatelyAndIgnoresSupersededRepliesUntilAcknowledgedOrTimedOut() {
        var now = 0L
        val controls = PlaybackControls { now }
        val tv = DlnaRenderer.Status("PLAYING", DlnaRenderer.Position(10_000, 90_000), null)
        var displayed = tv
        controls.onChange = { displayed = it }
        controls.report(tv)
        now += 2000
        controls.send(DlnaRenderer.Command.Seek(10_000, relative = true))
        assertEquals(22_000L, displayed.position?.millis)
        val first = controls.commands.tryReceive().getOrThrow()
        controls.send(DlnaRenderer.Command.Seek(40_000))
        controls.send(DlnaRenderer.Command.Seek(10_000, relative = true))
        assertEquals(50_000L, displayed.position?.millis)
        controls.completed(first, false)
        controls.report(tv)
        assertEquals(50_000L, displayed.position?.millis)
        controls.commands.tryReceive()
        controls.completed(controls.commands.tryReceive().getOrThrow(), true)
        controls.toggle()
        assertEquals("PAUSED_PLAYBACK", displayed.state)
        controls.toggle()
        assertEquals("PLAYING", displayed.state)
        controls.report(tv.copy(state = "PAUSED_PLAYBACK"))
        assertEquals("PLAYING", displayed.state)
        assertEquals(50_000L, displayed.position?.millis)
        controls.commands.tryReceive()
        controls.completed(controls.commands.tryReceive().getOrThrow(), true)
        now += 6000
        controls.report(tv.copy(state = "PAUSED_PLAYBACK"))
        assertEquals("PAUSED_PLAYBACK", displayed.state)
        assertEquals(tv.position, displayed.position)
    }

    @Test fun pausedJumpsSurviveRejectionAndRetryOnlyOnceOnRemoteResume() {
        var now = 0L
        val controls = PlaybackControls { now }
        val paused = DlnaRenderer.Status("PAUSED_PLAYBACK", DlnaRenderer.Position(20_000, 90_000), null)
        var displayed = paused
        controls.onChange = { displayed = it }
        controls.report(paused)
        repeat(3) {
            controls.send(DlnaRenderer.Command.Seek(10_000, relative = true))
            val jump = controls.commands.tryReceive().getOrThrow()
            assertTrue(jump is DlnaRenderer.Command.Seek)
            controls.completed(jump, false)
            now += 10_000
            controls.report(paused)
        }
        assertEquals(50_000L, displayed.position?.millis)
        assertEquals("PAUSED_PLAYBACK", displayed.state)
        assertTrue(controls.commands.tryReceive().isFailure)

        val resumed = paused.copy(state = "PLAYING")
        controls.report(resumed)
        val retry = controls.commands.tryReceive().getOrThrow()
        assertEquals(DlnaRenderer.Command.Seek(50_000), retry)
        controls.completed(retry, false)
        controls.report(resumed)
        assertTrue(controls.commands.tryReceive().isFailure)
        assertEquals(resumed, displayed)
    }

    @Test fun pausedScrubAndJumpApplyOnPlayIfTheDeviceIgnoredThem() {
        val controls = PlaybackControls()
        val paused = DlnaRenderer.Status("PAUSED_PLAYBACK", DlnaRenderer.Position(20_000, 90_000), null)
        controls.report(paused)
        controls.send(DlnaRenderer.Command.Seek(65_000))
        controls.send(DlnaRenderer.Command.Seek(-10_000, relative = true))
        controls.toggle()
        controls.commands.tryReceive()
        controls.completed(controls.commands.tryReceive().getOrThrow(), true)
        controls.completed(controls.commands.tryReceive().getOrThrow(), true)
        controls.report(paused)
        assertTrue(controls.commands.tryReceive().isFailure)
        controls.report(paused.copy(state = "PLAYING"))
        assertEquals(DlnaRenderer.Command.Seek(55_000), controls.commands.tryReceive().getOrNull())
    }

    @Test fun pausedSeekUsesLastKnownTimeAndDoesNotReplayConfirmedJumps() {
        val controls = PlaybackControls()
        val playing = DlnaRenderer.Status("PLAYING", DlnaRenderer.Position(20_000, 90_000), null)
        controls.report(playing)
        controls.report(playing.copy(state = "PAUSED_PLAYBACK", position = null))
        controls.send(DlnaRenderer.Command.Seek(10_000, relative = true))
        val jump = controls.commands.tryReceive().getOrNull()
        assertEquals(DlnaRenderer.Command.Seek(30_000), jump)
        controls.completed(requireNotNull(jump), true)
        controls.report(playing.copy(state = "PAUSED_PLAYBACK", position = DlnaRenderer.Position(30_000, 90_000)))
        controls.report(playing.copy(position = DlnaRenderer.Position(35_000, 90_000)))
        assertTrue(controls.commands.tryReceive().isFailure)
    }

    @Test fun combinesJumpsAcrossStalePositionReportsAndResetsAfterRejection() = runTest {
        val targets = mutableListOf<String>()
        var polls = 0
        server.createContext("/transport") { exchange ->
            val action = exchange.requestHeaders.getFirst("SOAPAction").substringAfter('#').trim('"')
            val body = when (action) {
                "GetTransportInfo" -> {
                    val state = if (++polls <= 6) "PLAYING" else "STOPPED"
                    "<CurrentTransportState>$state</CurrentTransportState>"
                }
                "GetPositionInfo" -> "<RelTime>00:00:20</RelTime><TrackDuration>00:01:00</TrackDuration>"
                "Seek" -> {
                    val request = exchange.requestBody.bufferedReader().readText()
                    targets += request.substringAfter("<Target>").substringBefore("</Target>")
                    if (targets.size == 4) "<errorCode>711</errorCode>" else ""
                }
                else -> ""
            }
            val xml = "<Envelope>$body</Envelope>".toByteArray()
            exchange.sendResponseHeaders(if ("errorCode" in body) 500 else 200, xml.size.toLong())
            exchange.responseBody.use { it.write(xml) }
        }
        val controls = PlaybackControls()
        fun jump(millis: Long) = controls.send(DlnaRenderer.Command.Seek(millis, relative = true))
        val tv = DlnaRenderer("LG", "lg", host, client, transport)
        assertTrue(tv.monitor(controls.commands, controls::completed) {
            controls.report(it)
            when (polls) {
                1 -> repeat(3) { jump(10_000) }
                2 -> jump(-10_000)
                3 -> {
                    controls.send(DlnaRenderer.Command.Seek(5000))
                    jump(-10_000)
                }
                4 -> repeat(7) { jump(10_000) }
                5 -> jump(10_000)
            }
        })
        assertEquals(listOf("00:00:50", "00:00:40", "00:00:00", "00:01:00", "00:00:30"), targets)
    }

    @Test fun tracksPlaybackTimeAndTvVolume() = runTest {
        server.createContext("/device.xml") { exchange ->
            val xml = """
                <root><service>
                    <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                    <controlURL>transport</controlURL>
                </service><service>
                    <serviceType>urn:schemas-upnp-org:service:RenderingControl:2</serviceType>
                    <controlURL>sound</controlURL>
                </service></root>
            """.trimIndent().toByteArray()
            exchange.sendResponseHeaders(200, xml.size.toLong())
            exchange.responseBody.use { it.write(xml) }
        }
        val actions = mutableListOf<String>()
        val requests = mutableListOf<String>()
        val states = listOf("PLAYING", "PLAYING", "PAUSED_PLAYBACK", "PLAYING", "PLAYING", "STOPPED").iterator()
        server.createContext("/transport") { exchange ->
            val action = exchange.requestHeaders.getFirst("SOAPAction").substringAfter('#').trim('"')
            actions += action
            if (action == "Seek") requests += exchange.requestBody.bufferedReader().readText()
            val body = when (action) {
                "GetTransportInfo" -> "<CurrentTransportState>${states.next()}</CurrentTransportState>"
                "GetPositionInfo" -> "<RelTime>00:05:12.250</RelTime><TrackDuration>1:23:45</TrackDuration>"
                else -> ""
            }
            val xml = "<Envelope>$body</Envelope>".toByteArray()
            exchange.sendResponseHeaders(200, xml.size.toLong())
            exchange.responseBody.use { it.write(xml) }
        }
        // The remote lowers the volume between a status poll and two volume-up presses.
        val volumes = listOf(0, 60, 0, 2, 606).iterator()
        server.createContext("/sound") { exchange ->
            actions += exchange.requestHeaders.getFirst("SOAPAction").trim('"')
            requests += exchange.requestBody.bufferedReader().readText()
            val volume = if (actions.last().endsWith("#GetVolume")) volumes.next() else 0
            val xml = if (volume == 606) "<Envelope><errorCode>606</errorCode></Envelope>".toByteArray()
                else "<Envelope><CurrentVolume>$volume</CurrentVolume></Envelope>".toByteArray()
            exchange.sendResponseHeaders(if (volume == 606) 500 else 200, xml.size.toLong())
            exchange.responseBody.use { it.write(xml) }
        }
        val tv = requireNotNull(rendererFrom("location: $base/device.xml", host, client))
        val controls = Channel<DlnaRenderer.Command>(Channel.BUFFERED)
        val observed = mutableListOf<Int?>()
        tv.play("$base/movie.mp4", "video/mp4")
        assertTrue(tv.monitor(controls) {
            assertEquals(DlnaRenderer.Position(312250, 5025000), it.position)
            observed += it.volume
            when (observed.size) {
                2 -> {
                    assertTrue(actions.none { action -> action.endsWith("SetVolume") || action.endsWith("SetMute") })
                    controls.trySend(DlnaRenderer.Command.Seek(3602500))
                    repeat(2) { controls.trySend(DlnaRenderer.Command.Volume(1, relative = true)) }
                }
                3 -> {
                    controls.trySend(DlnaRenderer.Command.Seek(Long.MAX_VALUE))
                    controls.trySend(DlnaRenderer.Command.Volume(123))
                }
            }
        })
        assertTrue(requests.any { "<Channel>Master</Channel><DesiredVolume>2</DesiredVolume>" in it })
        assertEquals(listOf(0, 60, 2, null, null), observed)
        assertEquals(5, actions.count { it == "urn:schemas-upnp-org:service:RenderingControl:2#GetVolume" })
        assertTrue(requests.any { "<Unit>REL_TIME</Unit><Target>01:00:02</Target>" in it })
        assertTrue(requests.any { "<Target>01:23:45</Target>" in it })
        assertTrue(requests.any { "<DesiredVolume>100</DesiredVolume>" in it })
    }

    @Test fun cancellationDuringPollingSkipsRemainingQueriesAndStatus() = runTest {
        val tv = DlnaRenderer("LG", "lg", host, client, transport, transport)
        val observed = mutableListOf<DlnaRenderer.Status>()
        val monitor = launch { tv.monitor { observed += it } }
        val actions = mutableListOf<String>()
        server.createContext("/transport") { exchange ->
            val action = exchange.requestHeaders.getFirst("SOAPAction").substringAfter('#').trim('"')
            actions += action
            if (action == "GetPositionInfo") monitor.cancel()
            val xml = "<Envelope><CurrentTransportState>PLAYING</CurrentTransportState></Envelope>".toByteArray()
            exchange.sendResponseHeaders(200, xml.size.toLong())
            exchange.responseBody.use { it.write(xml) }
        }
        monitor.join()
        assertEquals(listOf("GetTransportInfo", "GetPositionInfo"), actions)
        assertTrue(observed.isEmpty())
    }

    @Test fun slowPositionQueryLeavesPlaybackRunningWithoutSeeking() = runTest {
        var playing = true
        server.createContext("/transport") { exchange ->
            val response = if (exchange.requestHeaders.getFirst("SOAPAction").endsWith("#GetPositionInfo\"")) {
                Thread.sleep(1500)
                "<RelTime>00:05:12</RelTime><TrackDuration>1:23:45</TrackDuration>"
            } else {
                val state = if (playing) "PLAYING" else "STOPPED"
                playing = false
                "<CurrentTransportState>$state</CurrentTransportState>"
            }
            val xml = "<Envelope>$response</Envelope>".toByteArray()
            exchange.sendResponseHeaders(200, xml.size.toLong())
            exchange.responseBody.use { it.write(xml) }
        }
        val tv = DlnaRenderer("LG", "lg", host, client, transport)
        val observed = mutableListOf<DlnaRenderer.Status>()
        assertTrue(tv.monitor { observed += it })
        assertEquals(listOf(DlnaRenderer.Status("PLAYING", null, null)), observed)
    }

    @Test fun controlsTheCurrentVideoWithoutReloadingIt() = runTest {
        val actions = mutableListOf<String>()
        val states = listOf("PLAYING", "PAUSED_PLAYBACK", "PLAYING", "STOPPED").iterator()
        var playRequest = ""
        server.createContext("/transport") { exchange ->
            val action = exchange.requestHeaders.getFirst("SOAPAction").substringAfter('#').trim('"')
            actions += action
            if (action == "Play") playRequest = exchange.requestBody.bufferedReader().readText()
            val state = if (action == "GetTransportInfo") states.next() else ""
            val body = "<Envelope><CurrentTransportState>$state</CurrentTransportState></Envelope>".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        val tv = DlnaRenderer("LG", "lg", host, client, transport)
        val commands = Channel<DlnaRenderer.Command>(Channel.BUFFERED)
        val observed = mutableListOf<String>()
        assertTrue(tv.monitor(commands) { state ->
            observed += state.state
            when (observed.size) {
                1 -> {
                    commands.trySend(DlnaRenderer.Command.SetPaused(true))
                    commands.trySend(DlnaRenderer.Command.SetPaused(false))
                    commands.trySend(DlnaRenderer.Command.SetPaused(true))
                }
                2 -> commands.trySend(DlnaRenderer.Command.SetPaused(false))
            }
        })
        assertEquals(listOf("GetTransportInfo", "Pause", "GetTransportInfo", "Play", "GetTransportInfo", "GetTransportInfo"), actions.filterNot { it == "GetPositionInfo" })
        assertTrue(playRequest.contains("<Speed>1</Speed>"))
        assertEquals(listOf("PLAYING", "PAUSED_PLAYBACK", "PLAYING"), observed)
    }

    @Test fun rejectedPauseCommandsDoNotCountAsFailedPolls() = runTest {
        var polls = 0
        var rejected = 0
        server.createContext("/transport") { exchange ->
            val action = exchange.requestHeaders.getFirst("SOAPAction")
            val pause = action.endsWith("#Pause\"")
            val body = if (pause) {
                rejected++
                "<Envelope><errorCode>701</errorCode></Envelope>"
            } else if (action.endsWith("#GetPositionInfo\"")) {
                "<Envelope/>"
            } else {
                val state = if (++polls <= 4) "PLAYING" else "STOPPED"
                "<Envelope><CurrentTransportState>$state</CurrentTransportState></Envelope>"
            }
            exchange.sendResponseHeaders(if (pause) 500 else 200, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        val tv = DlnaRenderer("LG", "lg", host, client, transport)
        val commands = Channel<DlnaRenderer.Command>(Channel.CONFLATED)
        launch {
            delay(2000)
            repeat(3) {
                commands.send(DlnaRenderer.Command.SetPaused(true))
                delay(500)
            }
        }
        val observed = mutableListOf<String>()
        assertTrue(tv.monitor(commands) { observed += it.state })
        assertEquals(3, rejected)
        assertEquals(List(4) { "PLAYING" }, observed)
    }

    @Test fun reportsTransportErrorsEvenWhenTheTvReturnsStopped() = runTest {
        var poll = 0
        server.createContext("/transport") { exchange ->
            val state = if (!exchange.requestHeaders.getFirst("SOAPAction").endsWith("#GetTransportInfo\"")) ""
                else if (++poll == 1) "PLAYING" else "STOPPED"
            val status = if (poll == 2) "ERROR_OCCURRED" else "OK"
            val body = """
                <Envelope><CurrentTransportState>$state</CurrentTransportState>
                <CurrentTransportStatus>$status</CurrentTransportStatus></Envelope>
            """.toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        val tv = DlnaRenderer("LG", "lg", host, client, transport)
        assertFalse(tv.monitor {})
    }

    @Test fun allowsSlowStartupAndTransientPollFailures() = runTest {
        val states = buildList {
            for (state in listOf("TRANSITIONING", "LG_TRANSITIONING", "PAUSED_PLAYBACK")) {
                repeat(81) { add(state) }
            }
            addAll(listOf("PLAYING", "PAUSED_PLAYBACK", "UNAVAILABLE", "PLAYING", "STOPPED"))
        }.iterator()
        server.createContext("/transport") { exchange ->
            val state = if (!exchange.requestHeaders.getFirst("SOAPAction").endsWith("#GetTransportInfo\"")) ""
                else if (states.hasNext()) states.next() else "STOPPED"
            val body = "<Envelope><CurrentTransportState>$state</CurrentTransportState></Envelope>".toByteArray()
            exchange.responseHeaders.add("Connection", "close")
            exchange.sendResponseHeaders(if (state == "UNAVAILABLE") 503 else 200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        val tv = DlnaRenderer("LG", "lg", host, client, transport)
        val observed = mutableListOf<String>()
        assertTrue(tv.monitor { observed += it.state })
        assertEquals(listOf("PLAYING", "PAUSED_PLAYBACK", "PLAYING"), observed.takeLast(3))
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
        val tv = DlnaRenderer("LG", "lg", host, client, transport)
        tv.play("$base/video.mp4", "video/mp4") { actions += "buffering" }
        assertEquals(listOf("SetAVTransportURI", "Stop", "SetAVTransportURI", "buffering", "Play"), actions)
        actions.clear()
        assertThrows(java.io.IOException::class.java) { tv.play("$base/video.mp4", "video/mp4") { actions += "buffering" } }
        assertEquals(listOf("SetAVTransportURI"), actions)
        actions.clear()
        assertThrows(java.io.IOException::class.java) { tv.play("$base/video.mp4", "video/mp4") { actions += "buffering" } }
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
        val tv = DlnaRenderer("LG", "lg", host, shortTimeout, transport)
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
            renderer.play(proxy.url, proxy.mime, title, proxy.features)
        }
        assertTrue(requests[4].contains("http-get:*:video/mp4:DLNA.ORG_OP=01;"))
        val parser = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val envelope = parser.parse(requests.last { "<CurrentURIMetaData>" in it }.byteInputStream())
        val metadata = envelope.getElementsByTagName("CurrentURIMetaData").item(0).textContent
        val didl = parser.parse(metadata.byteInputStream())
        assertEquals(title, didl.getElementsByTagName("dc:title").item(0).textContent)
        assertEquals(1, didl.getElementsByTagName("res").length)
    }
}
