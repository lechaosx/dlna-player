package io.github.lechaosx.dlna

import io.github.lechaosx.dlna.DlnaRenderer.Command
import io.github.lechaosx.dlna.DlnaRenderer.Status
import kotlinx.coroutines.channels.Channel
import kotlin.math.abs

internal class PlaybackControls(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    val commands = Channel<Command>(Channel.UNLIMITED)
    var onChange: (Status) -> Unit = {}
    private var displayed: Status? = null
    private var sampledAt = 0L
    private var seek: Command.Seek? = null
    private var transport: Command.SetPaused? = null
    private var seekUntil = 0L
    private var transportUntil = 0L

    private var closed = false

    @Synchronized fun close() {
        closed = true
        displayed = null
        onChange = {}
    }

    private fun publish(status: Status) {
        displayed = status
        sampledAt = clock()
        onChange(status)
    }

    @Synchronized fun toggle() {
        send(Command.SetPaused(displayed?.state != "PAUSED_PLAYBACK"))
    }

    @Synchronized fun send(command: Command) {
        val current = displayed ?: return
        val elapsed = if (current.state == "PLAYING" && seek == null) clock() - sampledAt else 0L
        val position = current.position?.let { it.copy(millis = (it.millis + elapsed).coerceAtMost(it.duration)) }
        when (command) {
            is Command.Seek -> {
                if (position == null) return
                val base = if (command.relative) position.millis else 0L
                val target = (base + command.millis).coerceIn(0, position.duration)
                val request = Command.Seek(target)
                seek = request
                seekUntil = Long.MAX_VALUE
                commands.trySend(request)
                publish(current.copy(position = position.copy(millis = target)))
            }
            is Command.SetPaused -> {
                transport = command
                transportUntil = Long.MAX_VALUE
                commands.trySend(command)
                publish(current.copy(state = command.state, position = position))
            }
            is Command.Volume -> commands.trySend(command)
        }
    }

    // Only the latest request can release its optimistic state, even for pause → play → pause.
    @Synchronized fun completed(command: Command, accepted: Boolean) {
        val until = if (accepted) clock() + 5000 else 0L
        if (command === seek) seekUntil = until
        if (command === transport) transportUntil = until
    }

    @Synchronized fun report(status: Status) {
        if (closed) return
        val now = clock()
        val target = seek
        if (now >= seekUntil || seekUntil != Long.MAX_VALUE && target != null &&
            status.position != null && abs(status.position.millis - target.millis) < 2000
        ) seek = null
        if (now >= transportUntil || transportUntil != Long.MAX_VALUE && status.state == transport?.state) {
            transport = null
        }
        publish(status.copy(
            position = if (seek != null) displayed?.position else status.position,
            state = transport?.state ?: status.state,
        ))
    }
}
