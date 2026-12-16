package com.folzy.sonar.core.blend

import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

// Журнал переходов сведения (docs/BLEND_DIAG.md, 1.0.1): формат строк, ID перехода, снимок дека и монитор звукового
// тракта (`BlendRenderWatch`). Один формат на ПК, iPhone и Android — менять в трёх местах: iPhone `BlendTrace.swift`,
// ПК `windows/src/player/blend/trace.ts`, здесь. Строки идут в `Log.i` (их читает «Отправить журнал», `ReportLog`).
// Токенов и ссылок потока здесь нет — только ref трека. Без Android: гоняется в юнит-тестах.

/** Что известно о деке в момент события. Нет данных — null, в строке будет «нет». */
data class BlendDeckSnapshot(
    val title: String? = null,
    val artist: String? = null,
    /** null — в деке нет трека перехода (`state=none` / `released`). */
    val ref: String? = null,
    /** Трек играет из резерва — через какой сервис. */
    val via: ServiceID? = null,
    val bpm: Double? = null,
    val pos: Double? = null,
    val dur: Double? = null,
    val rate: Double? = null,
    val vol: Double? = null,
    /** `playing`, `paused`, `waiting(<причина>)`, `buffering`, `stopped`, `released`, `none`. */
    val state: String = "none",
    /** Дек реально играет (для `decks=`). */
    val playing: Boolean = false,
)

object BlendTrace {
    private val seq = AtomicInteger(0)

    /** ID перехода: `t<число>-<4 hex>` (счётчик процесса + случайный хвост). */
    fun newId(): String = "t${seq.incrementAndGet()}-" + Random.nextInt(0x1000, 0x10000).toString(HEX_RADIX)

    /** Источник по префиксу ref: `SoundCloud sc:123`; ref без известного префикса — как есть. */
    fun source(ref: String): String {
        val id = ServiceRegistry.serviceOf(ref) ?: return ref
        return "${name(id)} $ref"
    }

    fun name(id: ServiceID): String = when (id) {
        ServiceID.Sc -> "SoundCloud"
        ServiceID.Ym -> "Yandex Music"
        ServiceID.Sp -> "Spotify"
        ServiceID.Yt -> "YouTube Music"
        ServiceID.Vk -> "VK"
        ServiceID.Local -> "Файл"
    }

    /** `op=<мс>` в начале [extra] (контроллер кладёт длительность операции туда) → (мс, остаток). Нет — 0. */
    fun splitOp(extra: String): Pair<Int, String> {
        if (!extra.startsWith("op=")) return 0 to extra
        val body = extra.substring(3)
        val digits = body.takeWhile { it in '0'..'9' }
        val op = digits.toIntOrNull() ?: return 0 to extra
        return op to body.substring(digits.length).trimStart(' ')
    }

    /** `"Название" — Исполнитель [SoundCloud sc:123] bpm=128.0 pos=61.20/184.00 rate=1.067 vol=0.84 state=playing`. */
    fun describe(s: BlendDeckSnapshot): String {
        val ref = s.ref ?: return "state=${s.state}"
        fun clean(text: String) = text.replace("|", "/").replace("\n", " ")
        val out = StringBuilder()
        out.append(s.title?.let { "\"${clean(it)}\"" } ?: "title=нет")
        out.append(" — ").append(s.artist?.let(::clean) ?: "artist=нет")
        out.append(" [").append(source(ref)).append(s.via?.let { " via ${name(it)}" } ?: "").append(']')
        out.append(" bpm=").append(s.bpm?.let { fmt("%.1f", it) } ?: "нет")
        val pos = s.pos
        if (pos != null) {
            out.append(" pos=").append(fmt("%.2f", pos)).append('/').append(s.dur?.let { fmt("%.2f", it) } ?: "нет")
        } else {
            out.append(" pos=нет")
        }
        out.append(" rate=").append(s.rate?.let { fmt("%.3f", it) } ?: "нет")
        out.append(" vol=").append(s.vol?.let { fmt("%.2f", it) } ?: "нет")
        out.append(" state=").append(s.state)
        return out.toString()
    }

    /** `BLEND <EVENT> id=<tid> +<ms> op=<ms> active=<A|B>→<A|B> decks=<n> | A: <deck> | B: <deck> [| <extra>]`. */
    fun line(
        event: String,
        id: String,
        sinceMs: Int,
        opMs: Int,
        activeBefore: String,
        activeAfter: String,
        decks: Int,
        a: String,
        b: String,
        extra: String,
    ): String {
        val out = StringBuilder("BLEND $event id=$id +$sinceMs op=$opMs active=$activeBefore→$activeAfter decks=$decks")
        out.append(" | A: ").append(a).append(" | B: ").append(b)
        if (extra.isNotEmpty()) out.append(" | ").append(extra)
        return out.toString()
    }

    /** Числа в журнале — всегда с точкой, как на iPhone и ПК. */
    fun fmt(pattern: String, value: Double): String = String.format(Locale.ROOT, pattern, value)

    private const val HEX_RADIX = 16
}

/**
 * Бюджет байт строк сведения на сессию процесса: журнал (`ReportLog.LOG_MAX`, 480 КБ) делят с ошибками и сбоями, поэтому
 * сведению — не больше половины. Исчерпан — «шумные» строки не пишем, важные (их мало) пишем всегда.
 */
class BlendLogBudget(private val maxBytes: Int = DEFAULT_BYTES) {
    private var spent = 0

    val exhausted: Boolean get() = spent >= maxBytes

    /** Записана строка длиной [bytes] байт. */
    fun charge(bytes: Int) {
        spent += bytes
    }

    companion object {
        /** Половина `ReportLog.LOG_MAX`. */
        const val DEFAULT_BYTES = 240 * 1024

        /** Один на процесс: сервис и его деки могут пересоздаться, а журнал — один. */
        val process = BlendLogBudget()

        /** Приставка logcat и разделитель к каждой строке сверх её текста. */
        const val LINE_OVERHEAD = 40

        /** Размер строки в журнале, байт. */
        fun sizeOf(line: String): Int = line.toByteArray(Charsets.UTF_8).size + LINE_OVERHEAD
    }
}

/**
 * Ограничитель шума в журнале: не больше [perSec] «шумных» строк в секунду (окно считает только их — важные бюджет окна
 * не едят), и пока не исчерпан [budget] байт на сессию. Важные события идут всегда.
 */
class BlendLogLimiter(private val perSec: Int = 10, private val budget: BlendLogBudget = BlendLogBudget.process) {
    private var windowStart = Double.NEGATIVE_INFINITY
    private var inWindow = 0
    private var dropped = 0

    /** Сколько шумных строк выкинуто с прошлой записанной; обнуляется при чтении. */
    fun takeDropped(): Int = dropped.also { dropped = 0 }

    /** true — строку писать. [noisy] — прогресс, остановки, дыры звука; остальное — важное, не режется. */
    fun allow(now: Double, noisy: Boolean): Boolean {
        if (!noisy) return true
        if (budget.exhausted) {
            dropped += 1
            return false
        }
        if (now - windowStart >= 1.0) {
            windowStart = now
            inWindow = 0
        }
        inWindow += 1
        if (inWindow > perSec) {
            dropped += 1
            return false
        }
        return true
    }

    /** Строка записана: [bytes] — её размер (`BlendLogBudget.sizeOf`). */
    fun charge(bytes: Int) = budget.charge(bytes)
}

/**
 * Монитор звукового тракта одного дека, на главном потоке (`AUDIO_GRAPH_RESET`): звуковой поток считает сбросы цепочки
 * (`BlendDeckDsp.flush` / `prepare`), главный раз в тик забирает счётчик. Сброс — не дыра, если мы сами перематывали дек
 * или ставили трек (`noteSeek`): тогда он ожидаем. Остальное — «посреди игры без перемотки» — пишем: так видна запись
 * `PlaybackParameters` на играющем деке.
 */
class BlendRenderWatch {
    private var seen = 0
    private var known = false
    private var notPlayingAt = Double.NEGATIVE_INFINITY
    private var seekAt = Double.NEGATIVE_INFINITY

    /** Дек перемотали или поставили в него трек: сброс цепочки сразу после этого — норма. */
    fun noteSeek(now: Double) {
        seekAt = now
    }

    /** Деку забирать нечего (нет дека): помним только паузу. */
    fun skip(playing: Boolean, now: Double) {
        known = false
        if (!playing) notPlayingAt = now
    }

    /**
     * [resets] — суммарный счётчик сбросов с запуска дека. Возвращает, сколько сбросов случилось посреди игры:
     * дек играл без перерыва не меньше [QUIET_SEC] и без перемотки.
     */
    fun resetsMidPlay(resets: Int, playing: Boolean, now: Double): Int {
        if (!playing || !known) notPlayingAt = now
        if (!known) {
            known = true
            seen = resets
            return 0
        }
        val delta = resets - seen
        seen = resets
        if (delta <= 0) return 0
        if (!playing || now - notPlayingAt < QUIET_SEC || now - seekAt < SEEK_SLACK_SEC) return 0
        return delta
    }

    companion object {
        /** Дек играл без перерыва не меньше стольких секунд. */
        const val QUIET_SEC = 0.2

        /** Сброс в течение стольких секунд после перемотки — ожидаем (тик 50 мс видит его с опозданием). */
        const val SEEK_SLACK_SEC = 0.5
    }
}
