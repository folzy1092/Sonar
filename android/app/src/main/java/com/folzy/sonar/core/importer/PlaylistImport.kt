package com.folzy.sonar.core.importer

import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.RefKind
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServicePlaylist
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.CatalogBrand
import com.folzy.sonar.core.providers.CatalogLink
import com.folzy.sonar.core.providers.AlbumPage
import com.folzy.sonar.core.providers.Journal
import com.folzy.sonar.core.providers.LinkItem
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.providers.PlaylistContents
import com.folzy.sonar.core.providers.ServiceErrorText
import com.folzy.sonar.core.providers.ServiceLink
import com.folzy.sonar.core.providers.canSearch
import com.folzy.sonar.core.providers.playlist
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.core.storage.PlaylistCopySize
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

// Перенос плейлиста или альбома в свой плейлист — зеркало iOS `Core/Import/PlaylistImport.swift`; на ПК —
// `services/import.rs` (чтение источника, шаги сверки, отмена) и `lib/import.ts` (сводка «Нашлось N из M», треки нового
// плейлиста, запрос «Искать вручную»). **Правила менять во всех местах: iOS, Windows, Android.** Сверка пары одного трека —
// `PlaylistImportMatcher.kt`. Плейлисты сервисов (`myPlaylists`, `playlist(ref)`) — `core/providers/MusicCorePlaylists.kt`.
//
// Прогресс — `Flow<ImportEvent>` (`events`) или `StateFlow<ImportProgress>` у `PlaylistImporter` для экрана: сначала шапка и
// треки источника, потом шаг на каждый трек (в любом порядке, по `PARALLEL` сразу), в конце `Finished`. Остановка — отмена
// сборщика потока (у `PlaylistImporter` — `cancel()`).
//
// Повторный перенос того же источника — как на iPhone: всегда новый плейлист (`store.create` с `sourceRef`), в старый
// ничего не дописывается. Плитка «Перенести» в списке сервиса для уже перенесённого плейлиста скрыта (✓ «Уже в Sonar»).
// Apple Music supplies matching metadata only; the import never creates a playback account.

/** Откуда переносим: шапка экрана (`ImportHead` в `services/import.rs`). */
@Serializable
data class ImportHead(
    val service: ServiceID?,
    val album: Boolean,
    val title: String,
    val owner: String,
    val coverUrl: String?,
    /** Сколько треков в источнике. */
    val total: Int,
    /** ref плейлиста или альбома сервиса — `sourceRef` нового плейлиста. */
    val source: String,
    val catalog: CatalogBrand? = null,
    val complete: Boolean = true,
)

/** Прочитанный источник: шапка и треки по порядку. */
data class ImportSource(val head: ImportHead, val tracks: List<Track>)

/** Что вышло с треком (`StepStatus`). */
enum class ImportStatus {
    /** Трек сервиса, который сам играет в Sonar, — без поиска. */
    Kept,

    /** Нашлась пара в другом сервисе. */
    Found,

    /** Пары нет ни в одном подключённом сервисе. */
    Missing,
}

/** Шаг сверки: трек [index] источника и что с ним. [track] — что попадёт в плейлист: сам трек (`Kept`) или пара (`Found`). */
@Serializable
data class ImportStep(val index: Int, val status: ImportStatus, val track: Track?)

/** События потока прогресса (`import:progress` на ПК). */
sealed interface ImportEvent {
    data class Head(
        val head: ImportHead,
        val tracks: List<Track>,
        val restored: ImportState? = null,
        val sourceChanged: Boolean = false,
    ) : ImportEvent

    data class Step(val step: ImportStep) : ImportEvent

    /** Источник не прочитался; текст уже на языке интерфейса (`ServiceErrorText`). */
    data class Failed(val message: String) : ImportEvent

    /** Все треки сверены. */
    data object Finished : ImportEvent
}

/** Состояние экрана: шапка, треки источника и шаги (`null` — трек ещё ищется). Меняется только копией. */
@Serializable
data class ImportState(
    val head: ImportHead? = null,
    val tracks: List<Track> = emptyList(),
    val steps: List<ImportStep?> = emptyList(),
    /** Отдельно от оценки автомата, по вхождению в источнике до склейки повторов. */
    val choices: Map<Int, Track> = emptyMap(),
) {
    fun selectedStep(index: Int): ImportStep? =
        choices[index]?.let { ImportStep(index, ImportStatus.Found, it) } ?: steps.getOrNull(index)

    /** Новое состояние после события (`applyProgress`). */
    fun applying(event: ImportEvent): ImportState = when (event) {
        is ImportEvent.Head -> event.restored ?: ImportState(event.head, event.tracks, List(event.tracks.size) { null })
        is ImportEvent.Step -> if (event.step.index in steps.indices) {
            copy(steps = steps.toMutableList().also { it[event.step.index] = event.step })
        } else {
            this
        }
        is ImportEvent.Failed, ImportEvent.Finished -> this
    }

    companion object {
        val Empty = ImportState()
    }
}

/** Сводка для верха экрана (`ImportSummary`). */
data class ImportSummary(
    /** Сколько треков уже проверено. */
    val checked: Int,
    /** Нашлось: свои треки играющих сервисов + найденные пары. */
    val matched: Int,
    /** Сколько треков прочитано из источника. */
    val total: Int,
    /** Номера ненайденных треков по порядку. */
    val missing: List<Int>,
    val done: Boolean,
)

/** Что сделал [PlaylistImport.save]: всегда новый плейлист, как `store.create` на iPhone. */
sealed interface ImportSaved {
    val id: String

    /** Новый плейлист. */
    data class Created(override val id: String) : ImportSaved
}

/** Где искать пары и откуда читать источник. В приложении — [CoreImportBackend] (`MusicCore`), в тестах — заглушка. */
interface ImportBackend {
    suspend fun catalog(link: CatalogLink): ImportSource = throw ServiceError(CATALOG_UNAVAILABLE)

    /** Ссылка SoundCloud → что за ней (адрес — имя, а не id, узнать можно только у API). */
    suspend fun resolve(raw: String): LinkItem

    suspend fun playlist(ref: String): PlaylistContents

    suspend fun album(ref: String): AlbumPage

    /** Где искать пары: порядок `audio.fallback_order`, только сервисы, которые могут искать сейчас. */
    suspend fun order(): List<ServiceID>

    /** Выдача поиска сервиса по запросу (не больше [PlaylistImport.SEARCH_LIMIT]). */
    suspend fun search(query: String, service: ServiceID): List<Track>
}

object PlaylistImport {
    /** Сколько треков ищется одновременно: быстрее, но без лишней нагрузки на поиск сервисов. */
    const val PARALLEL = 4

    /** Сколько найденных треков сверять на каждый запрос (`SEARCH_LIMIT` в `services/fallback.rs`). */
    const val SEARCH_LIMIT = 8

    const val NOT_A_LINK = "Это не ссылка на плейлист или альбом"
    const val ONLY_COLLECTIONS = "Перенести можно только плейлист или альбом"
    const val EMPTY_PLAYLIST = "Плейлист пуст"

    // region Что за ссылка

    /** Куда ведёт введённая строка (порт `import_source` до похода в сеть). */
    sealed interface Target {
        /** Готовый ref плейлиста или альбома сервиса. */
        data class Collection(val ref: String) : Target

        /** Ссылка SoundCloud: плейлист это или альбом, скажет API. */
        data class SoundCloud(val url: String) : Target

        data class Catalog(val link: CatalogLink) : Target

        /** Не ссылка музыкального сервиса. */
        data object NotLink : Target

        /** Ссылка на трек или исполнителя. */
        data object NotCollection : Target
    }

    fun target(raw: String): Target {
        val text = raw.trim()
        if (ServiceRegistry.parse(text)?.kind?.let(::isCollection) == true) return Target.Collection(text)
        return when (val link = ServiceLink.parse(text)) {
            null -> Target.NotLink
            is ServiceLink.Catalog -> Target.Catalog(link.item)
            is ServiceLink.Ref ->
                if (ServiceRegistry.parse(link.ref)?.kind?.let(::isCollection) == true) Target.Collection(link.ref) else Target.NotCollection
            is ServiceLink.SoundCloudUrl -> Target.SoundCloud(text)
        }
    }

    private fun isCollection(kind: RefKind): Boolean = kind == RefKind.Playlist || kind == RefKind.Album

    // endregion

    // region Чтение источника

    /** Прочитать источник по ссылке (или по готовому ref плейлиста / альбома сервиса). */
    suspend fun source(raw: String, backend: ImportBackend): ImportSource = when (val target = target(raw)) {
        Target.NotLink -> throw ServiceError(NOT_A_LINK)
        Target.NotCollection -> throw ServiceError(ONLY_COLLECTIONS)
        is Target.Catalog -> if (target.link.importable) backend.catalog(target.link) else throw ServiceError(CATALOG_EXTERNAL)
        is Target.Collection -> collection(target.ref, backend)
        is Target.SoundCloud -> when (val item = backend.resolve(target.url)) {
            is LinkItem.FoundPlaylist -> collection(item.playlist.ref, backend)
            is LinkItem.FoundAlbum -> collection(item.album.ref, backend)
            is LinkItem.FoundTrack, is LinkItem.FoundArtist -> throw ServiceError(ONLY_COLLECTIONS)
        }
    }

    /** Плейлист или альбом сервиса по ref. */
    private suspend fun collection(ref: String, backend: ImportBackend): ImportSource {
        val parsed = ServiceRegistry.parse(ref) ?: throw ServiceError("Неверная ссылка $ref")
        val service = parsed.info.id
        return when (parsed.kind) {
            RefKind.Playlist -> {
                val page = backend.playlist(ref)
                val head = ImportHead(service, false, page.head.title, page.head.owner, page.head.coverUrl, page.tracks.size, ref)
                ImportSource(head, page.tracks)
            }
            RefKind.Album -> {
                val page = backend.album(ref)
                val head = ImportHead(service, true, page.album.title, page.album.artist, page.album.coverUrl, page.tracks.size, ref)
                ImportSource(head, page.tracks)
            }
            RefKind.Track, RefKind.Artist -> throw ServiceError(ONLY_COLLECTIONS)
        }
    }

    // endregion

    // region Прогресс

    /**
     * Читает источник, потом ищет пары (по [parallel] сразу) и сообщает о каждом шаге. Остановили сборщика — остальные
     * треки не ищутся (`cancel` на ПК). Ошибка источника — последним событием `Failed`, не исключением.
     */
    fun events(
        raw: String,
        backend: ImportBackend,
        parallel: Int = PARALLEL,
        journal: Journal = Journal.None,
        readFile: (suspend () -> ImportSource)? = null,
    ): Flow<ImportEvent> = channelFlow {
        try {
            val source = readFile?.invoke() ?: source(raw, backend)
            send(ImportEvent.Head(source.head, source.tracks))
            val order = backend.order()
            matchAll(source.tracks, order, backend, parallel, journal) { send(ImportEvent.Step(it)) }
            send(ImportEvent.Finished)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            send(ImportEvent.Failed(ServiceErrorText.text(error, Service.fromRef(raw.trim()), ServiceErrorText.Subject.List)))
        }
    }

    /** Сверить все треки по [parallel] сразу, каждый шаг — в [onStep] по мере готовности. */
    suspend fun matchAll(
        tracks: List<Track>,
        order: List<ServiceID>,
        backend: ImportBackend,
        parallel: Int,
        journal: Journal = Journal.None,
        onStep: suspend (ImportStep) -> Unit,
    ) = coroutineScope {
        // На большом источнике держим только работающие корутины, без очереди из 10 000 ожиданий.
        val next = AtomicInteger()
        repeat(minOf(tracks.size, parallel.coerceAtLeast(1))) {
            launch {
                while (true) {
                    coroutineContext.ensureActive()
                    val index = next.getAndIncrement()
                    val track = tracks.getOrNull(index) ?: break
                    onStep(ImportMatcher.match(track, index, order, backend, journal))
                }
            }
        }
    }

    /** Повтор не читает плейлист заново. Номера относятся к прежней выдаче, включая повторы треков. */
    internal fun retry(
        state: ImportState,
        indices: List<Int>,
        backend: ImportBackend,
        parallel: Int,
        journal: Journal,
    ): Flow<ImportEvent> = channelFlow {
        val replies = AtomicInteger()
        val source = object : ImportBackend by backend {
            override suspend fun search(query: String, service: ServiceID): List<Track> =
                backend.search(query, service).also { replies.incrementAndGet() }
        }
        try {
            val tracks = indices.map { state.tracks[it] }
            val needsSearch = tracks.any { !ImportMatcher.keepsOwn(it.ref) }
            val order = if (needsSearch) source.order() else emptyList()
            matchAll(tracks, order, source, parallel, journal) { step ->
                send(ImportEvent.Step(step.copy(index = indices[step.index])))
            }
            if (needsSearch && replies.get() == 0) send(ImportEvent.Failed(t("Сервисы не ответили. Проверь подключение.")))
            else send(ImportEvent.Finished)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            send(ImportEvent.Failed(t("Сервисы не ответили. Проверь подключение.")))
        }
    }

    // endregion

    // region Сводка и результат (`lib/import.ts`)

    fun summary(state: ImportState): ImportSummary {
        val steps = state.steps.indices.mapNotNull(state::selectedStep)
        val missing = steps.filter { it.status == ImportStatus.Missing }.map { it.index }.sorted()
        return ImportSummary(
            checked = steps.size,
            matched = steps.size - missing.size,
            total = state.tracks.size,
            missing = missing,
            done = state.head != null && steps.size == state.tracks.size,
        )
    }

    /** Треки нового плейлиста: по порядку источника, без повторов (две строки могли найти один трек). */
    fun importTracks(state: ImportState): List<Track> = state.rows().tracks

    /** Источник отдал не все треки: сколько не прочиталось (источники отдают всё — обычно 0). */
    fun unreadCount(state: ImportState): Int = state.head?.let { maxOf(0, it.total - state.tracks.size) } ?: 0

    /** Запрос «Искать вручную»: «исполнитель название» без лишних пробелов (`servicesQuery`). */
    fun manualQuery(track: Track): String =
        "${track.artist} ${track.title}".split(Regex("""\s+""")).filter { it.isNotEmpty() }.joinToString(" ")

    /** Доля проверенного для полоски прогресса, 0…1. */
    fun progressShare(summary: ImportSummary): Double = when {
        summary.total > 0 -> summary.checked.toDouble() / summary.total
        summary.done -> 1.0
        else -> 0.0
    }

    /** В строке показать пару другого сервиса: найдена и это не тот же трек (`pairOf` в `ImportPage.svelte`). */
    fun pair(step: ImportStep?, source: Track): Track? {
        val track = step?.takeIf { it.status == ImportStatus.Found }?.track ?: return null
        return track.takeIf { it.ref != source.ref }
    }

    // endregion

    // region Сохранение

    /**
     * Положить [tracks] в новый свой плейлист с источником [source]; источник уже переносили — всё равно новый, старый не
     * трогается (как на iPhone). Нечего класть — null. Название — введённое [name], иначе [title] источника, иначе «Плейлист».
     */
    fun save(store: PlaylistStore, source: String, title: String, tracks: List<Track>, name: String = "", keepRepeats: Boolean = false): ImportSaved? {
        if (tracks.isEmpty()) return null
        val chosen = name.trim().ifEmpty { title.trim() }.ifEmpty { t("Плейлист") }
        return store.createImported(chosen, tracks, source, keepRepeats)?.let { ImportSaved.Created(it) }
    }

    /**
     * «Перенести» у плейлиста сервиса в Медиатеке (`ServicePlaylistsBlock.transfer` на iPhone): треки как есть, без поиска
     * пар. Пустой плейлист — ошибка «Плейлист пуст».
     */
    suspend fun transfer(
        playlist: ServicePlaylist, backend: ImportBackend, store: PlaylistStore,
        confirm: suspend (count: Int, total: Int) -> Boolean = { _, _ -> false },
        commit: (() -> ImportSaved) -> ImportSaved?,
    ): ImportSaved {
        val generation = store.ownerGeneration()
        val tracks = backend.playlist(playlist.ref).tracks.distinctBy { it.ref }
        val size = PlaylistCopySize(tracks.size, store.limited())
        if (generation != store.ownerGeneration() || (size.needsConfirmation && !confirm(size.count, size.total)))
            throw CancellationException("Import superseded")
        coroutineContext.ensureActive()
        // Ответ провайдера уже получен. Владелец проверяется под блокировкой аккаунта
        // на всё создание списка. Смена сеанса — отмена, а не ошибка пустого плейлиста.
        return commit {
            if (generation != store.ownerGeneration() || size.limited != store.limited()) throw CancellationException("Import superseded")
            save(store, playlist.ref, playlist.title, tracks.take(size.count)) ?: throw ServiceError(EMPTY_PLAYLIST)
        } ?: throw CancellationException("Import superseded")
    }

    // endregion
}

/** Состояние переноса для экрана: шаги, идёт ли, ошибка источника и что сохранено. */
data class ImportProgress(
    val state: ImportState = ImportState.Empty,
    val running: Boolean = false,
    val error: String? = null,
    val saved: ImportSaved? = null,
    val retryError: String? = null,
    internal val activeRun: Int? = null,
    val sourceChanged: Boolean = false,
) {
    val summary: ImportSummary get() = PlaylistImport.summary(state)
}

/** Номер строки сам по себе не идентифицирует перенос после смены ссылки или аккаунта. */
internal class ImportSelection(
    val index: Int,
    val source: Track,
    internal val owner: PlaylistImporter,
    internal val run: Int,
)

/**
 * Один перенос по ссылке для экрана: [start] читает источник и ищет пары, [progress] отдаёт состояние, [cancel] останавливает,
 * [save] кладёт найденное в свой плейлист (повторный вызов того же переноса возвращает тот же результат).
 */
class PlaylistImporter(
    private val backend: ImportBackend,
    private val scope: CoroutineScope,
    private val journal: Journal = Journal.None,
    private val parallel: Int = PlaylistImport.PARALLEL,
    private val isCurrent: () -> Boolean = { true },
) {
    private val flow = MutableStateFlow(ImportProgress())
    private val runs = AtomicInteger()
    private var job: Job? = null

    val progress: StateFlow<ImportProgress> = flow.asStateFlow()
    internal val revision: Int get() = runs.get()

    /** A non-cooperative provider may return after sign-out or link replacement. Do not start the next provider call
     * (e.g. resolving A's link into a playlist/search under B's account), even before the navigation UI recomposes. */
    private fun backendFor(run: Int): ImportBackend = object : ImportBackend {
        private suspend fun <T> guarded(call: suspend () -> T): T {
            fun checkOwner() {
                if (!isCurrent() || runs.get() != run) throw CancellationException("Import superseded")
            }
            checkOwner()
            return call().also { checkOwner() }
        }

        override suspend fun catalog(link: CatalogLink) = guarded { backend.catalog(link) }
        override suspend fun resolve(raw: String) = guarded { backend.resolve(raw) }
        override suspend fun playlist(ref: String) = guarded { backend.playlist(ref) }
        override suspend fun album(ref: String) = guarded { backend.album(ref) }
        override suspend fun order() = guarded { backend.order() }
        override suspend fun search(query: String, service: ServiceID) = guarded { backend.search(query, service) }
    }

    /** Новый перенос; прежний останавливается. */
    fun start(raw: String) {
        if (isCurrent()) run(ImportProgress(), retry = false) { PlaylistImport.events(raw, it, parallel, journal) }
    }

    /** The system file grant exists only for this explicit selection. Never re-open it after an account switch. */
    internal fun startFile(read: suspend () -> ImportSource) {
        if (isCurrent()) run(ImportProgress(), retry = false) { b ->
            PlaylistImport.events(ApplePlaylistFile.MARKER, b, parallel, journal, readFile = read)
        }
    }

    /** После перезапуска проверяем источник заново до возобновления поиска. */
    internal fun recover(snapshot: ImportState) {
        val source = snapshot.head?.source ?: return
        if (!isCurrent() || flow.value.running) return
        run(ImportProgress(state = snapshot), retry = true) { backend ->
            flow {
                val fresh = try {
                    PlaylistImport.source(source, backend)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    emit(ImportEvent.Failed(ServiceErrorText.text(error, Service.fromRef(source), ServiceErrorText.Subject.List)))
                    return@flow
                }
                val event = snapshot.reconcile(fresh)
                emit(event)
                val next = checkNotNull(event.restored)
                val remaining = next.steps.indices.filter { next.steps[it] == null }
                if (remaining.isNotEmpty()) emitAll(PlaylistImport.retry(next, remaining, backend, parallel, journal))
            }
        }
    }

    fun retryMissing() = retry(unchecked = false)

    /** Продолжение остановленного переноса не повторяет уже законченный поиск, даже неудачный. */
    fun resumeUnchecked() = retry(unchecked = true)

    private fun retry(unchecked: Boolean) {
        val previous = flow.value
        val state = previous.state
        if (!isCurrent() || previous.running || previous.saved != null || state.head == null) return
        val indices = if (unchecked) {
            state.steps.indices.filter { state.steps[it] == null && it !in state.choices }
        } else previous.summary.missing
        if (indices.isEmpty()) return
        run(previous, retry = true) { PlaylistImport.retry(state, indices, it, parallel, journal) }
    }

    // На больших списках публикуем состояния порциями, без копии всех строк на каждый ответ.
    // Первая строка, редкие ответы и явная остановка видны сразу.
    private val pending = mutableListOf<ImportStep>()
    private var lastUpdate = 0L

    private fun drain(current: ImportProgress): ImportProgress {
        if (pending.isEmpty()) return current
        val steps = current.state.steps.toMutableList()
        for (step in pending) if (step.index in steps.indices) steps[step.index] = step
        pending.clear()
        return current.copy(state = current.state.copy(steps = steps))
    }

    private fun run(initial: ImportProgress, retry: Boolean, events: (ImportBackend) -> Flow<ImportEvent>) {
        val run = synchronized(pending) {
            val run = runs.incrementAndGet()
            job?.cancel()
            pending.clear()
            lastUpdate = 0L
            flow.value = initial.copy(running = true, retryError = null, activeRun = run)
            run
        }
        job = scope.launch {
            if (!isCurrent() || run != runs.get()) return@launch
            events(backendFor(run)).collect { event ->
                synchronized(pending) {
                    if (!isCurrent() || run != runs.get()) throw CancellationException("Import superseded")
                    val current = flow.value
                    if (event is ImportEvent.Step && current.state.steps.size > ImportPage.SIZE) {
                        pending += event.step
                        val now = System.nanoTime()
                        if (pending.size < ImportPage.SIZE && lastUpdate != 0L && now - lastUpdate < 100_000_000L) {
                            return@synchronized
                        }
                        lastUpdate = now
                        flow.value = drain(current)
                    } else {
                        val published = drain(current)
                        flow.value = if (retry && event is ImportEvent.Failed) published.copy(retryError = event.message)
                            else apply(published, event)
                    }
                }
            }
            flow.update { if (isCurrent() && run == runs.get()) it.copy(running = false, activeRun = null) else it }
        }
    }

    /** Остановка сохраняет и последние ответы, которые ещё не появились на экране. */
    fun cancel(expectedRun: Int? = flow.value.activeRun) = synchronized(pending) {
        if (expectedRun == null || expectedRun != runs.get()) return@synchronized
        runs.incrementAndGet()
        job?.cancel()
        val current = drain(flow.value)
        flow.value = if (current.state.head == null && current.error == null) ImportProgress() else current.copy(running = false, activeRun = null)
    }

    /** При другой ссылке или смене аккаунта незавершённые ответы не нужны. */
    fun reset() = synchronized(pending) {
        runs.incrementAndGet()
        job?.cancel()
        job = null
        pending.clear()
        flow.value = ImportProgress()
    }

    /** Явный выбор доступен для проверенной строки, пока плейлист ещё не создан. */
    internal fun selection(index: Int): ImportSelection? {
        val run = runs.get()
        val current = flow.value
        val source = current.state.tracks.getOrNull(index) ?: return null
        val step = current.state.steps.getOrNull(index) ?: return null
        if (!isCurrent() || current.running || current.saved != null || step.status == ImportStatus.Kept) return null
        return ImportSelection(index, source, this, run)
    }

    private fun accepts(target: ImportSelection, progress: ImportProgress): Boolean =
        target.owner === this && target.run == runs.get() && isCurrent() && !progress.running &&
            progress.saved == null && progress.state.tracks.getOrNull(target.index) == target.source

    /** Повторный поиск по тем же подключённым источникам. Доступные варианты не фильтруем по версии:
     * выбрать другое издание может сам человек, но результат автомата от этого не меняется.
     */
    internal suspend fun alternatives(target: ImportSelection, query: String): List<Track> {
        val text = query.trim()
        if (text.isEmpty() || !accepts(target, flow.value)) return emptyList()
        val provider = backendFor(target.run)
        val found = linkedMapOf<String, Track>()
        var failure: Exception? = null
        for (service in ImportMatcher.services(target.source, provider.order()).distinct()) {
            coroutineContext.ensureActive()
            if (!accepts(target, flow.value)) return emptyList()
            try {
                for (candidate in provider.search(text, service).take(PlaylistImport.SEARCH_LIMIT)) {
                    if (candidate.available && ImportMatcher.keepsOwn(candidate.ref)) found.putIfAbsent(candidate.ref, candidate)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = error
            }
        }
        coroutineContext.ensureActive()
        if (!accepts(target, flow.value)) return emptyList()
        if (found.isEmpty() && failure != null) throw failure
        return found.values.toList()
    }

    /** null возвращает исходный автовыбор, включая «Не нашёлся». */
    internal fun choose(target: ImportSelection, track: Track?): Boolean {
        if (track != null && (!track.available || !ImportMatcher.keepsOwn(track.ref))) return false
        while (true) {
            val progress = flow.value
            if (!accepts(target, progress)) return false
            val choices = progress.state.choices
            val next = if (track == null) choices - target.index else choices + (target.index to track)
            if (flow.compareAndSet(progress, progress.copy(state = progress.state.copy(choices = next)))) return true
        }
    }

    /** Сохранить найденное; нечего сохранять — null. [cap] — сколько треков взять из найденных (Sonar Deep, `DeepAccess.importCap`). */
    fun save(store: PlaylistStore, name: String = "", keepRepeats: Boolean = false, cap: (Int) -> Int = { it }): ImportSaved? {
        if (!isCurrent() || flow.value.running) return null
        flow.value.saved?.let { return it }
        val state = flow.value.state
        val head = state.head ?: return null
        val all = state.rows(keepRepeats).tracks
        val kept = all.take(cap(all.size))
        if (!isCurrent()) return null
        val saved = PlaylistImport.save(store, head.source, head.title, kept, name, keepRepeats) ?: return null
        flow.update { it.copy(saved = saved) }
        return saved
    }

    private fun apply(current: ImportProgress, event: ImportEvent): ImportProgress = when (event) {
        is ImportEvent.Failed -> current.copy(error = event.message)
        is ImportEvent.Head -> current.copy(state = current.state.applying(event), sourceChanged = event.sourceChanged)
        else -> current.copy(state = current.state.applying(event))
    }
}

// region MusicCore

/** Где искать пары: порядок `audio.fallback_order`, только сервисы, которые могут искать сейчас (`import_order`). */
suspend fun MusicCore.importOrder(): List<ServiceID> {
    ready()
    return fallbackState.settings.order.filter { canSearch(it) }
}

/** Источник и поиск переноса — настоящие сервисы телефона (`MusicCore`, их клиенты ходят через `Http.client`). */
class CoreImportBackend(private val core: MusicCore, private val readCatalog: suspend (CatalogLink) -> ImportSource) : ImportBackend {
    override suspend fun catalog(link: CatalogLink): ImportSource = readCatalog(link)

    override suspend fun resolve(raw: String): LinkItem = core.resolveLink(raw)

    override suspend fun playlist(ref: String): PlaylistContents = core.playlist(ref)

    override suspend fun album(ref: String): AlbumPage = core.album(ref)

    override suspend fun order(): List<ServiceID> = core.importOrder()

    override suspend fun search(query: String, service: ServiceID): List<Track> {
        val target = Service.fromId(service) ?: return emptyList()
        return core.search(query, target, PlaylistImport.SEARCH_LIMIT)
    }
}

// endregion
