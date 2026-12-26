package com.folzy.sonar.features.library

import com.folzy.sonar.core.model.Artist
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.AlbumPage
import com.folzy.sonar.core.providers.ArtistPage
import com.folzy.sonar.core.providers.ArtistTrack
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.providers.ServiceErrorText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

// Загрузка страниц исполнителя и альбома — порт `.task(id: ref)` из `ArtistAlbumScreens.swift` iPhone: страница грузится
// один раз на открытый экран и живёт, пока экран в стеке (кэш — `PageCache`), так что возврат со страницы альбома или со
// смены вкладки не качает всё заново.

/** Что показывает страница. */
sealed interface PageState<out T> {
    data object Loading : PageState<Nothing>

    data class Loaded<T>(val value: T) : PageState<T>

    /** [message] — причина человеческим языком (`ServiceErrorText`). */
    data class Failed(val message: String) : PageState<Nothing>
}

/** Одна загрузка: стартует сразу, повтор — [retry]. Ошибку превращает в текст через [describe]. */
class PageLoader<T>(
    private val scope: CoroutineScope,
    private val describe: (Throwable) -> String,
    private val load: suspend () -> T,
) {
    private val mutable = MutableStateFlow<PageState<T>>(PageState.Loading)
    val state: StateFlow<PageState<T>> = mutable.asStateFlow()
    private var job: Job? = null

    init {
        start()
    }

    fun retry() {
        mutable.value = PageState.Loading
        start()
    }

    fun cancel() {
        job?.cancel()
    }

    private fun start() {
        job?.cancel()
        job = scope.launch {
            try {
                val value = load()
                ensureActive()
                mutable.value = PageState.Loaded(value)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                mutable.value = PageState.Failed(describe(error))
            }
        }
    }
}

/** Что страницам нужно от сервисов — `MusicCore` в приложении, подмена в тестах. */
interface PageBackend {
    suspend fun artist(ref: String): ArtistPage

    suspend fun album(ref: String): AlbumPage

    suspend fun similar(ref: String): List<Artist>

    /** Что исполнитель репостнул (только SoundCloud, у остальных — пусто). */
    suspend fun reposts(ref: String, limit: Int): List<Track>

    /** Все треки исполнителя (до 1000) — «Все треки · N». */
    suspend fun allTracks(ref: String): List<ArtistTrack>
}

class MusicPageBackend(private val music: MusicCore) : PageBackend {
    override suspend fun artist(ref: String): ArtistPage = music.artist(ref)

    override suspend fun album(ref: String): AlbumPage = music.album(ref)

    override suspend fun similar(ref: String): List<Artist> = music.similarArtists(ref)

    override suspend fun reposts(ref: String, limit: Int): List<Track> = music.artistReposts(ref, limit)

    override suspend fun allTracks(ref: String): List<ArtistTrack> = music.artistTracks(ref)
}

/** Сервисы иногда отдают один трек или релиз дважды — второй раз показывать не нужно (и ключи списка должны быть уникальны). */
internal fun ArtistPage.deduplicated(): ArtistPage =
    copy(tracks = tracks.distinctBy { it.ref }, albums = albums.distinctBy { it.ref })

/**
 * Страница исполнителя: основная загрузка и дополнения — «Похожие», «Репосты» (не открылись — раздела просто нет) и «Все
 * треки» ([allTracks] — только у сервисов, где они есть; ради числа в «Все треки · N» и экрана со всеми треками).
 */
class ArtistModel(scope: CoroutineScope, backend: PageBackend, private val ref: String) {
    val page = PageLoader(scope, { ServiceErrorText.text(it, Service.fromRef(ref), ServiceErrorText.Subject.List) }) {
        backend.artist(ref).deduplicated()
    }
    private val similarMutable = MutableStateFlow<List<Artist>>(emptyList())
    val similar: StateFlow<List<Artist>> = similarMutable.asStateFlow()
    internal val similarJob = scope.launch {
        similarMutable.value = try {
            backend.similar(ref).distinctBy { it.ref }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }
    }
    private val repostsMutable = MutableStateFlow<List<Track>>(emptyList())
    val reposts: StateFlow<List<Track>> = repostsMutable.asStateFlow()
    internal val repostsJob = scope.launch {
        repostsMutable.value = try {
            backend.reposts(ref, RepostRows.LIMIT).distinctBy { it.ref }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** null — у сервиса нет полного списка (`MusicCore.hasAllTracks`). */
    val allTracks: PageLoader<List<ArtistTrack>>? = if (MusicCore.hasAllTracks(ref)) {
        PageLoader(scope, { ServiceErrorText.text(it, Service.fromRef(ref), ServiceErrorText.Subject.List) }) {
            backend.allTracks(ref).distinctBy { it.track.ref }
        }
    } else {
        null
    }

    fun retry() = page.retry()

    fun cancel() {
        page.cancel()
        similarJob.cancel()
        repostsJob.cancel()
        allTracks?.cancel()
    }
}

class AlbumModel(scope: CoroutineScope, backend: PageBackend, ref: String) {
    val page = PageLoader(scope, { ServiceErrorText.text(it, Service.fromRef(ref), ServiceErrorText.Subject.List) }) { backend.album(ref) }

    fun retry() = page.retry()

    fun cancel() = page.cancel()
}

/** Модели открытых страниц по id записи стека: живут, пока запись в стеке; закрытые отменяются через [retain]. */
class PageCache(private val scope: CoroutineScope, private val backend: PageBackend) {
    private val artists = HashMap<Int, ArtistModel>()
    private val albums = HashMap<Int, AlbumModel>()

    fun artist(id: Int, ref: String): ArtistModel = artists.getOrPut(id) { ArtistModel(scope, backend, ref) }

    fun album(id: Int, ref: String): AlbumModel = albums.getOrPut(id) { AlbumModel(scope, backend, ref) }

    /** Оставить только модели записей [live]; остальные перестают грузиться. */
    fun retain(live: Set<Int>) {
        artists.keys.filter { it !in live }.forEach { artists.remove(it)?.cancel() }
        albums.keys.filter { it !in live }.forEach { albums.remove(it)?.cancel() }
    }
}
