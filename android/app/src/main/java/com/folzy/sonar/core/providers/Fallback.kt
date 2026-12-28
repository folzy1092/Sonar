package com.folzy.sonar.core.providers

import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.Lang
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceInfo
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.net.OfflineException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException

// Резервный сервис — порт `ios/Sonar/Core/Providers/Fallback.swift` (на ПК — `services/fallback.rs`, `lib/fallback.ts`):
// свой поток трека не играет — тот же трек ищется в других сервисах по порядку `audio.fallback_order` и играет оттуда.
// Сверка строгая (`TrackMatch`, `Matching.kt`): не нашлось точно того же — лучше не играть ничего, чем чужой ремикс.
// «SoundCloud через Яндекс» (`audio.sc_via_yandex`) — тот же механизм, Яндекс первым.
// **Правила менять во всех местах: iOS, Windows, Android.** `FallbackReason` и `Unplayable` — в `ProviderTypes.kt`.

/** Как переводить строку интерфейса: ключ — русский текст, подстановки `{name}`. По умолчанию — язык приложения (`t`). */
typealias Translate = (String, Map<String, String>) -> String

/** Переводчик на `lang` по словарям `i18n` — для тестов и для мест, где язык не системный. */
fun I18n.translator(lang: Lang): Translate = { key, params -> translate(key, lang, params) }

private val appTranslate: Translate = { key, params -> t(key, params) }

/**
 * Можно ли уходить в резерв (FIXES Э5в §3, правила — как `may_fall_back` в `providers/unplayable.rs` на ПК):
 * недоступность, отрывок, подписка — сразу; сбой потока — только со второй неудачной попытки и не из-за сети.
 */
object FallbackGate {
    fun allows(reason: FallbackReason, attempts: Int, network: Boolean): Boolean =
        if (reason == FallbackReason.Failed) attempts >= 2 && !network else true

    /**
     * Прежняя замена ещё играет при новом запросе потока: после сбоя — только внутри того же запуска (`broken` / `fresh` —
     * повторы плеера), новый запуск сначала пробует свой поток. Как `keeps_route` на ПК.
     */
    fun keepsRoute(reason: FallbackReason, retry: Boolean): Boolean = retry || reason != FallbackReason.Failed

    /**
     * Таймаут или нет связи — это «повторить», а не другой сервис. Сопоставление с `URLError` на iPhone — как в
     * `ServiceErrorText`: офлайн-режим, нет хоста / сети, обрыв и отказ соединения, таймаут.
     */
    fun isNetwork(error: Throwable): Boolean =
        error is OfflineException || error is UnknownHostException || error is SocketException || error is InterruptedIOException

    /**
     * Связь пропала — трек ни при чём: плеер остаётся на нём, а не перебирает очередь (`keepsCurrent` на iPhone).
     * ExoPlayer прячет сетевую причину внутри `PlaybackException`, поэтому смотрим всю цепочку. Офлайн-режим сюда не
     * входит: там трека нет на телефоне, и пропуск к следующему скачанному — правильный.
     */
    fun keepsCurrent(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.take(MAX_CAUSES).any { it !is OfflineException && isNetwork(it) }

    /** Глубже причин не бывает, а цепочка может быть закольцована. */
    private const val MAX_CAUSES = 8
}

/** Трек играет не со своего сервиса: что играет (`ref`), откуда, вместо какого сервиса и почему. */
data class FallbackVia(
    val ref: String,
    val service: ServiceID,
    val from: ServiceID,
    val reason: FallbackReason,
    /** Ссылка карточки замены из поиска; из id адрес не строится. */
    val url: String? = null,
)

/** Настройки резерва для ядра: включено ли и порядок сервисов. */
data class FallbackSettings(
    val enabled: Boolean = true,
    val order: List<ServiceID> = FallbackPlan.defaultOrder,
) {
    companion object {
        /** Из значений настроек `audio.fallback` и `audio.fallback_order`. */
        fun parse(enabled: Boolean, saved: String?): FallbackSettings = FallbackSettings(enabled, FallbackPlan.order(saved))
    }
}

/** Чистая логика резерва: порядок по реестру, кандидаты, текст тоста. Без сети — под JUnit. */
object FallbackPlan {
    const val ENABLED_KEY = "audio.fallback"

    /** Порядок — id через запятую (`yt,ym,sc`): значения настроек без массивов; на ПК — массив JSON. */
    const val ORDER_KEY = "audio.fallback_order"

    private const val TOAST_FAILED = "Играет из {to}: {from} не отдал поток"
    private const val TOAST_PREVIEW = "Играет из {to} — в {from} только отрывок"
    private const val TOAST_PREMIUM = "Играет из {to} — в {from} нужна подписка"
    private const val TOAST_UNAVAILABLE = "Играет из {to} — в {from} недоступен"

    /** Все ключи тоста — для проверки переводов. */
    val TOAST_KEYS: List<String> = listOf(TOAST_FAILED, TOAST_PREVIEW, TOAST_PREMIUM, TOAST_UNAVAILABLE)

    /** Может быть резервом: работает в Sonar, ищет и отдаёт поток (Spotify без потока и локальные файлы — нет). */
    fun canBackUp(info: ServiceInfo): Boolean = info.implemented && info.caps.search && info.caps.stream

    /** Порядок по умолчанию — порядок реестра. */
    val defaultOrder: List<ServiceID> get() = ServiceRegistry.all.filter(::canBackUp).map { it.id }

    /**
     * Сохранённый порядок (id или ключи через запятую) → список: неизвестные и повторы — прочь, забытые сервисы — в конец
     * в порядке реестра (новый сервис сам встаёт в очередь). Как `parse_order` в Rust.
     */
    fun order(saved: String?): List<ServiceID> {
        val out = mutableListOf<ServiceID>()
        for (part in saved.orEmpty().split(',')) {
            val info = ServiceRegistry.byKey(part.trim()) ?: continue
            if (canBackUp(info) && info.id !in out) out += info.id
        }
        return out + defaultOrder.filter { it !in out }
    }

    /** Список → строка настройки. */
    fun encode(order: List<ServiceID>): String = order.joinToString(",") { it.raw }

    /** Где искать замену: по порядку, без исходного сервиса и уже не сработавших. */
    fun candidates(order: List<ServiceID>, from: ServiceID, skip: List<ServiceID>): List<ServiceID> =
        order.filter { it != from && it !in skip }

    /** Новый список, где элемент `from` сдвинут на `offset` (кнопки ↑ ↓ в настройках). */
    fun <T> moved(list: List<T>, from: Int, by: Int): List<T> {
        val to = from + by
        if (from !in list.indices || to !in list.indices || from == to) return list
        val next = list.toMutableList()
        next.add(to, next.removeAt(from))
        return next
    }

    /** Плашка качества: «MP3 320 · Яндекс Музыка». */
    fun labeled(source: StreamSource, service: ServiceID): StreamSource {
        val name = ServiceRegistry.info(service).name
        return when (source) {
            is StreamSource.File -> source.copy(quality = "${source.quality} · $name")
            is StreamSource.Hls -> source.copy(quality = "${source.quality} · $name")
        }
    }

    /**
     * Тост «Играет из YouTube Music — в SoundCloud недоступен». «SoundCloud через Яндекс» и «Играть из» — выбор, а не
     * беда: без тоста (null). Ключи — те же русские строки, что на ПК (`lib/fallback.ts`).
     */
    fun toast(via: FallbackVia?, translate: Translate = appTranslate): String? {
        if (via == null || via.reason == FallbackReason.Preferred || via.reason == FallbackReason.Pinned) return null
        val to = translate(ServiceRegistry.info(via.service).name, emptyMap())
        if (via.reason == FallbackReason.Failed) {
            // сервис живой, просто не отдал звук — не «недоступен»
            val from = translate(ServiceRegistry.info(via.from).name, emptyMap())
            return translate(TOAST_FAILED, mapOf("to" to to, "from" to from))
        }
        val key = when (via.reason) {
            FallbackReason.Preview -> TOAST_PREVIEW
            FallbackReason.Premium -> TOAST_PREMIUM
            else -> TOAST_UNAVAILABLE
        }
        val from = translate(ServiceRegistry.info(via.from).nameIn, emptyMap())
        return translate(key, mapOf("to" to to, "from" to from))
    }
}

/**
 * Подпись «играет с SoundCloud» у трека, чей звук взят у двойника в другом сервисе (`served` — `FallbackVia.service`
 * текущего потока): Spotify всегда, остальные — когда свой сервис не отдал трек. Источник ещё не найден или играет свой
 * сервис — null: подпись не нужна. Зеркало `playsFromService` / `playsFromLabel` в `lib/fallback.ts`.
 */
object PlaysFrom {
    private const val LABEL = "играет с {service}"

    fun service(ref: String, served: ServiceID?): ServiceID? {
        // любой трек из резерва, не только Spotify (владелец 2026-12-07); зеркало `playsFromService` в lib/fallback.ts
        val own = ServiceRegistry.serviceOf(ref) ?: return null
        return served?.takeIf { it != own }
    }

    fun label(ref: String, served: ServiceID?, translate: Translate = appTranslate): String? {
        val id = service(ref, served) ?: return null
        return translate(LABEL, mapOf("service" to translate(ServiceRegistry.info(id).name, emptyMap())))
    }
}

/**
 * Всплывашка резерва — разовое уведомление, а не постоянная деталь (TASTE_ROOMS_PROMPT §5): одна на трек, держится 4 с.
 * Повторная загрузка того же трека (свежая ссылка, попытка попроще) молчит; трек без резерва сбрасывает память — вернулись
 * к треку с резервом, скажем снова. Зеркало `fallbackNotice` в `lib/fallback.ts`.
 */
object FallbackNotice {
    /** Что сказать (`text` — null, молчать) и новая память `shown` — трек, для которого уже сказали. */
    data class Next(val text: String?, val shown: String?)

    /** Сколько держится всплывашка резерва. */
    const val SECONDS = 4.0

    /** Остальные сообщения плеера — как обычный тост. */
    const val OTHER_SECONDS = 2.6

    /** Что сказать на поток трека `ref`. */
    fun next(via: FallbackVia?, ref: String, shown: String?, translate: Translate = appTranslate): Next {
        if (ref == shown) return Next(null, shown)
        val text = FallbackPlan.toast(via, translate)
        return Next(text, if (text == null) null else ref)
    }

    /**
     * У тоста резерва есть «Вернуть» — только после сбоя своего потока: сервис живой, можно попробовать ещё раз
     * (FIXES Э5в §3). Зеркало `canReturn` в `lib/fallback.ts`.
     */
    fun canReturn(via: FallbackVia?): Boolean = via?.reason == FallbackReason.Failed

    /** Сколько держать сообщение плеера: всплывашка резерва (`note` — её последний текст) — 4 с, остальное — 2.6 с. */
    fun seconds(message: String, note: String?): Double = if (message == note) SECONDS else OTHER_SECONDS
}

/** Название после «в»: «в Яндекс Музыке», «в SoundCloud» (как `nameIn` в `lib/services.ts`). */
val ServiceInfo.nameIn: String
    get() = when (id) {
        ServiceID.Ym -> "Яндекс Музыке"
        ServiceID.Vk -> "VK Музыке"
        ServiceID.Local -> "локальных файлах"
        ServiceID.Sc, ServiceID.Yt, ServiceID.Sp -> name
    }
