package com.folzy.sonar.ui.components

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import kotlinx.coroutines.delay

// Ожидание без мигания (навык loaders): до 100 мс на экране ничего, дольше — каркас будущих строк той же геометрии,
// с мягким дыханием прозрачности. Спиннера на полстраницы нет.

/** Через сколько показывать каркас: быстрые ответы не мигают. */
const val SKELETON_DELAY_MS = 100L
private const val PULSE_MS = 900
private const val PULSE_LOW = 0.45f
private const val ROW_COUNT = 7
private val RowHeight = 56.dp
private val CoverSide = 44.dp

/** Серый блок каркаса. */
@Composable
fun SkeletonBlock(modifier: Modifier = Modifier, radius: Dp = 6.dp, circle: Boolean = false) {
    val shape = if (circle) CircleShape else RoundedCornerShape(radius)
    Box(modifier.background(Theme.raised, shape))
}

/** Обёртка: выдерживает [SKELETON_DELAY_MS] и дышит; пока ждём — пустое место. */
@Composable
fun SkeletonHost(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(SKELETON_DELAY_MS)
        visible = true
    }
    if (!visible) return
    val pulse = rememberInfiniteTransition(label = "skeleton")
    val alpha by pulse.animateFloat(
        initialValue = 1f,
        targetValue = PULSE_LOW,
        animationSpec = infiniteRepeatable(tween(PULSE_MS), RepeatMode.Reverse),
        label = "skeleton-alpha",
    )
    Box(modifier.alpha(alpha)) { content() }
}

/** Каркас списка треков: обложка 44, две строки текста, длительность. */
@Composable
fun TrackRowsSkeleton(modifier: Modifier = Modifier, rows: Int = ROW_COUNT) {
    SkeletonHost(modifier) {
        Column(Modifier.fillMaxWidth()) {
            repeat(rows) { index ->
                Row(
                    Modifier.fillMaxWidth().height(RowHeight),
                    horizontalArrangement = Arrangement.spacedBy(Sp.s3),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SkeletonBlock(Modifier.size(CoverSide), radius = 6.dp)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        SkeletonBlock(Modifier.fillMaxWidth(if (index % 2 == 0) 0.6f else 0.45f).height(14.dp), radius = 4.dp)
                        SkeletonBlock(Modifier.fillMaxWidth(0.3f).height(11.dp), radius = 4.dp)
                    }
                    SkeletonBlock(Modifier.width(28.dp).height(11.dp), radius = 4.dp)
                }
            }
        }
    }
}
