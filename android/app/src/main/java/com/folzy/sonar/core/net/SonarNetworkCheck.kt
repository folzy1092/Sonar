package com.folzy.sonar.core.net

import com.folzy.sonar.core.account.ApiError
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** Anonymous one-shot HTTPS probes. Does not use any account/client interceptor, cache, cookies or HTTP redirects. */
internal object ProbeHttp {
    const val CONTROL = "https://www.google.com/generate_204"
    internal val client: OkHttpClient by lazy {
        // Share the dispatcher so OfflineMode.cancelAll() also aborts probes already in flight.
        // Never inherit a request or an account/telemetry interceptor for the external check.
        Http.client.newBuilder().apply {
            interceptors().clear()
            networkInterceptors().clear()
            addInterceptor(OfflineGuard)
        }.cookieJar(CookieJar.NO_COOKIES).cache(null)
            .authenticator(okhttp3.Authenticator.NONE).proxyAuthenticator(okhttp3.Authenticator.NONE)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(8, TimeUnit.SECONDS).build()
    }

    data class Reply(val code: Int, val healthy: Boolean = false)

    suspend fun get(url: String, health: Boolean): Reply = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(Request.Builder().url(url).header("User-Agent", "ConnectivityCheck").get().build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { continuation.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) {
                val result = runCatching { response.use {
                    // A captive portal may return 200 HTML. Match only Sonar's exact, bounded /api/health payload.
                    val ok = if (health && it.code == 200) {
                        val raw = it.peekBody(1025).bytes()
                        val body = if (raw.size > 1024) null else runCatching { Json.parseToJsonElement(raw.decodeToString()) }.getOrNull()
                        val value = (body as? JsonObject)?.get("ok") as? JsonPrimitive
                        value != null && !value.isString && value.booleanOrNull == true
                    } else false
                    Reply(it.code, ok)
                } }.recoverCatching { e ->
                    // Headers already arrived. A truncated/timed-out body is not evidence that the route failed.
                    if (e !is IOException) throw e
                    Reply(response.code, healthy = false)
                }
                continuation.resumeWith(result)
            }
        })
    }
}

/** User-triggered only. Concurrent settings/update actions share a single pair; cache never crosses network or origin. */
internal class SonarNetworkCheck(
    private val base: () -> String?,
    private val offline: () -> Boolean,
    private val noNetwork: () -> Boolean,
    private val route: () -> Long?,
    private val probe: suspend (String, Boolean) -> ProbeHttp.Reply = ProbeHttp::get,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val mutex = Mutex()
    private data class Snapshot(val url: String, val route: Long?, val at: Long, val hint: String)
    private var last: Snapshot? = null

    suspend fun run(): String = mutex.withLock {
        fun unavailable(): String? = when {
            offline() -> ApiError.OFFLINE_HINT
            noNetwork() -> ApiError.NO_NETWORK_HINT
            else -> null
        }
        unavailable()?.let { last = null; return@withLock it }
        val url = base()?.toHttpUrlOrNull()?.takeIf {
            it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null
        } ?: return@withLock ApiError.SERVER_SETTINGS_HINT
        val target = url.newBuilder().addPathSegment("health").build().toString()
        val net = route()
        last?.takeIf { it.url == target && it.route == net && now() - it.at in 0 until 15_000 }?.let { return@withLock it.hint }
        val control = try { probe(ProbeHttp.CONTROL, false).code == 204 } catch (_: IOException) { false }
        unavailable()?.let { last = null; return@withLock it }
        if (net != route()) return@withLock RETRY
        val hint = try {
            val sonar = probe(target, true)
            when {
                sonar.healthy -> ONLINE
                sonar.code in 500..599 -> ApiError.SERVER_RESPONSE_HINT
                else -> UNEXPECTED
            }
        } catch (e: IOException) {
            when {
                e is OfflineException -> ApiError.OFFLINE_HINT
                e is javax.net.ssl.SSLException -> ApiError.TLS_HINT
                !control -> BOTH_UNKNOWN
                url.host.endsWith(".ru") -> ONLY_SONAR_RU
                else -> ONLY_SONAR
            }
        }
        unavailable()?.let { last = null; return@withLock it }
        if (net != route()) return@withLock RETRY
        last = Snapshot(target, net, now(), hint)
        hint
    }

    companion object {
        const val ONLINE = "Соединение с Sonar работает."
        const val BOTH_UNKNOWN = "Не удалось связаться ни с Sonar, ни с проверочным сайтом. Проверь интернет или попробуй другую сеть."
        const val ONLY_SONAR_RU = "Проверочный сайт доступен, а Sonar не отвечает. Попробуй другую сеть или VPN. Если VPN уже включен, проверь, не направляет ли он домены .ru в обход VPN."
        const val ONLY_SONAR = "Проверочный сайт доступен, а Sonar не отвечает. Попробуй другую сеть или проверь настройки VPN."
        const val UNEXPECTED = "В ответ на проверку получены неожиданные данные. Доступность Sonar не подтверждена."
        const val RETRY = "Сеть изменилась во время проверки. Повтори проверку."
        const val REQUEST_FAILED = "Соединение с Sonar работает. Повтори исходный запрос."
    }
}
