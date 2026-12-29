package com.folzy.sonar.features.library

import com.folzy.sonar.playback.blend.SetList
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.PlaylistContents
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.core.storage.PlaylistCopySize
import com.folzy.sonar.features.offline.DownloadAllButton
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.HintCard
import com.folzy.sonar.ui.components.MenuItem
import com.folzy.sonar.ui.components.PopupMenu
import com.folzy.sonar.ui.components.SkeletonHost
import com.folzy.sonar.ui.components.TrackRowsSkeleton
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow

// Плейлист сервиса (SoundCloud, Яндекс) — порт ветки `.service` из `PlaylistScreen` iPhone и `SaveToMine.swift`: обложка 220,
// треки, кнопка ⊕ «В мои плейлисты». Уже перенесённый — «Уже в Sonar» с «Открыть» и «Ещё копия». Список строк — общий
// `TrackListScreen`, без свайпа «убрать»: чужой плейлист не правим.

private val CoverSide = 220.dp
private val CoverRadius = 24.dp
private const val GLOW_ALPHA = 0.35f
private const val HEART_ART_ALPHA = 0.75f
private val HeartInset = 24.dp
private val HeartSide = 40.dp
private const val SKELETON_ROWS = 8

/** Быстрый второй тап по ⊕ не делает вторую копию. */
private const val DOUBLE_TAP_MS = 1_000L

/** Сколько висит плашка «Сохранено в мои плейлисты» (`SaveToMine.toastSeconds` на iPhone). */
private const val SAVED_NOTICE_MS = 4_000L

/** Только что созданный плейлист — для плашки с «Открыть». */
private data class SavedPlaylist(val id: String, val name: String)

@Composable
fun ServicePlaylistScreen(
    model: ServicePlaylistModel,
    ref: String,
    title: String,
    store: PlaylistStore,
    currentRef: Flow<String?>,
    env: PageEnv,
    onPlay: (tracks: List<Track>, index: Int, context: String) -> Unit,
    onOpenPlaylist: (id: String, name: String) -> Unit,
) {
    val state by model.page.state.collectAsState()
    val playing by currentRef.collectAsState(initial = null)
    val offline by OfflineFlag.state.collectAsState()
    val loaded = (state as? PageState.Loaded)?.value
    val tracks = loaded?.tracks.orEmpty()
    val shownTitle = loaded?.head?.title ?: title
    val serviceStatus by SonarApp.music.status.collectAsState()
    fun serviceOwner(status: com.folzy.sonar.core.providers.MusicCore.Status) =
        when (ServiceRegistry.serviceOf(ref)) {
            ServiceID.Sc -> status.soundCloud
            ServiceID.Ym -> status.yandex
            ServiceID.Sp -> status.spotify
            ServiceID.Yt -> status.youtube
            else -> null
        }?.uid
    val source = remember(model, ref, loaded) { SetList("service", ref, serviceOwner(serviceStatus)) }
    var saved by remember { mutableStateOf<SavedPlaylist?>(null) }
    Box(Modifier.fillMaxSize()) {
        TrackListScreen(
            showDownloads = true,
            tracks = tracks,
            title = shownTitle,
            subtitle = loaded?.let(::subtitle).orEmpty(),
            art = { ServiceArt(loaded) },
            empty = if (loaded != null && tracks.isEmpty()) ListEmpty.Service else null,
            currentRef = playing,
            env = env,
            onPlay = { list, index -> onPlay(list, index, shownTitle) },
            onRemove = { _, _ -> null },
            onUndo = {},
            titleInHeader = true,
            removable = false,
            placeholder = placeholderFor(state, model::retry),
            headerMenu = { showUndo, _ ->
                if (loaded != null && source.serviceOwner == serviceOwner(serviceStatus)) {
                    ListToolsMenu(shownTitle, tracks, dupes = null, showUndo = showUndo, setList = source,
                        valid = { model.ownerGeneration == SonarApp.account.ownerGeneration.value &&
                            source.serviceOwner == serviceOwner(SonarApp.music.status.value) })
                }
            },
            actions = {
                DownloadAllButton(tracks)
                if (loaded != null && !offline && ServicePlaylistLogic.canSave(tracks.size)) {
                    SaveToMineButton(store, model.ownerGeneration, ref, shownTitle, tracks, onOpenPlaylist, onSaved = { saved = it })
                }
            },
        )
        saved?.let { created ->
            LaunchedEffect(created) {
                delay(SAVED_NOTICE_MS)
                saved = null
            }
            UndoBar(
                text = t("Сохранено в мои плейлисты"),
                actionLabel = t("Открыть"),
                onUndo = {
                    saved = null
                    onOpenPlaylist(created.id, created.name)
                },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = env.padding.calculateBottomPadding())
                    .padding(horizontal = PageGutter),
            )
        }
    }
}

private fun subtitle(contents: PlaylistContents): String {
    val count = tracksCount(contents.tracks.size)
    val owner = contents.head.owner
    return if (owner.isEmpty()) count else "$owner · $count"
}

private fun placeholderFor(state: PageState<PlaylistContents>, retry: () -> Unit): (@Composable () -> Unit)? = when (state) {
    PageState.Loading -> {
        { SkeletonHost(Modifier.padding(top = Sp.s5)) { TrackRowsSkeleton(rows = SKELETON_ROWS) } }
    }
    is PageState.Failed -> {
        { HintCard(R.drawable.ic_info, state.message, Modifier.padding(top = Sp.s6), actionLabel = t("Повторить"), onAction = retry) }
    }
    is PageState.Loaded -> null
}

/** Обложка 220 с мягким свечением; «Лайки» без картинки — сердце, пока плейлист не прочитан — нота. */
@Composable
private fun ServiceArt(contents: PlaylistContents?) {
    val glow = Modifier.shadow(
        elevation = 24.dp,
        shape = RoundedCornerShape(CoverRadius),
        ambientColor = Theme.glow.copy(alpha = GLOW_ALPHA),
        spotColor = Theme.glow.copy(alpha = GLOW_ALPHA),
    )
    val head = contents?.head
    if (head != null && LibraryServices.isLikes(head) && head.coverUrl == null) {
        Box(
            glow.size(CoverSide).clip(RoundedCornerShape(CoverRadius)).background(Theme.raised.copy(alpha = HEART_ART_ALPHA)),
            contentAlignment = Alignment.BottomStart,
        ) {
            Icon(painterResource(R.drawable.ic_heart_fill), null, tint = Theme.text, modifier = Modifier.padding(HeartInset).size(HeartSide))
        }
    } else {
        CoverImage(head?.coverUrl, CoverSide, CoverRadius, glow)
    }
}

/** ⊕ «В мои плейлисты»; когда уже перенесён — ✓ «Уже в Sonar» с меню «Открыть» и «Ещё копия». */
@Composable
private fun SaveToMineButton(
    store: PlaylistStore,
    ownerGeneration: Long,
    ref: String,
    title: String,
    tracks: List<Track>,
    onOpenPlaylist: (id: String, name: String) -> Unit,
    onSaved: (SavedPlaylist) -> Unit,
) {
    val own by store.playlists.collectAsState()
    val existing = own.firstOrNull { it.sourceRef == ref }
    val button = ServicePlaylistLogic.button(existing)
    var menu by remember { mutableStateOf(false) }
    var lastSave by remember { mutableLongStateOf(0L) }
    val copyWord = t("копия")

    // sourceRef — только у первой копии: она помнит, что плейлист уже в Sonar; «Ещё копия» — простой плейлист без источника
    val unique = remember(tracks) { tracks.distinctBy { it.ref } }
    var pending by remember(ownerGeneration, ref, unique) { mutableStateOf<Pair<String?, PlaylistCopySize>?>(null) }
    fun copy(sourceRef: String?, size: PlaylistCopySize) {
        SonarApp.account.withCurrentOwner(ownerGeneration) {
            if (size.limited != store.limited() || OfflineFlag.isOn) return@withCurrentOwner null
            val name = PlaylistCopy.copyName(title, store.playlists.value.map { it.name }, copyWord)
            store.createImported(name, unique.take(size.count), sourceRef)?.let { SavedPlaylist(it, name) }
        }?.let(onSaved)
    }

    fun requestCopy(sourceRef: String?) {
        val size = PlaylistCopySize(unique.size, store.limited())
        if (size.needsConfirmation) pending = sourceRef to size else copy(sourceRef, size)
    }
    pending?.let { (sourceRef, size) ->
        PlaylistCopyConfirmation(title, size) { confirmed ->
            pending = null
            if (confirmed) copy(sourceRef, size)
        }
    }

    fun onTap() {
        if (button == SaveButton.AlreadyInSonar) {
            menu = true
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastSave < DOUBLE_TAP_MS) return
        lastSave = now
        requestCopy(ref)
    }

    Box {
        CircleButton(
            icon = if (button == SaveButton.SaveToMine) R.drawable.ic_add_circle else R.drawable.ic_check,
            contentDescription = if (button == SaveButton.SaveToMine) t("В мои плейлисты") else t("Уже в Sonar"),
            onClick = ::onTap,
            size = Ctl.l,
        )
        PopupMenu(
            expanded = menu,
            onDismiss = { menu = false },
            items = listOfNotNull(
                existing?.let { have -> MenuItem(t("Открыть"), onClick = { onOpenPlaylist(have.id, have.name) }) },
                MenuItem(t("Ещё копия"), onClick = { requestCopy(null) }),
            ),
        )
    }
}
