package com.folzy.sonar.features.player.blend

import androidx.annotation.DrawableRes
import com.folzy.sonar.R
import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendAnalysisState
import com.folzy.sonar.core.blend.BlendCamelot
import com.folzy.sonar.core.blend.BlendDone
import com.folzy.sonar.core.blend.BlendNext
import com.folzy.sonar.core.blend.BlendPhase
import com.folzy.sonar.core.blend.BlendPrefs
import com.folzy.sonar.core.blend.BlendRatingView
import com.folzy.sonar.core.blend.BlendTimingReason
import com.folzy.sonar.core.blend.BlendType
import com.folzy.sonar.core.blend.BlendView
import com.folzy.sonar.core.blend.ModeValues
import com.folzy.sonar.core.blend.SetResult
import com.folzy.sonar.core.blend.TransitionMode
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.blend.TimedSet
import com.folzy.sonar.ui.format.tn
import com.folzy.sonar.ui.format.tracksCount
import kotlin.math.abs
import kotlin.math.roundToInt

// Что показывают листы сведения, без Compose — чтобы гонять в JVM-тесте. Порт логики `BlendSheet.swift`,
// `SetBuilderSheet.swift`, `BlendSettingsCard.swift` и выбора «Переход между треками» (`AudioSettingsView.swift`) iPhone ↔
// `BlendButton.svelte` / `BlendDebug.svelte` на ПК; **менять во всех местах.** Строки — русские ключи `t()`, те же, что на
// iPhone и ПК. Что в карточке «Следующий переход» — `BlendView.card` (ядро), здесь — как её показать.

object BlendScreensLogic {
    /** Подпись у неактивного управления сведением (флаг `blend`, `core/flags/RemoteFlags.kt`). */
    fun remoteOffNote(): String = t("Сведение временно отключено. Ваша настройка сохранится.")

    // MARK: - «Следующий переход»

    /** Показываем только данные подготовленной пары; отсутствующий тон не заменяем прочерком. */
    data class PlanLines(val head: String, val route: String, val detail: List<String>)

    fun planLines(plan: BlendView.PlanCard, fromTitle: String, toTitle: String): PlanLines {
        val head = listOf(
            t(BlendView.kindText(plan.kind).name), if (plan.sync) t("бит в бит") else t("Без синхронизации"),
            t("{n} с", mapOf("n" to number(plan.sec))),
            t("момент {rank} из {total}", mapOf("rank" to plan.rank.toString(), "total" to plan.total.toString())),
        ).joinToString(" · ")
        val startB = t("с {time}", mapOf("time" to time(plan.inMs)))
        val route = "$fromTitle: ${time(plan.outMs)}–${time(plan.endAMs)}\n$toTitle: $startB"
        val detail = buildList {
            plan.overlapMs?.takeIf { it > 0 }?.let {
                add(t("Звучат вместе") + ": " + t("{n} с", mapOf("n" to number((it / 100).roundToInt() / 10.0))))
            }
            plan.reason?.let { add(t(when (it) {
                BlendTimingReason.AFTER_VOCAL -> "После вокала"
                BlendTimingReason.BEFORE_FADE -> "До затухания"
                BlendTimingReason.REQUESTED_START -> "По выбранному времени"
            })) }
            if (plan.tempoA > 0 && plan.tempoB > 0) add(t("Темп треков") + ": ${plan.tempoA} / ${plan.tempoB} BPM")
            if (plan.keyA != null && plan.keyB != null) {
                add(t("Тональности") + ": ${plan.keyA} / ${plan.keyB}")
            } else {
                (plan.keyA ?: plan.keyB)?.let { key ->
                    add(t("Тональность «{track}»", mapOf("track" to if (plan.keyA != null) fromTitle else toTitle)) + ": $key")
                }
            }
        }
        return PlanLines(head, route, detail)
    }

    /** `%g` как на iPhone: «6», «7.5». */
    fun number(value: Double): String = if (value % 1.0 == 0.0) value.toLong().toString() else value.toString()

    /** Секунды из миллисекунд файла: «m:ss». */
    fun time(ms: Double): String {
        val sec = if (ms.isFinite()) (ms / MS_IN_SEC).toInt().coerceAtLeast(0) else 0
        return "${sec / SEC_IN_MIN}:${(sec % SEC_IN_MIN).toString().padStart(2, '0')}"
    }

    /** Какие кнопки под карточкой: [retry] вместо «Другой момент» — когда у трека нет анализа. */
    data class CardButtons(val retry: Boolean, val canSwap: Boolean, val canPreview: Boolean)

    /**
     * «Другой момент» работает, когда в топе планировщика есть из чего выбирать; «К переходу» — когда переход спланирован и
     * ещё не идёт (`BlendController.previewAtMs` != null: есть пара и она не началась).
     */
    fun cardButtons(card: BlendView.Card, planned: Boolean, running: Boolean): CardButtons =
        CardButtons(
            retry = card == BlendView.Card.NoAnalysis,
            canSwap = card is BlendView.Card.Plan && card.card.total >= 2,
            canPreview = planned && !running,
        )

    fun stateLine(card: BlendView.Card): String? = card.stateText?.let { t(it) }

    /** Причины сбоя анализа играющего и следующего (без повторов): человеческая фраза и сырой текст для Dev. */
    data class Failure(val text: String, val raw: String)

    fun failures(raws: List<String?>): List<Failure> =
        raws.filterNotNull().distinct().map { Failure(t(BlendView.failureText(it)), it) }

    // MARK: - Оценка прошлого перехода

    data class RateRow(val kindName: String, val chosen: Int?)

    /** Строка «Как прошлый переход?» — пока вопрос открыт (минуту после перехода). */
    fun rateRow(view: BlendRatingView): RateRow? {
        val ask: BlendDone = view.ask ?: return null
        return RateRow(t(BlendView.kindText(ask.kind).name), view.answer)
    }

    fun rateDescription(score: Int): String = if (score > 0) t("Хороший переход") else t("Плохой переход")

    // MARK: - Вид, длина, срез

    fun kindName(type: BlendType): String = t(BlendView.kindText(type).name)

    /** Значок вида — как `icon(_:)` в `BlendSettingsCard.swift`. */
    @DrawableRes
    fun kindIcon(type: BlendType): Int =
        when (type) {
            BlendType.AUTO -> R.drawable.ic_crossfade
            BlendType.BASS -> R.drawable.ic_volume
            BlendType.FILTER -> R.drawable.ic_filter
            BlendType.ECHO -> R.drawable.ic_wave_line
            BlendType.SMOOTH -> R.drawable.ic_wave
            BlendType.DROP -> R.drawable.ic_bolt
        }

    fun kindAbout(type: BlendType): String = t(BlendView.kindText(type).about)

    fun lengthName(sec: Double): String = t(BlendView.lengthText(sec))

    /** Подпись «Можно срезать» и подсвечена ли она (рекомендуемые 16 с). */
    data class CutLabel(val text: String, val recommended: Boolean)

    fun cutLabel(cutSec: Double): CutLabel {
        val params = mapOf("n" to cutSec.toInt().toString())
        val recommended = cutSec == BlendPrefs.CUT_RECOMMENDED_SEC
        return CutLabel(if (recommended) t("{n} с, рекомендуется", params) else t("{n} с", params), recommended)
    }

    // MARK: - Сет из очереди

    /** Кнопка «Свести в сет» / «Закончить сет»: [enabled] — идёт сет или в очереди хотя бы два трека; [startName] — название сета. */
    data class PartyButton(val active: Boolean, val enabled: Boolean, val title: String, val startName: String)

    fun partyButton(active: Boolean, queueSize: Int, contextTitle: String?): PartyButton =
        PartyButton(
            active = active,
            enabled = active || queueSize >= MIN_SET_TRACKS,
            title = if (active) t("Закончить сет") else t("Свести в сет"),
            startName = contextTitle?.takeIf { it.isNotEmpty() } ?: t("Очередь"),
        )

    /** Сведение включено: настройка `audio.blend` или идёт сет (сет сводит и при выключенной настройке). */
    fun isOn(enabled: Boolean, partyTitle: String?, context: String?): Boolean = enabled || (partyTitle != null && partyTitle == context)

    /**
     * Замок Sonar Deep закрыт: без подписки при включённых пределах (и в «Тест Free») сведение не звучит. Волна в
     * фиксированном темпе (`fixedTempo`) — не сведение Deep, замок её не касается (`blendLocked` в `BlendSheet.swift`).
     */
    fun blendLocked(deepLocked: Boolean, fixedTempo: Boolean): Boolean = deepLocked && !fixedTempo

    /** Что показывает тумблер: включённая настройка при закрытом замке выглядит выключенной (она цела, но не звучит). */
    fun shownOn(on: Boolean, locked: Boolean): Boolean = on && !locked

    /** Включатель «Сведение» выключили — идущий сет кончается (на iPhone `if !on, party.isActive { party.end() }`). */
    fun endsPartyWhenOff(on: Boolean, partyActive: Boolean): Boolean = !on && partyActive

    // MARK: - Лист сета

    /** Время одного прохода. Сравнение с суммой без переходов показывает возможное расхождение. */
    fun forecastLines(forecast: TimedSet, minutes: Int, warnOrder: Boolean): List<String> = buildList {
        fun clock(ms: Double) = time(abs(ms) + 500)
        fun label(key: String, ms: Double) = t(key, mapOf("time" to clock(ms)))
        fun signed(ms: Double) = (if (ms < 0) "−" else "+") + clock(ms)
        val next = forecast.nextMs
        if (forecast.result.rows.isEmpty()) {
            add(if (next != null) label("Самый короткий трек длится {time}. Выбери сет подлиннее.", next)
                else t("Нет доступных треков с известной длительностью."))
        } else {
            val left = label("Осталось {time}", forecast.remainingMs)
            add("≈ ${clock(forecast.durationMs)} · ${tracksCount(forecast.result.rows.size)} · $left")
            add(buildList {
                add(label("Внахлёст {time}", forecast.overlapMs))
                add(label("Срезы {time}", forecast.skippedMs))
                if (abs(forecast.tempoMs) >= 500) add(t("Темп {time}", mapOf("time" to signed(forecast.tempoMs))))
            }.joinToString(" · "))
            val delta = forecast.dryMs - forecast.durationMs
            add(label("Без переходов {time}", forecast.dryMs) + " (${signed(delta)})")
            if (next != null) {
                add(t("Ещё один трек даст {time}, на {extra} дольше цели.",
                    mapOf("time" to clock(next), "extra" to clock(next - minutes * 60_000))))
            }
            if (forecast.fallbacks > 0) add(t("Запасных переходов: {n}", mapOf("n" to forecast.fallbacks.toString())))
            if (warnOrder) add(t("Расчёт для одного прохода по порядку. Проверь перемешивание и повтор."))
        }
        if (forecast.unknown > 0) add(t("Пропущено без длительности: {n}", mapOf("n" to forecast.unknown.toString())))
    }

    /** Строка под кривой: что с анализом и порядком; `null` — пока ничего (анализ идёт, строка прогресса — [analyzingText]). */
    fun setSummary(result: SetResult?): String? {
        result ?: return null
        return when {
            result.analyzed == 0 -> t("Анализа нет ни у одного трека, порядок как был")
            result.jumps == 0 -> t("Гладкий сет")
            else -> t(
                "Есть скачки: {n} {word}",
                mapOf("n" to result.jumps.toString(), "word" to tn(result.jumps, "переход", "перехода", "переходов")),
            )
        }
    }

    fun analyzingText(done: Int, total: Int): String =
        t("Анализирую {done} из {total}", mapOf("done" to done.toString(), "total" to total.toString()))

    /** «В сет берутся первые 100 треков, ещё 12 не вошли»; `null` — всё вошло. */
    fun cutNote(cut: Int, max: Int): String? =
        if (cut > 0) t("В сет берутся первые {max} треков, ещё {count} не вошли", mapOf("max" to max.toString(), "count" to cut.toString())) else null

    /** Темп в строке сета: «128»; без анализа числа нет — строку с «без анализа» рисует экран. */
    fun bpmText(bpm: Double?): String = (bpm ?: 0.0).roundToInt().toString()

    fun keyText(key: Int?): String = BlendCamelot.name(key)

    // MARK: - «Переход между треками»

    /** Режим по настройкам `audio.blend` и `audio.crossfade`. */
    fun modeOf(blend: Boolean, crossfadeSec: Double): TransitionMode = BlendPrefs.transitionMode(blend, crossfadeSec)

    /** Что записать после выбора режима: сведение длину кроссфейда не трогает, «Кроссфейд» без длины берёт 6 с. */
    fun pick(mode: TransitionMode, crossfadeSec: Double): ModeValues = BlendPrefs.applyMode(mode, crossfadeSec)

    fun modeTitle(mode: TransitionMode): String =
        when (mode) {
            TransitionMode.NORMAL -> t("Обычный")
            TransitionMode.CROSSFADE -> t("Кроссфейд")
            TransitionMode.BLEND -> t("Сведение")
        }

    /** Длительность кроссфейда на слайдере: 1…12 с, шаг 1; в настройках может лежать дробное — округляем. */
    fun crossfadeShown(sec: Double): Int = sec.roundToInt().coerceIn(MIN_CROSSFADE_SEC, MAX_CROSSFADE_SEC)

    fun crossfadeLabel(sec: Int): String = t("{n} с", mapOf("n" to sec.toString()))

    // MARK: - Отладочная панель (Dev)

    /** Строка трека: «Исполнитель — Название» и что с анализом (числа, «считается…», причина или «нет анализа»). */
    fun trackLine(track: Track, analysis: BlendAnalysis?, state: BlendAnalysisState, failure: String?): String {
        val line = when {
            analysis != null -> BlendView.analysisLine(analysis)
            state == BlendAnalysisState.PENDING -> t("считается…")
            state == BlendAnalysisState.FAILED -> failure ?: t("анализ не удался")
            else -> t("нет анализа")
        }
        return "${track.artist} — ${track.title}\n$line"
    }

    fun phaseLine(phase: BlendPhase, phaseErrMs: Double): String =
        t(BlendView.phaseText(phase)) + " · " + t("фаза {ms} мс", mapOf("ms" to phaseErrMs.roundToInt().toString()))

    fun planLine(next: BlendNext): String =
        t(BlendView.kindText(next.plan.kind).name) + " · " +
            t("момент {rank} из {total}", mapOf("rank" to next.rank.toString(), "total" to next.total.toString()))

    fun statsLine(ready: Int, waiting: Int, running: Int, failed: Int, computed: Int): String =
        t(
            "анализов {ready} · в очереди {waiting} · считается {running} · ошибок {failed} · посчитано {computed}",
            mapOf(
                "ready" to ready.toString(), "waiting" to waiting.toString(), "running" to running.toString(),
                "failed" to failed.toString(), "computed" to computed.toString(),
            ),
        )

    /** Длина сведения по умолчанию, с (`audio.blend_length`). */
    const val DEFAULT_LENGTH_SEC = 10
    const val MIN_SET_TRACKS = 2
    const val MIN_CROSSFADE_SEC = 1
    const val MAX_CROSSFADE_SEC = 12
    private const val MS_IN_SEC = 1000.0
    private const val SEC_IN_MIN = 60
}
