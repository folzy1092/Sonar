package com.folzy.sonar.features.search

import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.SearchResults
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.providers.CatalogBrand
import com.folzy.sonar.core.providers.ServiceErrorText
import com.folzy.sonar.core.providers.ServiceAccount
import com.folzy.sonar.core.search.Autocomplete
import com.folzy.sonar.core.search.SearchMatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

// Контроллер поиска — порт `search(immediately:)` из `SearchView.swift`: набор текста ждёт 350 мс, Enter, подсказка,
// чип и смена сервиса ищут сразу; новый запрос отменяет прошлый. Живёт выше экрана (RootScreen), чтобы результаты
// переживали переход на страницу исполнителя и смену вкладки.

/** Откуда берём результаты — `MusicCore` в приложении, подмена в тестах. */
interface SearchBackend {
    suspend fun tracks(query: String, service: Service): List<Track>

    suspend fun more(query: String, service: Service): SearchResults
}

class MusicSearchBackend(private val music: MusicCore) : SearchBackend {
    override suspend fun tracks(query: String, service: Service): List<Track> = music.search(query, service)

    override suspend fun more(query: String, service: Service): SearchResults = music.searchMore(query, service)
}

/** Что переживает перезапуск: история запросов и выбранный сервис. */
interface SearchStore {
    var history: List<String>
    var source: Service?
    var saved: List<SavedSearch>
}

class SearchController(
    private val scope: CoroutineScope,
    private val backend: SearchBackend,
    private val store: SearchStore,
    private val status: StateFlow<MusicCore.Status>,
    private val debounceMs: Long = DEBOUNCE_MS,
    private val offline: StateFlow<Boolean> = MutableStateFlow(false),
    private val local: suspend (String) -> List<Track> = { emptyList() },
    /** Не держим блокировку аккаунта над запросом. Под ней только публикация и нажатия. */
    private val withOwner: (() -> Unit) -> Unit = { it() },
) {
    private val mutable = MutableStateFlow(
        SearchState(history = store.history, saved = store.saved, offline = offline.value, kind = if (offline.value) SearchKind.Tracks else SearchKind.All),
    )
    val state: StateFlow<SearchState> = mutable.asStateFlow()

    internal var position = SearchPosition()
        private set

    internal fun savePosition(shown: SearchState, value: SearchPosition) = withOwner {
        if (shown.viewKey() == mutable.value.viewKey() && shown.versionLookup == mutable.value.versionLookup && shown.catalog == mutable.value.catalog && shown.catalogKind == mutable.value.catalogKind && value.index >= 0 && value.offset >= 0) position = value
    }

    internal fun current(shown: SearchState): Boolean {
        var result = false
        withOwner { result = shown === mutable.value && shown.offline == offline.value && hasVersionService(shown) }
        return result
    }

    /** Catalog rows outlive harmless status refreshes, never a changed query/source/kind or owner. */
    internal fun currentCatalog(shown: SearchState): Boolean {
        var result = false
        withOwner {
            val now = mutable.value
            result = shown.query == now.query && shown.catalog == now.catalog &&
                shown.catalogKind == now.catalogKind && shown.versionLookup == now.versionLookup &&
                !now.offline && !offline.value && !now.versionLookup
        }
        return result
    }

    fun applyFilters(shown: SearchState, filters: SearchFilters, service: Service, save: Boolean) = withOwner {
        if (mutable.value.catalog != null || shown.viewKey() != mutable.value.viewKey() || shown.versionLookup != mutable.value.versionLookup || shown.offline != offline.value || !filters.valid) return@withOwner
        val now = mutable.value
        val kind = if (filters.active) SearchKind.Tracks else now.kind
        val request = SavedSearch(now.query.trim(), service, kind, now.offline, filters)
        if (now.versionLookup && service !in SearchSources.available(status.value)) return@withOwner
        if (!now.offline && service != now.service && service !in now.available) return@withOwner
        if (save && (!request.valid || now.versionLookup && !TrackVersionLookup.isText(now.query))) return@withOwner
        val saved = if (save) (listOf(request) + now.saved).distinct() else now.saved
        if (save) store.saved = saved
        if (!now.offline && !now.versionLookup) store.source = service
        if (filters != now.filters) position = SearchPosition()
        mutable.update { it.copy(filters = filters, service = service, kind = kind, saved = saved) }
        if (now.service != service || now.kind != kind && now.kind != SearchKind.All) search(immediately = true)
    }

    fun restore(request: SavedSearch) = withOwner {
        val now = mutable.value
        if (request !in now.saved || now.offline != offline.value || !request.available(now)) return@withOwner
        if (!now.offline) store.source = request.service
        mutable.update { it.copy(query = request.query, kind = request.kind, filters = request.filters, versionLookup = false, catalog = null,
            service = if (now.offline) now.service else request.service) }
        search(immediately = true)
    }

    fun remove(request: SavedSearch) = withOwner {
        val saved = mutable.value.saved
        if (request !in saved) return@withOwner
        val next = saved - request
        store.saved = next
        mutable.update { it.copy(saved = next) }
    }

    private var job: Job? = null
    private var revision = 0L
    private var currentStatus: MusicCore.Status = status.value
    private data class VersionConnection(val account: ServiceAccount, val yandexSession: Long?)
    private var versionAccount: VersionConnection? = null

    init {
        applyStatus(status.value, search = false)
        scope.launch { status.collect { applyStatus(it, search = true) } }
        scope.launch { offline.collect { applyMode(it) } }
    }

    /** Кандидаты только из истории текущего профиля. Замена — по явному нажатию. */
    fun suggestion(typed: String): Autocomplete.Suggestion? {
        var history: List<String>? = null
        var versions = false
        withOwner {
            val now = mutable.value
            if (!offline.value && !now.offline && (!now.versionLookup || TrackVersionLookup.isText(typed))) {
                versions = now.versionLookup
                history = now.history
            }
        }
        return Autocomplete.suggest(Autocomplete.candidates(emptyList(), history ?: return null, emptyList()), typed)
            ?.takeIf { !versions || TrackVersionLookup.isText(it.full) }
    }

    /** Меню трека открывает поиск, но не запускает музыку и не заменяет запись. */
    fun findVersions(track: Track): Boolean {
        val query = TrackVersionLookup.query(track) ?: return false
        var started = false
        withOwner {
            val now = mutable.value
            val available = SearchSources.available(status.value)
            if (offline.value || now.offline || available.isEmpty() && track.service != Service.Yandex) return@withOwner
            // Яндекс-версия ищется сначала в Яндексе даже без входа: другие сервисы выбирает сам слушатель.
            val preferred = track.service?.takeIf { it == Service.Yandex || it in available }
                ?: now.service.takeIf(available::contains) ?: available.first()
            mutable.update { it.copy(query = query, kind = SearchKind.Tracks, filters = SearchFilters(),
                versionLookup = true, catalog = null, available = available, service = preferred) }
            search(immediately = true)
            started = true
        }
        return started
    }

    fun setQuery(text: String, immediately: Boolean = false) = withOwner {
        val now = mutable.value
        val versions = now.versionLookup && text.isNotBlank() && (!immediately || !TrackVersionLookup.isText(text))
        if (offline.value != now.offline || text == now.query && versions == now.versionLookup) return@withOwner
        mutable.update { it.copy(query = text, versionLookup = versions,
            service = if (now.versionLookup && !versions) SearchSources.pick(store.source, status.value) else it.service) }
        search(immediately)
    }

    /** Enter в поле: запомнить запрос и искать сразу. */
    fun submit() = withOwner {
        if (offline.value != mutable.value.offline) return@withOwner
        val now = mutable.value
        if (!now.versionLookup || TrackVersionLookup.isText(now.query)) remember(now.query)
        search(immediately = true)
    }

    /** Принять подсказку: в поле кандидат целиком, искать сразу. */
    fun accept(chip: Autocomplete.Suggestion) = withOwner {
        if (chip != suggestion(mutable.value.query)) return@withOwner
        mutable.update { it.copy(query = chip.full) }
        search(immediately = true)
    }

    fun setKind(kind: SearchKind) = withOwner {
        if (offline.value || mutable.value.offline || kind == mutable.value.kind) return@withOwner
        mutable.update { it.copy(kind = kind) }
        search(immediately = true)
    }

    /** Catalogs are explicit metadata sources, never playable Service IDs. */
    fun selectCatalog(brand: CatalogBrand) = withOwner {
        val now = mutable.value
        if (offline.value || now.offline || now.versionLookup || brand == CatalogBrand.VK || now.catalog == brand) return@withOwner
        mutable.update { it.copy(catalog = brand, catalogKind = CatalogKind.Track, filters = SearchFilters()) }
        search(immediately = true)
    }

    fun setCatalogKind(kind: CatalogKind) = withOwner {
        val now = mutable.value
        if (offline.value || now.offline || now.catalog == null || kind == now.catalogKind ||
            (now.catalog == CatalogBrand.Apple && kind == CatalogKind.Playlist)) return@withOwner
        position = SearchPosition()
        mutable.update { it.copy(catalogKind = kind) }
    }

    fun selectService(service: Service) = withOwner {
        val now = mutable.value
        if (offline.value || now.offline || service !in now.available && service != now.service) return@withOwner
        val wasCatalog = now.catalog != null
        if (wasCatalog) mutable.update { it.copy(catalog = null, kind = SearchKind.All, filters = SearchFilters()) }
        if (service != now.service) chooseService(service)
        else if (wasCatalog) search(immediately = true)
    }

    /** Кнопка сервиса: следующий подключённый по кругу. */
    fun cycleService() = withOwner {
        if (offline.value || mutable.value.offline || mutable.value.catalog != null) return@withOwner
        val now = mutable.value
        val latest = if (now.versionLookup) status.value else currentStatus
        if (now.versionLookup && SearchSources.available(latest).isEmpty()) return@withOwner
        val next = SearchSources.next(now.service, latest)
        chooseService(next)
    }

    /** Открыли результат (исполнитель, альбом) или нажали на трек — запрос стоит запомнить. */
    fun openResult(shown: SearchState, action: () -> Unit) = commitResult(shown, { true }, action)

    /** Выбранная версия должна ещё быть доступной; обычный поиск сохраняет прежнюю логику. */
    fun openTrackResult(shown: SearchState, tracks: List<Track>, index: Int, removed: (String) -> Boolean, action: () -> Unit) =
        commitResult(shown, {
            !shown.versionLookup || tracks.getOrNull(index)?.let { it.available && it in shown.tracks && !removed(it.ref) } == true
        }, action)

    private fun commitResult(shown: SearchState, accept: () -> Boolean, action: () -> Unit) = withOwner {
        if (shown.offline != offline.value || shown !== mutable.value || shown.body != SearchBody.Results || !hasVersionService(shown) || !accept()) return@withOwner
        saveHistory(SearchHistory.remember(shown.history, shown.query))
        action()
    }

    fun remember(text: String) = withOwner {
        if (mutable.value.versionLookup && !TrackVersionLookup.isText(text)) return@withOwner
        val list = SearchHistory.remember(mutable.value.history, text)
        saveHistory(list)
    }

    fun forget(item: String) = withOwner { saveHistory(SearchHistory.forget(mutable.value.history, item)) }

    fun clearHistory() = withOwner { saveHistory(emptyList()) }

    // region Внутри

    private fun saveHistory(list: List<String>) {
        if (list == mutable.value.history) return
        store.history = list
        mutable.update { it.copy(history = list) }
    }

    private fun chooseService(service: Service) {
        if (!mutable.value.versionLookup) store.source = service
        if (service == mutable.value.service) return
        mutable.update { it.copy(service = service) }
        search(immediately = true)
    }

    private fun MusicCore.Status.connection(service: Service): VersionConnection? = when (service) {
        Service.Soundcloud -> soundCloud?.let { VersionConnection(it, null) }
        Service.Yandex -> yandex?.let { VersionConnection(it, yandexSession) }
        Service.Youtube -> youtube?.let { VersionConnection(it, null) }
    }

    private fun hasVersionService(shown: SearchState): Boolean = !shown.versionLookup ||
        (!offline.value && status.value.connection(shown.service)?.let { it == versionAccount } == true)

    private fun applyStatus(status: MusicCore.Status, search: Boolean) = withOwner {
        currentStatus = status
        val was = mutable.value
        val available = SearchSources.available(status)
        val picked = if (was.versionLookup) was.service else SearchSources.pick(store.source, status)
        val changed = picked != was.service || was.versionLookup &&
            (available != was.available || versionAccount != status.connection(picked))
        mutable.update { it.copy(available = available, service = picked) }
        if (changed && search && !was.offline && !offline.value) search(immediately = true)
    }

    private fun applyMode(localOnly: Boolean) = withOwner {
        if (mutable.value.offline == localOnly || offline.value != localOnly) return@withOwner
        // По возвращении в сеть поисковая строка, введённая локально, не уходит сервису.
        mutable.update {
            it.copy(
                filters = SearchFilters(), offline = localOnly, query = if (localOnly && !it.versionLookup) it.query else "",
                versionLookup = false, catalog = null,
                service = if (it.versionLookup) SearchSources.pick(store.source, status.value) else it.service,
                kind = if (localOnly) SearchKind.Tracks else SearchKind.All,
                tracks = emptyList(), more = SearchResults(), error = null, loading = false,
            )
        }
        search(immediately = true)
    }

    private fun search(immediately: Boolean) {
        position = SearchPosition()
        val request = ++revision
        job?.cancel()
        val s = mutable.value
        versionAccount = if (s.versionLookup) status.value.connection(s.service) else null
        val requestAccount = versionAccount
        val text = s.query.trim()
        if (s.catalog != null || text.isEmpty()) {
            mutable.update { it.copy(tracks = emptyList(), more = SearchResults(), loading = false, error = null) }
            return
        }
        if (s.versionLookup && (!hasVersionService(s) || !TrackVersionLookup.isText(text))) {
            val reason = if (!hasVersionService(s)) t("Подключи сервис") else t("Введи название и исполнителя")
            mutable.update { it.copy(tracks = emptyList(), more = SearchResults(), loading = false, error = reason) }
            return
        }
        if (com.folzy.sonar.core.providers.CatalogLink.onCatalogHost(text)) {
            mutable.update { it.copy(tracks = emptyList(), more = SearchResults(), loading = false, error = null) }
            return
        }
        val service = s.service
        val wantsMore = s.kind != SearchKind.Tracks
        mutable.update { it.copy(tracks = emptyList(), more = SearchResults(), loading = true, error = null) }
        job = scope.launch {
            if (!immediately) delay(debounceMs) else yield()
            fun current() = revision == request && s.offline == offline.value && hasVersionService(s) &&
                (!s.versionLookup || status.value.connection(s.service) == requestAccount)
            var active = false
            withOwner { active = current() }
            if (!active) return@launch
            try {
                val (list, rest) = if (s.offline) {
                    local(text) to SearchResults()
                } else coroutineScope {
                    // Запускаем после проверки владельца в этом же обороте главного потока.
                    val found = async(start = CoroutineStart.UNDISPATCHED) { backend.tracks(text, service) }
                    val extra = async(start = CoroutineStart.UNDISPATCHED) { if (wantsMore) moreOrNull(text, service) else null }
                    val rows = found.await()
                    ensureActive()
                    val match = SearchMatch(text)
                    match.tracks(rows, local = false) to extra.await().ordered(match)
                }
                ensureActive()
                withOwner {
                    if (!current()) return@withOwner
                    mutable.update { it.copy(tracks = list, more = rest, loading = false, error = null) }
                }
            } catch (cancelled: CancellationException) {
                // Сам источник может остановить активную операцию без смены текста.
                if (isActive) withOwner {
                    if (current()) mutable.update { it.copy(loading = false) }
                }
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                withOwner {
                    if (!current()) return@withOwner
                    val message = ServiceErrorText.text(error, service, ServiceErrorText.Subject.List)
                    mutable.update { it.copy(tracks = emptyList(), more = SearchResults(), loading = false, error = message) }
                }
            }
        }
    }

    /** Артисты и альбомы — дополнение к трекам: не открылись — выдача просто без них. Отмену не глотаем. */
    private suspend fun moreOrNull(text: String, service: Service): SearchResults? = try {
        backend.more(text, service)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private fun SearchResults?.ordered(match: SearchMatch): SearchResults = this?.copy(
        artists = match.order(artists) { listOf(it.name) }.distinctBy { it.ref },
        albums = match.order(albums) { listOf(it.title, it.artist) }.distinctBy { it.ref },
        playlists = match.order(playlists) { listOf(it.title, it.owner) }.distinctBy { it.ref },
    ) ?: SearchResults()

    // endregion

    companion object {
        /** Пауза после последней буквы, пока печатают. */
        const val DEBOUNCE_MS = 350L
    }
}
