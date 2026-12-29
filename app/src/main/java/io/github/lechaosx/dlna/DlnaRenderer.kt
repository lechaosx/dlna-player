package io.github.lechaosx.dlna

import java.io.IOException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.Channel
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.w3c.dom.Element
import org.xml.sax.SAXException

internal class RendererFault(val code: Int?) : IOException("HTTP 500")

private fun Element.value(tag: String) = getElementsByTagNameNS("*", tag).item(0)?.textContent?.trim()

private fun String.xmlText() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

private fun OkHttpClient.xml(request: Request): Element =
    newCall(request).execute().use { response ->
        if (!response.isSuccessful && response.code != 500) throw IOException("HTTP ${response.code}")
        val source = response.body.source()
        require(!source.request(512 * 1024L))
        val xml = source.readUtf8()
        require("<!DOCTYPE" !in xml)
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
    for (index in 0 until services.length) {
        val service = services.item(index) as Element
        val type = service.value("serviceType") ?: continue
        if (!type.matches(Regex("urn:schemas-upnp-org:service:AVTransport:[0-9]+"))) continue
        val endpoint = base.resolve(service.value("controlURL") ?: continue) ?: continue
        if (endpoint.host != host.hostAddress) continue
        return DlnaRenderer(root.value("friendlyName") ?: location.host, root.value("UDN") ?: location.host,
            host, client, type, endpoint)
    }
    return null
}

class DlnaRenderer(
    val name: String,
    val id: String,
    val address: InetAddress,
    private val client: OkHttpClient,
    private val type: String,
    private val endpoint: HttpUrl,
) {
    // The TV can buffer a stream before acknowledging a transport change.
    private val startup = client.newBuilder()
        .callTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun OkHttpClient.command(action: String, arguments: String = ""): Element {
        val envelope = """
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"
                s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
              <s:Body><u:$action xmlns:u="$type">
                <InstanceID>0</InstanceID>$arguments
              </u:$action></s:Body>
            </s:Envelope>
        """.trimIndent()
        return xml(Request.Builder().url(endpoint)
            .header("SOAPAction", "\"$type#$action\"")
            .post(envelope.toRequestBody("text/xml; charset=utf-8".toMediaType())).build())
    }

    fun play(url: String, mime: String, title: String = "Video", features: String = "*") {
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
        startup.command("Play", "<Speed>1</Speed>")
    }

    fun state(): String? {
        val info = client.command("GetTransportInfo")
        if (info.value("CurrentTransportStatus") == "ERROR_OCCURRED") return "ERROR_OCCURRED"
        return info.value("CurrentTransportState")
    }

    enum class Command { PLAY, PAUSE }

    suspend fun monitor(commands: Channel<Command> = Channel(Channel.CONFLATED), onState: (String) -> Unit): Boolean {
        var playing = false
        var attempts = 0
        var errors = 0
        while (playing || attempts++ < 60) {
            val command = withTimeoutOrNull(if (playing) 5000L else 1500L) { commands.receive() }
            try {
                when (command) {
                    Command.PLAY -> client.command("Play", "<Speed>1</Speed>")
                    Command.PAUSE -> client.command("Pause")
                    null -> Unit
                }
            } catch (_: IOException) {
                // A TV can reject a command or lose its reply while playback continues.
            }
            val current = try {
                state().also { errors = 0 }
            } catch (e: IOException) {
                if (++errors >= 3) throw e
                continue
            }
            when (current) {
                "ERROR_OCCURRED" -> return false
                "TRANSITIONING", "LG_TRANSITIONING", "PAUSED_PLAYBACK" -> {
                    attempts = 0
                    onState(current)
                }
                "PLAYING" -> {
                    playing = true
                    onState(current)
                }
                "STOPPED", "NO_MEDIA_PRESENT" -> if (playing) return true
            }
        }
        return false
    }

    fun stop() {
        client.command("Stop")
    }
}
