package io.github.lechaosx.dlna

import android.content.Context
import android.net.wifi.WifiManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient

private val search = listOf(
    "M-SEARCH * HTTP/1.1",
    "HOST: 239.255.255.250:1900",
    "MAN: \"ssdp:discover\"",
    "MX: 2",
    "ST: urn:schemas-upnp-org:device:MediaRenderer:1",
    "", "",
).joinToString("\r\n").toByteArray()

suspend fun Context.discover(local: InetAddress, client: OkHttpClient) = coroutineScope {
    val lock = getSystemService(WifiManager::class.java).createMulticastLock("dlna")
    val replies = mutableMapOf<InetAddress, String>()
    lock.acquire()
    try {
        DatagramSocket(InetSocketAddress(local, 0)).use { socket ->
            val target = InetSocketAddress("239.255.255.250", 1900)
            socket.send(DatagramPacket(search, search.size, target))
            val deadline = TimeSource.Monotonic.markNow() + 2.5.seconds
            val buffer = ByteArray(4096)
            while (deadline.hasNotPassedNow()) {
                ensureActive()
                val packet = DatagramPacket(buffer, buffer.size)
                socket.soTimeout = (-deadline.elapsedNow()).inWholeMilliseconds.toInt().coerceAtLeast(1)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    break
                }
                replies[packet.address] = String(buffer, 0, packet.length)
            }
        }
    } finally {
        lock.release()
    }
    replies.map { (address, reply) ->
        async { runCatching { rendererFrom(reply, address, client) }.getOrNull() }
    }.awaitAll().filterNotNull().distinctBy { it.id }
}
