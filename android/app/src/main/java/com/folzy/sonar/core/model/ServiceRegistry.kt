package com.folzy.sonar.core.model

// Реестр сервисов — одно место со списком (docs/API.md «Префиксы ref»). Порт `ios/Sonar/Core/Models/ServiceRegistry.swift`;
// та же таблица — Windows `providers/registry.rs` и `lib/services.ts`; порядок строк — порядок показа везде.
// **Менять во всех местах: iOS, Windows, Android.**
// Две записи имени: короткий id (`sc`, корень префиксов ref) и длинный key (`soundcloud`, имя в хранилище секретов и
// в `general.platform`). Сервисы с implemented = false пока только описаны: интерфейс их не показывает.

/** Короткий id сервиса — корень префиксов ref и источник поиска. */
enum class ServiceID(val raw: String) {
    Sc("sc"),
    Ym("ym"),
    Yt("yt"),
    Vk("vk"),
    Sp("sp"),
    Local("local"),
}

/** Что за объект у ref: трек, альбом, исполнитель или плейлист сервиса. */
enum class RefKind { Track, Album, Artist, Playlist }

/** Что сервис умеет (у неподключённых к коду сервисов — цель, ничего по ней не делается). */
data class ServiceCaps(
    val search: Boolean,
    val stream: Boolean,
    val library: Boolean,
    val playlists: Boolean,
    val similar: Boolean,
    val login: Boolean,
    val key: Boolean,
)

/** Префиксы ref сервиса: `sc` → `sc:<id>`, `scalb:<id>`, `sca:<id>`, `scpl:<id>`. */
data class ServicePrefixes(
    val track: String,
    val album: String?,
    val artist: String?,
    val playlist: String?,
)

data class ServiceInfo(
    val id: ServiceID,
    /** Длинное имя: `soundcloud`, `yandex`… — секреты, `service_accounts.service`, `general.platform`. */
    val key: String,
    /** Название по-русски (исходная строка для `t()`). */
    val name: String,
    /** Цвет знака, `#RRGGBB`. */
    val color: String,
    /** Файл цветного знака в `brand/icon/`. */
    val icon: String?,
    /** Файл одноцветного знака в `brand/icon/`. */
    val iconMono: String?,
    val prefixes: ServicePrefixes,
    val caps: ServiceCaps,
    /** Сервис уже работает в приложении. Остальные скрыты в интерфейсе. */
    val implemented: Boolean,
) {
    /** Все префиксы сервиса с видом объекта. */
    internal val kinds: List<Pair<String, RefKind>>
        get() = buildList {
            add(prefixes.track to RefKind.Track)
            prefixes.album?.let { add(it to RefKind.Album) }
            prefixes.artist?.let { add(it to RefKind.Artist) }
            prefixes.playlist?.let { add(it to RefKind.Playlist) }
        }
}

data class ParsedRef(val info: ServiceInfo, val kind: RefKind)

object ServiceRegistry {
    /** Шесть сервисов в порядке показа. */
    val all: List<ServiceInfo> = listOf(
        ServiceInfo(
            id = ServiceID.Sc, key = "soundcloud", name = "SoundCloud", color = "#FF5500",
            icon = "SoundCloud.svg", iconMono = "soundcloud-mono.svg",
            prefixes = ServicePrefixes(track = "sc", album = "scalb", artist = "sca", playlist = "scpl"),
            caps = ServiceCaps(search = true, stream = true, library = true, playlists = true, similar = true, login = true, key = true),
            implemented = true,
        ),
        ServiceInfo(
            id = ServiceID.Ym, key = "yandex", name = "Яндекс Музыка", color = "#FFBC0D",
            icon = "Yandex-Music.svg", iconMono = "yandex-music-mono.svg",
            prefixes = ServicePrefixes(track = "ym", album = "ymalb", artist = "yma", playlist = "ympl"),
            caps = ServiceCaps(search = true, stream = true, library = true, playlists = true, similar = true, login = true, key = true),
            implemented = true,
        ),
        ServiceInfo(
            id = ServiceID.Yt, key = "youtube", name = "YouTube Music", color = "#FF0033",
            icon = "youtube-music.svg", iconMono = "youtube-music-mono.svg",
            prefixes = ServicePrefixes(track = "yt", album = "ytalb", artist = "yta", playlist = "ytpl"),
            // key — cookie music.youtube.com вручную, если окно входа не пустило
            caps = ServiceCaps(search = true, stream = true, library = true, playlists = true, similar = true, login = true, key = true),
            implemented = true,
        ),
        ServiceInfo(
            id = ServiceID.Vk, key = "vk", name = "VK Музыка", color = "#0077FF",
            icon = "vk.svg", iconMono = "vk-mono.svg",
            prefixes = ServicePrefixes(track = "vk", album = "vkalb", artist = "vka", playlist = "vkpl"),
            caps = ServiceCaps(search = false, stream = false, library = false, playlists = false, similar = false, login = false, key = false),
            implemented = false,
        ),
        ServiceInfo(
            id = ServiceID.Sp, key = "spotify", name = "Spotify", color = "#1ED760",
            icon = "spotify.svg", iconMono = "spotify-mono.svg",
            prefixes = ServicePrefixes(track = "sp", album = "spalb", artist = "spa", playlist = "sppl"),
            // играет только на ПК с Premium (librespot); на телефоне — метаданные, трек играет резервный сервис.
            // Рекомендаций Spotify не берём
            caps = ServiceCaps(search = true, stream = false, library = true, playlists = true, similar = false, login = true, key = true),
            implemented = true,
        ),
        ServiceInfo(
            id = ServiceID.Local, key = "local", name = "Локальные файлы", color = "#8E8E93",
            icon = null, iconMono = null,
            prefixes = ServicePrefixes(track = "local", album = null, artist = null, playlist = null),
            caps = ServiceCaps(search = false, stream = true, library = true, playlists = false, similar = false, login = false, key = false),
            implemented = false,
        ),
    )

    /** Строка реестра по id (есть у каждого id). */
    fun info(id: ServiceID): ServiceInfo = all.first { it.id == id }

    /** По короткому id или длинному key: `sc` и `soundcloud` — SoundCloud. */
    fun byKey(s: String): ServiceInfo? = all.firstOrNull { it.id.raw == s || it.key == s }

    /**
     * Сервис и вид объекта по ref. Префикс — текст до первого `:`, сравнивается целиком (не «начинается с»):
     * `scpl:likes` — плейлист SoundCloud, `ympl:42:1003` — плейлист Яндекса. Без `:`, с пустым префиксом,
     * `pl_…` (свои плейлисты), `similar:<ref>` и прочее — null.
     */
    fun parse(ref: String): ParsedRef? {
        val colon = ref.indexOf(':')
        if (colon <= 0) return null
        val prefix = ref.substring(0, colon)
        for (info in all) {
            val match = info.kinds.firstOrNull { it.first == prefix } ?: continue
            return ParsedRef(info, match.second)
        }
        return null
    }

    /** Сервис по ref (любой вид объекта). */
    fun serviceOf(ref: String): ServiceID? = parse(ref)?.info?.id

    /**
     * Убранные сервисы (VK — 2026-11-25, решение владельца): префиксы остаются, чтобы старые треки в
     * медиатеке разбирались и показывали значок, но ничего не открывается — играет резервный сервис.
     */
    val retired: Set<ServiceID> = setOf(ServiceID.Vk)

    /** Работающие сервисы в порядке показа: SoundCloud, Яндекс, YouTube Music, Spotify. */
    val implemented: List<ServiceInfo> get() = all.filter { it.implemented }

    /**
     * Лучший звук — первым: кого оставить среди дублей (`DupeFinder`). Тот же порядок — `QUALITY_ORDER`
     * в `providers/registry.rs`: Яндекс (FLAC) > свой файл > Spotify > YouTube Music > SoundCloud > убранный VK.
     */
    val qualityOrder: List<ServiceID> = listOf(ServiceID.Ym, ServiceID.Local, ServiceID.Sp, ServiceID.Yt, ServiceID.Sc, ServiceID.Vk)

    /** Место трека по качеству звука: меньше — лучше; ref без сервиса — последним. */
    fun qualityRank(ref: String): Int =
        serviceOf(ref)?.let { qualityOrder.indexOf(it) }?.takeIf { it >= 0 } ?: qualityOrder.size
}
