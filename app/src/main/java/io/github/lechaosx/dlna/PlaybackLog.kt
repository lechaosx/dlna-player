package io.github.lechaosx.dlna

import java.io.File
import java.io.IOException

internal class PlaybackLog(directory: File, private val clock: () -> Long = System::currentTimeMillis) {
    enum class Event {
        START, PLAYING, PAUSED, BUFFERING, SOURCE_WAITING, SOURCE_FAILED, SOURCE_RECOVERED,
        CONTROL_FAILED, CONTROL_RECOVERED, DEVICE_STOPPED, DEVICE_ERROR, USER_STOP, NO_NETWORK,
        CONNECTION_FAILED, CONNECTION_LOST, START_TIMEOUT, PREPARING
    }

    data class Entry(val time: Long, val event: Event, val detail: Int? = null)

    private val file = File(directory, "playback.log")
    private val pending = File(directory, "playback.tmp")
    private var lastSource = StreamProxy.Source.READY
    private var interruptedAt = 0L
    private var lastState: Event? = null
    private var lastSample = 0L

    fun read(): List<Entry> = try {
        file.readLines().mapNotNull { line ->
            val fields = line.split(' ')
            val time = fields[0].toLongOrNull() ?: return@mapNotNull null
            val event = Event.entries.find { it.name == fields.getOrNull(1) } ?: return@mapNotNull null
            Entry(time, event, fields.getOrNull(2)?.toIntOrNull())
        }
    } catch (_: IOException) {
        emptyList()
    }

    fun clear(): Unit = synchronized(PlaybackLog::class.java) {
        pending.delete()
        file.delete()
    }

    fun record(event: Event, detail: Int? = null): Unit = synchronized(PlaybackLog::class.java) {
        val entries = read().takeLast(79) + Entry(clock(), event, detail)
        try {
            pending.writeText(entries.joinToString("\n") { "${it.time} ${it.event.name} ${it.detail ?: ""}" })
            pending.renameTo(file)
        } catch (_: IOException) {
            // Diagnostics must not interrupt playback when the phone runs out of space.
        }
    }

    fun connectionFailure(monitoring: Boolean) = record(if (monitoring) Event.CONNECTION_LOST else Event.CONNECTION_FAILED)

    fun source(state: StreamProxy.Source, lastRead: Long = 0L) {
        if (state == lastSource) return
        // A fresh range request is READY before its first byte arrives.
        if (state == StreamProxy.Source.READY) {
            if (lastRead == 0L || lastRead <= interruptedAt) return
        } else interruptedAt = System.nanoTime()
        lastSource = state
        record(when (state) {
            StreamProxy.Source.WAITING -> Event.SOURCE_WAITING
            StreamProxy.Source.FAILED -> Event.SOURCE_FAILED
            StreamProxy.Source.READY -> Event.SOURCE_RECOVERED
        })
    }

    fun status(status: DlnaRenderer.Status) {
        val state = when (status.state) {
            "PLAYING" -> Event.PLAYING
            "PAUSED_PLAYBACK" -> Event.PAUSED
            else -> Event.BUFFERING
        }
        val now = clock()
        if (state == lastState && (state != Event.PLAYING || now - lastSample < 300_000)) return
        lastSample = now
        lastState = state
        record(state, status.position?.millis?.let { (it / 1000).toInt() })
    }
}
