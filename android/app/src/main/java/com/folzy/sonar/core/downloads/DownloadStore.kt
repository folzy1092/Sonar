package com.folzy.sonar.core.downloads

import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.library.Covers
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

// Порт `ios/Sonar/Core/Storage/DownloadStore.swift` — «Скачанные»: трек целиком в файл на телефоне, играет без сети
// (плеер берёт файл, если он есть). **Менять в обоих местах: iOS и Android** (имена файлов, обложки, очередь, правила
// «ждать, а не падать»). Файлы — `filesDir/Downloads` (не в бэкап: `allowBackup=false`), список — `downloads.json` там
// же, новые сверху; обложка — рядом в `covers/` (одна на альбом). SoundCloud: Яндекс-двойник, прямой mp3 или склейка
// HLS; шифрованный поток — честно «Этот трек нельзя скачать» (см. `MusicCoreDownload.kt`).
//
// Очередь (`docs/OFFLINE.md` §8.3): по `DownloadPlan.PARALLEL` за раз; `mayStart` — пускает ли сеть (только безлимитная
// при `storage.download_wifi_only`), офлайн-режим держит очередь. Оборвалось из-за сети или офлайна — трек ждёт в
// начале очереди (`resume()`), а не падает с ошибкой.
// Отличия от iOS: Swift-актор здесь — состояние под одним замком `lock` (внутри замка нет приостановок), наружу —
// неизменяемые снимки в `StateFlow`; `onSaved` вызывается, только если трек ещё скачан (удалили, пока качалась обложка —
// текст песни не пинится); файлы с ПК переносит `adopt` (`core/remote/DownloadPCFileSink`). Диск читает `load()` на IO, а не конструктор.

/** Откуда качать трек целиком: прямой файл (mp3 / FLAC) или плейлист HLS SoundCloud, который склеивается в файл. */
data class DownloadSource(
    val url: String,
    /** `mp3` / `flac` / `m4a`. */
    val fileExtension: String,
    /** Что скачано — для плашки качества: «MP3 320», «FLAC · Яндекс». */
    val quality: String,
    /** `url` — плейлист HLS: куски склеиваются в один файл (`HLSPlaylist`). */
    val isHls: Boolean = false,
) {
    companion object {
        /** Ссылка на поток → источник для скачивания; HLS скачать файлом нельзя — null. */
        fun from(stream: StreamSource): DownloadSource? {
            if (stream !is StreamSource.File) return null
            return DownloadSource(stream.url, fileExtension(stream.quality), stream.quality)
        }

        /** По плашке качества: «FLAC …» — flac, «AAC …» — m4a, остальное — mp3. */
        fun fileExtension(quality: String): String {
            val upper = quality.uppercase()
            return when {
                upper.startsWith("FLAC") -> "flac"
                upper.startsWith("AAC") -> "m4a"
                else -> "mp3"
            }
        }
    }
}

/** Где взять ссылку и как скачать файл. В приложении — `MusicCore` + `HttpDownloadFetcher`, в тестах — заглушка. */
interface DownloadFetcher {
    suspend fun source(track: Track): DownloadSource

    /** Скачать url в destination; progress — 0…1 (может звать с любого потока). */
    suspend fun fetch(url: String, destination: File, progress: (Double) -> Unit)

    /** Скачать источник целиком (HLS — склейкой). По умолчанию — как обычный файл. */
    suspend fun fetch(source: DownloadSource, destination: File, progress: (Double) -> Unit) {
        fetch(source.url, destination, progress)
    }
}

/** Состояние трека в «Скачать» для экранов; скачанный трек — `DownloadStore.isDownloaded`. */
sealed interface DownloadState {
    /** Ждёт очереди (в том числе Wi-Fi или конца офлайн-режима). */
    data object Queued : DownloadState

    /** Качается, 0…1. */
    data class Downloading(val progress: Double) : DownloadState

    /** Не скачался; `reason` — для подписи, сбрасывается новой попыткой. */
    data class Failed(val reason: String) : DownloadState
}

/** Смена сети не обрывает начатый файл. На медленном канале ждём и те передачи,
 * которые стартовали ещё на быстром. Слот один на скачанное и подкачку волны. */
class DownloadSlots {
    private val serial = Mutex()
    private val inFlight = MutableStateFlow(0)

    internal suspend fun run(limited: Boolean, transfer: suspend () -> Unit) {
        if (limited) serial.withLock {
            inFlight.first { it == 0 }
            transferCounted(transfer)
        } else transferCounted(transfer)
    }

    private suspend fun transferCounted(transfer: suspend () -> Unit) {
        inFlight.update { it + 1 }
        try { transfer() } finally { inFlight.update { it - 1 } }
    }
}

class DownloadStore(
    private val fetcher: DownloadFetcher,
    val directory: File,
    private val scope: CoroutineScope,
    /** Можно ли сейчас начинать (сеть подходит). */
    private val mayStart: () -> Boolean = { true },
    private val isOffline: () -> Boolean = { OfflineFlag.isOn },
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Качать ли обложку рядом с треком (у короткой памяти последних треков — нет). */
    private val fetchesCovers: Boolean = true,
    private val owner: () -> Long = { 0L },
    /** В слабой сети один и тот же слот делят заказанные файлы и кэш волны. */
    private val limitedSlot: DownloadSlots = DownloadSlots(),
) {
    @Serializable
    data class Entry(
        val track: Track,
        /** Имя файла в папке загрузок. */
        val file: String,
        val quality: String,
        val bytes: Long,
        /** Обложка в `covers/` (null — не скачалась или у трека её нет). */
        val cover: String? = null,
        val releaseYear: Int? = null,
    )

    private val lock = Any()
    private var queueOwner = 0L

    /** У нового профиля своя очередь. Уже записанные файлы устройства сохраняются. */
    internal fun accountChanged() = synchronized(lock) {
        val user = owner()
        if (queueOwner != user) {
            queueOwner = user
            pending.clear()
            cancelled.addAll(active)
            progress.clear()
            quiet.clear()
            failed.clear()
            messageFlow.value = null
            tasks.values.toList().forEach { it.cancel() }
            publish()
        }
    }

    internal val waitingForWifi: Boolean get() = !isOffline() && !mayStart()

    private val loadLock = Any()

    @Volatile
    private var loaded = false
    private val entries = HashMap<String, Entry>()
    private var downloadedList: List<Track> = emptyList()

    /** ref → 0…1: ждёт очереди (0) или качается. */
    private val progress = HashMap<String, Double>()
    private val failed = HashMap<String, String>()

    /** Удалили, пока качался, — файл не сохранять. */
    private val cancelled = HashSet<String>()

    /** Ждут своей очереди (уже в `progress` с 0). */
    private val pending = ArrayList<Track>()
    private var limited = false
    private var buffering = false
    private var nextRef: String? = null
    private val userPause = MutableStateFlow(false)
    internal val paused = userPause.asStateFlow()

    /** Пауза относится к этой очереди. Возврат сети и конец буферизации её не снимают. */
    internal fun pauseByUser(pause: Boolean) {
        val jobs = synchronized(lock) {
            accountChanged()
            if (userPause.value == pause || pause && progress.isEmpty()) return
            userPause.value = pause
            if (pause) tasks.values.toList() else emptyList()
        }
        jobs.forEach { it.cancel() }
        if (!pause) pump()
    }

    /** Меняем только порядок уже заказанных файлов. Активную загрузку не начинаем заново. */
    internal fun schedule(constrained: Boolean, next: String?) {
        synchronized(lock) {
            limited = constrained
            nextRef = next
        }
        pump()
    }

    /** Уступаем полосу плееру. Части файлов не публикуются, отменённые запросы возвращаются в очередь. */
    internal fun audioWaiting(waiting: Boolean) {
        val pause = synchronized(lock) {
            if (buffering == waiting) return
            buffering = waiting
            if (waiting) tasks.values.toList() else emptyList()
        }
        pause.forEach { it.cancel() }
        if (!waiting) pump()
    }

    /** Качаются сейчас. */
    private val active = HashSet<String>()
    private val running = HashSet<String>()

    /** Задачи, что качают сейчас: «Удалить» рвёт загрузку сразу, а не ждёт её конца. */
    private val tasks = HashMap<String, Job>()

    /** Поставлены автоскачиванием Любимых: молча, без тоста «Не скачалось». Ручное `download` снимает метку. */
    private val quiet = HashSet<String>()

    /** Имена файлов обложек, что лежат в `covers/`. */
    private val coverFiles = HashSet<String>()

    /** Обложки, что качаются сейчас: вторая загрузка того же альбома ждёт первую, а не пишет в тот же файл. */
    private val coversInFlight = HashMap<String, CompletableDeferred<Unit>>()
    private val lastPublished = HashMap<String, Double>()

    private val downloadedFlow = MutableStateFlow<List<Track>>(emptyList())
    private val statesFlow = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    private val messageFlow = MutableStateFlow<String?>(null)
    private val coversVersionFlow = MutableStateFlow(0)

    /** Скачанные треки, новые сверху. */
    val downloaded: StateFlow<List<Track>> = downloadedFlow.asStateFlow()

    /** Не скачанные пока: ref → в очереди / качается / ошибка. Скачанного здесь нет. */
    val states: StateFlow<Map<String, DownloadState>> = statesFlow.asStateFlow()

    /**
     * Растёт, когда набор обложек на диске поменялся (докачалась, стёрлась, прочитан диск): `CoverImage` по ней берёт
     * локальную обложку, а не ждёт перерисовки. Меняется только под `lock`.
     */
    val coversVersion: StateFlow<Int> = coversVersionFlow.asStateFlow()

    /** Последняя ошибка — для тоста; показал — `consumeMessage()`. */
    val message: StateFlow<String?> = messageFlow.asStateFlow()

    /** Трек сохранён / удалён — текст песни рядом (`LyricsStore.pin` / `unpin`). У кэша волны — нет. */
    @Volatile
    var onSaved: ((Track) -> Unit)? = null

    @Volatile
    var onRemoved: ((String) -> Unit)? = null

    /** Проверка перед записью трека в список, между переносом файла и записью (только для тестов гонки с «Удалить»). */
    @Volatile
    internal var beforeCommit: ((String) -> Unit)? = null

    private val index: File get() = File(directory, INDEX_NAME)
    private val coversDirectory: File get() = File(directory, COVERS_DIR)

    /**
     * Прочитать диск: чистка `.part`, `downloads.json`, `exists` по записям, обложки. Зовут на IO (`SonarApp.connectDownloads`),
     * не в конструкторе — тот на главном потоке. До конца чтения `downloaded` / `states` пусты, `isDownloaded` / `localFile` /
     * `localCover` отвечают «нет»; `download` и `remove` до него ждут чтения на IO. Повторный вызов — ничего.
     */
    fun load() {
        if (loaded) return
        synchronized(loadLock) {
            if (loaded) return
            directory.listFiles { file -> file.extension == PART_EXTENSION }?.forEach { it.delete() }
            coversDirectory.listFiles { file -> file.extension == PART_EXTENSION }?.forEach { it.delete() }
            // файл пропал (чистка, восстановление без загрузок) — трек больше не скачан
            val present = readIndex().filter { readableFile(it) != null }.map { entry ->
                val year = entry.releaseYear?.takeIf { it in 1000..9999 }
                if (year == null) entry else entry.copy(track = entry.track.copy(releaseYear = year))
            }
            val covers = existingCovers(present.asSequence().mapNotNull { it.cover }) { File(coversDirectory, it).exists() }
            synchronized(lock) {
                downloadedList = present.map { it.track }
                for (entry in present) entries.putIfAbsent(entry.track.ref, entry)
                coverFiles.addAll(covers)
                coversVersionFlow.value += 1
                loaded = true
                publish()
            }
        }
    }

    /** Диск уже прочитан; нет — [action] пойдёт на IO после чтения (пока список пуст, он соврал бы про «не скачан»). */
    private fun afterLoad(action: () -> Unit): Boolean {
        if (loaded) return false
        scope.launch(io) {
            load()
            action()
        }
        return true
    }

    // MARK: - Чтение

    /** Обложка скачанного трека на диске — для офлайна. Ключ — адрес без размера (`Covers.key`). */
    fun localCover(url: String): File? {
        return knownCover(url)?.takeIf { it.exists() }
    }

    /**
     * Обложка скачанного трека — только по памяти (`coverFiles`), без обращения к диску: для UI на главном потоке
     * (`CoverImage`). Файл мог пропасть извне — тогда Coil покажет заглушку; сверка с диском — в [localCover].
     */
    fun knownCover(url: String): File? {
        val name = coverName(url)
        val known = synchronized(lock) { name in coverFiles }
        return if (known) File(coversDirectory, name) else null
    }

    /** Ждёт очереди или качается. */
    fun isQueued(ref: String): Boolean = synchronized(lock) { progress.containsKey(ref) }

    fun isDownloaded(ref: String): Boolean = synchronized(lock) { entries.containsKey(ref) }

    /** Не скачался, и новой попытки не было: автоскачивание такой трек не берёт (ручное `download` — пробует снова). */
    fun isFailed(ref: String): Boolean = synchronized(lock) { failed.containsKey(ref) }

    /** Состояние в очереди; нет в очереди — null (скачан — `isDownloaded`). */
    fun state(ref: String): DownloadState? = statesFlow.value[ref]

    /** Сверяем и после загрузки индекса. Укороченный файл не должен перекрывать целый из кэша волны. */
    fun localFile(ref: String): File? {
        val entry = synchronized(lock) { entries[ref] } ?: return null
        return readableFile(entry)
    }

    private fun readableFile(entry: Entry): File? {
        return File(directory, entry.file).takeIf {
            entry.bytes > 0 && it.extension != PART_EXTENSION && it.isFile && it.canRead() && it.length() == entry.bytes
        }
    }

    /** Качество скачанного — для плашки в плеере. */
    fun quality(ref: String): String? = synchronized(lock) { entries[ref]?.quality }

    /** Сколько места занимают загрузки (для Хранилища). */
    val totalBytes: Long get() = synchronized(lock) { entries.values.sumOf { it.bytes } }

    fun consumeMessage() {
        messageFlow.value = null
    }

    // MARK: - Очередь

    /**
     * Скачать трек (в очередь). Уже скачан или в очереди — ничего. [silent] — автоскачивание: ни тоста про офлайн,
     * ни тоста «Не скачалось» (ошибка остаётся в `states` и в `isFailed`).
     */
    fun download(track: Track, silent: Boolean = false) {
        val user = owner()
        if (afterLoad { if (owner() == user) download(track, silent) }) return
        enqueue(track, user, silent)
        pump()
    }

    private fun enqueue(track: Track, user: Long, silent: Boolean) {
        val ref = track.ref
        synchronized(lock) {
            accountChanged()
            if (owner() != user) return
            if (!silent) quiet.remove(ref)
            if (progress.containsKey(ref)) return
            if (entries.containsKey(ref)) {
                // Индекс мог пережить удаление или обрыв файла. Перепроверяем вне потока интерфейса.
                if (!silent) scope.launch(io) {
                    if (enqueueReviewed(listOf(track), user) > 0) resume()
                }
                return
            }
            if (isOffline()) {
                if (!silent) messageFlow.value = t("Нет доступа к сети: включён офлайн-режим")
                return
            }
            failed.remove(ref)
            if (silent) quiet.add(ref)
            progress[ref] = 0.0
            // отменили и тут же передумали, а прежняя загрузка ещё идёт — оборвётся и встанет в начало очереди
            val resurrected = cancelled.remove(ref) && ref in active
            if (!resurrected) pending.add(track)
            publish()
        }
    }

    /** Проверенный набор добавляем одной публикацией. Вызывать на IO после load(), затем resume(). */
    internal fun enqueueReviewed(tracks: List<Track>, generation: Long = owner()): Int = synchronized(lock) {
        accountChanged()
        if (generation != queueOwner) return@synchronized 0
        if (!loaded || isOffline()) return@synchronized 0
        var count = 0
        val stale = mutableSetOf<String>()
        for (track in tracks) {
            val ref = track.ref
            if (ref in progress || ref in active) continue
            val old = entries[ref]
            if (old != null) {
                if (readableFile(old) != null) continue
                entries.remove(ref)
                stale.add(ref)
            }
            failed.remove(ref)
            quiet.remove(ref)
            cancelled.remove(ref)
            progress[ref] = 0.0
            pending.add(track)
            count++
        }
        if (stale.isNotEmpty()) downloadedList = downloadedList.filterNot { it.ref in stale }
        if (count > 0) publish()
        count
    }

    fun download(tracks: List<Track>, silent: Boolean = false) {
        val user = owner()
        if (afterLoad { if (owner() == user) download(tracks, silent) }) return
        // До первого pump виден весь заказ, в том числе следующий трек в конце списка.
        for (track in tracks.distinctBy { it.ref }) {
            if (owner() != user) break
            enqueue(track, user, silent)
        }
        pump()
    }

    /** Сеть вернулась / офлайн выключили / сняли «только Wi-Fi» — продолжить очередь. */
    fun resume() {
        accountChanged()
        if (!mayStart() || isOffline()) interruptAll() else pump()
    }

    /** Офлайн включили: оборвать начатые загрузки — они встанут в начало очереди и дождутся сети. */
    fun interruptAll() {
        val jobs = synchronized(lock) { tasks.values.toList() }
        jobs.forEach { it.cancel() }
    }

    private fun pump() {
        while (true) {
            val job = synchronized(lock) {
                accountChanged()
                val slots = if (limited) 1 else DownloadPlan.PARALLEL
                if (userPause.value || buffering || !scope.isActive || active.size >= slots || pending.isEmpty() || isOffline() || !mayStart()) return
                val priority = nextRef?.let { ref -> pending.indexOfFirst { it.ref == ref } } ?: -1
                val track = pending.removeAt(priority.coerceAtLeast(0))
                active.add(track.ref)
                var started = false
                val shared = limited
                scope.launch(io, start = CoroutineStart.LAZY) {
                    limitedSlot.run(shared) {
                        currentCoroutineContext().ensureActive()
                        synchronized(lock) {
                            started = true
                            running.add(track.ref)
                            publish()
                        }
                        run(track)
                    }
                }.also { next ->
                    tasks[track.ref] = next
                    // Отменить можно и между выбором трека и job.start(). Тогда finally внутри задачи не вызовется.
                    next.invokeOnCompletion {
                        synchronized(lock) {
                            if (!started && !cancelled.remove(track.ref) && progress.containsKey(track.ref)) requeueFirst(track)
                            running.remove(track.ref)
                            active.remove(track.ref)
                            tasks.remove(track.ref)
                            lastPublished.remove(track.ref)
                            if (!progress.containsKey(track.ref)) quiet.remove(track.ref)
                            publish()
                        }
                        if (scope.isActive) pump()
                    }
                }
            }
            job.start()
        }
    }

    private suspend fun checkTransfer() {
        currentCoroutineContext().ensureActive()
        accountChanged()
        currentCoroutineContext().ensureActive()
        if (!mayStart() || isOffline()) throw CancellationException()
    }

    private suspend fun transfer(track: Track, part: File): DownloadSource {
        var repeated = false
        while (true) {
            checkTransfer()
            part.delete()
            try {
                val source = during(DownloadPhase.Source) { fetcher.source(track) }
                checkTransfer()
                during(DownloadPhase.File) { fetcher.fetch(source, part) { noteProgress(track.ref, it) } }
                checkTransfer()
                return source
            } catch (error: DownloadIssue) {
                if (repeated || !error.mayRefreshDownload()) throw error
                repeated = true
                part.delete()
                delay(400)
            }
        }
    }

    private suspend fun run(track: Track) {
        val ref = track.ref
        val part = File(directory, fileName(ref, PART_EXTENSION))
        try {
            // ссылку — прямо перед загрузкой: подписанные ссылки Яндекса протухают
            directory.mkdirs()
            val source = transfer(track, part)
            val wasCancelled = synchronized(lock) { cancelled.remove(ref) }
            if (wasCancelled) {
                part.delete()
                synchronized(lock) {
                    progress.remove(ref)
                    publish()
                }
                return
            }
            // `run` уже на `io`: без `withContext`, чтобы отмена не выбросила уже записанный трек
            val saved = save(track, part, source.fileExtension, source.quality)
            synchronized(lock) {
                progress.remove(ref)
                publish()
            }
            if (saved) finishSaved(track)
        } catch (error: Exception) {
            part.delete()
            handleFailure(track, error)
        }
    }

    private fun handleFailure(track: Track, error: Exception) {
        val ref = track.ref
        synchronized(lock) {
            if (entries.containsKey(ref)) {
                // трек уже сохранён (упало после записи — обложка, текст песни): качать заново нечего
                cancelled.remove(ref)
                progress.remove(ref)
            } else if (cancelled.remove(ref)) {
                progress.remove(ref)
            } else if (error is CancellationException) {
                // загрузку оборвал «Удалить», а трек тут же попросили снова (`download`), или офлайн включили — первым
                if (progress.containsKey(ref)) requeueFirst(track)
            } else if (isOffline() || !mayStart()) {
                // оборвал офлайн или ушли с Wi-Fi — ждать в начале очереди, без ошибки
                requeueFirst(track)
            } else {
                progress.remove(ref)
                val reason = error.downloadReason()
                failed[ref] = reason
                if (ref !in quiet) messageFlow.value = t("Не скачалось: {n}", mapOf("n" to "«${track.title}» — $reason"))
            }
            publish()
        }
    }

    private fun requeueFirst(track: Track) {
        if (entries.containsKey(track.ref)) {
            progress.remove(track.ref)
            return
        }
        progress[track.ref] = 0.0
        pending.add(0, track)
    }

    private fun noteProgress(ref: String, value: Double) {
        val clamped = value.coerceIn(0.0, 1.0)
        synchronized(lock) {
            if (ref !in active || !progress.containsKey(ref)) return
            progress[ref] = clamped
            val last = lastPublished[ref] ?: -1.0
            if (clamped - last < PROGRESS_STEP && clamped < 1.0) return
            lastPublished[ref] = clamped
            publish()
        }
    }

    /**
     * Принять готовый файл [part] (его перемещают, не копируют) как скачанный [track] — например, забранный с ПК по Wi‑Fi
     * (`PCFileTransfer`). Дальше всё как после обычной загрузки: расширение по содержимому ([mime] — запасной вариант),
     * обложка рядом, текст песни. Трек уже скачан или качается из сервиса — файл просто убираем: два писателя в один файл
     * не пускаем. Диск прочитан до записи (`load` на IO), поэтому звать можно до `SonarApp.connectDownloads`.
     */
    suspend fun adopt(track: Track, part: File, mime: String = "", quality: String) {
        val ref = track.ref
        // уже записанный трек отмена не выбрасывает: перенос файла и запись в список — одно целое
        val saved = withContext(io + NonCancellable) {
            load()
            val busy = synchronized(lock) { entries.containsKey(ref) || progress.containsKey(ref) }
            if (busy) {
                part.delete()
                return@withContext false
            }
            directory.mkdirs()
            save(track, part, fileExtension(mime), quality)
        }
        if (saved) finishSaved(track)
    }

    /** После сохранения: обложка рядом и `onSaved` (текст песни). */
    private suspend fun finishSaved(track: Track) {
        if (fetchesCovers) attachCover(track)
        if (isDownloaded(track.ref)) onSaved?.invoke(track)
    }

    /**
     * Обложка рядом с треком (одна на альбом): уже есть — та же; не скачалась — трек всё равно скачан. Качается в
     * `name.part` и переносится целиком; та же обложка у другого трека в это время — одна загрузка, остальные ждут
     * её конца и берут готовый файл (или качают сами, если её владельца удалили и файл убрали).
     */
    private suspend fun attachCover(track: Track) {
        val raw = track.coverUrl ?: return
        if (!raw.startsWith("http", ignoreCase = true)) return
        val name = coverName(raw)
        val target = File(coversDirectory, name)
        while (true) {
            val mine = CompletableDeferred<Unit>()
            val other = synchronized(lock) {
                if (name in coverFiles && target.exists()) {
                    registerCover(track.ref, name)
                    return
                }
                coversInFlight[name].also { if (it == null) coversInFlight[name] = mine }
            }
            if (other != null) {
                other.await()
                continue
            }
            try {
                if (fetchCoverFile(raw, name)) synchronized(lock) { registerCover(track.ref, name) }
            } finally {
                synchronized(lock) { coversInFlight.remove(name) }
                mine.complete(Unit)
            }
            return
        }
    }

    /** Записать обложку в запись трека; трека уже нет, а обложка больше никому не нужна — стереть. Под `lock`. */
    private fun registerCover(ref: String, cover: String) {
        val entry = entries[ref]
        if (entry != null) {
            entries[ref] = entry.copy(cover = cover)
            coverFiles.add(cover)
            coversVersionFlow.value += 1
            persist()
        } else if (cover !in coverFiles && entries.values.none { it.cover == cover }) {
            // удалили, пока качалась обложка
            File(coversDirectory, cover).delete()
        }
    }

    /** Скачать обложку в `name.part` и перенести на место; не скачалась — false. Чужой готовый файл не трогаем. */
    private suspend fun fetchCoverFile(url: String, name: String): Boolean {
        val part = File(coversDirectory, "$name.$PART_EXTENSION")
        return try {
            coversDirectory.mkdirs()
            part.delete()
            fetcher.fetch(url, part) { }
            Files.move(part.toPath(), File(coversDirectory, name).toPath(), StandardCopyOption.REPLACE_EXISTING)
            true
        } catch (cancel: CancellationException) {
            part.delete()
            throw cancel
        } catch (_: Exception) {
            part.delete()
            false
        }
    }

    /**
     * `.part` → файл с расширением по содержимому, запись в список. false — «Удалить» пришло, пока трек сохранялся:
     * файл убран, записи нет.
     */
    private fun save(track: Track, part: File, fallbackExtension: String, quality: String): Boolean {
        val ref = track.ref
        // расширение — по содержимому: FLAC Яндекса бывает и в MP4-контейнере, а плеер узнаёт формат по первым байтам
        val head = ByteArray(SNIFF_BYTES)
        val read = part.inputStream().use { it.read(head).coerceAtLeast(0) }
        if (read == 0) throw IOException("empty_download")
        val ext = sniffExtension(head.copyOf(read)) ?: fallbackExtension
        val preferred = File(directory, fileName(ref, ext))
        // Не заменяем существующий файл до записи нового индекса.
        val target = if (preferred.exists()) File(directory, "${java.util.UUID.randomUUID()}.$ext") else preferred
        Files.move(part.toPath(), target.toPath())
        var committed = false
        try {
            beforeCommit?.invoke(ref)
            synchronized(lock) {
                if (cancelled.remove(ref)) return false
                val candidate = Entry(track, target.name, quality, target.length(), releaseYear = track.releaseYear)
                if (readableFile(candidate) == null) throw IOException("incomplete_download")
                val next = listOf(track) + downloadedList.filter { it.ref != ref }
                accountChanged()
                if (cancelled.remove(ref)) return false
                during(DownloadPhase.Index) {
                    writeIndex(next.mapNotNull { if (it.ref == ref) candidate else entries[it.ref] })
                }
                committed = true
                entries[ref] = candidate
                downloadedList = next
                publish()
            }
            return true
        } finally {
            if (!committed) target.delete()
        }
    }

    // MARK: - Удаление

    /** Что убрать с диска после «Удалить»: файлы треков и обложки, которых больше ни у кого нет. */
    private class Doomed {
        val files = ArrayList<String>()
        val covers = ArrayList<String>()
        val removed = ArrayList<String>()
    }

    /** Удалить скачанный (или прервать загрузку). Память и снимки — сразу, файлы и список на диске — в фоне. */
    fun remove(ref: String) {
        if (afterLoad { remove(ref) }) return
        val doomed = Doomed()
        synchronized(lock) {
            forget(ref, doomed)
            publish()
        }
        finishRemoval(doomed)
    }

    /** Удалить все загрузки (Хранилище). */
    fun removeAll() {
        if (afterLoad { removeAll() }) return
        val doomed = Doomed()
        synchronized(lock) {
            for (ref in (entries.keys + progress.keys + failed.keys).toList()) forget(ref, doomed)
            publish()
        }
        finishRemoval(doomed)
    }

    /** Убрать ref из памяти; что стереть с диска — в [doomed]. Зовётся под `lock`. */
    private fun forget(ref: String, doomed: Doomed) {
        if (progress.containsKey(ref)) {
            if (ref in active) {
                cancelled.add(ref)
                tasks[ref]?.cancel()
            }
            pending.removeAll { it.ref == ref }
            progress.remove(ref)
        }
        failed.remove(ref)
        quiet.remove(ref)
        val entry = entries.remove(ref) ?: return
        doomed.files.add(entry.file)
        doomed.removed.add(ref)
        // обложку — только если она больше ни у кого из скачанных
        val cover = entry.cover
        if (cover != null && entries.values.none { it.cover == cover }) {
            doomed.covers.add(cover)
            coverFiles.remove(cover)
            coversVersionFlow.value += 1
        }
        downloadedList = downloadedList.filter { it.ref != ref }
    }

    private fun finishRemoval(doomed: Doomed) {
        if (doomed.removed.isEmpty()) return
        scope.launch(io) {
            // имя могло понадобиться снова (скачали заново, пока стирали) — тогда не трогаем
            for (name in doomed.files) {
                synchronized(lock) { if (entries.values.none { it.file == name }) File(directory, name).delete() }
            }
            for (name in doomed.covers) {
                synchronized(lock) { if (name !in coverFiles) File(coversDirectory, name).delete() }
            }
            synchronized(lock) { persist() }
        }
        val hook = onRemoved ?: return
        doomed.removed.forEach(hook)
    }

    // MARK: - Снимки и диск

    /** Выложить снимки наружу. Зовётся под `lock`. */
    private fun publish() {
        if (progress.isEmpty()) userPause.value = false
        downloadedFlow.value = downloadedList
        val next = HashMap<String, DownloadState>()
        for ((ref, value) in progress) {
            next[ref] = if (ref in running) DownloadState.Downloading(value) else DownloadState.Queued
        }
        for ((ref, reason) in failed) next.putIfAbsent(ref, DownloadState.Failed(reason))
        statesFlow.value = next
    }

    private fun readIndex(): List<Entry> = try {
        SonarJson.decodeFromString(ListSerializer(Entry.serializer()), index.readText())
    } catch (_: IOException) {
        emptyList()
    } catch (_: IllegalArgumentException) {
        emptyList()
    } catch (_: kotlinx.serialization.SerializationException) {
        emptyList()
    }

    /** Список — в `downloads.json` (новые сверху), атомарно. Зовётся под `lock`. */
    private fun persist() {
        val list = downloadedList.mapNotNull { entries[it.ref] }
        try {
            writeIndex(list)
        } catch (_: IOException) {
            // Обновление обложек или удаление повторит запись при следующем изменении.
        }
    }

    private fun writeIndex(list: List<Entry>) {
        directory.mkdirs()
        val temp = File(directory, "$INDEX_NAME.tmp")
        try {
            temp.writeText(SonarJson.encodeToString(ListSerializer(Entry.serializer()), list))
            Files.move(temp.toPath(), index.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            if (temp.isFile) temp.delete()
        }
    }

    companion object {
        const val INDEX_NAME = "downloads.json"
        const val COVERS_DIR = "covers"

        private const val PART_EXTENSION = "part"
        private const val SNIFF_BYTES = 12
        private const val PROGRESS_STEP = 0.01
        private val FNV_OFFSET = 0xcbf29ce484222325uL.toLong()
        private const val FNV_PRIME = 0x100000001b3L

        /** В списке часто сотни записей одного альбома. Проверяем каждый путь один раз при чтении индекса. */
        internal fun existingCovers(names: Sequence<String>, exists: (String) -> Boolean): Set<String> =
            names.toHashSet().apply { removeAll { !exists(it) } }

        /** Имя файла обложки: FNV-1a от адреса без размера — у треков одного альбома совпадает. */
        fun coverName(url: String): String {
            var hash = FNV_OFFSET
            for (byte in Covers.key(url).toByteArray(Charsets.UTF_8)) {
                hash = hash xor (byte.toLong() and 0xFF)
                hash *= FNV_PRIME
            }
            return java.lang.Long.toHexString(hash) + ".jpg"
        }

        /** `sc:123` → `sc_123.mp3`: только буквы, цифры, «-» и «_». */
        fun fileName(ref: String, ext: String): String {
            val safe = buildString {
                for (c in ref) append(if (c.code < ASCII_LIMIT && (c.isLetterOrDigit() || c == '-' || c == '_')) c else '_')
            }
            return "$safe.$ext"
        }

        private const val ASCII_LIMIT = 128

        /** MIME файла → расширение, если по байтам не узнали. */
        fun fileExtension(mime: String): String {
            val lower = mime.lowercase()
            return when {
                lower.contains("flac") -> "flac"
                lower.contains("mp4") || lower.contains("m4a") || lower.contains("aac") -> "m4a"
                else -> "mp3"
            }
        }

        /**
         * Формат по первым байтам: `fLaC` — flac, `ftyp` на 4-м байте — m4a (MP4), `ID3` / кадр MPEG — mp3.
         * Не узнали (или пришла страница ошибки) — null.
         */
        fun sniffExtension(head: ByteArray): String? {
            fun starts(text: String, from: Int = 0): Boolean =
                head.size >= from + text.length && text.indices.all { head[from + it] == text[it].code.toByte() }
            return when {
                starts("fLaC") -> "flac"
                starts("ftyp", from = 4) -> "m4a"
                starts("ID3") -> "mp3"
                head.size >= 2 && head[0] == 0xFF.toByte() && (head[1].toInt() and 0xE0) == 0xE0 -> "mp3"
                else -> null
            }
        }
    }
}
