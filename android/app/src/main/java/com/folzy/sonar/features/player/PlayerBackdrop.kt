package com.folzy.sonar.features.player

import android.os.Build
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.folzy.sonar.ui.components.CoverImage

// Фон полного плеера в виде «Большой» — порт `background` из ios/Sonar/Features/Player/FullPlayerView.swift: обложка на весь
// экран, от места, где начинается название, под ней проявляется её же размытая копия (к низу сильнее) и лёгкое затемнение
// под кнопки. Область между шапкой и названием прозрачная — обложка видна из фона.

/**
 * Числа вида «Большой». Менять в обоих местах: ios FullPlayerView.swift (`largeBlurStart`, `largeMidAt`, `largeBlurMid`,
 * `largeBlurBottom`, `largeBlurRadius`, `largeShadeMid`, `largeShade`).
 */
internal object PlayerBackdropSpec {
    /** С какой доли высоты экрана начинаются размытие и затемнение (чуть выше названия). */
    const val blurStart = 0.40f

    /** Доля высоты, где лежат название и строка текста: к ней размытие и затемнение уже заметные. */
    const val midAt = 0.58f

    /** Непрозрачность размытой копии в средней точке. */
    const val blurMid = 0.6f

    /** Непрозрачность размытой копии у самого низа. */
    const val blurBottom = 0.95f

    /** Радиус размытия, dp. */
    const val blurRadiusDp = 28

    /** Затемнение в средней точке. */
    const val shadeMid = 0.65f

    /** Затемнение низа под кнопки. */
    const val shade = 0.9f

    /** Масштаб размытой копии: край размытия не должен светлеть прозрачной каймой. */
    const val blurScale = 1.06f

    /** Размытие поддерживает Android 12 и новее. */
    const val BLUR_MIN_SDK = 31

    /** Без размытия (Android 11 и старше) затемнение чуть сильнее, чтобы текст всё равно читался. */
    const val SHADE_WITHOUT_BLUR = 0.95f

    /** То же для средней точки. */
    const val SHADE_MID_WITHOUT_BLUR = 0.75f

    const val FADE_MS = 300

    fun shadeFor(blurSupported: Boolean): Float = if (blurSupported) shade else SHADE_WITHOUT_BLUR

    fun shadeMidFor(blurSupported: Boolean): Float = if (blurSupported) shadeMid else SHADE_MID_WITHOUT_BLUR
}

@Composable
fun PlayerLargeBackdrop(coverUrl: String?, modifier: Modifier = Modifier) {
    val blurSupported = Build.VERSION.SDK_INT >= PlayerBackdropSpec.BLUR_MIN_SDK
    Box(modifier.fillMaxSize().background(Color.Black)) {
        // смена трека — плавно: старая обложка гаснет, новая проявляется
        Crossfade(targetState = coverUrl, animationSpec = tween(PlayerBackdropSpec.FADE_MS), label = "playerBackdrop") { url ->
            BoxWithConstraints(Modifier.fillMaxSize()) {
                // CoverImage квадратный: берём большую сторону, лишнее срезает Box (Crop заполняет весь экран)
                val side = maxOf(maxWidth, maxHeight)
                CoverImage(url, side, 0.dp, Modifier.fillMaxSize())
                if (blurSupported) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                scaleX = PlayerBackdropSpec.blurScale
                                scaleY = PlayerBackdropSpec.blurScale
                                compositingStrategy = CompositingStrategy.Offscreen
                            }
                            .drawWithContent {
                                drawContent()
                                drawRect(
                                    Brush.verticalGradient(
                                        0f to Color.Transparent,
                                        PlayerBackdropSpec.blurStart to Color.Transparent,
                                        PlayerBackdropSpec.midAt to Color.Black.copy(alpha = PlayerBackdropSpec.blurMid),
                                        1f to Color.Black.copy(alpha = PlayerBackdropSpec.blurBottom),
                                    ),
                                    blendMode = BlendMode.DstIn,
                                )
                            }
                            .blur(PlayerBackdropSpec.blurRadiusDp.dp),
                    ) {
                        CoverImage(url, side, 0.dp, Modifier.fillMaxSize())
                    }
                }
            }
        }
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        PlayerBackdropSpec.blurStart to Color.Transparent,
                        PlayerBackdropSpec.midAt to Color.Black.copy(alpha = PlayerBackdropSpec.shadeMidFor(blurSupported)),
                        1f to Color.Black.copy(alpha = PlayerBackdropSpec.shadeFor(blurSupported)),
                    ),
                ),
        )
    }
}
