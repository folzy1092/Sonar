package com.folzy.sonar.core.downloads

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// Порт `NetworkStatus` (`ios/Sonar/Playback/WaveCache.swift`) — сеть телефона: есть ли связь и безлимитная ли она (Wi-Fi —
// не «дорогая»: `NET_CAPABILITY_NOT_METERED`). **Менять в обоих местах: iOS и Android.** Читают очередь «Скачать»
// (`mayStart`), автоскачивание Любимых и плашка «Сеть пропала».

/** Снимок сети: есть ли выход в интернет и безлимитна ли она. Безлимитная — только когда сеть есть. */
data class NetworkState(val isOnline: Boolean, val isUnmetered: Boolean, val slow: Boolean = false, val wifi: Boolean = false) {
    val limited: Boolean get() = slow || !isUnmetered

    /** Можно ли сейчас качать: без связи очередь ждёт, а не падает; «Только по Wi‑Fi» ждёт безлимитную сеть. */
    fun allowsDownloads(wifiOnly: Boolean): Boolean = isOnline && (!wifiOnly || isUnmetered)

    companion object {
        fun of(hasInternet: Boolean, notMetered: Boolean) = NetworkState(hasInternet, hasInternet && notMetered)
    }
}

class NetworkStatus(context: Context) {
    private val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val flow = MutableStateFlow(current())

    val state: StateFlow<NetworkState> = flow.asStateFlow()

    val isOnline: Boolean get() = flow.value.isOnline
    val isUnmetered: Boolean get() = flow.value.isUnmetered

    private var started = false

    /** Следить за сетью. Повторный вызов — ничего. Нужно разрешение `ACCESS_NETWORK_STATE`. */
    @Synchronized
    fun start() {
        if (started || manager == null) return
        started = true
        manager.registerDefaultNetworkCallback(
            object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    flow.value = of(capabilities)
                }

                override fun onLost(network: Network) {
                    flow.value = NetworkState.of(hasInternet = false, notMetered = false)
                }
            },
        )
    }

    /** Обнаружен ли именно отсутствующий маршрут у приложения. Не считаем невалидированную сеть доказательством офлайна. */
    fun hasNoActiveNetwork(): Boolean {
        val connectivity = manager ?: return false
        return try { connectivity.activeNetwork == null } catch (_: SecurityException) { false }
    }

    /** Local cache identity only; never logged or sent with the probe. */
    fun activeRouteKey(): Long? = try { manager?.activeNetwork?.networkHandle } catch (_: SecurityException) { null }

    private fun current(): NetworkState {
        val network = manager?.activeNetwork ?: return NetworkState.of(hasInternet = false, notMetered = false)
        val capabilities = manager.getNetworkCapabilities(network) ?: return NetworkState.of(hasInternet = false, notMetered = false)
        return of(capabilities)
    }

    private fun of(capabilities: NetworkCapabilities): NetworkState = NetworkState.of(
        hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
        notMetered = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
    ).copy(
        slow = capabilities.linkDownstreamBandwidthKbps in 1..1_500,
        wifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
    )
}
