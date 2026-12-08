package com.folzy.sonar.core.library

import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.ServiceError
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Треки, которые SoundCloud удалил (HTTP 404 на потоке) — часто по жалобе правообладателя. Строка трека подписана
 * значком ✕, чтобы не думали, что сломался Sonar. Помнится на устройстве; заиграл — метка снимается.
 * Зеркало iOS `Core/Library/RemovedTracks.swift` (на ПК — `removed-tracks.svelte.ts`). **Менять во всех местах.**
 *
 * Хранение — через [persist] (в приложении — `SharedPreferences`, см. [load] / [save]); в тестах — любая функция.
 */
class RemovedTracks(initial: List<String>, private val persist: (List<String>) -> Unit) {
    private val lock = Any()
    private var order: List<String> = initial.takeLast(LIMIT)
    private val refsFlow = MutableStateFlow(order.toSet())

    /** ref помеченных треков. */
    val refs: StateFlow<Set<String>> = refsFlow.asStateFlow()

    fun isMarked(ref: String): Boolean = ref in refsFlow.value

    fun mark(ref: String, on: Boolean) {
        synchronized(lock) {
            if ((ref in refsFlow.value) == on) return
            order = if (on) (order + ref).takeLast(LIMIT) else order.filter { it != ref }
            refsFlow.value = order.toSet()
            persist(order)
        }
    }

    /** Поток не получен или не открылся: 404 у SoundCloud — ставим метку, любая другая ошибка меток не трогает. */
    fun onStreamFailed(ref: String, error: Throwable) {
        if (isRemoved(ref, error)) mark(ref, true)
    }

    /** Поток получен, трек стартует — раз играет, значит не удалён: снимаем метку (iOS `PlaybackEngine.load`). */
    fun onStreamResolved(ref: String) = mark(ref, false)

    companion object {
        /** Сколько меток помним: старые вытесняются. */
        const val LIMIT = 500

        /** Ключ в `SharedPreferences` (iOS — `sonar.removed_tracks`). */
        const val PREFS_KEY = "sonar.removed_tracks"

        private const val SEPARATOR = "\n"

        /** Подпись значка ✕ в строке трека (доступность). */
        fun label(): String = t("Трек удалён с SoundCloud — возможно, по жалобе правообладателя. Это не ошибка Sonar")

        /** Ошибка потока — «трек удалён» (текст `ServiceError.http`, 404 у SoundCloud). */
        fun isRemoved(ref: String, error: Throwable): Boolean {
            if (!ref.startsWith("sc:") || error !is ServiceError) return false
            return error.message.startsWith("SoundCloud: ") && error.message.endsWith("(HTTP 404)")
        }

        /** Из строки, которую отдал [save]; ref не содержит перевода строки. */
        fun load(stored: String?): List<String> = stored.orEmpty().split(SEPARATOR).filter { it.isNotEmpty() }

        fun save(order: List<String>): String = order.joinToString(SEPARATOR)
    }
}
