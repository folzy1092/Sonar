package com.folzy.sonar.core.blend

import java.math.BigDecimal
import java.math.RoundingMode

// Названия видов и данные диагностики.
data class BlendKindText(val name: String, val about: String)

object BlendView {
    fun kindText(type: BlendType): BlendKindText =
        when (type) {
            BlendType.AUTO -> BlendKindText("Авто", "Сам выбирает вид под пару треков")
            BlendType.BASS -> BlendKindText("Бас-свап", "Басы меняются местами на сильную долю")
            BlendType.FILTER -> BlendKindText(
                "Фильтр", "Трек уходит в фильтр, следующий раскрывается из глухого",
            )
            BlendType.ECHO -> BlendKindText("Эхо", "Трек тонет в эхо, следующий входит на «раз»")
            BlendType.SMOOTH -> BlendKindText("Плавный", "Длинное наложение без резких мест")
            BlendType.DROP -> BlendKindText("На дроп", "Короткий разгон и сразу дроп следующего")
        }

    fun kindText(kind: BlendKind): BlendKindText = kindText(BlendType.fromRaw(kind.raw) ?: BlendType.AUTO)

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
}
