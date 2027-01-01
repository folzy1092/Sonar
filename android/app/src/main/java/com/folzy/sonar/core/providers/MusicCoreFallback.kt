package com.folzy.sonar.core.providers

import com.folzy.sonar.core.library.TrackSourcePlan
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.int
import com.folzy.sonar.core.model.string
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

// Резервный сервис в ядре — порт `ios/Sonar/Core/Providers/MusicCore+Fallback.swift` (на ПК — `Core::resolve_playable` из
// `services/fallback.rs`). **Правила менять во всех местах: iOS, Windows, Android.** Свой поток не играет (нет на сервисе,
// только отрывок, нужна подписка, не открылся и после повтора) — тот же трек ищется по `audio.fallback_order` и играет оттуда.
// «SoundCloud через Яндекс» — тот же путь, Яндекс первым и без тоста. Пары ref → ref помнятся на сеанс (таблицы
// `track_alias`, как на ПК, тут нет).
// Актор Swift здесь — класс: состояние резерва лежит в `FallbackState` под своим замком, сетевые вызовы идут мимо него.
// Отмена (`CancellationException`) нигде не глотается: `try?` из Swift — это `attempt` с перевыбросом.

/** Что играть: поток и, если не свой, откуда он (`via`) — для тоста и плашки качества. */
data class Playable(val source: StreamSource, val via: FallbackVia?, val preview: Boolean = false) {
    /** Провайдерский ответ не меняем. Метка следует только с конкретной загрузкой в плеер. */
    internal val playbackSource get() = if (via == null && !preview) source else source.alternate()
}

/** Internal control flow for a verified-edition-only cache lookup. */
private class EditionUnavailable : Exception()

private const val ALIAS_SEARCH_LIMIT = 8

/** Дольше одного сервиса лист «Играть из» не ждёт. */
private const val SOURCES_TIMEOUT_MS = 5_000L

/** Текст ошибки, когда плеер уже сам не смог открыть свой поток (экран переводит его через `t`). */
private const val STREAM_NOT_OPENED = "поток не открылся"

/** «Своя» вторая попытка: резерв по сбою — только со второй неудачной (см. `playable`). */
private const val SECOND_ATTEMPT = 2

/**
 * Состояние резерва ядра: что сейчас играет вместо трека, найденные пары ref → ref, настройки. Все обращения — под замком
 * (запросы потока идут параллельно, в отличие от актора Swift).
 */
internal class FallbackState {
    /** Найденный ref двойника; `ref == null` — искали, там нет. */
    class Alias(val ref: String?, val url: String? = null)

    private val lock = Any()
    private val aliases = HashMap<String, HashMap<ServiceID, Alias>>()
    private val routed = HashMap<String, FallbackVia>()
    val editionLookup = YandexEditions.LookupCache()

    /** `audio.fallback` и `audio.fallback_order`. */
    @Volatile
    var settings = FallbackSettings()
        private set

    /** Новые настройки (null — прежние); правила поменялись — замены выбраны по старым и больше не годятся. */
    fun configure(next: FallbackSettings?, rulesChanged: Boolean) {
        val applied = next ?: settings
        synchronized(lock) {
            if (rulesChanged || applied != settings) routed.clear()
            settings = applied
        }
    }

    fun route(ref: String): FallbackVia? = synchronized(lock) { routed[ref] }

    fun setRoute(ref: String, via: FallbackVia) {
        synchronized(lock) { routed[ref] = via }
    }

    fun clearRoute(ref: String) {
        synchronized(lock) { routed.remove(ref) }
    }

    fun known(ref: String, service: ServiceID): Alias? = synchronized(lock) { aliases[ref]?.get(service) }

    /** Права и доступ к каталогу Яндекса зависят от подключения. Не переносим старые пары, в том числе отрицательные. */
    fun invalidateYandex() = synchronized(lock) {
        editionLookup.clear()
        val iterator = aliases.entries.iterator()
        while (iterator.hasNext()) {
            val (ref, pairs) = iterator.next()
            if (ServiceRegistry.serviceOf(ref) == ServiceID.Ym) iterator.remove()
            else {
                pairs.remove(ServiceID.Ym)
                if (pairs.isEmpty()) iterator.remove()
            }
        }
        routed.entries.removeAll { (ref, via) -> ServiceRegistry.serviceOf(ref) == ServiceID.Ym ||
            via.from == ServiceID.Ym || via.service == ServiceID.Ym }
    }

    /** Пара перестала играть — забыть (и найденное, и «нет»). */
    fun forget(ref: String, service: ServiceID) {
        synchronized(lock) { aliases[ref]?.remove(service) }
    }

    fun remember(ref: String, service: ServiceID, alias: String?, url: String? = null) {
        synchronized(lock) {
            if (aliases.size > MAX_ALIASES) aliases.clear()
            aliases.getOrPut(ref) { HashMap() }[service] = Alias(alias, url)
        }
    }

    /** Ссылка карточки найденной замены; пары нет или ссылки у карточки не было — null. */
    fun aliasUrl(ref: String, service: ServiceID): String? = synchronized(lock) { aliases[ref]?.get(service)?.url }

    companion object {
        /** Сколько пар держать в памяти, дальше — начать заново. */
        const val MAX_ALIASES = 5000
    }
}

/**
 * Поток трека с резервом. `fresh` / `safe` — как у `stream`; `broken` — свой поток уже не открылся в плеере (и после свежей
 * ссылки): сразу искать замену. `pin` — «Играть из» этого трека (`TrackSourcePlan`, null — «Авто»).
 */
suspend fun MusicCore.playable(
    track: Track,
    fresh: Boolean = false,
    safe: Boolean = false,
    broken: Boolean = false,
    pin: ServiceID? = null,
    censorYandex: () -> Boolean = { false },
    routeCurrent: () -> Boolean = { true },
    editionOnly: Boolean = false,
): Playable {
    ready()
    val ref = track.ref
    val from = ServiceRegistry.serviceOf(ref)
    if (from == null || from == ServiceID.Local) return Playable(stream(ref, fresh, safe), null)
    currentCoroutineContext().ensureActive()
    val state = fallbackState
    val requestGeneration = currentYandexGeneration()
    val sourceGeneration = requestGeneration.takeIf { from == ServiceID.Ym }
    val censor = censorYandex()
    // Decoder-safe retry still resolves the same authorized preferred edition.
    if (sourceGeneration != null && !broken &&
        (pin == null || pin == ServiceID.Ym) && YandexEditions.needsAlternate(track, censor)) {
        val query = YandexEditions.query(track)
        val rows = if (!censor && YandexEditions.needsUnmarkedProbe(track)) {
            when (val admission = withYandexGeneration(sourceGeneration) { state.editionLookup.begin(query, sourceGeneration) }) {
                is YandexEditions.LookupCache.Admission.Rows -> admission.rows
                YandexEditions.LookupCache.Admission.Unavailable -> emptyList()
                is YandexEditions.LookupCache.Admission.Probe -> {
                    val result = withTimeoutOrNull(2_000L) {
                        attempt { withYandex(generation = sourceGeneration) { client -> client.search(query, 12) } }
                    }
                    withYandexGeneration(sourceGeneration) {
                        state.editionLookup.finish(query, sourceGeneration, admission.ticket, result)
                    }
                    result.orEmpty()
                }
            }
        } else {
            attempt { withYandex(generation = sourceGeneration) { client -> client.search(query, 12) } }.orEmpty()
        }
        currentCoroutineContext().ensureActive()
        val alternate = YandexEditions.preferredVersion(track, rows, censor)
        if (alternate != null && routeCurrent() && censorYandex() == censor) {
            val source = attempt { stream(alternate.ref, fresh, safe, expectedYandexGeneration = sourceGeneration) }
            if (source != null && routeCurrent() && censorYandex() == censor) {
                return withYandexGeneration(sourceGeneration) {
                    Playable(source, FallbackVia(alternate.ref, ServiceID.Ym, ServiceID.Ym, FallbackReason.Preferred, alternate.url))
                }
            }
        }
        withYandexGeneration(sourceGeneration) { }
    }
    if (editionOnly) throw EditionUnavailable()
    val skip = mutableListOf<ServiceID>()
    var ownBroken = broken
    // замена после сбоя живёт до конца трека (FIXES Э5в §3): новый запуск — сначала свой поток; повторы плеера (`fresh`)
    // и сбой в плеере (`broken`) замену не снимают
    if (routeCurrent()) state.route(ref)?.let { if (!FallbackGate.keepsRoute(it.reason, retry = broken || fresh)) state.clearRoute(ref) }
    if (routeCurrent()) state.route(ref)?.let {
        // выбор поменяли (или вернули «Авто») — прежняя замена не играет, пара остаётся в памяти
        if (!TrackSourcePlan.keeps(it, pin, soundCloudViaYandex, state.settings.enabled)) state.clearRoute(ref)
    }
    if (routeCurrent()) state.route(ref)?.let { via ->
        val ymGeneration = requestGeneration.takeIf { via.from == ServiceID.Ym || via.service == ServiceID.Ym }
        withYandexGeneration(ymGeneration) { }
        if (broken) {
            // сломалась замена, а не свой поток
            ownBroken = false
            forgetStream(via.ref)
        } else {
            attempt { stream(via.ref, fresh, safe, expectedYandexGeneration = ymGeneration) }?.let { source ->
                return withYandexGeneration(ymGeneration) { Playable(FallbackPlan.labeled(source, via.service), via) }
            }
        }
        currentCoroutineContext().ensureActive()
        val stillCurrent = routeCurrent()
        withYandexGeneration(ymGeneration) {
            if (stillCurrent) {
                state.clearRoute(ref)
                state.forget(ref, via.service)
            }
        }
        skip += via.service
    }
    if (ownBroken) forgetStream(ref)
    // «Играть из» другого сервиса: двойник оттуда первым; не нашёлся или не играет — как в «Авто»
    if (pin != null && pin != from && pin !in skip && canSearch(pin)) {
        tryAlias(track, from, pin, FallbackReason.Pinned, fresh, requestGeneration, routeCurrent)?.let { return it }
        skip += pin
    }
    // «SoundCloud через Яндекс» — только в «Авто»
    if (pin == null && from == ServiceID.Sc && soundCloudViaYandex && !safe && !ownBroken && hasYandex && ServiceID.Ym !in skip) {
        tryAlias(track, from, ServiceID.Ym, FallbackReason.Preferred, fresh, requestGeneration, routeCurrent)?.let { return it }
        skip += ServiceID.Ym
    }
    // резерв по сбою — только со второй неудачной попытки своего потока (`FallbackGate`, как на ПК). Здесь она всегда
    // вторая: broken — плеер уже повторил свежей ссылкой (`retried`), ownStream без fresh повторяет сам, fresh — повтор
    // плеера после сбоя элемента
    val failure: Throwable = if (ownBroken) {
        Unplayable(FallbackReason.Failed, STREAM_NOT_OPENED)
    } else {
        try {
            withYandexGeneration(sourceGeneration) { }
            val own = ownStream(ref, fresh, safe, sourceGeneration)
            return withYandexGeneration(sourceGeneration) { Playable(TrackSourcePlan.labeled(own, ref, null, pin), null) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            error
        }
    }
    currentCoroutineContext().ensureActive()
    withYandexGeneration(sourceGeneration) { }
    val reason = Unplayable.reason(failure)
    val network = FallbackGate.isNetwork(failure)
    if (!FallbackGate.allows(reason, SECOND_ATTEMPT, network)) {
        journal.note("[fallback] $ref: без резерва (${reason.name.lowercase()}, сеть $network): ${failure.message}")
    } else if (state.settings.enabled) {
        for (service in FallbackPlan.candidates(state.settings.order, from, skip)) {
            if (!canSearch(service)) continue
            tryAlias(track, from, service, reason, fresh, requestGeneration, routeCurrent)?.let { return it }
        }
    }
    return withYandexGeneration(sourceGeneration) {
        // An ordinary SoundCloud snippet may still play; Yandex origin or pin must not.
        if (from == ServiceID.Ym || pin == ServiceID.Ym) throw failure
        Unplayable.preview(failure)?.let { Playable(it, null, preview = true) } ?: throw failure
    }
}

/**
 * «Играть из»: на каких сервисах трек есть — свой (если сервис отдаёт поток) и найденные двойники, в порядке реестра.
 * Двойники — из памяти пар или поиском, не дольше `SOURCES_TIMEOUT_MS` на сервис (как `play_sources` на ПК).
 */
suspend fun MusicCore.playSources(track: Track): List<ServiceID> {
    ready()
    val ref = track.ref
    val from = ServiceRegistry.serviceOf(ref)
    if (from == null || from == ServiceID.Local) return emptyList()
    val ymGeneration = currentYandexGeneration()
    val look = FallbackPlan.defaultOrder.filter { it != from && (fallbackState.known(ref, it) != null || canSearch(it)) }
    val found: List<ServiceID> = coroutineScope {
        look.map { service ->
            async { withTimeoutOrNull(SOURCES_TIMEOUT_MS) { twin(track, service, ymGeneration) } }
        }.awaitAll().filterNotNull()
    }
    return withYandexGeneration(ymGeneration.takeIf { from == ServiceID.Ym || ServiceID.Ym in look }) {
        FallbackPlan.defaultOrder.filter { it == from || it in found }
    }
}

/** Двойник трека в сервисе (или null): известная пара или поиск. */
private suspend fun MusicCore.twin(track: Track, service: ServiceID, requestGeneration: Long): ServiceID? {
    val ymGeneration = requestGeneration.takeIf { service == ServiceID.Ym || ServiceRegistry.serviceOf(track.ref) == ServiceID.Ym }
    withYandexGeneration(ymGeneration) { fallbackState.known(track.ref, service) }?.let { return if (it.ref == null) null else service }
    val wanted = fallbackMatch(track.ref, track) ?: return null
    withYandexGeneration(ymGeneration) { }
    return if (aliasRef(track.ref, wanted, service, ymGeneration) == null) null else service
}

/** Свой поток; сетевой сбой (не «не играет») — ещё раз со свежей ссылкой. */
private suspend fun MusicCore.ownStream(ref: String, fresh: Boolean, safe: Boolean, ymGeneration: Long?): StreamSource = try {
    stream(ref, fresh, safe, expectedYandexGeneration = ymGeneration)
} catch (cancel: CancellationException) {
    throw cancel
} catch (error: Exception) {
    currentCoroutineContext().ensureActive()
    if (error is Unplayable || fresh) throw error
    stream(ref, fresh = true, safe = safe, expectedYandexGeneration = ymGeneration)
}

/**
 * Можно ли сейчас искать в сервисе: SoundCloud и YouTube Music — без входа, Яндекс — если подключён (как `canSearch` на
 * iPhone).
 */
fun MusicCore.canSearch(service: ServiceID): Boolean = when (service) {
    ServiceID.Sc, ServiceID.Yt -> true
    ServiceID.Ym -> hasYandex
    ServiceID.Vk, ServiceID.Sp, ServiceID.Local -> false
}

/** Тот же трек в `service` и его поток; нет или не играет — null. */
private suspend fun MusicCore.tryAlias(
    track: Track,
    from: ServiceID,
    service: ServiceID,
    reason: FallbackReason,
    fresh: Boolean,
    requestGeneration: Long,
    routeCurrent: () -> Boolean,
): Playable? {
    val ymGeneration = requestGeneration.takeIf { service == ServiceID.Ym || from == ServiceID.Ym }
    val wanted = fallbackMatch(track.ref, track) ?: return null
    withYandexGeneration(ymGeneration) { }
    val alias = aliasRef(track.ref, wanted, service, ymGeneration) ?: return null
    withYandexGeneration(ymGeneration) { }
    val source = attempt { stream(alias, fresh, expectedYandexGeneration = ymGeneration) }
    currentCoroutineContext().ensureActive()
    val stillCurrent = routeCurrent()
    return withYandexGeneration(ymGeneration) {
        if (source == null) {
            // найденное перестало играть — в следующий раз искать заново
            if (stillCurrent) fallbackState.forget(track.ref, service)
            null
        } else {
            val via = FallbackVia(alias, service, from, reason, url = fallbackState.aliasUrl(track.ref, service))
            if (stillCurrent) fallbackState.setRoute(track.ref, via)
            Playable(FallbackPlan.labeled(source, service), via)
        }
    }
}

/** Что искать. SoundCloud — по сырому JSON (исполнитель из метаданных, полная длительность), иначе — по треку. */
suspend fun MusicCore.fallbackMatch(ref: String, meta: Track?): TrackMatch? {
    if (ServiceRegistry.serviceOf(ref) == ServiceID.Sc) {
        val id = ref.removePrefix("sc:")
        val json = cachedRaw(ref) ?: attempt { withSoundCloud { it.trackJson(id) } }
        if (json != null) {
            rememberRaw(ref, json)
            return TrackMatch.soundCloud(
                uploader = json["user"]["username"].string.orEmpty(),
                metaArtist = json["publisher_metadata"]["artist"].string,
                title = json["title"].string.orEmpty(),
                durationMs = json["full_duration"].int ?: json["duration"].int ?: 0,
            )
        }
    }
    if (meta == null || meta.title.isBlank()) return null
    return TrackMatch.from(meta)
}

/** ref того же трека в `service` (память на сеанс; «нет» тоже помнится, сбой сети — нет). */
suspend fun MusicCore.aliasRef(ref: String, wanted: TrackMatch, service: ServiceID, generation: Long? = null): String? {
    val ymGeneration = (generation ?: currentYandexGeneration()).takeIf { service == ServiceID.Ym || ServiceRegistry.serviceOf(ref) == ServiceID.Ym }
    withYandexGeneration(ymGeneration) { fallbackState.known(ref, service) }?.let { return it.ref }
    val target = Service.fromId(service) ?: return null
    var failed = false
    var found: String? = null
    var foundUrl: String? = null
    for (query in wanted.queries) {
        try {
            val candidates = if (service == ServiceID.Ym) withYandex(generation = ymGeneration) { it.search(query, ALIAS_SEARCH_LIMIT) }
                else search(query, target, ALIAS_SEARCH_LIMIT)
            val match = wanted.best(candidates, reuploads = service == ServiceID.Sc)
            if (match != null) {
                found = match.ref
                foundUrl = match.url?.takeIf { it.isNotEmpty() }
                break
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed = true
        }
    }
    currentCoroutineContext().ensureActive()
    return withYandexGeneration(ymGeneration) {
        if (found != null || !failed) fallbackState.remember(ref, service, found, foundUrl)
        found
    }
}

/** `try?` из Swift: ошибка — null, но отмену не глотаем. */
private suspend fun <T> attempt(block: suspend () -> T): T? = try {
    block()
} catch (cancel: CancellationException) {
    throw cancel
} catch (_: Exception) {
    null
}
