package io.github.lechaosx.dlna

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.Response.Status
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.logging.Logger
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response as HttpResponse

private val log = Logger.getLogger("DLNA")
private const val BYTE_SEEK = "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
private val byteRange = Regex("""bytes \d+-\d+/(?:\d+|\*)""", RegexOption.IGNORE_CASE)

private fun filename(disposition: String): String? {
    val encoded = Regex("""(?i);\s*filename\*\s*=\s*UTF-8'[^']*'([^;]+)""").find(disposition)
    if (encoded != null) {
        try {
            return URLDecoder.decode(encoded.groupValues[1].trim().replace("+", "%2B"), "UTF-8")
        } catch (_: IllegalArgumentException) {
            // Invalid percent escapes can still have a plain filename fallback.
        }
    }
    return Regex("""(?i);\s*filename\s*=\s*("[^"]*"|[^;]+)""").find(disposition)
        ?.groupValues?.get(1)?.trim()?.removeSurrounding("\"")
}

private fun String.cleanTitle() = filterNot { it.isISOControl() || it == '\uFFFE' || it == '\uFFFF' }
    .trim().take(200).dropLastWhile { it.isHighSurrogate() }.ifBlank { null }

class StreamProxy(
    local: InetAddress,
    private val tv: InetAddress,
    client: OkHttpClient,
    source: String,
    type: String? = null,
    title: String? = null,
    subtitle: String? = null,
) : NanoHTTPD(local.hostAddress, 0), AutoCloseable {
    // OkHttp's dispatcher stops tracking blocking calls once headers arrive, before the body is read.
    private val active = ConcurrentHashMap.newKeySet<Call>()
    @Volatile private var closed = false
    private val mediaClient = client.newBuilder().eventListener(object : EventListener() {
        override fun callStart(call: Call) {
            active.add(call)
            if (closed) call.cancel()
        }

        override fun callEnd(call: Call) {
            active.remove(call)
        }

        override fun callFailed(call: Call, ioe: IOException) {
            active.remove(call)
        }
    }).build()

    private val upstream = Request.Builder().url(source).header("Accept-Encoding", "identity").build()
    private val formats = mapOf(
        "mp4" to "video/mp4", "mkv" to "video/x-matroska", "avi" to "video/x-msvideo",
        "webm" to "video/webm", "ts" to "video/mp2t", "mpg" to "video/mpeg",
    )
    private val leaf = upstream.url.pathSegments.last()
    private val extension = leaf.substringAfterLast('.', "").lowercase()
    private val knownType = formats[extension] ?: type?.takeIf { it in formats.values }
    private val supplied = title?.cleanTitle()?.takeUnless { "://" in it || it.startsWith("magnet:", true) }
    private val headers = if (knownType == null || supplied == null) probe() else null
    val features = if (headers?.get("Accept-Ranges").equals("bytes", true)) BYTE_SEEK else "*"
    val mime = knownType ?: headers?.get("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
        ?.takeIf { it in formats.values } ?: "video/mp4"
    val title = supplied ?: headers?.get("Content-Disposition")?.let(::filename)?.let(::fileTitle)
        ?: leaf.takeIf { extension in formats }?.let(::fileTitle) ?: "Video"
    private val path = "/${UUID.randomUUID()}/video.${formats.entries.first { it.value == mime }.key}"
    private val subtitlePath = path.substringBeforeLast('.') + ".srt"
    private val track = subtitle?.toHttpUrlOrNull()
    private val captions by lazy { track?.let { mediaClient.fetchSubtitle(it) } }

    init {
        start()
    }

    val url = "http://${local.hostAddress}:$listeningPort$path"
    val subtitleUrl = track?.let { "http://${local.hostAddress}:$listeningPort$subtitlePath" }

    private fun fileTitle(filename: String): String? {
        val name = filename.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')
        if (name.matches(Regex("[a-zA-Z0-9_-]{24,}")) || name.none { it.isLetter() }) return null
        return name.cleanTitle()
    }

    private fun probe(): Headers? = try {
        val call = mediaClient.newCall(upstream.newBuilder().head().build())
        call.timeout().timeout(4, TimeUnit.SECONDS)
        call.execute().use { if (it.isSuccessful) it.headers else null }
    } catch (_: IOException) {
        null
    }

    override fun serve(session: IHTTPSession): Response {
        fun missing() = newFixedLengthResponse(Status.NOT_FOUND, MIME_PLAINTEXT, "")
        if (session.remoteIpAddress != tv.hostAddress || session.method !in listOf(Method.HEAD, Method.GET)) {
            return missing()
        }
        if (session.uri == subtitlePath) {
            val data = captions ?: return missing()
            val body = if (session.method == Method.HEAD) byteArrayOf().inputStream() else data.inputStream()
            return newFixedLengthResponse(Status.OK, "text/srt", body, data.size.toLong())
                .apply { closeConnection(true) }
        }
        if (session.uri != path) return missing()

        val request = upstream.newBuilder().method(session.method.name, null)
        session.headers["range"]?.let { request.header("Range", it) }
        val response = try {
            mediaClient.newCall(request.build()).execute()
        } catch (e: IOException) {
            log.warning("Source request failed: " + e.javaClass.simpleName)
            return newFixedLengthResponse(Status.INTERNAL_ERROR, MIME_PLAINTEXT, "")
        }
        if (!response.isSuccessful) log.warning("Source HTTP " + response.code)
        val status = Status.lookup(response.code) ?: Status.INTERNAL_ERROR
        val contentType = response.header("Content-Type")?.takeIf { it.startsWith("video/") } ?: mime
        val length = response.header("Content-Length")?.toLongOrNull() ?: -1L
        val stream = if (session.method == Method.GET && length > 0) mediaStream(response, length)
            else response.body.byteStream()
        val result = if (length >= 0) newFixedLengthResponse(status, contentType, stream, length)
            else newChunkedResponse(status, contentType, stream)
        val contentRange = response.header("Content-Range")
        contentRange?.let { result.addHeader("Content-Range", it) }
        val accepts = response.header("Accept-Ranges")
        val partial = response.code == 206 && byteRange.matches(contentRange.orEmpty())
        if (partial || (response.code == 200 && accepts.equals("bytes", true))) {
            // LG webOS uses DLNA feature headers to enable seeking on the remote.
            result.addHeader("Accept-Ranges", "bytes")
            result.addHeader("contentFeatures.dlna.org", BYTE_SEEK)
            result.addHeader("transferMode.dlna.org", "Streaming")
            result.addHeader("realTimeInfo.dlna.org", "DLNA.ORG_TLAG=*")
        } else if (accepts != null) {
            result.addHeader("Accept-Ranges", accepts)
        }
        result.closeConnection(true)
        return result
    }

    private fun mediaStream(response: HttpResponse, length: Long): java.io.InputStream {
        val body = response.body.byteStream()
        val range = when {
            response.code == 206 -> response.header("Content-Range")
            response.code == 200 && response.header("Accept-Ranges").equals("bytes", true) ->
                "bytes 0-" + (length - 1) + "/" + length
            else -> null
        } ?: return body
        val start = range.substringAfter("bytes ").substringBefore('-').toLongOrNull() ?: return body
        val end = range.substringAfter('-').substringBefore('/').toLongOrNull() ?: return body
        if (end - start + 1 != length) return body
        return object : FilterInputStream(body) {
            private var next = start
            private var lastAttempt = start

            override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                if (next > end) return -1
                val read = try {
                    super.read(buffer, offset, count).also { if (it == -1) throw EOFException() }
                } catch (e: IOException) {
                    if (next == lastAttempt || closed ||
                        (e !is SocketTimeoutException && e !is EOFException && e !is ProtocolException)
                    ) throw e
                    lastAttempt = next
                    log.warning("Resuming source after " + e.javaClass.simpleName)
                    super.close()
                    val request = upstream.newBuilder().header("Range", "bytes=$next-$end")
                    response.header("ETag")?.takeUnless { it.startsWith("W/") }?.let { request.header("If-Range", it) }
                    val retry = mediaClient.newCall(request.build()).execute()
                    if (retry.code != 206 || retry.header("Content-Range") != "bytes $next-$end/" + range.substringAfter('/')) {
                        retry.close()
                        throw IOException("Source rejected stream resume")
                    }
                    `in` = retry.body.byteStream()
                    return read(buffer, offset, count)
                }
                next += read
                return read
            }
        }
    }

    override fun close() {
        closed = true
        active.forEach { it.cancel() }
        stop()
    }
}
