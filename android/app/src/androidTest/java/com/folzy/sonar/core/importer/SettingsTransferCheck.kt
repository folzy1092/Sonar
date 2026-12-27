package com.folzy.sonar.core.importer

import android.content.Context
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.share.LocalSettings
import com.folzy.sonar.core.share.SettingsFileV2
import com.folzy.sonar.core.share.SettingsFileV3
import com.folzy.sonar.core.share.SettingsProfile
import com.folzy.sonar.core.share.SettingsProfileInbox
import com.folzy.sonar.features.settings.applyConfirmed
import com.folzy.sonar.features.settings.fullSnapshot
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Только на чистой второй установке тестового эмулятора. Файлы лежат в кеше этой установки. */
internal suspend fun checkSettingsTransfer(context: Context, reopen: Boolean): String {
    val app = context.applicationContext as SonarApp
    check(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.startsWith("sdk_gphone"))
    check(SonarApp.account.user == null && SonarApp.account.sessionToken == null)
    fun read(name: String) = checkNotNull(File(context.cacheDir, "studio-$name.sonarprefs")
        .inputStream().use(SettingsProfile::readDocument))
    val native = read("v2")
    val shared = read("v3")
    val base = SettingsFileV2.parseValues(native.values)
    val other = checkNotNull(shared.portable)
    check(base.keys == SettingsFileV2.defaults.keys && other.preserved["x.future.mode"]?.content == "quiet")
    check(other.applied["audio.eq_presets"].toString().contains("Ночь [L], (2) 音"))
    val wanted = base + other.applied
    withContext(Dispatchers.Main) {
        LocalSettings.select(app, null)
        app.refreshLocalSettings()
        fun apply(profile: SettingsProfileInbox.Preview, accept: Boolean = true) {
            check(SettingsProfileInbox.offerPreview(SettingsProfileInbox.begin(), profile))
            check(SettingsProfileInbox.take(profile) { if (accept) applyConfirmed(app, profile) })
        }
        if (!reopen) {
            check(LocalSettings.values.value.isEmpty() && LocalSettings.layer.preserved.value.isEmpty())
            apply(native, false)
            check(LocalSettings.values.value.isEmpty())
            apply(native)
            check(SettingsFileV2.decode(fullSnapshot(app)) == base)
            apply(shared)
            check(SettingsFileV2.decode(fullSnapshot(app)) == wanted)
            val legacy = """["sonarprefs",2,"android",[["player.surface_opacity",59]]]"""
            apply(checkNotNull(SettingsProfile.readDocument(legacy.byteInputStream())))
            check(LocalSettings["player.surface_opacity"] == 59)
        }
        check(LocalSettings["player.surface_opacity"] == 59)
        if (reopen) {
            check(LocalSettings.layer.undo(checkNotNull(LocalSettings.layer.previous.value)))
            app.refreshLocalSettings()
            check(LocalSettings.values.value == wanted && SettingsFileV2.decode(fullSnapshot(app)) == wanted)
        }
        val returned = checkNotNull(SettingsFileV3.decode(fullSnapshot(app, portable = true)))
        check(returned == other.copy(platform = "android"))
    }
    // Дождаться постановки предыдущих apply в постоянное хранилище перед аварийным завершением instrumentation.
    check(context.getSharedPreferences("settings.profile.v2", Context.MODE_PRIVATE).edit().commit())
    return "Android V2 ${base.size} keys, V3 ${other.preserved.size} extras, legacy V2 confirmed, restart and undo=$reopen"
}
