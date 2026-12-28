package com.folzy.sonar.features.player

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.theme.LocalMobileLook
import com.folzy.sonar.ui.theme.MobileLook
import com.folzy.sonar.ui.theme.Theme

internal fun playerTitleAlignment(raw: String) = when (raw) {
    "center" -> Alignment.CenterHorizontally
    "right" -> Alignment.End
    else -> Alignment.Start
}

@Composable
internal fun ArtistAvatar(url: String?, size: Dp) {
    if (!url.isNullOrBlank() && LocalMobileLook.current.flag(MobileLook.AVATARS)) {
        CoverImage(url, size, size / 2)
        Spacer(Modifier.width(5.dp))
    }
}

@Composable
internal fun PlayerBlurredBackground() {
    val artwork = blurredPlayerArtwork() ?: return
    Image(artwork, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    Box(Modifier.fillMaxSize().background(Theme.background.copy(alpha = .55f)))
}

@Composable
internal fun playerCoverRadius(side: Dp, fallback: Dp) =
    if (LocalMobileLook.current.text(MobileLook.PLAYER_STYLE) == "vinyl") side / 2 else fallback

@Composable
internal fun StyledPlayerCover(
    url: String?, side: Dp, radius: Dp, playing: Boolean,
    modifier: Modifier = Modifier, onCover: ((Painter) -> Unit)? = null,
) {
    if (LocalMobileLook.current.text(MobileLook.PLAYER_STYLE) != "vinyl") {
        CoverImage(url, side, radius, modifier, onCover)
        return
    }
    val angle = remember(url) { Animatable(0f) }
    val rotate = playing && rememberPlayerMotionAllowed()
    // При паузе угол остаётся тем же. Обновляется только слой обложки.
    LaunchedEffect(rotate, angle) {
        if (rotate) while (true) {
            withFrameNanos { }
            angle.animateTo(360f, tween(((360f - angle.value) * 50).toInt().coerceAtLeast(1), easing = LinearEasing))
            angle.snapTo(0f)
        }
    }
    Box(Modifier.size(side), contentAlignment = Alignment.Center) {
        CoverImage(url, side, radius, modifier.graphicsLayer { rotationZ = angle.value }, onCover)
        Box(Modifier.size(side * .12f).background(Theme.background, CircleShape))
    }
}
