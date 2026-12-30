package com.folzy.sonar.features.library

import com.folzy.sonar.core.importer.ImportBackend
import com.folzy.sonar.core.importer.ImportCheckpoint
import com.folzy.sonar.core.importer.ImportProgress
import com.folzy.sonar.core.importer.ImportState
import com.folzy.sonar.core.importer.PlaylistImporter
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServicePlaylist
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.providers.PlaylistContents
import com.folzy.sonar.core.providers.ServiceErrorText
import com.folzy.sonar.core.providers.ServicePlaylistSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

// Модели плейлистов сервисов: список в Медиатеке (живёт в корне, пока открыто приложение — `reloadPlaylists` iPhone),
// страница плейлиста сервиса (пока запись в стеке), один черновик переноса на сеанс аккаунта.

/** Плейлисты подключённых сервисов: при первом показе, смене аккаунта, повторе после ошибки и раз в 5 минут. */
class ServicePlaylistsModel(
    private val scope: CoroutineScope,
    private val load: suspend () -> ServicePlaylistSnapshot,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class State(
        val playlists: List<ServicePlaylist> = emptyList(),
        val loading: Boolean = false,
        /** Хоть одна загрузка текущих аккаунтов уже закончилась. */
        val loadedOnce: Boolean = false,
        val providerErrors: Map<ServiceID, String> = emptyMap(),
        val error: String? = null,
        val key: String? = null,
    ) {
        val failed: Boolean get() = error != null || providerErrors.isNotEmpty()
        fun forKey(current: String): State = if (key == current) this else State()
    }

    private val mutable = MutableStateFlow(State())
    val state: StateFlow<State> = mutable.asStateFlow()
    private var loadedAt = 0L
    private var job: Job? = null

    /**
     * Прочитать список, если пора ([LibraryServices.shouldReload]); [force] — потянули вниз. Идущая загрузка не мешает:
     * сменился аккаунт ([key]) — она отменяется и список читается заново, чужой список не показывается.
     */
    fun reload(key: String, force: Boolean = false) {
        val previous = mutable.value.forKey(key)
        if (previous.loading) return
        if (!LibraryServices.shouldReload(force || previous.failed, key, mutable.value.key, clock(), loadedAt, loading = false)) return
        job?.cancel()
        mutable.value = previous.copy(loading = true, error = null, providerErrors = emptyMap(), key = key)
        job = scope.launch {
            try {
                val snapshot = load()
                ensureActive() // отменённая загрузка прежнего аккаунта не должна записать свой список
                loadedAt = clock()
                val fetchedRefs = snapshot.playlists.mapTo(HashSet()) { it.ref }
                val retained = previous.playlists.filter {
                    ServiceRegistry.serviceOf(it.ref) in snapshot.failures && it.ref !in fetchedRefs
                }
                mutable.value = State(
                    playlists = snapshot.playlists + retained,
                    loadedOnce = true,
                    providerErrors = snapshot.failures,
                    key = key,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                mutable.value = previous.copy(
                    loadedOnce = true,
                    loading = false,
                    error = ServiceErrorText.text(error, subject = ServiceErrorText.Subject.List),
                    key = key,
                )
            }
        }
    }
}

/** Страница плейлиста сервиса: треки читаются один раз на открытый экран. */
class ServicePlaylistModel(scope: CoroutineScope, backend: ImportBackend, ref: String, val ownerGeneration: Long) {
    val page = PageLoader<PlaylistContents>(scope, { ServiceErrorText.text(it, Service.fromRef(ref), ServiceErrorText.Subject.List) }) {
        backend.playlist(ref)
    }

    fun retry() = page.retry()

    fun cancel() = page.cancel()
}

/** Экран переноса по ссылке: сам перенос и введённая ссылка (пусто — ещё не спросили). */
class ImportSession(
    backend: ImportBackend,
    scope: CoroutineScope,
    private val checkpoint: ImportCheckpoint? = null,
    ownerCurrent: () -> Boolean = { true },
) {
    @Volatile private var retired = false
    val isCurrent: () -> Boolean = { !retired && ownerCurrent() }
    val importer = PlaylistImporter(backend, scope, isCurrent = isCurrent)
    private val linkFlow = MutableStateFlow("")
    val link: StateFlow<String> = linkFlow.asStateFlow()
    val input = MutableStateFlow("")
    val name = MutableStateFlow("")
    internal class XmlChoice(val entries: List<com.folzy.sonar.core.importer.ImportSource>) {
        val result = kotlinx.coroutines.CompletableDeferred<com.folzy.sonar.core.importer.ImportSource>()
    }
    private val pendingXml = MutableStateFlow<XmlChoice?>(null)
    internal val xmlChoice = pendingXml.asStateFlow()

    internal suspend fun chooseXml(entries: List<com.folzy.sonar.core.importer.ImportSource>): com.folzy.sonar.core.importer.ImportSource {
        if (!isCurrent()) throw kotlinx.coroutines.CancellationException("Import superseded")
        entries.singleOrNull()?.let { return it }
        val choice = XmlChoice(entries)
        pendingXml.value = choice
        return try { choice.result.await() } finally { pendingXml.compareAndSet(choice, null) }
    }

    internal fun chooseXml(choice: XmlChoice, index: Int) {
        if (isCurrent() && pendingXml.value === choice && !com.folzy.sonar.core.net.OfflineFlag.isOn)
            choice.entries.getOrNull(index)?.let { choice.result.complete(it) }
    }

    private var fileRevision: Int? = null
    private var pendingReport: Pair<Int, ImportState>? = null
    private val draft = MutableStateFlow<ImportState?>(null)
    internal val recoverable = draft.asStateFlow()
    private val saveDraft = checkpoint?.let { store ->
        scope.launch {
            val snapshot = store.load()
            if (isCurrent() && importer.revision == 0 && link.value.isEmpty()) draft.value = snapshot
            importer.progress.collect { if (isCurrent()) store.record(it) }
        }
    }

    internal fun recover(snapshot: ImportState) {
        if (!isCurrent() || draft.value !== snapshot || link.value.isNotEmpty()) return
        val head = snapshot.head ?: return
        draft.value = null
        linkFlow.value = head.source
        importer.recover(snapshot)
    }

    /** Запоминаем состояние, для которого открыли системный диалог, без копирования треков в Bundle. */
    internal fun requestReport(): Boolean {
        val progress = importer.progress.value
        if (!isCurrent() || progress.running || progress.state.head == null) return false
        pendingReport = importer.revision to progress.state
        return true
    }

    internal fun takeReport(): ImportState? {
        val requested = pendingReport
        pendingReport = null
        val progress = importer.progress.value
        return requested?.second?.takeIf {
            isCurrent() && !progress.running && requested.first == importer.revision && it === progress.state
        }
    }

    /** A system picker result may arrive after changing profiles or starting another import. */
    internal fun requestFile(): Boolean {
        if (!isCurrent() || importer.progress.value.running) return false
        fileRevision = importer.revision
        return true
    }

    internal fun pickedFile(read: (suspend () -> com.folzy.sonar.core.importer.ImportSource)?) {
        val revision = fileRevision
        fileRevision = null
        if (read == null || revision != importer.revision || !isCurrent()) return
        checkpoint?.clear()
        draft.value = null
        pendingReport = null
        name.value = ""
        linkFlow.value = com.folzy.sonar.core.importer.ApplePlaylistFile.MARKER
        importer.startFile(read)
    }

    fun start(raw: String) {
        val next = raw.trim()
        if (!isCurrent() || next.isEmpty()) return
        val progress = importer.progress.value
        if (next == link.value && progress.error == null && (progress.running || (progress.state.head != null && progress.saved == null))) return
        if (next != link.value) name.value = ""
        pendingReport = null
        draft.value = null
        checkpoint?.clear()
        linkFlow.value = next
        importer.start(next)
    }

    /** Кнопка из прошлого показа не должна останавливать новый поиск по той же ссылке. */
    fun cancel(expectedRun: Int? = importer.progress.value.activeRun) {
        if (!isCurrent() || expectedRun == null || importer.progress.value.activeRun != expectedRun) return
        importer.cancel(expectedRun)
        if (importer.progress.value == ImportProgress()) linkFlow.value = ""
    }

    fun retire() {
        retired = true
        saveDraft?.cancel()
        reset()
    }

    fun reset() {
        if (isCurrent()) checkpoint?.clear()
        draft.value = null
        pendingReport = null
        importer.reset()
        linkFlow.value = ""
        input.value = ""
        fileRevision = null
        name.value = ""
    }
}

/** Страницы сервиса живут в стеке; черновик импорта переживает Back, но не смену сеанса аккаунта. */
class ServiceListsCache(
    private val scope: CoroutineScope,
    private val backend: ImportBackend,
    private val currentOwner: () -> Long = { 0L },
    private val checkpoint: ImportCheckpoint? = null,
    mine: suspend () -> ServicePlaylistSnapshot,
) {
    val playlists = ServicePlaylistsModel(scope, mine)
    private val pages = HashMap<Int, ServicePlaylistModel>()
    private var draft: ImportSession? = null
    private var draftOwner: Long? = null
    private var lastImportEntry: Int? = null

    fun page(id: Int, ref: String, owner: Long = currentOwner()): ServicePlaylistModel {
        val previous = pages[id]
        if (previous?.ownerGeneration == owner) return previous
        previous?.cancel()
        return ServicePlaylistModel(scope, backend, ref, owner).also { pages[id] = it }
    }

    /** One bounded draft per account generation. Service playlist pages keep their independent stack lifetime. */
    fun import(id: Int): ImportSession {
        val owner = currentOwner()
        if (draftOwner != owner) {
            draft?.retire()
            draftOwner = owner
            draft = ImportSession(backend, scope, checkpoint) { currentOwner() == owner }
        }
        val session = checkNotNull(draft)
        val progress = session.importer.progress.value
        if (id != lastImportEntry && (progress.saved != null || progress.error != null)) session.reset()
        lastImportEntry = id
        return session
    }

    fun releaseOwner(owner: Long) {
        pages.filterValues { it.ownerGeneration == owner }.keys.forEach { pages.remove(it)?.cancel() }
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
