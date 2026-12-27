package com.folzy.sonar.features.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.R
import com.folzy.sonar.core.share.LocalSettings
import com.folzy.sonar.core.i18n.t

/** Device-local controls; default true preserves the behavior of existing Android installations. */
internal enum class ChromeOption(val key: String, val title: String, val icon: Int) {
    Collapse("tabs.collapse", "Сворачивать при прокрутке", R.drawable.ic_grid),
    Preview("queue.preview", "Предпросмотр следующего", R.drawable.ic_queue),
    CoverTap("android.gestures.cover_tap", "Играть или приостановить нажатием на обложку", R.drawable.ic_finger_tap);

    @Composable fun observe(): Boolean {
        val ctx = LocalContext.current
        val prefs = remember(ctx) { ctx.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE) }
        var value by remember(prefs, key) { mutableStateOf(prefs.getBoolean(key, true)) }
        DisposableEffect(prefs, key) {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
                if (changed == null || changed == key) value = prefs.getBoolean(key, true)
            }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            value = prefs.getBoolean(key, true)
            onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        val local by LocalSettings.values.collectAsState()
        return local[key] as? Boolean ?: value
    }
}
@Composable
internal fun ChromeOptions(pane: SettingsEntry) {
    val option = when (pane) {
        SettingsEntry.Tabs -> ChromeOption.Collapse
        SettingsEntry.Queue -> ChromeOption.Preview
        SettingsEntry.Gestures -> ChromeOption.CoverTap
        else -> error("Not a chrome option")
    }
    val ctx = LocalContext.current
    SettingsCard {
        ToggleRow(option.icon, t(option.title), null, option.observe(), onChange = {
            LocalSettings.drop(option.key)
            ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean(option.key, it).apply()
        })
    }
}
