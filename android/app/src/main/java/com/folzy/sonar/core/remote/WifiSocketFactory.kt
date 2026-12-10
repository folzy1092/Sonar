package com.folzy.sonar.core.remote

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.InetAddress
import java.net.Socket
import javax.net.SocketFactory

// Сокеты пульта и синка по Wi‑Fi даже тогда, когда главная сеть — сотовая (у домашнего Wi‑Fi нет интернета, Android отдаёт
// трафик в мобильную сеть, и ПК в локальной сети «не виден»). На iPhone этого не нужно: система сама выбирает маршрут.

/** Сеть телефона для выбора: [isWifi] — у неё транспорт Wi‑Fi. */
internal data class NetworkOption(val id: Long, val isWifi: Boolean)

/** Какую сеть брать: первая Wi‑Fi из [options]; `null` — Wi‑Fi нет, значит обычный путь системы. */
internal fun pickWifi(options: List<NetworkOption>): Long? = options.firstOrNull { it.isWifi }?.id

/**
 * Каждый `createSocket()` заново ищет сеть Wi‑Fi (она могла смениться, пока приложение спало) и открывает сокет через неё;
 * нет Wi‑Fi (или сеть пропала между выбором и открытием) — обычная фабрика. Подключение выполняет сам вызывающий
 * (`SocketRemoteConnection` зовёт `createSocket()` без адреса, затем `connect`), поэтому привязка к сети делается на этом шаге.
 */
class WifiSocketFactory(private val connectivity: ConnectivityManager) : SocketFactory() {
    private fun current(): SocketFactory {
        val networks = candidates()
        val id = pickWifi(networks.map { it.first }) ?: return getDefault()
        return networks.first { it.first.id == id }.second.socketFactory
    }

    @Suppress("DEPRECATION") // `allNetworks` с API 31 устарел, но замены «все сети разом» нет; следить за сетью колбэком ради одного сокета — лишнее
    private fun candidates(): List<Pair<NetworkOption, Network>> = try {
        connectivity.allNetworks.map { network ->
            val wifi = connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            NetworkOption(network.networkHandle, wifi) to network
        }
    } catch (_: SecurityException) {
        emptyList() // нет доступа к состоянию сети — обычный путь
    }

    override fun createSocket(): Socket = current().createSocket()

    override fun createSocket(host: String, port: Int): Socket = current().createSocket(host, port)

    override fun createSocket(host: String, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        current().createSocket(host, port, localAddress, localPort)

    override fun createSocket(address: InetAddress, port: Int): Socket = current().createSocket(address, port)

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        current().createSocket(address, port, localAddress, localPort)
}
