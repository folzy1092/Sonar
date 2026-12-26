package com.folzy.sonar.features.library

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.core.importer.CoreImportBackend
import com.folzy.sonar.core.model.ServicePlaylist
import com.folzy.sonar.core.storage.LibraryStore
import com.folzy.sonar.core.storage.PlaylistStore

// Корень вкладки «Медиатека» вместе с плейлистами сервисов: `LibraryScreen` плюс блок сервисов, лист «Импорт из сервисов»
// и вход в перенос по ссылке. Читает список сервисов, пока вкладка на экране (а не когда блок докрутили до видимости).

@Composable
fun LibraryTab(
    library: LibraryStore,
    playlists: PlaylistStore,
    services: ServiceListsCache,
    env: PageEnv,
    onOpenLiked: () -> Unit,
    onOpenDownloaded: () -> Unit,
    onOpenPlaylist: (id: String, name: String) -> Unit,
    onOpenSmart: (id: String) -> Unit,
    onOpenAlbum: (LibraryAlbum) -> Unit,
    onOpenArtist: (LibraryArtist) -> Unit,
    onOpenServicePlaylist: (ServicePlaylist) -> Unit,
    onConnectService: () -> Unit,
    onImportByLink: () -> Unit,
) {
    val status by SonarApp.music.status.collectAsState()
    val loaded by services.playlists.state.collectAsState()
    val owner = SonarApp.account.ownerGeneration.collectAsState().value
    val own by playlists.playlists.collectAsState()
    val moved = remember(own) { LibraryServices.moved(own) }
    val connected = LibraryServices.anyConnected(status)
    val key = "$owner:${LibraryServices.reloadKey(status)}"
    val state = loaded.forKey(key)
    val backend = remember { CoreImportBackend(SonarApp.music) }

    LaunchedEffect(key, connected, env.active) {
        if (connected && env.active) services.playlists.reload(key)
    }

    LibraryScreen(
        library = library,
        playlists = playlists,
        env = env,
        onOpenLiked = onOpenLiked,
        onOpenDownloaded = onOpenDownloaded,
        onOpenPlaylist = onOpenPlaylist,
        onOpenSmart = onOpenSmart,
        onOpenAlbum = onOpenAlbum,
        onOpenArtist = onOpenArtist,
        servicePlaylists = { shelf, query ->
            if (LibraryServices.visible(connected, state.loadedOnce, state.playlists, failed = state.failed)) {
                ServicePlaylistsBlock(
                    state = state,
                    moved = moved,
                    query = query,
                    grid = shelf == Shelf.Playlists,
                    onOpen = onOpenServicePlaylist,
                    onConnect = onConnectService,
                    onRetry = { services.playlists.reload(key, force = true) },
                )
            }
        },
        importSheet = if (connected) {
            { dismiss ->
                androidx.compose.runtime.key(key) {
                    ImportPlaylistsSheet(
                        playlists = state.playlists,
                        ownerGeneration = owner,
                        store = playlists,
                        backend = backend,
                        onConnect = {
                            dismiss()
                            onConnectService()
                        },
                        onDismiss = dismiss,
                    )
                }
            }
        } else {
            null
        },
        onImportByLink = onImportByLink,
    )
}
