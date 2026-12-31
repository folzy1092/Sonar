package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BLEND_ANALYSIS_VERSION
import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendAnalysisOwner
import com.folzy.sonar.core.blend.BlendAnalysisState
import com.folzy.sonar.core.blend.BlendAnalyzePriority
import com.folzy.sonar.core.blend.BlendAnalyzeQueue
import com.folzy.sonar.core.blend.BlendAnalyzeStats
import com.folzy.sonar.core.downloads.HttpFileDownloader
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.downloads.downloadSource
import com.folzy.sonar.core.providers.playable
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

// Один на приложение: очередь анализа сведения (docs/BLEND.md §4) поверх файлов и расчёта `BlendAnalysisStore` — порт
// `ios/Sonar/Playback/BlendAnalysisHub.swift` ↔ `windows/src/player/blend/analyze.svelte.ts`; менять во всех местах.
// Вместо `@Observable tick` — `StateFlow`: [tick] растёт на каждое изменение очереди (повод перечитать `peek` / `state`),
// [stats] — свежая сводка для шторки. Трек по ref даёт плеер (очередь, текущий, сет) — [trackOf]. Ничего не считает
// само: анализ идёт только по запросу (`request`, `requestLow`, `party`).
// Изоляция: очередь потокобезопасна (замок внутри), ответы приходят на потоке скоупа [scope]; кто их принимает
// (`BlendSetStore`, `BlendPartyStore`), держит своё состояние под замком / на главном потоке.

/** То, что сет-билдер и «Свести в сет» берут у хаба; в тестах подменяется. */
interface BlendAnalysisAccess {
    fun peek(ref: String): BlendAnalysis?

    fun state(ref: String): BlendAnalysisState

    /** Сет-билдер: тот же низкий приоритет, что у сета, и ответ по каждому треку (прогресс «7 из 23»). */
    fun requestLow(ref: String, done: (BlendAnalysis?) -> Unit)

    /** Сет: пул — с низким приоритетом, после текущего и следующего. */
    fun party(refs: List<String>)

    fun endParty(refs: Set<String>) {}

    /** Снять заявки закрытого сет-билдера, сохранив заказы плеера и сета. */
    fun cancel(refs: List<String>)
}

class BlendAnalysisHub(
    private val backend: BlendAnalysisBackend,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    /** Можно ли сейчас качать «по своей воле»: не сотовая при «Только по Wi‑Fi» (`storage.download_wifi_only`). */
    private val mayDownload: () -> Boolean = { true },
    private val isOffline: () -> Boolean = { OfflineFlag.isOn },
    /** Где идёт склейка и чистка диска. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val limited: () -> Boolean = { false },
) : BlendAnalysisAccess {
    private val tickFlow = MutableStateFlow(0)
    private val statsFlow = MutableStateFlow(BlendAnalyzeStats(0, 0, 0, 0, 0))

    /** Растёт на каждое изменение очереди — повод перечитать. */
    val tick: StateFlow<Int> = tickFlow.asStateFlow()

    /** Сводка очереди: сколько готово, ждёт, считается, не вышло. */
    val stats: StateFlow<BlendAnalyzeStats> = statsFlow.asStateFlow()

    /** Трек по ref из очереди плеера, сета или пула; null — трека нет (анализ упадёт с `noTrack`). */
    @Volatile
    var trackOf: (String) -> Track? = { null }

    private val candidates = ConcurrentHashMap<String, Pair<Track, Int>>()

    fun canPrepareTempo(): Boolean = mayDownload() && !isOffline()

    internal fun networkChanged() {
        backend.networkChanged()
        if (!canPrepareTempo()) stitch?.second?.cancel()
        else queue.forgetFailures(BlendAnalysisError.OFFLINE.raw)
    }

    private fun trackForAnalysis(ref: String): Track? =
        trackOf(ref) ?: candidates[ref]?.first?.takeIf { canPrepareTempo() }

    /** The recommendation is present only while the shared, low-priority analysis request needs it. */
    suspend fun prepareTempo(track: Track): BlendAnalysis? {
        val available = peek(track.ref)
        if (available?.version == BLEND_ANALYSIS_VERSION || !canPrepareTempo()) return available
        val ref = track.ref
        candidates.compute(ref) { _, prior -> track to ((prior?.second ?: 0) + 1) }
        val owner = BlendAnalysisOwner.Tempo()
        val answer = queue.submit(ref, BlendAnalyzePriority.PARTY, owner)
        answer.invokeOnCompletion {
            candidates.computeIfPresent(ref) { _, entry ->
                if (entry.second > 1) entry.first to (entry.second - 1) else null
            }
        }
        return try {
            available ?: answer.await()
        } catch (e: CancellationException) {
            queue.detach(setOf(ref), owner)
            throw e
        }
    }

    private val queue = BlendAnalyzeQueue(backend.deps, scope, onChange = ::changed, limited = limited)
    private var followed = emptySet<String>()
    @Volatile private var stitch: Pair<String, Job>? = null

    /** Уже решали, склеивать ли трек заранее, — в эту сессию не повторять (и не листать папку на каждом тике). */
    private val stitchTried: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun changed() {
        statsFlow.value = queue.stats()
        tickFlow.update { it + 1 }
    }

    /** Поиск только читает локальные карты, не запускает загрузку трека или анализ. */
    internal suspend fun readForSearch(refs: List<String>) = kotlinx.coroutines.withContext(io) {
        queue.warm(refs)
    }

    override fun peek(ref: String): BlendAnalysis? = queue.peek(ref)

    /** Прочитать без ожидания. Устаревшая карта не должна мешать обновлению, когда вернулась сеть. */
    internal fun forPlayback(ref: String): BlendAnalysis? {
        val available = peek(ref)
        if (available?.version != BLEND_ANALYSIS_VERSION) queue.submit(ref, BlendAnalyzePriority.NOW, BlendAnalysisOwner.Playback)
        return available
    }

    /** Пара плеера меняется и на паузе. Снимать интерес можно сразу, начинать загрузки — только на тике. */
    internal fun follow(current: String?, next: String?, requestNew: Boolean = true) {
        val refs = setOfNotNull(current, next)
        if (refs != followed) {
            val dropped = followed - refs
            followed = refs
            if (dropped.isNotEmpty()) queue.detach(dropped, BlendAnalysisOwner.Playback)
        }
        stitch?.let { if (it.first !in refs || limited() || !canPrepareTempo()) it.second.cancel() }
        if (requestNew) for (ref in refs) forPlayback(ref)
    }

    override fun state(ref: String): BlendAnalysisState = queue.state(ref)

    fun failure(ref: String): String? = queue.failure(ref)

    fun stats(): BlendAnalyzeStats = queue.stats()

    /** Играет или следующий: анализ вперёд очереди пула. [done] — когда готов (null — не вышло). */
    fun request(ref: String, done: ((BlendAnalysis?) -> Unit)? = null): Deferred<BlendAnalysis?> =
        enqueue(ref, BlendAnalyzePriority.NOW, done)

    override fun requestLow(ref: String, done: (BlendAnalysis?) -> Unit) {
        val answer = queue.submit(ref, BlendAnalyzePriority.PARTY, BlendAnalysisOwner.Builder)
        scope.launch { done(answer.await()) }
    }

    override fun cancel(refs: List<String>) {
        queue.detach(refs.toSet(), BlendAnalysisOwner.Builder)
    }

    override fun party(refs: List<String>) {
        for (ref in refs) queue.submit(ref, BlendAnalyzePriority.PARTY, BlendAnalysisOwner.Party)
    }

    override fun endParty(refs: Set<String>) {
        queue.detach(refs, BlendAnalysisOwner.Party)
    }

    /** Сеть вернулась — сбойные из-за офлайна можно пробовать снова. */
    fun forgetFailures() {
        queue.forgetFailures()
    }

    private fun enqueue(ref: String, priority: BlendAnalyzePriority, done: ((BlendAnalysis?) -> Unit)?): Deferred<BlendAnalysis?> {
        val answer = queue.enqueue(ref, priority)
        if (done != null) scope.launch { done(answer.await()) }
        return answer
    }

    /**
     * Следующий трек со сведением: анализ есть, а склеенного файла нет — склеить заранее, чтобы дек сыграл файл
     * (`BlendStitchCache`). Пока анализа нет, склейку сделает сам анализ.
     */
    fun prefetchStitch(track: Track) {
        val ref = track.ref
        // по сотовой с «Только по Wi‑Fi» или в офлайне — не отмечаем: попробуем снова, когда сеть сменится
        if (!canPrepareTempo() || ref in stitchTried || queue.peek(ref) == null || !queue.beginPrefetch(ref)) return
        stitchTried.add(ref)
        // `hasFile` ходит по диску — не на главном потоке
        val task = scope.launch(io, start = CoroutineStart.LAZY) {
            val should = BlendStitchPlan.shouldPrefetch(
                ref = ref, durationMs = track.durationMs, offline = false, mayDownload = true,
                hasFile = backend.hasFile(ref), attempted = false,
            )
            if (should && canPrepareTempo()) backend.prefetchStitch(track)
        }
        stitch = ref to task
        task.invokeOnCompletion {
            if (it != null) stitchTried.remove(ref)
            stitch = null
            queue.endPrefetch()
        }
        task.start()
    }

    /** На старте приложения: стереть временные файлы анализа, что остались от убитого процесса (на IO). */
    fun cleanTemp(now: Long = System.currentTimeMillis()) {
        scope.launch(io) { backend.cleanTemp(now) }
    }

    /** Хранилище → «Сведение»: стереть анализы и склеенные файлы с диска и из памяти. */
    fun clear() {
        queue.reset()
        stitch?.second?.cancel()
        stitchTried.clear()
        scope.launch(io) { backend.clear() }
    }

    /** Остановить очередь вместе со скоупом (в приложении не нужно — живёт, пока живёт процесс). */
    fun close() {
        queue.close()
        stitch?.second?.cancel()
    }

    companion object {
        /**
         * Хаб приложения: файлы анализа — `filesDir/blend/analysis`, склеенные — `cacheDir/blend_stitch`, временные —
         * `cacheDir/blend_tmp`. [localFile] — скачанный или кэшированный файл трека.
         */
        fun create(
            filesDir: File,
            cacheDir: File,
            core: MusicCore,
            localFile: (String) -> File?,
            mayDownload: () -> Boolean,
            limited: () -> Boolean,
            censorYandex: () -> Boolean = { false },
        ): BlendAnalysisHub {
            lateinit var hub: BlendAnalysisHub
            val store = BlendAnalysisStore(
                directory = BlendAnalysisFiles.directory(filesDir),
                stitches = BlendStitchCache(File(cacheDir, STITCH_DIR)),
                tempDirectory = File(cacheDir, TEMP_DIR),
                sources = BlendAnalysisSources(
                    localFile = localFile,
                    stream = { track ->
                        val censor = censorYandex()
                        val result = core.playable(track, censorYandex = { censor },
                            routeCurrent = { censorYandex() == censor })
                        if (track.ref.startsWith("ym:") && censorYandex() != censor) throw CancellationException()
                        result.source
                    },
                    downloadSource = { ref -> core.downloadSource(ref) },
                    files = HttpFileDownloader(),
                ),
                trackOf = { ref -> hub.trackForAnalysis(ref) },
                mayDownload = mayDownload,
            )
            hub = BlendAnalysisHub(store, mayDownload = mayDownload, limited = limited)
            hub.cleanTemp()
            return hub
        }

        /**
         * Откуда брать трек по ref, когда плеер ещё не запущен: очередь (снимок сервиса), потом пул «Свести в сет», потом
         * сет-билдер. Ничего из этого не держит сервис.
         */
        fun lookup(
            queue: () -> List<Track>,
            party: (String) -> Track?,
            sets: (String) -> Track?,
        ): (String) -> Track? = { ref -> queue().firstOrNull { it.ref == ref } ?: party(ref) ?: sets(ref) }

        const val STITCH_DIR = "blend_stitch"
        const val TEMP_DIR = "blend_tmp"
    }
}
