package com.folzy.sonar.features.player

import android.animation.ValueAnimator
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.MarqueeSpacing
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.TypeScale
import com.folzy.sonar.ui.theme.Theme

/** Existing readable foreground inks; backgrounds now follow selected artwork material. */
internal val PlayerMatteInk: Color @Composable @ReadOnlyComposable get() = Theme.text
internal val PlayerMatteSecondary: Color @Composable @ReadOnlyComposable
    get() = Color(PlayerSurfacePolicy.secondaryInk(Theme.tokens.light).argb)

internal val QueueFooterTouchHeight = 48.dp
private val QueueFooterWidth = 188.dp
internal val QueueFooterSideGap = 8.dp
internal val QueueFooterMinInlineWidth = QueueFooterWidth + QueueFooterSideGap * 2

/** Center slot below the seek bar. Only the text node scrolls; the clickable plate and artwork do not. */
@Composable
internal fun PlayerQueueFooter(next: Track, onOpenQueue: () -> Unit, modifier: Modifier = Modifier, cue: String? = null) {
    val prefix = if (cue == null) t("Далее") else t("Blend в {time}", mapOf("time" to cue))
    val label = (prefix + " · " + next.title).trimEnd()
    val spoken = if (next.artist.isBlank()) label else "$label, " + next.artist
    val animateText = rememberPlayerMotionAllowed()
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Box(
            modifier
                .widthIn(max = QueueFooterWidth)
                .heightIn(min = QueueFooterTouchHeight)
                .pressable(scale = 1f, onClick = onOpenQueue)
                .semantics { contentDescription = spoken },
            contentAlignment = Alignment.Center,
        ) {
            Row(
                Modifier.heightIn(min = 32.dp)
                    .clip(CircleShape)
                    .playerSurface(PlayerSurfaceRole.Next, CircleShape)
                    .padding(start = 5.dp, end = 9.dp, top = 4.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CoverImage(next.coverUrl, 23.dp, 5.dp)
                key(next.ref) {
                    Text(
                        text = label,
                        style = TypeScale.small.style(FontWeight.SemiBold),
                        color = PlayerMatteInk,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                            .then(if (animateText) Modifier.basicMarquee(
                                iterations = Int.MAX_VALUE,
                                repeatDelayMillis = 1200,
                                initialDelayMillis = 1200,
                                spacing = MarqueeSpacing(24.dp),
                                velocity = 24.dp,
                            ) else Modifier)
                            .clearAndSetSemantics {},
                    )
                }
            }
        }
    }
}

/** basicMarquee only moves overflowing text; when reduced motion changes it must leave the tree. */
@Composable
internal fun rememberPlayerMotionAllowed(): Boolean {
    val resolver = LocalContext.current.contentResolver
    fun allowed(): Boolean = ValueAnimator.areAnimatorsEnabled() &&
        Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    var enabled by remember(resolver) { mutableStateOf(allowed()) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                enabled = allowed()
            }
        }
        val uri = Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE)
        val registered = runCatching { resolver.registerContentObserver(uri, false, observer) }.isSuccess
        enabled = allowed()
        onDispose { if (registered) resolver.unregisterContentObserver(observer) }
    }
    return enabled && com.folzy.sonar.ui.theme.LocalMobileLook.current.flag(com.folzy.sonar.ui.theme.MobileLook.MOTION)
}
