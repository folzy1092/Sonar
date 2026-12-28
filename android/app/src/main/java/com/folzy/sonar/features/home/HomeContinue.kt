package com.folzy.sonar.features.home

import com.folzy.sonar.playback.privateListening
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.RemoteGraph
import com.folzy.sonar.core.account.FreeTestMode
import com.folzy.sonar.core.account.HiddenPlaylists
import com.folzy.sonar.core.account.PrivacyKey
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.playback.QueueLibrary
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.IconSize
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull

private fun resolve(state: PlaybackState): HomeResume? = HomeResume.resolve(
    state, PlaybackCommands.accountGeneration,
    PlaybackCommands.forwarder?.isActive == true || PlaybackCommands.handoffService()?.handoffBlocked != false,
    QueueLibrary(SonarApp.playlists, OfflineFlag.isOn, SonarApp.offline::isAvailable),
    HiddenPlaylists.ids(SonarApp.privacy.values.value[PrivacyKey.HIDDEN_PLAYLISTS]),
    SonarApp.removedTracks.refs.value,
)

@Composable
internal fun HomeContinue(player: PlayerController, active: Boolean) {
    if (!active || privateListening.state.collectAsState().value.active) return
    val paused = remember(player) {
        player.state.map { it.takeUnless { state -> state.isPlaying || state.current == null } }.distinctUntilChanged()
    }
    val shown = paused.collectAsState(initial = null).value ?: return
    val remote by remember { RemoteGraph.controller.ui.map { it.isActive }.distinctUntilChanged() }
        .collectAsState(RemoteGraph.controller.ui.value.isActive)
    if (remote) return
    val store = SonarApp.playlists
    val status by SonarApp.music.status.collectAsState()
    val candidate = remember(
        shown, store.selectionRevision.collectAsState().value, store.playlists.collectAsState().value,
        SonarApp.account.ownerGeneration.collectAsState().value, SonarApp.account.state.collectAsState().value,
        FreeTestMode.owner.collectAsState().value, SonarApp.privacy.values.collectAsState().value,
        SonarApp.downloads.downloaded.collectAsState().value, OfflineFlag.state.collectAsState().value,
        SonarApp.removedTracks.refs.collectAsState().value,
    ) { resolve(shown) } ?: return
    // Загружаем только карточку источника, без потока и без запуска плеера.
    var verified by remember(candidate, status) { mutableStateOf(candidate.local) }
    LaunchedEffect(candidate, status) {
        if (!candidate.local) {
            verified = try {
                withTimeoutOrNull(8_000) { candidate.verify(SonarApp.music::album, SonarApp.music::sharedTrack) } == true &&
                    resolve(player.state.value) == candidate
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }
    }
    if (!verified) return
    val count = t("Трек {n} из {total}", mapOf("n" to (candidate.row + 1).toString(), "total" to candidate.total.toString()))
    PersonalRow(
        t("Продолжить") + " · " + candidate.track.title, count + " · " + candidate.title,
        candidate.track.coverUrl, R.drawable.ic_play_fill,
    ) {
        val live = player.state.value
        if (status == SonarApp.music.status.value && resolve(live) == candidate) {
            PlaybackCommands.handoffService()?.resumeFromHome(live)
        }
    }
}

@Composable
internal fun HomeLiked(onOpen: () -> Unit) {
    val liked by SonarApp.library.liked.collectAsState()
    PersonalRow(t("Любимые"), tracksCount(liked.size), null, R.drawable.ic_chevron_right, onOpen)
}

@Composable
private fun PersonalRow(title: String, subtitle: String, cover: String?, icon: Int, onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Sp.gutter).padding(top = Sp.s3)
            .pressable(scale = 0.98f, onClick = onOpen)
            .background(Theme.raised, RoundedCornerShape(Sp.s4)).padding(Sp.s2),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon == R.drawable.ic_play_fill) CoverImage(cover, Ctl.l, Sp.s2)
        else Icon(painterResource(R.drawable.ic_heart_fill), null, Modifier.size(Ctl.l).padding(Sp.s3), tint = Theme.text)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
            Text(title, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.text,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = TypeScale.meta.style(), color = Theme.textSecondary,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Icon(painterResource(icon), null, Modifier.padding(end = Sp.s2).size(IconSize.m), tint = Theme.text)
    }
}
