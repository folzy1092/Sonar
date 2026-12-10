package com.folzy.sonar.core.remote

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import java.net.Inet4Address
import java.net.InetAddress

// Настоящий поиск ПК: `NsdManager.discoverServices("_sonar._tcp")` и `resolveService` для каждой найденной службы (адрес и TXT
// приходят только после разрешения). `resolveService` в системе одновременно один (иначе `FAILURE_ALREADY_ACTIVE`) — служба
// ставится в очередь и разрешается по одной. Разрешений для поиска не нужно, кроме `INTERNET` и (на новых Android) разрешения на
// локальную сеть — подробности в отчёте шага. Без Android не собирается; список и его слияние — [ServiceBook] (проверяется на JVM).

/** Что найдено сейчас: имя службы → ПК. Служба пропала — ПК уходит из списка. */
internal class ServiceBook {
    private val byService = LinkedHashMap<String, RemotePC>()

    @Synchronized
    fun resolved(serviceName: String, pc: RemotePC?): List<RemotePC> {
        if (pc == null) byService.remove(serviceName) else byService[serviceName] = pc
        return snapshot()
    }

    @Synchronized
    fun lost(serviceName: String): List<RemotePC> {
        byService.remove(serviceName)
        return snapshot()
    }

    /** Поиск остановлен: найденное устарело (ПК могли выключить, пока не слушали). */
    @Synchronized
    fun clear() = byService.clear()

    @Synchronized
    fun snapshot(): List<RemotePC> = byService.values.toList().uniqueSorted()
}

class NsdRemoteBrowser(private val manager: NsdManager) : RemoteBrowser {
    private val book = ServiceBook()
    private val lock = Any()
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var listener: NsdManager.DiscoveryListener? = null
    private var onChange: (List<RemotePC>) -> Unit = {}
    private var onFail: (String) -> Unit = {}

    override val isRunning: Boolean get() = synchronized(lock) { listener != null }

    override fun start(onChange: (List<RemotePC>) -> Unit, onFail: (String) -> Unit) {
        val discovery = synchronized(lock) {
            if (listener != null) return
            this.onChange = onChange
            this.onFail = onFail
            makeListener().also { listener = it }
        }
        try {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discovery)
        } catch (error: RuntimeException) {
            synchronized(lock) { listener = null }
            onFail(error.message ?: "nsd")
        }
    }

    override fun stop() {
        book.clear()
        val old = synchronized(lock) {
            queue.clear()
            resolving = false
            listener.also { listener = null }
        } ?: return
        try {
            manager.stopServiceDiscovery(old)
        } catch (_: IllegalArgumentException) {
            // уже остановлен самой системой после ошибки запуска
        }
    }

    private fun makeListener() = object : NsdManager.DiscoveryListener {
        override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) = fail("start $errorCode")

        override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit

        override fun onDiscoveryStarted(serviceType: String?) = Unit

        override fun onDiscoveryStopped(serviceType: String?) = Unit

        override fun onServiceFound(info: NsdServiceInfo) {
            synchronized(lock) { queue.addLast(info) }
            resolveNext()
        }

        override fun onServiceLost(info: NsdServiceInfo) = publish(book.lost(info.serviceName))
    }

    private fun fail(reason: String) {
        val callback = synchronized(lock) {
            listener = null
            onFail
        }
        callback(reason)
    }

    private fun publish(list: List<RemotePC>) {
        val callback = synchronized(lock) { if (listener != null) onChange else return }
        callback(list)
    }

    /** Берёт из очереди следующую службу, если сейчас ничего не разрешается. */
    @Suppress("DEPRECATION") // resolveService: replacement (registerServiceInfoCallback) is API 34+, minSdk lower
    private fun resolveNext() {
        val next = synchronized(lock) {
            if (resolving || listener == null) return
            queue.removeFirstOrNull()?.also { resolving = true }
        } ?: return
        val done = {
            synchronized(lock) { resolving = false }
            resolveNext()
        }
        try {
            manager.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) = done()

                override fun onServiceResolved(info: NsdServiceInfo) {
                    publish(book.resolved(info.serviceName, pcOf(info)))
                    done()
                }
            })
        } catch (_: RuntimeException) {
            done()
        }
    }

    private fun pcOf(info: NsdServiceInfo): RemotePC? {
        val host = addressOf(info) ?: return null
        return RemotePC.fromService(info.serviceName, host, info.port, txtOf(info.attributes))
    }

    /** IPv4 главнее: ПК слушает на нём всегда, а у link-local IPv6 нужен номер интерфейса. */
    private fun addressOf(info: NsdServiceInfo): String? {
        val all: List<InetAddress> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            info.hostAddresses
        } else {
            @Suppress("DEPRECATION")
            listOfNotNull(info.host)
        }
        return (all.firstOrNull { it is Inet4Address } ?: all.firstOrNull())?.hostAddress?.substringBefore('%')
    }

    private companion object {
        const val SERVICE_TYPE = RemoteProtocol.SERVICE_TYPE
    }
}
