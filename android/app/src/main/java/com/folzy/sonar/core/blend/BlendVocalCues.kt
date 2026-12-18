package com.folzy.sonar.core.blend

import com.folzy.sonar.core.lyrics.Lyrics
import java.text.Normalizer
import kotlin.math.max
import kotlin.math.min

// Где в треке A поют — по синхронному тексту (зеркало Windows `player/blend/vocal-cues.ts` и iOS
// `BlendVocalCues.swift`, общие векторы — `windows/src/player/blend/vocal-cues.fixture.json`). Нужно сведению «Авто»
// («После вокала», docs/BLEND.md): переход начинается, когда отзвучала последняя строка, а не просто в конце трека.
// Берётся только уже загруженный текст; длительность строки на экране может тянуться на весь аутро, поэтому конец
// строки оценивается по словам или по числу слов.

/**
 * Снимок вокала текущего трека для плана: [revision] меняется, когда меняется сам снимок (пришёл текст, сдвинули его
 * время), — так ещё не начатый план пересчитывается.
 */
data class BlendVocalSnapshot(val revision: Int, val timing: BlendVocalTiming)

object BlendVocalCues {
    /** Строка текста в секундах трека, как в Windows: начало, длительность, слова. */
    data class Line(
        val time: Double,
        val duration: Double,
        val text: String,
        val isBackground: Boolean,
        val words: List<Word> = emptyList(),
    ) {
        data class Word(val time: Double, val duration: Double, val isBackground: Boolean)
    }

    private val wordPattern = Regex("[\\p{L}\\p{N}]+")

    /** Текст телефона → строки Windows: время — начало, длительность — конец минус начало. */
    fun lines(lyrics: Lyrics): List<Line> = lyrics.lines.map { line ->
        Line(
            time = line.start, duration = line.duration, text = line.text, isBackground = line.isBackground,
            words = line.words.map { Line.Word(it.start, it.duration, it.isBackground) },
        )
    }

    /**
     * Вокал по тексту [lyrics] при сдвиге текста [offsetSec] (с) и длине трека [durationMs]; null — текст без времени,
     * неполный или явно не от этой записи.
     */
    fun timing(lyrics: Lyrics?, offsetSec: Double, durationMs: Double): BlendVocalTiming? {
        if (lyrics == null || !lyrics.synced) return null
        return timing(lines(lyrics), offsetSec, durationMs)
    }

    fun timing(input: List<Line>, offsetSec: Double, durationMs: Double): BlendVocalTiming? {
        if (!(durationMs > 0) || !durationMs.isFinite() || !offsetSec.isFinite()) return null
        // сортировка устойчивая, как в JS: при равном времени — порядок текста
        val lines = input.mapNotNull { line ->
            val tokens = tokens(line.text)
            if (line.time.isFinite() && tokens.isNotEmpty()) line to tokens else null
        }.sortedBy { it.first.time }
        val spans = ArrayList<BlendVocalTiming.Span>()
        var timed = 0
        for (i in lines.indices) {
            val (line, tokens) = lines[i]
            val before = if (i > 0) lines[i - 1].first.time else Double.NEGATIVE_INFINITY
            val after = if (i + 1 < lines.size) lines[i + 1].first.time else Double.POSITIVE_INFINITY
            val rawStart = (line.time - offsetSec) * 1000
            if (rawStart < -2000 || rawStart >= durationMs) continue
            val startMs = max(0.0, rawStart)
            var wordEnd = Double.NEGATIVE_INFINITY
            for (word in line.words) {
                if (word.isBackground || !word.time.isFinite() || !(word.duration > 0) ||
                    word.time < line.time - 0.4 || word.time > min(after + 0.25, line.time + 12)
                ) continue
                wordEnd = max(wordEnd, word.time + min(word.duration, 1.8))
            }
            val lineEstimate = max(0.75, min(4.5, tokens.size * 0.37))
            val reported = if (line.duration > 0) min(line.duration, lineEstimate) else lineEstimate
            val sourceEnd = if (wordEnd.isFinite()) max(line.time + 0.2, wordEnd) else line.time + reported
            val endMs = min(durationMs, (min(sourceEnd, after) - offsetSec) * 1000)
            if (!(endMs > startMs)) continue
            // короткий повторяющийся припев или короткий ответ между строками — не выбрасываем
            val short = tokens.size <= 2 && tokens.joinToString("").length <= 9 && endMs - startMs <= 1300
            val nearby = line.time - before <= 2.5 || after - line.time <= 2.5
            val role = if (line.isBackground || (short && !nearby)) BlendVocalTiming.Role.ADLIB else BlendVocalTiming.Role.MAIN
            if (role == BlendVocalTiming.Role.MAIN && wordEnd.isFinite()) timed += 1
            spans.add(BlendVocalTiming.Span(startMs, endMs, role))
        }
        val main = spans.filter { it.role == BlendVocalTiming.Role.MAIN }
        if (main.size < 6 || (main.last().endMs - main.first().startMs) / durationMs < 0.25 ||
            main.last().endMs < durationMs * 0.6
        ) return null
        return BlendVocalTiming(if (timed.toDouble() / main.size >= 0.6) 0.88 else 0.78, spans)
    }

    /** Слова строки, как `[\p{L}\p{N}]+` после NFKC и нижнего регистра в Windows. */
    fun tokens(text: String): List<String> =
        wordPattern.findAll(Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase()).map { it.value }.toList()
}
