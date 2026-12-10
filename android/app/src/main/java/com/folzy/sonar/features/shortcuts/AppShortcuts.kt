package com.folzy.sonar.features.shortcuts

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.annotation.DrawableRes
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.net.toUri
import com.folzy.sonar.SonarActivity
import com.folzy.sonar.R
import com.folzy.sonar.core.appicon.AppIconSwitcher
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.ui.theme.ThemeTokens

// Ярлыки приложения — долгое нажатие на значок (`ShortcutManager`): то же, что Siri / «Команды» на iPhone (`SonarIntents.swift`) —
// Sonar Mix, Любимые, Капсула дня; каждый открывает Sonar ссылкой `sonar://play/<цель>` (`PlayLink.kt`). Динамические, а не
// `res/xml/shortcuts.xml`: подписи идут через `t()` на языке интерфейса (статические читают только строки ресурсов), а
// ярлыки не привязаны к алиасу значка (выбор значка меняет «главную» активити) — после смены значка их публикуют заново.
// Отличие от iPhone: «Пауза», «Продолжить» и «Следующий трек» там работают без открытия приложения; ярлык Android
// всегда открывает окно — эти три на кнопках виджета.

/** Описание ярлыка без Android: id, цель и подпись (ключ словаря). Порядок — порядок в меню значка. */
data class ShortcutSpec(val id: String, val target: PlayTarget, val labelKey: String)

object AppShortcuts {
    /** Порядок как у iPhone: Sonar Mix, Любимые, затем капсула. */
    val specs: List<ShortcutSpec> = listOf(PlayTarget.Wave, PlayTarget.Liked, PlayTarget.Capsule)
        .map { ShortcutSpec(id = "play-${it.id}", target = it, labelKey = it.titleKey) }

    @DrawableRes
    private fun glyph(target: PlayTarget): Int = when (target) {
        PlayTarget.Wave -> R.drawable.ic_wave_fill
        PlayTarget.Liked -> R.drawable.ic_heart_fill
        PlayTarget.Capsule -> R.drawable.ic_sparkles_fill
    }

    /** Выложить ярлыки заново (язык, значок мог смениться). Сбой системы — молча: ярлыки не важнее запуска. */
    fun publish(context: Context) {
        val app = context.applicationContext
        val launcher = ComponentName(app.packageName, AppIconSwitcher(app).current().aliasClass)
        val shortcuts = specs.map { spec ->
            ShortcutInfoCompat.Builder(app, spec.id)
                .setShortLabel(t(spec.labelKey))
                .setLongLabel(t(spec.labelKey))
                .setIcon(IconCompat.createWithAdaptiveBitmap(plate(app, glyph(spec.target))))
                .setIntent(Intent(Intent.ACTION_VIEW, spec.target.uri.toUri()).setClass(app, SonarActivity::class.java))
                .setActivity(launcher)
                .build()
        }
        runCatching { ShortcutManagerCompat.setDynamicShortcuts(app, shortcuts) }
    }

    /** Тёмная плитка с белым знаком: адаптивный значок 108 dp, знак в безопасной зоне 66 dp. */
    private fun plate(context: Context, @DrawableRes glyph: Int): Bitmap {
        val side = (ADAPTIVE_DP * context.resources.displayMetrics.density).toInt()
        val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(ThemeTokens.dark.s2.toArgb())
        val drawable = ContextCompat.getDrawable(context, glyph) ?: return bitmap
        val inset = (side * (1f - GLYPH_SHARE) / 2).toInt()
        drawable.setBounds(inset, inset, side - inset, side - inset)
        drawable.draw(canvas)
        return bitmap
    }

    private const val ADAPTIVE_DP = 108
    private const val GLYPH_SHARE = 0.5f
}
