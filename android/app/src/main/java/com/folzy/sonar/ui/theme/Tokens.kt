package com.folzy.sonar.ui.theme

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Сетка интерфейса (IOS_COMPACT Э3, макет `design/ios-compact/`) — та же шкала, что у ПК (`theme/tokens.css`) и
// iPhone: отступы `Sp` = `--sp-1…8`, кегли `TypeScale` = `--fs-*`, контролы `Ctl` = `--ctl-s/m/l`.
// Менять в обоих местах: ios/Sonar/DesignSystem/Tokens.swift (имена и значения те же).
// Исключение — только Android: `IconSize` и `Line` ниже в Tokens.swift не зеркалятся. Радиусов, теней и размеров значков
// в `Sp` нет и быть не должно: `Sp` — только отступы и промежутки.

/** Отступы: 4 · 8 · 12 · 16 · 24 · 32 · 48 · 64. */
object Sp {
    val s1: Dp = 4.dp
    val s2: Dp = 8.dp
    val s3: Dp = 12.dp
    val s4: Dp = 16.dp
    val s5: Dp = 24.dp
    val s6: Dp = 32.dp
    val s7: Dp = 48.dp
    val s8: Dp = 64.dp

    /** Поле экрана компактного вида. */
    val gutter: Dp = 20.dp
}

/** Высота контролов: 32 · 40 · 48. */
object Ctl {
    val s: Dp = 32.dp
    val m: Dp = 40.dp
    val l: Dp = 48.dp
}

/** Размеры иконок (только Android: на iPhone иконки — SF Symbols по кеглю текста): 16 · 20 · 24. */
object IconSize {
    val s: Dp = 16.dp
    val m: Dp = 20.dp
    val l: Dp = 24.dp
}

/** Толщина линий (только Android): тонкая рамка и акцентная рамка / кольцо загрузки. */
object Line {
    val hair: Dp = 1.dp
    val strong: Dp = 2.dp
}

/**
 * Кегли в sp: растут вместе с системным размером шрифта (аналог «Крупного текста» iPhone).
 * display 28 bold · h2 24 semibold · sub 20 semibold · body 16 · small 14 · meta 12.
 */
enum class TypeScale(val size: Float, val weight: FontWeight) {
    display(28f, FontWeight.Bold),
    h2(24f, FontWeight.SemiBold),
    sub(20f, FontWeight.SemiBold),
    body(16f, FontWeight.Normal),
    small(14f, FontWeight.Normal),
    meta(12f, FontWeight.Normal),
    ;

    /** Как `.sonarFont(scale, weight:, mono:)`: свой вес поверх шкалы, `mono` — цифры одной ширины. */
    fun style(weight: FontWeight? = null, mono: Boolean = false): TextStyle = TextStyle(
        fontSize = size.sp,
        fontWeight = weight ?: this.weight,
        fontFeatureSettings = if (mono) "tnum" else null,
    )
}
