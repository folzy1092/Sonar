package com.folzy.sonar.features.search

import com.folzy.sonar.core.model.SearchResults
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.providers.ServiceLink
import com.folzy.sonar.core.providers.CatalogLink
import com.folzy.sonar.core.providers.CatalogBrand
import com.folzy.sonar.features.settings.connectedServices
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

// Чистая логика экрана поиска (без Android и Compose — проверяется на JVM). Порт правил `SearchView.swift` iPhone
// (`ios/Sonar/Features/Search/SearchView.swift`): какой сервис ищет, что показать под полем, история запросов.

/** Чипы выдачи: Всё · Треки · Альбомы · Артисты (плейлистов и ссылок на Android пока нет). */
@kotlinx.serialization.Serializable
enum class SearchKind { All, Tracks, Albums, Artists }

/** Metadata-only search, deliberately outside the playable Service enum. */
enum class CatalogKind(val wire: String) { Track("track"), Album("album"), Artist("artist"), Playlist("playlist") }

/** Какой сервис ищет. Показываем и переключаем только подключённые; пока нет ни одного, ищет SoundCloud с публичным ключом. */
object SearchSources {
    /** Подключённые сервисы по порядку: SoundCloud, потом Яндекс. */
    fun available(status: MusicCore.Status): List<Service> = connectedServices(status)

    /** Нет ни одного подключённого: под полем зовём подключить, а поиск идёт через SoundCloud без входа. */
    fun needsConnect(status: MusicCore.Status): Boolean = available(status).isEmpty()

    /** Сохранённый выбор, пока он подключён; иначе первый подключённый; иначе SoundCloud. */
    fun pick(saved: Service?, status: MusicCore.Status): Service {
        val list = available(status)
        if (saved != null && saved in list) return saved
        return list.firstOrNull() ?: Service.Soundcloud
    }

    /** Следующий подключённый по кругу; с одним (или ни одним) сервисом остаётся тот же. */
    fun next(current: Service, status: MusicCore.Status): Service {
        val list = available(status)
        if (list.size < 2) return pick(current, status)
        val index = list.indexOf(current)
        return list[(index + 1) % list.size]
    }
}

/** Что показывает область под полем и чипами. */
sealed interface SearchBody {
    /** Запрос пуст: «Недавнее» или подсказка. */
    data object Idle : SearchBody

    /** Ждём первых результатов (каркас строк — после 100 мс, `SkeletonHost`). */
    data object Loading : SearchBody

    data class Failed(val message: String) : SearchBody

    data object Empty : SearchBody

    data object Results : SearchBody
}

/** Всё, из чего складывается экран; неизменяемое, каждое действие даёт новое состояние. */
data class SearchState(
    val query: String = "",
    val kind: SearchKind = SearchKind.All,
    val service: Service = Service.Soundcloud,
    val available: List<Service> = emptyList(),
    val tracks: List<Track> = emptyList(),
    val more: SearchResults = SearchResults(),
    val loading: Boolean = false,
    val error: String? = null,
    val history: List<String> = emptyList(),
    val offline: Boolean = false,
    val filters: SearchFilters = SearchFilters(),
    val saved: List<SavedSearch> = emptyList(),
    /** Временный пользовательский поиск версий. Не сохраняется между перезапусками. */
    val versionLookup: Boolean = false,
    val catalog: CatalogBrand? = null,
    val catalogKind: CatalogKind = CatalogKind.Track,
) {
    /** Сколько позиций есть в выбранной выдаче. */
    fun count(kind: SearchKind = this.kind): Int = when (kind) {
        SearchKind.All -> tracks.size + more.artists.size + more.albums.size
        SearchKind.Tracks -> tracks.size
        SearchKind.Albums -> more.albums.size
        SearchKind.Artists -> more.artists.size
    }

    val body: SearchBody
        get() = when {
            query.isBlank() -> SearchBody.Idle
            error != null -> SearchBody.Failed(error)
            count() == 0 && loading -> SearchBody.Loading
            count() == 0 -> SearchBody.Empty
            else -> SearchBody.Results
        }
}

/** Корню нужны лишь поля восстановления, не промежуточные выдачи, ошибки и анимации загрузки. */
internal fun Flow<SearchState>.restoreFields(): Flow<Pair<String, Boolean>> =
    map { (if (it.versionLookup || it.catalog != null || CatalogLink.onCatalogHost(it.query)) "" else it.query) to it.offline }.distinctUntilChanged()

/** История запросов: новые первыми, без повторов и пустых, не больше [LIMIT]; ссылки не запоминаем. */
object SearchHistory {
    const val LIMIT = 20

    internal fun scope(id: String?): String = id?.let { "account.$it" } ?: "guest"

    fun remember(history: List<String>, text: String): List<String> {
        val item = text.trim()
        if (item.isEmpty() || ServiceLink.looksLikeLink(item) || CatalogLink.onCatalogHost(item)) return history
        return (listOf(item) + history.filter { it != item }).take(LIMIT)
    }

    fun forget(history: List<String>, item: String): List<String> = history.filter { it != item }

    /** В `SharedPreferences` история лежит одной строкой через перевод строки, как `search.history` на iPhone. */
    fun encode(history: List<String>): String = history.filterNot(CatalogLink::onCatalogHost).joinToString("\n")

    fun decode(raw: String?): List<String> = raw.orEmpty().split('\n').map { it.trim() }.filter { it.isNotEmpty() && !CatalogLink.onCatalogHost(it) }
}

// Между композицией и запуском эффекта поле уже могло принять следующий символ.
// Устаревший кадр не должен перезаписывать новый ввод или сбрасывать курсор.
internal fun applySearchQuery(field: String, composed: String, current: String): Boolean =
    composed == current && field != composed
