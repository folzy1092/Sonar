package com.folzy.sonar.core.library

import android.content.SharedPreferences
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer

// Временное хранилище Любимых до A3: список карточек в `SharedPreferences` "likes". В A3 его заменит Room по `docs/DB.md`
// (`likes` с `liked_at`), а ♥ в плеере и на экранах пойдёт через общую библиотеку — API этого класса (`liked`, `isLiked`,
// `toggle`, `tracks`) тогда переедет туда как есть.

/** Лайкнутый трек и когда его лайкнули (мс Unix). */
@Serializable
internal data class LikedEntry(val track: Track, val at: Long)

class LikeStore(private val prefs: SharedPreferences) {
    private val lock = Any()
    private val serializer = ListSerializer(LikedEntry.serializer())

    /** Часы — подмена для тестов. */
    internal var clock: () -> Long = System::currentTimeMillis

    /** Новые первыми. Меняется только под [lock]. */
    private var entries: List<LikedEntry> = load()
    private val likedRefs = MutableStateFlow(entries.mapTo(LinkedHashSet()) { it.track.ref }.toSet())

    /** ref лайкнутых треков. */
    val liked: StateFlow<Set<String>> = likedRefs.asStateFlow()

    fun isLiked(ref: String): Boolean = ref in likedRefs.value

    /** Переключает; true — теперь в Любимых. */
    fun toggle(track: Track): Boolean = synchronized(lock) {
        val now = entries.none { it.track.ref == track.ref }
        entries = if (now) listOf(LikedEntry(track, clock())) + entries else entries.filter { it.track.ref != track.ref }
        save(entries)
        likedRefs.value = entries.mapTo(LinkedHashSet()) { it.track.ref }
        now
    }

    /** Лайкнутые треки, новые первыми. */
    fun tracks(): List<Track> = synchronized(lock) { entries.map { it.track } }

    private fun load(): List<LikedEntry> {
        val text = prefs.getString(KEY, null) ?: return emptyList()
        // битая запись не должна ронять запуск: начинаем с пустого списка, следующий лайк перезапишет её
        return try {
            SonarJson.decodeFromString(serializer, text)
        } catch (_: SerializationException) {
            emptyList()
        } catch (_: IllegalArgumentException) {
            emptyList()
        }
    }

    private fun save(list: List<LikedEntry>) {
        prefs.edit().putString(KEY, SonarJson.encodeToString(serializer, list)).apply()
    }

    companion object {
        /** Имя файла `SharedPreferences`. */
        const val PREFS_NAME = "likes"
        private const val KEY = "tracks"
    }
}
