package io.github.lechaosx.dlna

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.Response.Status
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.logging.Logger
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response as HttpResponse
import okhttp3.ResponseBody.Companion.toResponseBody

private val log = Logger.getLogger("DLNA")
private const val BYTE_SEEK = "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
private val byteRange = Regex("""bytes \d+-\d+/(?:\d+|\*)""", RegexOption.IGNORE_CASE)

internal fun testVideoClient(bytes: ByteArray) = OkHttpClient.Builder().addInterceptor { chain ->
    val request = chain.request()
    val response = HttpResponse.Builder().request(request).protocol(Protocol.HTTP_1_1)
        .message("Test video").header("Content-Type", "video/mp4").header("Accept-Ranges", "bytes")
    val range = request.header("Range")?.let { Regex("""bytes=(\d+)-(\d*)""").matchEntire(it) }
    val start = range?.groupValues?.get(1)?.toIntOrNull() ?: 0
    val end = (range?.groupValues?.get(2)?.toIntOrNull() ?: bytes.lastIndex).coerceAtMost(bytes.lastIndex)
    if (start > end) {
        response.code(416).header("Content-Range", "bytes */${bytes.size}").body(ByteArray(0).toResponseBody()).build()
    } else {
        if (range == null) response.code(200)
        else response.code(206).header("Content-Range", "bytes $start-$end/${bytes.size}")
        val data = when {
            request.method == "HEAD" -> ByteArray(0)
            range == null -> bytes
            else -> bytes.copyOfRange(start, end + 1)
        }
        response.header("Content-Length", (end - start + 1).toString()).body(data.toResponseBody()).build()
    }
}.build()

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

private val formats = mapOf(
    "mp4" to "video/mp4", "mkv" to "video/x-matroska", "avi" to "video/x-msvideo",
    "webm" to "video/webm", "ts" to "video/mp2t", "mpg" to "video/mpeg",
)

private fun fileTitle(filename: String): String? {
    val name = filename.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')
    if (name.matches(Regex("[a-zA-Z0-9_-]{24,}")) || name.none { it.isLetter() }) return null
    return name.cleanTitle()
}

internal fun videoTitle(title: String?, leaf: String, disposition: () -> String? = { null }): String? =
    title?.cleanTitle()?.takeUnless { "://" in it || it.startsWith("magnet:", true) }
        ?: disposition()?.let(::filename)?.let(::fileTitle)
        ?: leaf.takeIf { it.substringAfterLast('.', "").lowercase() in formats }?.let(::fileTitle)

class StreamProxy(
    local: InetAddress,
    private val tv: InetAddress,
    client: OkHttpClient,
    source: String,
    type: String? = null,
    title: String? = null,
    prepared: Headers? = null,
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
    private val leaf = upstream.url.pathSegments.last()
    private val extension = leaf.substringAfterLast('.', "").lowercase()
    private val knownType = formats[extension] ?: type?.takeIf { it in formats.values }
    private val headers by lazy { prepared ?: probe() }
    val features get() = if (headers?.get("Accept-Ranges").equals("bytes", true)) BYTE_SEEK else "*"
    val mime = knownType ?: headers?.get("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
        ?.takeIf { it in formats.values } ?: "video/mp4"
    val title = videoTitle(title, leaf) { headers?.get("Content-Disposition") } ?: "Video"
    private val path = "/${UUID.randomUUID()}/video.${formats.entries.first { it.value == mime }.key}"

    init {
        start()
    }

    val url = "http://${local.hostAddress}:$listeningPort$path"

    internal enum class Source { READY, WAITING, FAILED }

    // A seek can leave an earlier request blocked after the TV starts reading a new range.
    @Volatile private var latest: VideoRequest? = null
    @Volatile private var lastRead = 0L
    internal val latestRead get() = latest?.readAt ?: 0L

    internal fun hasRecentProgress(now: Long = System.nanoTime()): Boolean {
        val last = lastRead
        return last != 0L && now - last < TimeUnit.SECONDS.toNanos(15)
    }

    internal fun sourceState(now: Long = System.nanoTime()): Source {
        val request = latest ?: return Source.READY
        val since = request.pendingSince
        return when {
            request.failed -> Source.FAILED
            since != 0L && now - since >= TimeUnit.SECONDS.toNanos(10) -> Source.WAITING
            else -> Source.READY
        }
    }

    private inner class VideoRequest {
        @Volatile var pendingSince = System.nanoTime()
        @Volatile var failed = false
        @Volatile var readAt = 0L

        fun track(stream: java.io.InputStream) = object : FilterInputStream(stream) {
            override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                pendingSince = System.nanoTime()
                try {
                    return super.read(buffer, offset, count).also {
                        if (it > 0) {
                            readAt = System.nanoTime()
                            lastRead = readAt
                        }
                    }
                } catch (e: IOException) {
                    failed = true
                    throw e
                } finally {
                    pendingSince = 0
                }
            }
        }
    }

    private fun probe(): Headers? = try {
        val call = mediaClient.newCall(upstream.newBuilder().head().build())
        call.timeout().timeout(4, TimeUnit.SECONDS)
        call.execute().use { if (it.isSuccessful) it.headers else null }
    } catch (_: IOException) {
        null
    }

    override fun serve(session: IHTTPSession): Response {
        if (session.remoteIpAddress != tv.hostAddress || session.uri != path ||
            session.method !in listOf(Method.HEAD, Method.GET)
        ) return newFixedLengthResponse(Status.NOT_FOUND, MIME_PLAINTEXT, "")

        val request = upstream.newBuilder().method(session.method.name, null)
        session.headers["range"]?.let { request.header("Range", it) }
        val video = if (session.method == Method.GET) VideoRequest().also { latest = it } else null
        val response = try {
            mediaClient.newCall(request.build()).execute()
        } catch (e: IOException) {
            video?.failed = true
            log.warning("Source request failed: " + e.javaClass.simpleName)
            return newFixedLengthResponse(Status.INTERNAL_ERROR, MIME_PLAINTEXT, "")
        }
        video?.pendingSince = 0
        video?.failed = !response.isSuccessful && response.code != 416
        if (!response.isSuccessful) log.warning("Source HTTP " + response.code)
        val status = Status.lookup(response.code) ?: Status.INTERNAL_ERROR
        val contentType = response.header("Content-Type")?.takeIf { it.startsWith("video/") } ?: mime
        val length = response.header("Content-Length")?.toLongOrNull() ?: -1L
        val body = if (video != null && length > 0) mediaStream(response, length)
            else response.body.byteStream()
        val stream = if (video != null && response.isSuccessful) video.track(body) else body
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
                        (e !is SocketException && e !is SocketTimeoutException && e !is EOFException && e !is ProtocolException)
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

internal suspend fun prepareVideo(client: OkHttpClient, source: String): Headers? {
    val upstream = Request.Builder().url(source).header("Accept-Encoding", "identity").build()
    var rejectedRange = false
    suspend fun read(request: Request): Headers? = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        if (request.method == "HEAD") call.timeout().timeout(4, TimeUnit.SECONDS)
        continuation.invokeOnCancellation { call.cancel() }
        val headers = try {
            call.execute().use { response ->
                when {
                    request.method == "HEAD" -> response.headers.takeIf { response.isSuccessful }
                    response.code in listOf(400, 403, 416) -> {
                        rejectedRange = true
                        null
                    }
                    !response.isSuccessful || !response.body.source().request(1) -> null
                    response.code == 206 && byteRange.matches(response.header("Content-Range").orEmpty()) ->
                        response.headers.newBuilder().set("Accept-Ranges", "bytes").build()
                    else -> response.headers
                }
            }
        } catch (_: IOException) {
            null
        }
        continuation.resume(headers)
    }
    val headers = read(upstream.newBuilder().header("Range", "bytes=0-0").build())
    if (rejectedRange) return read(upstream)
    if (headers == null || headers["Accept-Ranges"] != null) return headers
    // Some sources advertise byte seeking only on HEAD.
    val head = read(upstream.newBuilder().head().build())
    return if (head?.get("Accept-Ranges").equals("bytes", true))
        headers.newBuilder().set("Accept-Ranges", "bytes").build() else headers
}
