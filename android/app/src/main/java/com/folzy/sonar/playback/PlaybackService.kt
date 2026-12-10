package com.folzy.sonar.playback

import android.content.Intent
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.history.ListeningRecorder
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.GVideo
import com.folzy.sonar.playback.wave.MyWave
import com.folzy.sonar.playback.wave.SonarWaveInputs
import com.folzy.sonar.playback.wave.SonarWaveSource
import com.folzy.sonar.playback.wave.WaveMode
import com.folzy.sonar.playback.wave.WaveState
import com.folzy.sonar.playback.wave.WaveStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Фоновый плеер на Media3: ExoPlayer + `MediaLibrarySession` (уведомление, экран блокировки, гарнитура, ♥, Android Auto — `AutoLibrary.kt`). Состояние и команды — `PlaybackApi.kt`; правки
 * очереди — `QueueOps.kt`; скорость, тон, эквалайзер — `SoundFx.kt` и `SoundPrefs.kt`. Порт по смыслу
 * `ios/Sonar/Playback/PlaybackEngine.swift`; правила очереди — `Queue.kt` и `PlaybackPlan.kt`.
 *
 * **Как пользоваться из приложения**
 * 1. Один раз (например в `SonarActivity`) подключить `MediaController`: он запускает и держит сервис:
 *    `MediaController.Builder(ctx, SessionToken(ctx, ComponentName(ctx, PlaybackService::class.java))).buildAsync()`;
 *    отпустить в `onStop` / `onDestroy` (`MediaController.releaseFuture`). Разрешение `POST_NOTIFICATIONS` (API 33+)
 *    запрашивает приложение — без него уведомления не будет, звук играет.
 * 2. Читать состояние — `PlaybackService.state` (`StateFlow<PlaybackState>`, позиция обновляется раз в полсекунды,
 *    пока играет).
 * 3. Управлять — `PlaybackService.commands.play(tracks, index, context)`, `toggle()`, `next()`, `previous()`,
 *    `seek(ms)`, `setRepeat(mode)`, `setShuffle(on)`; очередь — `jumpTo(pos)`, `playNext(track)`, `addToQueue(track)`,
 *    `removeUpcoming(offset)`, `moveUpcoming(offset, toEnd)`. Скорость, тон и эквалайзер — через `SoundPrefs`.
 * 4. Подключить до первого `play`: `PlaybackService.resolve` (резерв `playable`), `isLiked` / `toggleLike` (хранилище
 *    лайков для ♥ в уведомлении); лайки поменялись в приложении — `commands.refreshLike()`.
 *
 * **Как устроена бесшовность.** В ExoPlayer лежат только текущий и следующий трек, уже с готовыми ссылками — так он
 * сам прогревает следующий и переходит без щели. Когда он перешёл сам, наша позиция сдвигается, старый трек
 * убирается, разрешается следующий-следующий. Дальше одного трека вперёд не разрешаем — ссылки протухают.
 * «Вперёд» / «назад» из уведомления и с гарнитуры идут в нашу очередь (`QueuePlayer`), а не в плейлист ExoPlayer.
 *
 * **Подгрузка следующего.** Не сразу: тикер (раз в полсекунды, пока играет) проверяет `PlaybackPlan.shouldPreload` —
 * до конца трека меньше [PRELOAD_LEAD_MS] (короткий трек — сразу). Не вышло — один повтор со свежей ссылкой через
 * [PRELOAD_RETRY_MS]; снова не вышло — следующий откроется обычным путём, когда текущий кончится. Поздние ответы
 * отсекает `preloadGen`.
 *
 * **Загрузка текущего.** Пока разрешается ссылка, ExoPlayer на паузе, а процессор держит `LoadWakeLock`. Повторы при
 * ошибке — `Attempt`: обычная → свежая → безопасная → резерв; не открылся — пропуск на следующий.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal lateinit var exo: ExoPlayer
        private set
    private var session: MediaLibrarySession? = null
    private val fx = SoundFx()

    // наша очередь: tracks — как передали, order — индексы в порядке игры, pos — позиция в order
    internal var tracks: List<Track> = emptyList()
    internal var order: List<Int> = emptyList()
    private var queueView: List<Track> = emptyList()
    internal var pos = 0
    @set:JvmName("assignRepeat") // иначе клэш JVM-подписи с `setRepeat` / `setShuffle` ниже
    internal var repeat = RepeatMode.Off
    @set:JvmName("assignShuffle")
    internal var shuffle = false
    internal var context: String? = null

    // загрузка текущего трека
    private var loadGen = 0
    private var resolveJob: Job? = null
    internal var loading = false
    private var wantPlay = false

    /** Выбрали «Sonar Mix» в машине: пока волна подбирает очередь, `play()` сессии идёт в [QueueHost.setWantPlay], а не в старый трек. */
    internal var autoHold = false
    internal var loadStartMs = 0L
    private var attempt = Attempt.Plain

    private var failures = 0
    private var failure: TrackFailure? = null
    private lateinit var loadLock: LoadWakeLock

    // подгрузка следующего
    private var preloadGen = 0
    private var preloadJob: Job? = null
    private var preloadFailedFor: Int? = null

    private var ticker: Job? = null
    private var likeShownFor: String? = null

    // история и журнал прослушиваний (A6): правила — `core/history/ListeningMeter.kt`; открывается при первом тике
    private val listening by lazy {
        ListeningRecorder(SonarApp.history, { SonarApp.library.isLiked(it) }, { SonarApp.library.isDisliked(it) })
    }

    // волна Sonar Mix (A6): подбор и правила — `WaveDriver`, здесь только короткие вызовы
    private val waveDriver by lazy { WaveDriver(this, scope, waveHost, MyWave(SonarWaveSource(), SonarWaveInputs())) }

    // музыка итогов и доступ волны к очереди (A6): `ServiceHosts.kt`
    private val recap = RecapSession(ServiceRecapHost(this))
    private val waveHost = ServiceWaveHost(this, recap)

    // таймер сна (Р4а): затухание, пауза и «до конца трека» — `ServiceSleep.kt`, правила — `SleepTimer.kt`
    private val sleep = ServiceSleep(this, scope, recap)

    // волна без сети (A7): кэш следующих треков и переход к подкачанному — `ServiceWaveCache.kt`
    private val waveCache = ServiceWaveCache(this, recap)

    // офлайн включили (A7): недоступное уходит из «Далее», играющее недоступное затихает — `OfflinePlayback.kt`
    private val offlineGuard = OfflineQueueGuard(this, scope)

    override fun onCreate() {
        super.onCreate()
        // сервис может подняться без окна (кнопка гарнитуры) — язык и словари ставим сами
        I18n.install(assets)
        loadLock = LoadWakeLock(this)
        val http = DefaultDataSource.Factory(this, OkHttpDataSource.Factory(GVideo.rangeClient(Http.client)))
        exo = ExoPlayer.Builder(this, fx.renderersFactory(this))
            .setMediaSourceFactory(DefaultMediaSourceFactory(http))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        exo.addListener(PlayerEvents())
        // скорость, тон и эквалайзер — из `SoundPrefs`: сразу как сохранены, потом на каждое изменение
        scope.launch { SoundPrefs.of(this@PlaybackService).state.collect { fx.apply(exo, it) } }
        session = MediaLibrarySession.Builder(this, QueuePlayer(exo, host), AutoLibraryCallback(SessionEvents(this), this, scope))
            .setBitmapLoader(CacheBitmapLoader(DataSourceBitmapLoader.Builder(this).setDataSourceFactory(http).build()))
            .setSessionActivity(openAppIntent(this))
            .setMediaButtonPreferences(listOf(likeButton(liked = false, enabled = false)))
            .build()
        setMediaNotificationProvider(DefaultMediaNotificationProvider.Builder(this).build().also { it.setSmallIcon(R.drawable.ic_headphone_fill) })
        PlaybackCommands.attach(this)
        scope.launch { SonarApp.offline.queuePrune.collect { offlineGuard.onOffline() } }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        // играет — остаёмся в фоне; не играет — сервис больше не нужен
        if (!isWantingToPlay()) pauseAllPlayersAndStopSelf()
    }

    override fun onDestroy() {
        PlaybackCommands.detach(this)
        waveDriver.reset()
        sleep.reset()
        scope.cancel()
        loadLock.release()
        session?.release()
        session = null
        exo.release()
        mutableState.value = PlaybackState()
        super.onDestroy()
    }

    // Команды (главный поток)

    internal fun startQueue(newTracks: List<Track>, index: Int, newContext: String?) {
        if (index !in newTracks.indices) return
        recap.takenOver()
        endListening(manualSkip = true, toWave = false)
        waveDriver.queueReplaced()
        tracks = newTracks.toList()
        order = QueueMath.makeOrder(tracks.size, index, shuffle)
        pos = maxOf(0, order.indexOf(index))
        context = newContext
        beginUserLoad()
        rebuildQueueView()
        loadCurrent(autoplay = true, newAttempt = Attempt.Plain, startMs = 0)
    }

    internal fun toggle() {
        if (currentTrack == null) return
        if (loading) {
            wantPlay = !wantPlay
            publish()
            return
        }
        when {
            exo.playbackState == Player.STATE_ENDED -> {
                // очередь кончилась, а потом в неё добавили трек — играем его, а не старый заново
                val following = PlaybackPlan.preloadPos(pos, order.size, repeat)
                if (following != null) {
                    goTo(following)
                } else {
                    exo.seekTo(0)
                    exo.play()
                }
            }
            exo.playbackState == Player.STATE_IDLE -> {
                // тот же трек открываем заново: скорость не сбрасываем
                beginUserLoad()
                loadCurrent(autoplay = true, newAttempt = Attempt.Plain, startMs = 0, resetRate = false)
            }
            exo.playWhenReady -> exo.pause()
            else -> exo.play()
        }
    }

    internal fun pause() {
        if (loading) {
            wantPlay = false
            publish()
            return
        }
        exo.pause()
    }

    internal fun next() {
        val target = QueueMath.nextPos(pos, order.size, repeat, manual = true) ?: return
        goTo(target)
    }

    /** Пользователь выбрал позицию [target] (вперёд, тап в очереди): подгруженный следующий — без паузы, остальное — загрузкой. */
    private fun goTo(target: Int) {
        endListening(manualSkip = true)
        beginUserLoad()
        val preloaded = PlaybackPlan.preloadPos(pos, order.size, repeat)
        if (!loading && target == preloaded && exo.mediaItemCount == 2) {
            advanceToPreloaded(target)
        } else {
            pos = target
            loadCurrent(autoplay = true, newAttempt = Attempt.Plain, startMs = 0)
        }
    }

    /** Тап по треку в очереди: позиция [target] в `PlaybackState.queue`. На текущем — ничего. */
    internal fun jumpTo(target: Int) {
        if (target !in order.indices || target == pos) return
        goTo(target)
    }

    internal fun previous() {
        val positionMs = if (loading) 0 else exo.currentPosition
        when (val action = PlaybackPlan.previous(positionMs, pos, order.size, repeat)) {
            PreviousAction.Restart -> {
                if (loading) return
                exo.seekTo(0)
                if (exo.playbackState == Player.STATE_ENDED) exo.play()
            }
            is PreviousAction.GoTo -> {
                endListening(manualSkip = true)
                beginUserLoad()
                pos = action.pos
                loadCurrent(autoplay = true, newAttempt = Attempt.Plain, startMs = 0)
            }
        }
    }

    internal fun seek(positionMs: Long) {
        if (loading || currentTrack == null) return
        exo.seekTo(positionMs.coerceAtLeast(0))
    }

    internal fun setRepeat(mode: RepeatMode) {
        repeat = mode
        resyncPreloaded()
    }

    internal fun setShuffle(on: Boolean) {
        if (on == shuffle) return
        shuffle = on
        val (newOrder, newPos) = PlaybackPlan.reorder(order, pos, tracks.size, on)
        order = newOrder
        pos = newPos
        rebuildQueueView()
        resyncPreloaded()
    }

    // Правка очереди

    /** «Следующим» / «В очередь». В пустую очередь трек становится текущим и играет. */
    internal fun enqueue(track: Track, next: Boolean) {
        val wasEmpty = order.isEmpty()
        editQueue { it.enqueue(track, next) }
        if (!wasEmpty) return
        waveDriver.queueReplaced()
        context = null
        beginUserLoad()
        loadCurrent(autoplay = true, newAttempt = Attempt.Plain, startMs = 0)
    }

    /** «Нет» / «Никогда»: убрать из «Далее» треки этих артистов, поставленные волной; играет такой — дальше (`QueueDrop`). */
    internal fun dropArtists(keys: Set<String>) {
        val hit = { track: Track -> QueueDrop.hit(track, keys, WaveStore.state.value.active && !recap.isActive) }
        editQueue { it.droppingUpcoming(hit) }
        currentTrack?.takeIf(hit)?.let { next() }
        waveDriver.topUpIfNeeded()
    }

    /**
     * Таймер сна: [option] — включить (идущий заменяется), null — выключить. «Конец трека» убирает подгруженный следующий
     * (иначе ExoPlayer перешёл бы на него сам), снятие — подгружает заново.
     */
    internal fun setSleep(option: SleepOption?) {
        val wasEndOfTrack = sleep.isEndOfTrack
        sleep.set(option)
        if (wasEndOfTrack != sleep.isEndOfTrack) resyncPreloaded()
    }

    internal fun beginRecap(track: Track, title: String) = recap.begin(track, title)

    internal fun setRecapGain(gain: Float) = recap.setGain(gain)

    internal fun endRecap() = recap.end()

    internal fun removeUpcoming(offset: Int) = editQueue { it.removeUpcoming(offset) }

    internal fun moveUpcoming(offset: Int, toEnd: Boolean) = editQueue { it.moveUpcoming(offset, toEnd) }

    /**
     * Применить правку к очереди. Текущий трек не трогается; если поменялся тот, что играет следом (или повтор одного
     * трека стал не тем), подгруженный в ExoPlayer выкидывается и берётся заново.
     */
    internal fun editQueue(edit: (QueueModel<Track>) -> QueueModel<Track>) {
        val before = QueueModel(tracks, order, pos)
        val after = edit(before)
        if (after == before) return
        val plannedBefore = preloadTargetRef()
        tracks = after.items
        order = after.order
        pos = after.pos
        rebuildQueueView()
        val plannedAfter = preloadTargetRef()
        val loaded = if (loading || exo.mediaItemCount < 2) null else exo.getMediaItemAt(1).mediaId
        val stale = PreloadSync.isStale(plannedBefore, plannedAfter, loaded) || exo.repeatMode != exoRepeatMode()
        if (stale) resyncPreloaded() else publish()
        waveCache.refresh()
    }

    /** Ref трека, который плеер играет следом сам; null — следом ничего или тот же трек. Номер в списке не годится: после удаления следующего он тот же. */
    private fun preloadTargetRef(): String? =
        PlaybackPlan.preloadPos(pos, order.size, repeat)?.let { order.getOrNull(it) }?.let { tracks.getOrNull(it)?.ref }

    // Очередь

    internal val currentTrack: Track? get() = order.getOrNull(pos)?.let { tracks.getOrNull(it) }

    /** Пользователь сам запустил трек: прежние сбои и их текст не в счёт. */
    internal fun beginUserLoad() {
        failures = 0
        failure = null
    }

    internal fun rebuildQueueView() {
        queueView = order.mapNotNull { tracks.getOrNull(it) }
    }

    internal fun isWantingToPlay(): Boolean =
        if (loading) wantPlay else exo.playWhenReady && exo.playbackState != Player.STATE_IDLE && exo.playbackState != Player.STATE_ENDED

    /** Разрешить поток текущего трека и поставить его в ExoPlayer одним элементом. */
    internal fun loadCurrent(
        autoplay: Boolean,
        newAttempt: Attempt,
        startMs: Long,
        resetRate: Boolean = !newAttempt.fresh,
    ) {
        waveCache.skipTarget(newAttempt.fresh)?.let { pos = it }
        val track = currentTrack ?: return
        loadGen += 1
        val gen = loadGen
        resolveJob?.cancel()
        invalidatePreload()
        if (newAttempt == Attempt.Plain) preloadFailedFor = null
        attempt = newAttempt
        // новый трек — скорость 1×; повтор со свежей ссылкой того же трека (`fresh`) не трогает, как `load(fresh:)` на iPhone
        if (resetRate) SoundPrefs.of(this).resetRate()
        loading = true
        wantPlay = autoplay
        loadStartMs = startMs
        // звук — стоп сразу; старый элемент снимаем, когда есть ссылка на новый. Свой wake lock ExoPlayer на паузе
        // отпускает — держим свой, пока идёт запрос
        loadLock.acquire()
        exo.playWhenReady = false
        // «до конца трека» опустил громкость к концу прошлого — новый трек не должен стартовать тихим
        sleep.restoreOnTrackChange()
        publish()
        val resolver = localFirst(resolve, AppLocalSources)
        val offlineAtStart = OfflineFlag.isOn
        resolveJob = scope.launch {
            val source = try {
                resolver(track, newAttempt.fresh, newAttempt.safe, newAttempt.broken)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Log.w(TAG, "поток ${track.ref} не получен", e)
                // офлайн включили, пока шла сеть: запрос оборвал сторож — не ошибка трека, не пропускаем и не тостим
                if (gen == loadGen && OfflineFailurePlan.pausesInstead(offlineAtStart, OfflineFlag.isOn)) {
                    stopAtCurrent()
                    return@launch
                }
                // зеркало iOS `PlaybackEngine.failed`: 404 SoundCloud — трек удалён, строку подпишет ✕
                SonarApp.removedTracks.onStreamFailed(track.ref, e)
                if (gen == loadGen) failCurrent(e)
                return@launch
            }
            // обложка — с диска, на IO; поколение сверяем уже после неё (за это время могли открыть другой трек)
            val cover = AppLocalSources.coverOffMain(track)
            if (gen != loadGen) return@launch
            SonarApp.removedTracks.onStreamResolved(track.ref)
            exo.setMediaItem(mediaItemOf(track, source, cover), startMs.coerceAtLeast(0))
            exo.repeatMode = exoRepeatMode()
            exo.prepare()
            fx.apply(exo, SoundPrefs.of(this@PlaybackService).state.value)
            exo.playWhenReady = wantPlay
            loading = false
            // дальше звук держит сам ExoPlayer (`WAKE_MODE_NETWORK`)
            loadLock.release()
            publish()
            waveCache.refresh()
        }
    }

    /** Трек не открылся: пропустить на следующий; если все подряд не играют — остановиться. */
    private fun failCurrent(cause: Throwable) {
        failures += 1
        val track = currentTrack
        // текст бережём до следующего заигравшего трека: при пропуске его покажет приложение, как тост iPhone
        failure = track?.let { TrackFailure(it.title, Service.fromRef(it.ref), cause) }
        val skipTo = PlaybackPlan.skipAfterFailure(pos, order.size, repeat, failures)
        if (skipTo == null) {
            stopAtCurrent()
            return
        }
        pos = skipTo
        loadCurrent(autoplay = true, newAttempt = Attempt.Plain, startMs = 0)
    }

    /** Таймер «до конца трека» сработал: следующий трек открывается на паузе (нет следующего — тот же, с начала). */
    private fun stopAfterTrack() {
        sleep.set(null)
        val target = QueueMath.nextPos(pos, order.size, repeat, manual = false)
        if (target != null && target != pos) {
            pos = target
            loadCurrent(autoplay = false, newAttempt = Attempt.Plain, startMs = 0)
            return
        }
        exo.pause()
        exo.seekTo(0)
        // таймер снят мимо `setSleep`: вернуть повтор одного трека и подгрузку следующего, которые «конец трека» отключал
        resyncPreloaded()
    }

    /** Встать на текущем треке без загрузки: ExoPlayer в IDLE — «играть» с уведомления откроет текущий трек заново (`QueuePlayer`), а не прежний. */
    private fun stopAtCurrent() {
        loading = false
        wantPlay = false
        exo.stop()
        loadLock.release()
        publish()
    }

    /** «Вперёд» на уже подгруженный трек: убрать текущий из ExoPlayer — он сам перейдёт на следующий, без паузы на сеть. */
    private fun advanceToPreloaded(target: Int) {
        pos = target
        attempt = Attempt.Plain
        preloadFailedFor = null
        SoundPrefs.of(this).resetRate()
        invalidatePreload()
        exo.removeMediaItem(0)
        exo.play()
        maybePreload()
        publish()
        waveCache.refresh()
    }

    // таймер «до конца трека» важнее повтора одного трека: круг не начинаем, трек доигрывает и встаёт
    private fun exoRepeatMode(): Int =
        if (!sleep.isEndOfTrack && PlaybackPlan.loopsCurrent(pos, order.size, repeat)) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF

    // Подгрузка следующего

    private fun invalidatePreload() {
        preloadGen += 1
        preloadJob?.cancel()
    }

    /** Повтор / перемешивание поменяли то, что играет следом: выкинуть подгруженный и взять заново. */
    internal fun resyncPreloaded() {
        invalidatePreload()
        preloadFailedFor = null
        if (!loading && exo.mediaItemCount > 1) exo.removeMediaItems(1, exo.mediaItemCount)
        exo.repeatMode = exoRepeatMode()
        maybePreload()
        publish()
        waveCache.refresh()
    }

    /** Пора подгружать следующий (`PlaybackPlan.shouldPreload`): зовётся из тикера и когда трек сменился или заиграл. */
    private fun maybePreload() {
        if (!recap.isActive) waveDriver.topUpIfNeeded()
        // «до конца трека»: следующий не подгружаем — после этого трека плеер должен остановиться
        if (loading || exo.mediaItemCount != 1 || sleep.isEndOfTrack) return
        val exoDuration = exo.duration.takeIf { it != C.TIME_UNSET }
        val durationMs = exoDuration ?: currentTrack?.durationMs?.toLong() ?: 0
        if (PlaybackPlan.shouldPreload(durationMs, exo.currentPosition)) preloadNext()
    }

    /** Разрешить следующий трек и положить в ExoPlayer вторым. Не дальше одного трека вперёд. */
    private fun preloadNext() {
        if (loading || exo.mediaItemCount != 1 || preloadJob?.isActive == true) return
        if (preloadFailedFor == pos) return
        val target = PlaybackPlan.preloadPos(pos, order.size, repeat) ?: return
        val track = order.getOrNull(target)?.let { tracks.getOrNull(it) } ?: return
        val gen = preloadGen
        val forPos = pos
        val resolver = localFirst(resolve, AppLocalSources)
        preloadJob = scope.launch {
            val source = resolveForPreload(resolver, track)
            if (gen != preloadGen) return@launch
            if (source == null) {
                // не страшно: когда текущий кончится, следующий откроется обычным путём (с повторами и пропуском)
                preloadFailedFor = forPos
                return@launch
            }
            val cover = AppLocalSources.coverOffMain(track)
            if (gen != preloadGen || loading || exo.mediaItemCount != 1) return@launch
            exo.addMediaItem(mediaItemOf(track, source, cover))
        }
    }

    // События ExoPlayer

    private inner class PlayerEvents : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (loading) return
            // доиграл сам (в том числе круг повтора одного трека) — не пропуск
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) {
                endListening(manualSkip = false)
            }
            if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) return
            val target = QueueMath.nextPos(pos, order.size, repeat, manual = false) ?: return
            if (target == pos) return
            pos = target
            attempt = Attempt.Plain
            preloadFailedFor = null
            SoundPrefs.of(this@PlaybackService).resetRate()
            invalidatePreload()
            val expected = currentTrack?.ref
            if (mediaItem?.mediaId != expected) {
                // ExoPlayer ушёл не туда, куда мы думали — берём трек по нашей очереди заново
                loadCurrent(autoplay = true, newAttempt = Attempt.Plain, startMs = 0)
                return
            }
            if (exo.currentMediaItemIndex > 0) exo.removeMediaItems(0, exo.currentMediaItemIndex)
            maybePreload()
            waveCache.refresh()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (loading) return
            when (playbackState) {
                Player.STATE_READY -> {
                    failures = 0
                    failure = null
                    maybePreload()
                }
                Player.STATE_ENDED -> {
                    endListening(manualSkip = false)
                    if (sleep.isEndOfTrack) {
                        stopAfterTrack()
                        return
                    }
                    // дошёл до конца своего плейлиста: следующий не успел подгрузиться — берём обычным путём
                    val target = QueueMath.nextPos(pos, order.size, repeat, manual = false)
                    if (target != null && target != pos) {
                        pos = target
                        loadCurrent(autoplay = true, newAttempt = Attempt.Plain, startMs = 0)
                    }
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (loading) return
            Log.w(TAG, "ошибка воспроизведения ${currentTrack?.ref}", error)
            if (exo.mediaItemCount > 1) {
                // ExoPlayer мог споткнуться о подгруженный следующий — убираем его и проверяем, играет ли текущий
                preloadFailedFor = pos
                invalidatePreload()
                exo.removeMediaItems(1, exo.mediaItemCount)
                exo.prepare()
                return
            }
            // офлайн включили, пока трек грузился / играл из сети, и поток оборвался: не повторяем и не пропускаем (иначе трек
            // «проезжается» до конца затухания и стартует следующий) — встаём на нём, как при ошибке запроса в `loadCurrent`
            val ref = currentTrack?.ref
            if (ref != null && OfflineFailurePlan.pausesOnPlayerError(OfflineFlag.isOn, AppLocalSources.isLocal(ref))) {
                stopAtCurrent()
                return
            }
            val retry = attempt.afterFailure
            if (retry != null) {
                loadCurrent(autoplay = true, newAttempt = retry, startMs = exo.currentPosition)
            } else {
                failCurrent(error)
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            ticker?.cancel()
            if (!isPlaying) return
            ticker = scope.launch {
                while (isActive) {
                    delay(POSITION_TICK_MS)
                    publish()
                    maybePreload()
                    countListening()
                }
            }
        }

        override fun onEvents(player: Player, events: Player.Events) {
            publish()
        }
    }

    // История прослушиваний

    /** Тик плеера: копим реально прослушанное; порог пройден — трек в историю и журнал. */
    private fun countListening() {
        if (loading || recap.isActive) return
        val track = currentTrack ?: return
        val duration = exo.duration.takeIf { it != C.TIME_UNSET } ?: 0
        guardHistory { listening.tick(track, exo.currentPosition, exo.isPlaying, duration) }
    }

    /** Трек сменился (вызывать до смены позиции): дослушан или пропущен — в историю, оценка исхода — волне ([toWave]). */
    internal fun endListening(manualSkip: Boolean, toWave: Boolean = true) {
        val track = currentTrack
        val reward = guardHistory { listening.end(manualSkip) }
        if (toWave && track != null && reward != null) waveDriver.ended(track, reward, manualSkip)
    }

    // сбой диска или истории не должен ронять плеер
    private inline fun <T> guardHistory(action: () -> T): T? =
        try {
            action()
        } catch (e: Exception) {
            Log.w(TAG, "история прослушиваний: ${e.javaClass.simpleName}")
            null
        }

    /** Запуск волны Sonar Mix ([seed] — «Волна по треку»). Подбор — в [WaveDriver]; сеть и ошибки — там же. */
    internal fun startWave(seed: Track?, mode: WaveMode) = waveDriver.start(seed, mode)

    // Состояние для приложения

    internal fun publish() {
        val track = currentTrack
        val exoDuration = exo.duration.takeIf { !loading && it != C.TIME_UNSET && it > 0 }
        mutableState.value = PlaybackState(
            current = track,
            isPlaying = isWantingToPlay(),
            positionMs = if (loading) loadStartMs else exo.currentPosition.coerceAtLeast(0),
            durationMs = exoDuration ?: track?.durationMs?.toLong() ?: 0,
            queue = queueView,
            pos = pos,
            repeat = repeat,
            shuffle = shuffle,
            isLoading = loading,
            error = failure?.let(TrackFailure::text) ?: waveDriver.notice,
            context = context,
            isRecap = recap.isActive,
            failedRef = if (failure != null && !loading) track?.ref else null,
        )
        if (track?.ref != likeShownFor) refreshLikeButton()
    }

    // ♥ в уведомлении

    internal fun refreshLikeButton() {
        val track = currentTrack
        likeShownFor = track?.ref
        val liked = track != null && isLiked(track)
        session?.setMediaButtonPreferences(listOf(likeButton(liked, enabled = track != null)))
    }

    /** Что сервис отдаёт `QueuePlayer` (см. [QueueHost]). */
    private val host = object : QueueHost {
        override val hasNext: Boolean get() = QueueMath.nextPos(pos, order.size, repeat, manual = true) != null
        override val hasQueue: Boolean get() = order.isNotEmpty()
        override val isLoading: Boolean get() = loading || autoHold
        override val isStopped: Boolean get() = !loading && currentTrack != null && exo.playbackState == Player.STATE_IDLE

        override fun next() = this@PlaybackService.next()

        override fun previous() = this@PlaybackService.previous()

        override fun setWantPlay(play: Boolean) {
            wantPlay = play
            publish()
        }

        override fun reloadCurrent() = toggle()
    }

    companion object {
        private const val TAG = "SonarPlayback"
        private const val POSITION_TICK_MS = 500L

        private val mutableState = MutableStateFlow(PlaybackState())

        /** Состояние плеера для экранов (мини-плеер, полный плеер, строки треков). */
        val state: StateFlow<PlaybackState> = mutableState.asStateFlow()

        /** Волна Sonar Mix: играет ли, режим, от какого трека, грузится ли — кнопка ▶ и подпись на Главной. */
        val waveState: StateFlow<WaveState> get() = WaveStore.state

        /** Команды плееру из приложения; см. KDoc класса. */
        val commands: PlaybackCommands get() = PlaybackCommands

        /**
         * Откуда взять поток трека. `fresh` — прежняя ссылка протухла; `safe` — самый осторожный вариант потока (как
         * `MusicCore.stream(safe:)`); `broken` — свой сервис не играет, нужен резерв. По умолчанию — свой сервис без
         * резерва; резерв (`playable`) подставляет приложение.
         */
        @Volatile
        var resolve: Resolver = { track, fresh, safe, _ -> SonarApp.music.stream(track.ref, fresh, safe) }

        /** Трек в Любимых — для заполненного ♥ в уведомлении. */
        @Volatile
        var isLiked: (Track) -> Boolean = { false }

        /** Нажали ♥ в уведомлении: переключить лайк трека (после — кнопка перерисуется сама). */
        @Volatile
        var toggleLike: (Track) -> Unit = { }
    }
}

/** Хук «откуда взять поток трека» (`PlaybackService.resolve`): `fresh`, `safe`, `broken` — см. [PlaybackService.resolve]. */
typealias Resolver = suspend (track: Track, fresh: Boolean, safe: Boolean, broken: Boolean) -> StreamSource
