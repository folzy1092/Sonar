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
// страница плейлиста сервиса (пока запись в стеке), один черновик переноса на сеанс аккаунта.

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
class ImportSession(backend: ImportBackend, scope: CoroutineScope, ownerCurrent: () -> Boolean = { true }) {
    @Volatile private var retired = false
    val isCurrent: () -> Boolean = { !retired && ownerCurrent() }
    val importer = PlaylistImporter(backend, scope, isCurrent = isCurrent)
    private val linkFlow = MutableStateFlow("")
    val link: StateFlow<String> = linkFlow.asStateFlow()
    val input = MutableStateFlow("")
    val name = MutableStateFlow("")

    fun start(raw: String) {
        val next = raw.trim()
        if (!isCurrent() || next.isEmpty()) return
        val progress = importer.progress.value
        if (next == link.value && progress.error == null && (progress.running || (progress.state.head != null && progress.saved == null))) return
        if (next != link.value) name.value = ""
        linkFlow.value = next
        importer.start(next)
    }

    /** Explicit stop retains matches. Simply leaving the screen is not a stop. */
    fun cancel() {
        importer.cancel()
        if (importer.progress.value == ImportProgress()) linkFlow.value = ""
    }

    fun retire() {
        retired = true
        reset()
    }

    fun reset() {
        importer.reset()
        linkFlow.value = ""
        input.value = ""
        name.value = ""
    }
}

/** Страницы сервиса живут в стеке; черновик импорта переживает Back, но не смену сеанса аккаунта. */
class ServiceListsCache(
    private val scope: CoroutineScope,
    private val backend: ImportBackend,
    private val currentOwner: () -> Long = { 0L },
    mine: suspend () -> List<ServicePlaylist>,
) {
    val playlists = ServicePlaylistsModel(scope, mine)
    private val pages = HashMap<Int, ServicePlaylistModel>()
    private var draft: ImportSession? = null
    private var draftOwner: Long? = null
    private var lastImportEntry: Int? = null

    fun page(id: Int, ref: String): ServicePlaylistModel = pages.getOrPut(id) { ServicePlaylistModel(scope, backend, ref) }

    /** One bounded draft per account generation. Service playlist pages keep their independent stack lifetime. */
    fun import(id: Int): ImportSession {
        val owner = currentOwner()
        if (draftOwner != owner) {
            draft?.retire()
            draftOwner = owner
            draft = ImportSession(backend, scope) { currentOwner() == owner }
        }
        val session = checkNotNull(draft)
        val progress = session.importer.progress.value
        if (id != lastImportEntry && (progress.saved != null || progress.error != null)) session.reset()
        lastImportEntry = id
        return session
    }

    fun releaseOwner(owner: Long) {
        if (owner != draftOwner) return
        draft?.retire()
        draft = null
        draftOwner = null
        lastImportEntry = null
    }

    /** Оставить только модели записей [live]; остальные перестают грузиться. */
    fun retain(live: Set<Int>) {
        pages.keys.filter { it !in live }.forEach { pages.remove(it)?.cancel() }
    }
}
