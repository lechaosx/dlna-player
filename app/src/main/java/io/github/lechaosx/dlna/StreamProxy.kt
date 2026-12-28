package io.github.lechaosx.dlna

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.Response.Status
import java.io.IOException
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request

class StreamProxy(
    local: InetAddress,
    private val tv: InetAddress,
    private val client: OkHttpClient,
    source: String,
    type: String? = null,
) : NanoHTTPD(local.hostAddress, 0), AutoCloseable {
    private val upstream = Request.Builder().url(source).header("Accept-Encoding", "identity").build()
    private val formats = mapOf(
        "mp4" to "video/mp4", "mkv" to "video/x-matroska", "avi" to "video/x-msvideo",
        "webm" to "video/webm", "ts" to "video/mp2t", "mpg" to "video/mpeg",
    )
    private val extension = upstream.url.pathSegments.last().substringAfterLast('.', "").lowercase()
    val mime = formats[extension] ?: type?.takeIf { it in formats.values }
        ?: probeType()?.takeIf { it in formats.values } ?: "video/mp4"
    private val path = "/${UUID.randomUUID()}/video.${formats.entries.first { it.value == mime }.key}"

    init {
        start()
    }

    val url = "http://${local.hostAddress}:$listeningPort$path"

    private fun probeType(): String? = try {
        val call = client.newCall(upstream.newBuilder().head().build())
        call.timeout().timeout(4, TimeUnit.SECONDS)
        call.execute().use { it.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase() }
    } catch (_: IOException) {
        null
    }

    override fun serve(session: IHTTPSession): Response {
        if (session.remoteIpAddress != tv.hostAddress || session.uri != path ||
            session.method !in listOf(Method.HEAD, Method.GET)
        ) return newFixedLengthResponse(Status.NOT_FOUND, MIME_PLAINTEXT, "")

        val request = upstream.newBuilder().method(session.method.name, null)
        session.headers["range"]?.let { request.header("Range", it) }
        val response = try {
            client.newCall(request.build()).execute()
        } catch (_: IOException) {
            return newFixedLengthResponse(Status.INTERNAL_ERROR, MIME_PLAINTEXT, "")
        }
        val status = Status.lookup(response.code) ?: Status.INTERNAL_ERROR
        val contentType = response.header("Content-Type")?.takeIf { it.startsWith("video/") } ?: mime
        val length = response.header("Content-Length")?.toLongOrNull() ?: -1L
        val stream = response.body.byteStream()
        val result = if (length >= 0) newFixedLengthResponse(status, contentType, stream, length)
            else newChunkedResponse(status, contentType, stream)
        for (name in listOf("Accept-Ranges", "Content-Range")) {
            response.header(name)?.let { result.addHeader(name, it) }
        }
        result.closeConnection(true)
        return result
    }

    override fun close() {
        stop()
        client.dispatcher.cancelAll()
    }
}
