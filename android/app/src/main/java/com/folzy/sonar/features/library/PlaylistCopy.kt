package com.folzy.sonar.features.library

import com.folzy.sonar.core.storage.PlaylistMath

/**
 * Имя копии для «В мои плейлисты» — порт iOS `Core/Library/PlaylistCopy.swift` (`copyName`) и ПК
 * `windows/src/lib/playlist-copy.ts`, общий пример — `windows/src/lib/playlist-copy.fixture.json`. **Менять во всех местах:
 * iOS, Windows, Android.** Длина считается по символам Unicode (code points), как `[...s]` на ПК.
 */
object PlaylistCopy {
    private fun norm(text: String): String = text.trim().lowercase()

    private fun length(text: String): Int = text.codePointCount(0, text.length)

    /** Название с хвостом: длинное начало обрезается так, чтобы хвост влез целиком. */
    private fun withTail(name: String, tail: String, max: Int): String {
        val room = maxOf(0, max - length(tail))
        val trimmed = name.trim()
        val cut = if (length(trimmed) <= room) trimmed else trimmed.substring(0, trimmed.offsetByCodePoints(0, room))
        return cut.trimEnd() + tail
    }

    /**
     * «Ночь (копия)», занято — «Ночь (копия 2)», «(копия 3)»… Без учёта регистра и пробелов по краям. Копия копии не
     * обрастает хвостами: «Ночь (копия)» → «Ночь (копия 2)». Предел — [PlaylistMath.MAX_NAME].
     */
    fun copyName(name: String, taken: List<String>, word: String = "копия", max: Int = PlaylistMath.MAX_NAME): String {
        val busy = taken.mapTo(HashSet(), ::norm)
        val tail = Regex(" \\(" + Regex.escape(word) + "( \\d+)?\\)$", RegexOption.IGNORE_CASE)
        val base = name.trim().replace(tail, "")
        var n = 1
        while (true) {
            val candidate = withTail(base, if (n == 1) " ($word)" else " ($word $n)", max)
            if (norm(candidate) !in busy) return candidate
            n++
        }
    }
}
