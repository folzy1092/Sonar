package com.folzy.sonar.features.library

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.share.SharedList
import com.folzy.sonar.core.share.SharedOpened
import com.folzy.sonar.core.share.SharedSnapshot
import com.folzy.sonar.core.share.fetchSharedList
import com.folzy.sonar.core.share.markSharedSaved
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.HintCard
import com.folzy.sonar.ui.components.SkeletonHost
import com.folzy.sonar.ui.components.TrackRowsSkeleton
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement

// «Плейлист по ссылке» — порт `SharedListScreen.swift` iPhone (на ПК — `pages/SharedListPage.svelte`): снимок
// `try-sonar.ru/p/<код>` — обложка, название, «Слушать» и треки, ⊕ «В мои плейлисты». Открывается из `sonar://playlist/<код>`
// и ссылки сайта (`SonarActivity.handleLink` → `SharedListInbox` → корень). Сохранённый раз снимок второй раз не плодит копию
// молча: плашка «Уже в твоих плейлистах» с «Открыть» и «Ещё копия». Плейлист из профиля друга (`@ник/id`) — когда на Android
// появятся друзья.

private val CoverSide = 220.dp
private val CoverRadius = 24.dp
private const val GLOW_ALPHA = 0.35f
private const val SKELETON_ROWS = 8

/** Быстрый второй тап по ⊕ не делает вторую копию. */
private const val DOUBLE_TAP_MS = 1_000L

/** Сколько висит плашка (`SaveToMine.toastSeconds` на iPhone). */
private const val NOTICE_MS = 4_000L

/** Плашка над панелью: текст и до двух кнопок. */
private class Notice(val text: String, val actions: List<Pair<String, () -> Unit>>)

@Composable
fun SharedListScreen(
    code: String,
    ownerGeneration: Long,
    store: PlaylistStore,
    api: ApiClient,
    currentRef: Flow<String?>,
    env: PageEnv,
    onPlay: (tracks: List<Track>, index: Int, context: String) -> Unit,
    onOpenPlaylist: (id: String, name: String) -> Unit,
) {
    val offline by OfflineFlag.state.collectAsState()
    SharedListScreen(code, ownerGeneration, store, offline, currentRef, env, onPlay, onOpenPlaylist,
        fetch = { api.fetchSharedList(it) }, head = { api.call("HEAD", "share/p/$it") },
        savedLink = { api.markSharedSaved(it) })
}

@Composable
internal fun SharedListScreen(
    code: String,
    ownerGeneration: Long,
    store: PlaylistStore,
    offline: Boolean,
    currentRef: Flow<String?>,
    env: PageEnv,
    onPlay: (tracks: List<Track>, index: Int, context: String) -> Unit,
    onOpenPlaylist: (id: String, name: String) -> Unit,
    fetch: suspend (String) -> JsonElement,
    head: suspend (String) -> Unit,
    savedLink: suspend (String) -> Unit,
) {
    var attempt by remember { mutableIntStateOf(0) }
    var opened by remember(code, ownerGeneration, offline, attempt) { mutableStateOf<SharedOpened?>(null) }
    LaunchedEffect(code, ownerGeneration, offline, attempt) {
        var saved: SharedOpened? = null
        var supportsHead = true
        ProcessLifecycleOwner.get().lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val previous = saved.takeIf { supportsHead }
            val result = previous ?: SharedList.open(code, offline, fetch).also { saved = it }
            if (result !is SharedOpened.Ready) {
                opened = result
                return@repeatOnLifecycle
            }
            try {
                if (!supportsHead) {
                    opened = result
                    kotlinx.coroutines.awaitCancellation()
                }
                val stopped = SharedList.watch(code, resume = previous != null, show = { opened = result }, head = head)
                if (stopped == null) {
                    supportsHead = false
                    kotlinx.coroutines.awaitCancellation()
                }
                saved = stopped
                opened = stopped
            } finally {
                // После фона не показываем даже на один кадр старую карточку до проверки ссылки.
                if (saved === result) opened = null
            }
        }
    }
    val ready = (opened as? SharedOpened.Ready)?.snapshot
    if (ready == null) {
        SharedListNotice(opened, env, onRetry = { attempt++ })
        return
    }
    SharedListContent(code, ownerGeneration, ready, store, savedLink, currentRef, env, onPlay, onOpenPlaylist)
}

/** Загрузка или причина, почему плейлиста нет: тексты — как `SharedListScreen.notice` iPhone. */
@Composable
private fun SharedListNotice(opened: SharedOpened?, env: PageEnv, onRetry: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(env.padding).padding(horizontal = PageGutter, vertical = Sp.s5)) {
        when (opened) {
            null -> SkeletonHost { TrackRowsSkeleton(rows = SKELETON_ROWS) }
            is SharedOpened.Offline ->
                HintCard(R.drawable.ic_info, "${t("Нужна сеть")}. ${t("Ссылку на плейлист открою, когда выключишь офлайн-режим.")}")
            is SharedOpened.Missing ->
                HintCard(R.drawable.ic_info, "${t("Такой ссылки нет")}. ${t("Проверь адрес. Возможно, её автор удалил аккаунт.")}")
            is SharedOpened.Failed, is SharedOpened.Ready -> HintCard(
                R.drawable.ic_info,
                "${t("Не получилось открыть ссылку")}. ${t("Сервер Sonar не ответил. Попробуй ещё раз чуть позже.")}",
                actionLabel = t("Повторить"),
                onAction = onRetry,
            )
        }
    }
}

@Composable
private fun SharedListContent(
    code: String,
    ownerGeneration: Long,
    snapshot: SharedSnapshot,
    store: PlaylistStore,
    savedLink: suspend (String) -> Unit,
    currentRef: Flow<String?>,
    env: PageEnv,
    onPlay: (tracks: List<Track>, index: Int, context: String) -> Unit,
    onOpenPlaylist: (id: String, name: String) -> Unit,
) {
    val playing by currentRef.collectAsState(initial = null)
    val tracks = remember(snapshot) { SharedList.tracks(snapshot) }
    var notice by remember { mutableStateOf<Notice?>(null) }
    var lastSave by remember { mutableLongStateOf(0L) }
    val scope = rememberCoroutineScope()
    val copyWord = t("копия")
    val savedText = t("Сохранено в мои плейлисты")
    val alreadyText = t("Уже в твоих плейлистах")
    val openLabel = t("Открыть")
    val extraLabel = t("Ещё копия")

    fun showCreated(created: SharedSaved.Created) {
        notice = Notice(savedText, listOf(openLabel to { notice = null; onOpenPlaylist(created.id, created.name) }))
    }

    fun onSave() {
        val now = System.currentTimeMillis()
        if (now - lastSave < DOUBLE_TAP_MS) return
        lastSave = now
        val saved = SonarApp.account.withCurrentOwner(ownerGeneration) {
            SharedListSave.save(store, snapshot, code, copyWord)
        }
        when (saved) {
            null -> Unit
            is SharedSaved.Created -> {
                showCreated(saved)
                scope.launch { savedLink(code) }
            }
            is SharedSaved.Already -> notice = Notice(
                alreadyText,
                listOf(
                    openLabel to { notice = null; onOpenPlaylist(saved.id, saved.name) },
                    extraLabel to {
                        SonarApp.account.withCurrentOwner(ownerGeneration) {
                            SharedListSave.extraCopy(store, snapshot, copyWord)
                        }?.let(::showCreated)
                    },
                ),
            )
        }
    }

    Box(Modifier.fillMaxSize()) {
        TrackListScreen(
            tracks = tracks,
            title = snapshot.name,
            subtitle = subtitle(snapshot),
            art = { SharedArt(snapshot) },
            empty = null,
            currentRef = playing,
            env = env,
            onPlay = { list, index -> onPlay(list, index, snapshot.name) },
            onRemove = { _, _ -> null },
            onUndo = {},
            removable = false,
            actions = {
                CircleButton(
                    icon = R.drawable.ic_add_circle,
                    contentDescription = t("В мои плейлисты"),
                    onClick = ::onSave,
                    size = Ctl.l,
                )
            },
        )
        notice?.let { shown ->
            LaunchedEffect(shown) {
                delay(NOTICE_MS)
                if (notice === shown) notice = null
            }
            NoticeBar(
                shown,
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = env.padding.calculateBottomPadding())
                    .padding(horizontal = PageGutter),
            )
        }
    }
}

/** «Плейлист по ссылке · Артист · поделился @ник» (у альбома — «Альбом по ссылке»). */
@Composable
private fun subtitle(snapshot: SharedSnapshot): String = listOfNotNull(
    if (snapshot.isAlbum) t("Альбом по ссылке") else t("Плейлист по ссылке"),
    snapshot.artist,
    snapshot.by?.let { t("поделился @{name}", mapOf("name" to it)) },
).joinToString(" · ")

/** Обложка 220 с мягким свечением; если показаны не все треки — подпись «В ссылке первые N из M треков». */
@Composable
private fun SharedArt(snapshot: SharedSnapshot) {
    val glow = Modifier.shadow(
        elevation = 24.dp,
        shape = RoundedCornerShape(CoverRadius),
        ambientColor = Theme.glow.copy(alpha = GLOW_ALPHA),
        spotColor = Theme.glow.copy(alpha = GLOW_ALPHA),
    )
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        CoverImage(snapshot.cover ?: snapshot.tracks.firstNotNullOfOrNull { it.coverUrl }, CoverSide, CoverRadius, glow)
        snapshot.cutTotal?.let { total ->
            Text(
                text = t("В ссылке первые {shown} из {total} треков.", mapOf("shown" to "${snapshot.tracks.size}", "total" to "$total")),
                style = TypeScale.small.style(),
                color = Theme.textSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = Sp.s4),
            )
        }
    }
}

/** Плашка как `UndoBar`, но с двумя кнопками («Открыть» и «Ещё копия»). */
@Composable
private fun NoticeBar(notice: Notice, modifier: Modifier = Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .height(Ctl.l)
            .background(Theme.raisedHigh, CircleShape)
            .padding(start = Sp.s4, end = Sp.s2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = notice.text,
            style = TypeScale.small.style(),
            color = Theme.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        for ((label, action) in notice.actions) {
            Box(Modifier.height(Ctl.m).pressable(scale = 0.95f, onClick = action).padding(horizontal = Sp.s3), contentAlignment = Alignment.Center) {
                Text(text = label, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.accent, maxLines = 1)
            }
        }
    }
}
