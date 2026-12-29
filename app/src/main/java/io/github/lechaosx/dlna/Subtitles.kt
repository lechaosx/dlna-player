package io.github.lechaosx.dlna

import android.net.Uri
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

internal fun subtitleTracks(extra: (String) -> Any?): List<String> {
    val tracks = linkedSetOf<String>()
    // MX Player lists enabled URIs separately from all available subtitle tracks.
    for (key in listOf("subs.enable", "subs", "subtitle", "subtitles", "subtitleUrl")) {
        val values = when (val value = extra(key)) {
            is Array<*> -> value.asList()
            is List<*> -> value
            else -> listOf(value)
        }
        for (value in values) {
            if (value is String || value is Uri) {
                value.toString().toHttpUrlOrNull()?.let { tracks.add(it.toString()) }
            }
        }
    }
    return tracks.toList()
}

internal fun OkHttpClient.fetchSubtitle(url: HttpUrl): ByteArray? {
    val call = newCall(Request.Builder().url(url).build())
    call.timeout().timeout(8, TimeUnit.SECONDS)
    return try {
        call.execute().use { response ->
            if (!response.isSuccessful) return null
            val source = response.body.source()
            if (source.request(2 * 1024 * 1024L)) return null
            val text = source.readUtf8().removePrefix("\uFEFF")
            if ("-->" !in text) return null
            if (text.startsWith("WEBVTT")) webVttToSrt(text) else text.toByteArray()
        }
    } catch (_: IOException) {
        null
    }
}

private fun webVttToSrt(text: String): ByteArray? {
    val time = """(?:\d+:)?\d{2}:\d{2}\.\d{3}"""
    val timing = Regex("""^($time)\s+-->\s+($time).*""")
    fun stamp(value: String) = (if (value.length == 9) "00:$value" else value).replace('.', ',')
    var number = 0
    val cues = text.replace("\r\n", "\n").split(Regex("\n{2,}")).mapNotNull { block ->
        val lines = block.lines()
        val index = lines.indexOfFirst { "-->" in it }
        if (index < 0 || index == lines.lastIndex) return@mapNotNull null
        val (start, end) = timing.matchEntire(lines[index])?.destructured ?: return@mapNotNull null
        val content = lines.drop(index + 1).joinToString("\n")
        "${++number}\n${stamp(start)} --> ${stamp(end)}\n$content"
    }
    return cues.joinToString("\n\n").takeIf { it.isNotEmpty() }?.toByteArray()
}
