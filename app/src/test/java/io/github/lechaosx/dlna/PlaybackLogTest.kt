package io.github.lechaosx.dlna

import io.github.lechaosx.dlna.PlaybackLog.Entry
import io.github.lechaosx.dlna.PlaybackLog.Event
import io.github.lechaosx.dlna.StreamProxy.Source
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlaybackLogTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun keepsOnlyRecentEventsAcrossRestartsAndClearsThem() {
        var time = 0L
        val log = PlaybackLog(folder.root) { time++ }
        repeat(90) { log.record(Event.DEVICE_ERROR, 714) }
        val reopened = PlaybackLog(folder.root)
        assertEquals((10L..89L).map { Entry(it, Event.DEVICE_ERROR, 714) }, reopened.read())
        reopened.clear()
        assertTrue(log.read().isEmpty())
    }

    @Test fun recordsOnlyTransitionsAndPeriodicPlayingPositions() {
        var time = 0L
        val log = PlaybackLog(folder.root) { time }
        val playing = DlnaRenderer.Status("PLAYING", DlnaRenderer.Position(10000L, 500000L), null)
        log.record(Event.START)
        log.status(playing)
        repeat(3) {
            log.source(Source.WAITING)
            log.status(playing)
        }
        log.source(Source.FAILED)
        log.source(Source.READY, System.nanoTime())
        time += 300000L
        log.status(playing.copy(position = DlnaRenderer.Position(310000L, 500000L)))
        log.status(playing.copy(state = "PAUSED_PLAYBACK", position = null))
        assertEquals(listOf(
            Entry(0, Event.START), Entry(0, Event.PLAYING, 10), Entry(0, Event.SOURCE_WAITING),
            Entry(0, Event.SOURCE_FAILED), Entry(0, Event.SOURCE_RECOVERED),
            Entry(time, Event.PLAYING, 310), Entry(time, Event.PAUSED)
        ), log.read())
    }

    @Test fun requiresFreshVideoBytesToReportSourceRecovery() {
        val log = PlaybackLog(folder.root)
        val stale = System.nanoTime() - 1_000_000_000
        log.source(Source.WAITING, stale)
        log.source(Source.READY, stale)
        log.source(Source.FAILED, stale)
        log.source(Source.READY, 0L)
        assertEquals(listOf(Event.SOURCE_WAITING, Event.SOURCE_FAILED), log.read().map { it.event })
        log.source(Source.READY, System.nanoTime())
        assertEquals(Event.SOURCE_RECOVERED, log.read().last().event)
    }

    @Test fun distinguishesFailedStartFromDroppedConnection() {
        val log = PlaybackLog(folder.root)
        log.connectionFailure(monitoring = false)
        log.connectionFailure(monitoring = true)
        assertEquals(listOf(Event.CONNECTION_FAILED, Event.CONNECTION_LOST), log.read().map { it.event })
    }

    @Test fun unavailableStorageDoesNotInterruptPlayback() {
        val log = PlaybackLog(folder.newFile())
        log.record(Event.START)
        log.clear()
        assertTrue(log.read().isEmpty())
    }
}
