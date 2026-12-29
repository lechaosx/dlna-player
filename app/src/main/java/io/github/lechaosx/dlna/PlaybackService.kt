package io.github.lechaosx.dlna

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import java.net.Inet4Address
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient

sealed interface Playback {
    data object Searching : Playback
    data class Pick(val devices: List<String>) : Playback
    data class Starting(val name: String) : Playback
    data class Playing(val title: String, val description: String) : Playback
    data class Failure(val message: String, val source: Intent? = null) : Playback
    data object Finished : Playback
}

class PlaybackService : Service() {
    companion object {
        const val STOP = "stop"
        private val status = MutableStateFlow<Playback>(Playback.Finished)
        val playback = status.asStateFlow()
        private var selection = CompletableDeferred<Int>()

        fun start(context: Context, source: Intent) {
            status.value = Playback.Searching
            val title = source.getCharSequenceExtra(Intent.EXTRA_TITLE)?.takeIf { it.isNotBlank() }
                ?: source.getCharSequenceExtra("title")
            context.startForegroundService(Intent(context, PlaybackService::class.java)
                .putExtra(Intent.EXTRA_TITLE, title?.toString())
                .setDataAndType(source.data, source.type))
        }

        fun select(index: Int) {
            selection.complete(index)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val control = OkHttpClient.Builder()
        .followRedirects(false)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()
    private var session: Job? = null

    override fun onBind(intent: Intent) = null

    private fun notification(playing: Playback.Playing? = null): Notification {
        val show = Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
        val stop = Intent(this, PlaybackService::class.java).setAction(STOP)
        val action = PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "tv")
            .setSmallIcon(R.drawable.tv)
            .setContentIntent(PendingIntent.getActivity(this, 0, show, PendingIntent.FLAG_IMMUTABLE))
            .setContentTitle(playing?.title ?: getString(R.string.app_name))
            .setContentText(playing?.description)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", action).build())
            .build()
    }

    override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {
        val previous = session
        val stopping = intent.action == STOP
        if (!stopping) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.cancel(2)
            manager.createNotificationChannel(NotificationChannel("tv", "Playback", NotificationManager.IMPORTANCE_LOW))
            startForeground(1, notification())
        }
        session = scope.launch {
            control.dispatcher.cancelAll()
            withContext(NonCancellable) { previous?.cancelAndJoin() }
            ensureActive()
            val result = try {
                if (stopping) Playback.Finished else cast(intent)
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
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private suspend fun cast(intent: Intent): Playback {
        status.value = Playback.Searching
        val network = getSystemService(ConnectivityManager::class.java)
        val local = network.getLinkProperties(network.activeNetwork)?.linkAddresses
            ?.map { it.address }?.filterIsInstance<Inet4Address>()?.firstOrNull()
            ?: return Playback.Failure("Connect to your TV’s Wi-Fi network")
        val devices = discover(local, control)
        val tv = when (devices.size) {
            0 -> return Playback.Failure("No TV found")
            1 -> devices.single()
            else -> {
                selection = CompletableDeferred()
                status.value = Playback.Pick(devices.map { it.name })
                devices[selection.await()]
            }
        }
        status.value = Playback.Starting(tv.name)
        val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.SECONDS).build()
        val title = intent.getStringExtra(Intent.EXTRA_TITLE)
        StreamProxy(local, tv.address, client, requireNotNull(intent.dataString), intent.type, title).use { proxy ->
            currentCoroutineContext().ensureActive()
            try {
                tv.play(proxy.url, proxy.mime, proxy.title, proxy.features)
                val finished = tv.monitor { state ->
                    val source = proxy.sourceState()
                    val description = when {
                        state == "PAUSED_PLAYBACK" -> "Paused on ${tv.name}"
                        source == StreamProxy.Source.FAILED -> "Video source unavailable"
                        source == StreamProxy.Source.WAITING -> "Waiting for video"
                        state == "PLAYING" -> "Streaming to ${tv.name}"
                        else -> "Buffering on ${tv.name}"
                    }
                    val playing = Playback.Playing(proxy.title, description)
                    if (status.value != playing) {
                        status.value = playing
                        startForeground(1, notification(playing))
                    }
                }
                return when {
                    proxy.sourceState() == StreamProxy.Source.FAILED -> Playback.Failure("Video source unavailable")
                    !finished -> Playback.Failure("TV couldn’t play this video")
                    else -> Playback.Finished
                }
            } finally {
                if (!currentCoroutineContext().isActive) runCatching { tv.stop() }
            }
        }
    }

    override fun onDestroy() {
        control.dispatcher.cancelAll()
        scope.cancel()
        super.onDestroy()
    }
}
