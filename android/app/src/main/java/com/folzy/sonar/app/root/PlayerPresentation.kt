package com.folzy.sonar.app.root

import androidx.compose.runtime.*
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.lyrics.ReuploadDisplay
import com.folzy.sonar.core.text.TitlePair
import com.folzy.sonar.ui.theme.LocalMobileLook
import com.folzy.sonar.ui.theme.MobileLook
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class SettingsPlayer(
    val mini: MiniPlayerState?,
    val avatar: String?,
    val open: () -> Unit,
    val like: () -> Unit,
    val play: () -> Unit,
)
internal val LocalSettingsPlayer = compositionLocalOf<SettingsPlayer?> { null }

internal data class PlayerPresentation(val mini: MiniPlayerState?, val reupload: TitlePair?)
internal val LocalPlayerPresentation = compositionLocalOf { PlayerPresentation(null, null) }

/** Один раз при смене трека. Никаких запросов по таймеру или при перемотке. */
@Composable
internal fun rememberPlayerPresentation(source: MiniPlayerState?): PlayerPresentation {
    val enabled = LocalMobileLook.current.flag(MobileLook.REUPLOAD)
    val ref = source?.trackRef
    if (source == null || !enabled || source.showPauseNote || ref == null || !ReuploadDisplay.eligible(ref)) {
        return PlayerPresentation(source, null)
    }
    val label by key(ref, source.artist, source.title) {
        produceState<TitlePair?>(null) {
            value = withContext(Dispatchers.Default) {
                ReuploadDisplay.title(SonarApp.lyrics.displayRules(), ref, source.artist, source.title)
            }
        }
    }
    val pair = label ?: return PlayerPresentation(source, null)
    return PlayerPresentation(source.copy(title = pair.title,
        artist = pair.artist + " · " + t("залил") + " " + source.artist), pair)
}
