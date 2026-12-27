package com.folzy.sonar.core.downloads

import android.content.SharedPreferences
import com.folzy.sonar.core.share.LocalSettings

// Настройки «Скачать», которые читает ядро (`docs/SETTINGS.md`: `storage.download_wifi_only`,
// `storage.auto_download_liked`, `storage.auto_download_limit_gb`, `audio.quality`, `audio.yt_quality`, `general.offline_suggest`).
// Общего хранилища настроек на Android ещё нет (экран — A7 шаг 3): пока значения лежат в `SharedPreferences` "settings"
// под своими ключами, значения по умолчанию — как `SettingsDefaults` iOS. **Менять в обоих местах: iOS и Android.**

interface DownloadSettings {
    /** По сотовой сети загрузки ждут Wi-Fi (`storage.download_wifi_only`). */
    val wifiOnly: Boolean

    /** Скачивать Любимые автоматически (`storage.auto_download_liked`). */
    val autoDownloadLiked: Boolean

    /** Лимит автоскачивания Любимых, ГБ (`storage.auto_download_limit_gb`). */
    val limitGB: Int

    /** `audio.quality`: low / medium / high / lossless. */
    val quality: String

    /** `audio.yt_quality`: normal / high — качество YouTube Music (`docs/SETTINGS.md`, ключ общий с ПК и iPhone). */
    val ytQuality: String get() = DEFAULT_YT_QUALITY

    /** Предлагать офлайн-режим, когда пропала сеть (`general.offline_suggest`). */
    val offlineSuggest: Boolean

    companion object {
        const val WIFI_ONLY_KEY = "storage.download_wifi_only"
        const val AUTO_LIKED_KEY = "storage.auto_download_liked"
        const val LIMIT_KEY = "storage.auto_download_limit_gb"
        const val QUALITY_KEY = "audio.quality"
        const val OFFLINE_SUGGEST_KEY = "general.offline_suggest"
        const val YT_QUALITY_KEY = "audio.yt_quality"
        const val DEFAULT_YT_QUALITY = "high"
        const val DEFAULT_LIMIT_GB = 5
        const val DEFAULT_QUALITY = "lossless"
    }
}

class PrefsDownloadSettings(private val prefs: SharedPreferences) : DownloadSettings {
    override val wifiOnly: Boolean get() = prefs.getBoolean(DownloadSettings.WIFI_ONLY_KEY, true)
    override val autoDownloadLiked: Boolean get() = prefs.getBoolean(DownloadSettings.AUTO_LIKED_KEY, false)
    override val limitGB: Int get() = prefs.getInt(DownloadSettings.LIMIT_KEY, DownloadSettings.DEFAULT_LIMIT_GB)
    override val quality: String get() = LocalSettings[DownloadSettings.QUALITY_KEY] as? String ?: prefs.getString(DownloadSettings.QUALITY_KEY, null) ?: DownloadSettings.DEFAULT_QUALITY
    override val ytQuality: String get() = LocalSettings[DownloadSettings.YT_QUALITY_KEY] as? String ?: prefs.getString(DownloadSettings.YT_QUALITY_KEY, null) ?: DownloadSettings.DEFAULT_YT_QUALITY
    override val offlineSuggest: Boolean get() = prefs.getBoolean(DownloadSettings.OFFLINE_SUGGEST_KEY, true)
}
