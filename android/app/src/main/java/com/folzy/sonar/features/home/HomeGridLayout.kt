package com.folzy.sonar.features.home

/** Как в WaveModeLayout на iPhone: помещаются самое длинное переведенное
 * название при текущем шрифте и значок — показываем две колонки. */
internal fun waveTileColumns(widthDp: Float, gapDp: Float, chromeDp: Float, widestTitleDp: Float): Int =
    if (widthDp > 0f && (widthDp - gapDp) / 2f >= chromeDp + widestTitleDp) 2 else 1

/** Только целые колонки: портретный телефон переносит категории вниз без бокового скролла.
 * Измерения относятся к самому блоку, уже без полей экрана. */
internal fun chartColumnsPerRow(widthDp: Float, gapDp: Float, minWidthDp: Float, count: Int): Int {
    if (count < 1) return 1
    return ((widthDp + gapDp) / (minWidthDp + gapDp)).toInt().coerceIn(1, count)
}
