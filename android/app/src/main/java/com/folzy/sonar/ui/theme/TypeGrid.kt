package com.folzy.sonar.ui.theme

import androidx.compose.runtime.collectAsState
import com.folzy.sonar.core.share.LocalSettings
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** «Крупный шрифт и плотная сетка».
 * Меняем поля и расстояния между обложками, системный масштаб текста не ограничиваем. */
internal object TypeGrid {
    val heading = TypeScale.display.style(FontWeight.ExtraBold).copy(
        fontSize = 36.sp, lineHeight = 40.sp, letterSpacing = (-1).sp,
    )
    val section = TypeScale.h2.style(FontWeight.Bold)
    val rowTitle = TypeScale.body.style(FontWeight.SemiBold).copy(fontSize = 17.sp)
    val rowMinHeight = LibraryDensity.Compact.rowHeight
    val rowCover = LibraryDensity.Compact.cover
    val tileGap = Sp.s2

    fun columns(availableDp: Float, fontScale: Float): Int {
        val minTile = if (fontScale >= 1.35f) 136f else 96f
        return ((availableDp + tileGap.value) / (minTile + tileGap.value)).toInt().coerceIn(1, 8)
    }

    /** Ширина полосы без внешних полей. При делении оставляем место для промежутков. */
    fun tileSize(availableDp: Float, fontScale: Float): Float {
        val columns = columns(availableDp, fontScale)
        return ((availableDp - (columns - 1) * tileGap.value) / columns).coerceIn(0f, 164f)
    }

    fun titleSize(availableDp: Float, fontScale: Float): Float = when {
        fontScale >= 1.35f -> 26f
        availableDp >= 480 -> 42f
        availableDp >= 340 -> 36f
        else -> 30f
    }
}

/** Настройка вида Android. При импорте V2 хранится в слое выбранного аккаунта. */
internal class TypeGridSetting(private val prefs: SharedPreferences? = null, restored: Boolean? = null) {
    private val key = "look.type_grid"
    var enabled by mutableStateOf(restored ?: read())
        private set

    private fun read(): Boolean = try {
        prefs?.getBoolean(key, false) ?: false
    } catch (_: ClassCastException) {
        false
    }

    fun select(value: Boolean) {
        if (prefs != null) LocalSettings.drop(key)
        prefs?.edit()?.putBoolean(key, value)?.apply()
        enabled = value
    }
}

internal val LocalTypeGrid = compositionLocalOf { TypeGridSetting() }

@Composable
internal fun rememberTypeGrid(): TypeGridSetting {
    val context = LocalContext.current
    val preview = LocalInspectionMode.current
    val local by LocalSettings.values.collectAsState()
    val restored = (local["look.type_grid"] as? Boolean).takeUnless { preview }
    return remember(context, preview, restored) {
        TypeGridSetting(if (preview) null else context.getSharedPreferences("settings", Context.MODE_PRIVATE), restored)
    }
}

/** Считаем плитки по реальной ширине полки, в том числе в разделённом окне. */
@Composable
internal fun TypeGridShelf(standardSide: Dp, standardGap: Dp, content: @Composable (Dp, Dp) -> Unit) {
    if (!LocalTypeGrid.current.enabled) {
        content(standardSide, standardGap)
        return
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val available = (maxWidth - Sp.gutter * 2).value
        content(TypeGrid.tileSize(available, LocalDensity.current.fontScale).dp, TypeGrid.tileGap)
    }
}
