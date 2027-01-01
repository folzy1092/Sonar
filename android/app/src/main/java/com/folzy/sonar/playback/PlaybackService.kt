package com.folzy.sonar.playback

import com.folzy.sonar.playback.fx.EqAudition
import com.folzy.sonar.playback.waveform.WaveformSource
import com.folzy.sonar.Action
import com.folzy.sonar.Actions
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.media.AudioManager
import androidx.core.content.ContextCompat
import android.os.SystemClock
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
import com.folzy.sonar.core.blend.BlendTrace
import com.folzy.sonar.core.account.AccountSwitch
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.share.LocalSettings
import com.folzy.sonar.core.history.ListeningRecorder
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.Http
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.FallbackGate
import com.folzy.sonar.core.providers.GVideo
import com.folzy.sonar.core.rooms.Room
import com.folzy.sonar.core.rooms.RoomOverlap
import com.folzy.sonar.core.rooms.RoomContext
import com.folzy.sonar.core.rooms.RoomCommand
import com.folzy.sonar.core.rooms.RoomControl
import com.folzy.sonar.core.rooms.RoomCore
import com.folzy.sonar.core.rooms.RoomRules
import com.folzy.sonar.core.blend.BlendPhase
import com.folzy.sonar.playback.blend.BlendPlayerDeck
import com.folzy.sonar.playback.blend.BlendUiState
import com.folzy.sonar.playback.blend.DecksPrefs
import com.folzy.sonar.playback.blend.ServiceDecks
import com.folzy.sonar.playback.wave.MyWave
import com.folzy.sonar.playback.wave.SonarWaveInputs
import com.folzy.sonar.playback.wave.SonarWaveSource
import com.folzy.sonar.playback.wave.WaveMode
import com.folzy.sonar.playback.wave.WaveState
import com.folzy.sonar.playback.wave.WaveStore
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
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
 *    `removeUpcoming(row)`, `moveUpcoming(row, toEnd)`. Скорость, тон и эквалайзер — через `SoundPrefs`.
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
    // главный плеер: тот, что слышно как текущий трек. Второй (`decks.standby`) ждёт следующий и играет перекрытие —
    // `ServiceDecks`; плееры меняются ролями, `exo` — всегда главный
    internal lateinit var exo: ExoPlayer
        private set
    private var session: MediaLibrarySession? = null
    private val fxByPlayer = LinkedHashMap<ExoPlayer, SoundFx>()
    private val queuePlayers = LinkedHashMap<ExoPlayer, QueuePlayer>()
    private val events = PlayerEvents()
    private val standbyEvents = StandbyEvents()
    private lateinit var decks: ServiceDecks
    private val interruption = AudioInterruption(scope, SystemClock::elapsedRealtime) { decks.setExternalGain(it) }
    private val audioPrefs by lazy { getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE) }
    private var gapless = true
    private val similar = SimilarQueueDriver(scope)
    private val audioListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == GaplessPlayback.KEY) refreshGapless()
        if (key == null || key == SimilarAutoplay.KEY) refreshSimilar()
        if (key == "service.yandex.censor_tracks" && !OfflineFlag.isOn && ::decks.isInitialized) {
            if (currentTrack?.ref?.startsWith("ym:") == true && loading && personalQueueAvailable && !fromSnapshot) {
                reloadSource()
            } else {
                if (!decks.blend.isActive) decks.dropPrepared()
                resyncPreloaded()
            }
        }
    }
    private lateinit var deckHost: ServiceDeckHost

    // наша очередь: tracks — как передали, order — индексы в порядке игры, pos — позиция в order
    internal var tracks: List<Track> = emptyList()
        set(value) {
            field = value
            queueSnapshot = value
        }
    internal var order: List<Int> = emptyList()
    internal var origins = QueueOrigins()
    private var visibleOrigins = QueueOrigins()
    private var checkedOrigins: QueueOrigins? = null
    private var queueLibrary: QueueLibrary? = null
    private var finishing: String? = null
    private var checkingPlaylist = false
    private var queueView: List<Track> = emptyList()
    private val queueLayoutEpoch = PlaybackTimelineEpoch()
    private var playbackOwner = PlaybackCommands.accountGeneration
    private var playbackAccount: String? = null
    internal var pos = 0
    /** Повтор, который выбрал человек (его видит экран); в комнате не действует — [repeat]. */
    internal var ownRepeat = RepeatMode.Off

    /** Повтор, который работает: в комнате очередь ведёт сервер — повтора нет (`RoomRules.loop`). */
    @set:JvmName("assignRepeat") // иначе клэш JVM-подписи с `setRepeat` / `setShuffle` ниже
    internal var repeat: RepeatMode
        get() = RoomRules.loop(ownRepeat, inRoom)
        set(value) {
            ownRepeat = value
        }
    @set:JvmName("assignShuffle")
    internal var shuffle = false
    internal var context: String? = null
        set(value) {
            field = value
            if (fixedTempo?.scope != value) fixedTempo = null
        }

    /** Играет комната (`RoomPlayback`): контекст `room:<id>`. Скорость — комнатная, тон не меняется, повтора и Волны нет. */
    internal val inRoom: Boolean get() = RoomContext.isRoom(context)

    // комната со стороны плеера: подстройка скорости и «пауза не от комнаты» — `ServiceRoom.kt`
    private val room = ServiceRoom()

    // загрузка текущего трека
    private var loadGen = 0
    private val timelineEpoch = PlaybackTimelineEpoch()
    private var lyricsSeekRevision = 0L
    private var resolveJob: Job? = null
    internal var loading = false
    private var resolvingPin: ServiceID? = null
    private val pendingLoad = PendingLoadTransport()

    /** Выбрали «Sonar Mix» в машине: пока волна подбирает очередь, `play()` сессии идёт в [QueueHost.setWantPlay], а не в старый трек. */
    internal var autoHold = false
    internal val loadStartMs: Long get() = pendingLoad.positionMs
    private var attempt = Attempt.Plain

    private var failures = 0
    private var failure: TrackFailure? = null
    private var failedListening = false
    private lateinit var loadLock: LoadWakeLock

    // подгрузка следующего
    private var preloadGen = 0
    private var preloadJob: Job? = null
    private var preloadFailedFor: Int? = null

    private var ticker: Job? = null
    private var likeShownFor: String? = null

    // история и журнал прослушиваний (A6): правила — `core/history/ListeningMeter.kt`; открывается при первом тике
    internal var playPrivacy = privateListening.mark()
        private set

    internal fun privacyChanged() {
        listening.discardFailure()
        publish()
    }

    private val publicListening get() = privateListening.publicSince(playPrivacy)

    private val listening by lazy {
        ListeningRecorder(SonarApp.history, { SonarApp.library.isLiked(it) }, { SonarApp.library.isDisliked(it) })
    }

    // волна Sonar Mix (A6): подбор и правила — `WaveDriver`, здесь только короткие вызовы
    private val waveDriver by lazy { WaveDriver(this, scope, waveHost, ::newWave) }

    // волна пишет в обезличенную суточную сводку (`privacy.improve_mix`): выдачу и исходы треков; темп и тон — из кэша анализа сведения
    private fun newWave() = MyWave(
        SonarWaveSource(), SonarWaveInputs(),
        telemetry = SonarApp.telemetry, analysis = { ref -> SonarApp.blend.peek(ref) },
    )

    // музыка итогов и доступ волны к очереди (A6): `ServiceHosts.kt`
    private val recap = RecapSession(ServiceRecapHost(this))
    private val waveHost = ServiceWaveHost(this, recap)

    // таймер сна (Р4а): затухание, пауза и «до конца трека» — `ServiceSleep.kt`, правила — `SleepTimer.kt`
    private val sleep = ServiceSleep(this, scope, recap)

    // волна без сети (A7): кэш следующих треков и переход к подкачанному — `ServiceWaveCache.kt`
    private val waveCache = ServiceWaveCache(this, recap)

    // офлайн включили (A7): недоступное уходит из «Далее», играющее недоступное затихает — `OfflinePlayback.kt`
    private val offlineGuard = OfflineQueueGuard(this, scope)

    /**
     * Очередь, поднятая из снимка после аварии, стоит на паузе без потока: секунда, с которой откроется трек по ▶ (`toggle`).
     * Любая загрузка (`loadCurrent`) её обнуляет.
     */
    private var restoredPositionMs = 0L

    /**
     * Очередь поднята из снимка, и человек ещё ничего не делал (play, смена трека, правка очереди, перемотка): «сейчас играет» на
     * сервер не шлём — иначе восстановленное затёрло бы то, что играет на другом устройстве (`PlaybackState.fromSnapshot`).
     */
    private var fromSnapshot = false
    private var restoredAfter: PlaybackExit? = null

    private fun touched() {
        if (shared?.handoff == true) exo.pause()
        shared?.result?.complete(false)
        shared = null
        PlaybackCommands.userActed()
        fromSnapshot = false
    }

    // снимок очереди на диск и восстановление после аварии (docs/RELIABILITY_7.md п.7): `ServiceSnapshot.kt`
    private val snapshots by lazy {
        ServiceSnapshot(
            host = snapshotHost, store = SonarApp.playbackSnapshots, main = scope,
            account = { accountKey() },
            mode = { restoreMode(this) },
            isLocal = AppLocalSources::isLocal, offline = { OfflineFlag.isOn },
            previousExit = { PlaybackExit.previous(this, it) },
            awaitLocalIndexes = {
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    SonarApp.downloads.load()
                    SonarApp.waveCache.load()
                    runCatching { SonarApp.trackCache.load() }
                }
            },
        )
    }

    // Во время поиска потока ExoPlayer уже на паузе. Его реакция на смену выхода
    // не обязана дать callback, а флаг запуска нового трека пока хранится у сервиса.
    private val noisyRoute = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY) return
            cancelPendingPlayback()
            if (loading) pause()
        }
    }

    override fun onCreate() {
        super.onCreate()
        // сервис может подняться без окна (кнопка гарнитуры) — язык и словари ставим сами
        I18n.install(this)
        loadLock = LoadWakeLock(this)
        val http = DefaultDataSource.Factory(this, OkHttpDataSource.Factory(GVideo.rangeClient(Http.client)))
        val firstFx = SoundFx()
        val secondFx = SoundFx()
        val first = buildPlayer(firstFx, http, handlesFocus = true)
        val second = buildPlayer(secondFx, http, handlesFocus = false)
        exo = first
        fxByPlayer[first] = firstFx
        fxByPlayer[second] = secondFx
        first.addListener(events)
        first.addListener(standbyEvents)
        second.addListener(standbyEvents)
        queuePlayers[first] = QueuePlayer(first, host)
        queuePlayers[second] = QueuePlayer(second, host)
        deckHost = ServiceDeckHost(this, scope, DecksPrefs.of(getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)))
        decks = ServiceDecks(
            deckHost, scope,
            BlendPlayerDeck(first, firstFx.dsp, scope, canPlay = { exo === first || canPrepareNext() }),
            BlendPlayerDeck(second, secondFx.dsp, scope, canPlay = { exo === second || canPrepareNext() }),
        )
        for ((player, fx) in fxByPlayer) {
            fx.route.changed = { if (player === exo && player.isPlaying) updateEqOutput() }
            player.addListener(object : Player.Listener {
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    if (mediaItem != null) fx.applyEqualizer(soundFor(player, heardSound()))
                }
            })
        }
        scope.launch {
            eqProfiles.state.collect {
                // Изменение слоя под активным треком не трогает скорость, но может повлиять на дек B.
                val sound = heardSound()
                fxByPlayer.forEach { (player, fx) ->
                    if (player !== exo) fx.applyEqualizer(soundFor(player, sound))
                }
            }
        }
        // скорость, тон и эквалайзер — из `SoundPrefs`: сразу как сохранены, потом на каждое изменение
        scope.launch { SoundPrefs.of(this@PlaybackService).state.collect { applySound(it) } }
        session = MediaLibrarySession.Builder(this, queuePlayers.getValue(first), AutoLibraryCallback(SessionEvents(this), this, scope))
            .setBitmapLoader(CacheBitmapLoader(DataSourceBitmapLoader.Builder(this).setDataSourceFactory(http).build()))
            .setSessionActivity(openAppIntent(this))
            .setMediaButtonPreferences(listOf(likeButton(liked = false, enabled = false)))
            .build()
        setMediaNotificationProvider(DefaultMediaNotificationProvider.Builder(this).build().also { it.setSmallIcon(R.drawable.ic_headphone_fill) })
        if (com.folzy.sonar.BuildConfig.SONAR_INSTALLED_BUILD_GATE) scope.launch {
            (application as SonarApp).installedBuild.state.collect {
                if (!SonarApp.buildPlaybackAllowed()) pauseForBuildAccess()
            }
        }
        scope.launch {
            combine(SonarApp.waveMixOptions.choices, com.folzy.sonar.playback.wave.WaveSources.state,
                SonarApp.artistPrefs.prefs) { options, source, artists -> Triple(options, source, artists) }
                .drop(1).collect {
                    if (waveState.value.active && !waveState.value.loading && playbackOwner == PlaybackCommands.accountGeneration &&
                        playbackAccount == accountKey()) waveDriver.retune()
                }
        }
        scope.launch {
            var previous = SonarApp.library.sources.value
            SonarApp.library.sources.collect { pins ->
                val old = previous
                previous = pins
                if (old == pins || OfflineFlag.isOn || !personalQueueAvailable || fromSnapshot) return@collect
                fun changed(track: Track?) = track != null && old[track.ref] != pins[track.ref]
                // Не прерываем уже звучащую запись при синхронизации библиотеки. При открытии
                // или буферизации новый выбор сразу заменяет запрос к прежнему сервису.
                if (changed(currentTrack) && (loading || exo.playbackState == Player.STATE_BUFFERING)) {
                    currentTrack?.let { sourceChanged(it.ref) }
                } else if (changed(deckHost.upcoming)) {
                    invalidatePreparedSource()
                }
            }
        }
        scope.launch {
            var previous = false
            SonarApp.offline.state.collect { on ->
                if (on) similar.cancel()
                if (previous != on) offlineGuard.onModeChanged(on)
                previous = on
            }
        }
        audioPrefs.registerOnSharedPreferenceChangeListener(audioListener)
        scope.launch { LocalSettings.values.collect { refreshGapless(); refreshSimilar() } }
        // Действует и при погашенном экране, без открытой страницы плейлиста.
        scope.launch { SonarApp.playlists.playlists.collect { refreshPlaylist() } }
        scope.launch { SonarApp.playlists.selectionRevision.collect { refreshPlaylist() } }
        scope.launch { com.folzy.sonar.core.account.FreeTestMode.owner.collect { refreshPlaylist(); applySound() } }
        scope.launch { SonarApp.account.state.collect { refreshPlaylist(); applySound() } }
        ContextCompat.registerReceiver(
            this, noisyRoute, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // команды, ждавшие запуска сервиса, выполняются только после восстановления очереди: иначе первое действие человека
        // обгоняет снимок, и тот молча пропускается
        snapshots.restoreAtStart {
            playbackOwner = PlaybackCommands.accountGeneration
            playbackAccount = accountKey()
            PlaybackCommands.attach(this)
        }
    }

    private fun buildPlayer(fx: SoundFx, http: DefaultDataSource.Factory, handlesFocus: Boolean): ExoPlayer =
        ExoPlayer.Builder(this, fx.renderersFactory(this))
            .setMediaSourceFactory(DefaultMediaSourceFactory(androidx.media3.datasource.DataSource.Factory {
                CachePlaybackSource(http.createDataSource(), SonarApp.trackCache)
            }))
            .setAudioAttributes(MUSIC_ATTRIBUTES, handlesFocus)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

    private data class FixedTempo(
        val scope: String, val title: String, val guide: FixedTempoSelection, var options: Long,
        val owner: String, val refill: FixedTempoRefill,
    )
    private var tempoRefillJob: Job? = null
    private var personalTempo: FixedTempo? = null
    private var fixedTempo: FixedTempo? = null
        set(value) {
            if (field === value) return
            field = value
            tempoRefillJob?.cancel()
            tempoRefillJob = null
        }
    private val scopedFixedTempo: FixedTempo? get() = fixedTempo?.takeIf { it.scope == context && !inRoom }

    private fun effectiveSound(own: SoundState): SoundState = RoomSound.effective(own, inRoom, room.rate)

    // Скорость и тон дека после сведения: B играет на временном коэффициенте перехода и после передачи дека плавно
    // возвращается к цели (`BlendHoldSound` — решает, `BlendRateReturn` — ведёт возврат); в `SoundPrefs` коэффициент не идёт
    private val holdSound = BlendHoldSound()
    private val rateReturn = BlendRateReturn()
    private var rateReturnJob: Job? = null

    private val eqProfiles by lazy { SoundPrefs.of(this).profiles }

    private var comparison: EqAudition? = null

    private fun canMeasureEq(continuing: Boolean = false): Boolean {
        // Краткая буферизация неизменённой записи не равна паузе. Новое сравнение ждёт живых PCM.
        val running = exo.isPlaying || (continuing && exo.playWhenReady && exo.playbackState == Player.STATE_BUFFERING &&
            exo.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE && exo.playerError == null)
        return running && !loading && !inRoom && !recap.isActive &&
            (!decks.transferBlocked || decks.blend.phase == BlendPhase.PLANNED) && !hasLyricsLoop &&
            !keepWaveHead && currentTrack?.ref == exo.currentMediaItem?.mediaId && PlaybackCommands.forwarder?.isActive != true
    }

    internal fun startEqComparison(timeline: Long, gains: List<Double>): EqAudition? {
        if (!canMeasureEq() || state.value.timelineEpoch != timeline || heardSound().eqGains != gains) return null
        val processor = fxByPlayer[exo]?.equalizer?.takeIf { it.isProcessing } ?: return null
        val check = EqAudition()
        processor.audition(check)
        comparison = check
        return check
    }

    private fun stopEqComparison() {
        if (comparison == null) return
        comparison?.ended = true
        comparison = null
        fxByPlayer[exo]?.equalizer?.audition(null)
    }

    private fun updateEqOutput() {
        val output = fxByPlayer[exo]?.route?.current()
        if (output != eqProfiles.state.value.output) stopEqComparison()
        eqProfiles.route(output)
    }

    private fun soundFor(player: ExoPlayer, requested: SoundState): SoundState {
        val sound = if (requested.space < 3 && requested.reverb == 0.0) requested else requested.gated(
            com.folzy.sonar.core.account.DeepAccess.locked(com.folzy.sonar.core.account.SonarDeep.mine(SonarApp.account.user)),
        )
        val ref = player.currentMediaItem?.mediaId ?: return sound
        val gains = eqProfiles.forDeck(ref)
        return if (sound.eqGains == gains) sound else sound.copy(eqGains = gains)
    }

    /** Эквалайзер — у обоих плееров, скорость и тон — только у главного (уходящий доигрывает со своей). */
    private fun applySound(own: SoundState = SoundPrefs.of(this).state.value) {
        val state = effectiveSound(own)
        fxByPlayer.forEach { (player, fx) -> fx.applyEqualizer(soundFor(player, state)) }
        // скоростью дека правит сведение: пока идёт переход — не трогаем, потом `holdRate(false)` решает, что делать
        if (decks.holdingRate || (scopedFixedTempo != null && exo.currentMediaItem?.mediaId != currentTrack?.ref)) return
        // возврат после сведения ещё идёт и человек звук не менял — скоростью правит возврат
        if (!holdSound.shouldWrite(state)) return
        stopRateReturn()
        fxByPlayer.getValue(exo).apply(exo, soundFor(exo, state))
    }

    /** Обычная очередь сбрасывает скорость, подбор по звучанию сохраняет выбор слушателя. */
    private fun resetTrackRate() {
        holdSound.onNewTrack()
        stopRateReturn()
        if (!inRoom) SoundPrefs.of(this).resetRate(tempoSelection = scopedFixedTempo != null)
    }

    private fun nowSec(): Double = android.os.SystemClock.elapsedRealtime() / 1000.0

    /** Возврат скорости после сведения: шаги по таймеру, пока не доедет до цели (`BlendRateReturn`). */
    private fun startRateReturn(deckSpeed: Double) {
        rateReturn.begin(deckSpeed, nowSec())
        rateReturnJob?.cancel()
        rateReturnJob = scope.launch {
            while (isActive && rateReturn.active) {
                delay(BlendRateReturn.STEP_MS)
                val quiet = !decks.holdingRate && !decks.blend.isActive
                rateReturn.step(nowSec(), heardSound().exactRate, quiet, exo.isPlaying)?.let(::writeDeckSpeed)
            }
        }
    }

    private fun stopRateReturn() {
        rateReturn.cancel()
        rateReturnJob?.cancel()
        rateReturnJob = null
    }

    /** Same source as MediaSession: the currently selected ExoPlayer, including during fixed tempo, a blend or a room. */
    private fun publishHeardRate() {
        mutableHeardRate.value = SoundMath.activeDeckRate(currentTrack?.ref, exo.currentMediaItem?.mediaId, loading, exo.playbackParameters.speed)
    }

    /** Дописать возврат сразу (следующий переход, перемотка): дек — на цели. */
    private fun finishRateReturn() {
        val target = rateReturn.finish(heardSound().exactRate) ?: return
        rateReturnJob?.cancel()
        rateReturnJob = null
        writeDeckSpeed(target)
    }

    /** Скорость [speed] главному деку с тоном по звуку пользователя (связанный идёт за скоростью, свой — держится). */
    private fun writeDeckSpeed(speed: Double) {
        val sound = heardSound()
        fxByPlayer.getValue(exo).apply(exo, soundFor(exo, sound.copy(deckRate = speed)))
    }

    /**
     * Скоростью правит сведение (`hold`). `hold(false)` после промоута временный коэффициент перехода не принимается как
     * скорость пользователя: дек плавно возвращается к цели (`BlendRateReturn` — когда цепочка сведения успокоится, мелкими
     * шагами: каждая запись `PlaybackParameters` сбрасывает цепочку). Человек сам менял скорость или тон во время
     * перехода — применяем его выбор; переход сорван, A играет дальше — как раньше (`applySound` пишет, только если
     * скорость разошлась), цель B к A не применяется.
     */
    internal fun holdRate(on: Boolean) {
        if (on) {
            // следующий переход: незаконченный возврат доводим одной записью (план считает `rateA` от цели — дек A должен
            // быть на ней; B ещё грузится, цепочка A нейтральна), дальше скоростью правит сведение — как на iPhone
            finishRateReturn()
            holdSound.onHold()
            return
        }
        val params = exo.playbackParameters
        val own = SoundPrefs.of(this).state.value
        val result = holdSound.release(own, inRoom, params.speed, params.pitch, effectiveSound(own))
        if (result.pitchMismatch) {
            decks.note("PITCH_MISMATCH", "reason=pitch_mismatch speed=${BlendTrace.fmt("%.3f", result.speed)} deck_pitch=${BlendTrace.fmt("%.3f", params.pitch.toDouble())}")
        }
        if (result.outcome == HoldOutcome.GLIDE) startRateReturn(result.speed)
        applySound()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session?.takeIf { SonarApp.buildPlaybackAllowed() }

    override fun onTaskRemoved(rootIntent: Intent?) {
        snapshots.flush()
        // играет — остаёмся в фоне; не играет — сервис больше не нужен
        if (!isWantingToPlay()) pauseAllPlayersAndStopSelf()
    }

    override fun onDestroy() {
        audioPrefs.unregisterOnSharedPreferenceChangeListener(audioListener)
        interruption.reset()
        offlineGuard.cancelFade()
        stopEqComparison()
        clearLyricsLoop()
        unregisterReceiver(noisyRoute)
        shared?.result?.complete(false)
        shared = null
        snapshots.flush()
        snapshots.close()
        PlaybackCommands.detach(this)
        waveDriver.reset()
        sleep.reset()
        decks.release()
        scope.cancel()
        loadLock.release()
        session?.release()
        session = null
        fxByPlayer.values.forEach { it.route.close() }
        eqProfiles.playing(null)
        eqProfiles.route(null)
        queuePlayers.keys.forEach { it.release() }
        mutableHeardRate.value = null
        mutableBlend.value = BlendUiState()
        mutableState.value = PlaybackState()
        super.onDestroy()
    }

    // Команды (главный поток)

    private class PendingShared(val audio: SharedAudio, val before: RecapSnapshot, val resume: Boolean,
        val result: kotlinx.coroutines.CompletableDeferred<Boolean>, val handoff: Boolean,
        val intent: Long = PlaybackCommands.intentGeneration, val decoder: SharedDecoderGate = SharedDecoderGate(),
        val tempoStart: Boolean = false, val previousTempo: FixedTempo? = null)
    private var shared: PendingShared? = null
    internal fun hasProvisional(ref: String) = shared?.audio?.ref == ref
    internal val sharedSessionProtected: Boolean get() = inRoom || recap.isActive ||
        scopedFixedTempo != null || decks.blend.isActive || decks.blend.phase == BlendPhase.PREROLLING ||
        waveState.value.let { it.active || it.loading } ||
        SonarApp.blendParty.isActive

    /** Accept only after Exo has actually prepared the expected recording; do not throw away the old queue on failure. */
    internal val handoffBlocked: Boolean get() = privateListening.active || sharedSessionProtected || decks.transferBlocked ||
        shared != null || hasLyricsLoop || loading || playbackOwner != PlaybackCommands.accountGeneration ||
        playbackAccount != accountKey()

    internal fun startShared(
        track: Track, audio: SharedAudio, result: kotlinx.coroutines.CompletableDeferred<Boolean>, transferMs: Long? = null,
    ) {
        shared?.let { finishShared(it.result, false) }
        if (sharedSessionProtected || PlaybackCommands.forwarder?.isActive == true) { result.complete(false); return }
        val old = ServiceRecapHost(this).capture()
        val resume = isWantingToPlay()
        shared = PendingShared(audio, old, resume, result, handoff = transferMs != null)
        startQueue(listOf(track), 0, null, audio, startMs = transferMs ?: 0)
    }

    internal fun ownsHandoff(result: kotlinx.coroutines.CompletableDeferred<Boolean>): Boolean =
        shared?.result === result && shared?.handoff == true

    internal fun finishShared(
        result: kotlinx.coroutines.CompletableDeferred<Boolean>, success: Boolean, confirmed: Boolean = false,
    ) {
        val request = shared?.takeIf { it.result === result } ?: return
        if (request.handoff && success && !confirmed) {
            if (exo.isPlaying && exo.currentMediaItem?.mediaId == request.audio.ref) result.complete(true)
            return
        }
        shared = null
        if (request.handoff && !success) exo.pause()
        if (SonarApp.account.user?.id != request.audio.owner || currentTrack?.ref != request.audio.ref) {
            result.complete(false)
            return
        }
        val playable = success && request.audio.allowed(request.audio.ref, SonarApp.account.user?.id, OfflineFlag.isOn, SonarApp.censorYandex())
        if (!playable) {
            if (request.before.hasCurrent) {
                val resume = if (request.handoff) request.resume && request.intent == PlaybackCommands.intentGeneration
                    else pendingLoad.resumePrevious(request.resume, loading, exo.playWhenReady)
                val host = ServiceRecapHost(this)
                if (request.tempoStart) {
                    fixedTempo = request.previousTempo
                    host.restore(request.before, resume, resetRate = false)
                } else host.load(request.before, resume)
            } else clearQueueForSignOut()
        } else if (!request.handoff && !request.tempoStart) SonarApp.announceShared(request.audio.ref, request.audio.via)
        if (request.tempoStart && !playable) result.completeExceptionally(TempoUnavailable())
        else result.complete(playable)
    }

    internal fun startQueue(
        newTracks: List<Track>, index: Int, newContext: String?, prepared: SharedAudio? = null,
        firstSuggestion: Int = newTracks.size, startMs: Long = 0,
        sources: QueueOrigins = QueueOrigins(),
    ) {
        if (!SonarApp.buildPlaybackAllowed()) return
        if (index !in newTracks.indices) return
        sources.playlists[index]?.let { if (!liveLibrary().allows(it, newTracks[index])) return }
        if (!RoomContext.isRoom(newContext)) {
            // Прямые запуски (в том числе Android Auto) могут миновать очередь команд телефона.
            PlaybackCommands.personalQueueChosen()
            SonarApp.blendParty.end()
            room.forget()
            personalTempo = null
        } else if (!inRoom) {
            room.forget()
            personalTempo = null
            if (personalQueueAvailable && currentTrack != null) {
                personalTempo = scopedFixedTempo
                room.remember(accountKey(), PlaybackCommands.accountGeneration, RestoredQueue(
                    tracks, order, pos, snapshotPositionMs(), shuffle, ownRepeat, context, origins, playPrivacy,
                ))
                if (publicListening) snapshots.flush()
            }
        }
        if (prepared == null) touched() else fromSnapshot = false
        Actions.note(Action.PLAY)
        recap.takenOver()
        endListening(manualSkip = true, toWave = false)
        waveDriver.queueReplaced()
        tracks = newTracks.toList()
        origins = sources.copy(automatic = (firstSuggestion until tracks.size).toSet())
        finishing = null
        order = QueueMath.makeOrder(tracks.size, index, shuffle)
        pos = maxOf(0, order.indexOf(index))
        context = newContext
        room.release()
        beginUserLoad()
        rebuildQueueView()
        // Даже при мгновенном открытии файла старт комнаты определяет только её якорь.
        loadCurrent(autoplay = !inRoom, newAttempt = Attempt.Plain, startMs = startMs, prepared = prepared)
    }

    /** Простой кроссфейд не управляет темпом. На старте B уже играет с личной скоростью и тоном. */
    internal fun prepareCrossfadeSound(player: ExoPlayer) {
        if (scopedFixedTempo != null) fxByPlayer.getValue(player).apply(player, soundFor(player, heardSound()))
    }

    internal fun launchFixedTempo(
        start: TempoStart.Ready, origin: PlaylistOrigin?, title: String, result: kotlinx.coroutines.CompletableDeferred<Boolean>,
    ): Boolean {
        val seed = start.seed
        if (loading || inRoom || recap.isActive || !SonarApp.blend.canPrepareTempo() || !SonarApp.buildPlaybackAllowed() ||
            decks.holdingRate || decks.blend.isActive || shared != null || SonarApp.blendParty.isActive ||
            PlaybackCommands.forwarder?.isActive == true || !tempoEligible(seed) || start.guide.seedRef != seed.ref) return false
        val same = start.prepared == null
        if (!refreshPlaylist() || (same && finishing != null)) return false
        if (same) {
            if (currentTrack?.ref != seed.ref || exo.currentMediaItem?.mediaId != seed.ref ||
                exo.playbackState != Player.STATE_READY || exo.playerError != null) return false
        } else if (!start.prepared.allowed(seed.ref, SonarApp.account.user?.id, OfflineFlag.isOn, SonarApp.censorYandex())) return false
        val row = origin ?: if (same) order.getOrNull(pos)?.let { origins.playlists[it] } else null
        if (row != null && !liveLibrary().allows(row, seed)) return false
        val seen = hashSetOf(seed.ref)
        val upcoming = start.tracks.filter { tempoEligible(it) && seen.add(it.ref) }
        if (upcoming.isEmpty()) return false
        val tempo = FixedTempo("tempo:" + java.util.UUID.randomUUID(), title, start.guide,
            SonarApp.waveMixOptions.revision(), accountKey(), start.refill)
        val sources = QueueOrigins(playlists = if (row == null) emptyMap() else mapOf(0 to row))
        val previous = if (same) null else ServiceRecapHost(this).capture()
        val previousTempo = scopedFixedTempo
        fixedTempo = tempo
        shuffle = false
        touched()
        if (!same) {
            // До READY основного дека действует откат. Предыдущую очередь не перезаписываем на диске.
            shared = PendingShared(checkNotNull(start.prepared), checkNotNull(previous), isWantingToPlay(), result,
                handoff = false, tempoStart = true, previousTempo = previousTempo)
            startQueue(listOf(seed) + upcoming, 0, tempo.scope, prepared = start.prepared, firstSuggestion = 1, sources = sources)
            return true
        }
        PlaybackCommands.personalQueueChosen()
        waveDriver.queueReplaced()
        decks.onLoadCurrent()
        tracks = listOf(currentTrack ?: seed) + upcoming
        origins = sources.copy(automatic = (1 until tracks.size).toSet())
        order = tracks.indices.toList()
        pos = 0
        context = tempo.scope
        rebuildQueueView()
        // Активный MediaItem, позиция, пользовательская скорость и счётчик прослушивания остаются на месте.
        resyncPreloaded()
        return true
    }

    private fun maybeRefillFixedTempo(tempo: FixedTempo) {
        val hub = SonarApp.blend
        val options = SonarApp.waveMixOptions.revision()
        if (tempo.options != options) {
            tempoRefillJob?.cancel()
            tempo.refill.changeOptions()
            tempo.options = options
        }
        val timeline = timelineEpoch.current
        val queue = queueLayoutEpoch.current
        val revision = PlaybackCommands.tempoQueueRevision()
        val generation = PlaybackCommands.accountGeneration
        fun stillCurrent() = scopedFixedTempo === tempo && tempo.owner == accountKey() &&
            !recap.isActive && shared == null && SonarApp.buildPlaybackAllowed() && hub.canPrepareTempo() &&
            PlaybackCommands.forwarder?.isActive != true && timelineEpoch.accepts(timeline) &&
            queueLayoutEpoch.accepts(queue) && revision == PlaybackCommands.tempoQueueRevision() &&
            generation == PlaybackCommands.accountGeneration && options == SonarApp.waveMixOptions.revision()
        if (!stillCurrent() || !isWantingToPlay() || repeat == RepeatMode.One || sleep.isEndOfTrack) return

        fun eligible(track: Track) = tempoEligible(track) && tracks.none { it.ref == track.ref }
        val left = order.size - pos - 1
        if (!decks.holdingRate && !decks.blend.isActive && decks.blend.phase != BlendPhase.PREROLLING) {
            val ready = tempo.refill.takeReady(left, ::eligible)
            if (ready.isNotEmpty()) {
                editQueue { it.appended(ready) }
                return
            }
        }

        val now = SystemClock::elapsedRealtime
        if (tempoRefillJob?.isActive == true || !tempo.refill.canSearch(left, now())) return
        val previous = order.lastOrNull()?.let { tracks[it].ref }?.let { FixedTempoSelection.of(hub.peek(it), it) }
        val picker = FixedTempoPicker(tempo.guide, previous, hub::peek, {
            prepareSharedAudio(it, SonarApp.account.user?.id).ref == it.ref
        }, hub::prepareTempo)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            tempo.refill.search(tempo.refill.missing(left), now, ::stillCurrent, ::eligible, picker) { track ->
                picker.prepare(track, ::stillCurrent)
            }
            if (!stillCurrent()) tempo.refill.discardReady()
        }
        tempoRefillJob = job
        job.start()
    }

    internal fun endFixedTempo() {
        val wasActive = scopedFixedTempo != null
        fixedTempo = null
        if (wasActive) publish()
    }

    /** Домашняя карточка относится к конкретной паузе, включая повтор одного ref. */
    internal fun resumeFromHome(shown: PlaybackState) {
        if (handoffBlocked || PlaybackCommands.forwarder?.isActive == true || exo.playbackState == Player.STATE_ENDED ||
            shown !== mutableState.value || isWantingToPlay() || !refreshPlaylist(allowFinish = false)) return
        if (timelineEpoch.current != shown.timelineEpoch || queueLayoutEpoch.current != shown.queueLayoutEpoch ||
            shown.pos != pos || shown.current?.ref != currentTrack?.ref || shown.accountGeneration != playbackOwner) return
        resume()
    }

    internal fun toggleIfCurrent(ref: String, epoch: Long) {
        // These are live service values, not the snapshot at UP. Check and toggle in the same main-loop task.
        timelineEpoch.runIfCurrent(epoch, ref, currentTrack?.ref) { userCommand(RoomCommand.Toggle, RoomControl.Cover) }
    }

    /** Внутренние pause/resume/seek плеера и аудиофокус сюда не попадают. */
    internal fun userCommand(command: RoomCommand, source: RoomControl) {
        if (inRoom) {
            SonarApp.rooms.transport(context.orEmpty().removePrefix(RoomContext.PREFIX), command, source)
            return
        }
        when (command) {
            RoomCommand.Toggle -> toggle()
            is RoomCommand.SetPlaying -> if (command.playing) resume() else pauseByUser()
            RoomCommand.Next -> next()
            RoomCommand.Previous -> previous()
            is RoomCommand.Seek -> seek(command.positionMs)
        }
    }

    internal fun toggle() {
        if (!refreshPlaylist()) return
        if (!SonarApp.buildPlaybackAllowed()) return
        if (isWantingToPlay()) cancelPendingPlayback()
        touched()
        if (currentTrack == null) return
        if (loading) {
            pendingLoad.wantsPlay = !pendingLoad.wantsPlay
            room.onPlayWanted(pendingLoad.wantsPlay, inRoom)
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
                // очередь, поднятая из снимка, открывается с сохранённой секунды
                loadCurrent(autoplay = true, newAttempt = Attempt.Plain, startMs = restoredPositionMs, resetRate = false, privacy = playPrivacy)
            }
            exo.playWhenReady -> exo.pause()
            else -> exo.play()
        }
    }

    /** Stop both decks and prevent an in-flight resolution from starting audio. No data/prefs removal. */
    private fun pauseForBuildAccess() {
        pendingLoad.wantsPlay = false
        decks.onLoadCurrent()
        exo.pause()
    }

    /** Внутренняя пауза машины перед подбором не отменяет его, явная кнопка человека — отменяет. */
    internal fun pauseByUser() {
        cancelPendingPlayback()
        pause()
    }

    private fun cancelPendingPlayback() {
        PlaybackCommands.pauseRequested()
        cancelPendingWave()
    }

    internal fun pause() {
        if (!refreshPlaylist(allowFinish = false)) return
        // флаг «из снимка» не снимаем: пауза (в том числе офлайн-чистка очереди, блокировка) — не действие человека, как на Windows и iPhone
        Actions.note(Action.PAUSE)
        if (loading) {
            pendingLoad.wantsPlay = false
            room.onPlayWanted(false, inRoom)
            publish()
            return
        }
        exo.pause()
    }

    // Комната (`ServiceRoom.kt`)

    /** Включить, если не играет. */
    internal fun resume() {
        Actions.note(Action.PLAY)
        if (!isWantingToPlay()) toggle()
    }

    internal fun livePositionMs(): Long? = if (loading || currentTrack == null) null else exo.currentPosition.coerceAtLeast(0)

    internal suspend fun prepareRoomBlend(snapshot: Room, track: Track, stale: () -> Boolean): RoomOverlap? {
        val plan = snapshot.blend ?: return null
        val ref = snapshot.queue.getOrNull(snapshot.pos)?.ref ?: return null
        val a = exo
        val owner = PlaybackCommands.roomGeneration
        // Решает метка загруженного MediaItem, даже если через резерв тот же ref открывается ещё раз.
        fun original(player: ExoPlayer): Boolean =
            (player.currentMediaItem?.localConfiguration?.tag as? AudioSignal)?.original == true
        fun usable() = owner == PlaybackCommands.roomGeneration && PlaybackCommands.handoffService() === this &&
            context == RoomContext.of(snapshot.id) && !loading && exo === a && currentTrack?.ref == ref &&
            a.currentMediaItem?.mediaId == ref && a.playerError == null && canPrepareNext() &&
            SonarApp.buildPlaybackAllowed() && !deckHost.blendDisabledRemotely &&
            ref !in SonarApp.removedTracks.refs.value && track.ref !in SonarApp.removedTracks.refs.value
        if (!usable() || stale() || !original(a) || currentTrack?.available != true || !track.available) return null
        while (a.playbackState == Player.STATE_BUFFERING) {
            if (!usable() || stale()) return null
            delay(50)
        }
        if (a.playbackState != Player.STATE_READY || a.duration <= 0 ||
            kotlin.math.abs(a.duration - plan.aEnd) > 100) return null
        return decks.prepareRoom(track, plan.bIn, stale, ::usable, canRun = {
            !room.pausedOutside && a.playWhenReady && a.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE &&
                (a.isPlaying || a.playbackState == Player.STATE_ENDED)
        }, beforePlay = { deck ->
            val player = (deck as BlendPlayerDeck).exo
            if (!original(player)) return@prepareRoom false
            fxByPlayer.getValue(player).applyEqualizer(soundFor(player, heardSound()))
            true
        }, promote = { deck, heard ->
            tracks = listOf(track)
            rebuildQueueView()
            onDecksPromoted(deck as BlendPlayerDeck, heard)
        })
    }

    /** Скорость комнаты (подтяжка к часам сервера); null — 1×. Свои скорость и тон в комнате не действуют (`RoomSound`). */
    internal fun setRoomRate(rate: Float?) {
        if (room.setRate(rate)) applySound()
    }

    /** Пауза по воле комнаты (лидер остановил, трек ещё не стартовал): это не «пауза не от комнаты». */
    internal fun pauseForRoom() {
        room.pauseForRoom {
            // Общая и личная пауза останавливают обе деки, не отзывая подготовленный план.
            if (inRoom) decks.onPause() else decks.onLoadCurrent()
            pendingLoad.wantsPlay = false
            exo.pause()
        }
        publish()
    }

    /** Пришло новое состояние комнаты — снова ведёт она. */
    internal fun releaseRoomHold() {
        room.release()
        publish()
    }

    /** Очистка останавливает обе деки, но оставляет контекст. Только выход возвращает личную очередь на паузе. */
    internal fun stopRoom(expectedContext: String, leaving: Boolean) {
        if (!inRoom || context != expectedContext) return
        room.end()
        val previous = if (leaving) room.takePersonal(accountKey(), PlaybackCommands.accountGeneration) else null
        clearActiveQueue(if (leaving) null else expectedContext)
        if (previous != null) restoreQueue(previous, personalTempo) else if (leaving) SonarApp.blendParty.end()
        if (leaving) personalTempo = null
        applySound()
    }

    internal fun next() {
        if (!refreshPlaylist()) return
        touched()
        Actions.note(Action.NEXT)
        // идёт сведение — «Следующий» сразу переводит на B
        if (decks.onNext()) return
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
    internal fun jumpToQueueRow(target: Int, epoch: Long) {
        if (!refreshPlaylist()) return
        if (!QueueRowSelection.accepts(target, epoch, queueLayoutEpoch.current, order.size)) return
        jumpTo(target)
    }

    internal fun jumpTo(target: Int) {
        val epoch = queueLayoutEpoch.current
        if (!refreshPlaylist() || !queueLayoutEpoch.accepts(epoch)) return
        touched()
        if (target !in order.indices || target == pos) return
        goTo(target)
    }

    internal fun previous() {
        if (!refreshPlaylist()) return
        // До открытия трека ExoPlayer ещё пуст или показывает прежний элемент. Берём секунду текущей строки.
        when (val action = PlaybackPlan.previous(snapshotPositionMs(), pos, order.size, repeat)) {
            PreviousAction.Restart -> {
                val ended = !loading && exo.playbackState == Player.STATE_ENDED
                seek(0)
                if (ended) exo.play()
            }
            is PreviousAction.GoTo -> {
                touched()
                endListening(manualSkip = true)
                beginUserLoad()
                pos = action.pos
                loadCurrent(autoplay = true, newAttempt = Attempt.Plain, startMs = 0)
            }
        }
    }

    private var lyricsLoop: LyricsLoop? = null
    private var lyricsMessage: androidx.media3.exoplayer.PlayerMessage? = null
    internal val hasLyricsLoop: Boolean get() = lyricsLoop != null

    private fun replaceTimeline() {
        offlineGuard.cancelFade()
        stopEqComparison()
        clearLyricsLoop()
        tempoRefillJob?.cancel()
        scopedFixedTempo?.refill?.discardReady()
        timelineEpoch.replace()
    }

    private fun clearLyricsLoop() {
        lyricsLoop = null
        lyricsMessage?.cancel()
        lyricsMessage = null
    }

    private fun lyricsTarget(): LyricsTarget? {
        val track = currentTrack ?: return null
        if (finishing != null || loading || inRoom || recap.isActive || fromSnapshot || SonarApp.blendParty.isActive ||
            PlaybackCommands.forwarder?.isActive == true || playbackOwner != PlaybackCommands.accountGeneration ||
            playbackAccount != accountKey() || exo.currentMediaItem?.mediaId != track.ref ||
            exo.playbackState == Player.STATE_IDLE || !exo.isCurrentMediaItemSeekable) return null
        return LyricsTarget(track.ref, pos, context, playbackDurationMs(track), timelineEpoch.current, playbackOwner)
    }

    internal fun setLyricsLoop(loop: LyricsLoop, enabled: Boolean) {
        if (!enabled) {
            if (lyricsLoop !== loop) return
            clearLyricsLoop()
            resyncPreloaded()
            return
        }
        if (!refreshPlaylist() || hasLyricsLoop || !loop.validFor(lyricsTarget())) return
        lyricsLoop = loop
        decks.onLoadCurrent()
        resyncPreloaded()
        if (lyricsLoop !== loop) return
        // Сообщение идёт по временной шкале файла, в том числе при смене скорости и после перемотки.
        lyricsMessage = exo.createMessage { _, _ ->
            loop.rewind(lyricsLoop, lyricsTarget(), exo.playWhenReady, exo.currentPosition, exo::seekTo)
        }.setLooper(exo.applicationLooper).setPosition(loop.endMs).setDeleteAfterDelivery(false).send()
        exo.seekTo(loop.startMs)
    }

    internal fun blendMoment(shown: PlaybackState, plan: com.folzy.sonar.core.blend.BlendNext, preview: Boolean) {
        if (handoffBlocked || loading || finishing != null || inRoom || recap.isActive || shared != null ||
            !isWantingToPlay() || !shown.isPlaying || !exo.isPlaying || lyricsLoop != null || PlaybackCommands.forwarder?.isActive == true ||
            shown.accountGeneration != playbackOwner || playbackOwner != PlaybackCommands.accountGeneration ||
            !timelineEpoch.accepts(shown.timelineEpoch) || !queueLayoutEpoch.accepts(shown.queueLayoutEpoch) ||
            shown.pos != pos || shown.context != context || shown.current?.ref != currentTrack?.ref ||
            !refreshPlaylist(allowFinish = false)) return
        // Refresh can invalidate a queue; validate the same visible occurrence again.
        if (!exo.isPlaying || !queueLayoutEpoch.accepts(shown.queueLayoutEpoch) || !timelineEpoch.accepts(shown.timelineEpoch) ||
            shown.pos != pos || shown.current?.ref != currentTrack?.ref || shown.context != context) return
        val duration = currentTrack?.let(::playbackDurationMs) ?: return
        if (duration != shown.durationMs || duration <= 0L) return
        if (!preview) decks.another(plan)
        else decks.preview(plan, duration) { seek(it) }
    }

    internal fun seekTimeline(
        positionMs: Long, ref: String, queuePosition: Int, context: String?, durationMs: Long, epoch: Long,
    ) {
        // Read live service state rather than a previously published UI snapshot.
        val track = currentTrack
        if (!timelineEpoch.accepts(epoch) || loading || track?.ref != ref || pos != queuePosition ||
            this.context != context || durationMs <= 0L || playbackDurationMs(track) != durationMs
        ) return
        userCommand(RoomCommand.Seek(positionMs.coerceIn(0L, durationMs)), RoomControl.Player)
    }

    internal fun seek(positionMs: Long) {
        if (!refreshPlaylist() || finishing != null) return
        lyricsLoop?.let { if (positionMs !in it.startMs until it.endMs) setLyricsLoop(it, false) }
        touched()
        if (currentTrack == null) return
        if (loading) {
            // Следующий элемент еще не установлен: не перематываем старый дек.
            pendingLoad.seek(positionMs)
            lyricsSeekRevision++
            publish()
        } else if (exo.mediaItemCount == 0 || exo.playbackState == Player.STATE_IDLE) {
            // поднятая из снимка очередь ещё не открыта: двигаем секунду, с которой откроется
            restoredPositionMs = positionMs.coerceAtLeast(0)
            lyricsSeekRevision++
            publish()
        } else {
            // перемотка и так сбрасывает цепочку звука: незаконченный возврат скорости — сразу к цели
            finishRateReturn()
            exo.seekTo(positionMs.coerceAtLeast(0))
        }
        snapshots.flush()
    }

    internal fun setRepeat(mode: RepeatMode) {
        if (!refreshPlaylist()) return
        touched()
        repeat = mode
        resyncPreloaded()
    }

    internal fun setShuffle(on: Boolean) {
        if (!refreshPlaylist()) return
        touched()
        if (on == shuffle) return
        val previousId = nextPlaylistId()
        shuffle = on
        if (origins.pinned.isNotEmpty()) origins = origins.copy(pinned = origins.pinned.intersect(order.drop(pos + 1).toSet()))
        val (newOrder, newPos) = QueueModel(tracks, order, pos, origins).reorderPinned(on, keepWaveHead)
        order = newOrder
        pos = newPos
        if (queueLibrary?.limited == true && previousId != nextPlaylistId()) decks.onLoadCurrent()
        rebuildQueueView()
        resyncPreloaded()
    }

    // Правка очереди

    /** «Следующим» / «В очередь». В пустую очередь трек становится текущим и играет. */
    internal fun enqueue(track: Track, next: Boolean, source: PlaylistOrigin? = null) {
        if (source != null && !liveLibrary().allows(source, track)) return
        if (SonarApp.blendParty.isActive) return addManualToParty(listOf(track), next, source)
        appendQueueEdit {
            if (next && keepWaveHead && it.current != null) it.planned(track, QueuePlacement.Next, true, source)
            else it.enqueue(track, next, source)
        }
    }

    internal fun planInsertion(shown: PlaybackState, track: Track, placement: QueuePlacement, source: PlaylistOrigin?): Boolean {
        if (!refreshPlaylist() || inRoom || recap.isActive || SonarApp.blendParty.isActive ||
            shown.accountGeneration != playbackOwner || playbackOwner != PlaybackCommands.accountGeneration ||
            shown.timelineEpoch != state.value.timelineEpoch || shown.current?.ref != currentTrack?.ref ||
            !track.available || SonarApp.removedTracks.isMarked(track.ref) ||
            OfflineFlag.isOn && !AppLocalSources.isLocal(track.ref) ||
            source != null && !liveLibrary().allows(source, track)) return false
        // Порция Mix могла дописаться между открытием меню и выбором. Берём свежую границу и сохраняем её хвост.
        val before = QueueModel(tracks, order, pos, origins)
        val next = before.planned(track, placement, keepWaveHead, source)
        if (next === before) return false
        touched()
        installQueue(next, null)
        return true
    }

    internal fun appendTracks(tracks: List<Track>) {
        if (SonarApp.blendParty.isActive) return addManualToParty(tracks, next = false)
        if (tracks.isNotEmpty()) appendQueueEdit { it.append(tracks) }
    }

    /** При принятом B новая команда меняет только продолжение после стыка. */
    internal val keepWaveHead get() = keepPartyHead || decks.probingNext

    private val keepPartyHead: Boolean get() {
        if (!decks.blend.isActive && decks.blend.phase != BlendPhase.PREROLLING) return false
        val pair = decks.blend.next ?: return false
        val head = order.getOrNull(pos + 1) ?: return false
        return pair.from == currentTrack?.ref && pair.to == tracks[head].ref
    }

    private fun addManualToParty(tracks: List<Track>, next: Boolean, source: PlaylistOrigin? = null) {
        val party = SonarApp.blendParty
        val allowed = tracks.filter(party::allowed)
        if (allowed.isEmpty() || inRoom) return
        val queued = party.queued
        appendQueueEdit { it.partyManual(allowed, next, queued, keepPartyHead, source) }
        if (queued != null && allowed.any { it.ref == queued }) party.picked(queued)
    }

    internal fun partyNext(track: Track, replacing: String?): Boolean {
        val party = SonarApp.blendParty
        val shown = state.value
        if (inRoom || playbackOwner != PlaybackCommands.accountGeneration || !party.isActive ||
            shown.queueLayoutEpoch != queueLayoutEpoch.current || shown.pos != pos ||
            !party.allowed(track) || context != party.title.value) return false
        var committed = false
        editQueue { before ->
            before.partyNext(track, replacing).also { committed = it !== before }
        }
        return committed
    }

    private fun appendQueueEdit(edit: (QueueModel<Track>) -> QueueModel<Track>) {
        if (inRoom) return SonarApp.rooms.explainQueue()
        touched()
        val wasEmpty = order.isEmpty()
        editQueue(edit)
        if (!wasEmpty) return
        waveDriver.queueReplaced()
        context = null
        room.release()
        beginUserLoad()
        loadCurrent(autoplay = true, newAttempt = Attempt.Plain, startMs = 0)
    }

    /** «Нет» / «Никогда»: убрать из «Далее» треки этих артистов, поставленные волной; играет такой — дальше (`QueueDrop`). */
    internal fun dropArtists(keys: Set<String>) {
        if (!inRoom && !recap.isActive && origins.similar.isNotEmpty()) {
            editQueue { SimilarAutoplay.dropArtists(it, keys, keepWaveHead) }
            return
        }
        val hit = { track: Track -> QueueDrop.hit(track, keys, WaveStore.state.value.active && !recap.isActive) }
        touched()
        editQueue { it.droppingUpcoming(hit) }
        val playing = order.getOrNull(pos)
        if (playing != null && playing !in origins.manual && playing !in origins.pinned) currentTrack?.takeIf(hit)?.let { next() }
        if (!inRoom) waveDriver.topUpIfNeeded()
    }

    /**
     * Таймер сна: [option] — включить (идущий заменяется), null — выключить. «Конец трека» убирает подгруженный следующий
     * (иначе ExoPlayer перешёл бы на него сам), снятие — подгружает заново.
     */
    internal fun setSleep(option: SleepOption?) {
        val wasEndOfTrack = sleep.isEndOfTrack
        sleep.set(option)
        if (sleep.isEndOfTrack) decks.onSleepEndOfTrack()
        if (wasEndOfTrack != sleep.isEndOfTrack) resyncPreloaded()
    }

    internal fun beginRecap(track: Track, title: String) = recap.begin(track, title)

    internal fun setRecapGain(gain: Float) = recap.setGain(gain)

    internal fun endRecap() = recap.end()

    private var queueUndo: QueueBatchResult<Track>? = null

    private fun acceptsEdit(epoch: Long, owner: Long): Boolean =
        refreshPlaylist() && !inRoom && !recap.isActive && owner == playbackOwner && owner == PlaybackCommands.accountGeneration &&
            PlaybackCommands.forwarder?.isActive != true && queueLayoutEpoch.accepts(epoch)

    internal fun pinUpcoming(batch: QueueBatch, on: Boolean, current: Int) {
        if (!acceptsEdit(batch.epoch, batch.owner) || current != pos || SonarApp.blendParty.isActive) return
        val before = QueueModel(tracks, order, pos, origins)
        val pinned = before.pin(batch.positions, on, keepWaveHead)
        if (pinned == before) return
        touched()
        installQueue(pinned, null)
        snapshots.flush()
    }

    internal fun editUpcoming(batch: QueueBatch) {
        if (!acceptsEdit(batch.epoch, batch.owner)) return
        val before = QueueModel(tracks, order, pos, origins)
        val result = batch.apply(before, keepPartyHead) ?: return
        touched()
        val party = SonarApp.blendParty
        val next = when {
            result.deleted.isNotEmpty() -> {
                result.deleted.forEach { party.removed(tracks[it].ref) }
                result.after
            }
            party.isActive -> {
                result.moved.forEach { party.picked(tracks[it].ref) }
                result.after.copy(origins = origins.copy(manual = origins.manual + result.moved))
            }
            else -> result.after
        }
        installQueue(next, result)
    }

    internal fun undoUpcoming(epoch: Long, owner: Long) {
        if (!acceptsEdit(epoch, owner)) return
        val missing = SonarApp.removedTracks.refs.value
        val restored = queueUndo?.undo(QueueModel(tracks, order, pos, origins), keepPartyHead) {
            it.available && it.ref !in missing && (!OfflineFlag.isOn || AppLocalSources.isLocal(it.ref))
        } ?: return
        touched()
        installQueue(restored, null)
    }

    internal fun removeUpcoming(row: UpcomingRowTarget) {
        if (!refreshPlaylist()) return
        if (inRoom) return
        val offset = row.offset(pos, queueLayoutEpoch.current, order.size) ?: return
        if (offset == 0 && keepPartyHead) return
        val ref = tracks[order[pos + 1 + offset]].ref
        touched()
        editQueue { it.removeUpcoming(offset) }
        SonarApp.blendParty.removed(ref)
    }

    internal fun moveUpcoming(row: UpcomingRowTarget, toEnd: Boolean) {
        if (!refreshPlaylist()) return
        if (inRoom) return
        val offset = row.offset(pos, queueLayoutEpoch.current, order.size) ?: return
        val keep = keepPartyHead
        if (offset == 0 && keep) return
        val index = order[pos + 1 + offset]
        touched()
        val party = SonarApp.blendParty
        editQueue {
            val moved = it.moveUpcoming(offset, toEnd, keep)
            if (!party.isActive) moved else {
                party.picked(tracks[index].ref)
                moved.copy(origins = moved.origins.copy(manual = moved.origins.manual + index))
            }
        }
    }

    /**
     * Применить правку к очереди. Текущий трек не трогается; если поменялся тот, что играет следом (или повтор одного
     * трека стал не тем), подгруженный в ExoPlayer выкидывается и берётся заново.
     */
    internal fun editQueue(edit: (QueueModel<Track>) -> QueueModel<Track>) {
        val before = QueueModel(tracks, order, pos, origins)
        val after = edit(before)
        if (after == before) return
        installQueue(after, null)
    }

    private fun installQueue(after: QueueModel<Track>, undo: QueueBatchResult<Track>?) {
        val previousId = nextPlaylistId()
        val plannedBefore = preloadTargetRef()
        tracks = after.items
        origins = after.origins
        order = after.order
        pos = after.pos
        rebuildQueueView()
        queueUndo = undo
        if (!refreshPlaylist()) return
        val differentRow = previousId != nextPlaylistId()
        if (differentRow && queueLibrary?.limited == true) decks.onLoadCurrent()
        val plannedAfter = preloadTargetRef()
        val loaded = if (loading || exo.mediaItemCount < 2) null else exo.getMediaItemAt(1).mediaId
        val stale = (differentRow && queueLibrary?.limited == true) || PreloadSync.isStale(plannedBefore, plannedAfter, loaded) || exo.repeatMode != exoRepeatMode()
        decks.onQueueChanged()
        if (stale) resyncPreloaded() else publish()
        waveCache.refresh()
    }

    /** Ref трека, который плеер играет следом сам; null — следом ничего или тот же трек. Номер в списке не годится: после удаления следующего он тот же. */
    private fun preloadTargetRef(): String? =
        PlaybackPlan.preloadPos(pos, order.size, repeat)?.let { order.getOrNull(it) }?.let { tracks.getOrNull(it)?.ref }

    // Очередь

    private fun nextPlaylistId(): String? = PlaybackPlan.preloadPos(pos, order.size, repeat)
        ?.let(order::getOrNull)?.let { origins.playlists[it]?.queueId }

    private fun liveLibrary() = QueueLibrary(SonarApp.playlists, OfflineFlag.isOn, SonarApp.offline::isAvailable)

    /** Перед таймером Blend ничего не перестраиваем под его стеком. Устаревший B не получит play. */
    internal fun canPrepareNext(): Boolean = !mustStopOffline() && !checkingPlaylist && finishing == null &&
        (origins.playlists.isEmpty() || (checkedOrigins === origins && queueLibrary?.current() == true))

    /** false — запрошенное вхождение уже исчезло. Нельзя переносить команду на соседнюю строку. */
    private fun refreshPlaylist(allowFinish: Boolean = true, autoTransition: Boolean = false): Boolean {
        if (checkingPlaylist) return false
        if (origins.playlists.isEmpty() && origins.tail == null) {
            checkedOrigins = null
            queueLibrary = null
            finishing = null
            return true
        }
        val currentId = order.getOrNull(pos)?.let { origins.playlists[it]?.queueId }
        if (checkedOrigins === origins && queueLibrary?.current() == true &&
            (finishing == null || (allowFinish && finishing == currentId && exo.isPlaying))
        ) return true
        val audible = allowFinish && !loading && !fromSnapshot && exo.isPlaying && exo.currentMediaItemIndex == 0 &&
            exo.currentMediaItem?.mediaId == currentTrack?.ref
        val before = QueueModel(tracks, order, pos, origins)
        val library = liveLibrary()
        val result = before.checked(library, currentId.takeIf { audible }, shuffle)
        val changed = result.queue !== before || finishing != result.finishing
        queueLibrary = library
        checkedOrigins = result.queue.origins
        if (!changed) return true

        checkingPlaylist = true
        try {
            val previousNext = nextPlaylistId()
            val lostCurrent = result.currentRemoved
            finishing = result.finishing
            if (result.queue.order.isEmpty()) {
                clearActiveQueue(null)
                return false
            }
            if (lostCurrent) endListening(manualSkip = true, toWave = false)
            tracks = result.queue.items
            order = result.queue.order
            origins = result.queue.origins
            pos = result.queue.pos
            rebuildQueueView()
            // Аннулируем даже совпадающий ref. У подготовленной деки мог смениться item_id.
            invalidatePreload()
            preloadFailedFor = null
            decks.onLoadCurrent()
            if (finishing != null) clearLyricsLoop()
            if (lostCurrent || (autoTransition && previousNext != nextPlaylistId())) {
                replaceTimeline()
                loadGen++
                resolveJob?.cancel()
                pendingLoad.clear()
                restoredPositionMs = 0
                loading = true
                exo.playWhenReady = false
                exo.stop()
                exo.clearMediaItems()
                loading = false
                loadLock.release()
                beginUserLoad()
                publish()
                return false
            }
            if (!loading && !autoTransition && exo.mediaItemCount > 1) exo.removeMediaItems(1, exo.mediaItemCount)
            exo.repeatMode = exoRepeatMode()
            publish()
            return true
        } finally {
            checkingPlaylist = false
        }
    }

    internal val currentTrack: Track? get() = order.getOrNull(pos)?.let { tracks.getOrNull(it) }

    /** Пользователь сам запустил трек: прежние сбои и их текст не в счёт. */
    internal fun beginUserLoad() {
        failures = 0
        failure = null
    }

    internal fun rebuildQueueView() {
        queueView = order.mapNotNull { tracks.getOrNull(it) }
        visibleOrigins = origins.inOrder(order)
        queueUndo = null
        tempoRefillJob?.cancel()
        scopedFixedTempo?.refill?.discardReady()
        queueLayoutEpoch.replace()
    }

    internal fun isWantingToPlay(): Boolean =
        if (loading) pendingLoad.wantsPlay else exo.playWhenReady && exo.playbackState != Player.STATE_IDLE && exo.playbackState != Player.STATE_ENDED

    /** Разрешить поток текущего трека и поставить его в ExoPlayer одним элементом. */
    internal fun loadCurrent(
        autoplay: Boolean,
        newAttempt: Attempt,
        startMs: Long,
        resetRate: Boolean = !newAttempt.fresh,
        prepared: SharedAudio? = null,
        privacy: Long? = privateListening.mark(),
        afterCancel: Boolean = false,
    ) {
        if (!refreshPlaylist(allowFinish = false)) return
        waveCache.skipTarget(newAttempt.fresh)?.let { pos = it }
        val track = currentTrack ?: return
        if (newAttempt == Attempt.Plain) playPrivacy = privacy
        restoredPositionMs = 0
        replaceTimeline()
        loadGen += 1
        val gen = loadGen
        resolveJob?.cancel()
        invalidatePreload()
        // новый трек обычным путём: сведение и второй дек — в покой (`blend.abort()` на iPhone)
        decks.onLoadCurrent()
        // незаконченный возврат скорости после сведения — к цели сейчас, пока дек грузится (повтор того же трека его не сбрасывает)
        finishRateReturn()
        if (newAttempt == Attempt.Plain) preloadFailedFor = null
        attempt = newAttempt
        // новый трек — скорость 1×; повтор со свежей ссылкой того же трека (`fresh`) не трогает, как `load(fresh:)` на iPhone
        if (resetRate) resetTrackRate()
        loading = true
        pendingLoad.begin(autoplay, startMs)
        // звук — стоп сразу; старый элемент снимаем, когда есть ссылка на новый. Свой wake lock ExoPlayer на паузе
        // отпускает — держим свой, пока идёт запрос
        loadLock.acquire()
        exo.playWhenReady = false
        // «до конца трека» опустил громкость к концу прошлого — новый трек не должен стартовать тихим
        sleep.restoreOnTrackChange()
        publish()
        val resolver = localFirst(resolve, AppLocalSources)
        val offlineAtStart = OfflineFlag.isOn
        val pin = SonarApp.library.source(track.ref)
        val editionCensor = SonarApp.censorYandex().takeIf { track.ref.startsWith("ym:") }
        resolvingPin = pin
        val owner = SonarApp.account.ownerGeneration.value
        resolveJob = scope.launch {
            fun accept(source: StreamSource?): Boolean {
                val active = gen == loadGen && isActive
                if (active && owner != SonarApp.account.ownerGeneration.value) {
                    stopAtCurrent()
                    return false
                }
                val offline = OfflineFlag.isOn
                val action = PlaybackSourcePlan.afterWait(
                    active = active,
                    changed = active && prepared == null && (
                        (personalQueueAvailable && pin != SonarApp.library.source(track.ref)) ||
                        (editionCensor != null && editionCensor != SonarApp.censorYandex())
                    ),
                    offlineAtStart = offlineAtStart, offline = offline, fromDisk = source?.url?.startsWith("file:") == true,
                    available = active && offline && !offlineAtStart && prepared == null && AppLocalSources.isLocal(track.ref),
                )
                when (action) {
                    ResolvedAction.Apply -> return true
                    ResolvedAction.Reload -> reloadSource()
                    ResolvedAction.Pause -> stopAtCurrent()
                    ResolvedAction.Ignore -> Unit
                }
                return false
            }
            val operation = Actions.note(Action.LOAD)
            val resolved = try {
                val source = if (prepared == null) resolver(track, newAttempt.fresh, newAttempt.safe, newAttempt.broken)
                    else if (prepared.allowed(track.ref, SonarApp.account.user?.id, OfflineFlag.isOn, SonarApp.censorYandex())) prepared.source
                    else {
                        if (gen == loadGen) shared?.let { finishShared(it.result, false) } ?: stopAtCurrent()
                        return@launch
                    }
                if (!accept(source)) return@launch
                source.also {
                    Actions.note(Action.READY, if (it is StreamSource.Hls) Action.HLS else Action.FILE, operation)
                }
            } catch (cancelled: CancellationException) {
                Actions.note(Action.CANCEL, op = operation)
                when (PlaybackSourcePlan.afterCancel(active = gen == loadGen && isActive, repeated = afterCancel)) {
                    ResolvedAction.Reload -> reloadSource(afterCancel = true)
                    ResolvedAction.Pause -> stopAtCurrent()
                    else -> throw cancelled
                }
                return@launch
            } catch (e: Exception) {
                if (!accept(null)) return@launch
                Actions.note(Action.ERROR, op = operation)
                Log.w(TAG, "поток ${track.ref} не получен", e)
                // зеркало iOS `PlaybackEngine.failed`: 404 SoundCloud — трек удалён, строку подпишет ✕
                SonarApp.removedTracks.onStreamFailed(track.ref, e)
                if (gen == loadGen) failCurrent(e)
                return@launch
            }
            // обложка — с диска, на IO; поколение сверяем уже после неё (за это время могли открыть другой трек)
            val cover = AppLocalSources.coverOffMain(track)
            // со сведением SoundCloud играет склеенный файл, если он уже есть (звук идёт через фильтры и эхо перехода)
            val source = if (prepared != null && (shared?.handoff == true || scopedFixedTempo != null)) resolved
                else deckHost.withStitch(track, resolved, newAttempt.fresh)
            if (!accept(source) || !refreshPlaylist(allowFinish = false)) return@launch
            SonarApp.removedTracks.onStreamResolved(track.ref)
            if (prepared != null && !prepared.allowed(track.ref, SonarApp.account.user?.id, OfflineFlag.isOn, SonarApp.censorYandex())) {
                shared?.let { finishShared(it.result, false) } ?: stopAtCurrent()
                return@launch
            }
            val item = mediaWithSignal(track, source, cover, newAttempt.safe)
            val gate = shared?.takeIf { it.audio === prepared }?.decoder
            exo.setMediaItem(if (gate == null) item else item.buildUpon().setTag(gate.tag).build(), loadStartMs)
            exo.repeatMode = exoRepeatMode()
            exo.prepare()
            if (gen != loadGen || !refreshPlaylist(allowFinish = false)) return@launch
            applySound()
            exo.playWhenReady = pendingLoad.wantsPlay && SonarApp.buildPlaybackAllowed()
            loading = false
            // дальше звук держит сам ExoPlayer (`WAKE_MODE_NETWORK`)
            loadLock.release()
            publish()
            waveCache.refresh()
        }
    }

    /**
     * Трек не открылся: пропустить на следующий; если все подряд не играют — остановиться. Пропала связь — остаёмся на
     * нём с той же секунды ([positionMs]): следующие без сети тоже не откроются.
     */
    private fun failCurrent(cause: Throwable, positionMs: Long = snapshotPositionMs()) {
        if (!refreshPlaylist(allowFinish = false)) return
        shared?.let { finishShared(it.result, false); return }
        failures += 1
        discardFailedListening()
        val track = currentTrack
        // текст бережём до следующего заигравшего трека: при пропуске его покажет приложение, как тост iPhone
        failure = track?.let { TrackFailure(it.title, Service.fromRef(it.ref), cause) }
        if (FallbackGate.keepsCurrent(cause)) {
            failures = 0
            stopAtCurrent(positionMs)
            return
        }
        val skipTo = PlaybackPlan.skipAfterFailure(pos, order.size, repeat, failures)
        if (skipTo == null) {
            stopAtCurrent()
            return
        }
        val autoplay = pendingLoad.playAfterFailure(loading, exo.playWhenReady)
        pos = skipTo
        loadCurrent(autoplay = autoplay, newAttempt = Attempt.Plain, startMs = 0)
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

    internal val offlineTimeline: Long get() = timelineEpoch.current

    /** Выбор из меню применяется и на паузе. Наблюдатель источников и меню могут сообщить
     * об одной правке подряд, поэтому уже начатую загрузку этого сервиса не отменяем. */
    internal fun sourceChanged(ref: String) {
        if (!personalQueueAvailable || fromSnapshot || OfflineFlag.isOn || currentTrack?.ref != ref ||
            decks.blend.isActive || decks.blend.phase == BlendPhase.PREROLLING || SonarApp.blendParty.isActive ||
            loading && resolvingPin == SonarApp.library.source(ref)) return
        reloadSource()
    }

    private fun reloadSource(afterCancel: Boolean = false) {
        loadCurrent(
            isWantingToPlay(), Attempt.Plain, snapshotPositionMs(), resetRate = false, privacy = playPrivacy,
            afterCancel = afterCancel,
        )
    }

    private fun invalidatePreparedSource() {
        if (!decks.blend.isActive && decks.blend.phase != BlendPhase.PREROLLING) decks.dropPrepared()
        resyncPreloaded()
    }

    /** Есть местный файл, но старый URL ещё загружается или уже был передан декодеру. */
    internal fun preferOfflineFile() {
        val remote = exo.currentMediaItem?.localConfiguration?.uri?.scheme in setOf("http", "https")
        if (personalQueueAvailable && !fromSnapshot && (loading || remote)) {
            reloadSource()
        } else if (personalQueueAvailable) {
            invalidatePreparedSource()
        } else resyncPreloaded()
    }

    internal fun mustStopOffline(): Boolean =
        OfflineFlag.isOn && currentTrack?.let { !AppLocalSources.isLocal(it.ref) } == true

    internal fun hideOfflinePreload() {
        invalidatePreload()
        clearLyricsLoop()
        decks.onLoadCurrent()
        exo.repeatMode = Player.REPEAT_MODE_OFF
        if (exo.mediaItemCount > 1) exo.removeMediaItems(1, exo.mediaItemCount)
    }

    internal fun stopOfflineSource() {
        offlineGuard.cancelFade()
        hideOfflinePreload()
        stopAtCurrent()
    }

    /** Сохранить позицию, чтобы при следующем Play открыть текущую строку заново. */
    private fun stopAtCurrent(positionMs: Long = snapshotPositionMs()) {
        shared?.let { finishShared(it.result, false); return }
        loadGen += 1
        resolveJob?.cancel()
        restoredPositionMs = positionMs
        loading = false
        pendingLoad.clear()
        exo.stop()
        exo.clearMediaItems()
        loadLock.release()
        publish()
    }

    /** «Вперёд» на уже подгруженный трек: убрать текущий из ExoPlayer — он сам перейдёт на следующий, без паузы на сеть. */
    private fun advanceToPreloaded(target: Int) {
        // Удаление первого элемента меняет список вручную. Здесь нет автоматического перехода, который сменит эпоху.
        replaceTimeline()
        pos = target
        attempt = Attempt.Plain
        preloadFailedFor = null
        resetTrackRate()
        invalidatePreload()
        exo.removeMediaItem(0)
        if (scopedFixedTempo != null) applySound()
        exo.play()
        maybePreload()
        publish()
        waveCache.refresh()
    }

    // таймер «до конца трека» важнее повтора одного трека: круг не начинаем, трек доигрывает и встаёт
    private fun exoRepeatMode(): Int =
        if (finishing == null && !hasLyricsLoop && !sleep.isEndOfTrack && PlaybackPlan.loopsCurrent(pos, order.size, repeat)) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF

    // Подгрузка следующего

    private fun invalidatePreload() {
        preloadGen += 1
        preloadJob?.cancel()
    }

    /** Повтор / перемешивание поменяли то, что играет следом: выкинуть подгруженный и взять заново. */
    internal fun resyncPreloaded() {
        decks.onQueueChanged()
        invalidatePreload()
        preloadFailedFor = null
        if (!loading && exo.mediaItemCount > 1) exo.removeMediaItems(1, exo.mediaItemCount)
        exo.repeatMode = exoRepeatMode()
        maybePreload()
        publish()
        waveCache.refresh()
    }

    private fun similarEnabled() = LocalSettings[SimilarAutoplay.KEY] as? Boolean
        ?: audioPrefs.getBoolean(SimilarAutoplay.KEY, true)

    private fun refreshSimilar() {
        if (!similarEnabled()) {
            similar.cancel()
            if (origins.similar.isNotEmpty() && !inRoom && !recap.isActive) {
                editQueue { SimilarAutoplay.trim(it, keepWaveHead) }
            }
            return
        }
        if (order.size - pos - 1 !in 0..2 || order.isEmpty()) return
        val revision = queueLayoutEpoch.current
        val owner = playbackOwner
        fun valid() = queueLayoutEpoch.accepts(revision) && owner == playbackOwner &&
            !loading && !fromSnapshot && exo.isPlaying && !sleep.isEndOfTrack && !hasLyricsLoop && !keepWaveHead &&
            !decks.holdingRate && order.size - pos - 1 in 0..2 &&
            PlaybackCommands.forwarder?.isActive != true && SonarApp.buildPlaybackAllowed() &&
            canPrepareNext() && similarEnabled() && SimilarAutoplay.allowed(
                repeat, OfflineFlag.isOn, personalQueueAvailable, waveState.value.active || waveState.value.loading,
                scopedFixedTempo != null || SonarApp.blendParty.isActive || origins.setRows.isNotEmpty() ||
                    !origins.similar.containsAll(origins.automatic),
                origins.hasRestrictedSource(queueLibrary),
            )
        val remaining = playbackDurationMs(currentTrack) - exo.currentPosition
        similar.request(QueueModel(tracks, order, pos, origins), revision, SystemClock.elapsedRealtime(), remaining, ::valid) { fresh ->
            val deleted = queueUndo?.deletedItems()?.mapTo(hashSetOf()) { it.ref }.orEmpty()
            val add = fresh.filterNot { it.ref in deleted }
            if (add.isNotEmpty()) {
                val undo = queueUndo?.withTail { SimilarAutoplay.append(it, add) }
                installQueue(SimilarAutoplay.append(QueueModel(tracks, order, pos, origins), add), undo)
                snapshots.flush()
            }
        }
    }

    private fun refreshGapless() {
        val enabled = LocalSettings[GaplessPlayback.KEY] as? Boolean ?: audioPrefs.getBoolean(GaplessPlayback.KEY, true)
        if (gapless == enabled) return
        gapless = enabled
        if (enabled) {
            if (currentTrack != null) maybePreload()
        } else {
            // Здесь только второй MediaItem основного плеера. Дек B и подготовленный переход не трогаем.
            invalidatePreload()
            preloadFailedFor = null
            if (!loading && GaplessPlayback.canDrop(exo.currentMediaItemIndex, exo.mediaItemCount)) {
                exo.removeMediaItems(1, exo.mediaItemCount)
            }
        }
    }

    /** Пора подгружать следующий (`PlaybackPlan.shouldPreload`): зовётся из тикера и когда трек сменился или заиграл. */
    private fun maybePreload() {
        if (mustStopOffline()) return
        if (!refreshPlaylist() || finishing != null) return
        if (hasLyricsLoop || shared?.handoff == true) return
        refreshSimilar()
        // в комнате очередь общая: Волна и «похожие» к ней не дописываются
        if (!recap.isActive && !inRoom) {
            val tempo = scopedFixedTempo
            if (tempo != null) maybeRefillFixedTempo(tempo) else waveDriver.topUpIfNeeded()
        }
        // «до конца трека»: следующий не подгружаем — после этого трека плеер должен остановиться
        if (loading || exo.mediaItemCount != 1 || sleep.isEndOfTrack) return
        // с кроссфейдом или сведением следующий ждёт во втором деке (`ServiceDecks`), а не в плейлисте этого плеера
        if (!GaplessPlayback.preload(gapless, decks.overlapActive)) return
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
            if (!gapless || !canPrepareNext() || gen != preloadGen || loading || exo.mediaItemCount != 1 ||
                OfflineFlag.isOn && !source.url.startsWith("file:")) return@launch
            exo.addMediaItem(mediaWithSignal(track, source, cover))
        }
    }

    // События ExoPlayer

    private fun consumeSharedDecoder(ready: Boolean): Boolean {
        val pending = shared ?: return false
        return pending.decoder.consume(exo.currentMediaItem?.localConfiguration?.tag, ready) { ok ->
            finishShared(pending.result, ok)
        }
    }

    private inner class PlayerEvents : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (loading || mediaItem != exo.currentMediaItem) return
            // доиграл сам (в том числе круг повтора одного трека) — не пропуск
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) {
                if (mustStopOffline()) return stopOfflineSource()
                if (!refreshPlaylist(allowFinish = false, autoTransition = true)) return
                replaceTimeline()
                endListening(manualSkip = false)
                playPrivacy = privateListening.mark()
            }
            if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) return
            val target = QueueMath.nextPos(pos, order.size, repeat, manual = false) ?: return
            if (target == pos) return
            pos = target
            attempt = Attempt.Plain
            preloadFailedFor = null
            resetTrackRate()
            invalidatePreload()
            val expected = currentTrack?.ref
            if (mediaItem?.mediaId != expected) {
                // ExoPlayer ушёл не туда, куда мы думали — берём трек по нашей очереди заново
                loadCurrent(autoplay = exo.playWhenReady, newAttempt = Attempt.Plain, startMs = 0)
                return
            }
            if (exo.currentMediaItemIndex > 0) exo.removeMediaItems(0, exo.currentMediaItemIndex)
            if (scopedFixedTempo != null) applySound()
            maybePreload()
            waveCache.refresh()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState != exo.playbackState) return
            if (shared != null && (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED)) {
                if (consumeSharedDecoder(playbackState == Player.STATE_READY)) return
            }
            if (loading) return
            when (playbackState) {
                Player.STATE_READY -> {
                    failures = 0
                    failure = null
                    maybePreload()
                }
                Player.STATE_ENDED -> {
                    if (mustStopOffline()) return stopOfflineSource()
                    // Перемотка в конец на паузе или запоздалый конец A не запускают B.
                    if (!refreshPlaylist(allowFinish = false) || !exo.playWhenReady) return
                    // У последней строки ENDED может обогнать доставку сообщения с границы.
                    lyricsLoop?.let {
                        if (it.rewind(lyricsLoop, lyricsTarget(), true, playbackDurationMs(currentTrack), exo::seekTo)) return
                    }
                    // A доиграл посреди сведения — сразу на B
                    if (decks.onItemEnded()) return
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
            if (consumeSharedDecoder(false) || loading || !refreshPlaylist(allowFinish = false)) return
            Log.w(TAG, "ошибка воспроизведения ${currentTrack?.ref}", error)
            if (decks.onDeckError(decks.main)) return
            if (exo.mediaItemCount > 1) {
                // ExoPlayer мог споткнуться о подгруженный следующий — убираем его и проверяем, играет ли текущий
                preloadFailedFor = pos
                invalidatePreload()
                exo.removeMediaItems(1, exo.mediaItemCount)
                exo.prepare()
                return
            }
            discardFailedListening()
            // офлайн включили, пока трек грузился / играл из сети, и поток оборвался: не повторяем и не пропускаем (иначе трек
            // «проезжается» до конца затухания и стартует следующий) — встаём на нём, как при ошибке запроса в `loadCurrent`
            val ref = currentTrack?.ref
            if (ref != null && OfflineFailurePlan.pausesOnPlayerError(OfflineFlag.isOn, AppLocalSources.isLocal(ref))) {
                stopAtCurrent()
                return
            }
            val retry = attempt.afterFailure
            if (retry != null) {
                loadCurrent(autoplay = exo.playWhenReady, newAttempt = retry, startMs = exo.currentPosition)
            } else {
                failCurrent(error, exo.currentPosition)
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying != exo.isPlaying) return
            if (!loading && !refreshPlaylist(allowFinish = false)) return
            if (isPlaying) {
                interruption.playing()
                updateEqOutput()
            }
            if (isPlaying && shared?.handoff == true) consumeSharedDecoder(true)
            ticker?.cancel()
            if (!isPlaying) return
            if (!loading && !hasLyricsLoop) decks.onResume()
            failedListening = false
            startTicker()
        }

        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
            // При временной потере фокуса Media3 сохраняет playWhenReady. Второй дек фокус сам не запрашивает.
            if (loading || playbackSuppressionReason != exo.playbackSuppressionReason) return
            decks.onTransportChanged(exo.playWhenReady, playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE)
            if (playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS) {
                val raw = LocalSettings[InterruptionMode.KEY] as? String ?: audioPrefs.getString(InterruptionMode.KEY, null)
                if (interruption.suppressed(InterruptionMode.read(raw), exo.playWhenReady)) {
                    cancelPendingPlayback()
                    exo.pause()
                }
            } else if (exo.isPlaying) interruption.playing()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (playWhenReady != exo.playWhenReady) return
            if (!playWhenReady) interruption.reset()
            // При постоянной потере фокуса Media3 останавливает дек самостоятельно. Поздний
            // ответ от подбора не должен возобновить звук. Временное подавление обрабатывается отдельно.
            if (TransportInterruption.blocksAutoplay(playWhenReady, reason)) {
                cancelPendingPlayback()
                if (loading) pendingLoad.wantsPlay = false
            }
            if (!loading && !refreshPlaylist(allowFinish = false)) return
            if (playWhenReady && !SonarApp.buildPlaybackAllowed()) { pauseForBuildAccess(); return }
            if (playWhenReady && inRoom && !SonarApp.rooms.canPlay(context, currentTrack?.ref)) {
                pauseForRoom()
                return
            }
            if (loading) return
            room.onPlayWanted(playWhenReady, inRoom)
            decks.onTransportChanged(playWhenReady, exo.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE)
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (oldPosition.mediaItem != newPosition.mediaItem || reason == Player.DISCONTINUITY_REASON_SEEK ||
                reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) stopEqComparison()
            if (!loading && (reason == Player.DISCONTINUITY_REASON_SEEK ||
                    reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT)) {
                lyricsSeekRevision++
                if (reason == Player.DISCONTINUITY_REASON_SEEK) decks.onSeek(newPosition.positionMs)
            }
        }

        override fun onEvents(player: Player, events: Player.Events) {
            publish()
        }
    }

    /**
     * Тикер, пока играет: решения второго дека — раз в 0,25 с, пока идёт или вот-вот начнётся перекрытие (как на iPhone),
     * иначе раз в 0,5 с; позиция, подгрузка и история — всегда раз в 0,5 с.
     */
    private fun startTicker() {
        ticker?.cancel()
        ticker = scope.launch {
            var sinceSlowMs = 0L
            while (isActive) {
                if (!SonarApp.buildPlaybackAllowed()) { pauseForBuildAccess(); return@launch }
                val fast = decksNeedFastTick()
                val stepMs = if (fast) FAST_TICK_MS else POSITION_TICK_MS
                delay(stepMs)
                if (!refreshPlaylist()) return@launch
                // Страховка при паузе ровно на границе или запоздалом сообщении плеера.
                lyricsLoop?.let { it.rewind(lyricsLoop, lyricsTarget(), exo.isPlaying, exo.currentPosition, exo::seekTo) }
                sinceSlowMs += stepMs
                if (sinceSlowMs >= POSITION_TICK_MS) {
                    sinceSlowMs = 0
                    publish()
                    maybePreload()
                    countListening()
                }
                tickDecks()
            }
        }
    }

    /** Громкость от сна, итогов и офлайна (общий множитель деки): кроссфейд умножается на неё, а не затирает. */
    internal var externalVolume: Float
        get() = interruption.baseGain
        set(value) { interruption.baseGain = value }

    /** Звук, который слышно: свой, а в комнате — комнатная скорость без тона (`RoomSound`). */
    private fun heardSound(): SoundState = effectiveSound(SoundPrefs.of(this).state.value)

    private fun decksNeedFastTick(): Boolean {
        if (!canPrepareNext() || loading || recap.isActive || hasLyricsLoop || shared?.handoff == true) return false
        return decks.needsFastTick(heardSound().exactRate)
    }

    private fun tickDecks() {
        if (loading || recap.isActive || hasLyricsLoop || shared?.handoff == true) return
        val sound = heardSound()
        decks.tick(sound.exactRate, sound.pitchLinked)
        // «Свести в сет»: следующий из пула ставит сет сам; звук на ПК — телефон очередь не ведёт
        if (PlaybackCommands.forwarder?.isActive != true) SonarApp.blendParty.step()
    }

    /** Второй плеер ошибся на подгруженном (или идущем на перекрытии) треке — решает [ServiceDecks]. */
    private inner class StandbyEvents : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            val deck = decks.standby as? BlendPlayerDeck ?: return
            if (deck.hasFailed) decks.onDeckError(deck)
        }
    }

    /**
     * Дек [deck] стал главным (перекрытие началось или B сведения стал текущим): позиция очереди — на следующий, слушатели,
     * сессия и фокус — на новый плеер. Уходящий доигрывает без фокуса и слушателей, пока его не отпустят. [listenedMs] — сколько
     * новый уже сыграл (сведение): счёт прослушанного идёт от них; прошлый трек к этому моменту уже записан (`finishPlay`).
     */
    internal fun onDecksPromoted(deck: BlendPlayerDeck, listenedMs: Long = 0) {
        replaceTimeline()
        val publicTransition = publicListening && privateListening.publicSince(deck.playPrivacy)
        playPrivacy = deck.playPrivacy
        // сведение дошло до B — спросить «Как прошлый переход?» (кроссфейд и обычный переход оценок не открывают)
        val blendPromote = decks.blend.phase == BlendPhase.PROMOTING
        if (blendPromote && publicTransition) {
            decks.blend.done?.let {
                SonarApp.blendRatings.open(it)
                SonarApp.telemetry.blendDone(it)
            }
        }
        val target = QueueMath.nextPos(pos, order.size, repeat, manual = false)
        if (target != null) pos = target
        attempt = Attempt.Plain
        preloadFailedFor = null
        failures = 0
        failure = null
        invalidatePreload()
        resetTrackRate()
        val old = exo
        old.removeListener(events)
        old.setAudioAttributes(MUSIC_ATTRIBUTES, false)
        exo = deck.exo
        if (exo.isPlaying) updateEqOutput()
        exo.addListener(events)
        exo.setAudioAttributes(MUSIC_ATTRIBUTES, true)
        exo.repeatMode = exoRepeatMode()
        session?.player = queuePlayers.getValue(exo)
        // у сведения дек идёт на темпе перехода: состояние после сброса скорости — точка отсчёта для `holdRate(false)`;
        // `applySound` под удержанием параметры не пишет
        if (blendPromote) holdSound.onPromoted(SoundPrefs.of(this).state.value)
        applySound()
        failedListening = false
        // как countListening: итоги не накручивают историю сами себе
        if (listenedMs > 0 && !recap.isActive) currentTrack?.let { track ->
            val duration = exo.duration.takeIf { it != C.TIME_UNSET } ?: 0
            guardHistory { listening.begin(track, listenedMs, exo.currentPosition, duration) }
        }
        if (ticker?.isActive != true) startTicker()
        publish()
        waveCache.refresh()
    }

    // История прослушиваний

    /** Тик плеера: копим реально прослушанное; порог пройден — трек в историю и журнал. */
    private fun discardFailedListening() {
        failedListening = true
        guardHistory { listening.discardFailure() }
    }

    private var heardCacheKey: String? = null

    private fun countListening() {
        if (loading || failedListening || recap.isActive) return
        val track = currentTrack ?: return
        val duration = exo.duration.takeIf { it != C.TIME_UNSET } ?: 0
        // К моменту onMediaItemTransition ExoPlayer уже показывает B, поэтому ключ берём во время A.
        heardCacheKey = exo.currentMediaItem?.takeIf { it.mediaId == track.ref }?.localConfiguration?.customCacheKey
        guardHistory { listening.tick(track, exo.currentPosition, exo.isPlaying, duration) }
    }

    /** Трек сменился (вызывать до смены позиции): дослушан или пропущен — в историю, оценка исхода — волне ([toWave]). */
    internal fun endListening(manualSkip: Boolean, toWave: Boolean = true) {
        val track = currentTrack
        val key = heardCacheKey
        heardCacheKey = null
        if (failedListening || exo.playerError != null) {
            if (key != null) SonarApp.trackCache.heard(key, null, 0)
            return
        }
        val outcome = guardHistory { listening.endWithListened(manualSkip) }
        if (key != null) SonarApp.trackCache.heard(key, track?.ref, outcome?.listenedMs ?: 0)
        if (toWave && track != null && outcome != null) waveDriver.ended(track, outcome.reward, manualSkip, outcome.listenedMs)
    }

    // сбой диска или истории не должен ронять плеер
    private fun <T> guardHistory(action: () -> T): T? =
        try {
            val account = SonarApp.account
            account.withCurrentOwner(account.ownerGeneration.value) {
                if (!publicListening || playbackOwner != PlaybackCommands.accountGeneration || playbackAccount != accountKey()) null else action()
            }
        } catch (e: Exception) {
            Log.w(TAG, "история прослушиваний: ${e.javaClass.simpleName}")
            null
        }

    /** Запуск волны Sonar Mix ([seed] — «Волна по треку»). Подбор — в [WaveDriver]; сеть и ошибки — там же. */
    internal fun startWave(seed: Track?, mode: WaveMode, ticket: PlaybackModeStart.Ticket = PlaybackCommands.beginWave()) {
        if (!PlaybackCommands.ownsModeStart(ticket)) return
        touched()
        waveDriver.start(
            seed, mode,
            stillCurrent = { PlaybackCommands.ownsModeStart(ticket) },
            done = { PlaybackCommands.finishModeStart(ticket) },
        )
    }

    internal fun retuneWave(mode: WaveMode) {
        if (playbackOwner == PlaybackCommands.accountGeneration && playbackAccount == accountKey()) waveDriver.retune(mode)
    }

    internal fun waveFeedback(expected: WaveState, epoch: Long, undo: Boolean) {
        if (waveState.value !== expected || !expected.active || expected.loading || !publicListening ||
            timelineEpoch.current != epoch || playbackOwner != PlaybackCommands.accountGeneration ||
            playbackAccount != accountKey() || PlaybackCommands.forwarder?.isActive == true) return
        if (undo) {
            val key = expected.lastReduced ?: return
            waveDriver.retune(undo = key)
        } else {
            val current = order.getOrNull(pos) ?: return
            if (current !in origins.automatic || current in origins.manual) return
            waveDriver.retune(reduce = currentTrack ?: return)
        }
    }

    internal fun cancelPendingWave() {
        if (waveState.value.loading) waveDriver.cancelPendingStart()
    }

    // Состояние для приложения

    internal fun publish() {
        if (comparison != null && (comparison?.ended == true || !canMeasureEq(continuing = true))) stopEqComparison()
        // Player.Listener.onEvents includes playback-parameter changes; promotion publishes immediately as well.
        publishHeardRate()
        val track = currentTrack
        eqProfiles.playing(track?.ref?.takeUnless { recap.isActive })
        val target = lyricsTarget()
        if (hasLyricsLoop && lyricsLoop?.target != target) {
            clearLyricsLoop()
            exo.repeatMode = exoRepeatMode()
        }
        mutableState.value = PlaybackState(
            current = track,
            visibilityMark = playPrivacy.takeIf { publicListening },
            lyricsTarget = target,
            lyricsLoop = lyricsLoop,
            lyricsSeekRevision = lyricsSeekRevision,
            isPlaying = isWantingToPlay(),
            positionMs = snapshotPositionMs(),
            durationMs = playbackDurationMs(track),
            queue = queueView,
            pos = pos,
            repeat = ownRepeat,
            shuffle = shuffle,
            isLoading = loading,
            waitingForAudio = exo.playWhenReady && exo.playbackState == Player.STATE_BUFFERING,
            audioSuppressed = exo.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE,
            error = failure?.let(TrackFailure::text) ?: waveDriver.notice,
            context = context,
            isRecap = recap.isActive,
            failedRef = if (failure != null && !loading) track?.ref else null,
            pausedOutsideRoom = room.pausedOutside,
            fromSnapshot = fromSnapshot,
            restoredAfter = if (fromSnapshot) restoredAfter else null,
            fixedTempoBpm = scopedFixedTempo?.guide?.bpm,
            fixedTempoTitle = scopedFixedTempo?.title,
            timelineEpoch = timelineEpoch.current,
            queueLayoutEpoch = queueLayoutEpoch.current,
            queueOrigins = visibleOrigins,
            keepPartyHead = keepPartyHead,
            canUndoQueue = queueUndo != null,
            accountGeneration = playbackOwner,
            audioQuality = actualAudioQuality(track),
            audioSignal = actualSignal(track),
            nextTrackPreview = QueueMath.nextPreviewPos(pos, queueView.size, repeat, sleep.isEndOfTrack)
                ?.let(queueView::getOrNull),
        )
        if (track?.ref != likeShownFor) refreshLikeButton()
        snapshots.onPublish()
    }

    // Сведения привязаны к самому MediaItem, включая подгруженный дек. Общие ссылки сохраняют свой тег подтверждения.
    internal fun mediaWithSignal(track: Track, source: StreamSource, cover: android.net.Uri?, safe: Boolean = false): androidx.media3.common.MediaItem {
        val item = mediaItemOf(track, source, cover)
        val local = item.localConfiguration?.uri?.scheme in setOf("file", "content")
        val core = (application as SonarApp).musicCore
        val service = if (local) null else core.fallbackState.route(track.ref)?.service ?: ServiceRegistry.serviceOf(track.ref)
        val builder = item.buildUpon()
        if (!safe && !local && !inRoom && !recap.isActive && publicListening && shared == null &&
            source is StreamSource.File && source.original && source.url.startsWith("https://") &&
            service == ServiceRegistry.serviceOf(track.ref) && core.fallbackState.route(track.ref) == null) {
            SonarApp.trackCache.register(track)?.let { builder.setCustomCacheKey(it) }
        }
        return builder.setTag(AudioSignal(local, service, source is StreamSource.Hls, original = source.original)).build()
    }

    /** Только на главном потоке, до и после фонового чтения. Путь не попадает в снимок плеера. */
    internal fun waveformFile(source: WaveformSource): java.io.File? {
        if (source.owner != PlaybackCommands.accountGeneration || source.owner != playbackOwner ||
            playbackAccount != accountKey() || !timelineEpoch.accepts(source.epoch) || loading ||
            currentTrack?.ref != source.ref || playbackDurationMs(currentTrack) != source.durationMs ||
            exo.playbackState != Player.STATE_READY || exo.playerError != null ||
            PlaybackCommands.forwarder?.isActive == true || finishing != null) return null
        val item = exo.currentMediaItem?.takeIf { it.mediaId == source.ref } ?: return null
        val uri = item.localConfiguration?.uri ?: return null
        if (uri.scheme != "file" || !uri.authority.isNullOrEmpty()) return null
        return java.io.File(uri.path ?: return null).takeIf { it.isAbsolute }
    }

    private fun actualSignal(track: Track?): AudioSignal? {
        if (loading || track == null || exo.playerError != null || exo.playbackState != Player.STATE_READY) return null
        val item = exo.currentMediaItem?.takeIf { it.mediaId == track.ref } ?: return null
        val format = exo.audioFormat ?: return null
        val initial = item.localConfiguration?.tag as? AudioSignal ?: AudioSignal(
            item.localConfiguration?.uri?.scheme in setOf("file", "content"), null, false)
        val sound = heardSound()
        return initial.decoded(format.sampleRate, format.containerMimeType, exo.playbackParameters.speed,
            exo.playbackParameters.pitch != 1f, sound.eqEnabled && sound.eqGains.any { it != 0.0 }, decks.blend.isActive)
            .copy(effectChannels = fxByPlayer[exo]?.equalizer?.supportedChannels)
    }

    private fun actualAudioQuality(track: Track?): String? {
        if (exo.playerError != null || exo.playbackState != Player.STATE_READY) return null
        val format = exo.audioFormat ?: return null
        return PlaybackAudioQuality.label(
            track?.ref, exo.currentMediaItem?.mediaId, loading, format.sampleMimeType, format.averageBitrate,
        )
    }

    private fun playbackDurationMs(track: Track?): Long =
        exo.duration.takeIf { !loading && exo.playbackState != Player.STATE_IDLE && it != C.TIME_UNSET && it > 0 }
            ?: track?.durationMs?.toLong() ?: 0L

    /** Позиция текущего трека: открывается — с какой секунды, поднят из снимка и не открыт — сохранённая, иначе живая. */
    internal fun snapshotPositionMs(): Long = when {
        loading -> loadStartMs
        exo.mediaItemCount == 0 || exo.playbackState == Player.STATE_IDLE -> restoredPositionMs
        else -> exo.currentPosition.coerceAtLeast(0)
    }

    /** Личную очередь можно вернуть в память этого же аккаунта даже в приватном сеансе. */
    private val personalQueueAvailable: Boolean
        get() = playbackOwner == PlaybackCommands.accountGeneration && playbackAccount == accountKey() &&
            shared == null && !recap.isActive && !inRoom

    /** Что `ServiceSnapshot` берёт у сервиса (главный поток). */
    private val snapshotHost = object : SnapshotHost {
        override val tracks: List<Track> get() = this@PlaybackService.tracks
        override val origins: QueueOrigins get() = this@PlaybackService.origins
        override val order: List<Int> get() = this@PlaybackService.order
        override val pos: Int get() = this@PlaybackService.pos
        override val shuffle: Boolean get() = this@PlaybackService.shuffle
        override val ownRepeat: RepeatMode get() = this@PlaybackService.ownRepeat
        override val context: String? get() = this@PlaybackService.context

        // итоги играют чужой трек, комната ведёт очередь сама: в снимок идёт то, что было до них (прежний файл остаётся)
        override val snapshotAllowed: Boolean
            get() = publicListening && personalQueueAvailable
        override val snapshotOwner: String? get() = playbackAccount
        override val wantsToPlay: Boolean get() = isWantingToPlay()
        override val isIdleAndEmpty: Boolean get() = order.isEmpty() && !loading

        override fun snapshotPositionMs(): Long = this@PlaybackService.snapshotPositionMs()

        override fun applyRestored(queue: RestoredQueue, exit: PlaybackExit) {
            restoreQueue(queue, exit = exit)
            if (com.folzy.sonar.BuildConfig.DEBUG) Log.i(TAG, "restore exit=$exit paused=${!isWantingToPlay()}")
        }

        override fun clearQueueForSignOut() = this@PlaybackService.clearQueueForSignOut()
    }

    /** Поставить очередь из снимка на паузу: без загрузки потока, без записи прослушивания и без «играет» на сервер. */
    private fun restoreQueue(queue: RestoredQueue, tempo: FixedTempo? = null, exit: PlaybackExit? = null) {
        playPrivacy = queue.visibilityMark
        restoredAfter = exit
        fixedTempo = tempo?.takeIf { it.scope == queue.context && it.owner == accountKey() }
        val restored = QueueModel(queue.tracks, queue.order, queue.pos, queue.origins)
        val kept = if (similarEnabled()) restored else SimilarAutoplay.trim(restored, false)
        tracks = kept.items
        origins = kept.origins
        order = kept.order
        pos = queue.pos
        shuffle = queue.shuffle
        ownRepeat = queue.repeat
        context = queue.context
        restoredPositionMs = queue.positionMs
        fromSnapshot = true
        rebuildQueueView()
        if (refreshPlaylist(allowFinish = false)) publish()
    }

    /** Выход из аккаунта: очередь прежнего пользователя — прочь (звук, очередь, подгрузка), экран пустой. */
    private fun clearQueueForSignOut() {
        room.forget()
        SonarApp.blendParty.end()
        personalTempo = null
        clearActiveQueue(null)
    }

    private fun clearActiveQueue(nextContext: String?) {
        shared?.result?.complete(false)
        shared = null
        recap.takenOver()
        endListening(manualSkip = true, toWave = false)
        waveDriver.queueReplaced()
        replaceTimeline()
        loadGen += 1
        resolveJob?.cancel()
        invalidatePreload()
        decks.onLoadCurrent()
        exo.playWhenReady = false
        exo.stop()
        exo.clearMediaItems()
        loading = false
        pendingLoad.clear()
        loadLock.release()
        restoredPositionMs = 0
        fromSnapshot = false
        tracks = emptyList()
        origins = QueueOrigins()
        finishing = null
        checkedOrigins = null
        queueLibrary = null
        order = emptyList()
        pos = 0
        context = nextContext
        room.release()
        beginUserLoad()
        rebuildQueueView()
        publish()
    }

    /** Приложение ушло в фон: снимок — сейчас. */
    internal fun flushSnapshot() = snapshots.flush()

    /** Вход из «без аккаунта» (`SessionHooks.adoptPlayback`): снимок `local` — прочь, очередь пишется под новым id. */
    internal fun adoptAccount(publicGuest: Long?) {
        waveDriver.reset()
        listening.discardFailure()
        if (currentTrack != null && (publicGuest == null || playPrivacy != publicGuest)) clearQueueForSignOut()
        playPrivacy = privateListening.mark()
        playbackOwner = PlaybackCommands.accountGeneration
        playbackAccount = accountKey()
        if (origins.playlists.isNotEmpty()) {
            val generation = SonarApp.account.ownerGeneration.value
            origins = origins.copy(playlists = origins.playlists.mapValues { it.value.copy(generation = generation) })
            rebuildQueueView()
            refreshPlaylist()
        }
        snapshots.adoptFrom(LOCAL_ACCOUNT)
        publish()
    }

    private fun shelfVisible(source: QueueOrigins): Boolean {
        val hidden = SonarApp.privacy.hiddenPlaylists().toHashSet()
        SonarApp.playlists.playlists.value.filter { it.hidden }.mapTo(hidden) { it.id }
        return source.visibleInShelf(hidden)
    }

    private fun shelfCurrent(shown: PlaybackState): Boolean =
        SonarApp.buildPlaybackAllowed() && snapshotHost.snapshotAllowed && !privateListening.active &&
            privateListening.publicSince(shown.visibilityMark) && !SonarApp.blendParty.isActive &&
            PlaybackCommands.forwarder?.isActive != true && scopedFixedTempo == null && !loading && finishing == null &&
            (!decks.transferBlocked || decks.blend.phase == BlendPhase.PLANNED) && !keepWaveHead && shelfVisible(origins) && shown.accountGeneration == playbackOwner &&
            queueLayoutEpoch.accepts(shown.queueLayoutEpoch) && shown.pos == pos &&
            shown.timelineEpoch == state.value.timelineEpoch && shown.current?.ref == currentTrack?.ref

    internal fun captureQueue(shown: PlaybackState): QueueCapture? {
        if (!shelfCurrent(shown) || !refreshPlaylist(allowFinish = false) || !shelfCurrent(shown)) return null
        return QueueCapture(tracks, order, pos, snapshotPositionMs(), shuffle, ownRepeat, context, origins)
    }

    internal fun openQueue(shown: PlaybackState, queue: RestoredQueue): Boolean {
        if (!shelfCurrent(shown) || !privateListening.publicSince(queue.visibilityMark) || !shelfVisible(queue.origins)) return false
        val checked = QueueModel(queue.tracks, queue.order, queue.pos, queue.origins)
            .checked(liveLibrary(), null, queue.shuffle)
        val model = checked.queue
        val removed = SonarApp.removedTracks.refs.value
        val target = nearestAvailable(model.ordered, model.pos) { track ->
            track.available && track.ref !in removed && (!OfflineFlag.isOn || AppLocalSources.isLocal(track.ref))
        } ?: return false
        val prepared = queue.copy(tracks = model.items, order = model.order, origins = model.origins, pos = target,
            positionMs = if (checked.currentRemoved || target != model.pos) 0 else queue.positionMs)
        PlaybackCommands.pauseRequested()
        PlaybackCommands.personalQueueChosen()
        clearActiveQueue(null)
        restoreQueue(prepared)
        snapshots.flush()
        return true
    }

    /** Выход из аккаунта (`SessionHooks.resetPlayback`). */
    internal fun forgetForSignOut() {
        listening.discardFailure()
        playbackOwner = PlaybackCommands.accountGeneration
        playbackAccount = accountKey()
        snapshots.forgetForSignOut()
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
        override val inRoom: Boolean get() = this@PlaybackService.inRoom
        private val controlledRoom get() = SonarApp.rooms.room.value?.takeIf {
            !it.closed && RoomContext.of(it.id) == context && RoomCore.canControl(it, SonarApp.rooms.me)
        }
        override val canSeek: Boolean get() = !inRoom || controlledRoom != null
        override val hasNext: Boolean get() = if (inRoom) controlledRoom?.let { it.pos < it.queue.lastIndex } == true
            else QueueMath.nextPos(pos, order.size, repeat, manual = true) != null
        override val hasQueue: Boolean get() = if (inRoom) controlledRoom?.let { it.pos > 0 } == true else order.isNotEmpty()
        override val isLoading: Boolean get() = loading || autoHold
        override val isStopped: Boolean get() = !loading && currentTrack != null && exo.playbackState == Player.STATE_IDLE

        override fun next() = userCommand(RoomCommand.Next, RoomControl.MediaSession)

        override fun previous() = userCommand(RoomCommand.Previous, RoomControl.MediaSession)

        override val sessionPositionMs: Long get() = snapshotPositionMs()

        override fun sessionCommand(command: RoomCommand) {
            if (autoHold && !loading && !inRoom) return // Авто ещё подбирает Волну, трек пока не выбран.
            userCommand(command, RoomControl.MediaSession)
        }

        override fun setWantPlay(play: Boolean) {
            pendingLoad.wantsPlay = play
            room.onPlayWanted(play, inRoom)
            publish()
        }

        override fun onUserPause() = cancelPendingPlayback()
        override fun canStart() = refreshPlaylist(allowFinish = false)

        override fun stopCurrent() {
            pauseByUser()
            if (currentTrack == null || isStopped) return
            invalidatePreload()
            decks.onLoadCurrent()
            stopAtCurrent()
            snapshots.flush()
        }

        override fun reloadCurrent() = toggle()
    }

    companion object {
        private const val TAG = "SonarPlayback"
        private const val POSITION_TICK_MS = 500L
        private const val FAST_TICK_MS = 250L
        private const val SETTINGS_PREFS = "settings"

        /** Аккаунт снимка без входа в Sonar. */
        internal const val LOCAL_ACCOUNT = AccountSwitch.LOCAL

        /** Ключ аккаунта для снимков очереди: id вошедшего пользователя, без входа — [LOCAL_ACCOUNT]. */
        internal fun accountKey(): String = SonarApp.account.user?.id ?: LOCAL_ACCOUNT

        /** Режим `general.restore` из настроек. */
        internal fun restoreMode(context: Context): RestoreMode =
            RestoreMode.read(context.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE))

        /**
         * Очередь плеера для анализа сведения (`SonarApp.blendHub.trackOf`): снимок, который сервис обновляет на каждую
         * смену списка. Читается с потоков анализа; до запуска сервиса пуст — трек тогда берётся из сета или пула.
         */
        @Volatile
        internal var queueSnapshot: List<Track> = emptyList()
        private val MUSIC_ATTRIBUTES =
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()

        private val mutableState = MutableStateFlow(PlaybackState())
        private val mutableBlend = MutableStateFlow(BlendUiState())
        private val mutableHeardRate = MutableStateFlow<Double?>(null)

        /**
         * Фактическая скорость выбранного дека для экрана звука и часов текста, не настройка пользователя.
         * Пока подходящий медиа-элемент ещё не установлен, null. В SoundPrefs никогда не пишется.
         */
        val heardRate: StateFlow<Double?> = mutableHeardRate.asStateFlow()

        /** Сведение для экрана (карточка «Следующий переход», фаза): обновляется на каждом тике перехода. */
        val blendState: StateFlow<BlendUiState> = mutableBlend.asStateFlow()

        internal fun publishBlend(state: BlendUiState) {
            mutableBlend.value = state
        }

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
