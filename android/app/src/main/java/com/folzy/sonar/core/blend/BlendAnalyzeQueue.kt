package com.folzy.sonar.core.blend

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Очередь анализа сведения (docs/BLEND.md §4.1, §4.5) — порт `ios/Sonar/Core/Blend/BlendAnalyzeQueue.swift`
// ↔ `windows/src/player/blend/analyze-queue.ts`; менять во всех местах. Не больше двух треков одновременно,
// текущий и следующий — раньше пула сета, один трек не считается дважды. Сначала смотрим в хранилище (готовый
// анализ той же версии), нет — считаем и сохраняем. Не вышло — помним причину до `forgetFailures` (сеть вернулась),
// чтобы не долбить один и тот же трек на каждом тике.
// Чистая логика, без плеера и Android API: загрузка, расчёт и сохранение приходят снаружи (`BlendAnalyzeDeps`).
//
// Корутины вместо колбэков: `enqueue` — сразу, без ожидания, отдаёт `Deferred` (общий для всех, кто просил тот же
// трек); `request` — то же с ожиданием. Отмена ожидающего (`await`) задачу не трогает — она нужна остальным.
// Отмена самой очереди (`close()` или родительского скоупа) останавливает идущие расчёты, все ждущие получают null.
// Состояние защищено замком, а вызовы наружу (`deps`, `onChange`, запуск корутин) идут уже без него.

enum class BlendAnalyzePriority {
    /** Играет или следующий. */
    NOW,

    /** Пул «Свести в сет». */
    PARTY,
}

/** `READY` — есть, `PENDING` — считается, `FAILED` — не вышло (будет обычный кроссфейд), `NONE` — не просили. */
enum class BlendAnalysisState { READY, PENDING, FAILED, NONE }

class BlendAnalyzeDeps(
    /** Готовые анализы из хранилища — любой версии, отбор здесь. */
    val load: suspend (refs: List<String>) -> Map<String, BlendAnalysis>,
    /** Скачать, декодировать и посчитать. Исключение — «не вышло». */
    val compute: suspend (ref: String) -> BlendAnalysis,
    val save: suspend (BlendAnalysis) -> Unit,
)

data class BlendAnalyzeStats(val ready: Int, val waiting: Int, val running: Int, val failed: Int, val computed: Int)

/**
 * [parent] — скоуп, в котором идут расчёты (отмена скоупа останавливает очередь). [onChange] зовётся из любого
 * потока, без замка.
 */
class BlendAnalyzeQueue(
    private val deps: BlendAnalyzeDeps,
    parent: CoroutineScope,
    concurrency: Int = DEFAULT_CONCURRENCY,
    private val onChange: () -> Unit = {},
) {
    private class Entry(val ref: String, var priority: BlendAnalyzePriority) {
        val result = CompletableDeferred<BlendAnalysis?>()
        var generation = 0
    }

    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val limit = maxOf(1, concurrency)
    private val lock = Any()
    private val ready = HashMap<String, BlendAnalysis>()
    private val failed = HashMap<String, String>()
    private val waiting = ArrayList<Entry>()
    private val running = HashMap<String, Entry>()

    /** Растёт на `reset`: задачи старого поколения результат не записывают. */
    private var generation = 0
    private var computed = 0
    private var closed = false

    /** Готовый анализ из памяти, без ожидания. */
    fun peek(ref: String): BlendAnalysis? = synchronized(lock) { ready[ref] }

    /** Почему анализа нет (null — не падал). */
    fun failure(ref: String): String? = synchronized(lock) { failed[ref]?.takeUnless { ready.containsKey(ref) } }

    fun pending(ref: String): Boolean = synchronized(lock) { isPending(ref) }

    fun state(ref: String): BlendAnalysisState = synchronized(lock) {
        when {
            ready.containsKey(ref) -> BlendAnalysisState.READY
            isPending(ref) -> BlendAnalysisState.PENDING
            failed.containsKey(ref) -> BlendAnalysisState.FAILED
            else -> BlendAnalysisState.NONE
        }
    }

    fun stats(): BlendAnalyzeStats = synchronized(lock) {
        BlendAnalyzeStats(ready.size, waiting.size, running.size, failed.keys.count { it !in ready }, computed)
    }

    /** Анализ трека: из памяти, хранилища или посчитать. null — не вышло (причина — [failure]). */
    suspend fun request(ref: String, priority: BlendAnalyzePriority = BlendAnalyzePriority.NOW): BlendAnalysis? =
        enqueue(ref, priority).await()

    /** То же без ожидания: результат — в возвращённом `Deferred`. */
    fun enqueue(ref: String, priority: BlendAnalyzePriority = BlendAnalyzePriority.NOW): Deferred<BlendAnalysis?> {
        var answer: Deferred<BlendAnalysis?>? = null
        var started: List<Entry> = emptyList()
        synchronized(lock) {
            answer = lookup(ref, priority) ?: addJob(ref, priority).also { started = takeRunnable() }.result
        }
        launchAll(started)
        return answer!!
    }

    /** Поднять в память всё, что уже есть в хранилище (сет: план без ожидания каждого трека). */
    suspend fun warm(refs: List<String>) {
        val (missing, gen) = synchronized(lock) { refs.filter { !ready.containsKey(it) } to generation }
        if (missing.isEmpty()) return
        val requested = missing.toSet()
        val rows = deps.load(missing).filter { (ref, a) -> ref in requested && a.validFor(ref) }
        val changed = synchronized(lock) {
            if (closed || gen != generation) return
            var any = false
            for ((ref, a) in rows) {
                if (ready.containsKey(ref)) continue
                ready[ref] = a
                any = true
            }
            any
        }
        if (changed) onChange()
    }

    /** Сеть вернулась или файл появился — упавшие треки можно пробовать снова. */
    fun forgetFailures() {
        synchronized(lock) {
            if (failed.isEmpty()) return
            failed.clear()
        }
        onChange()
    }

    /**
     * Снять ещё не начатые фоновые (`PARTY`) задачи по этим трекам — закрыли сет-билдер: не качать сотни треков
     * зря (трафик и батарея). Идущие доработают, поднятые до `NOW` остаются. Снятые получают null.
     */
    fun cancel(refs: Set<String>) {
        val dropped = synchronized(lock) {
            val drop = waiting.filter { it.priority == BlendAnalyzePriority.PARTY && it.ref in refs }
            waiting.removeAll(drop.toSet())
            drop
        }
        dropped.forEach { it.result.complete(null) }
    }

    /** Хранилище очищено: память тоже. Идущие задачи доработают, но ничего не запишут. */
    fun reset() {
        val dropped = synchronized(lock) {
            generation += 1
            ready.clear()
            failed.clear()
            waiting.toList().also { waiting.clear() }
        }
        dropped.forEach { it.result.complete(null) }
        onChange()
    }

    /** Остановить очередь: идущие расчёты отменяются, все ждущие получают null, новые запросы — тоже null. */
    fun close() {
        scope.cancel()
        releaseAll()
    }

    // MARK: внутреннее

    private fun isPending(ref: String): Boolean = running.containsKey(ref) || waiting.any { it.ref == ref }

    /** Ответ без постановки в очередь, если он уже есть. Под замком. */
    private fun lookup(ref: String, priority: BlendAnalyzePriority): Deferred<BlendAnalysis?>? {
        val stored = ready[ref]
        if (closed) return completed(null)
        if (stored?.version == BLEND_ANALYSIS_VERSION || failed.containsKey(ref)) return completed(stored)
        running[ref]?.let { return it.result }
        val queued = waiting.firstOrNull { it.ref == ref } ?: return null
        if (priority == BlendAnalyzePriority.NOW && queued.priority == BlendAnalyzePriority.PARTY) promote(queued)
        return queued.result
    }

    /** Не `CompletableDeferred(null)`: с null выбирается перегрузка «родитель», и ответ не придёт никогда. */
    private fun completed(value: BlendAnalysis?): Deferred<BlendAnalysis?> =
        CompletableDeferred<BlendAnalysis?>().also { it.complete(value) }

    private fun addJob(ref: String, priority: BlendAnalyzePriority): Entry {
        val job = Entry(ref, priority)
        if (priority == BlendAnalyzePriority.NOW) waiting.add(firstParty(), job) else waiting.add(job)
        return job
    }

    private fun firstParty(): Int {
        val i = waiting.indexOfFirst { it.priority == BlendAnalyzePriority.PARTY }
        return if (i < 0) waiting.size else i
    }

    private fun promote(job: Entry) {
        waiting.remove(job)
        job.priority = BlendAnalyzePriority.NOW
        waiting.add(firstParty(), job)
    }

    /** Берёт из ожидающих столько, сколько влезает в лимит. Под замком. */
    private fun takeRunnable(): List<Entry> {
        val out = ArrayList<Entry>()
        while (!closed && running.size < limit && waiting.isNotEmpty()) {
            val job = waiting.removeAt(0)
            job.generation = generation
            running[job.ref] = job
            out.add(job)
        }
        return out
    }

    private fun launchAll(jobs: List<Entry>) {
        for (job in jobs) scope.launch { run(job) }
    }

    private suspend fun run(job: Entry) {
        try {
            val stored = loadStored(job.ref)
            if (stored?.version == BLEND_ANALYSIS_VERSION) {
                finish(job, stored, null)
                return
            }
            // Плеер читает peek без ожидания. Не отнимаем у него карту v1, пока обновление в работе.
            if (stored != null) {
                val published = synchronized(lock) {
                    !closed && job.generation == generation && ready.putIfAbsent(job.ref, stored) == null
                }
                if (published) onChange()
            }
            val analysis = deps.compute(job.ref)
            check(analysis.version == BLEND_ANALYSIS_VERSION && analysis.validFor(job.ref)) { "decode" }
            val current = synchronized(lock) {
                computed += 1
                !closed && job.generation == generation
            }
            if (current) saveQuietly(analysis)
            finish(job, analysis, null)
        } catch (e: CancellationException) {
            // Отменили нас (очередь закрыта) — задачу снимаем. Отмена изнутри расчёта (таймаут) — обычный сбой.
            if (!currentCoroutineContext().isActive) {
                withContext(NonCancellable) { abandon(job) }
                throw e
            }
            finish(job, null, e.message ?: e.toString())
        } catch (e: Exception) {
            finish(job, null, e.message ?: e.toString())
        }
    }

    /** Целая текущая или предыдущая карта из хранилища. Сбой чтения — считаем заново. */
    private suspend fun loadStored(ref: String): BlendAnalysis? =
        try {
            deps.load(listOf(ref))[ref]?.takeIf { it.validFor(ref) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    /** Кэш — не источник правды: не записался, анализ всё равно отдаём (следующий раз посчитаем заново). */
    private suspend fun saveQuietly(analysis: BlendAnalysis) {
        try {
            deps.save(analysis)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // см. комментарий выше
        }
    }

    private fun finish(job: Entry, analysis: BlendAnalysis?, failure: String?) {
        var started: List<Entry> = emptyList()
        val out = synchronized(lock) {
            running.remove(job.ref)
            val current = !closed && job.generation == generation
            var result = if (current) ready[job.ref] else null
            if (current && analysis != null) {
                ready[job.ref] = analysis
                result = analysis
            } else if (current && failure != null && failure != NO_TRACK_FAILURE) {
                // «нет трека» — временное: трека ещё не знают (сервис не запущен, сет не собран), не запоминаем
                failed[job.ref] = failure
            }
            started = takeRunnable()
            result
        }
        job.result.complete(out)
        onChange()
        launchAll(started)
    }

    /** Расчёт прервали: задача не упала, а снята. Если остановлена вся очередь — снять и остальных. */
    private fun abandon(job: Entry) {
        synchronized(lock) { running.remove(job.ref) }
        job.result.complete(null)
        if (!scope.isActive) releaseAll()
        onChange()
    }

    private fun releaseAll() {
        val all = synchronized(lock) {
            closed = true
            val jobs = waiting.toList() + running.values
            waiting.clear()
            running.clear()
            jobs
        }
        all.forEach { it.result.complete(null) }
    }

    companion object {
        const val DEFAULT_CONCURRENCY = 2

        /** Причина «трека по ref нет» (`BlendAnalysisError.NO_TRACK`): в `failed` не попадает, повтор разрешён. */
        const val NO_TRACK_FAILURE = "noTrack"
    }
}
