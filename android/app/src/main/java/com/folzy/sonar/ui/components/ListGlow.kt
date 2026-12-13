package com.folzy.sonar.ui.components

import android.os.Build
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.folzy.sonar.ui.theme.Theme

// Плавный цвет сверху системного списка — порт `ListGlow` / `ListMelt` iPhone (`DesignSystem/Components/ListGlow.swift`).
// Любимые: «Расплав» — настоящие обложки трёх последних лайков, размытые и перетекающие друг в друга; Скачанные — один цвет.
// Без линий, колец и пятен от себя. Размытие (`Modifier.blur`) работает с Android 12; ниже — ровный цвет темы.

/** От верха экрана до нижнего края кнопки «Слушать»: ниже цвета нет, строки лежат на тёмном фоне. Подгоняется по живому экрану (на iPhone то же — `ListGlow.reach`). */
private val MeltHeight = 440.dp
private val GlowHeight = 440.dp
private val MeltBlur = 34.dp
private const val DARK_PEAK = 0.62f
private const val LIGHT_PEAK = 0.40f

/** Что рисовать сверху страницы: цвета (один — ровный) и, если есть, обложки для «Расплава». */
class ListGlowSpec(val colors: List<Color>, val covers: List<String> = emptyList())

/** Свечение сверху страницы; стоит под содержимым и шапкой, к низу тает в фон. [scroll] — на сколько пикселей прокручен список: свечение уезжает вверх вместе с ним. */
@Composable
fun ListGlow(spec: ListGlowSpec, modifier: Modifier = Modifier, scroll: () -> Int = { 0 }) {
    val melt = spec.covers.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    Box(
        modifier
            .fillMaxWidth()
            .height(if (melt) MeltHeight else GlowHeight)
            .clipToBounds()
            .graphicsLayer { translationY = -scroll().coerceAtLeast(0).toFloat() },
    ) {
        if (melt) Melt(spec.covers) else Gradient(spec.colors.ifEmpty { listOf(Theme.accent) })
    }
}

@Composable
private fun Gradient(colors: List<Color>) {
    val peak = if (Theme.tokens.light) LIGHT_PEAK else DARK_PEAK
    val row = if (colors.size > 1) colors else listOf(colors.first(), colors.first())
    Box(
        Modifier
            .fillMaxWidth()
            .height(GlowHeight)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawRect(Brush.horizontalGradient(row))
                drawRect(
                    Brush.verticalGradient(0f to Color.Black.copy(alpha = peak), 0.35f to Color.Black.copy(alpha = peak * 0.42f), 1f to Color.Transparent),
                    blendMode = BlendMode.DstIn,
                )
            },
    )
}

@Composable
private fun Melt(covers: List<String>) {
    val light = Theme.tokens.light
    val width = LocalConfiguration.current.screenWidthDp.dp
    val side = width * 0.64f
    val step = if (covers.size > 1) (width * 1.3f - side) / (covers.size - 1) else 0.dp
    val context = LocalContext.current
    // насыщенность 1,35 и яркость как у iPhone (−12 % тёмная, +5 % светлая)
    val filter = remember(light) {
        val matrix = ColorMatrix().apply { setToSaturation(1.35f) }
        val bright = if (light) 1.05f else 0.88f
        matrix *= ColorMatrix(floatArrayOf(bright, 0f, 0f, 0f, 0f, 0f, bright, 0f, 0f, 0f, 0f, 0f, bright, 0f, 0f, 0f, 0f, 0f, 1f, 0f))
        ColorFilter.colorMatrix(matrix)
    }
    Box(
        Modifier
            .fillMaxWidth()
            .height(MeltHeight)
            .graphicsLayer {
                compositingStrategy = CompositingStrategy.Offscreen
                alpha = if (light) 0.7f else 1f
            }
            .drawWithContent {
                drawContent()
                drawRect(Brush.verticalGradient(0.4f to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
            },
    ) {
        covers.forEachIndexed { index, url ->
            AsyncImage(
                model = url,
                contentDescription = null,
                imageLoader = CoverLoader.get(context),
                contentScale = ContentScale.Crop,
                colorFilter = filter,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .offset(x = -width * 0.18f + step * index, y = (-40).dp)
                    .width(side)
                    .height(MeltHeight)
                    .blur(MeltBlur),
            )
        }
    }
}
