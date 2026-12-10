package com.folzy.sonar.features.settings

import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.providers.ServiceAccount
import com.folzy.sonar.core.providers.SoundCloudRepair
import kotlinx.coroutines.delay

// Чистая логика экрана «Сервисы» (без Android и Compose — проверяется на JVM). Порт смысла
// `ios/Sonar/Features/Settings/ServicesView.swift` и `CookieLoginSheet.swift` / `SoundCloudRelogin.swift`: что показывает
// карточка сервиса, как из cookie WebView берётся `oauth_token`, как тихий вход ждёт свежую cookie.

/** Чем кончилась карточка сервиса: не подключён или подключён (вход мог устареть — SoundCloud отверг токен). */
sealed interface ServiceCard {
    data object SignedOut : ServiceCard

    /** [premium] — подпись «Подключено · Premium»: только у Spotify (у Яндекса и других подписку не показываем). */
    data class Connected(val name: String?, val avatarUrl: String?, val stale: Boolean, val premium: Boolean = false) : ServiceCard
}

/** Карточка по аккаунту из `MusicCore.Status`. Имя пустое — подпись «Подключено» (как `account.name ?? "Подключено"`). */
fun serviceCard(account: ServiceAccount?, stale: Boolean = false, withPremium: Boolean = false): ServiceCard =
    if (account == null) {
        ServiceCard.SignedOut
    } else {
        ServiceCard.Connected(
            name = account.name?.trim()?.takeIf { it.isNotEmpty() },
            avatarUrl = account.avatarUrl?.takeIf { it.isNotBlank() },
            stale = stale,
            premium = withPremium && account.premium == true,
        )
    }

/** Подключённые сервисы по порядку показа: SoundCloud, Яндекс, YouTube Music. Spotify не в `Service` — см. [connectedNames]. */
fun connectedServices(status: MusicCore.Status): List<Service> = buildList {
    if (status.soundCloud != null) add(Service.Soundcloud)
    if (status.yandex != null) add(Service.Yandex)
    if (status.youtube != null) add(Service.Youtube)
}

/** Имена подключённых сервисов (ключи словаря) по порядку показа: сервисы с потоком, потом Spotify. */
fun connectedNames(status: MusicCore.Status): List<String> = buildList {
    connectedServices(status).forEach { add(it.info.name) }
    if (status.spotify != null) add(ServiceRegistry.info(ServiceID.Sp).name)
}

/** Значение строки «Сервисы» в настройках: кто подключён. */
fun servicesSummary(status: MusicCore.Status): String {
    val connected = connectedNames(status)
    if (connected.isEmpty()) return t("Не подключены")
    return connected.joinToString(" · ") { t(it) }
}

/** `oauth_token` из cookie soundcloud.com — отдаёт его только окно входа; значение никуда, кроме подключения, не уходит. */
object SoundCloudCookie {
    const val NAME = "oauth_token"
    const val DOMAIN = "soundcloud.com"
    const val SIGN_IN_URL = "https://soundcloud.com/signin"
    const val SITE_URL = "https://soundcloud.com/"

    /**
     * Адреса, по которым спрашиваем CookieManager: он отдаёт cookie только под конкретный адрес (на iPhone — `hasSuffix`
     * по домену). Cookie с `Domain=.soundcloud.com` видна на всех, одноимённая «только для хоста» — на своём.
     */
    val URLS: List<String> = listOf(
        SITE_URL,
        "https://www.soundcloud.com/",
        "https://api-v2.soundcloud.com/",
        "https://m.soundcloud.com/",
        "https://mobi.soundcloud.com/",
    )

    /**
     * Из строки `Cookie` (`a=b; oauth_token=…`, как отдаёт `CookieManager.getCookie`) — значение `oauth_token`, если оно
     * непустое и не `ignore` (старый, уже отвергнутый токен).
     */
    fun token(header: String?, ignore: String? = null): String? {
        if (header.isNullOrBlank()) return null
        for (pair in header.split(';')) {
            val eq = pair.indexOf('=')
            if (eq <= 0 || pair.substring(0, eq).trim() != NAME) continue
            val value = pair.substring(eq + 1).trim()
            if (value.isNotEmpty() && value != ignore) return value
        }
        return null
    }

    /** То же по нескольким строкам `Cookie` (по одной на адрес из [URLS]); null-строки — нет cookie для адреса. */
    fun token(headers: List<String?>, ignore: String? = null): String? =
        headers.firstNotNullOfOrNull { token(it, ignore) }
}

/** Тихий вход SoundCloud: скрытое окно ждёт, пока сайт сам поставит свежую cookie (порт `SoundCloudSilentLogin.run`). */
object SoundCloudSilent {
    const val WAIT_MS = 20_000L
    const val POLL_MS = 1_000L

    /** Антибот SoundCloud (DataDome) рисует «Проверку устройства» во фрейме с этого хоста — как ПК `DEVICE_CHECK_JS`. */
    const val DEVICE_CHECK_JS = """document.querySelector('[src*="captcha-delivery.com"]') !== null"""

    /**
     * Раз в `pollMs` читает cookie до `waitMs`: новая cookie — сразу итог; «Проверку устройства» скрыто не пройти, но сразу
     * не сдаёмся (иногда она уходит сама); та же cookie, что отклонили, запоминается. Итог — `Silent.outcome`.
     * `readToken(ignore)` — cookie, если она не `ignore`; `readToken(null)` — любая. Время и пауза — для тестов.
     */
    suspend fun poll(
        ignore: String?,
        readToken: (ignore: String?) -> String?,
        deviceCheck: suspend () -> Boolean,
        now: () -> Long = { System.nanoTime() / NANOS_IN_MS },
        pause: suspend (Long) -> Unit = { delay(it) },
        waitMs: Long = WAIT_MS,
        pollMs: Long = POLL_MS,
    ): SoundCloudRepair.Silent {
        var fresh: String? = null
        var sawDeviceCheck = false
        var seenSame = false
        val deadline = now() + waitMs
        while (now() < deadline) {
            fresh = readToken(ignore)
            if (fresh != null) break
            if (ignore != null && readToken(null) == ignore) seenSame = true
            if (!sawDeviceCheck && deviceCheck()) sawDeviceCheck = true
            pause(pollMs)
        }
        return SoundCloudRepair.Silent.outcome(fresh = fresh, deviceCheck = sawDeviceCheck, seenSame = seenSame)
    }

    private const val NANOS_IN_MS = 1_000_000L
}

/** Постоянный id телефона для входа в Яндекс по коду (Яндекс показывает его в списке устройств). */
object DeviceId {
    /** Прочитать сохранённый; нет — создать и сохранить. */
    fun loadOrCreate(read: () -> String?, write: (String) -> Unit, create: () -> String): String {
        read()?.takeIf { it.isNotEmpty() }?.let { return it }
        return create().also(write)
    }
}

/** Куда ведёт кнопка «Открыть» под кодом Яндекса. */
object YandexCodeLink {
    const val DEFAULT_URL = "https://ya.ru/device"

    /** Адрес приходит в ответе Яндекса — открываем только https, иначе обычный `ya.ru/device`. */
    fun openUrl(fromServer: String): String = if (fromServer.startsWith("https://")) fromServer else DEFAULT_URL
}
