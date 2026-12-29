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
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.ConnectivityManager
import android.util.Log
import io.github.lechaosx.dlna.DlnaRenderer.Command
import java.net.Inet4Address
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient

sealed interface Playback {
    data object Searching : Playback
    data class Pick(val devices: List<String>, val test: Boolean, val select: (Int) -> Unit) : Playback
    data class Starting(val name: String) : Playback
    data class Playing(val title: String, val description: String) : Playback
    data class Failure(val message: String, val source: Intent? = null, val hint: String? = null) : Playback
    data object Finished : Playback
}

class PlaybackService : Service() {
    companion object {
        const val STOP = "stop"
        private val status = MutableStateFlow<Playback>(Playback.Finished)
        val playback = status.asStateFlow()

        fun start(context: Context, source: Intent) {
            status.value = Playback.Searching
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
    private var commands: Channel<Command>? = null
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
            override fun onPlay() { commands?.trySend(Command.PLAY) }
            override fun onPause() { commands?.trySend(Command.PAUSE) }
            override fun onSeekTo(pos: Long) { commands?.trySend(Command.Seek(pos)) }
            override fun onStop() {
                startService(Intent(this@PlaybackService, PlaybackService::class.java).setAction(STOP))
            }
            override fun onCustomAction(action: String, extras: android.os.Bundle?) {
                if (action == STOP) onStop()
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

    private fun notification(title: String, description: String, paused: Boolean? = null): Notification {
        val style = Notification.MediaStyle().setMediaSession(media.sessionToken)
        if (paused == null) style.setShowActionsInCompactView(0) else style.setShowActionsInCompactView(0, 1)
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
                    addAction(if (paused) action("play", "Play", android.R.drawable.ic_media_play)
                        else action("pause", "Pause", android.R.drawable.ic_media_pause))
                }
            }
            .addAction(action(STOP, "Stop", R.drawable.stop))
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
            .addCustomAction(STOP, "Stop", R.drawable.stop)
            .build())
        media.isActive = true
        startForeground(1, notification(title, description))
    }

    private fun updateMedia(playing: Playback.Playing, state: Int, position: DlnaRenderer.Position?, metadataChanged: Boolean) {
        val paused = state == PlaybackState.STATE_PAUSED
        val toggle = if (paused) PlaybackState.ACTION_PLAY else PlaybackState.ACTION_PAUSE
        val seek = if (position != null) PlaybackState.ACTION_SEEK_TO else 0L
        if (metadataChanged) {
            media.setMetadata(metadata(playing.title, playing.description, position?.duration))
        }
        media.setPlaybackState(PlaybackState.Builder()
            .setState(state, position?.millis ?: PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                if (state == PlaybackState.STATE_PLAYING) 1f else 0f)
            .setActions(toggle or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or seek)
            .addCustomAction(STOP, "Stop", R.drawable.stop)
            .build())
        if (status.value != playing) {
            status.value = playing
            media.isActive = true
            startForeground(1, notification(playing.title, playing.description, paused))
        }
    }

    override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {
        if (intent.action == "play" || intent.action == "pause") {
            commands?.trySend(if (intent.action == "play") Command.PLAY else Command.PAUSE) ?: stopSelf(startId)
            return START_NOT_STICKY
        }
        val previous = session
        val controls = Channel<Command>(Channel.BUFFERED)
        commands = controls
        val stopping = intent.action == STOP
        if (!stopping) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.cancel(2)
            manager.createNotificationChannel(NotificationChannel("tv", "Playback", NotificationManager.IMPORTANCE_LOW))
            connecting(Playback.Searching, "Searching for TVs…")
        }
        session = scope.launch {
            control.dispatcher.cancelAll()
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
                    else -> "Discovering TVs"
                }
                val reason = (e as? RendererFault)?.code?.let { "UPnP $it" } ?: e.javaClass.simpleName
                Log.w("DLNA", "$stage failed: $reason")
                Playback.Failure(when {
                    e is RendererFault -> "TV rejected the playback request"
                    status.value is Playback.Playing -> "Lost connection to the TV"
                    else -> "Couldn’t connect to the TV"
                })
            }
            ensureActive()
            status.value = if (result is Playback.Failure) result.copy(source = intent) else result
            if (result is Playback.Failure) {
                val error = Notification.Builder(this@PlaybackService, "tv")
                    .setSmallIcon(R.drawable.tv)
                    .setContentTitle(getString(R.string.app_name))
                    .setContentText(result.message)
                    .build()
                getSystemService(NotificationManager::class.java).notify(2, error)
            }
            // Notification actions also advance the service start ID during this cast.
            withContext(Dispatchers.Main.immediate) {
                if (commands === controls) {
                    commands = null
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun cast(intent: Intent, controls: Channel<Command>): Playback {
        val network = getSystemService(ConnectivityManager::class.java)
        val local = network.getLinkProperties(network.activeNetwork)?.linkAddresses
            ?.map { it.address }?.filterIsInstance<Inet4Address>()?.firstOrNull()
            ?: return Playback.Failure("Connect to your TV’s Wi-Fi network")
        val devices = discover(local, control)
        if (devices.isEmpty()) {
            val hint = getString(R.string.check_wifi)
            return Playback.Failure("No TV found", hint = if (intent.data == null) {
                hint + "\n\n" + getString(R.string.external_player_hint)
            } else hint)
        }
        val source = intent.dataString
        val selection = CompletableDeferred<Int>()
        val picker = Playback.Pick(devices.map { it.name }, test = source == null) { selection.complete(it) }
        connecting(picker, "Choose a TV")
        val tv = devices[selection.await()]
        connecting(Playback.Starting(tv.name), "Connecting to ${tv.name}…")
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
                var duration: Long? = null
                val finished = tv.monitor(controls) { (state, position, volume) ->
                    if (volume == null && provider != null) {
                        media.setPlaybackToRemote(fixed)
                        provider = null
                    } else if (volume != null && provider == null) {
                        provider = object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, 100, volume) {
                            override fun onSetVolumeTo(value: Int) { controls.trySend(Command.Volume(value)) }
                            override fun onAdjustVolume(direction: Int) {
                                if (direction == 1 || direction == -1) controls.trySend(Command.Volume(direction, relative = true))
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
                    val playing = Playback.Playing(proxy.title, description)
                    updateMedia(playing, when {
                        state == "PAUSED_PLAYBACK" -> PlaybackState.STATE_PAUSED
                        state == "PLAYING" && source == StreamProxy.Source.READY -> PlaybackState.STATE_PLAYING
                        else -> PlaybackState.STATE_BUFFERING
                    }, position, status.value != playing || duration != position?.duration)
                    duration = position?.duration
                }
                return when {
                    proxy.sourceState() == StreamProxy.Source.FAILED -> Playback.Failure("Video source unavailable")
                    !finished -> Playback.Failure("TV couldn’t play this video")
                    else -> Playback.Finished
                }
            } finally {
                media.isActive = false
                if (!currentCoroutineContext().isActive) runCatching { tv.stop() }
            }
        }
    }

    override fun onDestroy() {
        control.dispatcher.cancelAll()
        scope.cancel()
        media.release()
        super.onDestroy()
    }
}
