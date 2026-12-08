package com.folzy.sonar.core.storage

import android.content.SharedPreferences
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

// Прежнее хранилище Любимых (A1–A2): список карточек в `SharedPreferences` "likes", ключ "tracks", JSON `[{track, at}]`,
// новые первыми. При первом запуске с `LibraryStore` переезжает в `library.sqlite`, после чего prefs очищаются.

/** Лайкнутый трек и когда его лайкнули (мс Unix) — запись прежнего формата. */
@Serializable
private data class LikedEntry(val track: Track, val at: Long)

/** Откуда читать прежние Любимые и чем их убрать после переезда. */
interface LegacyLikesSource {
    /** Сырой JSON; null — нечего переносить. */
    fun read(): String?

    /** Переехало в базу — убрать (прежний формат больше не нужен). */
    fun clear()
}

class PrefsLegacyLikes(private val prefs: SharedPreferences) : LegacyLikesSource {
    override fun read(): String? = prefs.getString(KEY, null)

    override fun clear() {
        prefs.edit().remove(KEY).apply()
    }

    companion object {
        const val PREFS_NAME = "likes"
        private const val KEY = "tracks"
    }
}

object LegacyLikes {
    private val serializer = ListSerializer(LikedEntry.serializer())

    /**
     * Строки базы из прежнего JSON: Любимые в том же порядке, даты — из `at`. Пусто, нет или битый JSON — null:
     * битое не трогаем (как `library.json` на iPhone) — вдруг его ещё можно починить руками.
     */
    fun parse(json: String?): Rows? {
        if (json.isNullOrBlank()) return null
        val entries = try {
            SonarJson.decodeFromString(serializer, json)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return Rows(liked = entries.map { it.track }, likedAt = entries.associate { it.track.ref to it.at })
    }
}
