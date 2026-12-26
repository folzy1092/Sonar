package com.folzy.sonar.playback

import com.folzy.sonar.core.share.LocalSettings

import android.content.SharedPreferences

/**
 * Что вернуть при запуске (`general.restore`): ничего, только трек (с той же секунды) или всю очередь. По умолчанию — очередь.
 * Порт `RestoreMode` из `ios/Sonar/Playback/PlayerPrefs.swift`; на Windows — та же настройка. Лежит в `SharedPreferences`
 * "settings" рядом с остальными `general.*`; переключатель — «Плеер» → «При запуске» в настройках. Сервис читает режим на каждой
 * записи и при старте, поэтому смена подхватывается без перезапуска (при «Ничего» лежащий снимок стирается на следующем запуске).
 */
enum class RestoreMode(val raw: String) {
    NONE("none"),
    TRACK("track"),
    QUEUE("queue"),
    ;

    companion object {
        const val KEY = "general.restore"
        val DEFAULT = QUEUE

        /** Значение настройки; нет или мусор — [DEFAULT]. */
        fun of(raw: String?): RestoreMode = entries.firstOrNull { it.raw == raw } ?: DEFAULT

        fun read(prefs: SharedPreferences): RestoreMode = of(LocalSettings[KEY] as? String ?: prefs.getString(KEY, null))

        fun write(prefs: SharedPreferences, mode: RestoreMode) {
            LocalSettings.drop(KEY)
            prefs.edit().putString(KEY, mode.raw).apply()
        }
    }
}

/**
 * Нужно ли при старте приложения поднять сервис плеера ради восстановления очереди (`PlayerController.restoreAtLaunch`). Сервис
 * сам восстанавливается в `onCreate`, но без воспроизведения его никто не запускает: после аварии плеер был бы пустым.
 */
object RestoreLaunch {
    fun needsService(mode: RestoreMode, hasSnapshot: Boolean): Boolean = mode != RestoreMode.NONE && hasSnapshot
}
