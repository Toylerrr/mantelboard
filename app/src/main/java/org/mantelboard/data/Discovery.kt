package org.mantelboard.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.io.DataInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

/**
 * Finds Reolink cameras, NVRs and hubs on the local network.
 *
 * All of them listen on port 9000, so each address is asked there for the first
 * step of a sign-in. No user name or password is sent. The approach comes from
 * reolink-desktop (MIT, https://github.com/Toylerrr/reolink-desktop) and
 * reolink-native-linux (MIT, https://github.com/TodesengelX/reolink-native-linux).
 */
object Discovery {
    const val PORT = 9000
    private const val CONNECT_WAIT = 1500
    private const val REPLY_WAIT = 3000
    private const val AT_ONCE = 96
    /** A /22. In a larger network only the nearest 254 addresses are tried. */
    private const val LARGEST_PREFIX = 22

    private val MAGIC = bytes(0xF0, 0xDE, 0xBC, 0x0A)
    private val HELLO = MAGIC + bytes(1, 0, 0, 0, 0, 0, 0, 0, 250, 1, 0, 0, 0x12, 0xDC, 0x14, 0x65)

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    suspend fun find(): List<String> = scan(addresses())

    /** Those of [hosts] that answer like a Reolink device, in the same order. */
    suspend fun scan(hosts: List<String>, port: Int = PORT): List<String> = coroutineScope {
        val threads = Dispatchers.IO.limitedParallelism(AT_ONCE)
        hosts.map { host -> async(threads) { host.takeIf { isReolink(it, port) } } }.awaitAll().filterNotNull()
    }

    private fun isReolink(host: String, port: Int): Boolean = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), CONNECT_WAIT)
            socket.soTimeout = REPLY_WAIT
            socket.getOutputStream().write(HELLO)
            ByteArray(MAGIC.size).also { DataInputStream(socket.getInputStream()).readFully(it) }.contentEquals(MAGIC)
        }
    } catch (_: IOException) {
        false
    }

    private fun addresses(): List<String> {
        val here = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { runCatching { it.isUp && !it.isLoopback && !it.isPointToPoint }.getOrDefault(false) }
            .flatMap { it.interfaceAddresses }
        return here.flatMap { entry ->
            val address = entry.address as? Inet4Address
            if (address == null || !address.isSiteLocalAddress) emptyList() else hosts(address.address, entry.networkPrefixLength.toInt())
        }.distinct()
    }

    /** Every address in the same network, without the device's own. */
    fun hosts(address: ByteArray, prefix: Int): List<String> {
        if (prefix !in 1..30) return emptyList()
        val own = address.fold(0L) { sum, b -> sum * 256 + (b.toInt() and 255) }
        val size = 1L shl (32 - if (prefix < LARGEST_PREFIX) 24 else prefix)
        val first = own / size * size
        return (first + 1 until first + size - 1).filter { it != own }.map { n -> listOf(24, 16, 8, 0).joinToString(".") { "${n shr it and 255}" } }
    }
}
