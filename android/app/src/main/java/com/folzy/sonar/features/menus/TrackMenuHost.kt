package com.folzy.sonar.features.menus

import com.folzy.sonar.playback.QueuePlacement
import com.folzy.sonar.playback.canPlace
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.Manifest
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.AlbumRef
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.rooms.RoomContext
import com.folzy.sonar.core.rooms.RoomCore
import com.folzy.sonar.core.rooms.RoomOp
import com.folzy.sonar.core.rooms.RoomSeedPreview
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.share.CoverSave
import com.folzy.sonar.core.share.QuickLink
import com.folzy.sonar.core.share.ShareCodeGetter
import com.folzy.sonar.core.share.ShareLinks
import com.folzy.sonar.core.share.ShareWho
import com.folzy.sonar.core.share.requestShareCode
import com.folzy.sonar.core.storage.LibraryStore
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.features.library.AddToPlaylistSheet
import com.folzy.sonar.features.offline.DownloadMenuLogic
import com.folzy.sonar.features.player.DevicePickerSheet
import com.folzy.sonar.features.player.SleepButtonSetting
import com.folzy.sonar.features.player.BookmarkSource
import com.folzy.sonar.features.player.TrackBookmarkSheet
import com.folzy.sonar.features.player.SleepTimerSheet
import com.folzy.sonar.features.player.blend.BlendSheet
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.PlaylistOrigin
import com.folzy.sonar.playback.SleepStore
import com.folzy.sonar.ui.components.LocalTrackMenu
import com.folzy.sonar.ui.components.TrackMenuOpener
import com.folzy.sonar.features.offline.DownloadRow
import com.folzy.sonar.features.offline.StoredAudio
import com.folzy.sonar.playback.blend.BlendAnalysisHub
import com.folzy.sonar.playback.blend.BlendStitchCache
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Один хост меню трека на всё приложение (корень, над вкладками): строки списков открывают его через `LocalTrackMenu`,
// а он держит состояние «меню для трека X, а убрать из списка — вот так» и показывает `TrackSheet` или
// `AddToPlaylistSheet`. Переходы к артисту и альбому — через навигацию корня.

private class TrackMenuRequest(
    val track: Track, val remove: (() -> Unit)?, val fromPlayer: Boolean = false, val valid: () -> Boolean = { true },
    val origin: PlaylistOrigin? = null,
    val owner: Long = SonarApp.account.ownerGeneration.value,
)

@Composable
fun TrackMenuHost(
    player: PlayerController,
    library: LibraryStore,
    playlists: PlaylistStore,
    onOpenArtist: (ArtistRef) -> Unit,
    onOpenAlbum: (AlbumRef) -> Unit,
    onFindVersions: (Track) -> Boolean,
    onPlayNext: (Track) -> Unit,
    onAddToQueue: (Track) -> Unit,
    /** Любой лист меню (меню трека, «В плейлист», таймер сна) открылся или закрылся: подсказки первого запуска на это молчат. */
    onOpenChanged: (Boolean) -> Unit = {},
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var request by remember { mutableStateOf<TrackMenuRequest?>(null) }
    var adding by remember { mutableStateOf<TrackMenuRequest?>(null) }
    var bookmarks by remember { mutableStateOf<BookmarkSource?>(null) }
    var sleepOpen by remember { mutableStateOf(false) }
    var devicesOpen by remember { mutableStateOf(false) }
    var blendOpen by remember { mutableStateOf(false) }
    // подбор «В темпе трека» живёт в хосте, а не в листе: закрыли меню — подбор идёт дальше и итог всё равно придёт тостом
    var tempoJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var tempoRef by remember { mutableStateOf<String?>(null) }
    val opener = remember {
        object : TrackMenuOpener {
            override fun open(track: Track, remove: (() -> Unit)?) {
                request = TrackMenuRequest(track, remove)
            }

            override fun openChecked(track: Track, remove: (() -> Unit)?, valid: () -> Boolean, origin: PlaylistOrigin?) {
                if (valid()) request = TrackMenuRequest(track, remove, valid = valid, origin = origin)
            }

            override fun openPlayer(track: Track) {
                request = TrackMenuRequest(track, null, fromPlayer = true)
            }
        }
    }
    // новый тост гасит прежний: «Готовим ссылку…» не должна задерживать итоговый
    val lastToast = remember { arrayOfNulls<Toast>(1) }
    fun say(text: String) {
        lastToast[0]?.cancel()
        lastToast[0] = Toast.makeText(context, text, Toast.LENGTH_SHORT).also { it.show() }
    }
    // API 26–28: без права на запись в «Pictures» картинку не положить; ссылка ждёт ответа системы
    var coverWaiting by rememberSaveable { mutableStateOf<String?>(null) }
    val coverPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val url = coverWaiting
        coverWaiting = null
        if (granted) CoverSaveAction.run(scope, context, url, ::say) else say(CoverSaveAction.message(CoverSave.Outcome.Denied))
    }
    fun saveCover(url: String?) {
        if (CoverSave.needsWritePermission(context)) {
            coverWaiting = url
            coverPermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            CoverSaveAction.run(scope, context, url, ::say)
        }
    }
    // пока ссылка готовится, повторное «Поделиться» / «Копировать ссылку» игнорируем
    var preparing by remember { mutableStateOf(false) }
    fun prepareLink(work: suspend () -> Unit) {
        if (preparing) return
        preparing = true
        say(t("Готовим ссылку…"))
        scope.launch {
            try {
                work()
            } finally {
                preparing = false
            }
        }
    }

    val anyOpen = bookmarks != null || request != null || adding != null || sleepOpen || devicesOpen || blendOpen
    LaunchedEffect(anyOpen) { onOpenChanged(anyOpen) }
    // хост ушёл из композиции с открытым листом — не оставляем корню «открыто»
    DisposableEffect(Unit) { onDispose { onOpenChanged(false) } }

    CompositionLocalProvider(LocalTrackMenu provides opener) { content() }

    request?.let { open ->
        val track = open.track
        val owner by SonarApp.account.ownerGeneration.collectAsState()
        if (owner != open.owner) {
            LaunchedEffect(open) { if (request === open) request = null }
            return@let
        }
        val liked by library.likedRefs.collectAsState()
        val downloads = SonarApp.downloads
        // строка «Скачать» живёт состоянием очереди и списком скачанного: прогресс идёт, пока лист открыт
        val states by downloads.states.collectAsState()
        val downloaded by downloads.downloaded.collectAsState()
        val state = states[track.ref]
        val cacheVersion by SonarApp.trackCache.version.collectAsState()
        var stored by remember(open, downloaded, state, cacheVersion) { mutableStateOf<StoredAudio?>(null) }
        LaunchedEffect(open, downloaded, state, cacheVersion) {
            val row = DownloadMenuLogic.row(track, false, state)
            if (row != DownloadRow.Download && row !is DownloadRow.Retry) return@LaunchedEffect
            stored = withContext(Dispatchers.IO) {
                StoredAudio.status(downloads.localFile(track.ref), { SonarApp.waveCache.localFile(track.ref) ?: SonarApp.trackCache.file(track.ref) }) {
                    BlendStitchCache(File(context.cacheDir, BlendAnalysisHub.STITCH_DIR)).localFile(track.ref)
                }
            }
        }
        val downloadRow = DownloadMenuLogic.row(track, stored == StoredAudio.Downloaded, state)
        // таймер сна — только у играющего трека и с настройкой `player.sleep_button` (как на iPhone)
        val playing by PlaybackService.state.collectAsState()
        val tempoActive = playing.fixedTempoTitle != null && (open.fromPlayer || track.ref == playing.current?.ref)
        val guide = remember(track.ref) {
            com.folzy.sonar.playback.FixedTempoSelection.of(SonarApp.blend.peek(track.ref), track.ref)
        }
        val sleepSetting = SleepButtonSetting.rememberIsOn()
        val sleep by SleepStore.state.collectAsState()
        val sleepRow: Boolean? = if (sleepSetting && playing.current?.ref == track.ref) sleep != null else null
        // действия закрывают лист и только потом делают дело: переход или тост поверх открытого листа не нужен
        fun closing(action: () -> Unit): () -> Unit = {
            request = null
            if (open.valid()) action() else say(t("Сессия сменилась — повтори"))
        }
        val live = SonarApp.existingRooms
        val activeRoom = live?.room?.collectAsState()?.value
        val removed by SonarApp.removedTracks.refs.collectAsState()
        val roomEdit = live != null && activeRoom != null && RoomCore.canEditQueue(activeRoom, live.me)
        val roomAction = if (live != null && activeRoom != null && live.usable && !activeRoom.closed &&
            activeRoom.isMember(live.me) && RoomCore.supportsChoices(activeRoom) && RoomSeedPreview.shareable(track, removed) &&
            (!roomEdit || activeRoom.queue.size < RoomCore.MAX_QUEUE)) {
            val session = live.session
            closing {
                if (session == live.session && RoomSeedPreview.shareable(track, SonarApp.removedTracks.refs.value)) {
                    live.queueRowOp(activeRoom, if (roomEdit) RoomOp.QueueAdd(track.ref) else RoomOp.Suggest(track.ref))
                }
            }
        } else null
        val choices = remember(playing.queueLayoutEpoch, playing.pos, playing.accountGeneration, playing.isRecap, playing.context) {
            listOf(QueuePlacement.Album, QueuePlacement.Manual).filter { playing.canPlace(it) }
        }
        fun planned(place: QueuePlacement): (() -> Unit)? {
            if (place !in choices || !track.available || SonarApp.blendParty.isActive ||
                PlaybackService.commands.forwarder?.isActive == true) return null
            return closing {
                if (PlaybackService.commands.planInsertion(playing, track, place, open.origin)) say(t("Добавлено в очередь"))
                else say(t("Не получилось"))
            }
        }
        fun canPickSource() = request === open && open.valid() && !SonarApp.blendParty.isActive &&
            PlaybackService.commands.forwarder?.isActive != true && SonarApp.existingRooms?.room?.value == null &&
            !RoomContext.isRoom(PlaybackService.state.value.context) &&
            TrackMenuLogic.canSelectSource(track, SonarApp.removedTracks.refs.value)
        val versionOffline by com.folzy.sonar.core.net.OfflineFlag.state.collectAsState()
        val versionStatus by SonarApp.music.status.collectAsState()
        val versionsUnavailable = when {
            versionOffline -> t("Нет доступа к сети: включён офлайн-режим")
            track.service != com.folzy.sonar.core.model.Service.Yandex &&
                com.folzy.sonar.features.search.SearchSources.available(versionStatus).isEmpty() -> t("Подключи сервис")
            else -> null
        }
        TrackSheet(
            track = track,
            liked = track.ref in liked,
            canRemove = open.remove != null,
            download = downloadRow,
            storageLabel = when (stored) {
                StoredAudio.Downloaded -> t("Скачано")
                StoredAudio.Temporary -> t("Временный кэш")
                StoredAudio.Prepared -> t("Подготовлено для сведения")
                StoredAudio.Online -> t("Только онлайн")
                null -> null
            },
            sleepTimerOn = sleepRow,
            isCurrent = playing.current?.ref == track.ref,
            fromPlayer = open.fromPlayer,
            audioSignal = playing.audioSignal.takeIf { open.fromPlayer && playing.current?.ref == track.ref },
            audioQuality = playing.audioQuality.takeIf { open.fromPlayer && playing.current?.ref == track.ref },
            tempoPending = tempoJob != null && tempoRef == track.ref, tempoActive = tempoActive,
            tempoBpm = if (tempoActive) playing.fixedTempoBpm else guide?.bpm,
            actions = TrackSheetActions(
                roomPlaying = RoomContext.isRoom(playing.context),
                roomEdit = roomEdit,
                onRoom = roomAction,
                sourceRow = if (activeRoom != null || !TrackMenuLogic.canSelectSource(track, removed) ||
                    RoomContext.isRoom(playing.context) || SonarApp.blendParty.isActive ||
                    PlaybackService.commands.forwarder?.isActive == true) null else ({
                    key(open) {
                        TrackSourceRow(track, owner, ::canPickSource) { message ->
                            if (request === open) {
                                request = null
                                say(message)
                            }
                        }
                    }
                }),
                onToggleLike = { if (open.valid()) library.toggleLike(track) },
                onAddToPlaylist = closing { adding = open },
                onAddToQueue = closing {
                    if (open.origin != null) player.enqueueFromPlaylist(track, false, open.origin) else onAddToQueue(track)
                    say(t("Добавлено в очередь"))
                },
                onAfterAlbum = planned(QueuePlacement.Album),
                onAfterManual = planned(QueuePlacement.Manual),
                repeatOne = playing.repeat == com.folzy.sonar.playback.RepeatMode.One,
                onPlayNext = closing {
                    if (open.origin != null) player.enqueueFromPlaylist(track, true, open.origin) else onPlayNext(track)
                    say(t("Сыграет следующим"))
                },
                onOpenArtist = closing { TrackMenuLogic.artist(track)?.let(onOpenArtist) },
                onOpenAlbum = closing { TrackMenuLogic.album(track)?.let(onOpenAlbum) },
                versionsUnavailable = versionsUnavailable,
                onFindVersions = {
                    if (request === open && owner == open.owner && open.valid()) {
                        if (SonarApp.account.ownerGeneration.value == owner && onFindVersions(track)) request = null
                        else say(t("Не получилось"))
                    } else say(t("Сессия сменилась — повтори"))
                },
                onDownload = closing {
                    downloads.download(track)
                    // в офлайне хранилище само скажет «Нет доступа к сети» — второй тост «Скачиваю» был бы враньём
                    if (!SonarApp.offline.isOn) say(DownloadMenuLogic.startedToast(track))
                },
                onRemoveDownload = closing {
                    downloads.remove(track.ref)
                    say(t("Загрузка удалена"))
                },
                onRemove = closing { open.remove?.invoke() },
                onShare = closing { prepareLink { share(context, track, ::say) } },
                onCopyLink = closing { prepareLink { say(copyLink(context, track)) } },
                onSaveCover = closing { saveCover(track.coverUrl) },
                onBookmarks = if (open.fromPlayer && BookmarkSource.allowed(playing, track.ref)) closing {
                    bookmarks = BookmarkSource.capture(context.applicationContext as SonarApp, playing)
                } else null,
                onSleepTimer = closing { sleepOpen = true },
                onDevices = closing { devicesOpen = true },
                onTempo = {
                    when {
                        !open.valid() -> request = null
                        tempoJob != null && tempoRef == track.ref -> { tempoJob?.cancel(); tempoJob = null }
                        tempoActive -> { tempoJob?.cancel(); player.endFixedTempo(); request = null }
                        else -> {
                            var cancelPreparation: () -> Unit = {}
                            val start = player.fixedTempoSnapshot(track)
                            val ticket = player.beginTempoPreparation { cancelPreparation() }
                            val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                                val result = player.prepareFixedTempo(track, ticket, start, open.valid, open.origin)
                                // итог говорим всегда, даже если меню уже закрыли; молчит только отмена подбора
                                result.text?.let(::say)
                                if (result.started && request === open) request = null
                            }
                            cancelPreparation = {
                                if (tempoJob === job) tempoJob = null
                                job.cancel()
                            }
                            job.invokeOnCompletion {
                                player.finishTempoPreparation(ticket)
                                if (tempoJob === job) tempoJob = null
                            }
                            tempoJob = job
                            tempoRef = track.ref
                            job.start()
                        }
                    }
                },
                onBlend = closing { blendOpen = true },
            ),
            onDismiss = {
                // меню закрыли, а подбор идёт: оставляем видимый след, итог придёт тостом
                if (tempoJob != null && tempoRef == track.ref) say(t("Ищу треки в этом темпе…"))
                request = null
            },
        )
    }
    bookmarks?.let { TrackBookmarkSheet(it, player) { bookmarks = null } }
    if (sleepOpen) SleepTimerSheet(onDismiss = { sleepOpen = false })
    if (devicesOpen) DevicePickerSheet(onDismiss = { devicesOpen = false })
    if (blendOpen) BlendSheet(player, onDismiss = { blendOpen = false })
    adding?.let { source ->
        AddToPlaylistSheet(
            track = source.track,
            valid = source.valid,
            store = playlists,
            onDone = { message ->
                adding = null
                say(message)
            },
            onDismiss = { adding = null },
        )
    }
}

/** Откуда брать код короткой ссылки: офлайн-режим или нет входа — сервер не спрашиваем (`null`, длинная ссылка сразу). */
private fun shareCodeGetter(context: Context): ShareCodeGetter? {
    if (OfflineFlag.isOn || SonarApp.account.sessionToken == null) return null
    val api = (context.applicationContext as SonarApp).apiClient
    return { body -> api.requestShareCode(body) }
}

private suspend fun quickLink(context: Context, track: Track): QuickLink? {
    val userId = SonarApp.account.user?.id
    // без входа getter тоже `null` — кэш и сервер не трогаем
    val who = ShareWho(userId) { SonarApp.account.user?.id }
    return ShareLinks.shared.quick(track, I18n.lang.code, shareCodeGetter(context), who)
}

/** Системное «Поделиться»: «Исполнитель — Трек» и короткая ссылка Sonar; нет её — длинная, нет данных — ссылка сервиса. */
private suspend fun share(context: Context, track: Track, say: (String) -> Unit) {
    val link = quickLink(context, track)
    TrackMenuLogic.shareFailureToast(link?.kind)?.let(say)
    val send = trackShareIntent(track, link?.url) ?: return say(t("Нет ссылки на трек. Открой меню другой версии."))
    try {
        context.startActivity(Intent.createChooser(send, t("Поделиться")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: android.content.ActivityNotFoundException) {
        say(t("Не удалось открыть меню отправки. Скопируй ссылку."))
    } catch (_: SecurityException) {
        say(t("Не удалось открыть меню отправки. Скопируй ссылку."))
    }
}

internal fun trackShareIntent(track: Track, link: String?): Intent? {
    val text = TrackMenuLogic.shareText(track, link) ?: return null
    return Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
}

/** «Копировать ссылку»: ссылка Sonar в буфер; текст тоста — по факту (см. [TrackMenuLogic.copyLinkToast]). */
private suspend fun copyLink(context: Context, track: Track): String {
    val link = quickLink(context, track) ?: return t("Не удалось скопировать ссылку")
    return TrackMenuLogic.copyLinkToast(link.kind, copyText(context, link.url))
}

/** Кладёт текст в буфер; `false` — буфера нет или он отказал (`setPrimaryClip` бросает, например, при запрете системы). */
private fun copyText(context: Context, text: String): Boolean {
    val manager = context.getSystemService(ClipboardManager::class.java) ?: return false
    return try {
        manager.setPrimaryClip(ClipData.newPlainText("Sonar", text))
        true
    } catch (_: RuntimeException) {
        false
    }
}
