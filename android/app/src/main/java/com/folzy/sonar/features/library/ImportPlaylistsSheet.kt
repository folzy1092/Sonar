package com.folzy.sonar.features.library

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.importer.ImportBackend
import com.folzy.sonar.core.importer.PlaylistImport
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceInfo
import com.folzy.sonar.core.model.ServicePlaylist
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.providers.ServiceErrorText
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.core.storage.PlaylistCopySize
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// «+» → «Импорт из сервисов» — порт `ImportPlaylistsSheet` iPhone (`ServicePlaylistsBlock.swift`): плейлисты всех
// подключённых сервисов, «Перенести» делает свой плейлист Sonar из их треков как есть, без поиска пар.

private class CopyRequest(val title: String, val size: PlaylistCopySize, val answer: CompletableDeferred<Boolean>)

private val CoverSide = 52.dp
private val CoverRadius = 12.dp
private val BadgeSide = 20.dp
private val ActionWidth = 44.dp
private val ButtonHeight = 34.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImportPlaylistsSheet(
    playlists: List<ServicePlaylist>,
    ownerGeneration: Long,
    store: PlaylistStore,
    backend: ImportBackend,
    onConnect: (ServiceID) -> Unit,
    onDismiss: () -> Unit,
) {
    val own by store.playlists.collectAsState()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(emptySet<String>()) }
    var done by remember { mutableStateOf(emptySet<String>()) }
    var failed by remember { mutableStateOf(emptyMap<String, String>()) }
    val moved = LibraryServices.moved(own)
    val dialogs = remember { Mutex() }
    var confirmation by remember { mutableStateOf<CopyRequest?>(null) }

    suspend fun confirm(title: String, count: Int, total: Int) = dialogs.withLock {
        if (ownerGeneration != SonarApp.account.ownerGeneration.value) return@withLock false
        val size = PlaylistCopySize(total, store.limited())
        if (size.count != count) return@withLock false
        val result = CompletableDeferred<Boolean>()
        confirmation = CopyRequest(title, size, result)
        try { result.await() } finally { confirmation = null }
    }

    confirmation?.let { request -> PlaylistCopyConfirmation(request.title, request.size) { request.answer.complete(it) } }

    fun transfer(playlist: ServicePlaylist) {
        busy = busy + playlist.ref
        failed = failed - playlist.ref
        scope.launch {
            try {
                PlaylistImport.transfer(playlist, backend, store, { count, total ->
                    confirm(playlist.title, count, total)
                }) { edit ->
                    SonarApp.account.withCurrentOwner(ownerGeneration, edit)
                }
                done = done + playlist.ref
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failed = failed + (playlist.ref to ServiceErrorText.text(error, Service.fromRef(playlist.ref), ServiceErrorText.Subject.List))
            } finally {
                busy = busy - playlist.ref
            }
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Theme.background) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = Sp.gutter),
            verticalArrangement = Arrangement.spacedBy(Sp.s5),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(t("Импорт"), style = TypeScale.sub.style(FontWeight.SemiBold), color = Theme.text, modifier = Modifier.weight(1f))
                Text(
                    text = t("Готово"),
                    style = TypeScale.body.style(FontWeight.SemiBold),
                    color = Theme.accent,
                    modifier = Modifier.pressable(onClick = onDismiss).padding(vertical = Sp.s2),
                )
            }
            Text(
                t("Свой плейлист Sonar из плейлиста сервиса: треки разных сервисов потом можно смешивать."),
                style = TypeScale.small.style(),
                color = Theme.textSecondary,
            )
            for (service in LibraryServices.all) {
                ServiceSection(
                    service = service,
                    list = playlists.filter { ServiceRegistry.serviceOf(it.ref) == service.id },
                    moved = moved,
                    busy = busy,
                    done = done,
                    failed = failed,
                    onTransfer = ::transfer,
                    onConnect = { onDismiss(); onConnect(service.id) },
                )
            }
        }
    }
}

@Composable
private fun ServiceSection(
    service: ServiceInfo,
    list: List<ServicePlaylist>,
    moved: Set<String>,
    busy: Set<String>,
    done: Set<String>,
    failed: Map<String, String>,
    onTransfer: (ServicePlaylist) -> Unit,
    onConnect: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(serviceIcon(service.id)), null, tint = serviceTint(service, Theme.accent), modifier = Modifier.size(20.dp))
            Text(t(service.name), style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text)
        }
        if (list.isEmpty()) {
            Text(
                text = t("Не подключено — войти"),
                style = TypeScale.small.style(FontWeight.Medium),
                color = Theme.accent,
                modifier = Modifier.pressable(onClick = onConnect).padding(vertical = Sp.s2),
            )
        } else {
            for (playlist in list) {
                val state = when {
                    playlist.ref in busy -> RowAction.Busy
                    playlist.ref in moved || playlist.ref in done -> RowAction.Moved
                    else -> RowAction.Transfer
                }
                PlaylistRow(playlist, state, failed[playlist.ref]) { onTransfer(playlist) }
            }
        }
    }
}

private enum class RowAction { Transfer, Busy, Moved }

@Composable
private fun PlaylistRow(playlist: ServicePlaylist, action: RowAction, failure: String?, onTransfer: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ServicePlaylistCover(playlist, CoverSide, CoverRadius, badge = BadgeSide)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(playlist.title, style = TypeScale.body.style(FontWeight.Medium), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                text = failure ?: if (playlist.trackCount > 0) tracksCount(playlist.trackCount) else playlist.owner,
                style = TypeScale.meta.style(),
                color = if (failure == null) Theme.textSecondary else Theme.danger,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        when (action) {
            RowAction.Busy -> Box(Modifier.width(ActionWidth), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(20.dp), color = Theme.accent, strokeWidth = 2.dp)
            }
            RowAction.Moved -> Box(
                Modifier.width(ActionWidth).semantics { contentDescription = t("Уже в Sonar") },
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(R.drawable.ic_check), null, tint = Theme.accent, modifier = Modifier.size(20.dp))
            }
            RowAction.Transfer -> Box(
                Modifier
                    .height(ButtonHeight)
                    .pressable(scale = 0.97f, onClick = onTransfer)
                    .background(Theme.accent, CircleShape)
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(t("Перенести"), style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.accentInk, maxLines = 1)
            }
        }
    }
}
