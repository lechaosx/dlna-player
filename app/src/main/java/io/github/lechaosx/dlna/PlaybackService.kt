package io.github.lechaosx.dlna

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.ConnectivityManager
import android.util.Log
import io.github.lechaosx.dlna.DlnaRenderer.Command
import java.net.Inet4Address
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.selects.select
import okhttp3.OkHttpClient

sealed interface Playback {
    data class Pick(
        val test: Boolean,
        val title: String? = null,
        val devices: List<Device> = emptyList(),
        val searching: Boolean = true,
        val onSelect: (Int) -> Unit = {},
    ) : Playback {
        data class Device(val name: String, val audioOnly: Boolean)

        fun select(index: Int) {
            if (!devices[index].audioOnly) onSelect(index)
        }
    }
    data class Starting(val name: String) : Playback
    data class Playing(
        val title: String,
        val description: String,
        val duration: Long?,
        val state: PlaybackState,
        val controls: MediaController.TransportControls,
    ) : Playback
    data class Failure(
        val message: String,
        val source: Intent? = null,
        val hint: String? = null,
        val action: String = "Retry",
    ) : Playback
    data object Finished : Playback
}

class PlaybackService : Service() {
    companion object {
        const val STOP = "stop"
        const val TOGGLE = "toggle"
        const val BACK = "back"
        const val FORWARD = "forward"

        private fun command(action: String?) = when (action) {
            "play" -> Command.SetPaused(false)
            "pause" -> Command.SetPaused(true)
            BACK -> Command.Seek(-10_000, relative = true)
            FORWARD -> Command.Seek(10_000, relative = true)
            else -> null
        }
        private val status = MutableStateFlow<Playback>(Playback.Finished)
        val playback = status.asStateFlow()

        private fun picker(source: Intent) = Playback.Pick(
            test = source.data == null,
            title = videoTitle(source.getStringExtra(Intent.EXTRA_TITLE), source.data?.lastPathSegment.orEmpty()),
        )

        fun start(context: Context, source: Intent) {
            status.value = picker(source)
            context.startForegroundService(Intent(context, PlaybackService::class.java)
                .putExtra(Intent.EXTRA_TITLE, source.getStringExtra(Intent.EXTRA_TITLE))
                .setDataAndType(source.data, source.type))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val control = OkHttpClient.Builder()
        .followRedirects(false)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()
    private var session: Job? = null
    private var stopRequested = false
    private var commands: PlaybackControls? = null
    private lateinit var media: MediaSession
    private val art by lazy {
        Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).also { bitmap ->
            requireNotNull(getDrawable(R.drawable.media_art)).apply {
                setBounds(0, 0, bitmap.width, bitmap.height)
                draw(Canvas(bitmap))
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        media = MediaSession(this, "DLNA")
        media.setSessionActivity(showPlayback())
        media.setCallback(object : MediaSession.Callback() {
            override fun onPlay() { commands?.send(Command.SetPaused(false)) }
            override fun onPause() { commands?.send(Command.SetPaused(true)) }
            override fun onSeekTo(pos: Long) { commands?.send(Command.Seek(pos)) }
            override fun onStop() {
                startService(Intent(this@PlaybackService, PlaybackService::class.java).setAction(STOP))
            }
            override fun onCustomAction(action: String, extras: android.os.Bundle?) {
                when (action) {
                    STOP -> onStop()
                    TOGGLE -> commands?.toggle()
                    else -> command(action)?.let { commands?.send(it) }
                }
            }
        })
    }

    override fun onBind(intent: Intent) = null

    private fun showPlayback(): PendingIntent {
        val show = Intent(this, PlaybackActivity::class.java).setAction(Intent.ACTION_MAIN)
        return PendingIntent.getActivity(this, 0, show, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun action(command: String, label: String, icon: Int): Notification.Action {
        val intent = Intent(this, PlaybackService::class.java).setAction(command)
        val pending = PendingIntent.getService(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        return Notification.Action.Builder(Icon.createWithResource(this, icon), label, pending).build()
    }

    private fun notification(title: String, description: String, paused: Boolean? = null, seekable: Boolean = false): Notification {
        val style = Notification.MediaStyle().setMediaSession(media.sessionToken)
        when {
            paused == null -> style.setShowActionsInCompactView(0)
            seekable -> style.setShowActionsInCompactView(0, 1, 2)
            else -> style.setShowActionsInCompactView(0, 1)
        }
        return Notification.Builder(this, "tv")
            .setSmallIcon(R.drawable.tv)
            .setLargeIcon(art)
            .setStyle(style)
            .setContentIntent(showPlayback())
            .setContentTitle(title)
            .setContentText(description)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .apply {
                if (paused != null) {
                    if (seekable) addAction(action(BACK, getString(R.string.back_10), R.drawable.back_10))
                    addAction(if (paused) action("play", "Play", R.drawable.play)
                        else action("pause", "Pause", R.drawable.pause))
                    if (seekable) addAction(action(FORWARD, getString(R.string.forward_10), R.drawable.forward_10))
                }
            }
            .addAction(action(STOP, getString(R.string.stop), R.drawable.stop))
            .build()
    }

    private fun metadata(title: String, description: String, duration: Long? = null) =
        MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, description)
            .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art)
            .apply { duration?.let { putLong(MediaMetadata.METADATA_KEY_DURATION, it) } }
            .build()

    private fun connecting(state: Playback, description: String) {
        status.value = state
        val title = getString(R.string.app_name)
        media.setMetadata(metadata(title, description))
        media.setPlaybackState(PlaybackState.Builder()
            .setState(PlaybackState.STATE_CONNECTING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f)
            .setActions(PlaybackState.ACTION_STOP)
            .addCustomAction(STOP, getString(R.string.stop), R.drawable.stop)
            .build())
        media.isActive = true
        startForeground(1, notification(title, description))
    }

    private fun updateMedia(title: String, description: String, state: Int, position: DlnaRenderer.Position?) {
        val paused = state == PlaybackState.STATE_PAUSED
        val toggle = if (paused) PlaybackState.ACTION_PLAY else PlaybackState.ACTION_PAUSE
        val seek = if (position != null) PlaybackState.ACTION_SEEK_TO else 0L
        val playbackState = PlaybackState.Builder()
            .setState(state, position?.millis ?: PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                if (state == PlaybackState.STATE_PLAYING) 1f else 0f)
            .setActions(toggle or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or seek)
            .apply {
                if (position != null) {
                    addCustomAction(BACK, getString(R.string.back_10), R.drawable.back_10)
                    addCustomAction(FORWARD, getString(R.string.forward_10), R.drawable.forward_10)
                }
            }
            .addCustomAction(STOP, getString(R.string.stop), R.drawable.stop)
            .build()
        val previous = status.value as? Playback.Playing
        val changed = previous?.title != title || previous.description != description || previous.duration != position?.duration
        if (changed) media.setMetadata(metadata(title, description, position?.duration))
        media.setPlaybackState(playbackState)
        status.value = Playback.Playing(title, description, position?.duration, playbackState, media.controller.transportControls)
        if (changed) {
            media.isActive = true
            startForeground(1, notification(title, description, paused, position != null))
        }
    }

    override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {
        command(intent.action)?.let {
            commands?.send(it) ?: stopSelf(startId)
            return START_NOT_STICKY
        }
        val stopping = intent.action == STOP
        if (stopping && stopRequested) return START_NOT_STICKY
        val wasStopping = stopRequested
        stopRequested = stopping
        val previous = session
        commands?.close()
        val controls = PlaybackControls()
        commands = controls
        if (stopping) {
            media.isActive = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            status.value = Playback.Finished
        } else {
            val manager = getSystemService(NotificationManager::class.java)
            manager.cancel(2)
            manager.createNotificationChannel(NotificationChannel("tv", "Playback", NotificationManager.IMPORTANCE_LOW))
            connecting(picker(intent), getString(R.string.choose_tv))
        }
        session = scope.launch {
            if (!wasStopping) control.dispatcher.cancelAll()
            withContext(NonCancellable) { previous?.cancelAndJoin() }
            ensureActive()
            val result = try {
                if (stopping) Playback.Finished else cast(intent, controls)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                val stage = when (status.value) {
                    is Playback.Starting -> "Starting playback"
                    is Playback.Playing -> "Monitoring playback"
                    else -> "Discovering devices"
                }
                val reason = (e as? RendererFault)?.code?.let { "UPnP $it" } ?: e.javaClass.simpleName
                Log.w("DLNA", "$stage failed: $reason")
                when {
                    e is RendererFault -> videoRejected(e.code)
                    status.value is Playback.Playing -> Playback.Failure("Lost connection to the device")
                    else -> Playback.Failure("Couldn’t connect to the device")
                }
            }
            withContext(Dispatchers.Main.immediate) {
                if (commands !== controls) return@withContext
                commands = null
                if (result is Playback.Failure) {
                    status.value = result.copy(source = intent)
                    val error = Notification.Builder(this@PlaybackService, "tv")
                        .setSmallIcon(R.drawable.tv)
                        .setContentTitle(getString(R.string.app_name))
                        .setContentText(result.message)
                        .build()
                    getSystemService(NotificationManager::class.java).notify(2, error)
                } else status.value = result
                // Notification actions also advance the service start ID during this cast.
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun videoRejected(code: Int? = null) = Playback.Failure(
        if (code == 704 || code == 714) "This device can’t play this video format"
        else "This device couldn’t play the video",
        action = "Choose another device",
    )

    private suspend fun cast(intent: Intent, controls: PlaybackControls): Playback {
        val network = getSystemService(ConnectivityManager::class.java)
        val local = network.getLinkProperties(network.activeNetwork)?.linkAddresses
            ?.map { it.address }?.filterIsInstance<Inet4Address>()?.firstOrNull()
            ?: return Playback.Failure("Connect to your device’s Wi-Fi network")
        val source = intent.dataString
        var foundDevices = false
        val tv = chooseTV(discover(local, control), picker(intent), control.dispatcher::cancelAll) { next ->
            foundDevices = true
            withContext(Dispatchers.Main.immediate) {
                if (commands === controls) status.value = next
            }
        } ?: return if (foundDevices) {
            Playback.Failure("Only audio devices found", hint = "Turn on a device that can play video, then try again.")
        } else Playback.Failure("No devices found", hint = getString(R.string.check_wifi))
        withContext(Dispatchers.Main.immediate) {
            if (commands !== controls) throw CancellationException()
            connecting(Playback.Starting(tv.name), "Connecting to ${tv.name}…")
        }
        val client = if (source == null) testVideoClient(resources.openRawResource(R.raw.tv_test).use { it.readBytes() })
            else OkHttpClient.Builder().readTimeout(0, TimeUnit.SECONDS).build()
        val title = intent.getStringExtra(Intent.EXTRA_TITLE)
        StreamProxy(local, tv.address, client, source ?: "http://localhost/test.mp4", intent.type, title).use { proxy ->
            val features = proxy.features
            currentCoroutineContext().ensureActive()
            try {
                tv.play(proxy.url, proxy.mime, proxy.title, features)
                val fixed = object : VolumeProvider(VOLUME_CONTROL_FIXED, 0, 0) {}
                media.setPlaybackToRemote(fixed)
                var provider: VolumeProvider? = null
                controls.onChange = { (state, position, volume) ->
                    if (volume == null && provider != null) {
                        media.setPlaybackToRemote(fixed)
                        provider = null
                    } else if (volume != null && provider == null) {
                        provider = object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, 100, volume) {
                            override fun onSetVolumeTo(value: Int) { controls.send(Command.Volume(value)) }
                            override fun onAdjustVolume(direction: Int) {
                                if (direction == 1 || direction == -1) controls.send(Command.Volume(direction, relative = true))
                            }
                        }.also { media.setPlaybackToRemote(it) }
                    } else if (volume != null && volume != provider?.currentVolume) {
                        provider?.currentVolume = volume
                    }
                    val source = proxy.sourceState()
                    val description = when {
                        state == "PAUSED_PLAYBACK" -> "Paused on ${tv.name}"
                        source == StreamProxy.Source.FAILED -> "Video source unavailable"
                        source == StreamProxy.Source.WAITING -> "Waiting for video"
                        state == "PLAYING" -> "Streaming to ${tv.name}"
                        else -> "Buffering on ${tv.name}"
                    }
                    updateMedia(proxy.title, description, when {
                        state == "PAUSED_PLAYBACK" -> PlaybackState.STATE_PAUSED
                        state == "PLAYING" && source == StreamProxy.Source.READY -> PlaybackState.STATE_PLAYING
                        else -> PlaybackState.STATE_BUFFERING
                    }, position)
                }
                val finished = tv.monitor(controls.commands, controls::completed, controls::report)
                return when {
                    proxy.sourceState() == StreamProxy.Source.FAILED -> Playback.Failure("Video source unavailable")
                    !finished -> videoRejected()
                    else -> Playback.Finished
                }
            } finally {
                controls.close()
                media.isActive = false
                if (!currentCoroutineContext().isActive) runCatching { tv.stop() }
            }
        }
    }

    override fun onDestroy() {
        commands?.close()
        control.dispatcher.cancelAll()
        scope.cancel()
        media.release()
        super.onDestroy()
    }
}

internal suspend fun chooseTV(
    candidates: Flow<DlnaRenderer>,
    initial: Playback.Pick,
    cancelProbes: () -> Unit = {},
    show: suspend (Playback.Pick) -> Unit,
): DlnaRenderer? = coroutineScope {
    val devices = mutableListOf<DlnaRenderer>()
    val selection = CompletableDeferred<Int>()
    var picker = initial.copy(onSelect = { selection.complete(it) })
    val replies = candidates.produceIn(this)
    while (true) {
        val tv = select<DlnaRenderer?> {
            selection.onAwait { null }
            replies.onReceiveCatching { it.getOrNull() }
        } ?: break
        if (devices.any { it.id == tv.id }) continue
        devices.add(tv)
        picker = picker.copy(devices = picker.devices + Playback.Pick.Device(tv.name, tv.audioOnly))
        show(picker)
    }
    replies.cancel()
    if (devices.all { it.audioOnly }) return@coroutineScope null
    if (selection.isCompleted) cancelProbes() else show(picker.copy(searching = false))
    devices[selection.await()]
}
