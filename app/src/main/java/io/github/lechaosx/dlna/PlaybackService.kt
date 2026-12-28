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
    data class Playing(val name: String) : Playback
    data class Failure(val message: String) : Playback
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
            context.startForegroundService(Intent(context, PlaybackService::class.java)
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

    override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {
        val previous = session
        val stopping = intent.action == STOP
        if (!stopping) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel("tv", "Playback", NotificationManager.IMPORTANCE_LOW))
            val stop = Intent(this, PlaybackService::class.java).setAction(STOP)
            val action = PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_IMMUTABLE)
            startForeground(1, Notification.Builder(this, "tv")
                .setSmallIcon(R.drawable.tv)
                .setContentTitle(getString(R.string.app_name))
                .setOngoing(true)
                .addAction(Notification.Action.Builder(null, "Stop", action).build())
                .build())
        }
        session = scope.launch {
            control.dispatcher.cancelAll()
            withContext(NonCancellable) { previous?.cancelAndJoin() }
            ensureActive()
            status.value = try {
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
                Playback.Failure("Couldn’t connect to the TV")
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
        val client = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
        StreamProxy(local, tv.address, client, requireNotNull(intent.dataString), intent.type).use { proxy ->
            currentCoroutineContext().ensureActive()
            try {
                tv.play(proxy.url, proxy.mime)
                val started = tv.monitor { status.value = Playback.Playing(tv.name) }
                return if (started) Playback.Finished else Playback.Failure("TV couldn’t start playback")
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
