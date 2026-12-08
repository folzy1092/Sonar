package com.folzy.sonar.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.folzy.sonar.core.library.Covers

// Обложка своего плейлиста — порт `PlaylistCollage` iPhone (`SonarPlaylistViews.swift`): четыре разные обложки сеткой 2×2,
// меньше четырёх — первая, пусто — нота на поверхности (её рисует `CoverImage` без ссылки). Выбор обложек — `Covers.collage`.

private const val GRID_SIDE = 2

/** @param covers результат `Covers.collage`: 4, 1 или 0 адресов. */
@Composable
fun PlaylistCollage(covers: List<String>, size: Dp, cornerRadius: Dp, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(cornerRadius)
    if (covers.size < Covers.COLLAGE_SIZE) {
        CoverImage(covers.firstOrNull(), size, cornerRadius, modifier)
        return
    }
    val cell = size / GRID_SIDE
    Box(modifier.size(size).clip(shape)) {
        Column {
            for (row in 0 until GRID_SIDE) {
                Row {
                    for (column in 0 until GRID_SIDE) {
                        CoverImage(covers[row * GRID_SIDE + column], cell, 0.dp)
                    }
                }
            }
        }
    }
}
