package com.folzy.sonar.core.blend

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

// Оценки переходов (docs/BLEND.md §8) — порт `ios/Sonar/Core/Blend/BlendRatings.swift` ↔ `ratings.svelte.ts`;
// менять во всех местах и в тестах: после перехода минуту висит 👍/👎, ответ пишется один раз, баланс видов —
// среднее оценок за 60 дней (`blend_rate` / `blend_balance` на ПК). Хранения здесь нет: записи приходят в
// конструктор, запись на диск — функция `write` (JSON-вид записи — как на iPhone и ПК), подключит хозяин.
// Всё зовётся с одного потока (главного).

/** Отложенный вызов на корутине: для движка и оценок; тесты подставляют свой. */
class BlendCoroutineTimer(scope: CoroutineScope, sec: Double, run: () -> Unit) : BlendTimer {
    private var job: Job? = scope.launch {
        delay((maxOf(0.0, sec) * 1000).toLong())
        run()
    }

    override fun cancel() {
        job?.cancel()
        job = null
    }
}

@Serializable
data class BlendRatingEntry(
    val from: String,
    val to: String,
    val kind: BlendKind,
    /** 1 — 👍, -1 — 👎. */
    val score: Int,
    /** Миллисекунды с 1970. */
    val at: Long,
)

/** Вопрос «Как прошлый переход?» глазами экрана: о каком переходе и что ответили (iOS читает `ask` / `answer` через `@Observable`). */
data class BlendRatingView(val ask: BlendDone? = null, val answer: Int? = null) {
    /** Ждёт ответа: на кнопке сведения горит точка. */
    val waiting: Boolean get() = ask != null && answer == null
}

object BlendRatingMath {
    /** Средняя оценка каждого вида с `sinceMs`; вида без оценок в ответе нет. */
    fun balance(entries: List<BlendRatingEntry>, sinceMs: Long): Map<BlendKind, Double> {
        val total = HashMap<BlendKind, Int>()
        val count = HashMap<BlendKind, Int>()
        for (e in entries) {
            if (e.at < sinceMs) continue
            total[e.kind] = (total[e.kind] ?: 0) + e.score
            count[e.kind] = (count[e.kind] ?: 0) + 1
        }
        return total.mapValues { (kind, sum) -> sum.toDouble() / (count[kind] ?: 1).toDouble() }
    }
}

class BlendRatings(
    saved: List<BlendRatingEntry> = emptyList(),
    /** Часы, мс с 1970. */
    private val now: () -> Long = { System.currentTimeMillis() },
    /** Отложенный вызов; тесты подставляют ручной. */
    private val after: (sec: Double, run: () -> Unit) -> BlendTimer,
    /** Запись на диск; false — не вышло (ответ сбрасывается, можно ответить ещё раз). */
    private val write: (List<BlendRatingEntry>) -> Boolean = { true },
) {
    /** Баланс видов для планировщика (`BlendSettings.ratings`). */
    var balance: Map<BlendKind, Double> = emptyMap()
        private set

    /** Переход, о котором спрашиваем; null — строки 👍/👎 нет. */
    var ask: BlendDone? = null
        private set

    /** Ответ на текущий вопрос. */
    var answer: Int? = null
        private set

    /** Оценка записалась — суточная сводка дописывает её в запись перехода (`TelemetryLive`). */
    var onRated: ((BlendDone, Int) -> Unit)? = null

    private var entries: List<BlendRatingEntry> = saved
    private var closer: BlendTimer? = null
    private val viewFlow = MutableStateFlow(BlendRatingView())

    /** То же, что [ask] и [answer], но наблюдаемое: экран подписывается на него. */
    val view: StateFlow<BlendRatingView> = viewFlow.asStateFlow()

    init {
        reload()
    }

    /** Переход случился — спросить минуту. */
    fun open(done: BlendDone) {
        closer?.cancel()
        ask = done
        answer = null
        publish()
        closer = after(WINDOW_SEC) { close() }
    }

    fun close() {
        closer?.cancel()
        closer = null
        ask = null
        answer = null
        publish()
    }

    /** 👍 (1) или 👎 (-1) — один раз на переход. */
    fun rate(score: Int) {
        val current = ask ?: return
        if (answer != null || (score != 1 && score != -1)) return
        answer = score
        publish()
        val stamp = now()
        val since = stamp - DAYS * DAY_MS
        val next = entries.filter { it.at >= since } + BlendRatingEntry(current.from, current.to, current.kind, score, stamp)
        if (!write(next)) {
            answer = null
            publish()
            return
        }
        entries = next
        reload()
        onRated?.invoke(current, score)
    }

    /** Оценки стёрты (Хранилище → «Сведение»). */
    fun clear() {
        entries = emptyList()
        write(entries)
        reload()
    }

    private fun publish() {
        viewFlow.value = BlendRatingView(ask, answer)
    }

    private fun reload() {
        balance = BlendRatingMath.balance(entries, now() - DAYS * DAY_MS)
    }

    companion object {
        /** Сколько висит вопрос после перехода. */
        const val WINDOW_SEC = 60.0

        /** За сколько дней считается баланс и хранятся оценки. */
        const val DAYS = 60
        private const val DAY_MS = 86_400_000L
    }
}
