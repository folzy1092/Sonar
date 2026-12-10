package com.folzy.sonar.features.library

import com.folzy.sonar.core.importer.ImportHead
import com.folzy.sonar.core.importer.ImportProgress
import com.folzy.sonar.core.importer.ImportSummary
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceInfo
import com.folzy.sonar.core.model.ServicePlaylist
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.storage.SonarPlaylist
import com.folzy.sonar.ui.format.tracksCount

// Логика плейлистов сервисов в Медиатеке и экранов «плейлист сервиса» и «перенос» — порт iOS `LibraryServices`
// (`ServicePlaylistsBlock.swift`), `SaveToMine.swift` и состояний `ImportScreen.swift`. Без Compose, чтобы гонять JVM-тестами.

/** Не чаще раза в 5 минут (`reloadPlaylists` на iPhone): пока вкладка просто открывается и закрывается, сеть не трогаем. */
private const val RELOAD_INTERVAL_MS = 300_000L

/** Суффикс ref «Лайки SoundCloud» / «Мне нравится» Яндекса. */
private const val LIKES_SUFFIX = ":likes"

object LibraryServices {
    // Сервисы, чьи плейлисты читает ядро (`MusicCore.myPlaylists`); VK и «Локальные файлы» плейлистов не имеют.
    private val shown = listOf(ServiceID.Sc, ServiceID.Ym, ServiceID.Yt, ServiceID.Sp)

    /** Сервисы блока по порядку реестра. */
    val all: List<ServiceInfo> get() = ServiceRegistry.all.filter { it.implemented && it.caps.playlists && it.id in shown }

    /** Выбранный сервис (id из настроек блока); неизвестный или пустой — первый. */
    fun current(selected: String?): ServiceInfo = all.firstOrNull { it.id.raw == selected } ?: all.first()

    /** Следующий сервис по кругу — тап по шапке блока. */
    fun next(current: ServiceID): ServiceID {
        val list = all
        val index = list.indexOfFirst { it.id == current }.coerceAtLeast(0)
        return list[(index + 1) % list.size].id
    }

    /** Плейлисты сервиса, ещё не перенесённые в Sonar. */
    fun playlists(all: List<ServicePlaylist>, id: ServiceID, moved: Set<String>): List<ServicePlaylist> =
        all.filter { ServiceRegistry.serviceOf(it.ref) == id && it.ref !in moved }

    /** Сервис подключён — значит, вернул хотя бы строку «Лайки». */
    fun connected(all: List<ServicePlaylist>, id: ServiceID): Boolean = all.any { ServiceRegistry.serviceOf(it.ref) == id }

    /** ref плейлистов сервисов, уже перенесённых в свои. */
    fun moved(own: List<SonarPlaylist>): Set<String> = own.mapNotNullTo(HashSet()) { it.sourceRef }

    /** Поиск по Медиатеке: название или владелец содержит запрос (без регистра и пробелов по краям). */
    fun matching(all: List<ServicePlaylist>, query: String): List<ServicePlaylist> {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return all
        return all.filter { it.title.lowercase().contains(needle) || it.owner.lowercase().contains(needle) }
    }

    fun isLikes(playlist: ServicePlaylist): Boolean = playlist.ref.endsWith(LIKES_SUFFIX)

    /**
     * Подпись плитки: у «Лайков» и «Мне нравится» — сервис (иначе не понять, чьи лайки), у остальных — число треков,
     * а без числа — владелец.
     */
    fun caption(playlist: ServicePlaylist, serviceName: String): String = when {
        isLikes(playlist) -> serviceName
        playlist.trackCount > 0 -> tracksCount(playlist.trackCount)
        else -> playlist.owner
    }

    /** Ключ перезагрузки: смена аккаунта (uid, иначе имя) заставляет список читаться заново. */
    fun reloadKey(status: MusicCore.Status): String =
        listOf(status.soundCloud, status.yandex, status.youtube, status.spotify).joinToString("|") { it?.uid ?: it?.name ?: "-" }

    /** Подключён ли хоть один сервис (в `status` есть аккаунт) — без этого блока в Медиатеке нет. */
    fun anyConnected(status: MusicCore.Status): Boolean =
        status.soundCloud != null || status.yandex != null || status.youtube != null || status.spotify != null

    /** Читать ли список: принудительно (потянули), сменился аккаунт или прошло больше 5 минут; пока грузится — нет. */
    fun shouldReload(force: Boolean, key: String, loadedFor: String?, nowMs: Long, loadedAtMs: Long, loading: Boolean): Boolean {
        if (loading) return false
        return force || key != loadedFor || nowMs - loadedAtMs > RELOAD_INTERVAL_MS
    }

    /** Блок виден, если есть подключённый сервис и первая загрузка идёт или хоть что-то пришло; иначе его нет совсем. */
    fun visible(connected: Boolean, loadedOnce: Boolean, playlists: List<ServicePlaylist>): Boolean =
        connected && (!loadedOnce || playlists.isNotEmpty())

    /** Что под шапкой блока для выбранного сервиса. */
    sealed interface Content {
        /** Список ещё не пришёл: два серых квадрата. */
        data object Loading : Content

        /** Сервис не подключён: карточка «нажми, чтобы войти». */
        data object NotConnected : Content

        /** Всё уже перенесено. */
        data object AllMoved : Content

        data class Tiles(val list: List<ServicePlaylist>) : Content
    }

    fun content(all: List<ServicePlaylist>, id: ServiceID, moved: Set<String>, loading: Boolean): Content {
        if (loading && all.isEmpty()) return Content.Loading
        if (!connected(all, id)) return Content.NotConnected
        val list = playlists(all, id, moved)
        return if (list.isEmpty()) Content.AllMoved else Content.Tiles(list)
    }
}

/** Что показывает кнопка «В мои» на экране плейлиста сервиса. */
enum class SaveButton {
    /** Ещё не переносили. */
    SaveToMine,

    /** Уже есть свой плейлист с этим источником: «Уже в Sonar», «Открыть» и «Ещё копия». */
    AlreadyInSonar,
}

object ServicePlaylistLogic {
    fun button(existing: SonarPlaylist?): SaveButton = if (existing == null) SaveButton.SaveToMine else SaveButton.AlreadyInSonar

    /** Сохранять можно, когда треки прочитаны и они есть. */
    fun canSave(tracksCount: Int): Boolean = tracksCount > 0
}

/** Что рисует экран переноса. */
sealed interface ImportScreenState {
    /** Ссылку ещё не ввели. */
    data object Ask : ImportScreenState

    /** Читаем источник, шапки пока нет. */
    data object Reading : ImportScreenState

    /** Источник не прочитался; [message] — причина. */
    data class Failed(val message: String) : ImportScreenState

    /**
     * Шапка есть, идёт поиск пар или он закончен. [canSave] — когда поиск закончен и хоть что-то нашлось; [savedId] — плейлист
     * уже создан (кнопка «Открыть плейлист»); [showMissing] — блок «Не нашлись»: только когда поиск закончен.
     */
    data class Loaded(
        val head: ImportHead,
        val summary: ImportSummary,
        val running: Boolean,
        val canSave: Boolean,
        val savedId: String?,
        val showMissing: Boolean,
    ) : ImportScreenState
}

object ImportLogic {
    /** [link] — введённая ссылка (пусто — ещё не спрашивали), [progress] — состояние переноса. */
    fun state(link: String, progress: ImportProgress): ImportScreenState {
        if (link.isEmpty()) return ImportScreenState.Ask
        progress.error?.let { return ImportScreenState.Failed(it) }
        val head = progress.state.head ?: return ImportScreenState.Reading
        val summary = progress.summary
        return ImportScreenState.Loaded(
            head = head,
            summary = summary,
            running = progress.running,
            canSave = !progress.running && summary.matched > 0,
            savedId = progress.saved?.id,
            showMissing = !progress.running && summary.missing.isNotEmpty(),
        )
    }
}
