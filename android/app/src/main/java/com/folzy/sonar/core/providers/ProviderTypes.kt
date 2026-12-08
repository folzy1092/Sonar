package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.Track
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Общие типы провайдеров — порт `ServiceAccount` (`ios/Sonar/Core/Providers/SoundCloud.swift`), `ArtistTrack`
// (`Core/Library/ArtistPageCore.swift`), `Unplayable` и `FallbackReason` (`Core/Providers/Fallback.swift`).
// JSON аккаунта — те же ключи, что у Swift `Codable` (`avatarURL`): запись в хранилище секретов читается на обеих
// платформах. **Менять во всех местах: iOS, Android.**

/** Подключённый аккаунт сервиса — для экрана «Сервисы». */
@Serializable
data class ServiceAccount(
    val name: String? = null,
    @SerialName("avatarURL") val avatarUrl: String? = null,
    /** id аккаунта в сервисе — для его плейлистов и лайков. */
    val uid: String? = null,
    /** Подписка (Яндекс Плюс); null — сервис не говорит. */
    val premium: Boolean? = null,
)

/** Трек исполнителя для «Все треки»: трек и дата выхода `YYYY-MM-DD`. */
data class ArtistTrack(val track: Track, val released: String?)

/** Почему трек играет не со своего сервиса (`Reason` в `providers/unplayable.rs` на ПК). */
@Serializable
enum class FallbackReason {
    /** Трека на сервисе нет (`available: false`, нет потока, сервис не подключён). */
    @SerialName("unavailable") Unavailable,

    /** Только отрывок: превью / `policy: SNIP` SoundCloud, превью вместо полного трека Яндекса. */
    @SerialName("preview") Preview,

    /** Сервис играет только с подпиской. */
    @SerialName("premium") Premium,

    /** Поток не открылся и после повтора. */
    @SerialName("failed") Failed,

    /** Не беда, а настройка: «SoundCloud через Яндекс». */
    @SerialName("preferred") Preferred,

    /** Выбор пользователя: «Играть из» у этого трека. */
    @SerialName("pinned") Pinned,
}

/**
 * «Свой поток не играет» с причиной. Текст — русский, как у Swift: его видят журнал и тост (через `ServiceErrorText`).
 * `preview` — отрывок, который можно сыграть, если замены нет.
 */
class Unplayable(
    val reason: FallbackReason,
    override val message: String,
    val preview: StreamSource? = null,
) : Exception(message) {
    companion object {
        /** Причина ошибки потока: своя у `Unplayable`, остальное — «не открылся». */
        fun reason(of: Throwable): FallbackReason = (of as? Unplayable)?.reason ?: FallbackReason.Failed

        /** Отрывок из ошибки, если он есть. */
        fun preview(of: Throwable): StreamSource? = (of as? Unplayable)?.preview
    }
}
