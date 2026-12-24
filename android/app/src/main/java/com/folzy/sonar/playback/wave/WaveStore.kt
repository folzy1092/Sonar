package com.folzy.sonar.playback.wave

import com.folzy.sonar.core.share.LocalSettings

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Состояние волны для экранов (Главная, мини-плеер) и сохранённый режим. Живёт в процессе, а не в сервисе: режим можно
 * выбрать до первого запуска плеера. Пишет [WaveDriver] (идёт волна, грузится порция) и [saveMode].
 */
object WaveStore {
    /** Настройка `wave.mode` в SharedPreferences "settings": `WaveMode.raw` (на ПК и iPhone — то же имя и значения). */
    const val KEY_MODE = "wave.mode"
    private const val PREFS = "settings"

    private val flow = MutableStateFlow(WaveState())

    /** Волна сейчас: играет ли, какой режим, от какого трека, подбирает ли первую порцию. */
    val state: StateFlow<WaveState> = flow.asStateFlow()

    /** Сохранённый режим; незнакомое значение — «Обычное». */
    fun storedMode(context: Context): WaveMode =
        WaveMode.stored(LocalSettings[KEY_MODE] as? String ?: context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_MODE, null))

    /** Подтянуть сохранённый режим в [state] (пока волна не играет — на экране он же). */
    fun loadMode(context: Context) {
        val mode = storedMode(context)
        flow.value = flow.value.let { if (it.active || it.loading) it else it.copy(mode = mode) }
    }

    /** Запомнить режим; в покое — показать его сразу. Играющую волну перезапускает вызывающий (`PlayerController.setWaveMode`). */
    fun saveMode(context: Context, mode: WaveMode) {
        LocalSettings.drop(KEY_MODE)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_MODE, mode.raw).apply()
        flow.value = flow.value.let { if (it.active || it.loading) it else it.copy(mode = mode) }
    }

    internal fun update(change: (WaveState) -> WaveState) {
        flow.value = change(flow.value)
    }
}
