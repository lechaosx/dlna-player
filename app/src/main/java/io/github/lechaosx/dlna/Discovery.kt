package io.github.lechaosx.dlna

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import java.io.IOException
import java.net.Inet4Address
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.channelFlow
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

fun Context.discover(local: InetAddress, client: OkHttpClient) = channelFlow {
    val lock = getSystemService(WifiManager::class.java).createMulticastLock("dlna")
    val seen = mutableSetOf<InetAddress>()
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
                socket.soTimeout = (-deadline.elapsedNow()).inWholeMilliseconds.toInt().coerceIn(1, 100)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val address = packet.address
                if (!seen.add(address)) continue
                val reply = String(buffer, 0, packet.length)
                launch {
                    runCatching { rendererFrom(reply, address, client) }.getOrNull()?.let { send(it) }
                }
            }
        }
    } finally {
        lock.release()
    }
}

internal fun Context.localAddress(): Inet4Address? {
    val network = getSystemService(ConnectivityManager::class.java)
    return network.getLinkProperties(network.activeNetwork)?.linkAddresses
        ?.map { it.address }?.filterIsInstance<Inet4Address>()?.firstOrNull()
}

internal fun scanDevices(scan: () -> Flow<DlnaRenderer>) = flow {
    val devices = linkedMapOf<String, DlnaRenderer>()
    var previous = emptySet<String>()
    while (true) {
        val seen = mutableSetOf<String>()
        scan().catch { if (it !is IOException) throw it }.collect { renderer ->
            if (seen.add(renderer.id)) {
                devices[renderer.id] = renderer
                emit(devices.values.toList())
            }
        }
        // Keep a device through a single missed multicast response.
        if (devices.keys.retainAll(previous + seen) || devices.isEmpty()) emit(devices.values.toList())
        previous = seen
        delay(3000)
    }
}
