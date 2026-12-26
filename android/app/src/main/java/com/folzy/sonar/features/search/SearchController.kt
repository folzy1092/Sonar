package com.folzy.sonar.features.search

import com.folzy.sonar.core.model.SearchResults
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.providers.ServiceErrorText
import com.folzy.sonar.core.search.Autocomplete
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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
}

class SearchController(
    private val scope: CoroutineScope,
    private val backend: SearchBackend,
    private val store: SearchStore,
    status: StateFlow<MusicCore.Status>,
    private val debounceMs: Long = DEBOUNCE_MS,
    /** Не держим блокировку аккаунта над запросом. Под ней только публикация и нажатия. */
    private val withOwner: (() -> Unit) -> Unit = { it() },
) {
    private val mutable = MutableStateFlow(SearchState(history = store.history))
    val state: StateFlow<SearchState> = mutable.asStateFlow()

    private var job: Job? = null
    private var currentStatus: MusicCore.Status = status.value

    init {
        applyStatus(status.value, search = false)
        scope.launch { status.collect { applyStatus(it, search = true) } }
    }

    /** Список кандидатов подсказки: пока только история запросов (Любимых и недавнего на Android ещё нет). */
    fun suggestion(typed: String): Autocomplete.Suggestion? =
        Autocomplete.suggest(Autocomplete.candidates(emptyList(), mutable.value.history, emptyList()), typed)

    fun setQuery(text: String, immediately: Boolean = false) = withOwner {
        if (text == mutable.value.query) return@withOwner
        mutable.update { it.copy(query = text) }
        search(immediately)
    }

    /** Enter в поле: запомнить запрос и искать сразу. */
    fun submit() = withOwner {
        remember(mutable.value.query)
        search(immediately = true)
    }

    /** Принять подсказку: в поле кандидат целиком, искать сразу. */
    fun accept(suggestion: Autocomplete.Suggestion) = withOwner {
        mutable.update { it.copy(query = suggestion.full) }
        search(immediately = true)
    }

    fun setKind(kind: SearchKind) = withOwner {
        if (kind == mutable.value.kind) return@withOwner
        mutable.update { it.copy(kind = kind) }
        search(immediately = true)
    }

    /** Кнопка сервиса: следующий подключённый по кругу. */
    fun cycleService() = withOwner {
        val next = SearchSources.next(mutable.value.service, currentStatus)
        chooseService(next)
    }

    /** Открыли результат (исполнитель, альбом) или нажали на трек — запрос стоит запомнить. */
    fun openResult(shown: SearchState, action: () -> Unit) = withOwner {
        if (shown !== mutable.value || shown.body != SearchBody.Results) return@withOwner
        saveHistory(SearchHistory.remember(shown.history, shown.query))
        action()
    }

    fun remember(text: String) = withOwner {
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
        store.source = service
        if (service == mutable.value.service) return
        mutable.update { it.copy(service = service) }
        search(immediately = true)
    }

    private fun applyStatus(status: MusicCore.Status, search: Boolean) = withOwner {
        currentStatus = status
        val picked = SearchSources.pick(store.source, status)
        val was = mutable.value
        val changed = picked != was.service
        mutable.update { it.copy(available = SearchSources.available(status), service = picked) }
        if (changed && search) search(immediately = true)
    }

    private fun search(immediately: Boolean) {
        job?.cancel()
        val s = mutable.value
        val text = s.query.trim()
        if (text.isEmpty()) {
            mutable.update { it.copy(tracks = emptyList(), more = SearchResults(), loading = false, error = null) }
            return
        }
        val service = s.service
        val wantsMore = s.kind != SearchKind.Tracks
        mutable.update { it.copy(tracks = emptyList(), more = SearchResults(), loading = true, error = null) }
        job = scope.launch {
            if (!immediately) delay(debounceMs)
            var active = false
            withOwner { active = true }
            if (!active) return@launch
            try {
                val (list, rest) = coroutineScope {
                    val found = async { backend.tracks(text, service) }
                    val extra = async { if (wantsMore) moreOrNull(text, service) else null }
                    found.await() to extra.await()
                }
                ensureActive()
                withOwner {
                    mutable.update { it.copy(tracks = list.distinctBy { t -> t.ref }, more = rest.orEmpty(), loading = false, error = null) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                withOwner {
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

    private fun SearchResults?.orEmpty(): SearchResults =
        this?.copy(artists = artists.distinctBy { it.ref }, albums = albums.distinctBy { it.ref }) ?: SearchResults()

    // endregion

    companion object {
        /** Пауза после последней буквы, пока печатают. */
        const val DEBOUNCE_MS = 350L
    }
}
