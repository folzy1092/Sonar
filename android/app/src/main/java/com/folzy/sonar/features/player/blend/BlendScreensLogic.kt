package com.folzy.sonar.features.player.blend

import androidx.annotation.DrawableRes
import com.folzy.sonar.R
import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.BlendAnalysisState
import com.folzy.sonar.core.blend.BlendDone
import com.folzy.sonar.core.blend.BlendNext
import com.folzy.sonar.core.blend.BlendPhase
import com.folzy.sonar.core.blend.BlendPrefs
import com.folzy.sonar.core.blend.BlendRatingView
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
// iPhone и ПК.

object BlendScreensLogic {
    /** Подпись у неактивного управления сведением (флаг `blend`, `core/flags/RemoteFlags.kt`). */
    fun remoteOffNote(): String = t("Сведение временно отключено. Ваша настройка сохранится.")

    /** Секунды из миллисекунд файла: «m:ss». */
    fun time(ms: Double): String {
        val sec = if (ms.isFinite()) (ms / MS_IN_SEC).toInt().coerceAtLeast(0) else 0
        return "${sec / SEC_IN_MIN}:${(sec % SEC_IN_MIN).toString().padStart(2, '0')}"
    }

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

    // MARK: - Лист сета

    /** Время одного прохода и остаток до выбранной длительности. */
    fun forecastLines(forecast: TimedSet, minutes: Int, warnOrder: Boolean): List<String> = buildList {
        fun clock(ms: Double) = time(abs(ms) + 500)
        fun label(key: String, ms: Double) = t(key, mapOf("time" to clock(ms)))
        val next = forecast.nextMs
        if (forecast.result.rows.isEmpty()) {
            add(if (next != null) label("Самый короткий трек длится {time}. Выбери сет подлиннее.", next)
                else t("Нет доступных треков с известной длительностью."))
        } else {
            val left = label("Осталось {time}", forecast.remainingMs)
            add("≈ ${clock(forecast.durationMs)} · ${tracksCount(forecast.result.rows.size)} · $left")
            if (next != null) {
                add(t("Ещё один трек даст {time}, на {extra} дольше цели.",
                    mapOf("time" to clock(next), "extra" to clock(next - minutes * 60_000))))
            }
            if (warnOrder) add(t("Расчёт для одного прохода по порядку. Проверь перемешивание и повтор."))
        }
        if (forecast.unknown > 0) add(t("Пропущено без длительности: {n}", mapOf("n" to forecast.unknown.toString())))
    }

    /** Строка под длительностью: что с анализом и порядком; `null` — пока ничего (анализ идёт, строка прогресса — [analyzingText]). */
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

    // MARK: - «Переход между треками»

    /** Режим по настройкам `audio.blend` и `audio.crossfade`. */
    fun modeOf(blend: Boolean, crossfadeSec: Double): TransitionMode = BlendPrefs.transitionMode(blend, crossfadeSec)

    /** Что записать после выбора режима: сведение длину кроссфейда не трогает, «Кроссфейд» без длины берёт 6 с. */
    fun pick(mode: TransitionMode, crossfadeSec: Double): ModeValues = BlendPrefs.applyMode(mode, crossfadeSec)

    /** Ограничение относится к режиму, а не ко вкладке: обычный переход и кроссфейд всегда доступны. */
    fun disabledModes(blendOff: Boolean, locked: Boolean): Set<String> =
        if (blendOff || locked) setOf(TransitionMode.BLEND.name) else emptySet()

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

    const val MIN_SET_TRACKS = 2
    const val MIN_CROSSFADE_SEC = 1
    const val MAX_CROSSFADE_SEC = 12
    private const val MS_IN_SEC = 1000.0
    private const val SEC_IN_MIN = 60
}
