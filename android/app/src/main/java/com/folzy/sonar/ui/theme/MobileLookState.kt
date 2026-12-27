package com.folzy.sonar.ui.theme

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.core.share.LocalSettings

internal data class MobileLookState(val fields: Map<String, Any> = emptyMap(), val apply: (Map<String, Any>) -> Unit = {}) {
    fun text(key: String) = MobileLook.allowed(key, fields[key] as? String)
    fun number(key: String) = (fields[key] as? Int ?: MobileLook.numbers.getValue(key)).coerceIn(MobileLook.ranges.getValue(key))
    fun flag(key: String) = fields[key] as? Boolean ?: MobileLook.bools.getValue(key)
    val mini get() = MobileLook.mini(fields)
    fun set(key: String, value: Any) = apply(mapOf(key to value))
}
internal val LocalMobileLook = staticCompositionLocalOf { MobileLookState() }

@Composable
internal fun rememberMobileLook(): MobileLookState {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    val keys = remember { MobileLook.choices.keys + MobileLook.bools.keys + MobileLook.numbers.keys + "android.mini.line" }
    fun read() = buildMap<String, Any> {
        for (key in keys) if (prefs.contains(key)) {
            if (key in MobileLook.choices) prefs.getString(key, null)?.let { put(key, MobileLook.allowed(key, it)) }
            else if (key in MobileLook.ranges) put(key,prefs.getInt(key,MobileLook.numbers.getValue(key)).coerceIn(MobileLook.ranges.getValue(key)))
            else put(key, prefs.getBoolean(key, false))
        }
    }
    var disk by remember(prefs) { mutableStateOf(read()) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (key == null || key in keys) disk = read() }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        disk = read()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val local by LocalSettings.values.collectAsState()
    return remember(disk, local, prefs) {
        MobileLookState(MobileLook.overlay(disk, local.filterKeys { it in keys })) { edits ->
            require(edits.all { (key, value) ->
                (key in MobileLook.bools && value is Boolean) || (value is Int && key in MobileLook.ranges && value in MobileLook.ranges.getValue(key)) ||
                    (key in MobileLook.choices && value is String && value in MobileLook.choices.getValue(key).split(' '))
            })
            val editor = prefs.edit()
            for ((key, value) in edits) when (value) {
                is Int -> editor.putInt(key,value)
                is Boolean -> editor.putBoolean(key, value)
                is String -> editor.putString(key, value)
            }
            editor.apply()
            val drop = if (MobileLook.PROGRESS in edits) edits.keys + "android.mini.line" else edits.keys
            LocalSettings.drop(*drop.toTypedArray())
        }
    }
}

// Accent swatches use precisely ThemePreset.all RGB values in iOS Palette.swift.
internal val mobileSwatches = mapOf(
    "crimson" to Color(0xFFE5484D), "nord" to Color(0xFF88C0D0), "sky" to Color(0xFF4C9AFF),
    "mint" to Color(0xFF3ECF8E), "violet" to Color(0xFFA970FF), "blossom" to Color(0xFFF0547A),
    "sakura" to Color(0xFFF4A6C4), "terminal" to Color(0xFF22E55A), "aqua" to Color(0xFF2EC4B6),
    "sunset" to Color(0xFFFF8A3D), "slate" to Color(0xFF6B8CFF),
)
