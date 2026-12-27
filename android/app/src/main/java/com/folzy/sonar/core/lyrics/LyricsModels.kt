package com.folzy.sonar.core.lyrics

import kotlinx.serialization.Serializable

// Текст песни — тот же формат, что в iOS (`ios/Sonar/Core/Lyrics/LyricsModels.swift`) и Windows (docs/LYRICS.md §1,
// `windows/src-tauri/src/lyrics/mod.rs`): время — начало и конец, секунды трека. **Менять во всех местах: ПК, iOS,
// Android.** Тексты ищет само приложение (SPEC §3.7б): свой текст Sonar → lrclib → Genius, порядок — `LyricsSearch.kt`.
// Не перенесено: NetEase (YRC), аннотации Genius, перевод, настройки вида — это шаги A5 дальше.

/** Слово с таймингом (караоке по словам). Секунды трека. */
@Serializable
data class LyricWord(
    val start: Double,
    val end: Double,
    val text: String,
    /** После слова пробел (при сборке строки из слов). У последнего слова строки — `false`. */
    val spaceAfter: Boolean = true,
    /** Слово в скобках — бэк-вокал (меньше и тише). */
    val isBackground: Boolean = false,
) {
    val duration: Double get() = maxOf(0.0, end - start)
}

/** Строка текста. Пустой `text` — пауза (проигрыш, там «• • •»). */
@Serializable
data class LyricLine(
    /** Порядковый номер строки в тексте (0, 1, 2…). */
    val id: Int,
    val start: Double,
    val end: Double,
    val text: String,
    /** Пусто — построчная синхронизация. */
    val words: List<LyricWord>,
    /** Строка целиком в скобках — бэк-вокал. */
    val isBackground: Boolean = false,
    val agent: String? = null,
) {
    val duration: Double get() = maxOf(0.0, end - start)
    val isPause: Boolean get() = text.isEmpty()
}

@Serializable
data class Lyrics(
    val lines: List<LyricLine>,
    /** Есть время строк (lrclib synced, свой текст Sonar). Нет — обычный текст без подсветки и автопрокрутки. */
    val synced: Boolean,
    /** Есть время слов (enhanced-LRC lrclib). */
    val wordSynced: Boolean = false,
    /** «lrclib» / «Genius» / «Sonar» — так и показывается («Текст: Genius»). */
    val source: String,
) {
    companion object {
        const val LRCLIB = "lrclib"
        const val GENIUS = "Genius"

        /** Номера строк — всегда по порядку; `wordSynced` не задан — есть ли слова в синхронном тексте. */
        fun build(lines: List<LyricLine>, synced: Boolean, source: String, wordSynced: Boolean? = null): Lyrics =
            Lyrics(
                lines = lines.mapIndexed { index, line -> line.copy(id = index) },
                synced = synced,
                wordSynced = wordSynced ?: (synced && lines.any { it.words.isNotEmpty() }),
                source = source,
            )
    }
}
