package com.folzy.sonar.features.library

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceInfo
import com.folzy.sonar.core.model.ServiceRegistry

// Знак сервиса: значок и цвет по реестру, круглый бейдж в углу обложки — `LibraryServices.icon/tint` и `ServiceBadge`
// из `ServicePlaylistsBlock.swift` iPhone.

private const val ICON_RATIO = 0.56f
private const val EDGE_ALPHA = 0.25f

@DrawableRes
fun serviceIcon(id: ServiceID): Int = when (id) {
    ServiceID.Sc -> R.drawable.ic_soundcloud
    ServiceID.Ym -> R.drawable.ic_yandex_music
    ServiceID.Yt -> R.drawable.ic_youtube_music
    ServiceID.Vk -> R.drawable.ic_vk
    ServiceID.Sp -> R.drawable.ic_spotify
    ServiceID.Local -> R.drawable.ic_music
}

/** Цвет знака из реестра (`#RRGGBB`); не разобрался — [fallback]. */
fun serviceTint(info: ServiceInfo, fallback: Color): Color =
    runCatching { Color(("FF" + info.color.removePrefix("#")).toLong(16)) }.getOrDefault(fallback)

@Composable
fun ServiceBadge(id: ServiceID, size: Dp, modifier: Modifier = Modifier) {
    val info = ServiceRegistry.info(id)
    Box(
        modifier
            .size(size)
            .semantics { contentDescription = t(info.name) }
            .background(serviceTint(info, Color.Gray), CircleShape)
            .border(1.dp, Color.Black.copy(alpha = EDGE_ALPHA), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(serviceIcon(id)), contentDescription = null, tint = Color.White, modifier = Modifier.size(size * ICON_RATIO))
    }
}
