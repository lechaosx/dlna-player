package io.github.lechaosx.dlna

import io.github.lechaosx.dlna.PlaybackLog.Event
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.Channel
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import javax.xml.parsers.DocumentBuilderFactory
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.w3c.dom.Element
import org.xml.sax.SAXException

internal const val PLAYBACK_POLL_MS = 5000L

internal class RendererFault(val code: Int?) : IOException("HTTP 500")

private val time = Regex("""(\d{1,6}):([0-5]\d):([0-5]\d)(?:\.(\d+))?""")
private val audioMime = Regex("audio/[a-zA-Z0-9.+_-]+(;.+)?", RegexOption.IGNORE_CASE)

private fun String.milliseconds(): Long? {
    val (hours, minutes, seconds, fraction) = time.matchEntire(this)?.destructured ?: return null
    return ((hours.toLong() * 60 + minutes.toInt()) * 60 + seconds.toInt()) * 1000 +
        fraction.take(3).padEnd(3, '0').toInt()
}

private fun Element.value(tag: String) = getElementsByTagNameNS("*", tag).item(0)?.textContent?.trim()

private fun String.xmlText() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

private fun OkHttpClient.xml(request: Request): Element =
    newCall(request).execute().use { response ->
        if (!response.isSuccessful && response.code != 500) throw IOException("HTTP ${response.code}")
        val source = response.body.source()
        if (source.request(512 * 1024L)) throw IOException("Oversized renderer response")
        val xml = source.readUtf8()
        if ("<!DOCTYPE" in xml) throw IOException("Invalid renderer response")
        val root = try {
            DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
                .newDocumentBuilder().parse(xml.byteInputStream()).documentElement
        } catch (e: SAXException) {
            throw IOException("Invalid renderer response", e)
        }
        if (response.code == 500) {
            throw RendererFault(root.value("errorCode")?.toIntOrNull())
        }
        root
    }

fun rendererFrom(reply: String, host: InetAddress, client: OkHttpClient): DlnaRenderer? {
    val location = reply.lineSequence().firstOrNull { it.startsWith("location:", ignoreCase = true) }
        ?.substringAfter(':')?.trim()?.toHttpUrlOrNull() ?: return null
    if (location.host != host.hostAddress) return null
    val root = client.xml(Request.Builder().url(location).build())
    val base = root.value("URLBase")?.toHttpUrlOrNull() ?: location
    val services = root.getElementsByTagNameNS("*", "service")
    fun find(name: String): DlnaRenderer.Service? {
        val pattern = Regex("urn:schemas-upnp-org:service:$name:[0-9]+")
        for (index in 0 until services.length) {
            val service = services.item(index) as Element
            val type = service.value("serviceType") ?: continue
            if (!type.matches(pattern)) continue
            val endpoint = base.resolve(service.value("controlURL") ?: continue) ?: continue
            if (endpoint.host == host.hostAddress) return DlnaRenderer.Service(type, endpoint)
        }
        return null
    }
    return DlnaRenderer(root.value("friendlyName") ?: location.host, root.value("UDN") ?: location.host,
        host, client, find("AVTransport") ?: return null, find("RenderingControl"), find("ConnectionManager"))
}

class DlnaRenderer(
    val name: String,
    val id: String,
    val address: InetAddress,
    private val client: OkHttpClient,
    internal val transport: Service,
    internal val rendering: Service? = null,
    connectionManager: Service? = null,
) {
    data class Service(val type: String, val endpoint: HttpUrl)

    private val telemetry = client.newBuilder().callTimeout(1, TimeUnit.SECONDS).build()

    val audioOnly = connectionManager?.let { service ->
        try {
            val sink = telemetry.command("GetProtocolInfo", service = service).value("Sink")
            sink?.split(',')?.all { entry ->
                val fields = entry.trim().split(':', limit = 4)
                fields.size == 4 && fields.none { it.isBlank() } &&
                    fields[0].equals("http-get", ignoreCase = true) &&
                    fields[2].matches(audioMime)
            }
        } catch (_: IOException) {
            false
        }
    } == true

    // The TV can buffer a stream before acknowledging a transport change.
    private val startup = client.newBuilder()
        .callTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun OkHttpClient.command(action: String, arguments: String = "", service: Service = transport): Element {
        val (type, endpoint) = service
        val instance = if (action == "GetProtocolInfo") "" else "<InstanceID>0</InstanceID>"
        val envelope = """
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"
                s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
              <s:Body><u:$action xmlns:u="$type">
                $instance$arguments
              </u:$action></s:Body>
            </s:Envelope>
        """.trimIndent()
        return xml(Request.Builder().url(endpoint)
            .header("SOAPAction", "\"$type#$action\"")
            .post(envelope.toRequestBody("text/xml; charset=utf-8".toMediaType())).build())
    }

    fun play(
        url: String, mime: String, title: String = "Video", features: String = "*",
        onAccepted: () -> Unit = {},
    ) {
        val metadata = """
            <DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"
                xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">
              <item id="1" parentID="0" restricted="1">
                <dc:title>${title.xmlText()}</dc:title>
                <upnp:class>object.item.videoItem</upnp:class>
                <res protocolInfo="http-get:*:$mime:$features">${url.xmlText()}</res>
              </item>
            </DIDL-Lite>
        """.trimIndent().xmlText()
        val arguments = "<CurrentURI>${url.xmlText()}</CurrentURI><CurrentURIMetaData>$metadata</CurrentURIMetaData>"
        try {
            startup.command("SetAVTransportURI", arguments)
        } catch (fault: RendererFault) {
            if (fault.code != 701) throw fault
            // Some LG renderers require stopping a paused stream before accepting a new URI.
            startup.command("Stop")
            startup.command("SetAVTransportURI", arguments)
        }
        onAccepted()
        startup.command("Play", "<Speed>1</Speed>")
    }

    fun state(): String? {
        val info = client.command("GetTransportInfo")
        if (info.value("CurrentTransportStatus") == "ERROR_OCCURRED") return "ERROR_OCCURRED"
        return info.value("CurrentTransportState")
    }

    sealed interface Command {
        class SetPaused(val paused: Boolean) : Command {
            val state get() = if (paused) "PAUSED_PLAYBACK" else "PLAYING"
        }
        data class Seek(val millis: Long, val relative: Boolean = false) : Command
        data class Volume(val level: Int, val relative: Boolean = false) : Command
    }

    data class Position(val millis: Long, val duration: Long)
    data class Status(val state: String, val position: Position?, val volume: Int?)

    private fun position(): Position? {
        val info = telemetry.command("GetPositionInfo")
        val duration = info.value("TrackDuration")?.milliseconds()?.takeIf { it > 0 } ?: return null
        val elapsed = info.value("RelTime")?.milliseconds() ?: return null
        return Position(elapsed.coerceAtMost(duration), duration)
    }

    private fun seek(millis: Long) {
        val seconds = millis / 1000
        val target = String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
        client.command("Seek", "<Unit>REL_TIME</Unit><Target>$target</Target>")
    }

    internal suspend fun monitor(
        commands: Channel<Command> = Channel(Channel.BUFFERED),
        completed: (Command, Boolean) -> Unit = { _, _ -> },
        hasRecentProgress: () -> Boolean = { false },
        onEvent: (Event, Int?) -> Unit = { _, _ -> },
        onState: (Status) -> Unit,
    ): Boolean {
        var playing = false
        var attempts = 0
        var errors = 0
        var position: Position? = null
        var volume: Int? = null
        var sound = rendering
        val master = "<Channel>Master</Channel>"
        fun readVolume(): Int? {
            val service = sound ?: return null
            return try {
                telemetry.command("GetVolume", master, service)
                    .value("CurrentVolume")?.toIntOrNull()?.takeIf { it in 0..100 }
            } catch (e: IOException) {
                if (e is RendererFault && e.code in listOf(401, 606)) sound = null
                null
            }
        }
        while (playing || attempts++ < 60) {
            var command = withTimeoutOrNull(if (playing) PLAYBACK_POLL_MS else 1500L) { commands.receive() }
            var targetSeek: Command.Seek? = null
            var targetTransport: Command.SetPaused? = null
            var targetVolume: Int? = null
            while (command != null) {
                coroutineContext.ensureActive()
                when (command) {
                    is Command.SetPaused -> targetTransport = command
                    is Command.Seek -> {
                        // Collect a burst of taps before making the TV refill its buffer.
                        if (targetSeek == null) delay(200)
                        targetSeek = command
                    }
                    is Command.Volume -> if (volume != null) {
                        if (command.relative && targetVolume == null) volume = readVolume()
                        val base = if (command.relative) targetVolume ?: volume else 0
                        if (base != null) targetVolume = (base + command.level).coerceIn(0, 100)
                    }
                }
                command = commands.tryReceive().getOrNull()
            }
            if (targetSeek != null) {
                coroutineContext.ensureActive()
                try {
                    seek(targetSeek.millis.coerceIn(0, position?.duration ?: Long.MAX_VALUE))
                    completed(targetSeek, true)
                } catch (_: IOException) {
                    completed(targetSeek, false)
                }
            }
            if (targetTransport != null) {
                coroutineContext.ensureActive()
                try {
                    if (targetTransport.paused) client.command("Pause") else client.command("Play", "<Speed>1</Speed>")
                    completed(targetTransport, true)
                } catch (_: IOException) {
                    completed(targetTransport, false)
                }
            }
            val service = sound
            if (service != null && targetVolume != null) {
                coroutineContext.ensureActive()
                try {
                    client.command("SetVolume", "$master<DesiredVolume>$targetVolume</DesiredVolume>", service)
                } catch (_: IOException) {
                    // Read back the actual volume below.
                }
            }
            coroutineContext.ensureActive()
            val current = try {
                state().also {
                    if (errors > 0) onEvent(Event.CONTROL_RECOVERED, null)
                    errors = 0
                }
            } catch (e: IOException) {
                coroutineContext.ensureActive()
                if (errors == 0) onEvent(Event.CONTROL_FAILED, (e as? RendererFault)?.code)
                if (++errors >= 3 && !hasRecentProgress()) throw e
                continue
            }
            when (current) {
                "ERROR_OCCURRED" -> {
                    onEvent(Event.DEVICE_ERROR, null)
                    return false
                }
                "TRANSITIONING", "LG_TRANSITIONING" -> attempts = 0
                "PLAYING", "PAUSED_PLAYBACK" -> {
                    if (current == "PLAYING") playing = true else attempts = 0
                    coroutineContext.ensureActive()
                    try {
                        position = position()
                    } catch (_: IOException) {
                        position = null
                    }
                    coroutineContext.ensureActive()
                    volume = readVolume()
                }
                "STOPPED", "NO_MEDIA_PRESENT" -> if (playing) {
                    onEvent(Event.DEVICE_STOPPED, null)
                    return true
                } else continue
                else -> continue
            }
            coroutineContext.ensureActive()
            onState(Status(current, position, volume))
        }
        onEvent(Event.START_TIMEOUT, null)
        return false
    }

    fun stop() {
        client.command("Stop")
    }
}
