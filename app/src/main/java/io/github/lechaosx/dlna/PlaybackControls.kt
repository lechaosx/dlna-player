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
    private var retryOnPlay = false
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

    private fun Status.estimatedPosition(): DlnaRenderer.Position? {
        val sample = position ?: return null
        if (state != "PLAYING" || seek != null) return sample
        val elapsed = (clock() - sampledAt).coerceAtMost(PLAYBACK_POLL_MS)
        return sample.copy(millis = (sample.millis + elapsed).coerceAtMost(sample.duration))
    }

    @Synchronized fun send(command: Command) {
        val current = displayed ?: return
        val position = current.estimatedPosition()
        when (command) {
            is Command.Seek -> {
                if (position == null) return
                val base = if (command.relative) position.millis else 0L
                val target = (base + command.millis).coerceIn(0, position.duration)
                val request = Command.Seek(target)
                retryOnPlay = current.state == "PAUSED_PLAYBACK" || (seek != null && retryOnPlay)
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

    @Synchronized fun pollFailed() {
        val current = displayed ?: return
        if (current.state != "PAUSED_PLAYBACK") {
            publish(current.copy(state = "WAITING_FOR_DEVICE", position = current.estimatedPosition()))
        }
    }

    @Synchronized fun report(status: Status, waiting: Boolean = false) {
        if (closed) return
        val now = clock()
        val target = seek
        if (target != null && seekUntil != Long.MAX_VALUE) {
            when {
                status.position != null && abs(status.position.millis - target.millis) < 2000 -> seek = null
                // Some renderers reject or silently ignore Seek while paused.
                retryOnPlay && status.state == "PLAYING" -> {
                    retryOnPlay = false
                    seekUntil = Long.MAX_VALUE
                    commands.trySend(target)
                }
                !retryOnPlay && now >= seekUntil -> seek = null
            }
        }
        if (now >= transportUntil || transportUntil != Long.MAX_VALUE && status.state == transport?.state) {
            transport = null
        }
        // A renderer may keep reporting PLAYING while waiting for video data.
        val previous = displayed
        val stalled = status.position != null && previous?.position == status.position &&
            (previous.state == "BUFFERING" || previous.state == "PLAYING" && now - sampledAt >= PLAYBACK_POLL_MS)
        val keepPosition = seek != null || (status.state == "PAUSED_PLAYBACK" && status.position == null)
        val state = transport?.state ?: status.state
        publish(status.copy(
            position = if (keepPosition) displayed?.position else status.position,
            state = if (state == "PLAYING" && (waiting || stalled)) "BUFFERING" else state,
        ))
    }
}
