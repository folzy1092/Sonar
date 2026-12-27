package com.folzy.sonar.features.home

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow

internal data class HomeFrame(val key: String, val top: Int, val height: Int)
internal data class HomePoint(val index: Int, val offset: Int)

/** LazyColumn сама удерживает ключ при перестановке, но не при удалении или исчезновении его содержимого. */
internal class HomeReadingPosition {
    private var lastOrder = emptyList<String>()
    private var previous = emptyList<HomeFrame>()
    private var reading: HomeFrame? = null

    fun update(order: List<String>, frames: List<HomeFrame>, scrolling: Boolean, atTop: Boolean): HomePoint? {
        val before = reading
        val oldOrder = lastOrder
        val oldFrames = previous
        previous = frames
        lastOrder = order
        reading = if (scrolling || atTop) null else frames.find { it.top <= 0 && it.top + it.height > 0 }
        if (before == null || scrolling) return null
        val current = frames.find { it.key == before.key }
        val changed = order != oldOrder || frames.any { row ->
            oldFrames.any { it.key == row.key && it.height != row.height }
        }
        if (!changed) return null
        val index = order.indexOf(before.key)
        val target = if (index >= 0 && current?.height != 0) {
            val limit = (current?.height ?: before.height) - 1
            HomePoint(index, (-before.top).coerceIn(0, limit))
        } else {
            val oldIndex = oldOrder.indexOf(before.key)
            if (oldIndex < 0) return null
            val adjacent = oldOrder.drop(oldIndex + 1) + oldOrder.take(oldIndex).asReversed()
            val key = adjacent.firstOrNull { id ->
                id in order && frames.find { it.key == id }?.height != 0 &&
                    !(frames.none { it.key == id } && oldFrames.any { it.key == id && it.height == 0 })
            } ?: return null
            HomePoint(order.indexOf(key), 0)
        }
        return target.takeUnless { point -> frames.any { it.key == order[point.index] && it.top == -point.offset } }
    }
}

@Composable
internal fun KeepHomeReading(list: LazyListState, order: List<String>, active: Boolean) {
    val keys by rememberUpdatedState(order)
    LaunchedEffect(list, active) {
        if (!active) return@LaunchedEffect
        val position = HomeReadingPosition()
        snapshotFlow { Triple(list.layoutInfo, list.isScrollInProgress, keys) }.collect { (layout, scrolling, current) ->
            if (layout.totalItemsCount != current.size || layout.visibleItemsInfo.any { current.getOrNull(it.index) != it.key }) {
                return@collect // новые ключи уже приняты, а измерение ещё относится к старому списку
            }
            if (scrolling) {
                position.update(current, emptyList(), true, false)
                return@collect
            }
            val frames = layout.visibleItemsInfo.map { HomeFrame(it.key as String, it.offset, it.size) }
            val target = position.update(current, frames, false, !list.canScrollBackward)
            if (target != null && !list.isScrollInProgress) list.requestScrollToItem(target.index, target.offset)
        }
    }
}
