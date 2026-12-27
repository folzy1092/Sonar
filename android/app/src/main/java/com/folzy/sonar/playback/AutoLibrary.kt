package com.folzy.sonar.playback

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.offline.OfflineFilter
import com.folzy.sonar.playback.wave.WaveStore
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// Android Auto: Media3 `MediaLibrarySession` для `PlaybackService`. Дерево и правила — `AutoBrowseTree`, здесь только переклад
// в `MediaItem` и запуск выбранного в нашу очередь. Выбор в машине приходит как `onSetMediaItems` с одним элементом (его `mediaId`
// — наш id пункта); очередь строит сервис, а не ExoPlayer: тот же `startQueue`, что у обычного «играть» (`PlaybackCommands.play`).
// Сам `setMediaItems` сессии до ExoPlayer не доходит — глушит `QueuePlayer`; `onAddMediaItems` не переопределён — сессия отказывает.

/** До чтения списка на диске фиксируем выбор на главном потоке. За время чтения могли уже
 * нажать паузу, отключить гарнитуру, выбрать другой список или сменить владельца очереди.
 */
internal class AutoPlaySelection {
    private val owner = PlaybackCommands.roomGeneration
    private val intent = PlaybackCommands.run {
        userActed()
        intentGeneration
    }

    fun start(request: AutoPlay?, launch: (AutoPlay) -> Boolean): Boolean =
        request != null && owner == PlaybackCommands.roomGeneration &&
            intent == PlaybackCommands.intentGeneration && (request as? AutoPlay.Queue)?.valid?.invoke() != false &&
            launch(request)
}

/** Списки приложения для машины: Любимые, свои плейлисты, «Недавнее»; офлайн — только доступное без сети. */
internal object AppAutoSource : AutoSource {
    override val liked get() = SonarApp.library.liked.value

    override val playlists: List<AutoPlaylist>
        get() {
            val store = SonarApp.playlists
            val owner = SonarApp.account.ownerGeneration.value
            val offlineNow = offline
            return store.playlists.value.map {
                AutoPlaylist(it.id, it.name, it.tracks, it.covers.firstOrNull(), store.selection(it, owner, offlineNow))
            }
        }

    override fun current(selection: com.folzy.sonar.core.storage.PlaylistSelection) =
        selection.current(SonarApp.playlists, SonarApp.account.ownerGeneration.value, offline)

    override val recent get() = SonarApp.history.recent.value

    override val filter: OfflineFilter get() = SonarApp.offline.filter

    override val offline: Boolean get() = SonarApp.offline.isOn
}

/**
 * Колбэк библиотеки: дерево для машины и запуск выбранного. Подключение (права, ♥) и команды — прежние, [events].
 * Списки собираются на IO ([scope] — главный поток сервиса): первое обращение к хранилищам читает диск.
 */
internal class AutoLibraryCallback(
    private val events: SessionEvents,
    private val service: PlaybackService,
    private val scope: CoroutineScope,
    private val tree: AutoBrowseTree = AutoBrowseTree(AppAutoSource),
) : MediaLibrarySession.Callback {
    override fun onConnectAsync(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): ListenableFuture<MediaSession.ConnectionResult> = events.onConnectAsync(session, controller)

    override fun onCustomCommand(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        customCommand: SessionCommand,
        args: Bundle,
    ): ListenableFuture<SessionResult> = if (SonarApp.buildPlaybackAllowed()) events.onCustomCommand(session, controller, customCommand, args)
        else Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED))

    override fun onGetLibraryRoot(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<MediaItem>> {
        // «Недавнее» для карточки в шторке — это `onPlaybackResumption`, которого нет: честный отказ вместо мёртвой карточки
        if (!SonarApp.buildPlaybackAllowed() || params?.isRecent == true) return Futures.immediateFuture(LibraryResult.ofError(LibraryResult.RESULT_ERROR_NOT_SUPPORTED))
        return Futures.immediateFuture(LibraryResult.ofItem(tree.root.toMediaItem(), params))
    }

    override fun onGetItem(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        mediaId: String,
    ): ListenableFuture<LibraryResult<MediaItem>> = offMain {
        if (!SonarApp.buildPlaybackAllowed()) return@offMain LibraryResult.ofError(LibraryResult.RESULT_ERROR_NOT_SUPPORTED)
        tree.node(mediaId)?.let { LibraryResult.ofItem(it.toMediaItem(), null) } ?: LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE)
    }

    override fun onGetChildren(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = offMain {
        if (!SonarApp.buildPlaybackAllowed()) return@offMain LibraryResult.ofError(LibraryResult.RESULT_ERROR_NOT_SUPPORTED)
        val parent = tree.node(parentId)
        if (parent == null || parent.isPlayable) return@offMain LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE)
        LibraryResult.ofItemList(tree.children(parentId, page, pageSize).map { it.toMediaItem() }, params)
    }

    // `onAddMediaItems` не переопределён: по умолчанию сессия отказывает, и элемент без ссылки на поток не попадёт в ExoPlayer
    // (иначе чужой контроллер уронил бы сервис). Выбор в машине идёт напрямую в [onSetMediaItems] (`playFromMediaId`).

    override fun onSetMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val picked = mediaItems.getOrNull(if (startIndex in mediaItems.indices) startIndex else 0)
        val result = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
        val selection = AutoPlaySelection()
        val job = scope.launch {
            try {
                // списки читают диск — не с главного потока; очередь и волну запускаем уже на нём, до того как сессия зовёт `prepare()` / `play()`
                val request = picked?.let { withContext(Dispatchers.IO) { tree.playRequest(it.mediaId) } }
                if (!result.isCancelled && selection.start(request, ::startFromCar)) {
                    result.set(MediaSession.MediaItemsWithStartPosition(mediaItems, startIndex, startPositionMs))
                } else {
                    result.setException(UnsupportedOperationException())
                }
            } catch (e: CancellationException) {
                result.cancel(false)
                throw e
            } catch (e: Exception) {
                result.setException(e)
            }
        }
        job.invokeOnCompletion { result.cancel(false) } // scope снят до запуска — иначе сессия ждала бы вечно
        return result
    }

    /**
     * Запустить выбранное. Прежний трек в историю — как дослушанный или недослушанный, не как ручной пропуск: замену выбрал не он.
     * Очередь из раздела (`startQueue`) сразу встаёт на загрузку. Волна подбирается по сети секунды: пока идёт, [PlaybackService.autoHold]
     * держит `play()` сессии, а прежний трек ставится на паузу — иначе он играл бы 1–3 с, а при ошибке или офлайне продолжил бы играть.
     * false — не запустилось (волна отказала сразу: офлайн), сессия `play()` не зовёт.
     */
    private fun startFromCar(request: AutoPlay): Boolean {
        if (!SonarApp.buildPlaybackAllowed()) return false
        service.endListening(manualSkip = false, toWave = false)
        when (request) {
            is AutoPlay.Queue -> service.startQueue(request.tracks, request.index, request.context, sources = request.sources)
            AutoPlay.Wave -> {
                service.startWave(null, WaveStore.storedMode(service))
                if (!WaveStore.state.value.loading) return false
                service.pause()
                service.autoHold = true
                scope.launch {
                    withTimeoutOrNull(WAVE_HOLD_MAX_MS) { WaveStore.state.first { !it.loading } }
                    service.autoHold = false
                }
            }
        }
        return true
    }

    private fun <T> offMain(block: () -> T): ListenableFuture<T> {
        val future = SettableFuture.create<T>()
        val job = scope.launch(Dispatchers.IO) {
            try {
                future.set(block())
            } catch (e: CancellationException) {
                future.cancel(false)
                throw e
            } catch (e: Exception) {
                future.setException(e)
            }
        }
        job.invokeOnCompletion { future.cancel(false) } // scope снят до запуска — без этого future не завершилась бы никогда
        return future
    }

    private companion object {
        /** Волна не должна держать `play()` дольше этого, даже если подбор завис. */
        const val WAVE_HOLD_MAX_MS = 60_000L
    }
}

/** Пункт дерева как элемент Media3. Играемому ссылку не даём — поток разрешает сервис при выборе. */
internal fun AutoNode.toMediaItem(): MediaItem {
    val metadata = MediaMetadata.Builder()
        .setTitle(title)
        .setArtworkUri(artworkUri?.let(Uri::parse))
        .setIsBrowsable(kind == AutoNode.Kind.Folder)
        .setIsPlayable(isPlayable)
        .setDurationMs(durationMs)
    when (kind) {
        AutoNode.Kind.Track -> metadata.setArtist(subtitle).setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
        AutoNode.Kind.Folder -> metadata.setSubtitle(subtitle).setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
        AutoNode.Kind.Wave -> metadata.setMediaType(MediaMetadata.MEDIA_TYPE_PLAYLIST)
    }
    return MediaItem.Builder().setMediaId(id).setMediaMetadata(metadata.build()).build()
}
