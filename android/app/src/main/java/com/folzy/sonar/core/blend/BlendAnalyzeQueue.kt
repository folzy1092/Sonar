package com.folzy.sonar.core.blend

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive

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

/** Один расчёт может одновременно понадобиться плееру, редактору, сету и нескольким рекомендациям. */
internal sealed class BlendAnalysisOwner {
    data object Editor : BlendAnalysisOwner()
    data object Playback : BlendAnalysisOwner()
    data object Builder : BlendAnalysisOwner()
    data object Party : BlendAnalysisOwner()
    class Tempo : BlendAnalysisOwner()
}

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
    private val limited: () -> Boolean = { false },
) {
    private class Entry(val ref: String, var priority: BlendAnalyzePriority) {
        val waiters = HashMap<BlendAnalysisOwner, CompletableDeferred<BlendAnalysis?>>()
        fun response(owner: BlendAnalysisOwner) = waiters.getOrPut(owner) { CompletableDeferred() }
        var task: Job? = null
        var generation = 0
    }

    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val limit = concurrency.coerceIn(1, DEFAULT_CONCURRENCY)
    private var prefetch: String? = null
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
    fun enqueue(ref: String, priority: BlendAnalyzePriority = BlendAnalyzePriority.NOW): Deferred<BlendAnalysis?> =
        submit(ref, priority, BlendAnalysisOwner.Editor)

    internal fun submit(
        ref: String, priority: BlendAnalyzePriority, owner: BlendAnalysisOwner,
    ): Deferred<BlendAnalysis?> {
        val answer = synchronized(lock) {
            lookup(ref, priority, owner)?.let { return it }
            addJob(ref, priority).response(owner)
        }
        pump()
        return answer
    }

    /** Склейка делит лимит с анализом. Пока она идёт, другой запрос того же трека ждёт. */
    internal fun beginPrefetch(ref: String): Boolean {
        if (limited()) return false
        return synchronized(lock) {
            if (closed || running.size >= limit || prefetch != null || isPending(ref) || waiting.isNotEmpty()) false
            else {
                prefetch = ref
                true
            }
        }
    }

    internal fun endPrefetch() {
        synchronized(lock) { prefetch = null }
        pump()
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
    fun forgetFailures(reason: String? = null) {
        synchronized(lock) {
            if (failed.isEmpty()) return
            if (reason == null) failed.clear()
            else if (!failed.entries.removeAll { it.value == reason }) return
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
        dropped.forEach { job -> job.waiters.values.forEach { it.complete(null) } }
    }

    /** Забираем только запрос данного потребителя. Общая работа нужна, пока остался хотя бы один. */
    internal fun detach(refs: Set<String>, owner: BlendAnalysisOwner) = removeRequests(refs, owner)

    fun reset() = removeRequests(null, null)

    private fun removeRequests(refs: Set<String>?, owner: BlendAnalysisOwner?) {
        val dropped = ArrayList<CompletableDeferred<BlendAnalysis?>>()
        val tasks = ArrayList<Job>()
        synchronized(lock) {
            if (owner == null) {
                generation++
                ready.clear()
                failed.clear()
            }
            for (entry in waiting + running.values) {
                if (refs != null && entry.ref !in refs) continue
                if (owner == null) {
                    dropped.addAll(entry.waiters.values)
                    entry.waiters.clear()
                } else dropped.add(entry.waiters.remove(owner) ?: continue)
                if (entry.waiters.isEmpty()) entry.task?.let { tasks.add(it) }
            }
            waiting.removeAll { it.waiters.isEmpty() }
        }
        tasks.forEach { it.cancel() }
        dropped.forEach { it.complete(null) }
        if (dropped.isNotEmpty() || owner == null) onChange()
    }

    /** Остановить очередь: идущие расчёты отменяются, все ждущие получают null, новые запросы — тоже null. */
    fun close() {
        scope.cancel()
        releaseAll()
    }

    // MARK: внутреннее

    private fun isPending(ref: String): Boolean = running.containsKey(ref) || waiting.any { it.ref == ref }

    /** Ответ без постановки в очередь, если он уже есть. Под замком. */
    private fun lookup(ref: String, priority: BlendAnalyzePriority, owner: BlendAnalysisOwner): Deferred<BlendAnalysis?>? {
        val stored = ready[ref]
        if (closed) return completed(null)
        if (stored?.version == BLEND_ANALYSIS_VERSION || failed.containsKey(ref)) return completed(stored)
        running[ref]?.takeIf { it.waiters.isNotEmpty() }?.let { return it.response(owner) }
        val queued = waiting.firstOrNull { it.ref == ref } ?: return null
        if (priority == BlendAnalyzePriority.NOW && queued.priority == BlendAnalyzePriority.PARTY) promote(queued)
        return queued.response(owner)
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

    /** Не освобождаем слот до выхода из декодера. Даже при A → B → A один ref не работает параллельно. */
    private fun pump() {
        val capacity = if (limited()) 1 else limit
        val jobs = synchronized(lock) {
            val out = ArrayList<Entry>()
            val slots = capacity - if (prefetch != null) 1 else 0
            while (!closed && running.size < slots) {
                val job = waiting.firstOrNull { it.ref !in running && it.ref != prefetch } ?: break
                waiting.remove(job)
                job.generation = generation
                running[job.ref] = job
                out.add(job)
            }
            out
        }
        for (job in jobs) {
            val task = scope.launch(start = CoroutineStart.LAZY) { run(job) }
            task.invokeOnCompletion { if (it != null) abandon(job) }
            val start = synchronized(lock) {
                job.task = task
                current(job)
            }
            if (start) task.start() else task.cancel()
        }
    }

    private fun current(job: Entry) = !closed && job.generation == generation &&
        running[job.ref] === job && job.waiters.isNotEmpty()

    private suspend fun run(job: Entry) {
        try {
            val stored = loadStored(job.ref)
            currentCoroutineContext().ensureActive()
            if (stored?.version == BLEND_ANALYSIS_VERSION) {
                finish(job, stored, null)
                return
            }
            // Плеер читает peek без ожидания. Не отнимаем у него карту v1, пока обновление в работе.
            if (stored != null) {
                val published = synchronized(lock) {
                    current(job) && ready.putIfAbsent(job.ref, stored) == null
                }
                if (published) onChange()
            }
            currentCoroutineContext().ensureActive()
            val analysis = deps.compute(job.ref)
            currentCoroutineContext().ensureActive()
            check(analysis.version == BLEND_ANALYSIS_VERSION && analysis.validFor(job.ref)) { "decode" }
            val current = synchronized(lock) {
                current(job).also { if (it) computed++ }
            }
            if (current) saveQuietly(analysis)
            finish(job, analysis, null)
        } catch (e: CancellationException) {
            // Отменили нас (очередь закрыта) — задачу снимаем. Отмена изнутри расчёта (таймаут) — обычный сбой.
            if (!currentCoroutineContext().isActive) throw e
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
        val out = synchronized(lock) {
            val current = current(job)
            running.remove(job.ref)
            var result = if (current) ready[job.ref] else null
            if (current && analysis != null) {
                ready[job.ref] = analysis
                result = analysis
            } else if (current && failure != null && failure != NO_TRACK_FAILURE) {
                // «нет трека» — временное: трека ещё не знают (сервис не запущен, сет не собран), не запоминаем
                failed[job.ref] = failure
            }
            result
        }
        job.waiters.values.forEach { it.complete(out) }
        onChange()
        pump()
    }

    /** Расчёт прервали: задача не упала, а снята. Если остановлена вся очередь — снять и остальных. */
    private fun abandon(job: Entry) {
        synchronized(lock) { running.remove(job.ref, job) }
        job.waiters.values.forEach { it.complete(null) }
        if (!scope.isActive) releaseAll() else pump()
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
        all.forEach { job -> job.waiters.values.forEach { it.complete(null) } }
    }

    companion object {
        const val DEFAULT_CONCURRENCY = 2

        /** Причина «трека по ref нет» (`BlendAnalysisError.NO_TRACK`): в `failed` не попадает, повтор разрешён. */
        const val NO_TRACK_FAILURE = "noTrack"
    }
}
