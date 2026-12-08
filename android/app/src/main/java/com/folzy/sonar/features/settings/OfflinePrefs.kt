package com.folzy.sonar.features.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.folzy.sonar.core.downloads.DownloadSettings
import com.folzy.sonar.core.downloads.PrefsDownloadSettings
import com.folzy.sonar.playback.WaveCache

/**
 * Настройки загрузок и офлайна для экранов: пишут в те же `SharedPreferences` "settings", что читает ядро
 * (`PrefsDownloadSettings`), а Compose видит значения как состояние. Общего хранилища настроек на Android ещё нет.
 */
@Stable
class OfflinePrefs(private val prefs: SharedPreferences) {
    private val settings = PrefsDownloadSettings(prefs)

    var wifiOnly by mutableStateOf(settings.wifiOnly)
        private set
    var autoDownloadLiked by mutableStateOf(settings.autoDownloadLiked)
        private set
    var limitGB by mutableIntStateOf(settings.limitGB)
        private set
    var offlineSuggest by mutableStateOf(settings.offlineSuggest)
        private set
    var waveOffline by mutableStateOf(prefs.getBoolean(WaveCache.SETTING_KEY, true))
        private set

    fun changeWifiOnly(on: Boolean) {
        wifiOnly = on
        prefs.edit().putBoolean(DownloadSettings.WIFI_ONLY_KEY, on).apply()
    }

    fun changeAutoDownloadLiked(on: Boolean) {
        autoDownloadLiked = on
        prefs.edit().putBoolean(DownloadSettings.AUTO_LIKED_KEY, on).apply()
    }

    fun changeLimitGB(gb: Int) {
        limitGB = gb
        prefs.edit().putInt(DownloadSettings.LIMIT_KEY, gb).apply()
    }

    fun changeOfflineSuggest(on: Boolean) {
        offlineSuggest = on
        prefs.edit().putBoolean(DownloadSettings.OFFLINE_SUGGEST_KEY, on).apply()
    }

    fun changeWaveOffline(on: Boolean) {
        waveOffline = on
        prefs.edit().putBoolean(WaveCache.SETTING_KEY, on).apply()
    }

    companion object {
        private const val PREFS_NAME = "settings"

        fun of(context: Context): OfflinePrefs = OfflinePrefs(context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
    }
}
