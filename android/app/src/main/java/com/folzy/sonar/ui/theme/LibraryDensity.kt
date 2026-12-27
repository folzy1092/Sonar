package com.folzy.sonar.ui.theme

import androidx.compose.runtime.collectAsState
import com.folzy.sonar.core.share.LocalSettings
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Меняем свободное место и обложку, не кегль или область нажатия. */
enum class LibraryDensity(val id: String, val rowHeight: Dp, val cover: Dp, val gap: Dp) {
    Compact("compact", Ctl.l, Ctl.m, Sp.s2),
    Normal("normal", 56.dp, 44.dp, Sp.s3),
    Roomy("roomy", 72.dp, 56.dp, Sp.s4),
}

/** Общие роли строк медиатеки, Главной и очереди. Цвета материала берём из Theme или подложки плеера. */
internal object TrackRowStyle {
    val title = TypeScale.body.style(FontWeight.Medium)
    val artist = TypeScale.small.style()
    val duration = TypeScale.meta.style(mono = true)
    val coverRadius = 6.dp
    val durationWidth = Sp.s6
    val menuTarget = Ctl.l
    val menuIcon = IconSize.m
    fun stacked(fontScale: Float) = fontScale >= 1.35f
}

internal class LibraryDensitySetting(private val prefs: SharedPreferences? = null, restored: LibraryDensity? = null) {
    private val key = "look.library_density"
    var choice by mutableStateOf(restored ?: read())
        private set

    private fun read(): LibraryDensity {
        val id = try {
            prefs?.getString(key, null)
        } catch (_: ClassCastException) {
            null
        }
        return LibraryDensity.entries.firstOrNull { it.id == id } ?: LibraryDensity.Normal
    }

    fun select(value: LibraryDensity) {
        if (value == choice) return
        if (prefs != null) LocalSettings.drop(key)
        prefs?.edit()?.putString(key, value.id)?.apply()
        choice = value
    }
}

internal val LocalLibraryDensity = compositionLocalOf { LibraryDensitySetting() }

@Composable
internal fun rememberLibraryDensity(): LibraryDensitySetting {
    val context = LocalContext.current
    val preview = LocalInspectionMode.current
    val local by LocalSettings.values.collectAsState()
    val restored = LibraryDensity.entries.firstOrNull { !preview && it.id == local["look.library_density"] }
    return remember(context, preview, restored) {
        LibraryDensitySetting(if (preview) null else context.getSharedPreferences("settings", Context.MODE_PRIVATE), restored)
    }
}
