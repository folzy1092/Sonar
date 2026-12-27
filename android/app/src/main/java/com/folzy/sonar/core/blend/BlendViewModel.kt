package com.folzy.sonar.core.blend

import java.math.BigDecimal
import java.math.RoundingMode

// Что показывает кнопка сведения (docs/BLEND.md §10.1): имена видов и длин, карточка «Следующий переход» — порт
// `ios/Sonar/Core/Blend/BlendView.swift` ↔ `windows/src/player/blend/view.ts`; менять во всех местах и в тестах.
// Строки — русские ключи `t()`, переводит экран; здесь только выбор состояния и числа.

data class BlendKindText(val short: String, val name: String, val about: String)

object BlendView {
    fun kindText(type: BlendType): BlendKindText =
        when (type) {
            BlendType.AUTO -> BlendKindText("Авто", "Авто", "Сам выбирает вид под пару треков")
            BlendType.BASS -> BlendKindText("Бас", "Бас-свап", "Басы меняются местами на сильную долю")
            BlendType.FILTER -> BlendKindText(
                "Фильтр", "Фильтр", "Трек уходит в фильтр, следующий раскрывается из глухого",
            )
            BlendType.ECHO -> BlendKindText("Эхо", "Эхо", "Трек тонет в эхо, следующий входит на «раз»")
            BlendType.SMOOTH -> BlendKindText("Сведение::Плавно", "Плавный", "Длинное наложение без резких мест")
            BlendType.DROP -> BlendKindText("Дроп", "На дроп", "Короткий разгон и сразу дроп следующего")
        }

    fun kindText(kind: BlendKind): BlendKindText = kindText(BlendType.fromRaw(kind.raw) ?: BlendType.AUTO)

    fun lengthText(sec: Double): String =
        when (sec.toInt()) {
            6 -> "Коротко"
            16 -> "Длинно"
            else -> "Норм"
        }

    /** Подпись на самой кнопке: включено — короткое имя вида, иначе пусто (значок). */
    fun buttonLabel(on: Boolean, type: BlendType): String = if (on) kindText(type).short else ""

    /** Фаза контроллера для отладочной карточки (`debug-view.ts` `PHASE_TEXT`). */
    fun phaseText(phase: BlendPhase): String =
        when (phase) {
            BlendPhase.IDLE -> "Отладка::нет"
            BlendPhase.PLANNED -> "Отладка::готов"
            BlendPhase.PREROLLING -> "Отладка::прогрев"
            BlendPhase.RUNNING -> "Отладка::идёт"
            BlendPhase.PROMOTING -> "Отладка::доводка"
            BlendPhase.FALLBACK -> "Отладка::кроссфейд"
        }

    /** «128.0 BPM · 0.91 · 8A · 0.34 · −9.8 LUFS» — одни числа, переводить нечего. */
    fun analysisLine(a: BlendAnalysis): String {
        val key = if (a.key == null) "—" else "${BlendCamelot.name(a.key)} · ${fixed(a.keyConf, 2)}"
        return "${fixed(a.bpm, 1)} BPM · ${fixed(a.bpmConf, 2)} · $key · ${minus(a.loudness, 1)} LUFS"
    }

    /** Число с настоящим минусом: «−9.8» (минус у нуля не пишем). */
    fun minus(v: Double, digits: Int = 0): String {
        val s = fixed(kotlin.math.abs(v), digits)
        return if (v < 0 && s.toDoubleOrNull() != 0.0) "−$s" else s
    }

    /** Как `%.Nf` в C: точное двоичное значение, ничья — к чётному. */
    fun fixed(v: Double, digits: Int): String {
        if (v.isNaN()) return "nan"
        if (v.isInfinite()) return if (v > 0) "inf" else "-inf"
        return BigDecimal(v).setScale(digits, RoundingMode.HALF_EVEN).toPlainString()
    }

    data class CardInput(
        val on: Boolean,
        val repeatOne: Boolean,
        /** Играющий и следующий треки. */
        val a: String?,
        val b: String?,
        val stateA: BlendAnalysisState,
        val stateB: BlendAnalysisState,
        /** Для пары не нашлось плана или B не загрузился. */
        val failed: Boolean,
        val next: BlendNext?,
        val anA: BlendAnalysis?,
        val anB: BlendAnalysis?,
        /** Своя скорость A: длина перехода в секундах — уже с ней. */
        val rateA: Double,
    )

    data class PlanCard(
        val kind: BlendKind,
        val sync: Boolean,
        val variant: String? = null,
        /** Длина перехода, с (одна цифра после запятой). */
        val sec: Double,
        val rank: Int,
        val total: Int,
        /** Где A уходит и откуда входит B, мс файла. */
        val outMs: Double,
        val inMs: Double,
        val tempoA: Int,
        val tempoB: Int,
        val keyA: String?, val keyB: String?,
        val endAMs: Double, val overlapMs: Double?, val reason: BlendTimingReason?,
    )

    sealed class Card {
        data object Off : Card()
        data object Idle : Card()
        data object RepeatOne : Card()
        data object Last : Card()
        data object Counting : Card()
        data object NoAnalysis : Card()
        data object NoPlan : Card()
        data object Waiting : Card()
        data class Plan(val card: PlanCard) : Card()

        /** Строка состояния без плана (null — у `Off` и `Plan` её нет). */
        val stateText: String?
            get() = when (this) {
                Idle -> "Ничего не играет"
                RepeatOne -> "Повтор трека — сведение не работает"
                Last -> "Последний трек — перехода не будет"
                Counting -> "Считаю следующий трек…"
                NoAnalysis -> "Нет анализа — будет кроссфейд"
                NoPlan -> "Нет подходящего момента — будет кроссфейд"
                Waiting -> "Подбираю момент…"
                Off, is Plan -> null
            }
    }

    /**
     * Почему у трека нет анализа — ключ `t()` для шторки. `BlendAnalyzeQueue.failure` хранит текст ошибки:
     * у `BlendAnalysisError` это имя случая, у остального — что угодно (сеть, сервис).
     */
    fun failureText(raw: String): String =
        when (raw) {
            "hls" -> "Поток этого сервиса не разобрать"
            "offline" -> "Офлайн — у трека нет своего файла"
            "tooBig", "tooLong" -> "Трек слишком длинный для анализа"
            "decode" -> "Не удалось прочитать звук трека"
            "noTrack" -> "Трек пропал из очереди"
            else -> "Не удалось скачать трек для анализа"
        }

    fun card(c: CardInput): Card {
        if (!c.on) return Card.Off
        val a = c.a ?: return Card.Idle
        if (c.repeatOne) return Card.RepeatOne
        val b = c.b ?: return Card.Last
        if (c.failed) return Card.NoPlan
        if (c.stateA == BlendAnalysisState.FAILED || c.stateB == BlendAnalysisState.FAILED) return Card.NoAnalysis
        val n = c.next
        val anA = c.anA
        val anB = c.anB
        if (n != null && n.from == a && n.to == b && anA != null && anB != null) {
            return Card.Plan(planCard(n, anA, anB, c.rateA))
        }
        if (c.stateA != BlendAnalysisState.READY || c.stateB != BlendAnalysisState.READY) return Card.Counting
        return Card.Waiting
    }

    private fun planCard(n: BlendNext, anA: BlendAnalysis, anB: BlendAnalysis, rateA: Double): PlanCard {
        val p = n.plan
        return PlanCard(
            variant = when {
                p.phraseEndBar != null -> "Последняя фраза"
                p.naturalBreak == true -> "Пауза и удар"
                p.ambientTrim != null -> "Длинный переход"
                else -> null
            },
            kind = p.kind,
            sync = p.sync,
            sec = BlendMath.jsRound((n.durationMs ?: (p.bars.toDouble() * BlendPlanner.barMs(anA) / maxOf(rateA, 0.01))) / 100) / 10,
            rank = n.rank,
            total = n.total,
            outMs = p.outMs,
            inMs = p.inMs,
            tempoA = BlendMath.jsRoundInt(p.tempoA),
            tempoB = BlendMath.jsRoundInt(p.tempoB),
            keyA = anA.key?.takeIf { it in 0..23 }?.let(BlendCamelot::name),
            keyB = anB.key?.takeIf { it in 0..23 }?.let(BlendCamelot::name),
            endAMs = p.endAMs, overlapMs = n.overlapMs, reason = p.timingReason,
        )
    }
}
