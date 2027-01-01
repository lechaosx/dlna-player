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
import android.os.Binder
import android.os.Bundle
import android.util.Log
import io.github.lechaosx.dlna.DlnaRenderer.Command
import io.github.lechaosx.dlna.PlaybackLog.Event
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

sealed interface Playback {
    data class Starting(val description: String, val isTest: Boolean) : Playback
    data class Playing(
        val title: String,
        val description: String,
        val duration: Long?,
        val state: PlaybackState,
        val controls: MediaController.TransportControls,
        val isTest: Boolean,
    ) : Playback
    data class Failure(
        val message: Int,
        val source: Intent? = null,
        val hint: String? = null,
        val action: Int = R.string.retry,
    ) : Playback
    data object Finished : Playback
}

// The picker and service share a process, so the selected request can travel by reference.
internal class VideoPreparation(source: String) : Binder() {
    val client by lazy { OkHttpClient.Builder().readTimeout(0, TimeUnit.SECONDS).build() }
    @Volatile var failed = false
        private set
    val headers = CoroutineScope(Dispatchers.IO).async {
        prepareVideo(client, source).also { failed = it == null }
    }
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

        const val SHOW_FAILURE = "show_failure"

        private fun initialStatus(context: Context, name: String, isTest: Boolean) = Playback.Starting(
            if (isTest) context.getString(R.string.connecting, name) else context.getString(R.string.preparing), isTest
        )

        internal fun start(context: Context, source: Intent, device: DlnaRenderer, preparation: VideoPreparation?) {
            if (device.audioOnly) return
            status.value = initialStatus(context, device.name, source.data == null)
            context.startForegroundService(Intent(context, PlaybackService::class.java)
                .putExtras(Bundle().apply { putBinder("preparation", preparation?.takeUnless { it.failed }) })
                .putExtra(Intent.EXTRA_TITLE, source.getStringExtra(Intent.EXTRA_TITLE))
                .putExtra("device", device.name)
                .putExtra("transport", device.transport.endpoint.toString())
                .putExtra("transportType", device.transport.type)
                .putExtra("rendering", device.rendering?.endpoint?.toString())
                .putExtra("renderingType", device.rendering?.type)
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
    // HyperOS overlays the app badge and uses the launcher icon again if artwork is missing.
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
                if (action == TOGGLE) commands?.toggle()
                else command(action)?.let { commands?.send(it) }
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
                    if (seekable) style.setShowActionsInCompactView(0, 1, 2)
                    else style.setShowActionsInCompactView(0)
                    if (seekable) addAction(action(BACK, getString(R.string.back_10), R.drawable.back_10))
                    addAction(if (paused) action("play", getString(R.string.play), R.drawable.play)
                        else action("pause", getString(R.string.pause), R.drawable.pause))
                    if (seekable) addAction(action(FORWARD, getString(R.string.forward_10), R.drawable.forward_10))
                }
            }
            .build()
    }

    private fun metadata(title: String, description: String, duration: Long? = null) =
        MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, description)
            .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art)
            .apply { duration?.let { putLong(MediaMetadata.METADATA_KEY_DURATION, it) } }
            .build()

    @Synchronized private fun starting(controls: PlaybackControls, state: Playback.Starting, buffering: Boolean = false) {
        if (commands !== controls) throw CancellationException()
        status.value = state
        val title = getString(R.string.app_name)
        val description = state.description
        media.setMetadata(metadata(title, description))
        media.setPlaybackState(PlaybackState.Builder()
            .setState(if (buffering) PlaybackState.STATE_BUFFERING else PlaybackState.STATE_CONNECTING,
                PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f)
            .setActions(PlaybackState.ACTION_STOP)
            .build())
        media.isActive = true
        startForeground(1, notification(title, description))
    }

    private fun updateMedia(title: String, description: String, state: Int, position: DlnaRenderer.Position?, isTest: Boolean) {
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
            .build()
        val previous = status.value as? Playback.Playing
        val changed = previous?.title != title || previous.description != description || previous.duration != position?.duration
        if (changed) media.setMetadata(metadata(title, description, position?.duration))
        media.setPlaybackState(playbackState)
        status.value = Playback.Playing(title, description, position?.duration, playbackState, media.controller.transportControls, isTest)
        if (changed) {
            media.isActive = true
            startForeground(1, notification(title, description, paused, position != null))
        }
    }

    @Synchronized override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {
        command(intent.action)?.let {
            commands?.send(it) ?: stopSelf(startId)
            return START_NOT_STICKY
        }
        val stopping = intent.action == STOP
        if (stopping && stopRequested) return START_NOT_STICKY
        val wasStopping = stopRequested
        stopRequested = stopping
        val previous = session
        val preparation = intent.dataString?.let { source ->
            intent.extras?.getBinder("preparation") as? VideoPreparation ?: VideoPreparation(source)
        }
        intent.removeExtra("preparation")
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
            manager.createNotificationChannel(NotificationChannel("tv", getString(R.string.playback_channel), NotificationManager.IMPORTANCE_LOW))
            val name = requireNotNull(intent.getStringExtra("device"))
            starting(controls, initialStatus(this, name, intent.data == null))
        }
        session = scope.launch {
            if (!wasStopping) control.dispatcher.cancelAll()
            withContext(NonCancellable) { previous?.cancelAndJoin() }
            ensureActive()
            val history = PlaybackLog(noBackupFilesDir)
            history.record(when {
                stopping -> Event.USER_STOP
                intent.data == null -> Event.START
                else -> Event.PREPARING
            })
            val result = try {
                if (stopping) Playback.Finished else cast(intent, controls, history, preparation)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                val monitoring = status.value is Playback.Playing
                if (e is RendererFault) history.record(Event.DEVICE_ERROR, e.code)
                else history.connectionFailure(monitoring)
                val stage = if (monitoring) "Monitoring playback" else "Starting playback"
                val reason = (e as? RendererFault)?.code?.let { "UPnP $it" } ?: e.javaClass.simpleName
                Log.w("DLNA", "$stage failed: $reason")
                when {
                    e is RendererFault -> videoRejected(e.code)
                    monitoring -> Playback.Failure(R.string.connection_lost)
                    else -> Playback.Failure(R.string.connection_failed)
                }
            }
            withContext(Dispatchers.Main.immediate) {
                if (commands !== controls) return@withContext
                commands = null
                media.isActive = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                if (result is Playback.Failure) {
                    Log.w("DLNA", getString(result.message))
                    status.value = result.copy(source = intent)
                    val error = Notification.Builder(this@PlaybackService, "tv")
                        .setSmallIcon(R.drawable.tv)
                        .setContentTitle(getString(R.string.app_name))
                        .setContentText(getString(result.message))
                        .setContentIntent(PendingIntent.getActivity(this@PlaybackService, 0,
                            Intent(this@PlaybackService, PlaybackActivity::class.java)
                                .setAction(SHOW_FAILURE)
                                .putExtra("message", result.message)
                                .putExtra("action", result.action)
                                .putExtra("source", intent),
                            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                        .setAutoCancel(true)
                        .build()
                    getSystemService(NotificationManager::class.java).notify(2, error)
                } else status.value = result
                // Notification actions also advance the service start ID during this cast.
                stopSelf()
            }
        }
        session?.invokeOnCompletion { preparation?.headers?.cancel() }
        return START_NOT_STICKY
    }

    private fun videoRejected(code: Int? = null) = Playback.Failure(
        if (code == 704 || code == 714) R.string.unsupported_format
        else R.string.playback_failed,
        action = R.string.choose_another_device,
    )

    private suspend fun cast(
        intent: Intent, controls: PlaybackControls, history: PlaybackLog, preparation: VideoPreparation?,
    ): Playback {
        val local = localAddress() ?: run {
            history.record(Event.NO_NETWORK)
            return Playback.Failure(R.string.connect_wifi)
        }
        val source = intent.dataString
        fun service(key: String) = intent.getStringExtra(key)?.let { url ->
            DlnaRenderer.Service(requireNotNull(intent.getStringExtra(key + "Type")), url.toHttpUrl())
        }
        val transport = requireNotNull(service("transport"))
        val tv = DlnaRenderer(requireNotNull(intent.getStringExtra("device")), transport.endpoint.host,
            InetAddress.getByName(transport.endpoint.host), control, transport, service("rendering"))
        val client = preparation?.client ?: testVideoClient(resources.openRawResource(R.raw.tv_test).use { it.readBytes() })
        val title = intent.getStringExtra(Intent.EXTRA_TITLE)
        val prepared = if (preparation == null) null else preparation.headers.await() ?: run {
            history.source(StreamProxy.Source.FAILED)
            return Playback.Failure(R.string.source_unavailable)
        }
        StreamProxy(local, tv.address, client, source ?: "http://localhost/test.mp4", intent.type, title, prepared).use { proxy ->
            val features = proxy.features
            val context = currentCoroutineContext()
            context.ensureActive()
            if (source != null) {
                starting(controls, Playback.Starting(getString(R.string.connecting, tv.name), false))
                history.record(Event.START)
            }
            context.ensureActive()
            try {
                tv.play(proxy.url, proxy.mime, proxy.title, features) {
                    context.ensureActive()
                    starting(controls, Playback.Starting(getString(R.string.buffering, tv.name), source == null), buffering = true)
                    history.status(DlnaRenderer.Status("TRANSITIONING", null, null))
                    context.ensureActive()
                }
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
                        state == "PAUSED_PLAYBACK" -> getString(R.string.paused, tv.name)
                        source == StreamProxy.Source.FAILED -> getString(R.string.source_unavailable)
                        source == StreamProxy.Source.WAITING -> getString(R.string.waiting_for_video)
                        state == "WAITING_FOR_DEVICE" -> getString(R.string.waiting_for_device)
                        state == "PLAYING" -> getString(R.string.streaming, tv.name)
                        else -> getString(R.string.buffering, tv.name)
                    }
                    updateMedia(proxy.title, description, when {
                        state == "PAUSED_PLAYBACK" -> PlaybackState.STATE_PAUSED
                        state == "PLAYING" && source == StreamProxy.Source.READY -> PlaybackState.STATE_PLAYING
                        else -> PlaybackState.STATE_BUFFERING
                    }, position, isTest = intent.data == null)
                }
                val finished = tv.monitor(controls.commands, controls::completed, proxy::hasRecentProgress,
                    onEvent = { event, code ->
                        if (event == Event.CONTROL_FAILED) controls.pollFailed()
                        history.source(proxy.sourceState(), proxy.latestRead)
                        history.record(event, code)
                    }) { status ->
                    val source = proxy.sourceState()
                    history.source(source, proxy.latestRead)
                    history.status(status)
                    controls.report(status, waiting = source != StreamProxy.Source.READY)
                }
                return when {
                    proxy.sourceState() == StreamProxy.Source.FAILED -> Playback.Failure(R.string.source_unavailable)
                    !finished -> videoRejected()
                    else -> Playback.Finished
                }
            } finally {
                history.source(proxy.sourceState(), proxy.latestRead)
                controls.close()
                if (!currentCoroutineContext().isActive) runCatching { tv.stop() }
            }
        }
    }

    override fun onDestroy() {
        commands?.close()
        commands = null
        if (status.value is Playback.Starting || status.value is Playback.Playing) status.value = Playback.Finished
        control.dispatcher.cancelAll()
        scope.cancel()
        media.release()
        super.onDestroy()
    }
}
