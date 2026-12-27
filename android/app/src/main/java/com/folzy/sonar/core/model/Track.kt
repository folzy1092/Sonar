package com.folzy.sonar.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Модели — тот же JSON, что в docs/API.md §3, на iPhone (`ios/Sonar/Core/Models/Track.swift`) и в Windows-клиенте
// (`windows/src-tauri/src/providers/mod.rs`): их же отдаёт сервер. Имена полей и смысл — как в Swift, чтобы порты
// провайдеров ложились один в один. **Менять во всех местах: iOS, Windows, Android.**
// ref: `sc:<id>` / `ym:<id>` — трек, `sca:` / `yma:` — исполнитель, `scalb:` / `ymalb:` — альбом, `scpl:<id>` /
// `ympl:<uid>:<kind>` — плейлист сервиса; YouTube Music — `yt:` / `yta:` / `ytalb:` / `ytpl:`.
// Старые треки убранного VK (`vk:` …) разбираются реестром, но клиента у них нет. Все префиксы — в `ServiceRegistry.kt`.
// Адреса (`coverUrl`, `url`) — строки, как JSON: `java.net.URL` не нужен.

@Serializable
data class Track(
    val ref: String,
    val title: String,
    val artist: String,
    val artists: List<ArtistRef> = emptyList(),
    val album: AlbumRef? = null,
    @SerialName("duration_ms") val durationMs: Int = 0,
    @SerialName("cover_url") val coverUrl: String? = null,
    val url: String? = null,
    val explicit: Boolean = false,
    val available: Boolean = true,
    /** Сколько раз слушали на сервисе (SoundCloud `playback_count`; Яндекс не отдаёт). */
    val plays: Int? = null,
    /** Жанр и теги — для режимов волны. */
    val tags: String? = null,
    /** Громкость EBU R128, LUFS (Яндекс `r128.i`) — для нормализации; SoundCloud не отдаёт. */
    val loudness: Double? = null,
    /** Метаданные выдачи. В обмен и снимок очереди не входят, загрузки хранят год отдельно. */
    @kotlinx.serialization.Transient val releaseYear: Int? = null,
) {
    val id: String get() = ref

    /** Источник по ref: SoundCloud, Яндекс или YouTube Music. */
    val service: Service? get() = Service.fromRef(ref)

    /**
     * Артисты трека для вкуса и волны (как `wave.rs` `artist_keys`): имена из `artists` в нижнем регистре без
     * крайних пробелов, а если списка нет — строка `artist` целиком. Первый — главный.
     * По запятым и `&` не режем («Tyler, The Creator», «Simon & Garfunkel»).
     */
    val artistKeys: List<String>
        get() {
            val out = LinkedHashSet<String>()
            for (a in artists) {
                val key = a.name.trim().lowercase()
                if (key.isNotEmpty()) out.add(key)
            }
            if (out.isEmpty()) out.add(artist.trim().lowercase())
            return out.toList()
        }

    /** Главный артист — по нему лимиты разнообразия волны, пауза, подборки. */
    val artistKey: String get() = artistKeys[0]

    /** ref главного артиста (`sca:` / `yma:`) — для его страницы, популярных треков и релизов. */
    val mainArtistRef: String?
        get() = artists.asSequence().map { it.ref }.firstOrNull { ref ->
            ARTIST_PREFIXES.any { ref.startsWith(it) } && ref != MISSING_ARTIST
        }

    /** Имя главного артиста для подписи. */
    val mainArtistName: String
        get() = artists.firstOrNull()?.name?.trim().orEmpty().ifEmpty { artist }
}

/** Префиксы исполнителей работающих сервисов: `sca:`, `yma:`, `yta:`. */
private val ARTIST_PREFIXES: List<String> by lazy { Service.entries.map { it.info.prefixes.artist!! + ":" } }

/** У SoundCloud без id пользователя приходит `sca:0` — такого исполнителя нет. */
private val MISSING_ARTIST: String by lazy { Service.Soundcloud.info.prefixes.artist!! + ":0" }

@Serializable
data class ArtistRef(
    val ref: String,
    val name: String,
    @SerialName("avatar_url") val avatarUrl: String? = null,
)

@Serializable
data class AlbumRef(
    val ref: String,
    val title: String,
)

@Serializable
data class Album(
    val ref: String,
    val title: String,
    val artist: String,
    val artists: List<ArtistRef> = emptyList(),
    @SerialName("cover_url") val coverUrl: String? = null,
    val year: Int? = null,
    /** `YYYY-MM-DD`, если сервис знает. */
    val released: String? = null,
    @SerialName("track_count") val trackCount: Int = 0,
    val url: String? = null,
    /** Вид релиза: `album` / `single` / `ep` / `compilation`; знает только Spotify, у остальных сервисов `null`. */
    val kind: String? = null,
)

@Serializable
data class Artist(
    val ref: String,
    val name: String,
    @SerialName("avatar_url") val avatarUrl: String? = null,
    val followers: Int? = null,
    val url: String? = null,
    /** Слушатели за месяц — у Яндекса (`stats.lastMonthListeners`) и Spotify (`stats.monthlyListeners`); как ПК. */
    val listeners: Int? = null,
)

/** Плейлист сервиса — «фантомный», виден, пока не перенесён в Sonar. */
@Serializable
data class ServicePlaylist(
    val ref: String,
    val title: String,
    val owner: String,
    @SerialName("cover_url") val coverUrl: String? = null,
    @SerialName("track_count") val trackCount: Int = 0,
)

@Serializable
data class SearchResults(
    val tracks: List<Track> = emptyList(),
    val artists: List<Artist> = emptyList(),
    val albums: List<Album> = emptyList(),
    val playlists: List<ServicePlaylist> = emptyList(),
)

/** Откуда играть: прямой файл или HLS. quality — что реально играет, для плашки: «AAC 160», «MP3 320», «FLAC». */
sealed interface StreamSource {
    val url: String
    val quality: String

    /** Метка конкретного результата разрешения. Резерв и отрывок не подходят для общего сведения. */
    val original: Boolean
    fun alternate(): StreamSource = when (this) {
        is File -> copy(original = false)
        is Hls -> copy(original = false)
    }

    data class File(override val url: String, override val quality: String, override val original: Boolean = true) : StreamSource

    data class Hls(override val url: String, override val quality: String, override val original: Boolean = true) : StreamSource
}

/**
 * Подключаемые сервисы приложения. Сырые значения (`raw`) хранятся в настройках и секретах — не менять.
 * Остальные сервисы реестра (`ServiceID`) появятся здесь, когда заработают.
 */
@Serializable
enum class Service(val raw: String) {
    @SerialName("soundcloud") Soundcloud("soundcloud"),
    @SerialName("yandex") Yandex("yandex"),
    @SerialName("youtube") Youtube("youtube"),
    ;

    /** Короткий id в реестре. */
    val id: ServiceID
        get() = when (this) {
            Soundcloud -> ServiceID.Sc
            Yandex -> ServiceID.Ym
            Youtube -> ServiceID.Yt
        }

    val info: ServiceInfo get() = ServiceRegistry.info(id)

    val title: String get() = info.name

    /** Следующий сервис по кругу — кнопка сервиса в Поиске (SoundCloud → Яндекс → YouTube Music → …). */
    val next: Service get() = entries[(ordinal + 1) % entries.size]

    companion object {
        /** `Sc` — SoundCloud, `Ym` — Яндекс, `Yt` — YouTube Music; у остальных сервисов реестра (и убранного VK) клиента нет. */
        fun fromId(id: ServiceID): Service? = when (id) {
            ServiceID.Sc -> Soundcloud
            ServiceID.Ym -> Yandex
            ServiceID.Yt -> Youtube
            ServiceID.Vk, ServiceID.Sp, ServiceID.Local -> null
        }

        /** По префиксу ref из реестра: `sc:`, `sca:`, `scalb:`, `scpl:` — SoundCloud, `ym…:` — Яндекс, `yt…:` — YouTube Music. */
        fun fromRef(ref: String): Service? = ServiceRegistry.serviceOf(ref)?.let(::fromId)
    }
}

/** Ошибка сервиса — понятным текстом для пользователя (как `http_error` в Rust и `ServiceError` в Swift). */
class ServiceError(override val message: String) : Exception(message) {
    override fun equals(other: Any?): Boolean = other is ServiceError && other.message == message

    override fun hashCode(): Int = message.hashCode()

    companion object {
        fun http(service: String, status: Int): ServiceError {
            val why = when {
                status == 401 || status == 403 -> "токен не подошёл или устарел"
                // SoundCloud часто удаляет треки по жалобе правообладателя — говорим прямо, что это не поломка Sonar
                status == 404 && service == "SoundCloud" -> "удалено — возможно, по жалобе правообладателя"
                status == 404 -> "не найдено"
                status == 429 -> "слишком много запросов, подожди минуту"
                status == 451 -> "недоступно в твоей стране"
                else -> "сервис ответил ошибкой"
            }
            return ServiceError("$service: $why (HTTP $status)")
        }
    }
}

/**
 * Оценка исхода трека — одна шкала для всех сигналов (docs/WAVE.md 1.3; та же функция — iPhone `Track.swift` `Outcome`,
 * Windows `src/player/reward.ts` и `wave.rs` `reward`). **Менять во всех местах.**
 *
 * | исход (f = прослушано / длительность)        | оценка |
 * |----------------------------------------------|--------|
 * | 👎                                           | −2     |
 * | лайк во время трека или трек уже в Любимых   | +1.5   |
 * | ручной пропуск, f < 0.25 или < 30 с — ранний  | −1     |
 * | ручной пропуск, 0.25 ≤ f < 0.5               | −0.4   |
 * | ручной пропуск, 0.5 ≤ f < 0.8                | 0      |
 * | f ≥ 0.8 (как угодно закончился)              | +1     |
 * | сменился не пропуском, f < 0.8               | 0      |
 *
 * Длительность 0 — по секундам: < 30 с — ранний пропуск, ≥ 150 с — дослушан.
 */
object Outcome {
    private const val EARLY_MS = 30_000
    private const val FULL_WITHOUT_DURATION_MS = 150_000

    fun reward(listenedMs: Int, durationMs: Int, manualSkip: Boolean, liked: Boolean = false, disliked: Boolean = false): Double {
        if (disliked) return -2.0
        if (liked) return 1.5
        val early = listenedMs < EARLY_MS
        if (durationMs <= 0) {
            if (listenedMs >= FULL_WITHOUT_DURATION_MS) return 1.0
            return if (manualSkip && early) -1.0 else 0.0
        }
        val f = listenedMs.toDouble() / durationMs.toDouble()
        if (f >= 0.8) return 1.0
        if (!manualSkip) return 0.0
        if (f < 0.25 || early) return -1.0
        if (f < 0.5) return -0.4
        return 0.0
    }
}
