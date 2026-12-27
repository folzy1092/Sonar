package com.folzy.sonar.core.home

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.long
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.providers.MusicCore
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

// Android — core/home/Releases.kt, менять в обоих местах: порт `ios/Sonar/Core/Home/Releases.swift` (правила «Новинок») и
// `ios/Sonar/Core/Providers/MusicCore+Releases.swift` (`releaseFeed`, здесь — расширение `MusicCore.releaseFeed`). На ПК —
// `windows/src/lib/new-releases.svelte.ts`, `release-groups.ts` (`group` — общий пример `release-groups.fixture.json`) и
// `commands.rs` `release_feed`. **Правила менять во всех местах: ПК, iPhone, Android.**
// Чистая часть (`ReleaseMath`) от истории прослушиваний и от сети не зависит: список исполнителей ленты приходит параметром.
// `freshReleases` («Свежее» Sonar Mix) — `playback/wave/WaveFresh.kt`. Уведомления, фоновая проверка, память «увидел / уведомили»
// и файл `releases.json` — `core/home/ReleaseNotifier.kt`, `ReleasesWorker.kt`.

/**
 * Новинка исполнителя: альбом или сингл ([Kind.Album], по тапу — страница альбома) либо трек SoundCloud ([Kind.Track], по
 * тапу играет). JSON — как `ReleaseItem` ПК (`cover_url`), чтобы общий пример `release-groups.fixture.json` читался как есть.
 */
@Serializable
data class ReleaseItem(
    val ref: String,
    val kind: Kind,
    val title: String,
    val artist: String,
    @SerialName("cover_url") val coverUrl: String? = null,
    /** `YYYY-MM-DD`. */
    val released: String,
    /** Трек целиком — у [Kind.Track], чтобы его сыграть. */
    val track: Track? = null,
) {
    @Serializable
    enum class Kind {
        @SerialName("album")
        Album,

        @SerialName("track")
        Track,
    }
}

/**
 * Запись «Новинок»: альбом со всеми его треками из ленты — одна запись, треки SoundCloud одного исполнителя за день — одна,
 * одиночный релиз — как был. Зеркало `windows/src/lib/release-groups.ts` `ReleaseGroup` (**правила менять во всех местах**).
 */
data class ReleaseGroup(
    /** Ключ записи — его помнит «увидел / уведомили»: дописанные позже в альбом треки повторно не напоминают. */
    val key: String,
    val kind: Kind,
    /** Что открыть: альбом — его ref, иначе — ref первого трека. */
    val ref: String,
    val title: String,
    val artist: String,
    val coverUrl: String?,
    /** Самая свежая дата в записи, `YYYY-MM-DD`. */
    val released: String,
    /** Сколько треков в записи (у альбома без треков в ленте — 0). */
    val count: Int,
    val items: List<ReleaseItem>,
    val aliases: List<String> = emptyList(),
) {
    enum class Kind(val raw: String) {
        /** Альбом (по тапу — его страница). */
        Album("album"),

        /** Несколько треков исполнителя за день. */
        Tracks("tracks"),

        /** Один релиз. */
        Single("single"),
    }
}

/** Чистая часть «Новинок». Время — [Instant] и пояс [ZoneId] (на iPhone — `Date` и `TimeZone`). */
object ReleaseMath {
    val WEEK: Duration = Duration.ofDays(7)

    /** Длина ленты, как `release_feed` на ПК. */
    const val FEED_LIMIT = 60

    /** Сколько увиденных ref помнить. */
    const val SEEN_LIMIT = 600

    /** «Потянуть вниз» на странице исполнителя пересчитывает ленту не чаще (COMMUNITY Э9; как ПК `AFTER_PAGE_GAP`). */
    val AFTER_PAGE_GAP: Duration = Duration.ofMinutes(5)

    /** Пора ли пересчитать ленту после обновления страницы исполнителя. */
    fun afterPageDue(last: Instant?, now: Instant): Boolean {
        if (last == null) return true
        return Duration.between(last, now) >= AFTER_PAGE_GAP
    }

    /** Вышло за последнюю неделю (полночь дня выхода по местному времени; в будущем — не считается). */
    fun isFresh(released: String, now: Instant, zone: ZoneId = ZoneId.systemDefault()): Boolean {
        val at = dayStart(released, zone) ?: return false
        return at <= now && Duration.between(at, now) < WEEK
    }

    /** Свежие релизы, которых ещё не видели, — порядок ленты (новые первыми). */
    fun unseenFresh(items: List<ReleaseItem>, seen: Set<String>, now: Instant, zone: ZoneId = ZoneId.systemDefault()): List<ReleaseItem> =
        items.filter { isFresh(it.released, now, zone) && it.ref !in seen }

    /** Ленты исполнителей → одна: без повторов по ref, новые первыми, до [limit]. */
    fun merge(lists: List<List<ReleaseItem>>, limit: Int = FEED_LIMIT): List<ReleaseItem> {
        val refs = HashSet<String>()
        val unique = lists.flatten().filter { refs.add(it.ref) }
        return unique.sortedByDescending { it.released }.take(limit)
    }

    // --- Записи (альбом — одна запись)

    /**
     * Ключ строки ленты: альбом и его треки — по альбому, трек без альбома — исполнитель + день.
     * Как ПК `releaseKey` (**менять во всех местах**).
     */
    fun releaseKey(item: ReleaseItem): String {
        if (item.kind == ReleaseItem.Kind.Album) return "album:${item.ref}"
        val album = item.track?.album
        if (album != null && album.ref.isNotEmpty()) return "album:${album.ref}"
        return "day:${item.artist.trim().lowercase()}:${item.released}"
    }

    /** Лента → записи; порядок — как у первой строки записи в ленте (новые первыми). Как ПК `groupReleases`. */
    fun group(items: List<ReleaseItem>): List<ReleaseGroup> {
        val byKey = LinkedHashMap<String, MutableList<ReleaseItem>>()
        val aliases = mutableMapOf<String, MutableList<String>>()
        val primary = mutableListOf<ReleaseItem>()
        for (item in items) {
            val match = primary.firstOrNull { sameRelease(it, item) }
            if (match != null) {
                aliases.getOrPut(releaseKey(match)) { mutableListOf() }.add(item.ref)
                continue
            }
            primary.add(item)
            val list = byKey.getOrPut(releaseKey(item)) { mutableListOf() }
            if (list.none { it.ref == item.ref }) list += item
        }
        return byKey.mapNotNull { (key, list) -> toGroup(key, list)?.copy(aliases = aliases[key].orEmpty().distinct()) }
    }

    // Совпадение названия само по себе недостаточно. Треки альбома остаются при своём альбоме.
    private fun sameRelease(a: ReleaseItem, b: ReleaseItem): Boolean {
        if (a.kind != b.kind || a.ref.substringBefore(':') == b.ref.substringBefore(':') ||
            a.released.isBlank() || a.released != b.released || a.title.isBlank() || a.artist.isBlank() ||
            a.title.trim().lowercase() != b.title.trim().lowercase() ||
            a.artist.trim().lowercase() != b.artist.trim().lowercase()) return false
        if (a.kind == ReleaseItem.Kind.Album) return !a.coverUrl.isNullOrBlank() && a.coverUrl == b.coverUrl
        return a.track?.album == null && b.track?.album == null &&
            (a.track?.durationMs ?: 0) > 0 && a.track?.durationMs == b.track?.durationMs
    }

    private fun toGroup(key: String, list: List<ReleaseItem>): ReleaseGroup? {
        val head = list.firstOrNull() ?: return null
        val albumItem = list.firstOrNull { it.kind == ReleaseItem.Kind.Album }
        val tracks = list.filter { it.kind == ReleaseItem.Kind.Track }
        val first = albumItem ?: head
        val released = list.maxOf { it.released }
        val coverUrl = first.coverUrl ?: list.firstOrNull { !it.coverUrl.isNullOrEmpty() }?.coverUrl
        if (key.startsWith("album:")) {
            val firstTrack = tracks.firstOrNull()
            // один трек альбома без самого альбома — обычный сингл: играет по тапу
            if (albumItem == null && tracks.size == 1 && firstTrack != null) {
                return ReleaseGroup(
                    key, ReleaseGroup.Kind.Single, firstTrack.ref, firstTrack.title, first.artist, coverUrl, released, tracks.size, list,
                )
            }
            val ref = albumItem?.ref ?: firstTrack?.track?.album?.ref ?: firstTrack?.ref ?: head.ref
            val title = albumItem?.title ?: firstTrack?.track?.album?.title ?: firstTrack?.title ?: head.title
            return ReleaseGroup(key, ReleaseGroup.Kind.Album, ref, title, first.artist, coverUrl, released, tracks.size, list)
        }
        val kind = if (tracks.size > 1) ReleaseGroup.Kind.Tracks else ReleaseGroup.Kind.Single
        return ReleaseGroup(key, kind, first.ref, first.title, first.artist, coverUrl, released, tracks.size, list)
    }

    /** Запись уже знакома, если знаком её ключ — или (память до группировки) все её строки. Как ПК `groupKnown`. */
    fun groupKnown(group: ReleaseGroup, known: Set<String>): Boolean =
        group.key in known || (group.items.size == 1 && group.aliases.any { it in known }) || group.items.all { it.ref in known }

    /** Что запомнить о записи: ключ и все её строки (старая память по ref тоже узнаёт). Как ПК `groupMarks`. */
    fun groupMarks(group: ReleaseGroup): List<String> = listOf(group.key) + group.items.map { it.ref } + group.aliases

    /** Свежие записи, о которых ещё не знали, — порядок ленты (новые первыми). Свежесть — по самой новой дате записи. */
    fun unseenGroups(items: List<ReleaseItem>, seen: Set<String>, now: Instant, zone: ZoneId = ZoneId.systemDefault()): List<ReleaseGroup> =
        group(items).filter { isFresh(it.released, now, zone) && !groupKnown(it, seen) }

    /**
     * О чём телефон скажет в этой проверке: свежие записи, которых нет ни в «увидел» (на ПК — открыл колокольчик), ни в
     * «уведомили» (тост ПК или прежнее уведомление телефона); не больше [limit] — остальные подождут следующей проверки.
     * Как ПК `new-releases.svelte.ts` (**менять во всех местах**).
     */
    fun groupsToNotify(
        items: List<ReleaseItem>,
        seen: List<String>,
        toasted: List<String>,
        now: Instant,
        limit: Int,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<ReleaseGroup> {
        val seenSet = seen.toSet()
        val toastedSet = toasted.toSet()
        val pending = group(items).filter {
            isFresh(it.released, now, zone) && !groupKnown(it, seenSet) && !groupKnown(it, toastedSet)
        }
        return pending.take(maxOf(0, limit))
    }

    /**
     * «Уведомили» после проверки: прежняя память + только то, что реально показано ([sent]). «Увидел» телефон не пишет —
     * это ПК открыл колокольчик.
     */
    fun toastedAfter(sent: List<ReleaseGroup>, toasted: List<String>, limit: Int): List<String> =
        remember(sent.flatMap(::groupMarks), toasted, limit)

    /** Дата SoundCloud-трека: `release_date` → `display_date` → `created_at`, первые 10 символов. */
    fun soundCloudDate(json: JsonElement): String? {
        val date = json["release_date"].string ?: json["display_date"].string ?: json["created_at"].string ?: return null
        return if (date.length >= DATE_LENGTH) date.take(DATE_LENGTH) else null
    }

    /** Увиденные + новые, последние [limit] (порядок — как добавляли). */
    fun remember(refs: List<String>, seen: List<String>, limit: Int = SEEN_LIMIT): List<String> {
        val known = seen.toHashSet()
        val fresh = refs.filter { known.add(it) }
        return (seen + fresh).takeLast(limit)
    }

    private const val DATE_LENGTH = 10

    /** Полночь дня `YYYY-MM-DD` по поясу [zone]; не дата — `null`. */
    private fun dayStart(day: String, zone: ZoneId): Instant? {
        val parts = day.split("-").filter { it.isNotEmpty() }.mapNotNull { it.toIntOrNull() }
        if (parts.size != DATE_PARTS) return null
        return try {
            LocalDate.of(parts[0], parts[1], parts[2]).atStartOfDay(zone).toInstant()
        } catch (_: DateTimeException) {
            null
        }
    }

    private const val DATE_PARTS = 3
}

/** Сколько исполнителей опрашивать за раз. */
const val RELEASE_ARTIST_LIMIT = 24

/** Сколько последних альбомов исполнителя смотреть. */
private const val ALBUMS_PER_ARTIST = 4

/** Сколько последних заливов SoundCloud смотреть. */
private const val SOUNDCLOUD_TRACKS_PER_ARTIST = 6

private const val SOUNDCLOUD_ARTIST_PREFIX = "sca:"

/**
 * Альбомы и синглы исполнителей (по 4 последних, только с датой) + свежие заливы SoundCloud (по 6). Без Яндекса — только
 * исполнители SoundCloud, как на ПК. Новые первыми, без повторов; что свежее и что уже видели — решает [ReleaseMath].
 * [artists] — ref исполнителей (`sca:` / `yma:`): кого брать (подписки, привычные) решает вызывающий. Сеть — через сервисы
 * ядра; ошибка одного исполнителя ленту не роняет.
 */
suspend fun MusicCore.releaseFeed(artists: List<String>): List<ReleaseItem> {
    ready()
    val withYandex = hasYandex
    val refs = artists.filter { withYandex || it.startsWith(SOUNDCLOUD_ARTIST_PREFIX) }.take(RELEASE_ARTIST_LIMIT)
    val lists = coroutineScope { refs.map { ref -> async { MusicCore.attempt { releasesOf(ref) } } }.awaitAll() }
    return ReleaseMath.merge(lists.filterNotNull())
}

private suspend fun MusicCore.releasesOf(ref: String): List<ReleaseItem> {
    val albums = MusicCore.attempt { artistAlbums(ref) }.orEmpty()
    val out = albums.take(ALBUMS_PER_ARTIST).mapNotNull { album ->
        val released = album.released ?: return@mapNotNull null
        ReleaseItem(album.ref, ReleaseItem.Kind.Album, album.title, album.artist, album.coverUrl, released, null)
    }.toMutableList()
    if (!ref.startsWith(SOUNDCLOUD_ARTIST_PREFIX)) return out
    val id = ref.removePrefix(SOUNDCLOUD_ARTIST_PREFIX)
    val raw = MusicCore.attempt { withSoundCloud { it.userTracks(id, SOUNDCLOUD_TRACKS_PER_ARTIST) } }.orEmpty()
    val dates = HashMap<String, String>()
    for (json in raw) {
        val trackId = json["id"].long ?: continue
        val date = ReleaseMath.soundCloudDate(json) ?: continue
        dates.putIfAbsent("sc:$trackId", date)
    }
    for (track in keep(raw)) {
        val released = dates[track.ref] ?: continue
        out += ReleaseItem(track.ref, ReleaseItem.Kind.Track, track.title, track.artist, track.coverUrl, released, track)
    }
    return out
}
