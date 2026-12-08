package com.folzy.sonar.core.library

import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.providers.FallbackPlan
import com.folzy.sonar.core.providers.FallbackReason
import com.folzy.sonar.core.providers.FallbackVia

// «Играть из» — сервис, закреплённый за одним треком (лист трека). Порт `ios/Sonar/Core/Library/TrackSource.swift`
// (ПК — `store/track_source.rs`, `services/fallback.rs`, `lib/track-source.ts`). «Авто» (нет записи) — как раньше:
// резерв и «SoundCloud через Яндекс» решают сами. Закреплён другой сервис — двойник оттуда первым (причина `Pinned`);
// закреплён свой — «SoundCloud через Яндекс» трек не трогает. Не играет выбранное — дальше как в «Авто». Хранится в
// библиотеке (`LibraryStore.sources` на iPhone; на Android — вместе с библиотекой), едет синком в `track_pref` полем `source` (ключ сервиса, `null` — «Авто»).
// **Правила менять во всех местах: iOS, Windows, Android.**
object TrackSourcePlan {
    /**
     * Ключ сервиса (`sc`, `ym`, `yt` или ключ реестра) → сервис, который можно закрепить: как резерв — ищет и отдаёт
     * поток. Неизвестное — «Авто» (null). Как `pin_of` в Rust.
     */
    fun pin(key: String?): ServiceID? {
        val info = key?.let(ServiceRegistry::byKey) ?: return null
        return info.id.takeIf { FallbackPlan.canBackUp(info) }
    }

    /**
     * Прежняя замена ещё годится (`Fallback::allows` в Rust): «SoundCloud через Яндекс» — своим ключом, «Играть из» —
     * выбором, остальное — `audio.fallback`. Закреплён другой сервис — замена не годится, если только закреплён свой и он
     * не играет (тогда резерв — по беде, а не по выбору).
     */
    fun keeps(via: FallbackVia, pin: ServiceID?, scViaYandex: Boolean, fallbackOn: Boolean): Boolean {
        if (pin != null) {
            val ownFailed = pin == via.from && via.reason != FallbackReason.Preferred && via.reason != FallbackReason.Pinned
            if (pin != via.service && !ownFailed) return false
        }
        return when (via.reason) {
            FallbackReason.Pinned -> pin == via.service
            FallbackReason.Preferred -> scViaYandex
            else -> fallbackOn
        }
    }

    /** Вариант в листе: «Авто» (null) или сервис. */
    data class Choice(val service: ServiceID?) {
        val id: String get() = service?.raw ?: "auto"
    }

    /**
     * Варианты «Играть из»: «Авто» и сервисы, где трек есть (свой первым — порядок реестра). Выбирать не из чего (трек
     * нашёлся только у себя и ничего не закреплено) — пусто. Как `sourceChoices` на ПК.
     */
    fun choices(ref: String, services: List<ServiceID>, pinned: ServiceID?): List<Choice> {
        val own = ServiceRegistry.serviceOf(ref)
        val list = services.distinct().toMutableList()
        if (pinned != null && pinned !in list) list += pinned
        if (list.none { it != own } && pinned == null) return emptyList()
        return listOf(Choice(null)) + list.map { Choice(it) }
    }

    /** Плашка: откуда играет трек с выбранным «Играть из» — сервис пишется и у своего. «Авто» — как раньше. */
    fun labeled(source: StreamSource, ref: String, via: FallbackVia?, pinned: ServiceID?): StreamSource {
        if (pinned == null || via != null) return source
        val own = ServiceRegistry.serviceOf(ref) ?: return source
        return FallbackPlan.labeled(source, own)
    }
}
