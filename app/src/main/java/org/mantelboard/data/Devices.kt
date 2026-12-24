package org.mantelboard.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.mantelboard.model.Check
import org.mantelboard.model.DeviceConfig
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

data class DeviceStatus(val up: Boolean, val millis: Long = 0)

object Devices {
    private val commonPorts = listOf(80, 443, 22, 53, 445, 8080, 9100)
    private const val WAIT = 2500

    suspend fun check(d: DeviceConfig): DeviceStatus = withContext(Dispatchers.IO) {
        when (d.check) {
            Check.WEB -> web(d)
            Check.PORT -> {
                if (d.host.isEmpty()) throw Trouble("Enter an address")
                connect(d.host, d.port ?: throw Trouble("Enter a port"), refusedIsUp = false)
            }
            Check.HOST -> {
                if (d.host.isEmpty()) throw Trouble("Enter an address")
                host(d.host)
            }
        }
    }

    private suspend fun web(d: DeviceConfig): DeviceStatus {
        val started = System.nanoTime()
        Http.url(d.url)
        try {
            Http.fetch(d.url, insecure = d.insecure)
        } catch (e: Trouble) {
            // Asking for a sign-in still means that the service is running.
            if (e.status != 401 && e.status != 403) return DeviceStatus(false)
        } catch (_: java.io.IOException) {
            return DeviceStatus(false)
        }
        return DeviceStatus(true, since(started))
    }

    /** A ping first. Some devices ignore pings, but refusing a connection also proves they are there. */
    private suspend fun host(name: String): DeviceStatus = coroutineScope {
        val address = runCatching { InetAddress.getByName(name) }.getOrNull() ?: return@coroutineScope DeviceStatus(false)
        val started = System.nanoTime()
        if (runCatching { address.isReachable(1000) }.getOrDefault(false)) return@coroutineScope DeviceStatus(true, since(started))
        commonPorts.map { port -> async(Dispatchers.IO) { connect(name, port, refusedIsUp = true) } }.awaitAll()
            .filter { it.up }.minByOrNull { it.millis } ?: DeviceStatus(false)
    }

    enum class Port { OPEN, CLOSED, SILENT }

    /** What each port does. A closed port still proves that something is there. */
    suspend fun look(host: String, ports: List<Int>): Map<Int, Port> = withContext(Dispatchers.IO) {
        ports.map { port ->
            async {
                port to when {
                    connect(host, port, refusedIsUp = false).up -> Port.OPEN
                    connect(host, port, refusedIsUp = true).up -> Port.CLOSED
                    else -> Port.SILENT
                }
            }
        }.awaitAll().toMap()
    }

    private fun connect(host: String, port: Int, refusedIsUp: Boolean): DeviceStatus {
        val started = System.nanoTime()
        return try {
            Socket().use { it.connect(InetSocketAddress(host, port), WAIT) }
            DeviceStatus(true, since(started))
        } catch (e: ConnectException) {
            val refused = e.message.orEmpty().contains("refused", ignoreCase = true)
            DeviceStatus(refusedIsUp && refused, since(started))
        } catch (_: java.io.IOException) {
            DeviceStatus(false)
        }
    }

    private fun since(nanos: Long) = maxOf(1, (System.nanoTime() - nanos) / 1_000_000)
}
