package com.folzy.sonar.features.library

import com.folzy.sonar.core.importer.ImportBackend
import com.folzy.sonar.core.importer.ImportProgress
import com.folzy.sonar.core.importer.PlaylistImporter
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.ServicePlaylist
import com.folzy.sonar.core.providers.PlaylistContents
import com.folzy.sonar.core.providers.ServiceErrorText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

// Модели плейлистов сервисов: список в Медиатеке (живёт в корне, пока открыто приложение — `reloadPlaylists` iPhone),
// страница плейлиста сервиса и экран переноса (живут, пока запись в стеке навигации, как `PageCache`).

/** Список «плейлисты подключённых сервисов» для блока Медиатеки: читается при первом показе, смене аккаунта и раз в 5 минут. */
class ServicePlaylistsModel(
    private val scope: CoroutineScope,
    private val load: suspend () -> List<ServicePlaylist>,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class State(
        val playlists: List<ServicePlaylist> = emptyList(),
        val loading: Boolean = false,
        /** Хоть одна загрузка уже закончилась (успехом или нет): до этого блок показывает заглушки. */
        val loadedOnce: Boolean = false,
    )

    private val mutable = MutableStateFlow(State())
    val state: StateFlow<State> = mutable.asStateFlow()
    private var loadedFor: String? = null
    private var loadedAt = 0L
    private var job: Job? = null

    /**
     * Прочитать список, если пора ([LibraryServices.shouldReload]); [force] — потянули вниз. Идущая загрузка не мешает:
     * сменился аккаунт ([key]) — она отменяется и список читается заново, чужой список не показывается.
     */
    fun reload(key: String, force: Boolean = false) {
        if (mutable.value.loading && key == loadedFor) return
        if (!LibraryServices.shouldReload(force, key, loadedFor, clock(), loadedAt, loading = false)) return
        job?.cancel()
        loadedFor = key
        mutable.update { it.copy(loading = true) }
        job = scope.launch {
            try {
                val list = load()
                ensureActive() // отменённая загрузка прежнего аккаунта не должна записать свой список
                loadedAt = clock()
                mutable.value = State(list, loading = false, loadedOnce = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // сбой целиком: прежний список остаётся, а следующий показ экрана пробует снова
                loadedFor = null
                mutable.update { it.copy(loading = false, loadedOnce = true) }
            }
        }
    }
}

/** Страница плейлиста сервиса: треки читаются один раз на открытый экран. */
class ServicePlaylistModel(scope: CoroutineScope, backend: ImportBackend, ref: String) {
    val page = PageLoader<PlaylistContents>(scope, { ServiceErrorText.text(it, Service.fromRef(ref), ServiceErrorText.Subject.List) }) {
        backend.playlist(ref)
    }

    fun retry() = page.retry()

    fun cancel() = page.cancel()
}

/** Экран переноса по ссылке: сам перенос и введённая ссылка (пусто — ещё не спросили). */
class ImportSession(backend: ImportBackend, scope: CoroutineScope) {
    val importer = PlaylistImporter(backend, scope)
    private val linkFlow = MutableStateFlow("")
    val link: StateFlow<String> = linkFlow.asStateFlow()

    /** Начать перенос [raw]; прежний останавливается. */
    fun start(raw: String) {
        linkFlow.value = raw.trim()
        importer.start(linkFlow.value)
    }

    /** «Остановить» или закрытие экрана: остальные треки не ищутся. Остановили до шапки — снова спрашиваем ссылку. */
    fun cancel() {
        importer.cancel()
        if (importer.progress.value == ImportProgress()) linkFlow.value = ""
    }
}

/** Модели открытых экранов по id записи стека; закрытые отменяются через [retain]. */
class ServiceListsCache(
    private val scope: CoroutineScope,
    private val backend: ImportBackend,
    mine: suspend () -> List<ServicePlaylist>,
) {
    val playlists = ServicePlaylistsModel(scope, mine)
    private val pages = HashMap<Int, ServicePlaylistModel>()
    private val imports = HashMap<Int, ImportSession>()

    fun page(id: Int, ref: String): ServicePlaylistModel = pages.getOrPut(id) { ServicePlaylistModel(scope, backend, ref) }

    fun import(id: Int): ImportSession = imports.getOrPut(id) { ImportSession(backend, scope) }

    /** Оставить только модели записей [live]; остальные перестают грузиться. */
    fun retain(live: Set<Int>) {
        pages.keys.filter { it !in live }.forEach { pages.remove(it)?.cancel() }
        imports.keys.filter { it !in live }.forEach { imports.remove(it)?.cancel() }
    }
}
