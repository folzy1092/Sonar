import AVFoundation
import Combine
import Foundation
import MediaPlayer
import Observation
import UIKit

/// Плеер (SPEC §4.3): `AVQueuePlayer`, следующий трек подгружается за 30 с до конца — переход без
/// паузы (мобильной сети нужен запас больше, чем ПК); ссылка на поток берётся у `MusicCore` перед загрузкой; ошибка потока — ещё раз со свежей
/// ссылкой (протухла), потом пропуск с сообщением. Очередь — как Windows `player.svelte.ts`:
/// список треков + порядок (перемешанный или нет) + позиция в порядке.
///
/// Скачанный трек (`DownloadStore`) играет из файла, без сети. История и сигналы волны — `PlayHistory`:
/// прослушивание засчитывается на пороге min(30 с, половины трека), при смене трека — дослушан / пропущен.
/// Sonar Mix и «Волна по треку» — `MyWave`, догружается вместо «Авто похожих».
///
/// Настройки раздела «Плеер» применяются на лету (`observeSettings`): эквалайзер и выравниватель —
/// `AudioTap` (только файлы, не HLS), нормализация по R128 Яндекса — громкость плеера (`Loudness`, и на HLS),
/// бесшовность (`audio.gapless` — следующий подгружается в ту же очередь AVQueuePlayer), кроссфейд
/// (`audio.crossfade` — две деки, как на ПК: следующий подгружается во вторую и за N секунд до конца
/// начинает играть поверх, громкости — равной мощностью), звонки (`audio.on_interruption`), «Добавлять
/// следующие» (`queue.add_following`), «Продолжить с прошлого раза» (`general.restore` — `PlaybackSnapshot`).
/// Таймер сна (`SleepTimer`) — плавное затухание и пауза. Волна без сети (`storage.wave_offline`) — `WaveCache`.
///
/// Колбэки AVFoundation приходят на главной очереди (Combine `receive(on:)`, наблюдатель времени,
/// уведомления с `queue: .main`) — состояние живёт на главном акторе.
@MainActor
@Observable
final class PlaybackEngine {
    static let shared = PlaybackEngine()
    /// Общий для всех снимков процесса; назначаем синхронно на MainActor, до сетевой задачи.
    private static var nowCaptureSequence: Int64 = 0

    /// За сколько секунд до конца подгрузить следующий трек (IOS_COMPACT Б1: на мобильной сети 15 с бывает мало).
    static let preloadLead: Double = 30

    private(set) var tracks: [Track] = []
    private var playlistQueue: PlaylistQueue?
    private var homeOrigin: PlaybackOrigin?
    @ObservationIgnored private var playlistStamp: PlaylistStamp?
    @ObservationIgnored private var finishingPlaylistSlot: Int?
    @ObservationIgnored private var refreshingPlaylist = false

    private struct PlaylistStamp: Equatable {
        let session: ListeningSession
        let revision: UInt64
        let limit: Int?

        @MainActor init() {
            session = .current
            revision = PlaylistStore.shared.playbackRevision
            limit = SonarDeep.freeQuotasLive || DeepAccess.shared.testOwnerID != nil ? SonarDeep.myPlaylistLimit : nil
        }
    }

    var playlistContextID: String? { playlistQueue?.source?.playlistID }

    private func bindPlaylist(_ value: PlaylistQueue?, origin: PlaybackOrigin? = nil) {
        playlistQueue = value
        homeOrigin = origin
        playlistStamp = nil
        finishingPlaylistSlot = nil
    }

    /// Прямые проверки перед выдачей потока, включая таймер Blend между двумя обновлениями экрана.
    private func playlistAllows(_ slot: Int) -> Bool {
        guard let link = playlistQueue?.links[slot] else { return true }
        let stamp = PlaylistStamp()
        guard playlistStamp == nil || playlistStamp?.session == stamp.session else { return false }
        guard stamp.limit != nil || playlistStamp?.limit != nil else { return true }
        if !refreshingPlaylist, stamp == playlistStamp, order.contains(slot) { return slot != finishingPlaylistSlot }
        guard let list = PlaylistStore.shared.playlist(link.playlistID), list.createdAt == link.createdAt,
              let rank = PlaylistItemIDs.keys(list).firstIndex(of: link.itemID),
              tracks.indices.contains(slot), list.tracks[rank].ref == tracks[slot].ref else { return false }
        return list.personalLimit(stamp.limit) != PlaylistAccess.freeRows || rank < PlaylistAccess.freeRows
    }

    /// Никогда не вызывает play. При потере текущего вхождения следующий допустимый
    /// трек остаётся на паузе без переноса секунды и без сетевого запроса.
    @discardableResult
    private func refreshPlaylistQueue(continuous: Bool = true) -> Bool {
        guard !refreshingPlaylist, var bound = playlistQueue, order.indices.contains(pos) else { return true }
        let stamp = PlaylistStamp()
        let previous = playlistStamp
        let changedOwner = previous.map { $0.session != stamp.session } ?? false
        let canFinish = continuous && isPlaying && loadIntent.autoplay && !sessionActivation.interrupted &&
            position > 0 && (rendered?.fresh == true || player.timeControlStatus == .playing)
        if previous == stamp, finishingPlaylistSlot == nil || (canFinish && finishingPlaylistSlot == order[pos]) { return true }
        playlistStamp = stamp
        guard stamp.limit != nil || previous?.limit != nil || bound.source?.admitted != nil else { return true }
        refreshingPlaylist = true
        defer { refreshingPlaylist = false }
        var list = tracks
        let update = bound.refresh(tracks: &list, order: order, pos: pos, limit: stamp.limit,
                                   continuous: canFinish, shuffle: shuffle, ownerChanged: changedOwner,
                                   playlist: { PlaylistStore.shared.playlist($0) },
                                   local: { !OfflineFlag.isOn || Self.isLocal($0) })
        finishingPlaylistSlot = update.finishing
        if update.finishing != nil { stopLyricLoop() }
        if update.invalidated || previous?.limit != stamp.limit {
            stopAutoplayRequest()
            blend.abort()
            dropPreload()
            stopOutgoing()
            BlendAnalysisHub.shared.stopFollowing()
        }
        if update.order.isEmpty {
            dropQueueInMemory()
            message = t("За лимитом этого плейлиста")
            return false
        }
        if update.moved {
            pause()
            stopRender()
            loadToken &+= 1
            BackgroundHold.shared.end(&loadHold)
            player.removeAllItems()
            currentItem = nil
            itemStatus = nil
            pendingStart = nil
            pendingLegacySeek = nil
            isPlaying = false
            isLoading = false
            position = 0
            quality = nil
            servedBy = nil
            servedAlias = nil
            naturalEndGate.clear()
            resetListening()
        }
        if list.count != tracks.count { tracks = list }
        playlistQueue = bound
        if order != update.order {
            order = update.order
            pos = update.pos
            tempoQueueRevision &+= 1
            autoIndices.formIntersection(order)
            pruneAnalysis()
        }
        if update.moved {
            duration = Double(current?.durationMs ?? 0) / 1000
            nowPlaying.update()
            message = t("За лимитом этого плейлиста")
        }
        if update.invalidated || (previous != nil && previous?.limit != stamp.limit) { saveSnapshot(force: true) }
        return !update.moved
    }

    private func endPlaylistPass() -> Bool {
        guard let slot = finishingPlaylistSlot, order.indices.contains(pos), order[pos] == slot else { return false }
        finishPlay(skipped: false)
        if sleep?.isEndOfTrack != true, loadIntent.autoplay, !sessionActivation.interrupted,
           let target = QueueMath.nextPos(pos, length: order.count, repeat: loopMode == .one ? .off : loopMode, manual: false),
           order.indices.contains(target), target != pos {
            pos = target
            load(autoplay: true)
        } else {
            if sleep?.isEndOfTrack == true { sleep = nil }
            pause()
            queueEnded = true
        }
        return true
    }

    private func observePlaylistChanges() {
        withObservationTracking {
            _ = PlaylistStore.shared.playbackRevision
            _ = ListeningSession.current
            _ = DeepAccess.shared.testOwnerID
        } onChange: { [weak self] in
            Task { @MainActor in
                self?.refreshPlaylistQueue()
                self?.observePlaylistChanges()
            }
        }
    }

    /// Индексы в `tracks` в порядке воспроизведения.
    private(set) var order: [Int] = [] {
        didSet {
            // При повторе всей очереди даже добавление в конец меняет следующий трек после последнего.
            preloadLease.invalidateUnless { preloadTargetMatches($0, ref: $1) }
            if let next = preloaded, !preloadTargetMatches(next.pos, ref: next.ref) { dropPreload() }
            pruneAnalysis()
        }
    }
    private(set) var pos = 0 {
        didSet { if pos != oldValue { pruneAnalysis() } }
    }
    /// Откуда играем: «Любимые», «Поиск», название плейлиста.
    private(set) var contextTitle = ""
    let stereoCheck = StereoCheckPlayer()

    var stereoCheckAccess: StereoCheck.Access {
        let session = AVAudioSession.sharedInstance()
        let occupied = isPlaying || isLoading || (loadIntent.autoplay && !queueEnded) || playbackBlocked ||
            player.timeControlStatus != .paused || rendered?.isPaused == false || outgoing != nil || renderTail != nil ||
            sessionActivation.interrupted || session.isOtherAudioPlaying || inRoom || RemoteControl.shared.isActive
        let level = rendered?.voice.gain.load(ordering: .acquiring) ?? player.volume
        return .evaluate(occupied: occupied, muted: player.isMuted, volume: level, outputVolume: session.outputVolume)
    }

    func startStereoCheck() {
        stereoCheck.start(rate: AVAudioSession.sharedInstance().sampleRate) { [weak self] in
            self?.stereoCheckAccess ?? .busy
        }
    }

    private(set) var isPlaying = false {
        didSet {
            if isPlaying, stereoCheck.running { stereoCheck.stop() }
            if !isPlaying && oldValue {
                fadeTask?.cancel()
                fadeTask = nil
            }
        }
    }
    private var nativeAdvancing = false
    var lyricsAreAdvancing: Bool {
        isPlaying && !isLoading && (rendered == nil ? nativeAdvancing && outputSeekPending == nil : renderAdvancing)
    }
    /// Очередь доиграла до конца (стоит на последнем треке, пауза): «Слушать» на экране подборки начинает
    /// её заново (`ListenAction`), а не повторяет последний трек. Снимается при загрузке трека и при игре.
    private(set) var queueEnded = false

    private(set) var isLoading = false {
        didSet { if isLoading != oldValue { updateDownloadPriority() } }
    }

    @ObservationIgnored private var downloadDelay: Task<Void, Never>?
    @ObservationIgnored private var yieldedDownloads = false

    /// Короткий seek не должен начинать скачивание заново. Смотрим именно на текущую деку.
    private func updateDownloadPriority() {
        let waiting = isLoading || (rendered == nil && player.timeControlStatus == .waitingToPlayAtSpecifiedRate)
        if !waiting {
            downloadDelay?.cancel()
            downloadDelay = nil
            if yieldedDownloads {
                yieldedDownloads = false
                DownloadStore.shared.audioWaiting(false)
                WaveCache.shared.audioWaiting(false)
                RecentCache.shared.audioWaiting(false)
            }
            return
        }
        guard downloadDelay == nil else { return }
        downloadDelay = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .milliseconds(750))
            guard !Task.isCancelled, let self else { return }
            guard self.isLoading || (self.rendered == nil && self.player.timeControlStatus == .waitingToPlayAtSpecifiedRate)
            else { self.downloadDelay = nil; return }
            self.yieldedDownloads = true
            DownloadStore.shared.audioWaiting(true)
            WaveCache.shared.audioWaiting(true)
            RecentCache.shared.audioWaiting(true)
            // Уже звучавшая вторая дека после передачи не всегда присылает новое событие.
            while !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(250))
                if !Task.isCancelled { self.updateDownloadPriority() }
            }
        }
    }

    /// Секунды.
    private(set) var position: Double = 0
    private(set) var duration: Double = 0
    /// Что реально играет: «AAC 160», «FLAC · Яндекс».
    private(set) var quality: String?
    /// Сервис, чей поток реально играет вместо своего (`FallbackVia.service`); nil — играет свой или поток ещё не найден.
    /// От него подпись «играет с SoundCloud» у трека из резерва (`playsFrom(for:)`).
    private(set) var servedBy: ServiceID?
    private var playingPreview = false
    @ObservationIgnored private var handoffPauseSequence = 0
    /// Замена текущего трека для «сейчас играет» (`NowPush.played`): за какой трек (`ref`) и что играет вместо него.
    /// Ставит `announce` вместе с `servedBy`; сбрасывается с новой загрузкой.
    @ObservationIgnored private var servedAlias: (ref: String, via: FallbackVia)?
    /// Идёт установка обновления (`SelfUpdateStage.blocksAudio`): звук не стартует — ни автозапуск после load(),
    /// ни «Играть» с экрана блокировки.
    var holdForUpdate = false
    var playbackBlocked: Bool { holdForUpdate || !InstalledBuildAccess.shared.permitsUse }
    /// Последняя ошибка — для тоста.
    var message: String?
    /// Последний текст всплывашки резерва: её держат 4 с, а не как обычный тост (`FallbackNotice.seconds`).
    @ObservationIgnored private(set) var fallbackNote: String?
    /// Трек, для которого всплывашку резерва уже показали, — второй раз на тот же трек молчим.
    @ObservationIgnored private var fallbackShown: String?
    /// Трек, у тоста резерва которого есть «Вернуть» (замена после сбоя своего потока).
    @ObservationIgnored private var returnRef: String?
    var repeatMode: RepeatMode = .off
    /// Повтор, который реально работает: в комнате (`room:`) очередь ведёт сервер — повтора нет (`repeatIn` на ПК).
    private var loopMode: RepeatMode { RoomRules.loop(repeatMode, inRoom: inRoom) }
    /// Играет комната (`RoomPlayback`): контекст `room:<id>`. Скорость — комнаты, тон не меняется, автоплея и Волны нет.
    var inRoom: Bool { RoomContext.isRoom(contextTitle) }
    /// Скорость, которую просит синхронизация комнаты (подтяжка 0.97–1.03×); nil — 1×. Тон не трогает.
    @ObservationIgnored private(set) var roomRate: Float?
    @ObservationIgnored private var roomReturn: RoomQueueReturn?
    @ObservationIgnored private var resumedRoomSelection: PlaybackLegacyOwnership.Selection?
    var roomQueueGeneration: Int { queueId }
    // Выбор A → B → A внутри одной очереди тоже отзывает прежний запрос на вход.
    var roomSelectionGeneration: Int { loadToken }
    /// Пауза не от комнаты: наушники, таймер сна, звонок, кнопка «пауза». Пока она стоит, комната плеер не возобновляет
    /// (иначе её секундный тик отменял бы системные паузы); снимает её новое состояние комнаты или «Play» самого человека.
    @ObservationIgnored private(set) var pausedOutsideRoom = false
    private(set) var shuffle = false
    /// Скорость 0.5–2× (тон не меняется — `.timeDomain`; связан со скоростью — `.varispeed`).
    private(set) var rate: Float = 1
    private var fixedTempo: (queue: Int, target: FixedTempoSelection)?
    @ObservationIgnored private var tempoRefill: (queue: Int, owner: String, buffer: FixedTempoRefill)?

    private func clearTempoRefill() {
        tempoRefill?.buffer.cancel()
        tempoRefill = nil
    }

    private var scopedTempoTarget: FixedTempoSelection? {
        guard let fixedTempo, fixedTempo.queue == queueId, !inRoom else { return nil }
        return fixedTempo.target
    }

    var fixedTempoActive: Bool { scopedTempoTarget != nil }
    var fixedTempoBpm: Double? { scopedTempoTarget?.bpm }
    fileprivate var effectiveRate: Float { rate }
    /// Скорость, которая реально звучит: после сведения, пока идёт возврат, — коэффициент перехода, иначе цель.
    /// Её показывают экран блокировки и часы текста.
    var heardRate: Float { renderedRate ?? BlendRateReturn.heard(heldDeck: heldDeckRate, temporary: blendRate, effective: effectiveRate) }

    /// Отдельный снимок для индикатора и часов, а не для планирования/хранения. Ни одной записи в AVPlayer.
    private var heldDeckRate: Float?
    private func refreshHeldDeckRate() {
        let next: Float?
        if blendHold {
            let deck = audibleDeck
            next = deck.rate > 0 ? deck.rate : deck.defaultRate
        } else {
            next = nil
        }
        guard heldDeckRate != next else { return }
        heldDeckRate = next
        // Обновление на измеренной ступеньке, а не на каждом тике. При снятии hold итог публикует его обработчик.
        if next != nil { nowPlaying.update() }
    }
    /// Свой тон в полутонах −12…+12, когда не связан со скоростью (`AudioTap` — только файлы, не HLS).
    private(set) var pitch: Double = 0
    /// Тон едет вместе со скоростью — slowed / sped up (сам AVPlayer, работает и на HLS).
    private(set) var pitchLinked = false
    /// Реверб 0…1, 0 — выключен (`AudioTap` — только файлы).
    private(set) var reverb: Double = 0
    /// Пространство 0…16, 0 — выключено (`AudioTap` — только файлы, `Space.swift`).
    private(set) var space = 0
    /// Какое D включит переключатель — последнее выбранное.
    @ObservationIgnored private var spaceLast = SpaceParams.defaultD
    /// У играющего трека свой звук («Для этого трека», `TrackSound`): правки пишутся в трек.
    private(set) var hasTrackSound = false
    /// Кривая эквалайзера трека со своим звуком (nil — общая `audio.eq`).
    private(set) var trackEq: [Double]?
    let equalizer = EqualizerStudio()
    /// Треки, дописанные «Авто похожими» (в очереди — отдельным блоком).
    private(set) var autoIndices: Set<Int> = []
    private(set) var queueMarks = QueueMarks()
    /// Сейчас играет Sonar Mix или «Волна по треку» — для кнопки ▶/⏸ на Главной.
    private(set) var isWave = false
    /// Играет подборка «Для тебя» (`PlaylistScreen` `.mix`) — имя сохранённой очереди «<подборка> · 1 дек» (COMMUNITY Э10).
    private(set) var isMix = false
    /// Волна подбирает первую порцию.
    private(set) var waveLoading = false
    /// «Волна по треку»: от какого трека (nil — Sonar Mix).
    private(set) var waveSeed: Track?
    /// Режим волны (настройка `wave.mode`).
    private(set) var waveMode: WaveMode = .own
    /// Текущий трек идёт потоком HLS — эквалайзер и нормализация на нём не звучат (AVFoundation).
    private(set) var isHLS = false
    /// Таймер сна (nil — выключен).
    private(set) var sleep: SleepTimer?
    /// «Почему этот трек» у треков волны: ref → строка.
    private(set) var waveReasons: [String: String] = [:]
    /// Только автоподбор. Ручное вхождение того же ref остаётся на своём месте.
    private var waveSlots: Set<Int> = []
    private(set) var waveShortage = false

    var current: Track? {
        order.indices.contains(pos) ? tracks[order[pos]] : nil
    }

    /// Ранее · сейчас · далее — для листа очереди.
    var upNext: [Track] {
        order.indices.contains(pos) ? order[(pos + 1)...].map { tracks[$0] } : []
    }

    /// Для нижней капсулы плеера: именно естественный следующий слот,
    /// а не первый элемент списка при повторе одного или таймере до конца.
    var nextTrackPreview: Track? {
        guard lyricLoop == nil, let next = PlayerNextFooterSelection.position(
            pos, length: order.count, repeat: loopMode, sleepAtEnd: sleep?.isEndOfTrack == true
        ) else { return nil }
        return playlistAllows(order[next]) ? tracks[order[next]] : nil
    }

    /// Хранилище запрашивает снимок перед предварительным расчётом и перед самой очисткой.
    /// Вторая физическая дека может всё ещё проигрывать хвост уже ушедшей строки.
    var protectedCacheKeys: Set<String> {
        var refs = BlendAnalysisHub.shared.activeRefs
        for ref in [current?.ref, nextTrackPreview?.ref, preloaded?.ref, blend.current?.from, blend.current?.to] {
            if let ref { refs.insert(ref) }
        }
        var keys = Set(refs.map(TrackCachePlan.key))
        for item in [player.currentItem, standby.currentItem] {
            if let url = (item?.asset as? AVURLAsset)?.url, url.isFileURL {
                keys.insert(url.deletingPathExtension().lastPathComponent)
            }
        }
        return keys
    }

    /// Играет уже трек автоплея («Авто похожие»), а не твоей очереди — плейлист доиграл.
    var isInAuto: Bool {
        order.indices.contains(pos) && autoIndices.contains(order[pos])
    }

    /// Название источника очереди для плашки: с «Похожее ·», когда играют похожие автоплея.
    var contextLabel: String {
        if inRoom { return t("Комната") }
        let prefix = "friend:"
        let source = contextTitle.hasPrefix(prefix) ? String(contextTitle.dropFirst(prefix.count)) : contextTitle
        let base = source.isEmpty ? t("Очередь") : source
        return isInAuto ? "\(t("Похожее")) · \(base)" : base
    }

    var history: [Track] {
        order.indices.contains(pos) ? order[..<pos].map { tracks[$0] } : []
    }

    /// Локальный транспорт работает только при пустых обеих очередях AVQueuePlayer.
    @ObservationIgnored private var output: RenderOutput?
    @ObservationIgnored private var rendered: RenderDeck?
    @ObservationIgnored private var renderTick: Task<Void, Never>?
    @ObservationIgnored private var renderPreload: Task<Void, Never>?
    @ObservationIgnored private var renderRequest = 0
    @ObservationIgnored private var renderRevision = 0
    @ObservationIgnored private var renderAccountID: String?
    @ObservationIgnored private var plainNext: RenderDeck?
    @ObservationIgnored private var renderTail: RenderDeck?
    @ObservationIgnored private var privateRoute = false
    @ObservationIgnored private weak var markedDeck: RenderDeck?
    private var renderedRate: Float?
    private var renderAdvancing = false

    @ObservationIgnored private var decks = [AVQueuePlayer(), AVQueuePlayer()]
    @ObservationIgnored private var active = 0
    private var player: AVQueuePlayer { decks[active] }
    private var standby: AVQueuePlayer { decks[1 - active] }
    /// Дек, который слышно: при сведении — тот, что громче. Подпись трека на пульте переключается только при передаче.
    fileprivate var audibleDeck: AVQueuePlayer {
        guard blend.isActive, standby.timeControlStatus == .playing, standby.volume > player.volume else { return player }
        return standby
    }

    /// До передачи системный пульт управляет A, даже если B уже громче.
    /// После передачи публикуем B с её собственным временем, включая cue.
    fileprivate var playbackPresentation: PlaybackPresentationSnapshot {
        let autoplay = loadIntent.autoplay && !sessionActivation.interrupted
        if let deck = rendered {
            let value = PlaybackPresentationSnapshot(
                transport: !isPlaying || deck.isPaused ? .paused : deck.fresh ? .playing : .buffering,
                hasOwner: output?.slots[deck.slot] === deck && deck.file.ref == current?.ref,
                failed: deck.stream.failed.load(ordering: .acquiring),
                elapsed: deck.currentTime, heardRate: deck.actualRate, targetRate: effectiveRate)
            return value.selected(autoplay: autoplay, seeking: deck.seeking, fallback: position)
        }
        let item = player.currentItem
        let value = PlaybackPresentationSnapshot(
            transport: LockScreenClock.transport(player.timeControlStatus),
            hasOwner: item != nil && item === currentItem, failed: item?.status == .failed,
            elapsed: item?.currentTime().seconds ?? .nan, heardRate: player.rate, targetRate: effectiveRate)
        return value.selected(autoplay: autoplay, seeking: outputSeekPending != nil, fallback: position)
    }
    @ObservationIgnored private var currentItem: AVPlayerItem?
    /// Настоящая длина YouTube-трека, когда AVPlayer насчитал вдвое больше (`GVideo.trusted`); дальше неё — тишина.
    @ObservationIgnored private var endCap: Double?
    /// Страховка по `endCap` уже сработала для этого прохода трека.
    @ObservationIgnored private var endCapHit = false
    /// Подгруженный следующий: где он (в очереди текущей деки или во второй деке) и что играет.
    private struct Preloaded {
        var pos: Int
        var ref: String
        var item: AVPlayerItem
        var onStandby: Bool
        var quality: String
        var hls: Bool
        /// Играет из резервного сервиса — тост при переходе.
        var via: FallbackVia?
        var preview = false
        /// Второй дек сведения: сбрасывать — через контроллер.
        var forBlend = false
        // A failed/unsupported beatmix can keep its preload for natural end,
        // but must not immediately launch a second conventional fade.
        var withoutOverlap = false
        var blendOwner: PlaybackLegacyOwnership.Handoff?
        var slot: Int
        var editionStamp: EditionStamp? = nil
    }
    @ObservationIgnored private var roomDeck: RoomBlendDeck?
    @ObservationIgnored private var roomEditionStamp: EditionStamp?
    @ObservationIgnored private var preloaded: Preloaded?
    @ObservationIgnored private var preloadLease = PlaybackPreloadLease()
    @ObservationIgnored private var editionPreferenceRevision: UInt64 = 0
    /// Подгрузка следующего не удалась: какой трек и почему — для строки «следующий не подгружен заранее».
    @ObservationIgnored private var preloadFailure: (ref: String, reason: String)?
    /// Фоновая задача на время загрузки трека (Б1): iOS не заморозит процесс, пока ссылка и буфер не готовы.
    @ObservationIgnored private var loadHold: BackgroundHold.Token?
    /// «Авто похожие» / волна не дописались (сеть) — следующая попытка не раньше этого.
    @ObservationIgnored private var topUpRetryAt = Date.distantPast
    /// Подгрузка следующего упала и со свежей ссылкой — следующая попытка не раньше этого (не каждый тик).
    @ObservationIgnored private var deferredWidgetRef: String?
    @ObservationIgnored private var preloadRetryAt = Date.distantPast
    /// Кроссфейд идёт: уходящая дека затихает, текущая нарастает.
    @ObservationIgnored private var outgoing: (deck: AVQueuePlayer, start: Date, span: Double, gain: Double)?
    @ObservationIgnored private var fadeIn: (start: Date, span: Double)?
    @ObservationIgnored private var offlineStop: OfflineQueue.StopOwner?
    private var holdsOfflineStop: Bool {
        guard let currentItem else { return false }
        return offlineStop?.owns(generation: loadToken, item: currentItem) == true
    }
    @ObservationIgnored private var offlineFadeTask: Task<Void, Never>?
    @ObservationIgnored private var naturalEndGate = PlaybackNaturalEndGate()
    @ObservationIgnored private var resolvingTrack: Task<Void, Never>?
    private(set) var soundCloudWidget: SoundCloudWidgetPlayer?
    @ObservationIgnored private var loadToken = 0 {
        didSet {
            if oldValue != loadToken {
                stopSoundCloudWidget()
                endHandoffProbe()
                discardRoomBlend()
                resolvingTrack?.cancel()
                resolvingTrack = nil
                stopLyricLoop()
                equalizer.trackChanged()
            }
        }
    }
    @ObservationIgnored private var traceIdentity = PlaybackTrace.Identity()
    @ObservationIgnored private var traceSequence = 0
    @ObservationIgnored private var currentTrace: PlaybackTrace.Attempt?
    @ObservationIgnored private var traceClockSample: Double?
    @ObservationIgnored private var tracePCMStart: Double = 0
    @ObservationIgnored private var tracePCMDone = false
    @ObservationIgnored private var traceClockAdvanced = false
    @ObservationIgnored private var traceClockCheck: Task<Void, Never>?

    // Independent of AVPlayer's periodic callback. Both it and the tap can stop permanently.
    @ObservationIgnored private var outputTask: Task<Void, Never>?
    @ObservationIgnored private var outputEpoch = 0
    @ObservationIgnored private var outputWindow = 0.0
    @ObservationIgnored private var outputSeekSequence = 0
    private var outputSeekPending: Int?
    @ObservationIgnored private var outputLastPosition: Double?
    @ObservationIgnored private var outputWatch = PlaybackOutputWatch()
    // A listener report is separate from digital samples. Keep one bounded follow-up,
    // tied to an occurrence, a specific native owner and the uninterrupted output route.
    private struct MarkerScope: Equatable, Sendable {
        let marker, op, generation, slot, route: Int
        let owner: ObjectIdentifier
    }
    private struct MarkerSeek: Sendable {
        let scope: MarkerScope
        let ticket: Int
        let started: Double
    }
    @ObservationIgnored private var postMarkerTask: Task<Void, Never>?
    @ObservationIgnored private var pendingPost: (trace: PlaybackTrace.Attempt, scope: MarkerScope, start: Double)?
    @ObservationIgnored private var diagnosticRoute = 0
    @ObservationIgnored private var routeTrace = PlaybackRouteTrace()
    @ObservationIgnored private var routeProbe: Task<Void, Never>?
    @ObservationIgnored private var handoffRouteProbe: Task<Void, Never>?
    @ObservationIgnored private var markerRouteProbe: Task<Void, Never>?
    @ObservationIgnored private var seekProbe: Task<Void, Never>?
    @ObservationIgnored private var markedSeekTicket = 0
    @ObservationIgnored private var markedScope: MarkerScope?
    @ObservationIgnored private var markedOutputGeneration = -1
    @ObservationIgnored private var markedRouteGeneration = -1
    @ObservationIgnored private var markerSequence = 0
    private(set) var soundMarker: Int?
    @ObservationIgnored private weak var markedItem: AVPlayerItem?
    @ObservationIgnored private var markerAttempt: PlaybackTrace.Attempt?

    @ObservationIgnored private var flightStarted: (op: Int, at: Double, flags: Int)?
    @ObservationIgnored private weak var flightOldItem: AVPlayerItem?
    @ObservationIgnored private weak var flightNextItem: AVPlayerItem?
    @ObservationIgnored private var flightOldOp = 0
    @ObservationIgnored private var flightOldHLS = false

    /// The observed deck may be the explicitly linked old deck. Never label it as the new track.
    private func recordFlight(_ trace: PlaybackTrace.Attempt, _ phase: PlaybackFlightPhase,
                              item: AVPlayerItem, deck: BlendPlayerDeck?, hls: Bool, marker: Int = 0,
                              heard: Int = -1, oldOp: Int = 0, owner: AVQueuePlayer? = nil, post: ClosedRange<Double>? = nil) {
        guard trace.id == currentTrace?.id, trace.generation == loadToken else { return }
        let atMs = PlaybackFlight.ms(ProcessInfo.processInfo.systemUptime-trace.start)
        let now = post?.upperBound ?? BlendClock.now()
        let audioPlayer = owner ?? deck?.player ?? player
        let owns = audioPlayer.currentItem === item
        let dsp = !hls && deck?.item === item ? deck?.dsp : nil
        let report = dsp?.pcmFlight(since: (post?.lowerBound ?? now + Double(phase.edges[0])) - 0.1)
        let graphTicks = dsp?.pcmObservation.began
        let graph = graphTicks.flatMap { $0 == 0 ? nil : BlendClock.seconds(ticks: $0) }
        let slot = decks.firstIndex { $0 === audioPlayer } ?? -1
        let session = AVAudioSession.sharedInstance()
        // 0 measured path (not necessarily signal), 1 HLS, 2 missing tap/graph, 3 wrong player ownership.
        let path = !owns ? 3 : hls ? 1 : (item.audioMix == nil || graph == nil) ? 2 : 0
        let state: [PlaybackTrace.Field] = [.init("phase", phase.rawValue), .init("marker", marker),
            .init("heard", heard), .init("oldOp", oldOp), .init("path", path), .init("slot", slot),
            .init("deckSerial", deck?.traceSerial ?? -1), .init("epoch", outputEpoch),
            .init("graphAgeMs", graph.map { PlaybackFlight.ms(now-$0) } ?? -1),
            .init("fenceAgeMs", phase == .retiring || item !== currentItem || outputWindow <= 0 ? -1 : PlaybackFlight.ms(now-outputWindow)),
            .init("seekPending", outputSeekPending != nil), .init("posMs", PlaybackFlight.ms(item.currentTime().seconds)),
            .init("state", audioPlayer.timeControlStatus.rawValue), .init("rateMilli", PlaybackTrace.rateMilli(audioPlayer.rate)),
            .init("volumeMilli", PlaybackTrace.rateMilli(audioPlayer.volume)), .init("muted", audioPlayer.isMuted),
            .init("intent", loadIntent.autoplay), .init("interrupted", sessionActivation.interrupted),
            .init("hold", blendHold), .init("duck", false), .init("ramp", fadeIn != nil || rampStart != nil),
            .init("systemVolumeMilli", PlaybackTrace.rateMilli(session.outputVolume)),
            .init("routeChannels", session.outputNumberOfChannels),
            .init("systemMono", UIAccessibility.isMonoAudioEnabled),
            .init("routeSampleRateHz", Int(min(999999, max(0, session.sampleRate.isFinite ? session.sampleRate : 0)).rounded())),
            .init("routeBufferUsec", PlaybackFlight.ms(session.ioBufferDuration * 1000)),
            .init("routeLatencyUsec", PlaybackFlight.ms(session.outputLatency * 1000)),
            .init("route", fixed: Self.traceRouteFamily(session.currentRoute.outputs.map(\.portType)))]
        let liveSame = graph != nil && report?.liveGraphStartSec == graph
        let live: [PlaybackTrace.Field] = [.init("captureMs", atMs), .init("livePhase", liveSame ? report?.livePhase ?? 0 : 0),
            .init("liveAgeMs", liveSame && (report?.liveEntrySec ?? -1) > 0 ? PlaybackFlight.ms(now-(report?.liveEntrySec ?? now)) : -1)]
        let summary = state + live + Self.traceItem(item)
        // Host state is measured NOW, separately from earlier bins. No backdating flags or title/route UID.
        // Take the immutable observation here; reduction/sorting/text formatting belongs off the
        // main actor and NEVER inside an AV callback or the promotion's critical path.
        let epoch = outputEpoch, serial = deck?.traceSerial ?? -1
        Journal.shared.flight(trace, phase: phase.rawValue, marker: marker, rows: [summary], compact: {
            PlaybackFlight.csv(report, now: now, graph: graph, phase: phase, op: trace.id, gen: trace.generation,
                marker: marker, at: atMs, slot: slot, path: path, serial: serial, epoch: epoch, postStart: post?.lowerBound)
        }) {
            PlaybackFlight.rows(report, now: now, graph: graph, phase: phase,
                context: [.init("phase", phase.rawValue), .init("marker", marker), .init("oldOp", oldOp)])
        }
    }

    private func currentFlight(_ phase: PlaybackFlightPhase, marker: Int = 0, heard: Int = -1, post: ClosedRange<Double>? = nil) {
        guard let trace = currentTrace, let item = currentItem else { return }
        let currentDeck = blendDecks[ObjectIdentifier(item)]
        recordFlight(trace, phase, item: item, deck: currentDeck, hls: isHLS, marker: marker, heard: heard, post: post)
        let peerPhase: PlaybackFlightPhase
        switch phase {
        case .marker: peerPhase = .peerMarker
        case .afterMarker: peerPhase = .peerAfterMarker
        case .outcome: peerPhase = .peerOutcome
        case .export: peerPhase = .peerExport
        default: return
        }
        guard blend.traceActive || outgoing != nil else { return }
        if let currentDeck, currentDeck.player === player, player.currentItem === item,
           let peer = blend.diagnosticPeer(of: currentDeck) as? BlendPlayerDeck,
           peer.item !== item, peer.player === standby, standby.currentItem === peer.item,
           blendDecks[ObjectIdentifier(peer.item)] === peer {
            recordFlight(trace, peerPhase, item: peer.item, deck: peer, hls: peer.hls, marker: marker, heard: heard, post: post)
        } else if let outgoing, let old = flightOldItem, flightNextItem === item,
                  outgoing.deck === standby, standby.currentItem === old, player.currentItem === item {
            recordFlight(trace, peerPhase, item: old, deck: blendDecks[ObjectIdentifier(old)], hls: flightOldHLS,
                         marker: marker, heard: heard, oldOp: flightOldOp, owner: standby, post: post)
        } else {
            // An expected peer is loading, replaced or no longer owned. Never sample an unrelated standby.
            Journal.shared.flight(trace, phase: peerPhase.rawValue, marker: marker, rows: [[
                .init("phase", peerPhase.rawValue), .init("marker", marker), .init("path", 4),
                .init("captureMs", PlaybackFlight.ms(ProcessInfo.processInfo.systemUptime-trace.start))]])
        }
    }

    private func progressFlight(_ trace: PlaybackTrace.Attempt, now: Double) {
        guard var f = flightStarted, f.op == trace.id else { return }
        // Use the existing independent output watchdog. If iOS suspends us, record the actual window
        // once on wake; never manufacture missed checkpoints by replaying multiple stages at one time.
        let age = now - f.at
        let (target, phase): (Int, PlaybackFlightPhase) = age >= 30 ? (7, .late) : age >= 15 ? (3, .middle) : (1, .early)
        guard age >= 2.8, f.flags < target else { return }
        f.flags = target; flightStarted = f
        currentFlight(phase)
    }

    var currentOutputMarker: Int? {
        if renderMarkerCurrent { return soundMarker }
        guard let marker = soundMarker, let markedItem, let attempt = markerAttempt, attempt.id == currentTrace?.id,
              attempt.generation == loadToken, markedItem === currentItem, markedItem === player.currentItem else { return nil }
        return marker
    }

    private func stopOutputWatch() {
        outputTask?.cancel()
        outputTask = nil
        outputEpoch &+= 1
        outputWindow = BlendClock.now()
        outputLastPosition = nil
        outputWatch = PlaybackOutputWatch()
    }

    private func armOutputWatch() {
        stopOutputWatch()
        guard let trace = currentTrace, trace.generation == loadToken, let item = currentItem,
              player.currentItem === item, loadIntent.autoplay, !sessionActivation.interrupted, !queueEnded else { return }
        let epoch = outputEpoch, slot = active, began = BlendClock.now()
        outputWindow = began
        outputLastPosition = item.currentTime().seconds
        outputTask = Task { [weak self, weak item] in
            defer { if self?.outputEpoch == epoch { self?.outputTask = nil } }
            while !Task.isCancelled {
                let before = BlendClock.now()
                let delay = PlaybackOutputWatch.delay(before - began, background: UIApplication.shared.applicationState == .background)
                do { try await Task.sleep(nanoseconds: UInt64(delay * 1_000_000_000)) } catch { return }
                guard let self, let item, self.outputEpoch == epoch, self.currentTrace?.id == trace.id,
                      self.loadToken == trace.generation, self.active == slot, self.currentItem === item,
                      self.player.currentItem === item, self.loadIntent.autoplay, !self.queueEnded,
                      !self.sessionActivation.interrupted else { return }
                let now = BlendClock.now()
                self.noteOutput(trace, item: item, now: now, delayed: now - before > delay + 2)
                self.progressFlight(trace, now: now)
            }
        }
    }

    // Observe the existing exact seek; never start playback or introduce a second seek. Route/resume can rearm
    // while it is outstanding. Keep polling, but suppress every pre-completion block in that interval.
    @discardableResult
    private func seekWatchingOutput(to time: CMTime, item: AVPlayerItem, generation: Int, slot: Int, mark: MarkerSeek? = nil) -> Bool {
        // AVQueuePlayer may already have advanced natively, or still retain the previous item
        // while the requested track resolves. Never seek whichever item happens to be current.
        guard loadToken == generation, active == slot, currentItem === item,
              decks[slot].currentItem === item else { return false }
        outputSeekSequence &+= 1
        let ticket = outputSeekSequence, owner = ObjectIdentifier(item)
        outputSeekPending = ticket
        armOutputWatch()
        recordItemSeek(ticket, target: time, finished: nil)
        // AVPlayerItem's exact seek remains bound to this item even if the native queue advances
        // immediately after the ownership check. The optional handoff probe uses this same ownership guard.
        item.seek(to: time, toleranceBefore: .zero, toleranceAfter: .zero) { [weak self] finished in
            Task { @MainActor [weak self] in
                guard let self, self.outputSeekPending == ticket, self.loadToken == generation, self.active == slot,
                      let current = self.currentItem, ObjectIdentifier(current) == owner,
                      self.decks[slot].currentItem === current else { return }
                self.outputSeekPending = nil
                self.finishMarkedSeek(mark, finished: finished)
                let actual = current.currentTime().seconds
                if actual.isFinite, actual >= 0 { self.position = actual }
                if self.sleep?.isEndOfTrack == true { self.updateFades() }
                self.nowPlaying.update()
                // Finished OR cancelled: only evidence captured after this callback can describe current output.
                self.armOutputWatch()
                self.recordItemSeek(ticket, target: time, finished: finished)
            }
        }
        return true
    }

    private func noteOutput(_ trace: PlaybackTrace.Attempt, item: AVPlayerItem, now: Double,
                            delayed: Bool = false, explicit: StaticString? = nil, extra: [PlaybackTrace.Field] = []) {
        guard trace.id == currentTrace?.id, trace.generation == loadToken, item === currentItem else { return }
        let deck = blendDecks[ObjectIdentifier(item)]
        let obs = deck?.dsp.pcmObservation
        let validAt = obs.flatMap { $0.block > 0 ? BlendClock.seconds(ticks: $0.block) : nil }
        let invalidAt = obs.flatMap { $0.lastBad > 0 ? BlendClock.seconds(ticks: $0.lastBad) : nil }
        let scope = PlaybackOutputWatch.scope(validAt: validAt, invalidAt: invalidAt, after: outputWindow,
                                               seeking: outputSeekPending != nil)
        let age = validAt.map { Int(min(999_999_999, max(0, now - $0) * 1000)) }
        // Never label levels from the previous epoch, or the last good block before a malformed callback, as current.
        let measured = scope == .current && age.map(PlaybackOutputWatch.isFresh) == true ? obs : nil
        let input = PlaybackOutputWatch.db(measured?.inputPeak), output = PlaybackOutputWatch.db(measured?.outputPeak)
        let system = AVAudioSession.sharedInstance()
        let owns = player.currentItem === item && deck?.player === player
        let sleepGain = sleep?.factor(now: Date(), position: currentSeconds(), duration: duration) ?? 1
        let elapsed = now - outputWindow
        let expected = player.currentItem === item && loadIntent.autoplay && !queueEnded && !holdsOfflineStop &&
            !sessionActivation.interrupted && player.timeControlStatus == .playing && !player.isMuted && player.volume > 0 &&
            sleepGain >= 1 && recapGain >= 1 && !blendHold && fadeIn == nil && rampStart == nil
        let state = PlaybackOutputWatch.classify(expected: expected, hls: isHLS, hasTap: owns && item.audioMix != nil,
            delayed: delayed, window: elapsed, ageMs: age, scope: scope,
            input: input, output: output)
        let position = item.currentTime().seconds
        func ms(_ v: Double?) -> Int { v.flatMap { $0.isFinite ? Int(max(-999_999_999, min(999_999_999, $0 * 1000))) : nil } ?? -1 }
        let delta = outputLastPosition.map { position - $0 }
        if explicit == nil { outputLastPosition = position }
        if explicit == nil, routeTrace.heartbeat(at: now) { recordRoute("monitor", priority: 0) }
        guard let event = explicit ?? outputWatch.event(state, elapsed: elapsed) else { return }
        // Only fixed route families and anonymous process-local IDs, never UID/name, URLs or PCM samples.
        let ports = system.currentRoute.outputs.map(\.portType)
        let route = Self.traceRouteFamily(ports)
        var fields: [PlaybackTrace.Field] = [.init("backend", fixed: "avplayer"), .init("condition", output: state), .init("sampleScope", scope: scope), .init("epoch", outputEpoch),
            .init("slot", active), .init("owner", owns), .init("hasMix", item.audioMix != nil), .init("hls", isHLS),
            .init("posMs", ms(position)), .init("deltaMs", ms(delta)), .init("state", player.timeControlStatus.rawValue),
            .init("rateMilli", PlaybackTrace.rateMilli(player.rate)), .init("defaultRateMilli", PlaybackTrace.rateMilli(player.defaultRate)),
            .init("volumeMilli", PlaybackTrace.rateMilli(player.volume)), .init("muted", player.isMuted), .init("intent", loadIntent.autoplay)]
        func flag(_ v: Bool?) -> Int { v.map { $0 ? 1 : 0 } ?? -1 }
        fields.append(.init("sampleAgeMs", age ?? -1))
        fields.append(.init("validBlocks", obs?.validBlocks ?? 0))
        fields.append(.init("badBlocks", obs?.badBlocks ?? 0))
        fields.append(.init("prepares", obs?.prepares ?? 0))
        fields.append(.init("unprepares", obs?.unprepares ?? 0))
        fields.append(.init("inDb", input ?? -999))
        fields.append(.init("outDb", output ?? -999))
        fields.append(.init("in", flag(measured?.inputSignal)))
        fields.append(.init("out", flag(measured?.outputSignal)))
        fields.append(.init("dipMilli", PlaybackTrace.rateMilli(measured?.appliedDip)))
        fields.append(.init("program", flag(measured?.programActive)))
        fields.append(.init("fxMask", measured?.effectsMask ?? -1))
        fields.append(.init("itemOwner", player.currentItem === item))
        // Inspect only at emitted milestones, on the main actor. No gain changes, KVO or microphone.
        let audio = item.tracks.filter { $0.assetTrack?.mediaType == .audio }
        let enabled = audio.filter(\.isEnabled)
        let tapped = (item.audioMix?.inputParameters ?? []).filter { $0.audioTapProcessor != nil }
        let enabledIDs = Set(enabled.compactMap { $0.assetTrack?.trackID })
        fields += [.init("deckSerial", deck?.traceSerial ?? -1), .init("audioTracks", audio.count),
            .init("enabledAudio", enabled.count), .init("tappedTracks", tapped.count),
            .init("tappedEnabled", tapped.filter { enabledIDs.contains($0.trackID) }.count),
            .init("externalPlayback", player.isExternalPlaybackActive), .init("categoryPlayback", system.category == .playback),
            .init("modeDefault", system.mode == .default), .init("routeLatencyMs", ms(system.outputLatency)),
            .init("secondaryHint", system.secondaryAudioShouldBeSilencedHint)]
        if let sourceMs = measured?.mediaStartMs, sourceMs.isFinite, position.isFinite, abs(sourceMs) < 999_999_999 {
            fields += [.init("tapSourceMs", Int(sourceMs)), .init("tapMinusItemMs", ms(sourceMs / 1000 - position))]
        }
        fields += [.init("route", fixed: route), .init("channels", system.outputNumberOfChannels),
            .init("systemVolumeMilli", PlaybackTrace.rateMilli(system.outputVolume)), .init("sessionPrepared", sessionActivation.ready),
            .init("interrupted", sessionActivation.interrupted), .init("sleepMilli", ms(sleepGain)), .init("recapMilli", ms(recapGain)),
            .init("ramp", rampStart != nil || fadeIn != nil), .init("duck", false), .init("hold", blendHold)]
        Journal.shared.trace(trace, event, fields + Self.traceItem(item) + extra)
        switch event.description {
        case "output.marker": recordRoute("marker", extra, priority: 4, pin: true, logs: true)
        case "output.attached": recordRoute("handoff", priority: 3)
        case "output.outcome": recordRoute("outcome", extra, priority: 3, logs: true)
        case "output.post_marker": recordRoute("postMarker", extra, priority: 2)
        default: break
        }
    }

    nonisolated private static func traceRouteFamily(_ ports: [AVAudioSession.Port]) -> StaticString {
        if ports.contains(.bluetoothA2DP) { return "a2dp" }
        else if ports.contains(.bluetoothHFP) { return "hfp" }
        else if ports.contains(.bluetoothLE) { return "bt_le" }
        else if ports.contains(.airPlay) { return "airplay" }
        else if ports.contains(.builtInSpeaker) { return "speaker" }
        else if ports.contains(.builtInReceiver) { return "receiver" }
        else if ports.contains(.headphones) { return "headphones" }
        else { return ports.isEmpty ? "none" : "other" }
    }

    private func outputSnapshot(_ stage: StaticString, _ fields: [PlaybackTrace.Field] = []) {
        guard let trace = currentTrace, let item = currentItem else { return }
        noteOutput(trace, item: item, now: BlendClock.now(), explicit: stage, extra: fields)
    }

    private func markerScope(_ id: Int) -> MarkerScope? {
        guard id == markerSequence, let trace = currentTrace, trace.generation == loadToken else { return nil }
        if let deck = rendered, output?.slots[deck.slot] === deck {
            return .init(marker: id, op: trace.id, generation: loadToken, slot: deck.slot,
                         route: diagnosticRoute, owner: ObjectIdentifier(deck))
        }
        guard rendered == nil, let item = currentItem, player.currentItem === item else { return nil }
        return .init(marker: id, op: trace.id, generation: loadToken, slot: active,
                     route: diagnosticRoute, owner: ObjectIdentifier(item))
    }

    private func cancelMarkerWindow(_ reason: StaticString = "owner_changed") {
        if let pendingPost {
            Journal.shared.trace(pendingPost.trace, "output.post_missed", [.init("marker", pendingPost.scope.marker),
                .init("reason", fixed: reason), .init("sinceMarkMs", PlaybackFlight.ms(BlendClock.now() - pendingPost.start))])
        }
        pendingPost = nil
        postMarkerTask?.cancel()
        postMarkerTask = nil
        markerRouteProbe?.cancel()
        markerRouteProbe = nil
        markedScope = nil
    }

    /// В уведомлении currentRoute уже новый. Последний периодический замер сохраняет
    /// состояние до события, а willHandle снимается перед действиями приложения.
    private func recordRoute(_ stage: StaticString, _ extra: [PlaybackTrace.Field] = [],
                             priority: Int = 1, pin: Bool = false, logs: Bool = false) {
        let system = AVAudioSession.sharedInstance(), now = BlendClock.now()
        var fields: [PlaybackTrace.Field] = [.init("routeGeneration", routeTrace.generation),
            .init("op", currentTrace?.id ?? 0), .init("gen", loadToken), .init("epoch", outputEpoch),
            .init("route", fixed: Self.traceRouteFamily(system.currentRoute.outputs.map(\.portType))),
            .init("ready", sessionActivation.ready), .init("interrupted", sessionActivation.interrupted),
            .init("active", active), .init("blend", blend.isActive), .init("hold", blendHold),
            .init("promoted", blendPromoted), .init(blendID: blend.traceActive ? blend.traceId : ""),
            .init("seeking", outputSeekPending != nil), .init("render", rendered != nil)]
        fields += extra + PlaybackRouteTrace.session(system)
        for (slot, deck) in decks.enumerated() {
            let item = deck.currentItem
            fields += routeTrace.deck(slot: slot, player: deck, item: item,
                wrapper: item.flatMap { blendDecks[ObjectIdentifier($0)] },
                primary: currentItem, preload: preloaded?.item, now: now, logs: logs)
        }
        // Бесшовная подгрузка может быть второй записью в той же очереди.
        if let next = preloaded?.item, !decks.contains(where: { $0.currentItem === next }) {
            let id = routeTrace.identify(next)
            fields += [.init("queued", id.id), .init("queuedBorn", id.created),
                       .init("queuedPrepared", id.prepared), .init("queuedState", next.status.rawValue)]
        }
        Journal.shared.route(stage, fields, priority: priority, pin: pin)
    }

    private func recordRelease(_ deck: BlendPlayerDeck, slot: Int) {
        let fields = routeTrace.deck(slot: slot, player: deck.player, item: deck.item, wrapper: deck,
            primary: currentItem, preload: preloaded?.item, now: BlendClock.now(), logs: false)
        Journal.shared.route("deck.released", [.init("routeGeneration", routeTrace.generation),
            .init("op", currentTrace?.id ?? 0), .init(blendID: blend.traceId)] + fields, priority: 2, pin: false)
    }

    private func beginRouteChange(_ reason: AVAudioSession.RouteChangeReason?, previous: StaticString?) -> Int {
        routeProbe?.cancel()
        routeTrace.change(at: BlendClock.now())
        let generation = routeTrace.generation
        recordRoute("willHandle", [.init("reason", Int(reason?.rawValue ?? 0)),
            .init("previous", fixed: previous ?? "unknown")], priority: 3)
        return generation
    }

    private func routeDidChange(_ generation: Int) {
        guard routeTrace.generation == generation else { return }
        recordRoute("didHandle", priority: 2)
        let start = routeTrace.changedAt
        routeProbe = Task { [weak self] in
            var previous = 0
            for target in PlaybackRouteTrace.checkpoints where target > previous {
                let remaining = Double(target) / 1000 - (BlendClock.now() - start)
                if remaining > 0 {
                    do { try await Task.sleep(nanoseconds: UInt64(remaining * 1e9)) } catch { return }
                }
                guard !Task.isCancelled, let self, self.routeTrace.generation == generation else { return }
                let elapsed = PlaybackFlight.ms(BlendClock.now() - start)
                guard let point = PlaybackRouteTrace.nextPoint(after: previous, elapsed: elapsed) else { continue }
                self.recordRoute("routeProbe", [.init("targetMs", point), .init("elapsedMs", elapsed)])
                previous = point
            }
        }
    }

    /// Bounded burst around the handoff even if iOS reports no route change. No audio-thread work.
    /// A delayed wake is one observation at the last reached checkpoint, never fabricated samples.
    private func armHandoffRouteProbe(_ trace: PlaybackTrace.Attempt, item: AVPlayerItem) {
        handoffRouteProbe?.cancel()
        let start = BlendClock.now(), slot = active, route = routeTrace.generation
        handoffRouteProbe = Task { [weak self, weak item] in
            var previous = 0
            for target in PlaybackRouteTrace.checkpoints where target > previous {
                let remaining = Double(target) / 1000 - (BlendClock.now() - start)
                if remaining > 0 {
                    do { try await Task.sleep(nanoseconds: UInt64(remaining * 1e9)) } catch { return }
                }
                guard !Task.isCancelled, let self, let item, self.loadToken == trace.generation,
                      self.currentTrace?.id == trace.id, self.active == slot, self.currentItem === item,
                      self.player.currentItem === item, self.routeTrace.generation == route else { return }
                let elapsed = PlaybackFlight.ms(BlendClock.now() - start)
                guard let point = PlaybackRouteTrace.nextPoint(after: previous, elapsed: elapsed) else { continue }
                self.recordRoute("handoff.probe", [.init("targetMs", point), .init("elapsedMs", elapsed)], priority: 2)
                previous = point
            }
        }
    }

    private func armMarkerRouteProbe(_ scope: MarkerScope, start: Double) {
        markerRouteProbe?.cancel()
        markerRouteProbe = Task { [weak self] in
            var previous = 0
            for target in PlaybackRouteTrace.checkpoints where target > previous {
                let remaining = Double(target) / 1000 - (BlendClock.now() - start)
                if remaining > 0 {
                    do { try await Task.sleep(nanoseconds: UInt64(remaining * 1e9)) } catch { return }
                }
                guard !Task.isCancelled, let self, self.soundMarker == scope.marker,
                      self.markedScope == scope, self.markerScope(scope.marker) == scope else { return }
                let elapsed = PlaybackFlight.ms(BlendClock.now() - start)
                guard let point = PlaybackRouteTrace.nextPoint(after: previous, elapsed: elapsed) else { continue }
                let fields: [PlaybackTrace.Field] = [.init("marker", scope.marker), .init("targetMs", point), .init("elapsedMs", elapsed)]
                self.recordRoute("marker.probe", fields, priority: 3)
                if self.rendered != nil { self.renderSnapshot("output.marker_probe", marker: scope.marker, extra: Array(fields.dropFirst())) }
                previous = point
            }
        }
    }

    private func invalidateMarkerRoute(_ reason: StaticString = "route_changed") {
        diagnosticRoute &+= 1
        cancelMarkerWindow(reason)
    }

    private func scheduleMarkerWindow() {
        cancelMarkerWindow("new_marker")
        guard let trace = currentTrace, let scope = markerScope(markerSequence) else { return }
        markedScope = scope
        markedOutputGeneration = diagnosticRoute
        markedRouteGeneration = routeTrace.generation
        let start = BlendClock.now()
        pendingPost = (trace, scope, start)
        armMarkerRouteProbe(scope, start: start)
        postMarkerTask = Task { [weak self] in
            do { try await Task.sleep(nanoseconds: 2_000_000_000) } catch { return }
            guard !Task.isCancelled else { return }
            self?.captureMarkerWindow(scope, start: start, now: BlendClock.now())
        }
    }

    private func captureMarkerWindow(_ scope: MarkerScope, start: Double, now: Double) {
        guard pendingPost?.scope == scope else { return }
        guard markedScope == scope, markerScope(scope.marker) == scope, let trace = currentTrace else {
            cancelMarkerWindow("owner_changed")
            return
        }
        pendingPost = nil
        let elapsed = now - start
        // Suspension is a gap, not a 2-second post-incident measurement.
        guard (2...3).contains(elapsed) else {
            Journal.shared.trace(trace, "output.post_missed", [.init("marker", scope.marker), .init("reason", fixed: "late_wake"), .init("sinceMarkMs", PlaybackFlight.ms(elapsed))])
            return
        }
        let delta = PlaybackTrace.Field("sinceMarkMs", PlaybackFlight.ms(elapsed))
        if rendered != nil {
            renderSnapshot("output.post_marker", marker: scope.marker, extra: [delta])
            renderMarkerFlight(.afterMarker, marker: scope.marker)
        } else {
            currentFlight(.afterMarker, marker: scope.marker, post: start...now)
            outputSnapshot("output.post_marker", [.init("marker", scope.marker), delta])
        }
    }

    private func recordItemSeek(_ ticket: Int, target: CMTime, finished: Bool?) {
        let stage: StaticString = finished == nil ? "item.seek" : "item.seekReply"
        recordRoute(stage, [.init("seekId", ticket), .init("toMs", PlaybackFlight.ms(target.seconds)),
            .init("finished", finished.map { $0 ? 1 : 0 } ?? -1)])
    }

    private func beginMarkedSeek() -> MarkerSeek? {
        guard let id = currentOutputMarker, let scope = markerScope(id),
              let trace = currentTrace else { return nil }
        // Новый явный запрос измеряется на текущем выходе. Старое окно не возобновляем.
        if markedScope == nil, diagnosticRoute != markedOutputGeneration { markedScope = scope }
        guard markedScope == scope else { return nil }
        markedSeekTicket &+= 1
        let seek = MarkerSeek(scope: scope, ticket: markedSeekTicket, started: BlendClock.now())
        recordRoute("seek.begin", [.init("marker", id), .init("ticket", seek.ticket),
            .init("markRoute", markedRouteGeneration), .init("sameRoute", markedRouteGeneration == routeTrace.generation)], priority: 2)
        seekProbe?.cancel()
        seekProbe = Task { [weak self] in
            var previous = 0
            for target in PlaybackRouteTrace.checkpoints where target > previous {
                let remaining = Double(target) / 1000 - (BlendClock.now() - seek.started)
                if remaining > 0 {
                    do { try await Task.sleep(nanoseconds: UInt64(remaining * 1e9)) } catch { return }
                }
                guard let self, !Task.isCancelled, self.markedSeekTicket == seek.ticket,
                      self.markerScope(id) == scope, self.outputSeekPending != nil else { return }
                let elapsed = PlaybackFlight.ms(BlendClock.now() - seek.started)
                guard let point = PlaybackRouteTrace.nextPoint(after: previous, elapsed: elapsed) else { continue }
                self.recordRoute("seek.pending", [.init("marker", id), .init("ticket", seek.ticket),
                    .init("targetMs", point), .init("elapsedMs", elapsed)], priority: 2)
                previous = point
            }
        }
        Journal.shared.trace(trace, "output.seek_begin", [.init("marker", id), .init("ticket", seek.ticket)])
        return seek
    }

    private func finishMarkedSeek(_ seek: MarkerSeek?, finished: Bool) {
        guard let seek, seek.ticket == markedSeekTicket, markedScope == seek.scope,
              markerScope(seek.scope.marker) == seek.scope, let trace = currentTrace else { return }
        seekProbe?.cancel()
        recordRoute("seek.end", [.init("marker", seek.scope.marker), .init("ticket", seek.ticket),
                                .init("finished", finished)], priority: 2)
        let completedAt = BlendClock.now()
        seekProbe = Task { [weak self] in
            var previous = 0
            for target in PlaybackRouteTrace.checkpoints where target > previous {
                let remaining = Double(target) / 1000 - (BlendClock.now() - completedAt)
                if remaining > 0 {
                    do { try await Task.sleep(nanoseconds: UInt64(remaining * 1e9)) } catch { return }
                }
                guard let self, !Task.isCancelled, self.markedSeekTicket == seek.ticket,
                      self.markerScope(seek.scope.marker) == seek.scope, self.outputSeekPending == nil else { return }
                let elapsed = PlaybackFlight.ms(BlendClock.now() - completedAt)
                guard let point = PlaybackRouteTrace.nextPoint(after: previous, elapsed: elapsed) else { continue }
                self.recordRoute("seek.after", [.init("marker", seek.scope.marker), .init("ticket", seek.ticket),
                    .init("targetMs", point), .init("elapsedMs", elapsed),
                    .init("sinceBeginMs", PlaybackFlight.ms(BlendClock.now() - seek.started))], priority: 3)
                previous = point
            }
        }
        Journal.shared.trace(trace, "output.seek_complete", [.init("marker", seek.scope.marker), .init("ticket", seek.ticket),
            .init("finished", finished), .init("seekMs", PlaybackFlight.ms(BlendClock.now() - seek.started))])
    }

    @discardableResult
    func markMissingSound() -> Bool {
        if let marker = markRender() { return marker }
        guard let trace = currentTrace, trace.generation == loadToken, let item = currentItem, player.currentItem === item else { return false }
        markerSequence &+= 1
        markerAttempt = trace
        markedItem = item
        soundMarker = markerSequence
        currentFlight(.marker, marker: markerSequence)
        outputSnapshot("output.marker", [.init("marker", markerSequence)])
        scheduleMarkerWindow()
        return true
    }

    // Exact-position seek only on a separate, explicit tap; never play/pause/reload on a marker or timeout.
    func retryMarkedOutput() {
        guard canRetryMarkedOutput else { return }
        seek(to: currentSeconds())
    }

    var canRetryMarkedOutput: Bool {
        if renderMarkerCurrent { return isPlaying && !playbackBlocked && !sessionActivation.interrupted }
        guard currentOutputMarker != nil, let item = currentItem, let trace = markerAttempt else { return false }
        return trace.id == currentTrace?.id && trace.generation == loadToken && player.currentItem === item &&
               item.status == .readyToPlay && loadIntent.autoplay && !sessionActivation.interrupted && !inRoom &&
               !playbackBlocked && !holdsOfflineStop && !queueEnded && duration > 0 && player.timeControlStatus == .playing
    }

    func reportMarkedOutput(heard: Bool?) {
        if reportRender(heard) { return }
        guard let trace = markerAttempt, let mark = soundMarker else { return }
        // The sheet can outlive the track. Never attach a different item's output to this answer.
        let nowOp = currentTrace?.generation == loadToken ? (currentTrace?.id ?? 0) : 0
        let sameItem = markedItem != nil && markedItem === currentItem && markedItem === player.currentItem
        let fields: [PlaybackTrace.Field] = [.init("marker", mark), .init("markOp", trace.id),
            .init("sameItem", sameItem), .init("nowOp", nowOp), .init("heard", heard.map { $0 ? 1 : 0 } ?? -1),
            .init("markRoute", markedRouteGeneration), .init("sameRoute", markedRouteGeneration == routeTrace.generation),
            .init("uninterrupted", markedOutputGeneration == diagnosticRoute)]
        if nowOp == trace.id, sameItem, let item = markedItem {
            currentFlight(.outcome, marker: mark, heard: heard.map { $0 ? 1 : 0 } ?? -1)
            noteOutput(trace, item: item, now: BlendClock.now(), explicit: "output.outcome", extra: fields)
        } else {
            Journal.shared.trace(trace, "output.outcome", fields)
        }
        markerAttempt = nil
        markedItem = nil
        soundMarker = nil
    }

    private func logMarkedAction(_ action: StaticString) {
        guard let trace = markerAttempt, let mark = soundMarker else { return }
        recordRoute("action", [.init("marker", mark), .init("action", fixed: action),
                               .init("first", routeTrace.firstAction(mark))], priority: 2)
        Journal.shared.trace(trace, "output.action", [.init("marker", mark), .init("action", fixed: action),
            .init("nowOp", currentTrace?.id ?? 0)])
    }

    private func traceAttempt(_ lane: PlaybackTrace.Lane, ref: String) -> PlaybackTrace.Attempt {
        traceSequence += 1
        return .init(id: traceSequence, track: traceIdentity.number(ref), generation: loadToken,
                     lane: lane, start: ProcessInfo.processInfo.systemUptime)
    }

    private func beginClockTrace(_ attempt: PlaybackTrace.Attempt) {
        cancelMarkerWindow()
        outputSeekPending = nil // a completion for the previous item cannot rearm this generation
        stopOutputWatch()
        traceClockCheck?.cancel()
        currentTrace = attempt
        tracePCMStart = BlendClock.now()
        tracePCMDone = false
        traceClockSample = nil
        traceClockAdvanced = false
    }

    /// One diagnostic sample, never restarts audio or treats clock movement as proof of audibility.
    private func expectClock(_ trace: PlaybackTrace.Attempt) {
        traceClockCheck?.cancel()
        traceClockCheck = Task { [weak self] in
            do { try await Task.sleep(nanoseconds: 3_000_000_000) } catch { return }
            guard let self, self.currentTrace?.id == trace.id, self.loadToken == trace.generation,
                  self.loadIntent.autoplay else { return }
            let state: [PlaybackTrace.Field] = [.init("state", self.player.timeControlStatus.rawValue),
                .init("muted", self.player.isMuted), .init("zeroVolume", self.player.volume == 0)]
            if !self.traceClockAdvanced {
                Journal.shared.trace(trace, "clock.not_observed", state + Self.traceItem(self.player.currentItem))
            }
            if !self.tracePCMDone && !self.isHLS {
                Journal.shared.trace(trace, "pcm.not_observed", state + Self.traceItem(self.player.currentItem))
            }
        }
    }

    private func traceProgress(_ time: CMTime, on deck: Int) {
        guard !traceClockAdvanced || !tracePCMDone, let trace = currentTrace, trace.generation == loadToken, deck == active,
              let item = currentItem, player.currentItem === item else { return }
        if !tracePCMDone {
            let at = BlendClock.now()
            if isHLS {
                tracePCMDone = true
                Journal.shared.trace(trace, "pcm.unavailable", [.init("source", fixed: "hls")])
            } else if let stamp = blendDecks[ObjectIdentifier(item)]?.dsp.latestPCMBlock, stamp > 0 {
                // Latest actual rendered block, observed on the existing periodic callback. Not a speaker/mic measurement.
                let blockAt = BlendClock.seconds(ticks: stamp)
                if blockAt >= tracePCMStart, (0...0.25).contains(at - blockAt) {
                    tracePCMDone = true
                    Journal.shared.trace(trace, "pcm.observed", [.init("deck", deck), .init("sampleAgeMs", Int((at - blockAt) * 1000)),
                        .init("rateMilli", PlaybackTrace.rateMilli(player.rate)), .init("zeroVolume", player.volume == 0)])
                }
            }
        }
        guard !traceClockAdvanced, player.timeControlStatus == .playing, time.seconds.isFinite else { return }
        if let previous = traceClockSample, time.seconds > previous, time.seconds - previous < 1 {
            traceClockAdvanced = true
            Journal.shared.trace(trace, "clock.advanced", Self.traceItem(item))
        }
        traceClockSample = time.seconds
    }

    private static func traceItem(_ item: AVPlayerItem?) -> [PlaybackTrace.Field] {
        guard let item else { return [.init("item", fixed: "none")] }
        let current = item.currentTime()
        let ahead = item.loadedTimeRanges.lazy.map { $0.timeRangeValue }.first(where: { CMTimeRangeContainsTime($0, time: current) })
            .map { CMTimeSubtract(CMTimeRangeGetEnd($0), current).seconds }
        return [.init("bufferAheadMs", ahead.flatMap { $0.isFinite ? Int(max(0, min(86_400, $0)) * 1000) : nil } ?? -1),
                .init("pitchMode", fixed: item.audioTimePitchAlgorithm == .varispeed ? "varispeed" : "time_domain"),
                .init("itemStatus", item.status.rawValue), .init("empty", item.isPlaybackBufferEmpty),
                .init("keepUp", item.isPlaybackLikelyToKeepUp), .init("ranges", item.loadedTimeRanges.count)]
    }

    private static func traceError(_ error: Error?) -> [PlaybackTrace.Field] {
        let status = (error as? APIError)?.status ?? (error as? ServiceError)?.httpStatus
        return PlaybackTrace.failure(error, http: status)
    }

    private static func traceSource(_ playable: MusicCore.Playable) -> [PlaybackTrace.Field] {
        let kind: StaticString
        switch playable.source {
        case .file(let url, _): kind = url.isFileURL ? "local" : "file"
        case .hls: kind = "hls"
        }
        return [.init("source", fixed: kind), .init("via", tag: playable.via?.service.rawValue),
                .init("why", tag: playable.via?.reason.rawValue),
                .init("ymEdition", playable.via?.from == .ym && playable.via?.service == .ym)]
    }

    /// Берём только источник звучащей деки. Файл из библиотеки с тем же ref
    /// не является источником, если сейчас играет поток или подготавливается другой item.
    func timelineWaveformSource() -> (url: URL, authorization: DownloadStore.SingleOutputAuthorization?)? {
        guard !isLoading, !isHLS, duration > 0, let ref = current?.ref else { return nil }
        if let rendered { return rendered.file.ref == ref ? (rendered.file.url, rendered.file) : nil }
        guard let item = currentItem, item === player.currentItem, item.status == .readyToPlay,
              provisionalItem == nil, let url = (item.asset as? AVURLAsset)?.url, url.isFileURL else { return nil }
        return (url, nil)
    }

    /// Даже повторный запуск того же ref не принимает жест предыдущей загрузки.
    var timelineGeneration: Int { loadToken }
    @ObservationIgnored private var loadIntent: PlaybackLoadIntent = .paused {
        didSet { if loadIntent.autoplay, stereoCheck.running { stereoCheck.stop() } }
    }
    @ObservationIgnored private var retried = false
    /// Третья попытка: поток не открылся и со свежей ссылкой — берём попроще (mp3 вместо FLAC, SC без двойника).
    @ObservationIgnored private var safeRetried = false
    @ObservationIgnored private var safeNext = false
    /// Четвёртая попытка: свой поток не открылся и попроще — тот же трек из резервного сервиса.
    @ObservationIgnored private var brokenTried = false
    @ObservationIgnored private var brokenNext = false
    /// Сколько треков подряд не открылось: прошли всю очередь — стоп, а не круг мгновенных сбоев
    /// (очередь из одних треков Spotify при «повторять всё»).
    @ObservationIgnored private var failStreak = 0
    @ObservationIgnored private var failedListening = false
    @ObservationIgnored private var itemStatus: AnyCancellable?
    @ObservationIgnored private var sessionSignals: [AnyCancellable] = []
    @ObservationIgnored private var timeControls: [Int: AnyCancellable] = [:]
    @ObservationIgnored private var timeObservers: [Int: Any] = [:]
    @ObservationIgnored private var observers: [NSObjectProtocol] = []
    private let sessionActivation = PlaybackSessionActivation()
    @ObservationIgnored private lazy var nowPlaying = NowPlaying(engine: self)
    /// Номер очереди: «Авто похожие» не дописывают в очередь, которую уже заменили.
    @ObservationIgnored private var queueId = 0 {
        didSet {
            queueMarks = QueueMarks()
            stopAutoplayRequest()
            if let tempoRefill, tempoRefill.queue != queueId { clearTempoRefill() }
        }
    }
    /// Ручная правка списка должна пережить запоздавший старт подбора. Обычная догрузка, пауза и seek сюда не входят.
    @ObservationIgnored private var tempoQueueRevision: UInt64 = 0
    @ObservationIgnored private var autoplayTask: Task<Void, Never>?
    @ObservationIgnored private var autoplayEnabled: Bool?
    private var autoplayLoading: Bool { autoplayTask != nil }
    /// Очередь, для которой похожих не нашлось, — не долбить сервис, пока она не изменится.
    @ObservationIgnored private var deadQueue = ""
    // Собирается функцией со всеми аргументами явно: Swift 6.1 падал в SILGen на ленивом инициализаторе с умолчаниями
    // `MyWave.init` (CI 4537cf9).
    @ObservationIgnored private lazy var wave: MyWave = makeWave()
    @ObservationIgnored private var waveMoreSource: MyWave?
    private var waveMoreLoading: Bool { waveMoreSource.map { $0 === wave } ?? false }

    private func makeWave() -> MyWave {
        let log: WaveEventLog? = WaveEventLog.shared
        let telemetry: TelemetryLive? = TelemetryLive.shared
        let wave = MyWave(source: MusicCore.shared, library: LibraryStore.shared, history: PlayHistory.shared, log: log,
                          telemetry: telemetry, random: { Double.random(in: 0 ..< 1) })
        wave.sourceChoice = .shared
        return wave
    }
    /// «Прогулка» от исполнителя (`ArtistWalkFeed`): пока не nil, конец очереди добирает она, а не «Авто похожие».
    @ObservationIgnored private var walk: ArtistWalkFeed?
    @ObservationIgnored private var walkMoreLoading = false
    /// Сколько реально прослушано у текущего трека (мс) — для истории и сигналов волны.
    @ObservationIgnored private var listenedMs: Double = 0
    // Незавершённое прослушивание не переходит в другой профиль даже при сохранённой очереди.
    private var privacy = PlaybackPrivacy(PrivateSession.shared.mark)
    @ObservationIgnored private var privacySlot: Int?
    @ObservationIgnored private var hiddenOverlap = false

    private var visiblePlayback: Bool { privacy.permits(PrivateSession.shared.mark) }

    /// Смена ссылки, перемотка или возврат из комнаты продолжают то же
    /// прослушивание. На новый трек переходим только при фактической смене.
    private func selectPrivacy(_ previous: PlaybackPrivacy? = nil) {
        privacy = previous ?? PlaybackPrivacy(PrivateSession.shared.mark)
        privacySlot = legacySelection?.trackIndex
        hiddenOverlap = false
    }

    private func advancePrivacy() {
        privacy.selection = hiddenOverlap ? nil : PrivateSession.shared.mark
        privacySlot = legacySelection?.trackIndex
        hiddenOverlap = false
    }

    func setPrivateSession(_ enabled: Bool) {
        guard PrivateSession.shared.set(enabled) else { return }
        guard enabled else { return }
        if blendHold || renderTail != nil { hiddenOverlap = true }
        DeviceHandoff.shared.cancel()
        RemoteControl.shared.useThisPhone()
        cancelPendingPresence()
        resetListening()
    }

    private func cancelPendingPresence() {
        Self.nowCaptureSequence += 1
        let sequence = Self.nowCaptureSequence
        Task { await NowPusher.shared.cancelPending(through: sequence) }
    }

    @ObservationIgnored private var listeningSession = AccountStore.shared.sessionStamp
    @ObservationIgnored private var lastTick: Double?
    @ObservationIgnored private var intervals = ListeningIntervals()
    /// Текущий трек уже записан в историю.
    @ObservationIgnored private var counted = false
    /// Подгруженный следующий: ждём готовности, чтобы подключить эквалайзер заранее.
    @ObservationIgnored private var preloadStatus: AnyCancellable?
    /// Кроссфейд, секунды (0 — выкл), бесшовность и нормализация — из настроек.
    @ObservationIgnored private var crossfade: Double = 0
    @ObservationIgnored private var gapless = true
    @ObservationIgnored private var normalize = true
    @ObservationIgnored private var waveOffline: Bool?
    /// Возвращение после звонка: с какого момента нарастает громкость.
    @ObservationIgnored private var rampStart: Date?
    @ObservationIgnored private var fadeTask: Task<Void, Never>?
    /// KVO can deliver the system pause before the interruption notification. Remember a real
    /// playing/waiting observation for this load only; it never overrides an explicit pause or an ended queue.
    @ObservationIgnored private var lastPlayingGeneration: Int?
    @ObservationIgnored private var interruptionOwner: Int?
    @ObservationIgnored private var privateBeforeInterruption = false
    /// До звонка играло — после звонка можно вернуть.
    @ObservationIgnored private var playingBeforeInterruption = false
    /// Позиция снимка или повтора привязана к записи очереди до следующей загрузки.
    @ObservationIgnored private var pendingStart: PlaybackLegacyOwnership.PendingSeek?
    /// User seek while no logical item is attached. Exact selection, not merely ref (duplicates exist).
    @ObservationIgnored private var pendingLegacySeek: PlaybackLegacyOwnership.PendingSeek?
    private var legacySelection: PlaybackLegacyOwnership.Selection? {
        guard order.indices.contains(pos), let current else { return nil }
        // Shuffle changes display position, not this occurrence within the same queue.
        return .init(generation: loadToken, slot: active, queue: queueId, trackIndex: order[pos], ref: current.ref)
    }
    /// Запись снимка очереди на диск: последовательная, по номерам (`SnapshotWriter`); открывается в `restore()`.
    @ObservationIgnored private lazy var snapshotWriter = SnapshotWriter(.init(
        store: PlaybackSnapshotStore(),
        account: { [weak self] in self?.snapAccount ?? PlaybackSnapshotStore.localAccount },
        build: { [weak self] in self?.snapshotToPersist() }))
    /// Аккаунт, которому принадлежит очередь в памяти (id пользователя, без входа `local`); меняется в `accountChanged`.
    @ObservationIgnored private var snapAccount = PlaybackSnapshotStore.accountKey(AccountStore.shared.user?.id)
    /// Очередь только что поднята из снимка и пользователь её ещё не трогал: серверу состояние не шлём (`saveSnapshot`) —
    /// иначе восстановленное старое состояние перезатрёт то, что успело записать другое устройство. Локальный снимок пишем.
    @ObservationIgnored private var restoredUntouched = false
    @ObservationIgnored private var lastSnapshot = Date.distantPast
    /// Трек загружен, но звук ещё не пошёл: снимок «сейчас играет» при загрузке уходит с позицией 0, а звук идёт позже
    /// (замена с другого сервиса грузится секунд пять) — бот отстаёт на эту задержку. Первый тик с идущим звуком
    /// шлёт снимок ещё раз, уже с настоящей позицией.
    @ObservationIgnored private var startPushPending = false
    /// Ждёт, пока дека вынет доигравший элемент, чтобы вернуть его (`returnEndedItem`).
    @ObservationIgnored private var endedItemReturn: AnyCancellable?
    /// Последние применённые настройки резервных источников — чтобы не дёргать MusicCore зря.
    @ObservationIgnored private var appliedSource: (viaYandex: Bool, fallback: FallbackSettings)?
    /// Сведение (docs/BLEND.md §13): контроллер, деки поверх элементов и «держим скорость и тон» на время перехода.
    @ObservationIgnored private(set) lazy var blend: BlendController = {
        let controller = BlendController(host: self)
        controller.onFallback = { [weak self] stat in
            if self?.visiblePlayback == true { TelemetryLive.shared.blendFallback(stat) }
        }
        return controller
    }()
    @ObservationIgnored private var restoreProbeOutput: (() -> Void)?
    @ObservationIgnored private var blendHold = false { didSet { if blendHold { endHandoffProbe() } } }
    /// B уже стал текущим (`promote`), а удержание ещё не снято: дек B играет на скорости сведения.
    @ObservationIgnored private var blendPromoted = false
    /// Человек сам менял скорость, пока шёл переход: на `hold(false)` его выбор применяется (как раньше).
    @ObservationIgnored private var userRateInHold = false
    /// Коэффициент сведения, на котором слышимый дек идёт после передачи дека и до возврата (`BlendRateReturn`);
    /// nil — дек на цели. `rate` — всегда цель (скорость трека / сессии), коэффициент в него не попадает.
    private(set) var blendRate: Float?
    /// Возврат скорости после сведения: один мягкий шаг к цели, отмена на любой новой команде.
    @ObservationIgnored private lazy var rateReturn: BlendRateReturn = {
        let r = BlendRateReturn(
            now: { BlendClock.now() },
            after: { sec, run in BlendTaskTimer(sec, run) },
            target: { [weak self] in self?.effectiveRate ?? 1 })
        r.onChange = { [weak self] in
            guard let self else { return }
            let previous = self.blendRate
            self.blendRate = self.rateReturn.temporary
            if let trace = self.currentTrace, trace.generation == self.loadToken,
               let item = self.currentItem, self.player.currentItem === item {
                Journal.shared.trace(trace, "rate.return", [.init("deck", self.active),
                    .init("previousMilli", PlaybackTrace.rateMilli(previous ?? self.player.defaultRate)),
                    .init("goalMilli", PlaybackTrace.rateMilli(self.effectiveRate)), .init("actualMilli", PlaybackTrace.rateMilli(self.player.rate)),
                    .init("temporaryMilli", PlaybackTrace.rateMilli(self.blendRate))])
            }
            self.nowPlaying.update()
        }
        r.onMeasurement = { [weak self] m in
            guard let self, let attempt = self.currentTrace, attempt.generation == self.loadToken,
                  let item = self.currentItem, self.player.currentItem === item else { return }
            Journal.shared.trace(attempt, "rate.result", [.init("deck", self.active), .init("phase", tag: m.phase),
                .init("waitedMs", m.waitedMs), .init("writeMs", m.writeMs), .init("protectedMute", m.protectedMute),
                .init("step", m.step), .init("preWrite", tag: m.preWriteState), .init("readinessWaitMs", m.readinessWaitMs),
                .init("fromMilli", PlaybackTrace.rateMilli(m.from)),
                .init("requestedMilli", PlaybackTrace.rateMilli(m.requested)), .init("actualMilli", PlaybackTrace.rateMilli(m.actual))])
        }
        r.onNote = { CrashLog.note($0) }
        return r
    }()
    @ObservationIgnored private var blendDecks: [ObjectIdentifier: BlendPlayerDeck] = [:]
    /// Журнал переходов (docs/BLEND_DIAG.md): какой физический дек в этом переходе «A» и что в деках по ref.
    @ObservationIgnored fileprivate var traceDeckA = 0
    @ObservationIgnored fileprivate var traceRefA = ""
    @ObservationIgnored fileprivate var traceRefB = ""
    /// Какой дек («A» / «B») плеер считал текущим на прошлом событии — для `active=<до>→<после>`.
    @ObservationIgnored fileprivate var traceActiveBefore = "A"
    @ObservationIgnored fileprivate var traceReleased = [false, false]
    @ObservationIgnored fileprivate var traceWatchA = BlendRenderWatch()
    @ObservationIgnored fileprivate var traceWatchB = BlendRenderWatch()
    /// Монитор рендера ещё 2 с после `TRANSITION_COMPLETED`: цикл контроллера после `reset()` стоит, а дыра в момент передачи
    /// дека приходит со звукового потока позже. Свой короткий таймер — чтобы она попала в журнал с ID перехода.
    @ObservationIgnored fileprivate var traceTail = BlendRenderTail()
    @ObservationIgnored fileprivate var traceTailTask: Task<Void, Never>?

    private func observeItemEnd(_ center: NotificationCenter) {
        observers.append(center.addObserver(forName: AVPlayerItem.didPlayToEndTimeNotification, object: nil, queue: .main) { [weak self] note in
            // сам элемент через границу актора не передаём — только его идентичность
            let id = (note.object as? AVPlayerItem).map(ObjectIdentifier.init)
            MainActor.assumeIsolated {
                if self?.failedBlendPeer(id) == true { return }
                self?.itemEnded(id)
            }
        })
    }

    init() {
        waveMode = WaveMode.stored(SettingsStore.shared.string("wave.mode"))
        restore()
        AccountStore.shared.onSignedOut = { [weak self] in self?.accountSignedOut() }
        AccountStore.shared.onAccountKey = { [weak self] key in self?.accountChanged(to: key) }
        observeEqualizerScope()
        observeEqualizer()
        observeSettings()
        observeSubscription()
        observePlaylistChanges()
        BlendAnalysisHub.shared.trackOf = { [weak self] ref in
            self?.tracks.first { $0.ref == ref } ?? BlendPartyStore.shared.track(ref) ?? BlendSetStore.shared.track(ref)
        }
        for index in decks.indices { observePlayer(at: index) }
        CrashLog.capturePlaybackOnExport = { [weak self] in self?.currentFlight(.export) }
        let center = NotificationCenter.default
        // Observations belong to this engine, not to an item. Never touch the route or activate the session here.
        let audioSession = AVAudioSession.sharedInstance()
        sessionSignals.append(audioSession.publisher(for: \.outputVolume, options: [.new])
            .removeDuplicates()
            .throttle(for: .milliseconds(200), scheduler: DispatchQueue.main, latest: true)
            .sink { [weak self] value in
                MainActor.assumeIsolated {
                    guard let self, let trace = self.currentTrace, trace.generation == self.loadToken,
                          value == AVAudioSession.sharedInstance().outputVolume else { return }
                    Journal.shared.trace(trace, "session.volume", [.init("systemVolumeMilli", PlaybackTrace.rateMilli(value))])
                }
            })
        sessionSignals.append(center.publisher(for: AVAudioSession.mediaServicesWereLostNotification)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in
                MainActor.assumeIsolated {
                    guard let self else { return }
                    self.invalidateMarkerRoute("media_lost")
                    self.resetRenderSession()
                    guard let trace = self.currentTrace, trace.generation == self.loadToken else { return }
                    Journal.shared.trace(trace, "session.media_lost")
                }
            })
        observeItemEnd(center)
        // A terminal stream error can arrive as a notification rather than an item status change.
        // Ordinary playbackStalled is not terminal: leave AVPlayer's own rebuffering intact.
        observers.append(center.addObserver(forName: AVPlayerItem.failedToPlayToEndTimeNotification,
                                            object: nil, queue: .main) { [weak self] note in
            let id = (note.object as? AVPlayerItem).map(ObjectIdentifier.init)
            let reason = note.userInfo?[AVPlayerItemFailedToPlayToEndTimeErrorKey] as? NSError
            MainActor.assumeIsolated {
                if self?.failedBlendPeer(id) == true { return }
                guard let self, let item = self.currentItem, id == ObjectIdentifier(item),
                      self.player.currentItem == nil || self.player.currentItem === item,
                      !self.holdsOfflineStop, item !== self.provisionalItem,
                      let reason, FallbackGate.isNetwork(reason), let track = self.current else { return }
                BackgroundHold.shared.end(&self.loadHold)
                self.failed(track, reason)
            }
        })
        observers.append(center.addObserver(forName: AVAudioSession.interruptionNotification, object: nil, queue: .main) { [weak self] note in
            let type = (note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt).flatMap(AVAudioSession.InterruptionType.init)
            let options = (note.userInfo?[AVAudioSessionInterruptionOptionKey] as? UInt).map(AVAudioSession.InterruptionOptions.init)
            let reason = note.userInfo?[AVAudioSessionInterruptionReasonKey] as? Int
            MainActor.assumeIsolated { self?.invalidateMarkerRoute("interruption"); self?.interrupted(type, resume: options?.contains(.shouldResume) == true, reason: reason) }
        })
        observers.append(center.addObserver(forName: AVAudioSession.mediaServicesWereResetNotification,
                                            object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated {
                guard let self else { return }
                self.invalidateMarkerRoute("media_reset")
                self.sessionActivation.invalidate()
                self.sessionActivation.endedInterruption()
                self.playingBeforeInterruption = false
                self.pause() // reset is not permission to play, even if a pending resolve later finishes
                self.resetRenderSession()
                self.isPlaying = false
                if let trace = self.currentTrace, trace.generation == self.loadToken { Journal.shared.trace(trace, "session.media_reset") }
            }
        })
        observers.append(center.addObserver(forName: .AVAudioEngineConfigurationChange, object: nil, queue: .main) { [weak self] note in
            let identity = note.object.map { ObjectIdentifier($0 as AnyObject) }
            MainActor.assumeIsolated {
                guard let self, let graph = self.output, identity == ObjectIdentifier(graph.engine) else { return }
                self.invalidateMarkerRoute("graph_changed")
                self.renderRouteChanged(nil)
            }
        })
        observers.append(center.addObserver(forName: AVAudioSession.routeChangeNotification, object: nil, queue: .main) { [weak self] note in
            let reason = (note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt).flatMap(AVAudioSession.RouteChangeReason.init)
            let previous = (note.userInfo?[AVAudioSessionRouteChangePreviousRouteKey] as? AVAudioSessionRouteDescription)
                .map { Self.traceRouteFamily($0.outputs.map(\.portType)) }
            MainActor.assumeIsolated {
                guard let engine = self else { return }
                let generation = engine.beginRouteChange(reason, previous: previous)
                engine.rateReturn.routeChanged()
                defer { engine.routeDidChange(generation) }
                self?.invalidateMarkerRoute()
                self?.equalizer.resetPreview()
                self?.refreshEqualizerScope()
                self?.blend.invalidateHandoff("смена_выхода")
                let paused = self?.renderRouteChanged(reason) == true
                self?.noteAudioOutput(reason: "смена выхода \(reason?.rawValue ?? 0)", routeReason: reason,
                                      previous: previous)
                // При потере наушников граф уже вызвал общую паузу. Не повторять команду
                // и не перезапускать проверку вывода на остановленной деке.
                guard !paused else { return }
                if reason == .oldDeviceUnavailable { self?.pause() } else { self?.armOutputWatch() }
            }
        })
        // После приостановки процесса старые таймеры больше не доказывают владение выходом.
        observers.append(center.addObserver(forName: UIApplication.willEnterForegroundNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated {
                guard let self else { return }
                self.recordRoute("app.foreground")
                guard self.sessionActivation.interrupted || !self.loadIntent.autoplay ||
                    self.player.currentItem !== self.currentItem else { return }
                self.blend.invalidateHandoff("восстановление")
                self.rateReturn.cancel()
            }
        })
        // До затухания таймер ждёт одной задачей. После перевода системных часов
        // пересчитываем срок по настенным часам, а не по прошедшему интервалу.
        observers.append(center.addObserver(forName: UIApplication.significantTimeChangeNotification,
                                            object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated {
                guard let self, self.sleep?.isEndOfTrack == false else { return }
                self.updateFades()
            }
        })
        observers.append(center.addObserver(forName: UIApplication.willResignActiveNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.recordRoute("app.inactive") }
        })
        // ушли в фон — запомнить, где остановились (iOS может выгрузить приложение)
        observers.append(center.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated {
                self?.recordRoute("app.background")
                self?.saveSnapshot(force: true)
            }
        })
    }

    /// Номер слота переживает несколько треков. Уже доставленный KVO или тик от
    /// прежнего плеера этого слота не относится к новой деке даже при том же статусе.
    private func observePlayer(at index: Int) {
        let deck = decks[index]
        routeTrace.identify(deck)
        deck.automaticallyWaitsToMinimizeStalling = true
        timeObservers[index] = deck.addPeriodicTimeObserver(forInterval: CMTime(seconds: 0.25, preferredTimescale: 600), queue: .main) { [weak self, weak deck] _ in
            MainActor.assumeIsolated {
                guard let self, self.decks[index] === deck else { return }
                self.tick(deck: index)
            }
        }
        // состояние «играет» — только у текущей деки (уходящая на паузе ничего не значит)
        timeControls[index] = deck.publisher(for: \.timeControlStatus)
            .receive(on: DispatchQueue.main)
            .sink { [weak self, weak deck] status in
                MainActor.assumeIsolated {
                    // receive(on:) can deliver an old pause/play after this slot's state changed.
                    // Reject it before updating the UI, end-of-queue latch or persisted snapshot.
                    guard let self, self.rendered == nil, self.soundCloudWidget == nil, index == self.active,
                          self.player === deck, status == self.player.timeControlStatus else { return }
                    if let trace = self.currentTrace, trace.generation == self.loadToken {
                        let waiting: StaticString
                        switch self.player.reasonForWaitingToPlay {
                        case .evaluatingBufferingRate: waiting = "buffer_rate"
                        case .toMinimizeStalls: waiting = "minimize_stalls"
                        case .noItemToPlay: waiting = "no_item"
                        case nil: waiting = "none"
                        default: waiting = "other"
                        }
                        if status == .playing && self.outputTask == nil { self.armOutputWatch() }
                        Journal.shared.trace(trace, "player.control", [.init("state", status.rawValue),
                            .init("waiting", fixed: waiting)] + Self.traceItem(self.player.currentItem))
                    }
                    if status != .paused, self.loadIntent.autoplay, !self.sessionActivation.interrupted,
                       let item = self.currentItem, let native = self.player.currentItem,
                       native === item || (self.preloaded?.onStandby == false && self.preloaded?.item === native) {
                        self.lastPlayingGeneration = self.loadToken
                    }
                    self.updateDownloadPriority()
                    self.nativeAdvancing = status == .playing
                    self.isPlaying = status != .paused
                    if status != .paused { self.queueEnded = false }
                    self.nowPlaying.update()
                    self.updateFades()
                    if status == .paused { self.saveSnapshot(force: true) }
                }
            }
    }

    /// Отдельный транспорт с начала подготовки и до конца трека. У предыдущей
    /// HLS-деки громкость могла остаться в нуле. Пауза до play и кривая B в tap
    /// обеспечивают тихий вход без обнуления громкости нового AVPlayer.
    private func installBlendStandby(_ item: AVPlayerItem, gain: Double) -> AVQueuePlayer {
        let index = 1 - active
        let old = decks[index]
        timeControls.removeValue(forKey: index)?.cancel()
        if let token = timeObservers.removeValue(forKey: index) { old.removeTimeObserver(token) }
        if old.currentItem != nil {
            old.pause()
            old.removeAllItems()
        }
        let fresh = AVQueuePlayer()
        fresh.volume = Float(gain)
        decks[index] = fresh
        observePlayer(at: index)
        fresh.insert(item, after: nil)
        return fresh
    }

    // MARK: - Очередь

    /// One exact public-link handoff, ephemeral and never persisted. The existing resolver applies
    /// downloads, offline mode, stitching and user-pinned providers; the AVURLAsset verifies media before queue mutation.
    typealias EditionStamp = YandexEditions.PreferenceStamp

    private func editionStamp(for ref: String) -> EditionStamp? {
        guard ref.hasPrefix("ym:") else { return nil }
        return EditionStamp(censor: UserDefaults.standard.bool(forKey: "service.yandex.censor_tracks"),
                            revision: editionPreferenceRevision)
    }

    private func editionCurrent(_ stamp: EditionStamp?) -> Bool {
        guard let stamp else { return true }
        return stamp.matches(censor: UserDefaults.standard.bool(forKey: "service.yandex.censor_tracks"),
                             revision: editionPreferenceRevision, offline: OfflineFlag.isOn)
    }

    struct SharedItem {
        let ref: String
        let playable: MusicCore.Playable
        let item: AVPlayerItem
        var handoffTime: Double?
        var editionStamp: EditionStamp? = nil

        @MainActor
        func positioned(for moment: TrackMoment, metadataMs: Int) async -> Self? {
            guard moment.matches(ref, durationMs: metadataMs, alternate: playable.preview || playable.via != nil),
                  let measured = try? await item.asset.load(.duration),
                  let ms = Int(exactly: (measured.seconds * 1000).rounded()),
                  moment.matches(ref, durationMs: ms, alternate: false) else { return nil }
            var result = self
            result.handoffTime = Double(moment.at) / 1000
            return result
        }
        var local: Bool {
            switch playable.source {
            case let .file(url, _), let .hls(url, _): return url.isFileURL
            }
        }
    }

    func seekSharedMoment(_ moment: TrackMoment) -> Bool {
        guard !playbackBlocked, !sharedSessionProtected, let current, !isLoading, provisionalItem == nil,
              let ms = Int(exactly: (duration * 1000).rounded()),
              moment.matches(current.ref, durationMs: ms, alternate: playingPreview || servedAlias != nil) else { return false }
        let prior = intentGeneration
        seek(to: Double(moment.at) / 1000)
        return intentGeneration != prior && self.current?.ref == moment.ref
    }

    var shareableMoment: TrackMoment? {
        guard let current, !playingPreview, servedAlias == nil, !isLoading, provisionalItem == nil,
              let at = Int(exactly: (position * 1000).rounded(.down)),
              let durationMs = Int(exactly: (duration * 1000).rounded()) else { return nil }
        return TrackMoment(ref: current.ref, at: at, duration: durationMs)
    }

    func prepareShared(_ track: Track) async throws -> SharedItem? {
        let stamp = editionStamp(for: track.ref)
        let playable = try await Self.source(for: track, fresh: false, blend: blendOn)
        try Task.checkCancellation()
        let item = makeItem(playable.source)
        guard try await item.asset.load(.isPlayable), editionCurrent(stamp) else { return nil }
        try Task.checkCancellation()
        return SharedItem(ref: track.ref, playable: playable, item: item, editionStamp: stamp)
    }

    /// A snapshot cannot recreate a live session. Let the listener choose from the record's menu instead.
    var sharedSessionProtected: Bool {
        scopedTempoTarget != nil || inRoom || blend.isActive || blend.phase == .prerolling || outgoing != nil ||
            isWave || waveLoading || walk != nil || walkMoreLoading || isMix || isRecapQueue ||
            recapHolding || RemoteControl.shared.isActive || BlendPartyStore.shared.isActive
    }

    /// Do not navigate until the exact AV item is ready. If the decoder refuses the prepared
    /// media, restore the previous queue/position. A newer user action or account always wins.
    @ObservationIgnored private var provisionalItem: AVPlayerItem?

    func playShared(_ track: Track, prepared: SharedItem, context: String) async -> Bool {
        guard !playbackBlocked, !sharedSessionProtected, prepared.ref == track.ref,
              editionCurrent(prepared.editionStamp), !OfflineMode.shared.isOn || prepared.local else { return false }
        let stamp = AccountStore.shared.sessionStamp
        let owner = AccountStore.shared.user?.id, before = currentSnapshot(), wasPlaying = isPlaying
        provisionalItem = prepared.item
        defer { if provisionalItem === prepared.item { provisionalItem = nil } }
        let oldWave = isWave, oldMix = isMix, oldSeed = waveSeed, oldReasons = waveReasons
        play([track], at: 0, context: context, tapped: true, prepared: prepared)
        guard current?.ref == track.ref else { return false }
        let queue = queueId, intent = intentGeneration
        let deadline = ContinuousClock.now.advanced(by: .seconds(15))
        while !Task.isCancelled, ContinuousClock.now < deadline {
            guard owner == AccountStore.shared.user?.id, stamp == AccountStore.shared.sessionStamp,
                  queue == queueId, intent == intentGeneration else { return false }
            if (OfflineMode.shared.isOn && !prepared.local) || !editionCurrent(prepared.editionStamp) { break }
            if current?.ref == track.ref, currentItem === prepared.item, currentItem?.status == .readyToPlay {
                provisionalItem = nil
                saveSnapshot(force: true)
                return true
            }
            if lastFailedRef == track.ref { break }
            try? await Task.sleep(nanoseconds: 80_000_000)
        }
        guard owner == AccountStore.shared.user?.id, stamp == AccountStore.shared.sessionStamp,
              queue == queueId, intent == intentGeneration else { return false }
        if let snapshot = before {
            bindPlaylist(snapshot.playlistQueue, origin: snapshot.origin)
            tracks = snapshot.tracks; order = snapshot.order; pos = snapshot.pos; contextTitle = snapshot.context
            shuffle = snapshot.shuffle; repeatMode = snapshot.repeatMode; autoIndices = snapshot.automatic
            isWave = oldWave; isMix = oldMix; waveSeed = oldSeed; waveReasons = oldReasons
            queueId += 1; deadQueue = ""; lastFailedRef = nil
            queueMarks = snapshot.marks
            removeFutureAutoplay(restoring: true)
            if let current { pendingStart = legacySelection?.savedStart(ref: current.ref, seconds: snapshot.position) }
            selectPrivacy(snapshot.privacy)
            load(autoplay: wasPlaying)
        } else { dropQueueInMemory() }
        return false
    }

    /// Играть список с трека index. context — откуда («Поиск», «Любимые»…). tapped — нажали на трек в
    /// списке: с выключенным «Добавлять следующие» (`queue.add_following`) играет только он (дальше —
    /// «Авто похожие», если включены). Кнопки «Слушать» / «Перемешать» зовут без tapped — весь список.
    func play(_ list: [Track], at index: Int, context: String, tapped: Bool = false, recap: Bool = false,
              mix: Bool = false, prepared: SharedItem? = nil, playlist: PlaylistQueue? = nil,
              album: PlaybackOrigin? = nil) {
        Journal.shared.action(.play)
        guard !playbackBlocked, list.indices.contains(index) else { return }
        // человек выбрал другой список: идущий старт волны / Sonar Mix не должен его перебить через секунду
        cancelWaveStart()
        if prepared == nil { touch() } else { restoredUntouched = false }
        if tapped, list.count > 1, !SettingsStore.shared.bool("queue.add_following") {
            play([list[index]], at: 0, context: context, mix: mix, playlist: playlist?.remapped([index: 0], single: true),
                 album: album?.remapped([index: 0]))
            return
        }
        if !recap, !RoomContext.isRoom(context) { tapFeedback() }
        pausedOutsideRoom = false
        // пульт: играет ПК — список уходит туда, этот iPhone молчит (комната — со своими часами, играет здесь)
        if !RoomContext.isRoom(context), RemoteControl.shared.forward(list, from: index) { return }
        if !RoomContext.isRoom(context) { roomReturn = nil; roomRate = nil }
        // новая очередь — прошлая волна (если была) закончилась, её сессии исход уже не нужен
        finishPlay(skipped: true, toWave: false)
        tempoQueueRevision &+= 1
        // флаг — до load: сохранение очереди и «Авто похожие» уже знают, что это итоги
        isRecapQueue = recap
        lastFailedRef = nil
        isWave = false
        walk = nil
        isMix = mix
        waveSeed = nil
        waveReasons = [:]
        bindPlaylist(playlist, origin: playlist?.source == nil ? album : .playlist)
        tracks = list
        contextTitle = context
        queueId += 1
        autoIndices = []
        deadQueue = ""
        order = QueueMath.makeOrder(length: list.count, current: index, shuffle: shuffle)
        pos = shuffle ? 0 : index
        selectPrivacy()
        load(autoplay: !inRoom, prepared: prepared, userSelection: !recap && !inRoom)
    }

    func tempoSeedRate(_ ref: String) -> Double {
        // цель, а не скорость дека: после сведения дек до возврата идёт на коэффициенте перехода
        current?.ref == ref && (currentItem != nil || rendered != nil) && !queueEnded
            ? Double(effectiveRate)
            : LibraryStore.shared.sound(for: ref)?.rate ?? 1
    }

    /// Трек, для которого сейчас идёт подбор «В темпе трека» (`nil` — не идёт): по нему лист трека рисует «Ищу…» и «Отменить».
    private(set) var tempoSearchRef: String?
    /// Подбор живёт здесь, а не в листе трека: закрыли меню — подбор идёт дальше, итог придёт тостом.
    @ObservationIgnored private let modeStart = PlaybackModeStart()

    /// Запустить подбор. Уже идущий поиск по темпу не дублировать. Более старому старту Mix нельзя
    /// менять очередь с момента нажатия (не только после успешной подготовки темпа).
    func startFixedTempo(from seed: Track, occurrence: PlaylistOccurrence? = nil) {
        guard tempoSearchRef == nil else { return }
        cancelWaveStart()
        tempoSearchRef = seed.ref
        let start = fixedTempoSnapshot(for: seed.ref)
        modeStart.begin(.tempo) { [weak self] ticket in
            guard let self else { return }
            let deadline = Task { @MainActor [weak self] in
                do { try await Task.sleep(for: .seconds(30)) } catch { return }
                guard let self, self.modeStart.owns(ticket) else { return }
                self.cancelFixedTempo()
                self.message = t("Не удалось загрузить подборку. Проверь подключение к сети")
            }
            defer { deadline.cancel() }
            let result = await self.prepareFixedTempo(from: seed, occurrence: occurrence, ticket: ticket, start: start)
            guard self.modeStart.finish(ticket) else { return }
            self.tempoSearchRef = nil
            if let text = result.text { self.message = text }
        }
    }

    /// «Отменить подбор по темпу»: молча. Идущий Mix остаётся нетронутым.
    func cancelFixedTempo() {
        modeStart.cancel(.tempo)
        tempoSearchRef = nil
    }

    private func fixedTempoSnapshot(for ref: String) -> FixedTempoSnapshot {
        FixedTempoSnapshot(account: snapAccount, ref: current?.ref, context: contextTitle, inRoom: inRoom,
                           isRecap: isRecapQueue, remote: RemoteControl.shared.isActive,
                           rate: tempoSeedRate(ref), queueRevision: tempoQueueRevision,
                           pauseSequence: current?.ref == ref && !queueEnded ? nil : handoffPauseSequence)
    }

    /// Отдельный подбор не пишет несыгранные треки в статистику обычной волны.
    /// Молчит только отмена задачи; всё остальное — с текстом (`FixedTempoGuard`).
    private func prepareFixedTempo(from seed: Track, occurrence: PlaylistOccurrence?,
                                   ticket: PlaybackModeStart.Ticket, start: FixedTempoSnapshot) async -> FixedTempoResult {
        let hub = BlendAnalysisHub.shared
        let entry = legacySelection
        let networkError = "Не удалось загрузить подборку. Проверь подключение к сети"
        let verdict: @MainActor @Sendable () -> FixedTempoVerdict = { [self] in
            let state = FixedTempoGuard.check(start: start, now: fixedTempoSnapshot(for: seed.ref),
                                              cancelled: Task.isCancelled || !modeStart.owns(ticket), offline: OfflineFlag.isOn)
            if state != .ok { return state }
            if playbackBlocked || sessionActivation.interrupted || legacySelection != entry || occurrence?.blockedReason != nil { return .changed }
            return .ok
        }
        func failed(_ key: String) -> FixedTempoResult { FixedTempoResult(text: t(key)) }
        func stopped() -> FixedTempoResult {
            if let reason = occurrence?.blockedReason { return FixedTempoResult(text: reason) }
            if verdict() == .ok && !hub.canPrepareTempo { return failed("Подбор по темпу работает только по Wi-Fi") }
            return FixedTempoResult(text: FixedTempoGuard.message(for: verdict()).map { t($0) })
        }
        let stillCurrent: FixedTempoRefill.IsCurrent = {
            verdict() == .ok && hub.canPrepareTempo
        }
        guard stillCurrent() else { return stopped() }
        guard seed.available, occurrence == nil || occurrence?.ref == seed.ref else { return failed("Этот трек недоступен") }
        let keepCurrent = start.ref == seed.ref && !queueEnded
        let prepared: SharedItem?
        if keepCurrent { prepared = nil }
        else {
            // Проверяем именно выбранную запись. Основная дека продолжает звучать до готовности очереди.
            do {
                guard let source = try await prepareShared(seed), !source.playable.preview else {
                    return failed("Этот трек недоступен")
                }
                prepared = source
            } catch {
                guard stillCurrent() else { return stopped() }
                return failed(error is URLError ? networkError : "Этот трек недоступен")
            }
        }
        guard stillCurrent() else { return stopped() }
        let analysis = await hub.prepareTempo(seed)
        guard stillCurrent() else { return stopped() }
        guard let analysis, let selection = FixedTempoSelection(seed: analysis, expectedRef: seed.ref) else {
            return failed("Не удалось определить ритм трека")
        }
        let picker = MyWave(source: MusicCore.shared, library: LibraryStore.shared, history: PlayHistory.shared,
                            log: nil, telemetry: nil, random: { Double.random(in: 0 ..< 1) })
        do {
            let pool = try await picker.start(seed: seed, mode: waveMode)
            guard stillCurrent() else { return stopped() }
            let refill = FixedTempoRefill(firstRemaining: pool, selection: selection, cached: { hub.peek($0) },
                                          analyze: { await hub.prepareTempo($0) }) { current in
                try await picker.more(ifCurrent: current)
            }
            let eligible: FixedTempoRefill.Eligible = { candidate in
                candidate.ref != seed.ref && candidate.available && !LibraryStore.shared.isDisliked(candidate.ref) &&
                    ArtistPrefs.level(SettingsStore.shared.artistPrefs, track: candidate) != .never
            }
            var transportFailed = false
            let ready = await refill.initial(stillCurrent: stillCurrent, eligible: eligible) { candidate in
                guard stillCurrent(), eligible(candidate) else { return false }
                do {
                    let file = try await MusicCore.shared.playable(candidate, pin: LibraryStore.shared.source(for: candidate.ref))
                    return !file.preview
                } catch {
                    if error is URLError { transportFailed = true }
                    return false
                }
            }
            guard stillCurrent() else { refill.cancel(); return stopped() }
            guard let ready else { return failed(networkError) }
            let matches = ready.filter(eligible)
            guard !matches.isEmpty else {
                return failed(transportFailed ? networkError : "Нет треков, которые подходят по темпу")
            }
            if let prepared {
                // AVPlayerItem должен пройти декодер до замены A. Пробная дека никогда не играет.
                let probe = AVPlayer(playerItem: prepared.item)
                probe.isMuted = true
                let playable = await Self.blendReady(prepared.item)
                probe.replaceCurrentItem(with: nil)
                guard stillCurrent() else { refill.cancel(); return stopped() }
                guard playable else { return failed("Этот трек недоступен") }
            }
            guard launchFixedTempo(seed: seed, prepared: prepared, occurrence: occurrence, checked: matches.filter(eligible),
                                   selection: selection, refill: refill) else {
                refill.cancel()
                return failed("Сейчас режим не включился. Попробуй ещё раз.")
            }
            let label = selection.bpm.map { t("От {bpm} BPM", ["bpm": String(Int($0.rounded()))]) } ?? t("Подбор по звучанию")
            return FixedTempoResult(text: label, started: true)
        } catch {
            return stillCurrent() ? failed(error is URLError ? networkError : "Не удалось запустить подбор по темпу") : stopped()
        }
    }

    /// После всех ожиданий меняем очередь за один проход на главном потоке.
    private func launchFixedTempo(seed: Track, prepared: SharedItem?, occurrence: PlaylistOccurrence?, checked: [Track],
                                  selection: FixedTempoSelection, refill: FixedTempoRefill) -> Bool {
        guard !isLoading, outgoing == nil, !blendHold, !blend.isActive, !isRecapQueue, !inRoom, !RemoteControl.shared.isActive,
              !OfflineFlag.isOn, !playbackBlocked, provisionalItem == nil, !checked.isEmpty, finishingPlaylistSlot == nil,
              seed.ref == selection.seedRef, occurrence?.blockedReason == nil else { return false }
        let title = t("В темпе трека")
        if let prepared {
            guard prepared.ref == seed.ref else { return false }
            var playlist: PlaylistQueue?
            if let occurrence {
                guard let list = PlaylistStore.shared.playlist(occurrence.playlistID) else { return false }
                if list.owner == nil && !list.isCollab {
                    playlist = PlaylistQueue()
                    playlist?.links[0] = PlaylistQueue.Link(list, itemID: occurrence.itemID, primary: false)
                }
            }
            shuffle = false
            touch()
            play([seed] + checked, at: 0, context: title, prepared: prepared, playlist: playlist)
        } else {
            guard current?.ref == seed.ref, !queueEnded, !playingPreview, rendered != nil ||
                    (currentItem != nil && player.currentItem === currentItem && currentItem?.status == .readyToPlay) else { return false }
            shuffle = false
            touch()
            blend.cancel()
            dropPreload()
            isWave = false
            isMix = false
            walk = nil
            waveSeed = nil
            waveReasons = [:]
            bindPlaylist(order.indices.contains(pos) ? playlistQueue?.remapped([order[pos]: 0], single: true) : nil)
            tracks = [current ?? seed] + checked
            order = Array(tracks.indices)
            pos = 0
            contextTitle = title
            queueId += 1
            privacySlot = 0
            autoIndices = []
            deadQueue = ""
        }
        fixedTempo = (queueId, selection)
        tempoRefill = (queueId, PlaybackSnapshotStore.accountKey(AccountStore.shared.user?.id), refill)
        saveSnapshot(force: true)
        return true
    }

    func endFixedTempo() {
        cancelFixedTempo()
        fixedTempo = nil
        clearTempoRefill()
    }

    /// Команда от человека адресована очереди, открытой в этом плеере.
    /// Фоновая комната не должна перехватывать пульт личной очереди.
    private var currentRoom: RoomLive? {
        guard inRoom else { return nil }
        let live = RoomLive.shared
        guard let room = live.room, contextTitle == RoomContext.of(room.id), !room.closed else { return nil }
        return live
    }

    /// Значок кнопки отражает намерение, пока дек готовится. Измерение звука по-прежнему использует isPlaying.
    var transportPlaying: Bool { inRoom ? currentRoom?.effectivePlaying == true : isPlaying }
    var roomStartBlocked: Bool { isLoading || sessionActivation.interrupted }

    func userPause() {
        if inRoom { currentRoom?.transport(.pause) } else { pause() }
    }

    struct HomeContinuation: Equatable {
        let selection: PlaybackLegacyOwnership.Selection
        let session: ListeningSession
        let track: Track
        let title: String
        let row: Int
        let total: Int
        let seconds: Double
    }

    var homeAlbumRef: String? {
        guard case let .album(ref, _, rows) = homeOrigin,
              order.indices.contains(pos), rows[order[pos]] != nil else { return nil }
        return ref
    }

    var homeContinuation: HomeContinuation? {
        guard !isPlaying, !isLoading, !queueEnded, !playbackBlocked, !sharedSessionProtected,
              !playingPreview, !holdsOfflineStop, provisionalItem == nil, !sessionActivation.interrupted,
              let origin = homeOrigin, let selection = legacySelection, let track = current,
              lastFailedRef != track.ref, !failedListening, !RemovedTracks.shared.refs.contains(track.ref),
              PlaybackOrigin.canResume(track, position: position, duration: duration, hidden: !visiblePlayback || privacy.queue != PrivateSession.shared.mark,
                                       unavailable: OfflineMode.shared.isOn && !Self.isLocal(track.ref), automatic: isInAuto)
        else { return nil }
        let row: Int, total: Int, title: String
        switch origin {
        case .album:
            guard let location = origin.albumRow(selection.trackIndex) else { return nil }
            row = location.number
            total = location.total
            title = contextTitle
        case .playlist:
            guard let queue = playlistQueue, let source = queue.source,
                  let list = PlaylistStore.shared.playlist(source.playlistID),
                  let index = queue.resumeRow(slot: selection.trackIndex, ref: track.ref, list: list,
                                              hidden: HiddenPlaylists.isHidden(list.id), limit: PlaylistStamp().limit)
            else { return nil }
            row = index + 1
            total = list.tracks.count
            title = list.name
        }
        guard !title.isEmpty else { return nil }
        return .init(selection: selection, session: .current, track: track, title: title, row: row, total: total, seconds: position)
    }

    func continueFromHome(_ card: HomeContinuation) {
        // Поздний тап не должен запустить ни соседнюю копию, ни другой список с тем же названием.
        guard card.session == .current, refreshPlaylistQueue(continuous: false), homeContinuation == card else { return }
        userResume()
    }

    func userResume() {
        if inRoom { currentRoom?.transport(.play) } else { resume() }
    }

    func userSeek(to seconds: Double) {
        guard seconds.isFinite else { return }
        if inRoom {
            currentRoom?.transport(.seek(Int((min(86_400, max(0, seconds)) * 1000).rounded())))
        } else { seek(to: seconds) }
    }

    func toggle() {
        if inRoom { currentRoom?.transport(.toggle); return }
        isPlaying ? pause() : resume()
    }

    func resume() {
        guard refreshPlaylistQueue(continuous: false) else { return }
        logMarkedAction("resume")
        Journal.shared.action(.play)
        guard current != nil, !playbackBlocked, !holdsOfflineStop,
              !PlaybackRenderAccess.blocksLocalStart(remoteActive: RemoteControl.shared.isActive, inRoom: inRoom) else { return }
        touch()
        sessionActivation.endedInterruption() // explicit Play can retry even if iOS omitted .ended
        pausedOutsideRoom = false
        if let sleep, sleep.isDue(now: Date()) { self.sleep = nil }
        if let widget = soundCloudWidget {
            if widget.state == .failed { load(autoplay: true, fresh: true); return }
            loadIntent = .play
            if queueEnded { queueEnded = false; widget.seek(0) }
            if activateSession() { widget.play() }
            return
        }
        if resumeParkedNaturalEnd() { return }
        if rendered != nil {
            loadIntent = .play
            resumeRender()
            return
        }
        switch loadIntent.requestPlay(hasItem: currentItem != nil, isLoading: isLoading) {
        case .waitForLoad:
            return // запустит уже идущая загрузка, если к тому времени не нажали паузу
        case .startLoad:
            load(autoplay: true)
            return
        case .playItem:
            break
        }
        guard activateSession() else { return }
        if player.currentItem == nil { returnEndedItem() }
        // возврат после сведения на паузе уже сделан (`pause` → `settle`); если дек остановил не человек — «по умолчанию» на цель
        if !blendHold, player.rate == 0 { rateReturn.settle() }
        player.playImmediately(atRate: blendHold ? player.defaultRate : effectiveRate)
        blend.resume()
        armOutputWatch()
    }

    /// Пауза; идёт кроссфейд — уходящий трек замолкает сразу.
    func pause() {
        roomDeck?.output.pause()
        if let widget = soundCloudWidget {
            widget.pause()
            isPlaying = false
            nativeAdvancing = false
            lastTick = nil
        }
        defer { if finishingPlaylistSlot != nil { refreshPlaylistQueue(continuous: false) } }
        handoffPauseSequence &+= 1
        logMarkedAction("pause")
        BlendAnalysisHub.shared.stopFollowing()
        stopOutputWatch()
        Journal.shared.action(.pause)
        loadIntent = .paused
        lastPlayingGeneration = nil
        pausedOutsideRoom = true
        stopOutgoing()
        // The plain graph overlap is the same outgoing-tail contract as native
        // crossfade: explicit Pause discards A, rather than replaying it on Resume.
        if renderTail != nil { cancelPlain() }
        // B уже текущий — довести переход сразу, иначе — часы перехода и B на паузу
        if blend.phase == .promoting { blend.abort() } else { blend.pause() }
        pauseRender()
        player.pause()
        // возврат скорости после сведения — сейчас и тихо: дек уже стоит, «Играть» поедет на цели; паузу не снимает
        rateReturn.settle()
        nowPlaying.update()
    }

    /// Remote ownership includes a local Play request which is still resolving.
    /// Pausing only isPlaying misses that request and lets its async completion start audio.
    func suspendForRemoteControl() {
        guard RemoteControl.shared.isActive else {
            if isPlaying { pause() } // preserve the existing measurement-session behavior
            return
        }
        guard PlaybackRenderAccess.pausesOnRemoteActivation(playing: isPlaying, loading: isLoading,
                                                            hasRender: rendered != nil, inRoom: inRoom) else { return }
        if rendered != nil, !inRoom {
            revokeRenderAccess()
        } else {
            pause()
        }
    }

    /// Вызывается контроллером доступа даже в фоне, без события SwiftUI.
    func suspendForBuildAccess() {
        pause()
        cancelWaveStart()
        blend.abort()
        decks.forEach { $0.pause() }
    }

    func next() {
        guard refreshPlaylistQueue() else { return }
        guard InstalledBuildAccess.shared.permitsUse else { return }
        if inRoom { currentRoom?.transport(.next); return }
        Journal.shared.action(.next)
        // идёт сведение — «Следующий» сразу переводит на B
        if blend.isActive && blend.finishNow() { return }
        guard let target = QueueMath.nextPos(pos, length: order.count, repeat: loopMode, manual: true) else { return }
        finishPlay(skipped: true)
        pos = target
        load(autoplay: true, userSelection: true)
    }

    /// Назад: после 3 секунд или на первой позиции — в начало трека, иначе — предыдущий.
    func previous() {
        guard refreshPlaylistQueue() else { return }
        guard InstalledBuildAccess.shared.permitsUse else { return }
        if inRoom { currentRoom?.transport(.previous); return }
        if position > 3 {
            seek(to: 0)
            return
        }
        // на первой позиции — только в начало трека: без перезагрузки, «пропуска» и разворота на конец
        if pos <= 0 {
            seek(to: 0)
            if queueEnded { resume() } // после конца очереди «назад» снова играет первый трек
            return
        }
        finishPlay(skipped: true)
        pos = QueueMath.prevPos(pos, length: order.count, repeat: loopMode)
        load(autoplay: true, userSelection: true)
    }

    /// Соседний трек для карусели обложки (COMMUNITY Э9): куда уйдёт свайп с этим действием; nil — соседа нет.
    func neighbor(for action: GestureAction) -> Track? {
        guard let target = CoverCarousel.neighborPos(action, pos: pos, length: order.count, repeat: loopMode),
              order.indices.contains(target) else { return nil }
        return playlistAllows(order[target]) ? tracks[order[target]] : nil
    }

    /// Засчитанный свайп карусели: сразу на соседний трек (звук не ждёт конца анимации). «Назад» — именно предыдущий
    /// трек, без перемотки в начало: карусель уже показала его обложку.
    func swipe(to action: GestureAction) {
        guard refreshPlaylistQueue() else { return }
        switch action {
        case .next:
            next()
        case .previous:
            guard !inRoom, pos > 0 else { return previous() }
            finishPlay(skipped: true)
            pos = QueueMath.prevPos(pos, length: order.count, repeat: loopMode)
            load(autoplay: true, userSelection: true)
        default:
            return
        }
    }

    /// Тап по конкретному сыгранному вхождению, а не новый запуск плейлиста или поиска.
    func historySelection(at offset: Int) -> QueueHistorySelection? {
        guard order.indices.contains(pos), order.indices.contains(offset), offset < pos else { return nil }
        return .init(queue: queueId, trackIndex: order[offset])
    }

    func jump(toHistory selection: QueueHistorySelection) {
        guard refreshPlaylistQueue() else { return }
        // В комнате очередь ведёт сервер. Не перепрыгиваем его локальной командой.
        guard !playbackBlocked, !inRoom,
              let target = selection.target(queue: queueId, order: order, pos: pos) else { return }
        cancelWaveStart()
        cancelFixedTempo()
        tempoQueueRevision &+= 1
        tapFeedback()
        touch()
        // Это явный выбор из уже составленного порядка, а не сигнал пересобрать хвост волны.
        finishPlay(skipped: true, toWave: false)
        // При повторяющихся ref нельзя наследовать секунду другого вхождения из снимка/парковки.
        pendingStart = nil
        pendingLegacySeek = nil
        pos = target
        load(autoplay: true, userSelection: true)
    }

    func upcomingSelection(at offset: Int) -> QueueUpcomingSelection? {
        QueueUpcomingSelection(queue: queueId, order: order, pos: pos, offset: offset)
    }

    func upcomingOffset(for selection: QueueUpcomingSelection?) -> Int? {
        guard !inRoom, !playbackBlocked, let offset = selection?.offset(queue: queueId, order: order, pos: pos),
              offset != 0 || !protectingPartyNext else { return nil }
        return offset
    }

    func jump(toUpcoming offset: Int) {
        let intended = upcomingSelection(at: offset)
        guard refreshPlaylistQueue(), intended == upcomingSelection(at: offset) else { return }
        let target = pos + 1 + offset
        guard order.indices.contains(target) else { return }
        tapFeedback()
        finishPlay(skipped: true)
        pos = target
        load(autoplay: true, userSelection: true)
    }

    private var lyricLoopOwner: PlaybackLegacyOwnership.Selection?
    private(set) var lyricLoop: Range<Double>?
    private(set) var lyricsSeekRevision = 0

    var canLoopLyrics: Bool {
        guard !inRoom, !RemoteControl.shared.isActive, !isLoading, !playbackBlocked, !holdsOfflineStop,
              !sessionActivation.interrupted, !blend.isActive, outgoing == nil, renderTail == nil,
              duration.isFinite, duration > 0, sleep?.isEndOfTrack != true else { return false }
        return rendered != nil || (currentItem != nil && player.currentItem === currentItem)
    }

    @discardableResult
    func startLyricLoop(_ bounds: Range<Double>) -> Bool {
        guard canLoopLyrics, let owner = legacySelection, bounds.lowerBound >= 0, bounds.upperBound <= duration,
              bounds.upperBound - bounds.lowerBound >= 0.1 else { return false }
        dropPreload()
        guard owner == legacySelection, canLoopLyrics else { return false }
        lyricLoopOwner = owner
        lyricLoop = bounds
        // На последней строке AVQueuePlayer должен оставить текущий item для возврата.
        if rendered == nil { player.actionAtItemEnd = .pause }
        seek(to: bounds.lowerBound)
        if !isPlaying { resume() }
        return lyricLoop != nil
    }

    func stopLyricLoop() {
        guard let owner = lyricLoopOwner else { return }
        decks[owner.slot].actionAtItemEnd = .advance
        lyricLoopOwner = nil
        lyricLoop = nil
    }

    /// Пока фрагмент активен, ни один тракт не подготавливает переход к следующей записи.
    private func keepLyricLoop(at seconds: Double, ended: Bool = false) -> Bool {
        guard let bounds = lyricLoop else { return false }
        guard lyricLoopOwner == legacySelection, !inRoom, !holdsOfflineStop, sleep?.isEndOfTrack != true,
              bounds.upperBound <= duration, !ended || seconds + 0.05 >= bounds.upperBound else {
            stopLyricLoop()
            return false
        }
        if (ended || seconds >= bounds.upperBound), loadIntent.autoplay, !sessionActivation.interrupted,
           outputSeekPending == nil {
            seek(to: bounds.lowerBound, internalLoop: true)
            if ended, rendered == nil, currentItem != nil, player.currentItem === currentItem {
                player.playImmediately(atRate: effectiveRate)
            }
        }
        return true
    }

    func seek(to seconds: Double) {
        seek(to: seconds, internalLoop: false)
    }

    private func seek(to seconds: Double, internalLoop: Bool) {
        guard refreshPlaylistQueue(continuous: false) else { return }
        guard seconds.isFinite else { return }
        if let widget = soundCloudWidget {
            guard widget.state != .failed else { return }
            if let lyricLoop, !lyricLoop.contains(seconds) { stopLyricLoop() }
            if !internalLoop { touch(); logMarkedAction("seek") }
            position = max(0, min(seconds, duration))
            lastTick = nil
            widget.seek(position)
            nowPlaying.update()
            return
        }
        let intended = legacySelection
        let item = currentItem
        let destination = PlaybackLegacyOwnership.seek(logical: item.map(ObjectIdentifier.init),
            native: player.currentItem.map(ObjectIdentifier.init), selection: intended)
        // A native gapless transition may have changed the item before its logical callback.
        // A seek of the previous row must not mutate the new native item or the old row's state.
        if rendered == nil, destination == .discard { return }
        if let lyricLoop, !lyricLoop.contains(seconds) { stopLyricLoop() }
        if !internalLoop {
            logMarkedAction("seek")
            touch()
        }
        let target = max(0, min(seconds, duration))
        stopOutgoing()
        blend.cancel()
        // перемотка и так перестраивает рендер: запись скорости к цели тонет в ней, отдельного шага не будет
        rateReturn.settle()
        fadeIn = nil
        guard legacySelection == intended else { return }
        if let deck = rendered {
            naturalEndGate.didSeek(generation: loadToken, autoplay: loadIntent.autoplay)
            renderAdvancing = false
            position = target
            cancelPlain()
            lastTick = nil
            let mark = internalLoop ? nil : beginMarkedSeek()
            deck.position(position) { [weak self, weak deck] result in
                guard let self, let deck, self.rendered === deck, !deck.seeking else { return }
                self.finishMarkedSeek(mark, finished: result != nil)
                self.position = deck.currentTime
                self.renderAdvancing = deck.fresh
                if self.sleep?.isEndOfTrack == true { self.updateFades() }
                self.nowPlaying.update()
            }
        } else if let intended {
            switch destination {
            case .exactItem:
                guard let item, currentItem === item, player.currentItem === item,
                      loadToken == intended.generation, active == intended.slot else { return }
                if blendOn, !inRoom, let ref = current?.ref {
                    CrashLog.note("Аудио: перемотка slot=\(active) ref=\(ref) from=\(String(format: "%.2f", currentSeconds())) to=\(String(format: "%.2f", target))")
                }
                guard seekWatchingOutput(to: CMTime(seconds: target, preferredTimescale: 600),
                    item: item, generation: intended.generation, slot: intended.slot,
                    mark: internalLoop ? nil : beginMarkedSeek()) else { return }
                naturalEndGate.didSeek(generation: loadToken, autoplay: loadIntent.autoplay)
                position = target
            case .deferred:
                guard currentItem == nil else { return }
                naturalEndGate.didSeek(generation: loadToken, autoplay: loadIntent.autoplay)
                position = target
                pendingLegacySeek = .init(selection: intended, seconds: target)
                // A stale generic restored start must not override a newer explicit selection-pinned seek.
                pendingStart = nil
            case .discard: return
            }
        } else { return }
        lyricsSeekRevision &+= 1
        nowPlaying.update()
        updateFades()
        // «сейчас играет» на сервере — сразу с новой позицией, а не через 10 с (NOW_ACCURACY_PROMPT §1);
        // в комнате позицию ведут часы сервера, её подстройки снимок и «сейчас играет» не дёргают
        if !inRoom, !internalLoop { saveSnapshot(force: true) }
    }

    func toggleShuffle() {
        guard refreshPlaylistQueue() else { return }
        touch()
        shuffle.toggle()
        if holdsNextForEdit || order.dropFirst(pos + 1).contains(where: queueMarks.pinned.contains) {
            guard order.indices.contains(pos),
                  let next = QueuePlan.arranged(order, pos: pos, hold: holdsNextForEdit, pins: queueMarks.pinned,
                                                refs: tracks.map(\.ref), shuffle: shuffle),
                  let at = next.firstIndex(of: order[pos]) else { shuffle.toggle(); return }
            order = next
            pos = at
        } else {
            guard let next = QueueMath.toggledOrder(order, pos: pos, shuffle: shuffle) else { return }
            order = next.order
            pos = next.pos
        }
        if !holdsNextForEdit { dropPreload() }
        saveSnapshot(force: true)
    }

    func cycleRepeat() {
        touch()
        repeatMode = repeatMode.next
        pruneAnalysis()
        dropPreload()
        saveSnapshot(force: true)
    }

    /// Выбрали трек (в списке, у артиста, в очереди) — лёгкий отклик, если включён (`general.haptics`).
    private func tapFeedback() {
        guard SettingsStore.shared.bool("general.haptics") else { return }
        Haptics.tap()
    }

    /// В комнате скорость всегда комнатная (`roomRate`): своя не действует и в звук трека не пишется.
    func setRate(_ value: Float) {
        // Завершение жеста из личного листа после входа не меняет скорость для всей комнаты.
        guard !inRoom else { return }
        applyUserRate(value, origin: "speed")
        persistTempo()
    }

    /// Скорость комнаты (`RoomSync`: подтяжка к часам сервера) или nil — снова 1× / звук трека. Своя скорость и тон
    /// в комнате не действуют (`applyTrackSound`, `applyTempo`).
    func setRoomRate(_ value: Float?) {
        guard value != roomRate else { return }
        roomRate = value
        if inRoom {
            applyRate(value ?? 1)
        } else if value == nil {
            applyTrackSound(for: current?.ref)
            return
        }
        applyTempo()
    }

    /// Пауза по воле комнаты (лидер остановил, трек ещё не стартовал): это не «пауза не от комнаты».
    func pauseForRoom() {
        pause()
        pausedOutsideRoom = false
    }

    /// Пришло новое состояние комнаты — снова ведёт она.
    func releaseRoomHold() { pausedOutsideRoom = false }

    func open(_ track: Track, inRoom id: String) -> Bool {
        guard !playbackBlocked else { return false }
        let context = RoomContext.of(id)
        if !inRoom {
            BlendPartyStore.shared.enteringRoom()
            // Принудительно сохраняем позицию до смены контекста. Открытие потока
            // комнаты может не завершиться до выгрузки приложения системой.
            snapshotWriter.schedule()
            roomReturn = RoomQueueReturn(account: snapAccount, roomID: id,
                snapshot: isRecapQueue ? recapBefore : currentSnapshot(),
                tempo: isRecapQueue ? nil : .init(fixed: scopedTempoTarget, manual: hasTrackSound ? nil : rate))
        } else if contextTitle != context { return false }
        play([track], at: 0, context: context)
        return contextTitle == context && current?.ref == track.ref
    }

    /// Отзываем загрузку и снимаем оба дека. Маркер комнаты остаётся до выхода.
    func clearRoomQueue(_ id: String) {
        guard contextTitle == RoomContext.of(id), current != nil else { return }
        pauseForRoom()
        let saved = roomReturn
        dropQueueInMemory()
        roomReturn = saved
        contextTitle = RoomContext.of(id)
    }

    func endRoom(_ id: String) {
        guard contextTitle == RoomContext.of(id) else { return }
        let saved = roomReturn?.personalPlayback(account: snapAccount, roomID: id, context: contextTitle)
        pauseForRoom()
        dropQueueInMemory()
        // Тот же путь, что при холодном запуске. Возвращаем позицию без автозапуска.
        if let saved { apply(saved.snapshot, mode: .queue, roomTempo: saved.tempo) }
        BlendPartyStore.shared.returnedFromRoom()
        nowPlaying.update()
    }

    /// Diagnostic-only wrapper around the existing manual rate write. A
    /// positive PCM block still does not prove that the headphones were audible.
    private func applyUserRate(_ value: Float, origin: StaticString) {
        guard rendered == nil, let trace = currentTrace, trace.generation == loadToken,
              let item = currentItem, player.currentItem === item else {
            applyRate(value)
            return
        }
        let marker = currentOutputMarker
        let decision = routeTrace.manualRate(at: BlendClock.now(), marker: marker)
        guard decision.record else {
            applyRate(value)
            return
        }
        if decision.markAction { logMarkedAction("rate") }
        let route = routeTrace.generation
        let physicalPlayer = player
        let scope = outputEpoch
        let owner = legacySelection
        let before: [PlaybackTrace.Field] = [.init("origin", fixed: origin),
            .init("marker", marker ?? 0), .init("requestedMilli", PlaybackTrace.rateMilli(value)),
            .init("targetBeforeMilli", PlaybackTrace.rateMilli(rate))]
        outputSnapshot("output.user_rate_before", before)
        recordRoute("rate.user_before", before, priority: marker == nil ? 1 : 3)
        applyRate(value)
        let returnedAt = BlendClock.now()
        guard currentTrace?.id == trace.id, trace.generation == loadToken, legacySelection == owner,
              player === physicalPlayer, currentItem === item, player.currentItem === item,
              routeTrace.generation == route, outputEpoch == scope else { return }
        let block = blendDecks[ObjectIdentifier(item)]?.dsp.latestPCMBlock ?? 0
        let after = before + [.init("targetAfterMilli", PlaybackTrace.rateMilli(rate)),
            // Callback timestamp is its entry, not publication. An earlier
            // block (even if it arrived during the setter) is not post-write PCM.
            .init("pcmAfterWrite", block > 0 && BlendClock.seconds(ticks: block) > returnedAt)]
        outputSnapshot("output.user_rate_after", after)
        recordRoute("rate.user_after", after, priority: marker == nil ? 1 : 3)
    }

    /// `user: false` — скорость ставит сам плеер при смене трека (`applyTrackSound`), а не человек.
    private func applyRate(_ value: Float, user: Bool = true) {
        let bounded = min(2, max(0.5, value))
        rate = inRoom ? bounded : (bounded * 100).rounded() / 100
        // скоростью дек сейчас правит сведение — вернётся в `hold(false)`
        guard !blendHold else {
            // выбор человека во время перехода применим при `hold(false)`; скорость нового трека — нет (дек идёт на темпе сведения)
            if user { userRateInHold = true }
            refreshHeldDeckRate()
            nowPlaying.update()
            return
        }
        // скорость пишет сам плеер (человек, новый трек, комната, «В темпе трека») — недоигранный возврат после сведения не нужен
        rateReturn.cancel()
        let heard = effectiveRate
        if let rendered {
            rendered.rate = Double(heard)
            nowPlaying.update()
            return
        }
        if abs(player.defaultRate - heard) > 1e-5 { player.defaultRate = heard }
        // монитор рендера ждёт блоки тапа реже на замедленном деке
        currentItem.flatMap { blendDecks[ObjectIdentifier($0)] }?.dsp.setSpeed(Double(heard))
        // элемента нет (идёт загрузка, а прежний ещё лежит в деке до ссылки) — rate запустил бы старый трек
        if isPlaying, currentItem != nil, !inRoom || (loadIntent.autoplay && !sessionActivation.interrupted),
           abs(player.rate - heard) > 1e-5 { player.rate = heard }
        nowPlaying.update()
    }

    // MARK: - Тон, реверб и звук трека (лист скорости)

    /// Тон, который звучит: связан — от скорости, иначе свой.
    var semitones: Double { pitchLinked ? TrackSound.linkedSemitones(Double(rate)) : pitch }

    /// Кнопка плеера отражает звучащую скорость дека, а не отложенное редактирование скорости.
    var displayRate: Float { inRoom ? Float(currentRoom?.room?.sharedSpeed ?? 1) : Self.displayRate(heardRate) }

    /// Барабан и пресеты редактируют пользовательскую настройку, а не временный темп сведения.
    var editableRate: Float { inRoom ? displayRate : Self.displayRate(rate) }

    var displaySemitones: Double {
        if inRoom { return 0 }
        return Self.displaySemitones(rate: heardRate, pitch: pitch, linked: pitchLinked)
    }

    nonisolated static func displayRate(_ rate: Float) -> Float {
        (rate * 100).rounded() / 100
    }

    nonisolated static func displaySemitones(rate: Float, pitch: Double, linked: Bool) -> Double {
        linked ? TrackSound.linkedSemitones(Double(displayRate(rate))) : pitch
    }

    /// Тон. Связан со скоростью — двигается скорость (как у пластинки): −2 пт ≈ ×0.89.
    func setPitch(_ semitones: Double) {
        let value = min(12, max(-12, (semitones * 10).rounded() / 10))
        if pitchLinked {
            // связанный тон двигает скорость, а она в комнате чужая
            guard !inRoom else { return }
            var next = Float(TrackSound.pitchRatio(value))
            // шаг тона 0.1 пт мельче шага скорости 0.01 — сдвигаем скорость хотя бы на 0.01 в ту же сторону
            let rounded = (min(2, max(0.5, next)) * 100).rounded() / 100
            if rounded == rate, value != self.semitones { next = rate + (value > self.semitones ? 0.01 : -0.01) }
            applyUserRate(next, origin: "linked_pitch")
        } else {
            pitch = value
        }
        applyTempo()
        persistTempo()
    }

    /// Связать тон со скоростью. Отвязали — тон остаётся тем, что звучал, и дальше двигается сам.
    func setPitchLinked(_ on: Bool) {
        guard on != pitchLinked else { return }
        // тон «как звучал» — от скорости, на которой дек реально идёт (после сведения она не равна скорости трека)
        // (от скорости трека, а не от коэффициента сведения, который ещё звучит до возврата: он в звук не пишется)
        if !on { pitch = TrackSound.linkedSemitones(soundRate) }
        pitchLinked = on
        applyTempo()
        persistTempo()
    }

    func setReverb(_ amount: Double) {
        reverb = (min(1, max(0, amount)) * 100).rounded() / 100
        applyTempo()
        persistTempo()
    }

    /// Пространство 1…16 (0 — выключить).
    func setSpace(_ d: Int) {
        space = min(SpaceParams.maxD, max(0, d))
        if space > 0 { spaceLast = space }
        applyTempo()
        persistTempo()
    }

    /// Переключатель «Пространство»: включили — последнее выбранное D (сначала 8D).
    /// Включили — последнее D; без Sonar Deep не выше 2D, иначе включилось бы закрытое 8D и не звучало (как ПК `cap`).
    func setSpaceOn(_ on: Bool) {
        let cap = SonarDeep.locked(SonarDeep.mine()) ? SonarDeep.deepSpaceFrom - 1 : Int.max
        setSpace(on ? min(spaceLast, cap) : 0)
    }

    /// Всё как было: 1×, без сдвига тона, реверба и пространства.
    func resetTempo() {
        applyRate(RoomRules.rate(own: 1, inRoom: inRoom, roomRate: roomRate))
        pitch = 0
        reverb = 0
        space = 0
        applyTempo()
        persistTempo()
    }

    /// «Играть из» поменяли у играющего трека — тот же трек заново с того же места, уже из выбранного сервиса.
    func sourceChanged(_ ref: String) {
        Journal.shared.action(.source)
        guard let track = current, track.ref == ref else { return }
        pendingLegacySeek = legacySelection?.savedStart(ref: track.ref, seconds: position)
        load(autoplay: loadIntent.autoplayForReload(isPlaying: isPlaying, isLoading: isLoading))
    }

    /// «Для этого трека»: включили — нынешний звук (и кривая эквалайзера) запоминается для трека; выключили —
    /// трек забывает свой звук и играет по общим настройкам.
    func setTrackSound(_ on: Bool) {
        guard let ref = current?.ref, on != hasTrackSound else { return }
        if on {
            // Слой сеанса или выхода остаётся только на устройстве.
            trackEq = eqLayer == .general ? eqGains : nil
            equalizer.trackChanged()
            hasTrackSound = true
            persistTempo()
        } else {
            LibraryStore.shared.rememberSound(nil, for: ref)
            applyTrackSound(for: ref)
        }
    }

    var eqLayer: EqualizerStudio.Layer { equalizer.layer(track: trackEq, own: hasTrackSound) }

    var eqGains: [Double] {
        equalizer.effective(track: trackEq, own: hasTrackSound,
                            general: Equalizer.parse(SettingsStore.shared.string(Equalizer.gainsKey)))
    }

    var canCompareEQ: Bool {
        isPlaying && !isLoading && !isHLS && !blend.isActive && outgoing == nil && !RemoteControl.shared.isActive
    }

    private func observeEqualizerScope() {
        withObservationTracking {
            _ = ListeningSession.current
        } onChange: { [weak self] in
            Task { @MainActor in self?.observeEqualizerScope() }
        }
        refreshEqualizerScope()
    }

    func refreshEqualizerScope() {
        let session = ListeningSession.current
        let route = SingleOutputRoute()
        let output: EqualizerStudio.Output?
        if route.isValid, route.ports.count == 1, let port = route.ports.first {
            output = .init(type: port.type, uid: port.uid)
        } else { output = nil }
        equalizer.synchronize(owner: session.owner.directory(in: ListeningOwner.root),
                              epoch: session.stamp.epoch, output: output)
    }

    /// Отдельное наблюдение. Сравнение и временное движение ползунка
    /// не перенастраивают транспорт, скорость, очередь или системную громкость.
    private func observeEqualizer() {
        withObservationTracking {
            let settings = SettingsStore.shared
            let compensate = settings.bool(EqualizerPreamp.key)
            let normalize = settings.bool("audio.normalize")
            AudioTap.params.update(gains: equalizer.preview ?? eqGains, eqEnabled: settings.bool(Equalizer.enabledKey),
                                   normalize: normalize, compensate: compensate,
                                   rate: compensate && !normalize ? equalizerSampleRate : 48_000,
                                   audition: equalizer.audition)
        } onChange: { [weak self] in
            Task { @MainActor in self?.observeEqualizer() }
        }
    }

    /// Сохранение правит только действующий слой. Скорость и тон используют
    /// исходный trackEq даже при его временном отключении.
    @discardableResult func saveEq(_ gains: [Double]) -> Bool {
        guard EqualizerStudio.valid(gains) else { return false }
        equalizer.resetPreview()
        let curve = gains.map(Equalizer.clamp)
        switch eqLayer {
        case .track:
            trackEq = curve
            persistTempo()
        case .session: equalizer.useSession(curve)
        case let .device(device): return equalizer.save(device, gains: curve)
        case .general:
            SettingsStore.shared.set(Equalizer.gainsKey, .string(Equalizer.isFlat(curve) ? "" : Equalizer.encode(curve)))
        }
        return true
    }

    /// Новый трек: свой звук — звучит он; иначе общие тон и реверб и 1× (SPEC §4.3).
    private func applyTrackSound(for ref: String?) {
        // новый трек: прежний выбор скорости человека и «скорость от сведения» к нему не относятся
        userRateInHold = false
        rateReturn.cancel()
        if let ref, let sound = LibraryStore.shared.sound(for: ref) {
            hasTrackSound = true
            pitch = sound.pitch
            pitchLinked = sound.linked
            reverb = sound.reverb
            space = sound.space
            trackEq = sound.eq
            applyRate(Float(sound.rate), user: false)
        } else {
            let settings = SettingsStore.shared
            hasTrackSound = false
            trackEq = nil
            pitch = settings.double("player.pitch")
            pitchLinked = settings.bool("player.pitch_linked")
            reverb = settings.double("player.reverb")
            space = SpaceParams.clamp(settings.double("audio.space"))
            applyRate(1, user: false)
        }
        // в комнате скорость ведут часы сервера, а не звук трека
        if inRoom { applyRate(RoomRules.rate(own: rate, inRoom: true, roomRate: roomRate), user: false) }
        applyTempo()
    }

    /// Плашка «Свой звук · …» у названия: что отличается у играющего трека; без своего звука — nil.
    /// Только то, что правда звучит: без Sonar Deep 8D и реверб закрыты (как ПК `OwnSoundChip.svelte`).
    var ownSoundParts: [String]? {
        guard hasTrackSound else { return nil }
        let sub = SonarDeep.mine()
        var heard = currentSound
        if eqLayer != .track || isHLS || !SettingsStore.shared.bool(Equalizer.enabledKey) { heard.eq = nil }
        heard.space = SonarDeep.gatedSpace(heard.space, sub)
        heard.reverb = SonarDeep.gatedReverb(heard.reverb, sub)
        return RoomRules.ownSoundParts(heard, inRoom: inRoom)
    }

    /// Звук, который сейчас звучит, — для записи в трек.
    private var currentSound: TrackSound {
        TrackSound(rate: soundRate, pitch: pitch, linked: pitchLinked, reverb: reverb, eq: trackEq, space: space)
    }

    /// Скорость звука трека для записи: в комнате `rate` — комнатная, пишем сохранённую скорость трека (или 1×).
    private var soundRate: Double {
        let saved = current.flatMap { LibraryStore.shared.sound(for: $0.ref)?.rate }
        // `rate` — цель: коэффициент сведения в него не попадает (`blendRate`) и в трек не пишется
        return RoomRules.soundRate(current: rate, inRoom: inRoom, saved: saved)
    }

    private func persistTempo() {
        if hasTrackSound, let ref = current?.ref {
            LibraryStore.shared.rememberSound(currentSound, for: ref)
            return
        }
        let settings = SettingsStore.shared
        if settings.double("player.pitch") != pitch { settings.set("player.pitch", .double(pitch)) }
        if settings.bool("player.pitch_linked") != pitchLinked { settings.set("player.pitch_linked", pitchLinked) }
        if settings.double("player.reverb") != reverb { settings.set("player.reverb", .double(reverb)) }
        if settings.double("audio.space") != Double(space) { settings.set("audio.space", .double(Double(space))) }
    }

    /// Тон и реверб — в обработку звука; связанный тон — у текущей очереди и подготовленного следующего.
    private func applyTempo() {
        if space > 0 { spaceLast = space }
        // Sonar Deep (docs/DEEP.md): пространство с 3D и реверб — с подпиской, когда сервер включил оплату
        let sub = SonarDeep.mine()
        let heard = SonarDeep.gatedSpace(space, sub)
        let selectedPitch = pitchLinked ? 0 : pitch
        AudioTap.params.updateEffects(pitchRatio: inRoom ? 1 : TrackSound.pitchRatio(selectedPitch),
                                      reverb: SpaceParams.reverb(SonarDeep.gatedReverb(reverb, sub), space: heard), space: heard)
        guard !blendHold else { return }
        let algorithm = pitchAlgorithm
        if let rendered { rendered.preservesPitch = algorithm != .varispeed; return }
        // A retired item can still render its final buffers, especially an echo tail. Its pitch
        // belongs to A. Apply B's settings only to the active queue and the explicitly owned preload,
        // never to whatever still occupies the other physical slot, even on a later settings update.
        for item in player.items() where item.audioTimePitchAlgorithm != algorithm {
            item.audioTimePitchAlgorithm = algorithm
        }
        if let preload = preloaded, !preload.forBlend, preload.item.audioTimePitchAlgorithm != algorithm {
            preload.item.audioTimePitchAlgorithm = algorithm
        }
    }

    private var pitchAlgorithm: AVAudioTimePitchAlgorithm { pitchLinked && !inRoom ? .varispeed : .timeDomain }

    /// «Следующим» / «В очередь».
    func enqueue(_ track: Track, next: Bool, occurrence: PlaylistOccurrence? = nil, placement: QueuePlan.Placement? = nil) {
        let link: PlaylistQueue.Link?
        if let occurrence {
            guard occurrence.ref == track.ref, occurrence.blockedReason == nil,
                  let list = PlaylistStore.shared.playlist(occurrence.playlistID) else { return }
            link = list.owner == nil && !list.isCollab ? PlaylistQueue.Link(list, itemID: occurrence.itemID, primary: false) : nil
        } else { link = nil }
        enqueue(track, next: next, link: link, placement: placement)
    }

    func enqueue(_ rows: [PlaylistSpot], from playlist: SonarPlaylist?, next: Bool) {
        let personal = playlist.flatMap { $0.owner == nil && !$0.isCollab ? $0 : nil }
        if let personal, PlaylistStore.shared.playlist(personal.id) != personal { return }
        let ids = personal.map(PlaylistItemIDs.keys)
        let allowed = personal?.allowedIndices(limit: SonarDeep.myPlaylistLimit)
        let offline = OfflineMode.shared.filter
        for row in rows where offline.isAvailable(row.track.ref) {
            var link: PlaylistQueue.Link?
            if let personal, let ids {
                guard ids.indices.contains(row.index), ids[row.index] == row.itemID,
                      allowed?.contains(row.index) != false, personal.tracks[row.index].ref == row.track.ref else { continue }
                link = PlaylistQueue.Link(personal, itemID: ids[row.index], primary: false)
            }
            enqueue(row.track, next: next, link: link)
        }
    }

    private func enqueue(_ track: Track, next: Bool, link: PlaylistQueue.Link?, placement: QueuePlan.Placement? = nil) {
        let planned: Int?
        if let placement {
            guard refreshPlaylistQueue(), let at = plan(placement), track.available,
                  !RemovedTracks.shared.refs.contains(track.ref), !OfflineFlag.isOn || Self.isLocal(track.ref) else { return }
            planned = at
        } else { planned = nil }
        if RemoteControl.shared.forwardEnqueue(track, next: next) { return }
        if link == nil, let offset = BlendPartyStore.shared.automaticOffset(for: track.ref) {
            // Отдать уже зарезервированное вхождение человеку без перезагрузки играющей B.
            moveUpcoming(offset, toEnd: !next)
            return
        }
        touch()
        tempoQueueRevision &+= 1
        let protect = holdsNextForEdit && order.indices.contains(pos + 1)
        if let link {
            if playlistQueue == nil {
                bindPlaylist(PlaylistQueue(), origin: homeOrigin)
                playlistStamp = PlaylistStamp()
            }
            playlistQueue?.links[tracks.count] = link
        }
        tracks.append(track)
        queueMarks.manual.insert(tracks.count - 1)
        if let planned {
            order.insert(tracks.count - 1, at: planned)
        } else {
            order = QueueMath.enqueue(order: order, pos: protect ? pos + 1 : pos, newIndex: tracks.count - 1, next: next)
        }
        if (next || planned != nil) && !protect { dropPreload() }
        if order.count == 1 {
            pos = 0
            selectPrivacy()
            load(autoplay: true)
        }
        saveSnapshot(force: true)
    }

    /// Пока B уже готовится или звучит, новые заявки идут сразу после неё.
    var protectingPartyNext: Bool {
        BlendPartyStore.shared.isActive && order.indices.contains(pos + 1) &&
            (blend.phase == .prerolling || blend.phase == .running)
    }

    /// Автоматический слот заменяем одним изменением порядка. Удаление человеком
    /// идёт отдельно, иначе поздняя карта необратимо исключала бы прежний вариант.
    func setPartyNext(_ track: Track, replacing index: Int?) -> Int? {
        guard BlendPartyStore.shared.isActive, !playbackBlocked, !RemoteControl.shared.isActive, current != nil,
              !protectingPartyNext, order.dropFirst(pos + 1).first == index else { return nil }
        var updated = order
        let added = tracks.count
        tracks.append(track)
        if index != nil { updated[pos + 1] = added } else { updated.append(added) }
        order = updated
        saveSnapshot(force: true)
        return added
    }

    /// Убрать трек «Далее» (offset 0 — ближайший) — жест «Удалить» в очереди.
    var holdsNextForEdit: Bool { blend.phase == .prerolling || blend.phase == .running }

    func editUpcoming(_ selected: Set<QueueUpcomingSelection>, action: QueueBatchEdit.Action) -> QueueBatchEdit? {
        guard !inRoom, !playbackBlocked, refreshPlaylistQueue(), selected.allSatisfy({ $0.queue == queueId }),
              var edit = QueueBatchEdit(queue: queueId, order: order, pos: pos, hold: holdsNextForEdit,
                                        selected: Set(selected.map { $0.trackIndex }), action: action) else { return nil }
        if edit.deleted.isEmpty {
            edit.moved = Set(selected.map { $0.trackIndex })
            edit.priorManual = queueMarks.manual.intersection(edit.moved)
            edit.priorAutomatic = autoIndices.intersection(edit.moved)
            edit.priorWave = waveSlots.intersection(edit.moved)
            queueMarks.manual.formUnion(edit.moved)
            autoIndices.subtract(edit.moved)
            waveSlots.subtract(edit.moved)
        }
        playlistQueue?.edited(edit.deleted, removed: true)
        applyUpcoming(edit.updated)
        for item in selected {
            if edit.deleted.contains(item.trackIndex) { BlendPartyStore.shared.removed(item.trackIndex) }
            else { BlendPartyStore.shared.picked(item.trackIndex) }
        }
        return edit
    }

    func undoUpcoming(_ edit: QueueBatchEdit) {
        guard !inRoom, !playbackBlocked, edit.queue == queueId, refreshPlaylistQueue() else { return }
        let stamp = PlaylistStamp()
        guard playlistStamp == nil || playlistStamp?.session == stamp.session else { return }
        let allowed = playlistQueue?.restorable(edit.deleted, tracks: tracks, limit: stamp.limit) {
            PlaylistStore.shared.playlist($0)
        } ?? edit.deleted
        let automatic = SettingsStore.shared.bool("general.similar_autoplay") || isWave ||
            walk != nil || scopedTempoTarget != nil
        guard var restored = edit.undo(queue: queueId, order: order, pos: pos, hold: holdsNextForEdit, available: { index in
            guard tracks.indices.contains(index), allowed.contains(index),
                  automatic || !autoIndices.contains(index) || queueMarks.pinned.contains(index) else { return false }
            let track = tracks[index]
            return track.available && !RemovedTracks.shared.refs.contains(track.ref) &&
                (!OfflineFlag.isOn || Self.isLocal(track.ref))
        }) else { return }
        // Ни играющая пара, ни уже сыгранная часть больше не принадлежат операции отмены.
        let moved = edit.moved.intersection(restored.dropFirst(pos + (holdsNextForEdit ? 2 : 1)))
        queueMarks.manual.subtract(moved.subtracting(edit.priorManual))
        waveSlots.formUnion(moved.intersection(edit.priorWave))
        let originalAuto = moved.intersection(edit.priorAutomatic)
        if automatic {
            autoIndices.formUnion(originalAuto)
        } else {
            autoIndices.formUnion(originalAuto.intersection(queueMarks.pinned))
            restored.removeAll { originalAuto.contains($0) && !queueMarks.pinned.contains($0) }
        }
        playlistQueue?.edited(edit.deleted.intersection(restored), removed: false)
        if restored != order { applyUpcoming(restored) }
        else if !moved.isEmpty { saveSnapshot(force: true) }
    }

    private func applyUpcoming(_ next: [Int]) {
        touch()
        tempoQueueRevision &+= 1
        if !holdsNextForEdit { dropPreload() }
        order = next
        saveSnapshot(force: true)
    }

    func removeUpcoming(_ offset: Int) {
        guard !(offset == 0 && holdsNextForEdit) else { return }
        let next = QueueMath.removeUpcoming(order: order, pos: pos, offset: offset)
        guard next != order else { return }
        let removed = order[pos + 1 + offset]
        touch()
        tempoQueueRevision &+= 1
        if !holdsNextForEdit { dropPreload() }
        order = next
        playlistQueue?.edited([removed], removed: true)
        BlendPartyStore.shared.removed(removed)
        saveSnapshot(force: true)
    }

    /// Трек «Далее» — сразу следующим или в конец очереди (жесты в очереди).
    func moveUpcoming(_ offset: Int, toEnd: Bool) {
        let upcoming = order.dropFirst(pos + 1)
        guard offset >= 0, offset < upcoming.count, !(offset == 0 && holdsNextForEdit) else { return }
        let slot = order[pos + 1 + offset]
        queueMarks.manual.insert(slot)
        autoIndices.remove(slot)
        waveSlots.remove(slot)
        BlendPartyStore.shared.picked(order[pos + 1 + offset])
        let hold = holdsNextForEdit ? 1 : 0
        let next = QueueMath.moveUpcoming(order: order, pos: pos + hold, offset: offset - hold, toEnd: toEnd)
        guard next != order else { saveSnapshot(force: true); return }
        touch()
        tempoQueueRevision &+= 1
        if hold == 0 { dropPreload() }
        order = next
        saveSnapshot(force: true)
    }

    // MARK: - Загрузка

    private func activateSession() -> Bool {
        let session = AVAudioSession.sharedInstance()
        switch sessionActivation.prepare(category: {
            recordRoute("category.begin")
            try session.setCategory(.playback, mode: .default)
            recordRoute("category.end")
        }, activate: {
            recordRoute("activate.begin")
            try session.setActive(true)
        }) {
        case .cached:
            recordRoute("session.cached")
            return true
        case .ready:
            recordRoute("activate.end")
            noteAudioOutput(reason: "старт сессии")
            return true
        case .invalidated:
            recordRoute("session.invalidated")
            return false
        case let .failed(stage, error):
            let event: StaticString = stage == .category ? "session.category.failed" : "session.activate.failed"
            recordRoute(event, Self.traceError(error), priority: 2)
            if let trace = currentTrace { Journal.shared.trace(trace, event, Self.traceError(error)) }
            // No timer, queue advance or provider fallback. The item stays available for explicit Play.
            pause()
            isPlaying = false
            message = t("Не удалось включить звук. Попробуй нажать «Играть» еще раз")
            return false
        }
    }

    /// Только локальный журнал: без названий, идентификаторов устройств и анализа звукового потока.
    private func noteAudioOutput(reason: String, routeReason: AVAudioSession.RouteChangeReason? = nil,
                                 previous: StaticString? = nil) {
        let session = AVAudioSession.sharedInstance()
        if let trace = currentTrace, trace.generation == loadToken {
            let ports = session.currentRoute.outputs.map(\.portType)
            var fields: [PlaybackTrace.Field] = [.init("outputs", ports.count), .init("route", fixed: Self.traceRouteFamily(ports)),
                .init("bluetooth", ports.contains(.bluetoothA2DP) || ports.contains(.bluetoothHFP) || ports.contains(.bluetoothLE)),
                .init("speaker", ports.contains(.builtInSpeaker)), .init("channels", session.outputNumberOfChannels)]
            if let routeReason { fields.append(.init("reason", Int(routeReason.rawValue))) }
            if let previous { fields.append(.init("previous", fixed: previous)) }
            Journal.shared.trace(trace, "session.route", fields)
        }
        let outputs = session.currentRoute.outputs.map { $0.portType.rawValue }.joined(separator: ", ")
        CrashLog.note("Аудиовыход: \(reason); тип: \(outputs.isEmpty ? "нет" : outputs); каналов: \(session.outputNumberOfChannels)")
    }

    private func makeItem(_ source: StreamSource) -> AVPlayerItem {
        let url: URL
        switch source {
        case let .file(link, _), let .hls(link, _): url = link
        }
        let item = AVPlayerItem(asset: AVURLAsset(url: url))
        routeTrace.identify(item)
        item.audioTimePitchAlgorithm = pitchAlgorithm
        // буфер вперёд — чтобы мобильная сеть не рвала звук
        item.preferredForwardBufferDuration = 30
        return item
    }

    // Android — playback/PlaybackSource.kt (выбор источника), playback/OfflinePlayback.kt (`offlineChanged`), менять в обоих местах
    // (только комментарий, код не менялся).
    /// Скачанный (или из офлайн-кэша волны, или из короткой памяти `RecentCache`) — из файла, без сети; fresh (файл не открылся или ссылка
    /// протухла) — из сети.
    /// Не играет со своего сервиса — тот же трек из резервного (`MusicCore.playable`), broken — свой
    /// поток уже не открылся в плеере.
    /// blend — сведение включено: для SoundCloud вместо HLS берётся склеенный файл, если он уже есть
    /// (`BlendStitchCache`, BLEND §13) — тогда звук идёт через `AudioTap` и в переходе слышны фильтры и эхо.
    private static func source(for track: Track, fresh: Bool, safe: Bool = false, broken: Bool = false,
                               blend: Bool = false, allowWidget: Bool = false,
                               trace: PlaybackTrace.Attempt? = nil) async throws -> MusicCore.Playable {
        let epoch = OfflineFlag.revision
        let pin = LibraryStore.shared.source(for: track.ref)
        let censor = UserDefaults.standard.bool(forKey: "service.yandex.censor_tracks")
        let editionPreferred = YandexEditions.defersOpportunisticCache(track, censor: censor,
            offline: OfflineFlag.isOn, fresh: fresh, safe: safe, broken: broken, pinnedElsewhere: pin != nil && pin != .ym)
        @MainActor func onDevice(required: Bool = false, opportunistic: Bool = true) throws -> MusicCore.Playable? {
            // офлайн: AVPlayer ходит в сеть мимо сторожа — поэтому только файл, остальное не играет (OFFLINE.md §5)
            let offline = required || OfflineFlag.isOn
            // Only provenance category, never filename, URL, track ID or credentials.
            func origin(_ source: StaticString) {
                guard let trace else { return }
                Journal.shared.trace(trace, "resolve.local_origin", [
                    .init("origin", fixed: source), .init("offline", offline),
                    .init("fresh", fresh), .init("safe", safe), .init("blend", blend),
                    .init("trackCacheEnabled", SettingsStore.shared.bool(TrackCachePlan.enabledKey))
                ])
            }
            if offline || (!fresh && !safe), let local = DownloadStore.shared.localURL(track.ref) {
                origin("download")
                return .init(source: .file(url: local, quality: DownloadStore.shared.quality(track.ref) ?? "Скачан"), via: nil)
            }
            if offline || (opportunistic && !fresh && !safe), let cached = WaveCache.shared.localURL(track.ref) {
                origin("wave")
                return .init(source: .file(url: cached, quality: WaveCache.shared.quality(track.ref) ?? "Офлайн"), via: nil)
            }
            // кэш прослушанных (`storage.cache_tracks`, TrackCache): лежит на диске — играет с него, в офлайне тоже
            if offline || (opportunistic && !fresh && !safe), let cached = TrackCache.shared.use(track.ref) {
                origin("track_cache")
                return .init(source: .file(url: cached.url, quality: cached.quality), via: nil)
            }
            // короткая память последних треков (COMMUNITY Э8): «назад» — с телефона; в офлайне тоже играет, если лежит
            if offline || (opportunistic && !fresh && !safe), let recent = RecentCache.shared.localURL(track.ref) {
                origin("recent")
                return .init(source: .file(url: recent, quality: RecentCache.shared.quality(track.ref) ?? ""), via: nil)
            }
            let stitched = blend ? BlendStitchCache.shared.localURL(track.ref, touch: true) : nil
            if let file = BlendStitchPlan.source(ref: track.ref, blendOn: blend, fresh: !offline && (fresh || safe),
                                                 stitched: stitched) {
                origin("blend_stitch")
                return .init(source: file, via: nil)
            }
            if required { throw CancellationError() }
            if offline { throw ServiceError(message: t("Нет в офлайне — скачай трек, пока есть сеть")) }
            return nil
        }
        // Explicit downloads and offline mode still win. A temporary cache
        // may only win after the authorized edition lookup is unavailable.
        if let local = try onDevice(opportunistic: !editionPreferred) { return local }
        let deferredCache = editionPreferred ? try onDevice() : nil
        let observer: (@Sendable (HTTP.PlaybackObservation) -> Void)?
        if let trace {
            observer = { event in
                var fields: [PlaybackTrace.Field] = [.init("endpoint", fixed: event.endpoint),
                    .init("svc", fixed: event.service), .init("requestMs", event.elapsedMs)]
                if let status = event.status { fields.append(.init("status", status)) }
                if let code = event.urlCode { fields += PlaybackTrace.failure(NSError(domain: NSURLErrorDomain, code: code)) }
                Journal.shared.trace(trace, event.stage, fields)
            }
        } else { observer = nil }
        let response: Result<MusicCore.Playable, Error>
        do {
            let resolved = try await HTTP.$playbackObserver.withValue(observer) {
                try await OfflineFlag.resolve(at: epoch) {
                    try await MusicCore.shared.playable(track, fresh: fresh, safe: safe, broken: broken, pin: pin,
                                                       editionOnly: deferredCache != nil, allowWidget: allowWidget)
                }
            }
            response = .success(resolved)
        } catch {
            response = .failure(error)
        }
        try Task.checkCancellation()
        // Пока разрешалась ссылка, мог включиться офлайн и завершиться скачивание. Даже
        // при отмене сетевой операции берём актуальный местный файл или ошибку офлайна.
        if epoch != OfflineFlag.revision || OfflineFlag.isOn, let local = try onDevice(required: true) { return local }
        guard pin == LibraryStore.shared.source(for: track.ref),
              !track.ref.hasPrefix("ym:") || censor == UserDefaults.standard.bool(forKey: "service.yandex.censor_tracks")
        else { throw CancellationError() }
        // A manual download may have completed while the edition lookup
        // was in flight. Its selected recording must still beat temporary audio.
        if deferredCache != nil, let downloaded = try onDevice(opportunistic: false) { return downloaded }
        if case .failure(let error) = response, deferredCache != nil {
            if error is CancellationError { throw error }
            if let local = try onDevice() { return local }
        }
        return try response.get()
    }

    /// Офлайн включили (`OfflineMode`, OFFLINE.md §9): из «Далее» уходит недоступное; играет недоступный —
    /// затихает и встаёт на паузу (следующий сам не стартует).
    func offlineChanged() {
        if OfflineFlag.isOn {
            discardRoomBlend()
            if soundCloudWidget != nil {
                pause()
                stopSoundCloudWidget()
                isLoading = false
            }
        }
        checkRenderInventory()
        if !OfflineFlag.isOn, holdsOfflineStop, let item = currentItem,
           item.status == .failed || (!loadIntent.autoplay && player.currentItem !== item) {
            // Отмененный поток и выбывший после ended элемент нельзя запустить playImmediately.
            // Только явный следующий Play загрузит A заново; сам выход в онлайн музыку не включает.
            if let current { pendingStart = legacySelection?.savedStart(ref: current.ref, seconds: item.status == .failed ? position : 0) }
            itemStatus = nil
            currentItem = nil
        }
        offlineStop = nil
        if let offlineFadeTask {
            offlineFadeTask.cancel()
            self.offlineFadeTask = nil
            applyVolumes()
        }
        if !OfflineFlag.isOn { BlendAnalysisHub.shared.forgetFailures() }
        guard OfflineFlag.isOn, !order.isEmpty else { return }
        dropPreload()
        let pruned = OfflineQueue.prune(order: order, pos: pos) { Self.isLocal(self.tracks[$0].ref) }
        order = pruned.order
        pos = pruned.pos
        saveSnapshot(force: true)
        guard let current, let item = currentItem else { return }
        // Склейка или недавно воспроизведённый файл может уже отсутствовать в индексе,
        // но открытая локальная дека остаётся доступной. Сетевой URL проверяем по самому item.
        if let url = (item.asset as? AVURLAsset)?.url {
            if url.isFileURL { return }
        } else if Self.isLocal(current.ref) { return }
        // Сохраняем намерение независимо от таймера: ended может прийти уже после fade или удаления A из AVQueuePlayer.
        offlineStop = .init(generation: loadToken, item: ObjectIdentifier(item))
        blend.abort()
        guard isPlaying, player.currentItem === item else { return }
        // Ручной Next или повтор той же записи могут произойти в любой из 12 пауз.
        let token = loadToken, deck = player, start = player.volume
        offlineFadeTask = Task {
            defer { if !Task.isCancelled { self.offlineFadeTask = nil } }
            await OfflineQueue.fade(
                while: { self.loadToken == token && self.currentItem === item && deck.currentItem === item },
                setGain: { deck.volume = start * $0 },
                finish: { self.pause(); self.applyVolumes() }
            )
        }
    }

    private func finishOfflineStop() {
        offlineFadeTask?.cancel()
        offlineFadeTask = nil
        if loadIntent.autoplay { pause() }
        applyVolumes()
    }

    /// Трек есть на телефоне — сыграет без сети.
    private static func isLocal(_ ref: String) -> Bool {
        DownloadStore.shared.localURL(ref) != nil || WaveCache.shared.localURL(ref) != nil ||
            TrackCache.shared.localURL(ref) != nil || RecentCache.shared.localURL(ref) != nil
    }

    private static func streamsHLS(_ source: StreamSource) -> Bool {
        if case .hls = source { return true }
        return false
    }

    private static func label(_ source: StreamSource) -> String {
        switch source {
        case let .file(_, quality), let .hls(_, quality): quality
        }
    }

    /// During an interruption a replacement is not automatically entitled to the old track's resume.
    /// A user-selected entry or a fresh URL for the same interrupted load can await the system decision.
    private func newLoadIntent(autoplay: Bool, fresh: Bool, userSelection: Bool) -> PlaybackLoadIntent {
        guard sessionActivation.interrupted else { return PlaybackLoadIntent(autoplay: autoplay) }
        guard autoplay, userSelection || (fresh && playingBeforeInterruption && interruptionOwner == loadToken - 1) else {
            return .paused
        }
        playingBeforeInterruption = true
        interruptionOwner = loadToken
        return .play
    }

    /// Загрузить трек на позиции pos. fresh — ссылка протухла, взять новую.
    private func load(autoplay: Bool, fresh: Bool = false, prepared: SharedItem? = nil, userSelection: Bool = false) {
        guard refreshPlaylistQueue(continuous: false) else { return }
        let environment = renderRevision
        naturalEndGate.clear()
        if autoplay { restoredUntouched = false }
        queueEnded = false
        guard let wanted = current else { return }
        // волна без сети: этого трека на телефоне нет — сразу к ближайшему подкачанному
        if isWave, !fresh, !WaveCache.shared.isOnline, !Self.isLocal(wanted.ref),
           let target = WaveCachePlan.nextPlayable(from: pos, refs: order.map { tracks[$0].ref }, isLocal: { Self.isLocal($0) }) {
            pos = target
        }
        guard let track = current else { return }
        if !fresh, privacySlot != legacySelection?.trackIndex || userSelection {
            hiddenOverlap = false
            advancePrivacy()
        }
        // A user seek of the still-unloaded restored row belongs to this exact previous selection.
        let restoredBeforeLoad = pendingStart?.target(for: legacySelection)
        let personalRate = resumedRoomSelection != nil && resumedRoomSelection == legacySelection ? rate : nil
        resumedRoomSelection = nil
        let deferredBeforeLoad = pendingLegacySeek?.target(for: legacySelection)
        pendingLegacySeek = nil
        loadToken += 1
        let token = loadToken
        let edition = editionStamp(for: track.ref)
        let selection = legacySelection
        loadIntent = newLoadIntent(autoplay: autoplay, fresh: fresh, userSelection: userSelection)
        // Таймер сна вышел на паузе: новый выбор человека он уже не останавливает.
        if autoplay, userSelection, let sleep, sleep.isDue(now: Date()) { self.sleep = nil }
        if !fresh {
            retried = false
            safeRetried = false
            brokenTried = false
            resetListening()
        }
        let safe = safeNext
        safeNext = false
        let broken = brokenNext
        brokenNext = false
        // откуда начать: свежая ссылка — с того же места, восстановленный трек — с запомненной секунды
        let start = deferredBeforeLoad ?? (fresh ? position : (restoredBeforeLoad ?? 0))
        pendingStart = nil
        blend.abort()
        stopRender()
        rateReturn.cancel()
        dropPreload()
        stopOutgoing()
        fadeIn = nil
        // звук — стоп сразу, но сам элемент снимаем, только когда есть ссылка на новый (Б1): пока ссылки нет,
        // фоновая задача держит процесс, а пульт уже показывает выбранную строку
        player.pause()
        isPlaying = false
        preloadFailure = nil
        BackgroundHold.shared.end(&loadHold)
        loadHold = BackgroundHold.shared.begin("track")
        currentItem = nil
        itemStatus = nil
        // Повторная смена источника во время запроса наследует позицию выбранного вхождения.
        position = start
        duration = Double(track.durationMs) / 1000
        endCap = nil
        endCapHit = false
        quality = nil
        servedBy = nil
        servedAlias = nil
        isLoading = true
        // свой звук трека («Для этого трека»), иначе общий тон и реверб и 1× (SPEC §4.3)
        if !fresh { applyTrackSound(for: track.ref) }
        if let personalRate, !hasTrackSound, !inRoom { applyRate(personalRate, user: false) }
        nowPlaying.update()
        let operation = Journal.shared.action(.load)
        let trace = traceAttempt(.current, ref: track.ref)
        beginClockTrace(trace)
        logMarkedAction("load")
        Journal.shared.trace(trace, "resolve.begin", [.init("svc", tag: track.service?.id.rawValue),
            .init("autoplay", autoplay), .init("fresh", fresh), .init("safe", safe), .init("broken", broken),
            .init("prepared", prepared?.ref == track.ref), .init("offlineMode", OfflineFlag.isOn)])
        resolvingTrack = Task {
            defer { if token == self.loadToken { self.resolvingTrack = nil } }
            do {
                guard token == self.loadToken, self.refreshPlaylistQueue(continuous: false) else { return }
                let incoming = prepared.flatMap { $0.ref == track.ref && self.editionCurrent($0.editionStamp) &&
                    (!OfflineFlag.isOn || $0.local) ? $0 : nil }
                let playable: MusicCore.Playable
                if let prepared, incoming == nil, prepared.handoffTime != nil || prepared.editionStamp != nil {
                    self.isLoading = false
                    self.lastFailedRef = track.ref
                    BackgroundHold.shared.end(&self.loadHold)
                    return
                }
                if let incoming { playable = incoming.playable }
                else { playable = try await Self.source(for: track, fresh: fresh, safe: safe, broken: broken, blend: self.blendOn, allowWidget: !self.inRoom, trace: trace) }
                guard token == self.loadToken, self.refreshPlaylistQueue(continuous: false) else {
                    Journal.shared.trace(trace, "resolve.stale")
                    Journal.shared.action(.cancel, op: operation)
                    return
                }
                guard self.editionCurrent(edition) else {
                    if self.provisionalItem == nil { self.sourceChanged(track.ref) }
                    return
                }
                Journal.shared.trace(trace, "resolve.ok", Self.traceSource(playable))
                let source = playable.source
                Journal.shared.action(Self.streamsHLS(source) ? .hls : .file, op: operation)
                self.playingPreview = playable.preview
                self.announce(playable.via, ref: track.ref)
                let pendingAtResolve = self.pendingLegacySeek
                let resolvedSelection = self.legacySelection
                let resolvedStart = pendingAtResolve?.target(for: resolvedSelection) ?? start
                if incoming == nil, !fresh, !safe, !broken, playable.via == nil,
                   await self.openRender(track, source: source, start: resolvedStart, token: token,
                                         revision: environment, pendingSeek: pendingAtResolve, edition: edition) { return }
                guard token == self.loadToken, self.refreshPlaylistQueue(continuous: false) else { return }
                guard self.editionCurrent(edition), self.editionCurrent(incoming?.editionStamp) else {
                    if self.provisionalItem == nil { self.sourceChanged(track.ref) }
                    return
                }
                // Refusing a graph admission because the PC now owns playback must
                // not fall through to a newly started local AVQueuePlayer.
                if PlaybackRenderAccess.blocksLocalStart(remoteActive: RemoteControl.shared.isActive, inRoom: self.inRoom) {
                    self.parkRenderAdmission(track, at: start)
                    return
                }
                // Resolve/RenderStream preparation suspended. The latest explicit seek of the
                // currently selected loading row wins; harmless queue reordering does not abort load.
                let latestSelection = self.legacySelection
                let deferred = latestSelection?.generation == token && latestSelection?.slot == selection?.slot &&
                    latestSelection?.ref == track.ref ? self.pendingLegacySeek?.target(for: latestSelection) : nil
                if deferred != nil { self.pendingLegacySeek = nil }
                let attachedStart = deferred ?? incoming?.handoffTime ?? start
                let item = incoming?.item ?? self.makeItem(source)
                self.quality = Self.label(source)
                self.isHLS = Self.streamsHLS(source)
                self.player.removeAllItems()
                self.attach(item)
                self.player.insert(item, after: nil)
                self.recordRoute("deck.attached")
                Journal.shared.trace(trace, "item.attached", Self.traceItem(item))
                if deferred != nil || deferredBeforeLoad != nil || attachedStart > 1 || incoming?.handoffTime != nil {
                    self.position = attachedStart
                    self.seekWatchingOutput(to: CMTime(seconds: attachedStart, preferredTimescale: 600),
                        item: item, generation: token, slot: self.active)
                }
                self.updateFades()
                RemovedTracks.shared.mark(track.ref, false)
                self.startPushPending = self.loadIntent.autoplay
                self.saveSnapshot(force: true)
                if self.loadIntent.autoplay, !self.playbackBlocked, self.activateSession(), self.loadIntent.autoplay {
                    self.expectClock(trace)
                    self.armOutputWatch()
                    Journal.shared.trace(trace, "play.requested", [.init("muted", self.player.isMuted),
                        .init("zeroVolume", self.player.volume == 0)])
                    self.player.playImmediately(atRate: self.effectiveRate)
                } else {
                    Journal.shared.trace(trace, "play.not_requested", [.init("autoplay", self.loadIntent.autoplay),
                        .init("blocked", self.playbackBlocked)])
                }
                self.isLoading = false
                self.nowPlaying.update(artworkFor: track)
                self.backfillCurrent(track)
                self.topUpAutoplay()
                self.refreshWaveCache()
            } catch {
                if let request = error as? SoundCloudWidgetRequest, token == self.loadToken,
                   self.refreshPlaylistQueue(continuous: false), token == self.loadToken,
                   self.current?.ref == track.ref, self.editionCurrent(edition),
                   !OfflineFlag.isOn, !self.inRoom, !self.playbackBlocked, !RemoteControl.shared.isActive {
                    let target = self.pendingLegacySeek?.target(for: self.legacySelection) ?? start
                    self.pendingLegacySeek = nil
                    self.player.removeAllItems()
                    BackgroundHold.shared.end(&self.loadHold)
                    self.beginSoundCloudWidget(request, start: target, trace: trace)
                    return
                }
                Journal.shared.trace(trace, token == self.loadToken ? "resolve.failed" : "resolve.stale_error", Self.traceError(error))
                Journal.shared.action(token == self.loadToken && !(error is CancellationError) ? .error : .cancel, op: operation)
                guard token == self.loadToken else { return }
                self.isLoading = false
                self.player.removeAllItems()
                BackgroundHold.shared.end(&self.loadHold)
                let retry = self.pendingLegacySeek?.target(for: self.legacySelection) ?? start
                self.failed(track, error, retryPosition: retry)
            }
        }
    }

    /// Длина, которой верить, и заодно обрыв элемента на ней (ставит `forwardPlaybackEndTime` и `endCap`): у YouTube-файла
    /// (googlevideo или скачанного) AVPlayer иногда насчитывает вдвое больше настоящей — тогда берём известную,
    /// `endCap` страхует `tick`. Только для iPhone: на Android (ExoPlayer) и ПК так не делать.
    private func capInflatedDuration(_ item: AVPlayerItem, reported: Double) -> Double {
        guard let track = current, track.service == .youtube,
              let url = (item.asset as? AVURLAsset)?.url, GVideo.isGVideo(url) || url.isFileURL else {
            endCap = nil
            return reported
        }
        let known = GVideo.duration(url) ?? Double(track.durationMs) / 1000
        let trusted = GVideo.trusted(known: known, reported: reported)
        if trusted < reported {
            item.forwardPlaybackEndTime = CMTime(seconds: trusted, preferredTimescale: 600)
            endCap = trusted
        } else {
            endCap = nil
        }
        return trusted
    }

    /// Следить за готовностью элемента: не открылся — ещё раз со свежей ссылкой, потом пропуск.
    private func attach(_ item: AVPlayerItem) {
        currentItem = item
        routeTrace.identify(item).attached = routeTrace.generation
        itemStatus = item.publisher(for: \.status)
            .receive(on: DispatchQueue.main)
            .sink { [weak self, weak item] status in
                MainActor.assumeIsolated {
                    guard let self, let item, item === self.currentItem, status == item.status else { return }
                    // KVO проходит через receive(on:). Нативная очередь уже могла сменить A на B
                    // до доставки didPlayToEnd. Ошибка при пустой деке всё ещё требует восстановления.
                    let native = self.player.currentItem
                    guard native === item || (native == nil && status == .failed) else { return }
                    if let trace = self.currentTrace, trace.generation == self.loadToken {
                        Journal.shared.trace(trace, "item.status", Self.traceItem(item) + (status == .failed ? Self.traceError(item.error) : []))
                    }
                    switch status {
                    case .readyToPlay:
                        self.failStreak = 0
                        let identity = self.routeTrace.identify(item)
                        if identity.prepared < 0 { identity.prepared = self.routeTrace.generation }
                        // ссылка и буфер есть, звук пошёл — фоновую задачу дальше держит сам звук
                        BackgroundHold.shared.end(&self.loadHold)
                        let seconds = item.duration.seconds
                        if seconds.isFinite, seconds > 0 { self.duration = self.capInflatedDuration(item, reported: seconds) }
                        // эквалайзер и выравниватель — у файла (HLS их не пропускает)
                        if !self.isHLS {
                            let deck = self.blendDeck(for: item, on: self.player, hls: false)
                            AudioTap.attach(to: item, leveler: self.current?.loudness == nil, blend: deck.dsp)
                            self.recordRoute("deck.ready")
                        }
                        self.nowPlaying.update()
                    case .failed:
                        if self.holdsOfflineStop {
                            BackgroundHold.shared.end(&self.loadHold)
                            self.finishOfflineStop()
                            return // отмена потока в офлайне не означает, что A дослушан или что надо загрузить B
                        }
                        if item === self.provisionalItem { self.lastFailedRef = self.current?.ref; return }
                        if let deck = self.blendDecks[ObjectIdentifier(item)], self.blend.onDeckError(deck) { return }
                        guard let track = self.current else { return }
                        if let reason = item.error, FallbackGate.isNetwork(reason) {
                            // Transport never proves this provider or track is broken. Preserve the actual error.
                            BackgroundHold.shared.end(&self.loadHold)
                            self.failed(track, reason)
                            return
                        }
                        if !self.retried {
                            self.retried = true
                            self.load(autoplay: self.loadIntent.autoplay, fresh: true)
                        } else if !self.safeRetried {
                            self.safeRetried = true
                            self.safeNext = true
                            self.load(autoplay: self.loadIntent.autoplay, fresh: true)
                        } else if !self.brokenTried {
                            self.brokenTried = true
                            self.brokenNext = true
                            self.load(autoplay: self.loadIntent.autoplay, fresh: true)
                        } else {
                            BackgroundHold.shared.end(&self.loadHold)
                            self.failed(track, item.error ?? ServiceError(message: "поток не открылся"))
                        }
                    default:
                        break
                    }
                }
            }
    }

    /// Всплывашка «Играет из … — в … недоступен»: одна на трек (`FallbackNotice`).
    private func announce(_ via: FallbackVia?, ref: String) {
        servedBy = via?.service
        servedAlias = via.map { (ref: ref, via: $0) }
        let notice = FallbackNotice.next(via, ref: ref, shown: fallbackShown, lang: currentLang())
        fallbackShown = notice.shown
        guard let text = notice.text, !isRecapQueue else { return }
        returnRef = FallbackNotice.canReturn(via) ? ref : nil
        fallbackNote = text
        message = text
    }

    /// Подпись «играет с SoundCloud» у текущего трека из резерва (nil — не нужна): строка трека, мини- и полный плеер.
    func playsFrom(for track: Track) -> String? {
        guard track.ref == current?.ref else { return nil }
        return PlaysFrom.label(ref: track.ref, served: servedBy, lang: currentLang())
    }

    /// У сообщения плеера есть кнопка «Вернуть»: это тост резерва после сбоя у играющего трека.
    func offersReturn(_ text: String) -> Bool {
        text == fallbackNote && returnRef != nil && returnRef == current?.ref
    }

    /// «Вернуть» в тосте резерва: тот же трек снова со своего сервиса, с того же места. Новый запуск (не `broken`,
    /// не `fresh`) сам снимает замену после сбоя; свой поток снова не откроется — резерв по тем же правилам (как ПК).
    func returnOwn() {
        guard let track = current, track.ref == returnRef else { return }
        returnRef = nil
        fallbackShown = nil
        pendingLegacySeek = legacySelection?.savedStart(ref: track.ref, seconds: position)
        load(autoplay: loadIntent.autoplayForReload(isPlaying: isPlaying, isLoading: isLoading))
    }

    private func failed(_ track: Track, _ error: Error, retryPosition: Double? = nil) {
        lastFailedRef = track.ref
        if provisionalItem != nil { return }
        failedListening = true
        if FallbackGate.keepsCurrent(error) {
            // Keep the row/position. Clear the unusable item so the next explicit Play resolves this track
            // again instead of calling playImmediately on a failed item. No automatic queue walk/retry loop.
            let seconds = retryPosition ?? position
            pause()
            blend.abort()
            dropPreload()
            itemStatus = nil
            currentItem = nil
            player.removeAllItems()
            isLoading = false
            isPlaying = false
            position = seconds
            pendingStart = legacySelection?.savedStart(ref: track.ref, seconds: seconds)
            failStreak = 0
            if !ServiceErrorText.isCancellation(error) && !isRecapQueue { message = ServiceErrorText.text(error) }
            nowPlaying.update()
            return
        }
        if RemovedTracks.isRemoved(ref: track.ref, error: error) { RemovedTracks.shared.mark(track.ref, true) }
        // в итогах молча: неоткрывшийся трек топа заменяет следующий
        if !isRecapQueue {
            message = t("Не играет «{title}»: {reason}", ["title": track.title, "reason": ServiceErrorText.text(error, service: servedBy.flatMap(Service.init(id:)) ?? Service(ref: track.ref))])
        }
        failStreak += 1
        // не открылась вся очередь подряд — стоп
        guard failStreak < order.count else {
            failStreak = 0
            pause()
            return
        }
        // пропустить трек; очередь кончилась — просто стоп
        if let target = QueueMath.nextPos(pos, length: order.count, repeat: loopMode == .one ? .off : loopMode, manual: true),
           target != pos {
            pos = target
            load(autoplay: loadIntent.autoplay)
        } else {
            failStreak = 0
        }
    }

    private func preloadTargetMatches(_ target: Int, ref: String) -> Bool {
        guard order.indices.contains(pos), order.indices.contains(target), target != pos,
              QueueMath.nextPos(pos, length: order.count, repeat: loopMode, manual: false) == target,
              tracks.indices.contains(order[target]) else { return false }
        if let staged = preloaded, staged.pos == target {
            if staged.slot != order[target] { return false }
            if (!blend.isActive || blend.phase == .prerolling), !editionCurrent(staged.editionStamp) { return false }
        }
        return tracks[order[target]].ref == ref && playlistAllows(order[target])
    }

    /// A preference is not a request to interrupt the currently audible song.
    /// Drop only preloaded/preroll work so the next load reads the new setting.
    func editionPreferenceChanged() {
        editionPreferenceRevision &+= 1
        if let pair = roomDeck, !roomEditionCurrent(pair) { discardRoomBlend() }
        if !OfflineFlag.isOn, isLoading, provisionalItem == nil, let track = current, track.ref.hasPrefix("ym:") {
            sourceChanged(track.ref)
            return
        }
        guard !blend.isActive || blend.phase == .prerolling else { return }
        if preloaded?.ref.hasPrefix("ym:") == true || nextTrackPreview?.ref.hasPrefix("ym:") == true {
            dropPreload()
        }
    }

    private func dropPreload() {
        deferredWidgetRef = nil
        if rendered != nil, blend.phase != .idle { blend.cancel() }
        cancelPlain()
        preloadLease.invalidate()
        if let preloaded {
            if preloaded.forBlend, blend.phase != .idle {
                // это B сведения: затихнет и отпустится сам (`release`)
                blend.cancel()
            } else if preloaded.onStandby {
                recordRoute("standby.removing")
                standby.removeAllItems()
            } else {
                recordRoute("queued.removing")
                player.remove(preloaded.item)
            }
        }
        preloaded = nil
        preloadStatus = nil
    }

    // MARK: - Время и переходы

    private func tick(deck: Int) {
        guard refreshPlaylistQueue() else { return }
        guard InstalledBuildAccess.shared.permitsUse else {
            if decks[deck].rate != 0 { suspendForBuildAccess() }
            return
        }
        // Пока последняя точная перемотка не завершена, item ещё может отдавать старое время.
        // Нельзя вернуть его в историю или запустить переход по прежней границе endCap.
        guard outputSeekPending == nil, deck == active, let item = currentItem, player.currentItem === item else { return }
        let generation = loadToken, time = item.currentTime()
        guard let seconds = PlaybackLegacyOwnership.tick(logical: currentItem.map(ObjectIdentifier.init),
            native: player.currentItem.map(ObjectIdentifier.init), observed: ObjectIdentifier(item),
            callbackSlot: deck, activeSlot: active, sampledGeneration: generation, currentGeneration: loadToken,
            actualSeconds: time.seconds) else { return }
        // The periodic callback merely woke us. Its queued CMTime may belong to a released item
        // on this reused physical slot. Trace/history, end cap and Blend all use the same actual clock.
        traceProgress(time, on: deck)
        listened(at: seconds)
        position = seconds
        armTrackFade()
        // Не ставить B в AVQueuePlayer и не запускать новый переход, пока A должен остановиться.
        guard !holdsOfflineStop else { return }
        if keepLyricLoop(at: seconds) { return }
        // AVPlayer насчитал длину вдвое больше — после настоящего конца тишина; штатный конец даёт
        // `forwardPlaybackEndTime`, а если не сработал (+1 с) — обрываем сами
        if let cap = endCap {
            if seconds < cap {
                endCapHit = false
            } else if seconds >= cap + 1.0, !endCapHit, currentItem === item,
                      active == deck, loadToken == generation, player.currentItem === item {
                endCapHit = true
                // следующий в очереди этой деки — переходим сами; иначе старая дека не должна дальше играть «тишину»
                if let preloaded, !preloaded.onStandby { player.advanceToNextItem() } else { player.pause() }
                itemEnded(ObjectIdentifier(item))
                return
            }
        }
        if startPushPending, isPlaying, seconds > 0.2, !inRoom {
            startPushPending = false
            saveSnapshot(force: true)
        } else {
            saveSnapshot()
        }
        // Тик, уже поставленный в очередь до паузы или звонка, ещё обновляет позицию,
        // но не должен заново начинать подготовку B после остановки контроллера.
        guard duration > 0, loadIntent.autoplay, !sessionActivation.interrupted else { return }
        topUpFixedTempo()
        // сведение ведёт переход само — обычная подгрузка и кроссфейд не нужны
        if considerBlend(seconds: seconds) { return }
        let crossfade = overlapSec
        if duration - seconds < max(Self.preloadLead, crossfade + 10) {
            preloadNext()
        }
        // последний трек очереди, до конца ≤ 60 с, а похожие / волна так и не дописались — ещё попытка (Б1)
        if Autoplay.needsLastCall(left: order.count - pos - 1, remaining: duration - seconds), Date() >= topUpRetryAt {
            topUpRetryAt = Date().addingTimeInterval(Autoplay.retrySec)
            topUpAutoplay()
        }
        // кроссфейд: следующий готов во второй деке — за N секунд (реальных, со скоростью) до конца он
        // начинает играть поверх
        if crossfade > 0, outgoing == nil, sleep?.isEndOfTrack != true, let preloaded, preloaded.onStandby,
           !preloaded.forBlend, !preloaded.withoutOverlap,
           preloaded.item.status == .readyToPlay, order.indices.contains(preloaded.pos) {
            let next = tracks[order[preloaded.pos]]
            let span = Fades.overlapSpan(seconds: crossfade, outgoing: duration, incoming: Double(next.durationMs) / 1000)
            if span > 0, (duration - seconds) / Double(max(effectiveRate, 0.5)) <= span {
                startCrossfade(span: span)
            }
        }
    }

    /// Подгрузить следующий трек. Без кроссфейда — в очередь той же деки (AVQueuePlayer перейдёт без
    /// паузы); с кроссфейдом — во вторую деку, на паузе и без звука (буферизуется заранее). «Бесшовное»
    /// выключено (и нет кроссфейда) — следующий грузится, когда текущий кончился, с короткой паузой.
    /// Таймер сна «конец трека» — следующий не подгружается.
    private func preloadNext() {
        guard finishingPlaylistSlot == nil else { return }
        guard lyricLoop == nil, preloaded == nil, !preloadLease.isActive, outgoing == nil, loopMode != .one,
              Date() >= preloadRetryAt, sleep?.isEndOfTrack != true, let currentItem,
              player.currentItem === currentItem,
              let target = QueueMath.nextPos(pos, length: order.count, repeat: loopMode, manual: false),
              target != pos, order.indices.contains(target), tracks.indices.contains(order[target]) else { return }
        let requestedSlot = order[target]
        guard playlistAllows(requestedSlot) else { return }
        let track = tracks[requestedSlot]
        guard deferredWidgetRef != track.ref, gapless || (overlapSec > 0 && !needsSingleDeckFallback(to: track.ref)) else { return }
        let token = loadToken
        let edition = editionStamp(for: track.ref)
        let lease = preloadLease.begin(position: target, ref: track.ref)
        let trace = traceAttempt(.preload, ref: track.ref)
        Journal.shared.trace(trace, "resolve.begin", [.init("svc", tag: track.service?.id.rawValue)])
        Task {
            defer { self.preloadLease.finish(lease) }
            @MainActor func stillOwnsRequest() -> Bool {
                self.preloadLease.owns(lease) && token == self.loadToken && self.currentItem === currentItem &&
                    self.player.currentItem === currentItem && self.preloaded == nil && self.outgoing == nil &&
                    self.sleep?.isEndOfTrack != true && self.preloadTargetMatches(target, ref: track.ref) &&
                    self.order[target] == requestedSlot &&
                    self.editionCurrent(edition)
            }
            guard stillOwnsRequest() else { return }
            let playable: MusicCore.Playable
            do {
                playable = try await Self.source(for: track, fresh: false, blend: self.blendOn, allowWidget: !self.inRoom, trace: trace)
            } catch {
                if error is SoundCloudWidgetRequest {
                    if stillOwnsRequest() { self.deferredWidgetRef = track.ref }
                    Journal.shared.trace(trace, "sc.widget.deferred")
                    return
                }
                Journal.shared.trace(trace, stillOwnsRequest() ? "resolve.retry" : "resolve.stale_error", Self.traceError(error))
                guard stillOwnsRequest() else { return }
                // Строка в журнал без ссылок и повтор со свежим источником, только для текущего запроса.
                let reason = PreloadMiss.describe(error)
                if self.preloadFailure?.ref != track.ref {
                    CrashLog.warn("подгрузка следующего не удалась: \(reason), пробую со свежей ссылкой")
                }
                self.preloadFailure = (track.ref, reason)
                do {
                    playable = try await Self.source(for: track, fresh: true, blend: self.blendOn, allowWidget: !self.inRoom, trace: trace)
                } catch {
                    Journal.shared.trace(trace, stillOwnsRequest() ? "retry.failed" : "retry.stale_error", Self.traceError(error))
                    if stillOwnsRequest() { self.preloadRetryAt = Date().addingTimeInterval(5) }
                    return
                }
            }
            guard stillOwnsRequest() else { Journal.shared.trace(trace, "resolve.stale"); return }
            Journal.shared.trace(trace, "resolve.ok", Self.traceSource(playable))
            // После неудачного сведения не переиспользуем вторую деку для обычного кроссфейда.
            let overlap = self.overlapSec > 0 && !self.needsSingleDeckFallback(to: track.ref)
            // В режиме проверки удерживаем B отдельно: AVQueuePlayer не может сам запустить закрытый слот.
            let separate = overlap || (self.playlistQueue?.links[requestedSlot] != nil && self.playlistStamp?.limit != nil)
            guard self.gapless || overlap else { return }
            self.preloadFailure = nil
            let source = playable.source
            let item = self.makeItem(source)
            if separate {
                let deck = self.standby
                deck.pause()
                if deck.currentItem != nil { self.recordRoute("standby.replacing") }
                deck.removeAllItems()
                deck.volume = 0
                deck.insert(item, after: nil)
            } else {
                self.player.insert(item, after: currentItem)
            }
            let hls = Self.streamsHLS(source)
            self.preloaded = Preloaded(pos: target, ref: track.ref, item: item, onStandby: separate, quality: Self.label(source), hls: hls, via: playable.via, preview: playable.preview, withoutOverlap: !overlap, slot: requestedSlot, editionStamp: edition)
            if !hls {
                let leveler = track.loudness == nil
                self.preloadStatus = item.publisher(for: \.status)
                    .receive(on: DispatchQueue.main)
                    .sink { [weak item] status in
                        MainActor.assumeIsolated {
                            guard status == .readyToPlay, let item,
                                  self.preloaded?.item === item || self.currentItem === item else { return }
                            let deck = self.blendDeck(for: item, on: self.standbyOrPlayer(holding: item), hls: false)
                            AudioTap.attach(to: item, leveler: leveler, blend: deck.dsp)
                            self.routeTrace.identify(item).prepared = self.routeTrace.generation
                            self.recordRoute("preload.ready")
                        }
                    }
            }
        }
    }

    private func needsSingleDeckFallback(to ref: String) -> Bool {
        guard let current, let currentItem else { return false }
        let deck = blendDecks[ObjectIdentifier(currentItem)]
        return blend.needsSingleDeckFallback(current.ref, ref, on: deck)
    }

    /// Кроссфейд: ушедшая дека затихает за span секунд, подгруженный во второй деке начинает играть и
    /// нарастает. Для истории и волны ушедший трек — дослушан.
    private func startCrossfade(span: Double) {
        guard InstalledBuildAccess.shared.permitsUse, let next = preloaded, next.onStandby else { return }
        guard preloadTargetMatches(next.pos, ref: next.ref), !needsSingleDeckFallback(to: tracks[order[next.pos]].ref) else {
            dropPreload()
            return
        }
        guard activateSession(), loadIntent.autoplay else { return }
        let old = player
        recordRoute("handoff.crossfade_before", priority: 2)
        flightOldItem = old.currentItem; flightNextItem = next.item; flightOldOp = currentTrace?.id ?? 0; flightOldHLS = isHLS
        let oldGain = trackGain()
        finishPlay(skipped: false)
        preloaded = nil
        preloadStatus = nil
        active = 1 - active
        outgoing = (old, Date(), span, oldGain)
        fadeIn = (Date(), span)
        advance(to: next)
        player.volume = 0
        player.playImmediately(atRate: effectiveRate)
        isPlaying = true
        updateFades()
    }

    /// An already-rolling standby becomes primary without a second timeControlStatus notification.
    private func rememberPrimaryAtHandoff() {
        nativeAdvancing = player.timeControlStatus == .playing
        guard loadIntent.autoplay, !sessionActivation.interrupted, let item = currentItem,
              player.currentItem === item, player.timeControlStatus != .paused else { return }
        lastPlayingGeneration = loadToken
    }

    /// Текущий трек сменился сам на подгруженный: позиция, история, подписи. Сам звук уже идёт (AVQueuePlayer
    /// перешёл или вторая дека включилась).
    private func advance(to next: Preloaded) {
        pos = next.pos
        loadToken += 1
        let trace = traceAttempt(.promoted, ref: next.ref)
        beginClockTrace(trace)
        expectClock(trace)
        var handoff: [PlaybackTrace.Field] = [.init("standby", next.onStandby), .init("hls", next.hls),
            .init("via", tag: next.via?.service.rawValue)]
        if next.forBlend { handoff.append(.init(blendID: blend.traceId)) }
        Journal.shared.trace(trace, "handoff", handoff + Self.traceItem(next.item))
        loadIntent = .play
        retried = false
        safeRetried = false
        brokenTried = false
        advancePrivacy()
        resetListening()
        // The DJ incoming item is already rolling, sometimes tens of seconds in. Publish
        // its own clock to Now Playing and sync on the first frame; never seek the item.
        let incomingTime = next.item.currentTime().seconds
        position = incomingTime.isFinite ? max(0, incomingTime) : 0
        quality = next.quality
        playingPreview = next.preview
        if let ref = current?.ref { announce(next.via, ref: ref) }
        isHLS = next.hls
        if let track = current {
            duration = Double(track.durationMs) / 1000
            endCap = nil
            endCapHit = false
            applyTrackSound(for: track.ref)
        }
        attach(next.item)
        if let current { nowPlaying.update(artworkFor: current) }
        rememberPrimaryAtHandoff()
        armOutputWatch()
        flightStarted = (trace.id, BlendClock.now(), 0)
        currentFlight(.attached)
        outputSnapshot("output.attached")
        armHandoffRouteProbe(trace, item: next.item)
        saveSnapshot(force: true)
        topUpAutoplay()
        refreshWaveCache()
    }

    /// Уходящая дека замолкает и освобождается.
    private func stopOutgoing() {
        guard let outgoing else { return }
        if let old = flightOldItem, let next = flightNextItem, next === currentItem, next === player.currentItem,
           old === outgoing.deck.currentItem, let trace = currentTrace {
            recordFlight(trace, .retiring, item: old, deck: blendDecks[ObjectIdentifier(old)], hls: flightOldHLS,
                         oldOp: flightOldOp, owner: outgoing.deck)
            flightOldItem = nil; flightNextItem = nil
        }
        outgoing.deck.pause()
        outgoing.deck.removeAllItems()
        outgoing.deck.volume = 0
        self.outgoing = nil
    }

    /// Native AVQueuePlayer may already hold B when the delayed end of A arrives. Park both physical
    /// decks without advancing the visible A or counting it twice. Only explicit play or an authorized
    /// interruption resume consumes the deferred end. A manual seek reloads A at its selected position.
    private func parkLateNaturalEnd() {
        let savedPosition = position
        player.pause()
        blend.abort()
        stopOutgoing()
        dropPreload()
        fadeIn = nil
        itemStatus = nil
        currentItem = nil // ignore repeated end/KVO belonging to either old item
        player.removeAllItems()
        startPushPending = false
        isPlaying = false
        isLoading = false
        position = savedPosition
        if let track = current { pendingStart = legacySelection?.savedStart(ref: track.ref, seconds: savedPosition) }
        if sleep?.isEndOfTrack == true { sleep = nil; loadIntent = .paused }
        if let trace = currentTrace { Journal.shared.trace(trace, "end.parked") }
        nowPlaying.update()
    }

    private func resumeParkedNaturalEnd() -> Bool {
        guard naturalEndGate.take(loadToken), current != nil else { return false }
        finishPlay(skipped: false)
        // No physical B is trusted after the park. Pick the current queue's real successor; repeat
        // one repeats A and explicit Play at the very end starts the selected final track again.
        let target = QueueMath.nextPos(pos, length: order.count, repeat: loopMode, manual: false) ?? pos
        pendingStart = nil
        pos = target
        load(autoplay: true)
        return true
    }

    /// Доиграв последний элемент, AVQueuePlayer вынимает его из очереди: перемотка и «Играть» по пустой деке
    /// ничего не делают. Для повтора и остановки в конце возвращаем тот же элемент, без новой загрузки.
    private func returnEndedItem() {
        guard rendered == nil, let item = currentItem, item.status == .readyToPlay else { return }
        guard player.currentItem == nil else { return returnAfterRemoval(item) }
        player.insert(item, after: nil)
    }

    /// `didPlayToEnd` приходит раньше, чем плеер вынет элемент. Вставленный до этого тут же «доигрывает» ещё раз,
    /// поэтому ждём пустую деку. Новая загрузка, другой трек или другая дека ожидание отменяют.
    private func returnAfterRemoval(_ item: AVPlayerItem) {
        let deck = player, token = loadToken
        endedItemReturn = deck.publisher(for: \.currentItem)
            .filter { $0 == nil }
            .first()
            .receive(on: DispatchQueue.main)
            .sink { [weak self, weak deck, weak item] _ in
                MainActor.assumeIsolated {
                    guard let self, let deck, let item, token == self.loadToken, self.player === deck,
                          self.currentItem === item, deck.currentItem == nil else { return }
                    deck.insert(item, after: nil)
                    guard self.loadIntent.autoplay, !self.queueEnded, !self.playbackBlocked, !self.holdsOfflineStop,
                          !self.sessionActivation.interrupted else { return }
                    deck.playImmediately(atRate: self.effectiveRate)
                }
            }
    }

    // Виджет существует только для текущей строки. Смена поколения снимает его
    // обработчики до того, как следующая дека получит право играть.
    private func stopSoundCloudWidget() {
        guard let widget = soundCloudWidget else { return }
        widget.stop()
        soundCloudWidget = nil
        nativeAdvancing = false
        isPlaying = false
    }

    private func beginSoundCloudWidget(_ request: SoundCloudWidgetRequest, start: Double, trace: PlaybackTrace.Attempt) {
        let widget = SoundCloudWidgetPlayer(request: request)
        soundCloudWidget = widget
        playingPreview = false
        quality = "SoundCloud"
        lastFailedRef = nil
        lastTick = nil
        nativeAdvancing = false
        position = start
        if start > 0 { widget.seek(start) }
        applyVolumes()
        Journal.shared.trace(trace, "sc.widget.open")
        widget.receive = { [weak self, weak widget] event, seconds in
            guard let self, let widget, self.soundCloudWidget === widget,
                  self.current?.ref == "sc:\(request.id)", trace.generation == self.loadToken else { return }
            self.widgetEvent(event, widget: widget, seconds: seconds, trace: trace)
        }
        widget.start()
    }

    private func widgetEvent(_ event: SoundCloudWidgetPlayer.Event, widget: SoundCloudWidgetPlayer,
                             seconds: Double, trace: PlaybackTrace.Attempt) {
        guard !OfflineFlag.isOn, !playbackBlocked, InstalledBuildAccess.shared.permitsUse,
              !inRoom, !RemoteControl.shared.isActive, refreshPlaylistQueue(), soundCloudWidget === widget else {
            if soundCloudWidget === widget { pause(); stopSoundCloudWidget(); isLoading = false }
            return
        }
        switch event {
        case .ready:
            isLoading = false
            if seconds > 0 { duration = seconds }
            Journal.shared.trace(trace, "sc.widget.ready")
            if loadIntent.autoplay, !sessionActivation.interrupted, activateSession() { widget.play() }
        case .play:
            guard !sessionActivation.interrupted, activateSession() else { widget.pause(); return }
            loadIntent = .play
            queueEnded = false
            isPlaying = true
            lastTick = nil
            Journal.shared.trace(trace, "sc.widget.play")
        case .pause:
            isPlaying = false
            nativeAdvancing = false
            lastTick = nil
            saveSnapshot(force: true)
        case .progress:
            guard isPlaying, loadIntent.autoplay else { return }
            nativeAdvancing = seconds > position
            applyVolumes()
            listened(at: seconds)
            position = seconds
            if keepLyricLoop(at: seconds) { return }
            saveSnapshot()
            return
        case .seek:
            lastTick = nil
            position = seconds
        case .error:
            loadIntent = .paused
            isLoading = false
            isPlaying = false
            nativeAdvancing = false
            Journal.shared.trace(trace, "sc.widget.error")
        case .finish:
            guard loadIntent.autoplay, !sessionActivation.interrupted, !endPlaylistPass() else { return }
            Journal.shared.trace(trace, "sc.widget.finish")
            isPlaying = false
            nativeAdvancing = false
            finishPlay(skipped: false)
            let end = QueueMath.naturalEnd(pos: pos, length: order.count, repeat: loopMode,
                                           sleepAtEnd: sleep?.isEndOfTrack == true)
            switch end {
            case .replay:
                load(autoplay: true)
            case .advance:
                if let next = QueueMath.nextPos(pos, length: order.count, repeat: loopMode, manual: false) {
                    pos = next
                    load(autoplay: true)
                } else { pause(); queueEnded = true; position = 0 }
            case .pause(let target):
                sleep = nil
                if let target, target != pos { pos = target; load(autoplay: false) }
                else { pause(); position = 0; queueEnded = target == nil; widget.seek(0) }
            }
        }
        nowPlaying.update()
    }

    private func itemEnded(_ id: ObjectIdentifier?) {
        guard let id, let currentItem, ObjectIdentifier(currentItem) == id else { return }
        guard !endPlaylistPass(), refreshPlaylistQueue() else { return }
        if let pair = roomDeck, pair.a === currentItem, pair.frame != nil, loadIntent.autoplay,
           !playbackBlocked, !holdsOfflineStop, sleep?.isEndOfTrack != true { return }
        guard InstalledBuildAccess.shared.permitsUse else { pause(); return }
        switch naturalEndGate.receive(generation: loadToken, autoplay: loadIntent.autoplay,
                                      interrupted: sessionActivation.interrupted, offline: holdsOfflineStop) {
        case .park, .parkAtSeek: parkLateNaturalEnd(); return
        case .duplicate: return
        case .proceed: break
        case .offline:
            // Реальный конец A раньше отложенной паузы. Запрет имеет приоритет и над DJ, и над повтором.
            if sleep?.isEndOfTrack == true { sleep = nil }
            finishPlay(skipped: false)
            finishOfflineStop()
            return
        }
        if keepLyricLoop(at: currentItem.currentTime().seconds, ended: true) { return }
        let end = QueueMath.naturalEnd(pos: pos, length: order.count, repeat: loopMode, sleepAtEnd: sleep?.isEndOfTrack == true)
        // A доиграл посреди сведения — на B, если таймер не попросил остановиться.
        if sleep?.isEndOfTrack != true,
           blend.isActive || blend.phase == .prerolling,
           blend.finishNow(naturalEnd: true) { return }
        finishPlay(skipped: false)
        switch end {
        case let .pause(target):
            sleep = nil
            loadIntent = .paused
            blend.abort()
            dropPreload()
            if let target, target != pos {
                pos = target
                load(autoplay: false)
            } else {
                player.pause()
                returnEndedItem()
                seek(to: 0)
                queueEnded = target == nil
            }
            return
        case .replay:
            returnEndedItem()
            seek(to: 0)
            player.playImmediately(atRate: effectiveRate)
            return
        case .advance:
            break
        }
        // A pending beatmix cue must not turn into a raw advance at a
        // transition-only offset when the outgoing item has ended.
        if let next = preloaded, !preloadTargetMatches(next.pos, ref: next.ref) { dropPreload() }
        if preloaded?.forBlend == true { dropPreload() }
        if let next = preloaded, next.onStandby, !next.withoutOverlap,
           order.indices.contains(next.pos), needsSingleDeckFallback(to: tracks[order[next.pos]].ref) {
            dropPreload()
        }
        if let next = preloaded {
            preloaded = nil
            preloadStatus = nil
            if next.onStandby {
                // кроссфейд не успел (следующий не был готов) — вторая дека включается сразу, без наложения
                active = 1 - active
                fadeIn = nil
                advance(to: next)
                guard activateSession(), loadIntent.autoplay else { return }
                player.playImmediately(atRate: effectiveRate)
                isPlaying = true
            } else {
                // AVQueuePlayer уже перешёл на подгруженный трек сам
                advance(to: next)
            }
            updateFades()
            return
        }
        let target = QueueMath.nextPos(pos, length: order.count, repeat: loopMode, manual: false)
        let nextRef = target.map { tracks[order[$0]].ref }
        if let reason = PreloadMiss.reason(PreloadMiss.Facts(
            hasNext: target != nil, gapless: gapless || overlapSec > 0, preloading: preloadLease.isActive,
            failure: preloadFailure.flatMap { $0.ref == nextRef ? $0.reason : nil },
            blend: blendOn, durationKnown: duration > 0, topUpPending: autoplayLoading || waveMoreLoading)) {
            CrashLog.warn("следующий не подгружен заранее: \(reason)")
        }
        guard let target else {
            // очередь кончилась
            BlendAnalysisHub.shared.stopFollowing()
            player.pause()
            returnEndedItem()
            seek(to: 0)
            queueEnded = true
            return
        }
        pos = target
        load(autoplay: true)
    }

    /// В режиме темпа не включаем обычное автопродолжение: порция подбирается под исходный BPM и только дописывается.
    private func topUpFixedTempo() {
        guard let session = tempoRefill, scopedTempoTarget != nil else { return }
        let hub = BlendAnalysisHub.shared
        let queue = session.queue, owner = session.owner
        let revision = tempoQueueRevision, entry = legacySelection
        let stillCurrent: FixedTempoRefill.IsCurrent = { [weak self, weak buffer = session.buffer] in
            guard let self, let buffer else { return false }
            return self.tempoRefill?.buffer === buffer && self.queueId == queue &&
                self.tempoQueueRevision == revision && self.legacySelection == entry &&
                PlaybackSnapshotStore.accountKey(AccountStore.shared.user?.id) == owner &&
                !self.inRoom && !self.isRecapQueue && !self.playbackBlocked &&
                !RemoteControl.shared.isActive && hub.canPrepareTempo
        }
        guard stillCurrent(), isPlaying, !queueEnded, loopMode != .one, sleep?.isEndOfTrack != true else { return }

        let left = order.count - pos - 1
        guard left < 3 else { return }
        let eligible: FixedTempoRefill.Eligible = { [weak self] track in
            guard let self else { return false }
            return track.available && !self.tracks.contains { $0.ref == track.ref } &&
                !LibraryStore.shared.isDisliked(track.ref) &&
                ArtistPrefs.level(SettingsStore.shared.artistPrefs, track: track) != .never
        }
        if outgoing == nil, !blendHold, !blend.isActive, blend.phase != .prerolling {
            let ready = session.buffer.takeReady(left: left, eligible: eligible)
            if !ready.isEmpty {
                for track in ready {
                    tracks.append(track)
                    order.append(tracks.count - 1)
                    autoIndices.insert(tracks.count - 1)
                }
                return
            }
        }
        session.buffer.startSearch(left: left, stillCurrent: stillCurrent, eligible: eligible) { track in
            guard stillCurrent(), eligible(track) else { return false }
            return (try? await MusicCore.shared.playable(track, pin: LibraryStore.shared.source(for: track.ref))) != nil
        }
    }

    /// «Авто похожие»: до конца очереди меньше трёх треков — дописать похожие (повтор трека — не надо).
    private func topUpAutoplay() {
        guard finishingPlaylistSlot == nil else { return }
        // офлайн: похожие и волна — из сети, не добираем; в комнате очередь только общая
        guard !OfflineFlag.isOn, !inRoom else { return }
        if isWave {
            topUpWave()
            return
        }
        if let walk {
            topUpWalk(walk)
            return
        }
        guard !isRecapQueue, !BlendPartyStore.shared.isActive, scopedTempoTarget == nil,
              SettingsStore.shared.bool("general.similar_autoplay"), loopMode != .one, !autoplayLoading,
              order.count - pos - 1 < Autoplay.left else { return }
        let key = "\(queueId):\(order.count)"
        guard key != deadQueue else { return }
        let seeds = Autoplay.seeds(tracks, order: order, automatic: autoIndices)
        let id = queueId
        autoplayTask = Task {
            defer { if !Task.isCancelled { self.autoplayTask = nil } }
            var lists: [[Track]] = []
            for seed in seeds {
                guard !Task.isCancelled, SettingsStore.shared.bool("general.similar_autoplay") else { return }
                if let list = try? await MusicCore.shared.similar(to: seed.ref) { lists.append(list) }
            }
            guard !Task.isCancelled, id == self.queueId, !OfflineFlag.isOn, !self.inRoom,
                  SettingsStore.shared.bool("general.similar_autoplay") else { return }
            // ни один сид не ответил — это сеть, а не «похожих нет»: очередь не хороним, повтор — с тика
            guard !lists.isEmpty else { return }
            let never = WaveArtistRule(ArtistPrefs.split(SettingsStore.shared.artistPrefs).never)
            let boundary: String? = {
                guard let root = self.playlistQueue?.source, let list = PlaylistStore.shared.playlist(root.playlistID),
                      list.createdAt == root.createdAt, list.personalLimit(SonarDeep.myPlaylistLimit) == PlaylistAccess.freeRows,
                      list.tracks.indices.contains(PlaylistAccess.freeRows) else { return nil }
                return list.tracks[PlaylistAccess.freeRows].ref
            }()
            let fresh = Autoplay.freshSimilar(lists, inQueue: self.tracks, disliked: { $0 == boundary || LibraryStore.shared.isDisliked($0) },
                                              limit: Autoplay.batch, never: { never.excludes($0) })
            guard !fresh.isEmpty else {
                self.deadQueue = key
                return
            }
            for track in fresh {
                self.tracks.append(track)
                self.order.append(self.tracks.count - 1)
                self.autoIndices.insert(self.tracks.count - 1)
            }
            self.saveSnapshot(force: true)
        }
    }

    private func stopAutoplayRequest() {
        autoplayTask?.cancel()
        autoplayTask = nil
    }

    /// Фильтруем только ещё не сыгранные рекомендации обычной очереди.
    /// Играющая строка и ручные копии с тем же ref остаются на месте.
    private func removeFutureAutoplay(restoring: Bool = false) {
        guard !SettingsStore.shared.bool("general.similar_autoplay"), !inRoom, !isWave,
              walk == nil, scopedTempoTarget == nil else { return }
        let unpinned = autoIndices.subtracting(queueMarks.pinned)
        let kept = queueMarks.pinned.isEmpty
            ? QueueAutoplay.withoutUpcoming(order, pos: pos, automatic: autoIndices)
            : QueueAutoplay.withoutUpcoming(order, pos: pos, automatic: unpinned)
        guard kept != order else { return }
        if !restoring {
            tempoQueueRevision &+= 1
            dropPreload()
        }
        order = kept
        autoIndices.formIntersection(kept)
        if !restoring { saveSnapshot(force: true) }
    }

    // MARK: - История и сигналы

    private func resetListening() {
        listeningSession = AccountStore.shared.sessionStamp
        failedListening = false
        listenedMs = 0
        intervals = ListeningIntervals()
        lastTick = nil
        counted = false
    }

    /// Копим реально прослушанное (перемотка не считается) и засчитываем прослушивание на пороге
    /// min(30 с, половины трека) — как Windows `plays`.
    private func listened(at seconds: Double) {
        defer { lastTick = seconds }
        guard isPlaying, visiblePlayback else { intervals.pause(); return }
        let delta = seconds - (lastTick ?? seconds)
        intervals.tick(Date(), delta: delta)
        guard delta > 0, delta < 2 else { return }
        listenedMs += delta * 1000
        if !counted, let track = current,
           QueueMath.countsAsPlay(listenedMs: Int(listenedMs), durationMs: track.durationMs > 0 ? track.durationMs : Int(duration * 1000)) {
            counted = true
            if !isRecapQueue, listeningSession == AccountStore.shared.sessionStamp {
                PlayHistory.shared.record(track, spans: intervals.spans, privacy: privacy)
            }
        }
        // короткая память последних треков: отыгравший 12 с — на телефон (пролистанные не качаются)
        if let track = current, !servesEdition(of: track.ref) {
            RecentCache.shared.listened(track, seconds: listenedMs / 1000)
        }
    }

    /// Звучит другая редакция трека. Кэши качают по исходному ref: оригинал с диска сыграл бы вместо неё при повторе.
    private func servesEdition(of ref: String) -> Bool {
        servedAlias?.ref == ref && servedAlias?.via.isEdition == true
    }

    /// Трек сменился: дослушан / пропущен — в историю, исход — волне. Вызывать до смены позиции.
    private func finishPlay(skipped: Bool, toWave: Bool = true) {
        guard let track = current, listenedMs > 0 else { return }
        if !visiblePlayback || failedListening || currentItem?.status == .failed || listeningSession != AccountStore.shared.sessionStamp {
            resetListening()
            return
        }
        // прослушивание трека итогов в статистику не пишем — иначе итоги накручивают сами себя
        if isRecapQueue {
            resetListening()
            return
        }
        let library = LibraryStore.shared
        let listened = Int(listenedMs)
        // дослушан почти целиком — в кэш прослушанных на диск (если включён)
        if !servesEdition(of: track.ref) {
            TrackCache.heard(track, listenedMs: listened, durationMs: track.durationMs > 0 ? track.durationMs : Int(duration * 1000))
        }
        let reward = PlayHistory.shared.ended(track, listenedMs: listened, manualSkip: skipped,
                                              liked: library.isLiked(track), disliked: library.isDisliked(track.ref),
                                              spans: intervals.spans, recorded: counted, privacy: privacy)
        resetListening()
        guard isWave, toWave else { return }
        if wave.ended(track, reward: reward, manualSkip: skipped, listenedMs: listened) {
            // два ранних пропуска подряд — «Далее» подобрано не то; позицию плеер сменит сразу после
            // этого вызова, поэтому пересборка — следующим шагом главной очереди
            let source = wave, id = queueId
            Task {
                guard self.wave === source, self.queueId == id else { return }
                self.rebuildWave()
            }
        }
    }

    // MARK: - Волна

    /// Sonar Mix: сиды из Любимых и недавнего, похожие SoundCloud и Яндекса, учится на лайках и
    /// пропусках, без 👎, бесконечно догружается. Уже играет — пауза / продолжить.
    func playMyWave() {
        if RemoteControl.shared.forwardWave() {
            cancelWaveStart()
            cancelFixedTempo()
            return
        }
        if isWave, waveSeed == nil, current != nil {
            // Отдельная кнопка Mix выбирает текущую волну; общая пауза поиск по темпу не отменяет.
            cancelFixedTempo()
            cancelWaveStart()
            toggle()
            return
        }
        startWave(seed: nil)
    }

    /// «Волна по треку»: он первым, дальше — похожие на него (стиль держится всю сессию).
    func playWave(from track: Track) {
        startWave(seed: track)
    }

    func refreshProfileMode() {
        waveMode = WaveMode.stored(SettingsStore.shared.string("wave.mode"))
    }

    /// Сменить режим волны и запомнить; если волна играет или ещё грузится — перезапустить её в новом режиме (волна по
    /// треку остаётся по тому же треку).
    func setWaveMode(_ mode: WaveMode) {
        guard mode != waveMode else { return }
        waveMode = mode
        SettingsStore.shared.set("wave.mode", .string(mode.rawValue))
        // грузящийся старт важнее играющего: «Волна по треку X» не подменяется обычным Mix старым сидом
        if waveLoading { startWave(seed: waveStartSeed) } else if isWave, tempoSearchRef == nil { startWave(seed: waveSeed) }
    }

    /// Сид идущего старта (`nil` — Sonar Mix): смена режима во время загрузки перезапускает старт по тому же треку.
    @ObservationIgnored private var waveStartSeed: Track?

    /// Отменить идущий старт волны / Sonar Mix молча и погасить индикатор (токен — чтобы `defer` отменённой задачи не мешал).
    private func cancelWaveStart() {
        modeStart.cancel(.wave)
        waveStartSeed = nil
        waveLoading = false
    }

    private func startWave(seed: Track?) {
        // Последнее явное нажатие забирает старт, даже если его собственная подготовка не удастся.
        cancelFixedTempo()
        cancelWaveStart()
        // офлайн: волне нужна сеть (виджет, Siri) — честно сказать, а не ждать отказа сторожа
        guard !OfflineFlag.isOn else {
            message = t("Нет доступа к сети: включён офлайн-режим")
            return
        }
        waveStartSeed = seed
        waveLoading = true
        modeStart.begin(.wave) { [weak self] ticket in
            guard let self else { return }
            defer {
                if self.modeStart.finish(ticket) {
                    self.waveLoading = false
                    self.waveStartSeed = nil
                }
            }
            var restartsLeft = WaveStartPolicy.maxRestarts
            // MyWave отбраковывает порцию при смене аккаунта: это не смена настроек, перезапускать нельзя
            let startAccount = AccountStore.shared.user?.id
            let candidate = self.wave.stagingStart()
            while true {
                do {
                    let list = try await candidate.start(seed: seed, mode: self.waveMode)
                    // Проверка и передача очереди на MainActor без await: поздний ответ не играет и не уходит на ПК.
                    guard !Task.isCancelled, self.modeStart.finish(ticket) else { return }
                    self.waveStartSeed = nil
                    self.waveLoading = false
                    // волна по треку при пульте: список собран здесь, играет ПК
                    if RemoteControl.shared.forward(list, from: 0) { return }
                    if self.shuffle { self.shuffle = false }
                    let before = self.queueId
                    self.play(list, at: 0, context: seed.map { "Sonar Mix по «\($0.title)»" } ?? "Sonar Mix")
                    guard self.queueId != before else { return }
                    self.wave = candidate
                    self.isWave = true
                    self.isMix = false
                    self.waveSeed = seed
                    self.waveReasons = candidate.reasons
                    self.waveShortage = candidate.unfamiliarShort
                    self.waveSlots = Set(self.order)
                    if seed != nil { self.waveSlots.remove(0) }
                    candidate.commitStagedStart()
                    self.refreshWaveCache()
                    if self.waveShortage { self.message = t(WaveDiscovery.shortage) }
                    else if self.wave.takeFreshNote() { self.message = t("Свежего мало, добавил незнакомое") }
                    return
                } catch is CancellationError {
                    switch WaveStartPolicy.cancelOutcome(taskCancelled: Task.isCancelled || !self.modeStart.owns(ticket), restartsLeft: restartsLeft,
                                                         accountChanged: AccountStore.shared.user?.id != startAccount) {
                    case .restart:
                        // настройки волны сменились, пока шёл подбор: заново с новыми, индикатор не гасим
                        restartsLeft -= 1
                    case .failed:
                        self.message = t("Сейчас режим не включился. Попробуй ещё раз.")
                        return
                    case .silent:
                        return
                    }
                } catch {
                    // отменённый старт (его заменили новым) ошибкой не говорит
                    guard !Task.isCancelled, self.modeStart.owns(ticket) else { return }
                    self.message = t(error.localizedDescription)
                    return
                }
            }
        }
    }

    /// Волна: до конца очереди меньше трёх — следующая порция.
    private func topUpWave() {
        guard !OfflineFlag.isOn, !waveMoreLoading, order.count - pos - 1 < Autoplay.left else { return }
        let id = queueId, source = wave
        let feedbackRevision = source.feedback.revision
        let sourceRevision = WaveSourceChoice.shared.revision
        waveMoreSource = source
        Task {
            let stillCurrent: @MainActor @Sendable () -> Bool = {
                self.isWave && self.wave === source && self.queueId == id &&
                    feedbackRevision == source.feedback.revision && sourceRevision == WaveSourceChoice.shared.revision
            }
            defer {
                if self.waveMoreSource === source { self.waveMoreSource = nil }
                // Если текущую волну пересобрали, её устаревшую порцию не выдавали. Запросить новую.
                if self.isWave, self.wave === source, !stillCurrent() { self.topUpWave() }
            }
            guard stillCurrent() else { return }
            let fresh: [Track]
            do {
                fresh = try await source.more(ifCurrent: stillCurrent)
            } catch {
                if stillCurrent(), error.localizedDescription == MixOptions.noSourceMatch || error.localizedDescription == MixOptions.noMatch {
                    self.message = t(error.localizedDescription)
                }
                return
            }
            guard stillCurrent() else { return }
            for track in fresh {
                self.waveSlots.insert(self.tracks.count)
                self.tracks.append(track)
                self.order.append(self.tracks.count - 1)
            }
            self.waveReasons = source.reasons
            let warn = source.unfamiliarShort && !self.waveShortage
            self.waveShortage = source.unfamiliarShort
            if warn { self.message = t(WaveDiscovery.shortage) }
            else if source.takeFreshNote() { self.message = t("Свежего мало, добавил незнакомое") }
            self.refreshWaveCache()
        }
    }

    /// «Прогулка» от исполнителя: Sonar Mix идёт по похожим, `first` — первая порция (её собрал экран исполнителя).
    func playWalk(_ first: [Track], feed: ArtistWalkFeed) {
        guard !first.isEmpty else { return }
        let before = queueId
        play(first, at: 0, context: t("Sonar Mix · прогулка от {name}", ["name": feed.origin.name]), mix: true)
        // пульт отдал список ПК — своя очередь не менялась, прогулку не держим
        if queueId != before { walk = feed }
    }

    /// Прогулка: до конца очереди меньше трёх — следующая остановка. Идти некуда — дальше «Авто похожие».
    private func topUpWalk(_ feed: ArtistWalkFeed) {
        guard !walkMoreLoading, loopMode != .one, order.count - pos - 1 < Autoplay.left else { return }
        let id = queueId
        walkMoreLoading = true
        Task {
            defer { self.walkMoreLoading = false }
            let fresh = await feed.more()
            guard id == self.queueId, self.walk === feed else { return }
            guard !fresh.isEmpty else {
                if feed.ended { self.walk = nil }
                return
            }
            for track in fresh {
                self.tracks.append(track)
                self.order.append(self.tracks.count - 1)
            }
        }
    }

    /// Серия ранних пропусков: убрать ещё не игравшие треки волны, кроме ближайшего, и подобрать заново.
    private func rebuildWave() {
        guard isWave, order.indices.contains(pos) else { return }
        let keep = min(order.count, pos + 2)
        let gone = order[keep...].filter { waveSlots.contains($0) && !queueMarks.pinned.contains($0) }
        guard !gone.isEmpty else { return }
        if let preloaded, preloaded.pos >= keep { dropPreload() }
        let removed = Set(gone)
        order = Array(order[..<keep]) + order[keep...].filter { !removed.contains($0) }
        wave.unserve(gone.map { tracks[$0] })
        let retained = queueMarks.kept(in: order)
        queueId += 1
        queueMarks = retained
        topUpWave()
    }

    struct LessLikeUndo {
        let session: String
        let ticket: WaveFeedback.Ticket
        let edit: WaveUpcomingEdit
        let sourceRevision: UInt64
        let settingsRevision: UInt64
    }

    func canReduceWave(_ track: Track) -> Bool {
        guard isWave, !inRoom, !playbackBlocked, order.indices.contains(pos), waveSlots.contains(order[pos]),
              current?.ref == track.ref, let artist = WaveArtistRule.principal(track) else { return false }
        return !wave.feedback.artists.contains(artist)
    }

    func reduceWave(_ track: Track) -> LessLikeUndo? {
        guard canReduceWave(track), let ticket = wave.feedback.reduce(track) else { return nil }
        let blocked = WaveArtistRule([ticket.artist])
        let edit = WaveUpcomingEdit(order: order, pos: pos, automatic: waveSlots, hold: holdsNextForEdit) {
            blocked.excludes(tracks[$0])
        }
        if !edit.removed.isEmpty { applyUpcoming(edit.after) }
        // Инвалидирует и запрос в полёте. До отмены держим удалённые слоты
        // в списке уже выданных, чтобы в очередь не пришла вторая копия.
        topUpWave()
        return LessLikeUndo(session: wave.sessionId, ticket: ticket, edit: edit,
                            sourceRevision: WaveSourceChoice.shared.revision, settingsRevision: SettingsStore.shared.waveOptionsRevision)
    }

    func undoReduceWave(_ undo: LessLikeUndo) {
        guard isWave, !inRoom, !playbackBlocked, wave.sessionId == undo.session, wave.feedback.undo(undo.ticket) else { return }
        let settings = SettingsStore.shared
        let blocked = WaveArtistRule(ArtistPrefs.split(settings.artistPrefs).never.union(wave.feedback.artists))
        if undo.sourceRevision == WaveSourceChoice.shared.revision, undo.settingsRevision == settings.waveOptionsRevision,
           let restored = undo.edit.restored(order: order, pos: pos, hold: holdsNextForEdit, allowed: { slot in
               guard tracks.indices.contains(slot), waveSlots.contains(slot) else { return false }
               let track = tracks[slot]
               return !blocked.excludes(track) && track.available && !LibraryStore.shared.isDisliked(track.ref) &&
                   !RemovedTracks.shared.refs.contains(track.ref) && (!OfflineFlag.isOn || Self.isLocal(track.ref))
           }) {
            applyUpcoming(restored)
        } else {
            wave.unserve(undo.edit.removed.compactMap { tracks.indices.contains($0) && !order.contains($0) ? tracks[$0] : nil })
        }
        topUpWave()
    }

    /// 👎 «Не интересно»: больше не попадёт в подборки, волну и «Авто похожие»; если играет — сразу
    /// следующий. Повторно — вернуть.
    func dislike(_ track: Track) {
        LibraryStore.shared.toggleDislike(track)
        guard !inRoom, LibraryStore.shared.isDisliked(track.ref), current?.ref == track.ref else { return }
        next()
    }

    /// «Чаще · Реже · Никогда» для артиста (`ArtistPrefs`); тот же уровень ещё раз или nil — снять. «Никогда»
    /// сразу убирает из «Далее» треки артиста, которые поставили волна или «Авто похожие» (свою очередь не
    /// трогает — ручное главнее), а если такой играет — следующий.
    func setArtistTaste(_ name: String, _ level: ArtistLevel?) {
        let settings = SettingsStore.shared
        let prefs = settings.artistPrefs
        let chosen = level == ArtistPrefs.level(prefs, name: name) ? nil : level
        settings.setArtistPrefs(ArtistPrefs.with(prefs, name: name, level: chosen))
        guard chosen == .never else { return }
        dropArtists([ArtistPrefs.key(name)])
    }

    /// Убрать из «Далее» треки этих артистов, поставленные волной или «Авто похожими»; играет такой — следующий.
    /// «Никогда» в меню трека и «Нет» на оттенке «Вкуса» (TASTE_AUTO). Ключи — `ArtistPrefs.key`.
    func dropArtists(_ keys: Set<String>) {
        guard !keys.isEmpty else { return }
        let blocked = WaveArtistRule(keys)
        let hit = { (index: Int) in
            ((self.isWave && self.waveSlots.contains(index)) || self.autoIndices.contains(index)) && blocked.excludes(self.tracks[index])
        }
        guard order.indices.contains(pos) else { return }
        let upcoming = order.dropFirst(pos + (holdsNextForEdit ? 2 : 1)).filter(hit)
        if !upcoming.isEmpty {
            let drop = Set(upcoming)
            if !holdsNextForEdit { dropPreload() }
            order = Array(order[...pos]) + order[(pos + 1)...].filter { !drop.contains($0) }
            saveSnapshot(force: true)
            if isWave { topUpWave() }
        }
        if !inRoom, hit(order[pos]) { self.next() }
    }

    /// Звонок, Siri, будильник: система уже поставила паузу. После — по `audio.on_interruption`: вернуть
    /// плавно (с 20 % громкости), сразу или оставить на паузе. Возвращаем, только если до звонка играло и
    /// система разрешила (`shouldResume`; не разрешает, если пользователь включил другую музыку).
    private func interrupted(_ type: AVAudioSession.InterruptionType?, resume: Bool, reason: Int? = nil) {
        switch type {
        case .began?:
            if let trace = currentTrace, trace.generation == loadToken {
                Journal.shared.trace(trace, "session.interruption.began", [.init("reason", reason ?? -1)])
            }
            if !sessionActivation.interrupted {
                interruptionOwner = loadToken
                privateBeforeInterruption = currentRouteIsPrivate()
                // A native gapless handoff can advance to the known successor before the
                // delayed end of A and system pause notification reach the main actor.
                let ownsNative = currentItem != nil && player.currentItem.map { native in
                    native === currentItem || (preloaded?.onStandby == false && preloaded?.item === native)
                } == true
                playingBeforeInterruption = loadIntent.autoplay && !queueEnded && (isPlaying ||
                    (ownsNative && lastPlayingGeneration == loadToken))
            }
            sessionActivation.beganInterruption()
            soundCloudWidget?.pause()
            roomDeck?.output.pause()
            pauseRender()
            stopOutputWatch()
            blend.invalidateHandoff("прерывание_аудио")
            // Отложенная команда возврата не должна вызвать playImmediately во время звонка.
            rateReturn.cancel()
            if playingBeforeInterruption { pausedOutsideRoom = true }
            isPlaying = false
        case .ended?:
            if let trace = currentTrace, trace.generation == loadToken {
                Journal.shared.trace(trace, "session.interruption.ended", [.init("shouldResume", resume ? 1 : 0)])
            }
            // Explicit Play or a media reset can already have superseded this interruption.
            guard sessionActivation.interrupted else { return }
            sessionActivation.endedInterruption()
            defer { playingBeforeInterruption = false; interruptionOwner = nil; privateBeforeInterruption = false }
            guard interruptionOwner == loadToken else { return }
            // Во время звонка смена категории может заменить A2DP на динамик без
            // oldDeviceUnavailable. Если наушники вернулись к концу звонка, продолжаем как обычно.
            let switchedToSpeaker = privateBeforeInterruption && AVAudioSession.sharedInstance().currentRoute.outputs.contains {
                $0.portType == .builtInSpeaker || $0.portType == .builtInReceiver
            }
            guard refreshPlaylistQueue(continuous: false), resume, !switchedToSpeaker, playingBeforeInterruption, loadIntent.autoplay, !playbackBlocked, !holdsOfflineStop,
                  !PlaybackRenderAccess.blocksLocalStart(remoteActive: RemoteControl.shared.isActive, inRoom: inRoom) else {
                // Both an async resolver and the end notification of an already attached item
                // consult this intent. Neither is permission to play the successor after a call.
                loadIntent = .paused
                player.pause()
                return
            }
            switch InterruptionMode.current(SettingsStore.shared) {
            case .pause:
                loadIntent = .paused
                player.pause()
                return
            case .duck:
                rampStart = Date()
            case .none:
                rampStart = nil
            }
            if resumeParkedNaturalEnd() { return }
            if let widget = soundCloudWidget {
                if activateSession(), loadIntent.autoplay { pausedOutsideRoom = false; widget.play() }
                return
            }
            if rendered != nil { resumeRender(); return }
            // The queue can natively advance before didPlayToEnd is delivered. Only our owned item
            // or its known queued successor is entitled to this resume, never an unrelated occupant.
            guard let item = currentItem, let native = player.currentItem,
                  item === native || (preloaded?.onStandby == false && preloaded?.item === native),
                  activateSession(), loadIntent.autoplay else { return }
            pausedOutsideRoom = false
            // звонок остановил дек посреди возврата после сведения: поедет на цели — возврат закрыть тихо, пока стоит
            if player.rate == 0 { rateReturn.settle() } else { rateReturn.cancel() }
            player.playImmediately(atRate: effectiveRate)
            armOutputWatch()
            updateFades()
        default:
            break
        }
    }

    // MARK: - Настройки, громкость переходов, снимок

    /// Подписка сменилась (`/me`, вход, выход) — пространство и реверб пересчитать по замкам Deep (как ПК:
    /// `mySubscription()` в эффекте `applySpeed`).
    private func observeSubscription() {
        withObservationTracking {
            _ = SonarDeep.mine()
            _ = SonarDeep.amDev
        } onChange: { [weak self] in
            Task { @MainActor in
                self?.refreshPlaylistQueue()
                self?.checkRenderAccess()
                self?.applyTempo()
                self?.observeSubscription()
            }
        }
    }

    /// Следить за настройками: любая правка (экран, синк) — применить сразу.
    private func observeSettings() {
        withObservationTracking {
            applySettings()
        } onChange: { [weak self] in
            Task { @MainActor in self?.observeSettings() }
        }
    }

    private func applySettings() {
        let settings = SettingsStore.shared
        AudioTap.params.updateHeadphones(HeadphoneEQ.stored(settings.string(HeadphoneEQ.key)), on: settings.bool(HeadphoneEQ.onKey))
        let wasCrossfade = crossfade
        let wasNormalize = normalize
        crossfade = Double(PlayerPrefs.crossfade(settings))
        gapless = settings.bool("audio.gapless")
        normalize = settings.bool("audio.normalize")
        // подгруженный лежит не там, где нужен новому режиму (очередь деки ⇄ вторая дека) — подгрузить заново
        if let preloaded, preloaded.onStandby != (overlapSec > 0) || (!gapless && overlapSec == 0) { dropPreload() }
        // громкость — вне слежения за настройками (иначе оно подписалось бы на позицию и очередь)
        if wasCrossfade != crossfade || wasNormalize != normalize { Task { self.updateFades() } }
        let enabled = settings.bool("general.similar_autoplay")
        if autoplayEnabled != enabled {
            let changed = autoplayEnabled != nil
            autoplayEnabled = enabled
            if !enabled { stopAutoplayRequest() }
            // Не подписывать observeSettings на изменения очереди и позиции.
            if changed {
                Task {
                    guard self.autoplayEnabled == enabled else { return }
                    if !enabled { self.removeFutureAutoplay() }
                    else if self.isPlaying, !self.isWave, self.walk == nil {
                        self.deadQueue = ""
                        self.topUpAutoplay()
                    }
                }
            }
        }
        let offline = settings.bool("storage.wave_offline")
        if offline != waveOffline {
            waveOffline = offline
            Task { self.refreshWaveCache() }
        }
        let viaYandex = settings.bool("audio.sc_via_yandex")
        let fallback = FallbackSettings(enabled: settings.bool(FallbackPlan.enabledKey), saved: settings.string(FallbackPlan.orderKey))
        if appliedSource?.viaYandex != viaYandex || appliedSource?.fallback != fallback {
            appliedSource = (viaYandex, fallback)
            Task { await MusicCore.shared.configure(soundCloudViaYandex: viaYandex, fallback: fallback) }
        }
    }

    /// Громкость меняется с шагом 50 мс только во время самих огибающих.
    /// Явная смена таймера, переход или seek отменяют прежнее ожидание.
    private func updateFades() {
        fadeTask?.cancel()
        fadeTask = nil
        applyVolumes()
        guard let initial = fadeDelay else { return }
        fadeTask = Task { [weak self] in
            var delay = initial
            while !Task.isCancelled {
                do { try await Task.sleep(for: .seconds(delay)) } catch { return }
                guard let self, !Task.isCancelled else { return }
                self.applyVolumes()
                self.checkSleep()
                guard !Task.isCancelled else { return }
                guard let remaining = self.fadeDelay else {
                    self.fadeTask = nil
                    return
                }
                delay = remaining
            }
        }
    }

    private var fadeDelay: TimeInterval? {
        guard isPlaying else { return nil }
        return PlayerFadeSchedule.delay(changing: rampStart != nil || fadeIn != nil || outgoing != nil,
                                        sleep: sleep, now: Date(), position: position, duration: duration)
    }

    private func armTrackFade() {
        if sleep?.isEndOfTrack == true, fadeTask == nil, fadeDelay != nil { updateFades() }
    }

    private func applyVolumes() {
        let now = Date()
        let sleepFactor = sleep?.factor(now: now, position: currentSeconds(), duration: duration) ?? 1
        let volume = fadeFactor(now: now) * sleepFactor * recapGain
        if let widget = soundCloudWidget { widget.setVolume(player.isMuted ? 0 : volume); return }
        if let rendered { rendered.voice.gain.store(Float(volume), ordering: .releasing); return }
        // HLS в сведении: громкость кривых — у плеера, поверх обычной (`BlendPlayerDeck`)
        let deck = currentItem.flatMap { blendDecks[ObjectIdentifier($0)] }
        deck?.baseGain = volume
        let target = Float(volume * (deck?.hlsGain ?? 1) * (roomDeck?.frame?.aGain ?? 1))
        if let pair = roomDeck, pair.output === standby, let frame = pair.frame {
            standby.isMuted = player.isMuted
            let gain = Loudness.gain(lufs: pair.track.loudness, enabled: normalize)
            standby.volume = Float(gain * frame.bGain * sleepFactor * recapGain)
        }
        if player.volume != target { player.volume = target }
        if let outgoing {
            let t = outgoing.span > 0 ? now.timeIntervalSince(outgoing.start) / outgoing.span : 1
            if t >= 1 {
                stopOutgoing()
            } else {
                // таймер «конец трека» к уходящему не относится — он уже кончился
                let sleepOut = sleep?.isEndOfTrack == true ? 1 : sleepFactor
                outgoing.deck.volume = Float(outgoing.gain * Fades.crossOut(t) * sleepOut)
            }
        }
    }

    /// Позиция прямо сейчас (а не `position`, который обновляется раз в 0,25 с) — для замера синхронизации комнат.
    var exactPosition: Double { currentSeconds() }

    private func currentSeconds() -> Double {
        if soundCloudWidget != nil { return position }
        if let rendered { return rendered.currentTime }
        let time = player.currentTime().seconds
        return time.isFinite ? time : position
    }

    /// Нормализация текущего трека: громкость по R128 Яндекса (1 — нет данных или выключено).
    private func trackGain() -> Double {
        Loudness.gain(lufs: current?.loudness, enabled: normalize)
    }

    /// Громкость текущей деки без таймера сна.
    private func fadeFactor(now: Date) -> Double {
        var factor = trackGain()
        if let rampStart {
            let elapsed = now.timeIntervalSince(rampStart)
            factor *= Fades.rampFactor(elapsed: elapsed)
            if elapsed >= 2 { self.rampStart = nil }
        }
        if let fadeIn {
            let t = fadeIn.span > 0 ? now.timeIntervalSince(fadeIn.start) / fadeIn.span : 1
            factor *= Fades.crossIn(t)
            if t >= 1 { self.fadeIn = nil }
        }
        return factor
    }

    // MARK: - Таймер сна

    /// Включить таймер (nil — выключить). «Конец трека» — следующий не подгружается и начнётся на паузе.
    func setSleep(_ option: SleepOption?) {
        sleep = option.map { SleepTimer($0) }
        if sleep?.isEndOfTrack == true {
            dropPreload()
            stopOutgoing()
        }
        updateFades()
    }

    /// Минуты вышли — пауза (громкость к этому моменту уже ушла в ноль).
    private func checkSleep() {
        guard let sleep, sleep.isDue(now: Date()) else { return }
        self.sleep = nil
        pause()
        applyVolumes()
    }

    // MARK: - Волна: «почему» и офлайн

    /// «Почему этот трек» — только у трека волны и если включено (`player.wave_why`).
    func waveReason(for track: Track) -> String? {
        guard isWave, SettingsStore.shared.bool("player.wave_why") else { return nil }
        if current?.ref == track.ref, !waveSlots.contains(order[pos]), waveSeed?.ref != track.ref { return nil }
        return waveReasons[track.ref]
    }

    /// «Почему этот трек» для меню трека «⋮»: у трека волны — всегда, тумблер строки в плеере не важен
    /// (в меню человек спрашивает сам).
    func waveWhy(for track: Track) -> String? {
        guard isWave else { return nil }
        if current?.ref == track.ref, !waveSlots.contains(order[pos]), waveSeed?.ref != track.ref { return nil }
        return waveReasons[track.ref]
    }

    /// Волна без сети: следующие треки волны — в кэш (на Wi‑Fi), сыгранное — из кэша вон. Заодно — кольцо
    /// короткой памяти последних треков (`RecentCache`, COMMUNITY Э8).
    private func refreshWaveCache() {
        guard visiblePlayback, privacy.queue == PrivateSession.shared.mark else { return }
        WaveCache.shared.update(upcoming: upNext, current: current, isWave: isWave,
                                enabled: SettingsStore.shared.bool("storage.wave_offline"))
        RecentCache.shared.update(queue: order.map { tracks[$0] }, pos: pos)
    }

    // MARK: - Музыка итогов

    /// Играет очередь итогов (один трек №1 периода): «Авто похожие» в неё ничего не дописывают.
    @ObservationIgnored private(set) var isRecapQueue = false
    /// Трек, который не открылся в последний раз, — итоги по нему берут следующий из топа.
    @ObservationIgnored private(set) var lastFailedRef: String?
    /// Множитель громкости итогов: плавный вход и затухание, пользовательскую громкость не трогает.
    @ObservationIgnored private var recapGain = 1.0
    /// Что играло до итогов; держится, пока не возвращено (двойной клик, закрыть-открыть итоги).
    @ObservationIgnored private var recapBefore: PlaybackSnapshot?
    @ObservationIgnored private var recapHolding = false
    /// Sonar Mix до итогов: в снимок очереди он не входит.
    @ObservationIgnored private var recapWave: (seed: Track?, reasons: [String: String])?

    func setRecapGain(_ gain: Double) {
        recapGain = max(0, min(1, gain))
        applyVolumes()
    }

    /// Что играет сейчас — чтобы вернуть после итогов. Пусто — nil.
    func currentSnapshot() -> PlaybackSnapshot? {
        guard current != nil else { return nil }
        let indices = autoIndices.isEmpty ? [] : autoIndices.intersection(order).sorted()
        return PlaybackSnapshot(tracks: tracks, order: order, pos: pos, position: position, context: contextTitle,
                                shuffle: shuffle, repeatMode: repeatMode, autoRefs: indices.map { tracks[$0].ref },
                                source: isWave ? .wave : (isMix ? .mix : .queue), autoIndices: indices, playlistQueue: playlistQueue,
                                origin: playingPreview ? nil : homeOrigin, privacy: privacy, marks: queueMarks.kept(in: order))
    }

    /// Запомнить, что играло до итогов (один раз, пока не вернули). Зовут до `playRecap`.
    func beginRecap() {
        guard !recapHolding else { return }
        recapHolding = true
        recapBefore = isRecapQueue ? nil : currentSnapshot()
        recapWave = !isRecapQueue && isWave ? (waveSeed, waveReasons) : nil
    }

    /// Включить трек итогов одним треком. false — не вышло (играет пульт, ПК): итоги без музыки.
    @discardableResult
    func playRecap(_ track: Track, title: String) -> Bool {
        guard !RemoteControl.shared.isActive else { return false }
        play([track], at: 0, context: title, recap: true)
        return current?.ref == track.ref
    }

    /// Итоги закрыли: вернуть прежнюю очередь на паузе, с той же секунды; ничего не играло — пауза.
    /// Пока шли итоги, включили своё (`isRecapQueue` сброшен) — не трогаем.
    func endRecap() {
        defer { setRecapGain(1) }
        let before = recapBefore
        let wave = recapWave
        recapBefore = nil
        recapHolding = false
        recapWave = nil
        guard isRecapQueue else { return }
        // трек итогов в историю не идёт (`isRecapQueue` ещё поднят), потом флаг снимаем
        finishPlay(skipped: false, toWave: false)
        isRecapQueue = false
        guard let snapshot = before?.restored(.queue) else {
            pause()
            return
        }
        pause()
        isWave = false
        isMix = false
        bindPlaylist(snapshot.playlistQueue, origin: snapshot.origin)
        tracks = snapshot.tracks
        order = snapshot.order
        pos = snapshot.pos
        contextTitle = RoomRules.restoredContext(snapshot.context)
        shuffle = snapshot.shuffle
        repeatMode = snapshot.repeatMode
        autoIndices = snapshot.automatic
        queueId += 1
        queueMarks = snapshot.marks
        deadQueue = ""
        if let track = current { pendingStart = legacySelection?.savedStart(ref: track.ref, seconds: snapshot.position) }
        if let wave {
            isWave = true
            isMix = false
            waveSeed = wave.seed
            waveReasons = wave.reasons
        }
        removeFutureAutoplay(restoring: true)
        selectPrivacy(snapshot.privacy)
        load(autoplay: false)
    }

    private func permitsShelf(_ entries: PlaylistQueue?) -> Bool {
        guard let entries else { return true }
        var ids = Set(entries.links.values.map(\.playlistID))
        if let source = entries.source { ids.insert(source.playlistID) }
        return ids.allSatisfy { !HiddenPlaylists.isHidden($0) }
    }

    /// В отличие от публикации плейлиста, здесь сохраняем конкретное место,
    /// повторы и порядок. У приватной очереди и временного сеанса нет полки.
    var queueShelf: QueueShelf.Scope? {
        let owner = ListeningSession.current.owner
        guard visiblePlayback, privacy.queue == PrivateSession.shared.mark,
              !playbackBlocked, !inRoom, !isRecapQueue, !recapHolding, !fixedTempoActive,
              !RemoteControl.shared.isActive, !BlendPartyStore.shared.isActive,
              permitsShelf(playlistQueue), let directory = owner.directory(in: ListeningOwner.root),
              snapAccount == PlaybackSnapshotStore.accountKey(AccountStore.shared.user?.id) else { return nil }
        return .init(owner: directory, account: snapAccount)
    }

    private var canSwitchQueue: Bool {
        !DeviceHandoff.shared.busy && !isLoading && provisionalItem == nil && !playingPreview &&
            !blend.isActive && !holdsNextForEdit && outgoing == nil && renderTail == nil
    }

    func rememberQueue(_ name: String, in scope: QueueShelf.Scope) async throws -> QueueShelf.Label {
        guard queueShelf == scope, canSwitchQueue, refreshPlaylistQueue(), finishingPlaylistSlot == nil,
              let snapshot = currentSnapshot()?.publicSnapshot(at: PrivateSession.shared.mark)
        else { throw QueueShelf.Failure.invalid }
        return try await QueueShelf.shared.remember(snapshot, name: name, in: scope)
    }

    func recallQueue(_ label: QueueShelf.Label, in scope: QueueShelf.Scope) async throws {
        guard queueShelf == scope, canSwitchQueue else { throw QueueShelf.Failure.invalid }
        let session = ListeningSession.current, intent = intentGeneration
        let generation = queueId, selection = legacySelection
        var saved = try await QueueShelf.shared.recall(label, in: scope)
        guard !Task.isCancelled, session == .current, intent == intentGeneration, queueId == generation,
              selection == legacySelection, queueShelf == scope, canSwitchQueue, !RoomContext.isRoom(saved.context),
              permitsShelf(saved.playlistQueue) else { throw QueueShelf.Failure.invalid }
        let stamp = PlaylistStamp()
        let offline = OfflineFlag.isOn
        if var bound = saved.playlistQueue, stamp.limit != nil || bound.source?.admitted != nil {
            let update = bound.refresh(tracks: &saved.tracks, order: saved.order, pos: saved.pos, limit: stamp.limit,
                                       continuous: false, shuffle: saved.shuffle, ownerChanged: false,
                                       playlist: { PlaylistStore.shared.playlist($0) },
                                       local: { !offline || Self.isLocal($0) })
            saved.playlistQueue = bound
            saved.order = update.order
            saved.pos = update.pos
            if update.moved { saved.position = 0 }
        }
        let removed = RemovedTracks.shared.refs
        guard let snapshot = QueueShelf.restorable(saved, offline: offline, available: { row in
            !removed.contains(row.ref) && (offline || row.ref.hasPrefix("local:") ? Self.isLocal(row.ref) : row.available)
        }) else { throw QueueShelf.Failure.invalid }
        // Только теперь можно закрыть прежнюю деку. До ручного Play у новой
        // нет потока, интервалов прослушивания и вызова pushNowPlaying.
        finishPlay(skipped: true, toWave: false)
        touch()
        tempoQueueRevision &+= 1
        dropQueueInMemory()
        playingPreview = false
        isHLS = false
        lastFailedRef = nil
        failStreak = 0
        install(snapshot, moved: false, roomTempo: nil, named: true)
        if let current { nowPlaying.update(artworkFor: current, force: true) }
        saveSnapshot(force: true)
    }

    /// Вернуть очередь с прошлого запуска (`general.restore`) — на паузе, с той же секунды, без прослушивания в истории.
    /// Снимок — аккаунта, который вошёл (`local` без входа): свежий, при порче или после незавершённой попытки —
    /// предыдущий, после двух сбоев подряд — без восстановления (`SnapshotPick`). Читается на фоне, применяется на главном.
    private func restore() {
        let mode = RestoreMode.current(SettingsStore.shared)
        snapshotWriter.restore(mode: mode) { [weak self] snapshot in
            guard let self else { return false }
            guard self.current == nil else { return true }
            if let snapshot { self.apply(snapshot, mode: mode) }
            return false
        }
    }

    /// Поднять очередь из снимка на паузе. Недоступный текущий — ближайший доступный (остальная очередь цела); в офлайне
    /// остаётся только то, что есть на телефоне.
    private func apply(_ saved: PlaybackSnapshot, mode: RestoreMode, roomTempo: RoomQueueReturn.Tempo? = nil) {
        let offline = OfflineFlag.isOn
        guard let queue = SnapshotRestore.queue(tracks: saved.tracks, order: saved.order, pos: saved.pos, offline: offline,
                                                automatic: saved.automatic, playlistQueue: saved.playlistQueue, origin: saved.origin, marks: saved.marks,
                                                isAvailable: { offline ? Self.isLocal($0.ref) : $0.available }) else { return }
        let candidate = PlaybackSnapshot(tracks: queue.tracks, order: queue.order, pos: queue.pos,
                                     position: queue.moved ? 0 : saved.position, context: saved.context,
                                     shuffle: saved.shuffle, repeatMode: saved.repeatMode, autoRefs: saved.autoRefs,
                                     source: saved.source, autoIndices: queue.automatic.sorted(), playlistQueue: queue.playlistQueue, origin: queue.origin,
                                     privacy: saved.privacy, marks: queue.marks)
        guard let snapshot = candidate.restored(mode) else { return }
        install(snapshot, moved: queue.moved, roomTempo: roomTempo, named: false)
    }

    private func install(_ snapshot: PlaybackSnapshot, moved: Bool, roomTempo: RoomQueueReturn.Tempo?, named: Bool) {
        bindPlaylist(snapshot.playlistQueue, origin: snapshot.origin)
        tracks = snapshot.tracks
        order = snapshot.order
        pos = snapshot.pos
        contextTitle = RoomRules.restoredContext(snapshot.context)
        shuffle = snapshot.shuffle
        repeatMode = snapshot.repeatMode
        autoIndices = snapshot.automatic
        // волна без новой сессии не продолжается (`SnapshotSource`): поднимается обычной очередью с тем же названием
        isMix = snapshot.source == .mix
        queueId += 1
        queueMarks = snapshot.marks
        if let target = roomTempo?.fixed { fixedTempo = (queueId, target) }
        if !named { removeFutureAutoplay(restoring: true) }
        selectPrivacy(snapshot.privacy)
        restoredUntouched = true
        guard refreshPlaylistQueue(continuous: false) else { return }
        if let track = current {
            duration = Double(track.durationMs) / 1000
            position = named ? snapshot.position : max(0, min(snapshot.position, duration - 1))
            pendingStart = legacySelection?.savedStart(ref: track.ref, seconds: position)
            applyTrackSound(for: track.ref)
            if let manual = roomTempo?.rate(moved: moved, hasTrackSound: hasTrackSound) {
                applyRate(manual, user: false)
                resumedRoomSelection = legacySelection
            }
        }
    }

    /// Что писать в снимок: итоги идут своей очередью — в файл тогда то, что играло до них (закрыли приложение — вернётся оно).
    private func snapshotToPersist() -> PlaybackSnapshot? {
        // «При запуске: ничего» — снимков не ведём
        guard visiblePlayback, provisionalItem == nil, RestoreMode.current(SettingsStore.shared) != .none else { return nil }
        if inRoom {
            guard let saved = roomReturn else { return nil }
            return saved.personalQueue(account: snapAccount, roomID: saved.roomID, context: contextTitle)?
                .publicSnapshot(at: PrivateSession.shared.mark)
        }
        return (isRecapQueue ? recapBefore : currentSnapshot())?.publicSnapshot(at: PrivateSession.shared.mark)
    }

    /// Пользователь что-то сделал с плеером: восстановленное состояние теперь его, и на сервер оно уходит как обычно.
    @ObservationIgnored private(set) var intentGeneration = 0
    private func touch() {
        provisionalItem = nil
        intentGeneration &+= 1
        restoredUntouched = false
    }

    /// Запомнить, что играет: при смене трека и паузе сразу, во время игры — раз в 10 с.
    private func saveSnapshot(force: Bool = false) {
        guard visiblePlayback, provisionalItem == nil, force || Date().timeIntervalSince(lastSnapshot) > 10 else { return }
        lastSnapshot = Date()
        snapshotWriter.schedule()
        // в итогах на сервер ничего не уходит (как на ПК)
        if !isRecapQueue, !restoredUntouched {
            pushNowPlaying(currentSnapshot()?.publicSnapshot(at: PrivateSession.shared.mark))
        }
    }

    /// Вышли из аккаунта (`AccountStore.signedOut`): звук стоп, очередь в памяти пуста, снимки стёрты (на фоне), запоздалая
    /// запись старого аккаунта не воскреснет (`SnapshotWriter`). Следующему пользователю очередь не достаётся.
    func accountSignedOut() {
        PrivateSession.shared.reset()
        WaveSourceChoice.shared.reset()
        cancelPendingPresence()
        snapAccount = PlaybackSnapshotStore.localAccount
        snapshotWriter.switchAccount(erase: .all)
        dropQueueInMemory()
    }

    /// Вошли в аккаунт (`AccountStore.signedIn`): правило смены одно на трёх платформах (`AccountChange`).
    /// `local → пользователь` — очередь остаётся и пишется под новым id, снимок `local` стирается;
    /// другой пользователь — стоп, очередь и снимки прежнего прочь.
    func accountChanged(to next: String) {
        let prev = snapAccount
        let change = AccountChange.decide(prev: prev, next: next)
        if case .none = change { return }
        let keepVisible = visiblePlayback
        let keepQueue = keepVisible && privacy.queue == PrivateSession.shared.mark
        PrivateSession.shared.reset()
        WaveSourceChoice.shared.reset()
        cancelPendingPresence()
        if keepQueue { selectPrivacy() }
        else if keepVisible { privacy.selection = PrivateSession.shared.mark }
        switch change {
        case .none:
            return
        case .adopt:
            snapAccount = next
        case .keep:
            snapAccount = next
            snapshotWriter.switchAccount(erase: .account(prev))
        case .reset:
            snapAccount = next
            snapshotWriter.switchAccount(erase: .account(prev))
            dropQueueInMemory()
        }
    }

    /// Звук стоп и очередь из памяти — прочь (выход, другой пользователь).
    private func dropQueueInMemory() {
        BlendAnalysisHub.shared.stopFollowing()
        roomReturn = nil
        resumedRoomSelection = nil
        roomRate = nil
        stopRender()
        naturalEndGate.clear()
        stopOutputWatch()
        cancelMarkerWindow()
        markerAttempt = nil
        markedItem = nil
        soundMarker = nil
        flightStarted = nil
        flightOldItem = nil; flightNextItem = nil
        currentTrace = nil
        traceIdentity = PlaybackTrace.Identity()
        routeProbe?.cancel()
        handoffRouteProbe?.cancel()
        markerRouteProbe?.cancel()
        seekProbe?.cancel()
        defer {
            // Снятие дек само порождает замеры. Очищаем их вместе с историей старого аккаунта.
            routeTrace = PlaybackRouteTrace()
            Journal.shared.clearPlaybackTrace(through: traceSequence)
        }
        // идущий старт Mix принадлежит прежнему аккаунту: отменить и погасить индикатор (токен — чтобы его defer не мешал)
        cancelWaveStart()
        cancelFixedTempo()
        fixedTempo = nil
        restoredUntouched = false
        loadToken += 1
        loadIntent = .paused
        blend.abort()
        dropPreload()
        stopOutgoing()
        fadeIn = nil
        for deck in decks {
            deck.pause()
            deck.removeAllItems()
        }
        BackgroundHold.shared.end(&loadHold)
        currentItem = nil
        itemStatus = nil
        isPlaying = false
        isLoading = false
        queueEnded = false
        endCap = nil
        endCapHit = false
        quality = nil
        servedBy = nil
        servedAlias = nil
        pendingStart = nil
        pendingLegacySeek = nil
        walk = nil
        isWave = false
        isMix = false
        waveSeed = nil
        waveReasons = [:]
        isRecapQueue = false
        recapBefore = nil
        recapHolding = false
        recapWave = nil
        bindPlaylist(nil)
        tracks = []
        order = []
        pos = 0
        position = 0
        duration = 0
        contextTitle = ""
        autoIndices = []
        deadQueue = ""
        queueId += 1
        resetListening()
        nowPlaying.update()
    }

    /// Трек без обложки или длины (перенесённый трек) — добить у сервиса (`TrackBackfill`), обновить очередь,
    /// экран блокировки и сразу отправить «сейчас играет» уже с ними.
    private func backfillCurrent(_ track: Track) {
        guard TrackBackfill.needs(track) else { return }
        Task {
            guard let merged = await TrackBackfiller.shared.fill(track) else { return }
            self.tracks = self.tracks.map { $0.ref == merged.ref ? TrackBackfill.merge($0, merged) : $0 }
            guard self.current?.ref == merged.ref else { return }
            if self.duration <= 0 { self.duration = Double(merged.durationMs) / 1000 }
            self.nowPlaying.update(artworkFor: merged, force: true)
            self.saveSnapshot(force: true)
        }
    }

    /// «Сейчас играет» на сервер (`NowPush`): только когда вошли в аккаунт Sonar и не в офлайне.
    private func pushNowPlaying(_ snapshot: PlaybackSnapshot?) {
        let account = AccountStore.shared
        guard !OfflineFlag.isOn, let base = account.apiBaseURL, let token = account.sessionToken else { return }
        // звук идёт с другого сервиса — какого и откуда: ref замены и ссылка её карточки из поиска (`FallbackVia.url`)
        var alias: (ref: String, url: String?)?
        if let served = servedAlias, served.ref == snapshot?.current?.ref { alias = (ref: served.via.ref, url: served.via.url) }
        let state = NowPush.state(snapshot, isPlaying: isPlaying, deviceId: account.vault.deviceId, now: Date(),
                                  playerDurationMs: Int(duration * 1000), playedAlias: alias)
        Self.nowCaptureSequence += 1
        let sequence = Self.nowCaptureSequence
        let mark = PrivateSession.shared.mark
        Task {
            guard PrivateSession.shared.publicSince(mark) else { return }
            await NowPusher.shared.submit(state, client: APIClient(base: base, token: token), captureSequence: sequence)
        }
    }
}

// MARK: - Сведение (docs/BLEND.md §13)

// shortcut: хост в том же файле, что и движок, — ему нужны закрытые деки, подгрузка и `advance`. Общие тон и реверб
// `AudioTap.params` на время перехода звучат на обоих деках (на ПК — свои у каждого); свой звук B — со смены.
extension PlaybackEngine: BlendHost {
    /// Сведение включено (или идёт сет) — переходам нужен второй дек даже без кроссфейда — и не отключено дистанционно.
    /// Sonar Deep: без подписки при включённых пределах и в режиме тестирования Free тумблер и сет не сводят (`SonarDeep.mine`).
    var blendOn: Bool { blendRequested && !blendRemotelyOff && !SonarDeep.locked(SonarDeep.mine()) }

    /// Что выбрал пользователь: настройка `audio.blend` или сет. Флаг её не меняет — только перекрывает (`blendOn`).
    var blendRequested: Bool { SettingsStore.shared.bool("audio.blend") || BlendPartyStore.shared.isActive }

    /// Сведение отключено дистанционно (`RemoteFlags`): новый переход не начинается, идущий доигрывает.
    var blendRemotelyOff: Bool { RemoteFlags.shared.isOff(RemoteFlags.blend) }

    func blendDisabledRemotely() -> Bool { blendRemotelyOff }

    /// Вокал трека для «После вокала» — только из уже загруженного текста (сеть ради сведения не трогаем).
    func vocals(_ ref: String, durationMs: Double) -> BlendVocalSnapshot? {
        LyricsStore.shared.blendVocals(ref, durationMs: durationMs)
    }

    struct ManualBlendSelection: Equatable {
        let next: BlendNext
        let generation: Int
        let scope: BlendManualScope
        let session: ListeningSession
    }

    private var blendManualScope: BlendManualScope? {
        guard order.indices.contains(pos), let next = QueueUpcomingSelection(queue: queueId, order: order, pos: pos, offset: 0) else { return nil }
        return .init(queue: queueId, currentIndex: order[pos], nextIndex: next.trackIndex,
                     loadGeneration: loadToken, queueRevision: tempoQueueRevision,
                     rate: Double(effectiveRate), linked: pitchLinked)
    }

    func manualBlendSelection(_ expected: BlendNext) -> ManualBlendSelection? {
        guard let scope = blendManualScope, blend.next == expected else { return nil }
        return .init(next: expected, generation: blend.generation, scope: scope, session: .current)
    }

    /// Existing local deck only: the quick transition sheet cannot start a
    /// renderer, seek a remote/room track, or act on a retired native item.
    private func manualBlendDeck(for selection: ManualBlendSelection) -> (any BlendDeckControl)? {
        let expected = selection.next
        guard manualBlendSelection(expected) == selection,
              blendOn, isPlaying, loadIntent.autoplay, !isLoading, !sessionActivation.interrupted,
              !playbackBlocked, !holdsOfflineStop, !queueEnded, !playingPreview, provisionalItem == nil,
              !inRoom, !RemoteControl.shared.isActive, !isRecapQueue, !recapHolding,
              !fixedTempoActive, blendRate == nil,
              loopMode != .one, lyricLoop == nil, sleep?.isEndOfTrack != true,
              outgoing == nil, renderTail == nil, finishingPlaylistSlot == nil,
              current?.ref == expected.from, upNext.first?.ref == expected.to else { return nil }
        if let rendered {
            guard !rendered.seeking, rendered.fresh, !rendered.isPaused,
                  abs(rendered.actualRate - effectiveRate) < 0.001 else { return nil }
            return rendered
        }
        guard outputSeekPending == nil, player.timeControlStatus == .playing,
              abs(player.rate - effectiveRate) < 0.001,
              let currentItem, player.currentItem === currentItem else { return nil }
        return blendDecks[ObjectIdentifier(currentItem)]
    }

    func manualBlendActions(_ selection: ManualBlendSelection?) -> (another: Bool, preview: Bool) {
        guard let selection, let deck = manualBlendDeck(for: selection) else { return (false, false) }
        return (blend.canChooseMoment(selection.next, generation: selection.generation, deckA: deck, scope: selection.scope),
                blend.previewAtMs(selection.next, generation: selection.generation, deckA: deck, scope: selection.scope) != nil)
    }

    @discardableResult
    func chooseBlendMoment(_ selection: ManualBlendSelection?) -> Bool {
        guard let selection, refreshPlaylistQueue(continuous: false), let deck = manualBlendDeck(for: selection) else { return false }
        return blend.chooseMoment(selection.next, generation: selection.generation, deckA: deck, scope: selection.scope)
    }

    func seekToBlendMoment(_ selection: ManualBlendSelection?) {
        guard let selection, refreshPlaylistQueue(continuous: false), let deck = manualBlendDeck(for: selection),
              let ms = blend.rememberPreview(selection.next, generation: selection.generation, deckA: deck, scope: selection.scope) else { return }
        seek(to: ms / 1000)
    }

    /// Длина наложения для обычного перехода: кроссфейд из настроек, а со сведением — запасной, если пара не сложится.
    var queueTime: QueueTime {
        guard let current else { return .unknown }
        if isWave || walk != nil || loopMode != .off || lyricLoop != nil { return .unbounded }
        let rest = upNext
        var entry: (start: Double, skip: Double)?
        if blendOn, let next = rest.first {
            let plan: TransitionPlan?
            if let pair = blend.current, pair.from == current.ref, pair.to == next.ref {
                plan = pair.plan
            } else if let pair = blend.next, pair.from == current.ref, pair.to == next.ref {
                plan = pair.plan
            } else { plan = nil }
            if let p = plan, p.bars > 0, (0...p.bars).contains(p.inAtBar) {
                let delay = (p.endAMs - p.outMs) * Double(p.inAtBar) / Double(p.bars)
                entry = ((p.outMs + delay) / 1000, p.inMs / 1000)
            }
        }
        let first = duration > 0 ? duration : Double(current.durationMs) / 1000
        return .estimate([first] + rest.map { Double($0.durationMs) / 1000 }, rate: Double(effectiveRate),
                         overlap: overlapSec, entry: entry)
    }

    fileprivate var overlapSec: Double {
        crossfade > 0 ? crossfade : (blendOn ? BlendPrefs.crossfadeDefaultSec : 0)
    }

    /// Дек сведения у элемента: один на элемент, отпущенные выбрасываются.
    fileprivate func blendDeck(for item: AVPlayerItem, on player: AVQueuePlayer, hls: Bool) -> BlendPlayerDeck {
        blendDecks = blendDecks.filter { $0.value.isLoaded }
        if let deck = blendDecks[ObjectIdentifier(item)] { return deck }
        let deck = BlendPlayerDeck(player: player, item: item, hls: hls)
        blendDecks[ObjectIdentifier(item)] = deck
        return deck
    }

    fileprivate func standbyOrPlayer(holding item: AVPlayerItem) -> AVQueuePlayer {
        decks.first { $0.items().contains { $0 === item } } ?? player
    }

    /// Мутации очереди и переход на другой слот могут опередить ближайший тик
    /// или прийти, когда плеер на паузе. Пока только снимаем ненужные запросы.
    private func pruneAnalysis() {
        func ref(_ i: Int) -> String? {
            guard order.indices.contains(i), tracks.indices.contains(order[i]) else { return nil }
            return tracks[order[i]].ref
        }
        let hub = BlendAnalysisHub.shared
        guard loopMode != .one, let current = ref(pos) else { return hub.stopFollowing() }
        hub.follow(current, next: ref(pos + 1), requestNew: false)
    }

    /// Тик текущего трека → контроллер. true — переход ведёт сведение.
    fileprivate func considerBlend(seconds: Double) -> Bool {
        guard finishingPlaylistSlot == nil else { return false }
        let hub = BlendAnalysisHub.shared
        guard let track = current, loopMode != .one else {
            hub.stopFollowing()
            return false
        }
        let primary: any BlendDeckControl
        if let rendered { primary = rendered }
        else if let currentItem { primary = blendDeck(for: currentItem, on: player, hls: isHLS) }
        else { return false }
        BlendPartyStore.shared.step()
        let upcoming = order.indices.contains(pos + 1) ? tracks[order[pos + 1]] : nil
        let next = upcoming?.ref
        let on = blendOn
        if on && sleep?.isEndOfTrack != true {
            hub.follow(track.ref, next: next)
            // анализ следующего уже был, а склеенного файла нет — склеить, чтобы дек B играл файл, а не HLS
            if let upcoming { hub.prefetchStitch(upcoming) }
        } else {
            hub.stopFollowing()
        }
        return blend.consider(BlendConsider(
            a: track.ref, b: next,
            deckA: primary,
            posMs: seconds * 1000, durMs: duration * 1000,
            enabled: on && sleep?.isEndOfTrack != true && outgoing == nil,
            rateA: Double(effectiveRate), linkedA: pitchLinked, manualScope: blendManualScope
        ))
    }

    func now() -> Double {
        ProcessInfo.processInfo.systemUptime
    }

    /// Тик контроллера (`BlendHost.trace`, 50 мс) — не тик текущего дека, тот при паузе молчит. Журнал перехода пишет
    /// сам контроллер событиями (`blendEvent`, docs/BLEND_DIAG.md), здесь — только монитор рендера: дырки между
    /// блоками тапа (`AUDIO_GAP`) и перестройка графа (`AUDIO_GRAPH_RESET`) собираются со звукового потока.
    func trace() {
        // Наблюдение с тика контроллера: работает, даже если на переходе замерли часы основного дека.
        if blendHold { refreshHeldDeckRate() }
        traceBlend()
    }

    fileprivate func traceBlend() {
        // и на прогреве: второй дек до старта перехода тоже под наблюдением
        guard blend.isActive || blend.phase == .prerolling else { return }
        drainRender()
    }

    /// Хвост монитора: после `TRANSITION_COMPLETED` раз в 100 мс забираем отчёт ещё `BlendRenderTail.sec`. Новый переход
    /// (или его прогрев) закрывает хвост — дальше монитор ведёт цикл контроллера.
    fileprivate func startTraceTail() {
        traceTail.start(now: BlendClock.now())
        traceTailTask?.cancel()
        traceTailTask = Task { @MainActor [weak self] in
            while let self, !Task.isCancelled, self.traceTail.isOpen(now: BlendClock.now()) {
                try? await Task.sleep(nanoseconds: 100_000_000)
                guard !Task.isCancelled, self.traceTail.isOpen(now: BlendClock.now()) else { return }
                if self.blend.isActive || self.blend.phase == .prerolling { return }
                self.drainRender()
            }
        }
    }

    fileprivate func drainRender() {
        let clock = BlendClock.now()
        for (index, watch) in [(traceDeckA, traceWatchA), (1 - traceDeckA, traceWatchB)] {
            let label = index == traceDeckA ? "A" : "B"
            let p = decks[index]
            let playing = p.timeControlStatus == .playing
            let deck = p.currentItem.flatMap { blendDecks[ObjectIdentifier($0)] }
            // без дека или у HLS тапа нет — монитору нечего забирать
            guard let deck, !deck.hls else {
                watch.skip(playing: playing, now: clock)
                continue
            }
            // скорость дека — монитору: на замедленном деке блоки тапа реже, это не дырка
            deck.dsp.setSpeed(Double(p.rate != 0 ? p.rate : p.defaultRate))
            for note in watch.drain(deck.dsp, deck: label, playing: playing, now: clock) {
                blendEvent(note.name, note.extra)
            }
        }
    }

    /// Строка журнала перехода: `BLEND <EVENT> id=… +ms op=… active=… decks=… | A: … | B: … [| extra]`.
    func blendEvent(_ name: String, _ extra: String) {
        if name == "TRANSITION_STARTED" {
            traceTail.stop()
            traceTailTask?.cancel()
            traceDeckA = active
            traceRefA = blend.current?.from ?? ""
            traceRefB = blend.current?.to ?? ""
            traceActiveBefore = "A"
            traceReleased = [false, false]
        }
        switch name {
        case "TRANSITION_STARTED": recordRoute("blend.start", priority: 2)
        case "TRANSITION_SECOND_DECK_STARTED":
            // Запрос play() не означает ни передачу основной роли, ни слышимость.
            if let item = decks[1 - traceDeckA].currentItem { routeTrace.requestedPlay(item) }
            recordRoute("blend.playB", priority: 2)
        case "TRANSITION_CROSSFADE_STARTED": recordRoute("blend.overlap", priority: 2)
        case "TRANSITION_FAILED": recordRoute("blend.failed", priority: 2)
        case "TRANSITION_COMPLETED": recordRoute("blend.end", priority: 2)
        default: break
        }
        let split = BlendTrace.splitOp(extra)
        let detail: String
        if name == "TRANSITION_STARTED" {
            let route = AVAudioSession.sharedInstance().currentRoute.outputs.map { $0.portType.rawValue }.joined(separator: ",")
            detail = "\(split.rest) slotA=\(traceDeckA) slotB=\(1 - traceDeckA) route=\(route.isEmpty ? "-" : route)"
        } else {
            detail = split.rest
        }
        let activeAfter = active == traceDeckA ? "A" : "B"
        let a = blendDeckSnapshot(index: traceDeckA, ref: traceRefA)
        let b = blendDeckSnapshot(index: 1 - traceDeckA, ref: traceRefB)
        let sinceMs = Int(((now() - blend.traceStartedAt) * 1000).rounded())
        CrashLog.note(BlendTrace.line(
            name, id: blend.traceId, sinceMs: sinceMs, opMs: split.op, activeBefore: traceActiveBefore,
            activeAfter: activeAfter, decks: [a, b].filter(\.playing).count, a: BlendTrace.describe(a),
            b: BlendTrace.describe(b), extra: detail
        ))
        traceActiveBefore = activeAfter
        if name == "TRANSITION_COMPLETED" { startTraceTail() }
    }

    /// Снимок физического дека `index` с треком `ref` (без секретов и ссылок потока).
    fileprivate func blendDeckSnapshot(index: Int, ref: String) -> BlendDeckSnapshot {
        let p = decks[index]
        var s = BlendDeckSnapshot()
        guard !ref.isEmpty else { return s }
        let track = BlendAnalysisHub.shared.trackOf(ref)
        s.ref = ref
        s.title = track?.title
        s.artist = track?.artist
        s.bpm = BlendAnalysisHub.shared.peek(ref)?.bpm
        var via: ServiceID?
        if ref == current?.ref {
            via = servedBy
        } else if let next = preloaded, order.indices.contains(next.pos), tracks[order[next.pos]].ref == ref {
            via = next.via?.service
        }
        if let via, via != ServiceRegistry.service(of: ref) { s.via = via }
        if let deck = output?.slots[index], deck.file.ref == ref {
            s.pos = deck.currentTime
            s.dur = deck.duration
            s.rate = Double(deck.actualRate)
            s.vol = Double(deck.voice.gain.load(ordering: .relaxed))
            s.playing = deck.fresh
            s.state = deck.isPaused ? "paused" : deck.fresh ? "playing" : "waiting"
            s.render = deck.voice.dsp.pcmObservation.trace(now: BlendClock.now())
            return s
        }
        guard let item = p.currentItem else {
            s.state = traceReleased[index] ? "released" : "none"
            return s
        }
        let t = p.currentTime().seconds
        s.pos = t.isFinite ? t : nil
        let d = item.duration.seconds
        s.dur = d.isFinite && d > 0 ? d : nil
        s.rate = Double(p.rate)
        s.vol = Double(p.volume)
        switch p.timeControlStatus {
        case .playing:
            s.state = "playing"
            s.playing = true
        case .paused: s.state = "paused"
        case .waitingToPlayAtSpecifiedRate:
            s.state = item.isPlaybackBufferEmpty ? "buffering" : "waiting(\(p.reasonForWaitingToPlay?.rawValue ?? "-"))"
        @unknown default: s.state = "none"
        }
        if let deck = blendDecks[ObjectIdentifier(item)] {
            s.render = deck.hls ? "нет(HLS)" : deck.dsp.pcmObservation.trace(now: BlendClock.now())
        }
        s.muted = p.isMuted
        return s
    }

    func after(_ sec: Double, _ run: @escaping @MainActor () -> Void) -> BlendTimer {
        BlendTaskTimer(sec, run)
    }

    func settings() -> BlendSettings {
        var settings = BlendPrefs.blendSettings(type: SettingsStore.shared.string("audio.blend_type"))
        settings.ratings = BlendRatings.shared.balance
        return settings
    }

    func analysisVersion(_ ref: String) -> Int? {
        BlendAnalysisHub.shared.peek(ref)?.version
    }

    func analysis(_ ref: String) -> BlendAnalysis? {
        // Пара уже запрошена в considerBlend.
        BlendAnalysisHub.shared.peek(ref)
    }

    func sound(_ ref: String) -> BlendSound {
        if let own = LibraryStore.shared.sound(for: ref) {
            return BlendSound(rate: own.rate, pitch: own.pitch, linked: own.linked)
        }
        let settings = SettingsStore.shared
        return BlendSound(rate: 1, pitch: settings.double("player.pitch"), linked: settings.bool("player.pitch_linked"))
    }

    /// При естественном EOF нативная очередь A уже может опустеть до прихода
    /// didPlayToEnd. Чужой item вместо A принимать нельзя даже при совпадении ref.
    private func blendOwner(at target: Int) -> PlaybackLegacyOwnership.Handoff? {
        guard let origin = legacySelection, let currentItem, order.indices.contains(target),
              player.currentItem == nil || player.currentItem === currentItem else { return nil }
        return .init(origin: origin, item: ObjectIdentifier(currentItem),
                     plan: blend.generation, nextIndex: order[target])
    }

    func load(_ ref: String, startSec: Double, done: @escaping @MainActor ((any BlendDeckControl)?) -> Void) -> (@MainActor () -> Void)? {
        if rendered != nil { return loadRenderPeer(ref, start: startSec, done: done) }
        guard let currentItem, player.currentItem === currentItem, sleep?.isEndOfTrack != true,
              let target = QueueMath.nextPos(pos, length: order.count, repeat: loopMode, manual: false),
              preloadTargetMatches(target, ref: ref) else {
            done(nil)
            return nil
        }
        let track = tracks[order[target]]
        dropPreload()
        stopOutgoing()
        guard let owner = blendOwner(at: target) else { done(nil); return nil }
        let edition = editionStamp(for: track.ref)
        let trace = traceAttempt(.blendB, ref: track.ref)
        Journal.shared.trace(trace, "resolve.begin", [.init("svc", tag: track.service?.id.rawValue), .init("blendGen", owner.plan)])
        let lease = preloadLease.begin(position: target, ref: ref)
        var pendingDeck: BlendPlayerDeck?
        let task = Task { @MainActor [self] in
            defer { self.preloadLease.finish(lease) }
            @MainActor func stillOwnsRequest() -> Bool {
                self.preloadLease.owns(lease) && self.blendOwner(at: target) == owner &&
                    self.currentItem === currentItem && self.player.currentItem === currentItem &&
                    self.sleep?.isEndOfTrack != true && self.preloadTargetMatches(target, ref: ref) &&
                    self.editionCurrent(edition)
            }
            guard stillOwnsRequest() else { done(nil); return }
            let playable: MusicCore.Playable
            do {
                playable = try await Self.source(for: track, fresh: false, blend: self.blendOn, allowWidget: !self.inRoom, trace: trace)
            } catch {
                Journal.shared.trace(trace, stillOwnsRequest() ? "resolve.failed" : "resolve.stale_error", Self.traceError(error))
                done(nil)
                return
            }
            guard stillOwnsRequest(), self.preloaded == nil else {
                Journal.shared.trace(trace, "resolve.discarded", [.init("owns", stillOwnsRequest()), .init("occupied", self.preloaded != nil)])
                done(nil)
                return
            }
            Journal.shared.trace(trace, "resolve.ok", Self.traceSource(playable))
            let source = playable.source
            let item = self.makeItem(source)
            let hls = Self.streamsHLS(source)
            let gain = Loudness.gain(lufs: track.loudness, enabled: self.normalize)
            // Preroll B with B's algorithm. Changing it after readiness/seek can rebuild
            // the decoder between a successful seek and the first audible buffer.
            item.audioTimePitchAlgorithm = self.sound(ref).linked && !self.inRoom ? .varispeed : .timeDomain
            let standby = self.installBlendStandby(item, gain: gain)
            self.preloaded = Preloaded(pos: target, ref: track.ref, item: item, onStandby: true, quality: Self.label(source), hls: hls,
                                       via: playable.via, preview: playable.preview, forBlend: !hls, withoutOverlap: hls, blendOwner: hls ? nil : owner, slot: self.order[target], editionStamp: edition)
            // Native HLS has no AudioTap evidence. Do not start a parallel
            // beatmix with a guessed position; keep this item for natural end.
            if hls {
                Journal.shared.trace(trace, "blend.hls_natural_end")
                self.blend.invalidateHandoff("нет_PCM_HLS")
                done(nil)
                return
            }
            let deck = self.blendDeck(for: item, on: standby, hls: false)
            let selected = self.order[target]
            deck.mayPlay = { [weak self, weak item] in
                guard let self, let item else { return false }
                if self.currentItem === item { return self.order.indices.contains(self.pos) && self.playlistAllows(self.order[self.pos]) }
                return self.preloaded?.item === item && self.preloadTargetMatches(target, ref: ref) && self.order[target] == selected
            }
            pendingDeck = deck
            Journal.shared.trace(trace, "ready.wait", Self.traceItem(item))
            let ready = await Self.blendReady(item)
            guard ready, stillOwnsRequest(), self.preloaded?.item === item,
                  self.standby === standby, standby.currentItem === item else {
                Journal.shared.trace(trace, "ready.rejected", [.init("ready", ready), .init("owns", stillOwnsRequest())]
                    + Self.traceItem(item) + (item.error.map { Self.traceError($0) } ?? []))
                if self.preloaded?.item === item { self.release(deck) }
                done(nil)
                return
            }
            AudioTap.attach(to: item, leveler: track.loudness == nil, blend: deck.dsp)
            self.routeTrace.identify(item).prepared = self.routeTrace.generation
            self.recordRoute("blend.ready", [.init("incomingOp", trace.id)])
            if UserDefaults.standard.bool(forKey: "audio.blend_airpods_prime"), !self.inRoom,
               self.loadIntent.autoplay, !self.sessionActivation.interrupted, self.player.timeControlStatus == .playing,
               AVAudioSession.sharedInstance().currentRoute.outputs.contains(where: { $0.portType == .bluetoothA2DP }) {
                let route = self.routeTrace.generation
                if let result = await deck.primeStandby() {
                    Journal.shared.trace(trace, "blend.airpods_prime", [.init("requestedMs", 6),
                        .init("actualMs", result.elapsedMs), .init("pcm", result.pcm)])
                }
                guard !Task.isCancelled, stillOwnsRequest(), self.preloaded?.item === item,
                      self.standby === standby, standby.currentItem === item,
                      !self.sessionActivation.interrupted, self.routeTrace.generation == route else {
                    if self.preloaded?.item === item { self.release(deck) }
                    done(nil)
                    return
                }
            }
            Journal.shared.trace(trace, "seek.begin", Self.traceItem(item))
            let positioned = await item.seek(to: CMTime(seconds: max(0, startSec), preferredTimescale: 600),
                                             toleranceBefore: .zero, toleranceAfter: .zero)
            guard positioned, item.status == .readyToPlay, stillOwnsRequest(), self.preloaded?.item === item,
                  self.standby === standby, standby.currentItem === item else {
                Journal.shared.trace(trace, "seek.rejected", [.init("positioned", positioned), .init("owns", stillOwnsRequest())])
                if self.preloaded?.item === item { self.release(deck) }
                done(nil)
                return
            }
            // До принятия B не является currentItem, поэтому attach его ещё не наблюдает.
            self.preloadStatus = item.publisher(for: \.status)
                .receive(on: DispatchQueue.main)
                .sink { [weak self, weak item] status in
                    MainActor.assumeIsolated {
                        guard status == .failed, let item, item.status == .failed else { return }
                        _ = self?.failedBlendPeer(ObjectIdentifier(item))
                    }
                }
            deck.baseGain = gain
            self.recordRoute("blend.positioned", [.init("incomingOp", trace.id)])
            Journal.shared.trace(trace, "deck.prepared", Self.traceItem(item))
            done(deck)
        }
        return { [weak self] in
            task.cancel()
            Journal.shared.trace(trace, "blend.cancelled")
            guard let self else { return }
            self.preloadLease.finish(lease) // cannot clear a newer owner
            // The allocator may have installed a standby item before its first ready/seek.
            // Retire that specific item, never a new occupant or the HLS plain-next preload.
            if let deck = pendingDeck, self.preloaded?.item === deck.item, self.currentItem !== deck.item {
                self.release(deck)
            }
        }
    }

    /// Ждать готовности элемента второго дека не дольше стольких секунд.
    private static let blendReadySec = 10.0
    private static let blendReadyPollNs: UInt64 = 100_000_000

    private static func blendReady(_ item: AVPlayerItem) async -> Bool {
        let deadline = Date().addingTimeInterval(blendReadySec)
        while !Task.isCancelled, Date() < deadline {
            switch item.status {
            case .readyToPlay: return true
            case .failed: return false
            default: try? await Task.sleep(nanoseconds: blendReadyPollNs)
            }
        }
        return false
    }

    /// Ранний EOF и отказ ещё не принятого B возвращают громкость A сразу.
    /// AVQueuePlayer к этому моменту может уже убрать закончившийся B из слота.
    private func failedBlendPeer(_ id: ObjectIdentifier?) -> Bool {
        guard let id, let next = preloaded, next.forBlend, next.onStandby,
              ObjectIdentifier(next.item) == id, next.item !== currentItem,
              let deck = blendDecks[id], deck.item === next.item, deck.player === standby,
              standby.currentItem == nil || standby.currentItem === next.item else { return false }
        return blend.onDeckError(deck)
    }

    func promote(_ deck: any BlendDeckControl, listenedMs: Double, accepted: () -> Void) {
        if promoteRender(deck, listened: listenedMs, accepted: accepted) { return }
        guard let next = preloaded, next.forBlend, next.onStandby,
              let owner = next.blendOwner, owner == blendOwner(at: next.pos),
              !sessionActivation.interrupted, !holdsOfflineStop, sleep?.isEndOfTrack != true,
              let incoming = deck as? BlendPlayerDeck, incoming.item === next.item,
              blendDecks[ObjectIdentifier(next.item)] === incoming,
              incoming.player === standby, standby.currentItem === next.item,
              preloadTargetMatches(next.pos, ref: next.ref), loadIntent.autoplay else { return }
        recordRoute("handoff.blend_before", priority: 2)
        flightOldItem = currentItem; flightNextItem = incoming.item; flightOldOp = currentTrace?.id ?? 0; flightOldHLS = isHLS
        accepted() // no suspension or fallible switching step follows
        finishPlay(skipped: false)
        preloaded = nil
        preloadStatus = nil
        active = 1 - active
        advance(to: next)
        blendPromoted = true
        // B играет на коэффициенте сведения: запомнить его как временный (кнопка и экран блокировки — по нему);
        // цель B (`rate`) уже поставил `applyTrackSound` в `advance`
        let selection = legacySelection
        let live = PlayerRateDeck(player: incoming.player, item: incoming.item, dsp: incoming.hls ? nil : incoming.dsp) {
            [weak self, weak incoming] in
            guard let self, let incoming, let selection else { return false }
            return self.legacySelection == selection && self.player === incoming.player &&
                self.currentItem === incoming.item && !self.sessionActivation.interrupted
        }
        rateReturn.promoted(live, heard: Float(incoming.rate))
        refreshHeldDeckRate()
        self.listenedMs = listenedMs
        intervals.promoted(seconds: listenedMs / 1000, now: Date())
        isPlaying = true
        updateFades()
        if visiblePlayback, let done = blend.done {
            BlendRatings.shared.open(done)
            TelemetryLive.shared.blendDone(done)
        }
    }

    func preparePlainNext(_ candidate: any BlendDeckControl) {
        if releaseRender(candidate) { return }
        guard let deck = candidate as? BlendPlayerDeck else { return }
        guard deck.item !== currentItem else {
            if preloaded?.item === deck.item { preloaded = nil; preloadStatus = nil }
            return // stale refusal cannot neutralize the live DSP or remove its diagnostic registration
        }
        release(deck)
    }

    func release(_ deck: any BlendDeckControl) {
        if releaseRender(deck) { return }
        guard let deck = deck as? BlendPlayerDeck, deck.item !== currentItem else { return }
        // Владение проверяется до сброса preload, даже если item остался в том же слоте.
        let key = ObjectIdentifier(deck.item)
        guard blendDecks[key] === deck else { return }
        let abandoned = preloaded?.item === deck.item
        if abandoned {
            preloaded = nil
            preloadStatus = nil
        }
        // Контроллер уже закончил рампу/эхо. Снимаем только прежнюю A или
        // отменённую B одним действием на MainActor, без таймеров после release.
        guard deck.player === standby, deck.player.currentItem === deck.item else {
            blendDecks[key] = nil
            return
        }
        let started = now()
        let index = 1 - active
        let retiringLivePeer = deck.item === flightOldItem && flightNextItem === currentItem && currentItem === player.currentItem
        if retiringLivePeer { recordRoute("handoff.release_before", priority: 2) }
        if deck.item === flightOldItem, let live = flightNextItem, live === currentItem,
           live === player.currentItem, let trace = currentTrace {
            flightOldItem = nil; flightNextItem = nil
            recordFlight(trace, .retiring, item: deck.item, deck: deck, hls: deck.hls, oldOp: flightOldOp)
        }
        // Сначала пауза, потом `stop()`: `stop` кладёт цепочку тапа в обход (громкость 1) — пока дек ещё играет,
        // тап между этими двумя вызовами мог отдать блок уходящего A на полной громкости (щелчок после промоута).
        deck.player.pause()
        deck.stop(cancelPendingPositioning: abandoned)
        if blend.traceActive, index == traceDeckA {
            blendEvent("PROMOTE_OLD_DECK_STOPPED", "op=\(Int(((now() - started) * 1000).rounded()))")
        }
        deck.player.remove(deck.item)
        recordRelease(deck, slot: index)
        if retiringLivePeer {
            recordRoute("handoff.release_after", priority: 3)
            if blend.traceActive, index == traceDeckA { testBluetoothHandoff() }
        }
        traceReleased[index] = true
        if blendDecks[key] === deck { blendDecks[key] = nil }
        if blend.traceActive, index == traceDeckA { outputSnapshot("output.released") }
        if blend.traceActive, index == traceDeckA {
            blendEvent("PROMOTE_OLD_DECK_RELEASED", "op=\(Int(((now() - started) * 1000).rounded()))")
        }
    }

    // Isolate one output change per transition. The tap cannot confirm audibility downstream.
    private func testBluetoothHandoff() {
        let mode = UserDefaults.standard.integer(forKey: "audio.handoff_probe")
        guard (1...3).contains(mode), let item = currentItem, !inRoom, !isHLS,
              !UserDefaults.standard.bool(forKey: "audio.blend_airpods_prime"),
              AVAudioSession.sharedInstance().currentRoute.outputs.contains(where: { $0.portType == .bluetoothA2DP }) else { return }
        let generation = loadToken, slot = active, route = routeTrace.generation, sequence = outputSeekSequence
        Task { @MainActor [weak self, weak item] in
            try? await Task.sleep(nanoseconds: 350_000_000)
            guard !Task.isCancelled, let self, let item, self.loadToken == generation,
                  self.active == slot, self.currentItem === item, self.player.currentItem === item,
                  self.routeTrace.generation == route, !self.sessionActivation.interrupted,
                  AVAudioSession.sharedInstance().currentRoute.outputs.contains(where: { $0.portType == .bluetoothA2DP }),
                  self.outputSeekSequence == sequence, self.outputSeekPending == nil,
                  self.rendered == nil, !self.blendHold, !self.inRoom, self.sleep == nil,
                  self.loadIntent.autoplay, self.player.timeControlStatus == .playing,
                  self.player.rate == 1, self.effectiveRate == 1, item.status == .readyToPlay,
                  UserDefaults.standard.integer(forKey: "audio.handoff_probe") == mode else { return }
            let time = item.currentTime()
            guard time.seconds.isFinite, time.seconds >= 0, item.duration.seconds.isFinite,
                  item.duration.seconds - time.seconds > 8 else { return }
            switch mode {
            case 1:
                guard self.seekWatchingOutput(to: time, item: item, generation: generation, slot: slot) else { return }
                self.recordRoute("handoff.seek", priority: 2)
            case 2:
                guard item.audioTimePitchAlgorithm == .varispeed else { return }
                guard self.restoreProbeOutput == nil else { return }
                self.restoreProbeOutput = { [weak self, weak item] in
                    if let item, item.audioTimePitchAlgorithm == .timeDomain, self?.pitchAlgorithm == .varispeed {
                        item.audioTimePitchAlgorithm = .varispeed
                    }
                }
                item.audioTimePitchAlgorithm = .timeDomain
                self.recordRoute("handoff.pitch", priority: 2)
                try? await Task.sleep(nanoseconds: 3_000_000_000)
                if self.loadToken == generation { self.endHandoffProbe() }
            case 3:
                guard let mix = item.audioMix, self.restoreProbeOutput == nil else { return }
                self.restoreProbeOutput = { [weak item] in
                    if let item, item.audioMix == nil { item.audioMix = mix }
                }
                item.audioMix = nil
                self.recordRoute("handoff.bypass", priority: 2)
                try? await Task.sleep(nanoseconds: 3_000_000_000)
                if self.loadToken == generation { self.endHandoffProbe() }
            default: break
            }
        }
    }

    private func endHandoffProbe() {
        let restore = restoreProbeOutput
        restoreProbeOutput = nil
        restore?()
    }

    func hold(_ on: Bool) {
        guard on != blendHold else { return }
        blendHold = on
        guard !on else {
            blendPromoted = false
            userRateInHold = false
            // новый переход: план посчитан от цели (`rateA`), недоигранный возврат прошлого — сейчас, пока B тихо грузится
            rateReturn.transitionStarting()
            refreshHeldDeckRate()
            return
        }
        refreshHeldDeckRate()
        // Переход кончился. Скорость дека тут НЕ пишем: каждая запись `AVPlayer.rate` на играющем деке заново оценивает
        // буфер и роняет звук на сотни мс (журнал сборки 1352) — после промоута это был обрыв ~100 мс.
        let chosen = userRateInHold
        userRateInHold = false
        // решение — `BlendRateReturn.holdEnd` (его же проверяет тест): скорость дека после сведения целью не бывает
        if settleRender() { return }
        switch BlendRateReturn.holdEnd(promoted: blendPromoted, userChose: chosen, deckRate: player.defaultRate,
                                       target: effectiveRate) {
        case .returnToTarget:
            // B ещё немного идёт на коэффициенте сведения, потом один мягкий шаг к цели (`BlendRateReturn`): скорость
            // трека / сессии, свой звук, «В темпе трека»; без настроек — 1×. Коэффициент не становится `rate` — иначе
            // кнопка показывала бы 1.05×, а следующий план брал бы его как `rateA` (цепочка A→B→C, P0 2026-12-18).
            rateReturn.transitionEnded()
            nowPlaying.update()
        case .write:
            // человек сам менял скорость во время перехода — его действие, одна запись, как раньше; или переход сорван,
            // A играл дальше, а скорость его дека ушла больше чем на 0,3 % — вернуть A его скорость (цель B к A не относится)
            applyRate(rate)
        case .keep:
            nowPlaying.update()
        }
        blendPromoted = false
        applyTempo()
        outputSnapshot("output.unheld")
    }
}

/// Экран блокировки и пульт (`MPNowPlayingInfoCenter`, `MPRemoteCommandCenter`).
@MainActor
final class NowPlaying {
    private unowned let engine: PlaybackEngine
    private var artwork: MPMediaItemArtwork?
    private var artworkRequest: PlaybackArtworkRequest?
    private var artworkTask: Task<Void, Never>?
    private let covers = URLSession(configuration: Net.configuration())

    init(engine: PlaybackEngine) {
        self.engine = engine
        let commands = MPRemoteCommandCenter.shared()
        commands.playCommand.addTarget { [weak engine] _ in
            MainActor.assumeIsolated {
                if engine?.playbackBlocked == true { return .commandFailed }
                engine?.userResume()
                return .success
            }
        }
        commands.pauseCommand.addTarget { [weak engine] _ in
            MainActor.assumeIsolated { engine?.userPause() }
            return .success
        }
        commands.togglePlayPauseCommand.addTarget { [weak engine] _ in
            MainActor.assumeIsolated { engine?.toggle() }
            return .success
        }
        commands.nextTrackCommand.addTarget { [weak engine] _ in
            MainActor.assumeIsolated { engine?.next() }
            return .success
        }
        commands.previousTrackCommand.addTarget { [weak engine] _ in
            MainActor.assumeIsolated { engine?.previous() }
            return .success
        }
        commands.changePlaybackPositionCommand.addTarget { [weak engine] event in
            guard let event = event as? MPChangePlaybackPositionCommandEvent else { return .commandFailed }
            let time = event.positionTime
            MainActor.assumeIsolated { engine?.userSeek(to: time) }
            return .success
        }
        // Звезда «Нравится» в карточке экрана блокировки и «Пункта управления» (IOS_COMPACT Э2): слева, ⏮ ⏭ и AirPlay
        // остаются. Тап — лайк текущего трека (дальше в синк, на ПК), закрашена — трек в Любимых.
        let like = commands.likeCommand
        like.isEnabled = true
        like.addTarget { [weak engine] _ in
            MainActor.assumeIsolated {
                guard let track = engine?.current else { return }
                LibraryStore.shared.toggleLike(track)
            }
            return .success
        }
        commands.dislikeCommand.isEnabled = false
        commands.bookmarkCommand.isEnabled = false
        observeLike()
    }

    /// Состояние звезды — от Любимых, а не только от плеера: лайк с мини-плеера, из списка, из синка — сразу на
    /// экране блокировки. Подписи — на языке Sonar.
    private func observeLike() {
        withObservationTracking {
            applyLike()
        } onChange: { [weak self] in
            Task { @MainActor in self?.observeLike() }
        }
    }

    private func applyLike() {
        let like = MPRemoteCommandCenter.shared().likeCommand
        like.localizedTitle = t("Нравится")
        like.localizedShortTitle = t("Нравится")
        like.isActive = engine.current.map { LibraryStore.shared.isLiked($0) } ?? false
    }

    func update() {
        guard let track = engine.current else {
            resetArtwork()
            MPNowPlayingInfoCenter.default().playbackState = .stopped
            MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
            return
        }
        // скорость — по тому, идёт ли звук у слышимого дека, а не по нажатой кнопке: иначе iOS двигает полосу,
        // пока трек ещё грузится (FIXES Э5б §4)
        let observation = engine.playbackPresentation
        if artworkRequest?.matches(ref: track.ref, url: track.coverURL) != true { resetArtwork() }
        Self.publish(track, duration: engine.duration, position: engine.position, observation: observation,
                     defaultRate: engine.inRoom ? engine.displayRate : observation.targetRate,
                     artwork: artwork, to: .default())
    }

    static func publish(_ track: Track, duration: Double, position: Double, observation: PlaybackPresentationSnapshot,
                        defaultRate: Float, artwork: MPMediaItemArtwork?, to center: MPNowPlayingInfoCenter) {
        let clock = LockScreenClock.state(observation: observation)
        let elapsed = observation.displayPosition(fallback: position)
        center.playbackState = clock.playbackState
        var info: [String: Any] = [
            MPMediaItemPropertyTitle: track.title,
            MPMediaItemPropertyArtist: track.artist,
            MPMediaItemPropertyPlaybackDuration: duration,
            MPNowPlayingInfoPropertyElapsedPlaybackTime: elapsed,
            MPNowPlayingInfoPropertyPlaybackRate: clock.rate,
            // «по умолчанию» — цель трека, а не временный коэффициент сведения: после возврата скорость там же
            MPNowPlayingInfoPropertyDefaultPlaybackRate: Double(defaultRate),
        ]
        if let album = track.album?.title { info[MPMediaItemPropertyAlbumTitle] = album }
        if let artwork { info[MPMediaItemPropertyArtwork] = artwork }
        center.nowPlayingInfo = info
    }

    /// Обложка для экрана блокировки — качается один раз на трек, под фоновой задачей: в фоне без неё iOS заморозит
    /// процесс посреди загрузки и на экране блокировки останется пусто (Б1).
    /// force — обложку только что добили (`TrackBackfill`), скачать заново.
    func update(artworkFor track: Track, force: Bool = false) {
        guard engine.current?.ref == track.ref, engine.current?.coverURL == track.coverURL else { return }
        guard force || artworkRequest?.matches(ref: track.ref, url: track.coverURL) != true else {
            update()
            return
        }
        resetArtwork()
        let request = PlaybackArtworkRequest(ref: track.ref, url: track.coverURL)
        artworkRequest = request
        update()
        guard let url = track.coverURL.flatMap(URL.init(string:)) else { return }
        let covers = covers
        artworkTask = Task { [weak self] in
            guard !Task.isCancelled else { return }
            let hold = BackgroundHold.shared.begin("artwork")
            defer { BackgroundHold.shared.end(hold) }
            let data = try? await covers.data(from: url).0
            guard !Task.isCancelled, let self, self.artworkRequest == request,
                  let current = self.engine.current, request.matches(ref: current.ref, url: current.coverURL) else { return }
            let pixels = CoverDecoder.artworkPixels
            let image = await CoverDecoder.shared.image(data, px: pixels, maximum: pixels)
            guard !Task.isCancelled, self.artworkRequest == request, let latest = self.engine.current,
                  request.matches(ref: latest.ref, url: latest.coverURL) else { return }
            self.artwork = image.map(Self.artwork)
            self.update()
        }
    }

    private func resetArtwork() {
        artworkTask?.cancel()
        artworkTask = nil
        artworkRequest = nil
        artwork = nil
    }

    /// Вне главного актора: iOS просит картинку с любого потока, а замыкание с главного актора упало бы
    /// на проверке изоляции.
    nonisolated static func artwork(_ image: UIImage) -> MPMediaItemArtwork {
        MPMediaItemArtwork(boundsSize: image.size) { _ in image }
    }
}

// MARK: - Локальная очередь с одним аппаратным выходом

extension PlaybackEngine {
    /// Не берём частоту подготовленной B. Пока текущего DSP нет, это прогноз для выбранного выхода.
    var equalizerSampleRate: Double {
        if let rendered, let rate = rendered.voice.dsp.equalizerRate { return rate }
        if rendered == nil, !isHLS, let item = currentItem, item === player.currentItem, item.audioMix != nil,
           let deck = blendDecks[ObjectIdentifier(item)], deck.item === item, let rate = deck.dsp.equalizerRate {
            return rate
        }
        return EqualizerCurve.validRate(AVAudioSession.sharedInstance().sampleRate)
    }

    /// Считывается только открытой панелью звука. После смены деки или
    /// маршрута нужен свежий блок текущего владельца на этом выходе.
    func processingRoute(_ monitor: inout PlaybackRoute.Monitor) -> PlaybackRoute {
        let block: UInt64
        if let rendered {
            block = rendered.voice.dsp.latestPCMBlock
        } else if let item = currentItem, item === player.currentItem, item.audioMix != nil,
                  let deck = blendDecks[ObjectIdentifier(item)], deck.item === item {
            block = deck.dsp.latestPCMBlock
        } else {
            block = 0
        }
        return monitor.sample(route: SingleOutputRoute(), revision: renderRevision, generation: loadToken,
                              hls: isHLS && currentItem != nil, playing: playbackPresentation.canAdvance,
                              external: rendered == nil && player.isExternalPlaybackActive,
                              block: BlendClock.seconds(ticks: block), now: BlendClock.now())
    }
}

private extension PlaybackEngine {
    static func renderFile(_ ref: String) -> RenderStream.File? {
        if DownloadStore.shared.localURL(ref) != nil { return DownloadStore.shared.singleOutputAuthorization(ref: ref) }
        if WaveCache.shared.localURL(ref) != nil { return WaveCache.shared.renderFile(ref) }
        if TrackCache.shared.localURL(ref) != nil { return nil }
        return RecentCache.shared.renderFile(ref)
    }

    static func renderAuthorizationCurrent(_ file: RenderStream.File) -> Bool {
        // Same immutable admission from the same authoritative store. A newly
        // downloaded copy at a different URL does not revoke a still-owned cache file.
        DownloadStore.shared.retainsRenderAuthorization(file) ||
            WaveCache.shared.retainsRenderAuthorization(file) || RecentCache.shared.retainsRenderAuthorization(file)
    }

    var localRenderPair: PlaybackRenderAccess.LocalPair? {
        .init(queue: queueId, order: order, position: pos, trackCount: tracks.count,
              naturalNext: QueueMath.nextPos(pos, length: order.count, repeat: loopMode, manual: false),
              overlap: overlapSec, recap: isRecapQueue, sleepAtEnd: sleep?.isEndOfTrack == true)
    }

    var localRenderQueue: Bool {
        var refs = Set<String>()
        for index in order {
            guard tracks.indices.contains(index) else { return false }
            refs.insert(tracks[index].ref)
        }
        return Self.renderIndexContains(refs)
    }

    private static func renderIndexContains(_ refs: Set<String>) -> Bool {
        var rest = refs.subtracting(DownloadStore.shared.downloaded.map(\.ref))
        if !rest.isEmpty { rest.subtract(WaveCache.shared.renderRefs) }
        if !rest.isEmpty { rest.subtract(RecentCache.shared.renderRefs) }
        return rest.isEmpty
    }

    var renderAccess: PlaybackRenderAccess.Facts {
        .init(accountID: AccountStore.shared.signedIn ? AccountStore.shared.user?.id : nil,
              verifiedDev: SonarDeep.amDev, inRoom: inRoom, remoteActive: RemoteControl.shared.isActive,
              buildAllowed: !playbackBlocked)
    }

    /// Current exact source remains selected for a later explicit local Play. No
    /// backend is started by this revoked in-flight admission.
    func parkRenderAdmission(_ track: Track, at start: Double) {
        let selection = legacySelection
        pendingLegacySeek = PlaybackLegacyOwnership.parkedSeek(pendingLegacySeek, selection: selection, fallback: start)
        let parked = pendingLegacySeek?.target(for: selection) ?? start
        loadIntent = .paused
        isPlaying = false
        isLoading = false
        lastPlayingGeneration = nil
        pendingStart = nil // a new row with the same ref must not inherit the parked seek
        position = parked
        BackgroundHold.shared.end(&loadHold)
        nowPlaying.update()
        saveSnapshot(force: true)
    }

    /// Revocation must also retire an already paused graph. Preserve only its actual
    /// frozen media position for a later explicit Play, never automatically fallback.
    func revokeRenderAccess() {
        guard let deck = rendered else { return }
        pause()
        blend.abort()
        stopRender()
        if let current { parkRenderAdmission(current, at: deck.currentTime) }
        else {
            isPlaying = false
            isLoading = false
            nowPlaying.update()
            saveSnapshot(force: true)
        }
    }

    @discardableResult
    func checkRenderAccess() -> Bool {
        guard rendered != nil else { return true }
        guard let account = renderAccountID, renderAccess.permits(account: account) else {
            revokeRenderAccess()
            return false
        }
        return true
    }

    func openRender(_ track: Track, source: StreamSource, start: Double, token: Int, revision: Int,
                    pendingSeek: PlaybackLegacyOwnership.PendingSeek?, edition: EditionStamp?) async -> Bool {
        // До акустической проверки — штатная очередь владельца. Комната, HLS,
        // неподтверждённые файлы и смешанные пары сохраняют прежний транспорт.
        let admission = renderAccess
        guard let account = admission.accountID, admission.permits(account: account), let pair = localRenderPair,
              case let .file(url, label) = source, url.isFileURL,
              let file = Self.renderFile(track.ref), file.url == url,
              let peer = Self.renderFile(tracks[pair.next].ref), localRenderQueue else { return false }
        let prepared = try? await RenderStream.prepare(file, seconds: start)
        guard token == loadToken, current?.ref == track.ref, refreshPlaylistQueue(continuous: false) else {
            prepared?.cancelled.store(true, ordering: .releasing); return true
        }
        guard editionCurrent(edition) else {
            prepared?.cancelled.store(true, ordering: .releasing); return false
        }
        // Re-evaluate the exact verified account and exclusive playback environment,
        // not the cached facts from before the suspension. No stale fallback start.
        guard renderAccess.permits(account: account) else {
            prepared?.cancelled.store(true, ordering: .releasing)
            parkRenderAdmission(track, at: start)
            return true
        }
        guard Self.renderAuthorizationCurrent(file) else {
            // Do not hand the now-revoked file URL to the legacy native loader.
            prepared?.cancelled.store(true, ordering: .releasing)
            parkRenderAdmission(track, at: start)
            message = ServiceErrorText.text(NSError(domain: NSCocoaErrorDomain, code: NSFileReadNoSuchFileError))
            return true
        }
        // A more recent explicit seek must be consumed by the lawful legacy attach,
        // never start a graph prepared at the old position.
        guard pendingLegacySeek == pendingSeek else {
            prepared?.cancelled.store(true, ordering: .releasing); return false
        }
        guard let stream = prepared else { return false } // unsupported but still-authorized file
        guard revision == renderRevision, !inRoom, !playbackBlocked, !sessionActivation.interrupted, loadIntent.autoplay,
              activateSession(), loadIntent.autoplay else { stream.cancelled.store(true, ordering: .releasing); return false }
        guard token == loadToken, current?.ref == track.ref, refreshPlaylistQueue(continuous: false) else {
            stream.cancelled.store(true, ordering: .releasing); return true
        }
        guard renderAccess.permits(account: account) else {
            stream.cancelled.store(true, ordering: .releasing)
            parkRenderAdmission(track, at: start)
            return true
        }
        guard Self.renderAuthorizationCurrent(file) else {
            stream.cancelled.store(true, ordering: .releasing)
            parkRenderAdmission(track, at: start)
            message = ServiceErrorText.text(NSError(domain: NSCocoaErrorDomain, code: NSFileReadNoSuchFileError))
            return true
        }
        // Пока готовилась A, могли выключить перекрытие, заменить только B на одноимённую
        // запись, удалить её файл или дописать поток в конец очереди. A всё ещё может
        // законно стартовать на обычном транспорте, но не в экспериментальном графе.
        guard editionCurrent(edition), revision == renderRevision, localRenderPair == pair, tracks[pair.next].ref == peer.ref,
              Self.renderAuthorizationCurrent(peer), localRenderQueue else {
            stream.cancelled.store(true, ordering: .releasing)
            return false
        }
        for p in decks { p.pause(); p.removeAllItems() }
        guard decks.allSatisfy({ $0.currentItem == nil && $0.rate == 0 }) else {
            stream.cancelled.store(true, ordering: .releasing); return false
        }
        blendDecks.removeAll()
        let graph = RenderOutput()
        let deck = RenderDeck(output: graph, slot: active, file: file, stream: stream,
                              quality: label, leveler: track.loudness == nil,
                              isAuthorizationCurrent: { Self.renderAuthorizationCurrent(file) })
        deck.preservesPitch = pitchAlgorithm != .varispeed
        deck.rate = Double(effectiveRate)
        graph.install(deck)
        output = graph
        renderAccountID = account
        graph.onOwnedFilesChanged = { [weak self, weak graph] files in
            guard let self, let graph, self.output === graph else { return }
            WaveCache.shared.setRenderFiles(files)
            RecentCache.shared.setRenderFiles(files)
        }
        rememberRoute()
        rendered = deck
        isHLS = false
        duration = deck.duration
        position = deck.currentTime
        applyVolumes()
        deck.play()
        guard !deck.isPaused else {
            stopRender()
            if !Self.renderAuthorizationCurrent(file) {
                loadIntent = .paused; isPlaying = false; isLoading = false
                pendingStart = legacySelection?.savedStart(ref: track.ref, seconds: start)
                BackgroundHold.shared.end(&loadHold)
                message = ServiceErrorText.text(NSError(domain: NSCocoaErrorDomain, code: NSFileReadNoSuchFileError))
                nowPlaying.update(); saveSnapshot(force: true)
                return true
            }
            return false
        }
        do { try graph.start() } catch {
            stopRender()
            return false
        }
        if pendingLegacySeek == pendingSeek { pendingLegacySeek = nil }
        quality = label
        failStreak = 0
        isLoading = false
        isPlaying = true
        renderAdvancing = deck.fresh
        startPushPending = true
        lastPlayingGeneration = token
        BackgroundHold.shared.end(&loadHold)
        RemovedTracks.shared.mark(track.ref, false)
        updateFades()
        saveSnapshot(force: true)
        nowPlaying.update(artworkFor: track)
        backfillCurrent(track)
        topUpAutoplay()
        refreshWaveCache()
        renderSnapshot("render.start")
        renderTick = Task { [weak self, weak graph] in
            while !Task.isCancelled {
                do { try await Task.sleep(for: .milliseconds(100)) } catch { return }
                guard let self, self.output === graph else { return }
                self.pollRender()
            }
        }
        return true
    }

    func pollRender() {
        guard refreshPlaylistQueue() else { return }
        guard let deck = rendered, let output else { return }
        output.bus.collect()
        guard checkRenderAccess() else { return }
        guard !playbackBlocked else { if isPlaying { suspendForBuildAccess() }; return }
        // A completely prefetched stream has no remaining producer to detect
        // deletion/replacement. Revalidate each actual slot on this 100ms control
        // tick, not in the audio callback or via a whole inventory scan.
        for case let slot? in output.slots { _ = slot.validateAuthorization() }
        guard isPlaying, loadIntent.autoplay, !sessionActivation.interrupted, !deck.seeking else { return }
        if deck.stream.failed.load(ordering: .acquiring) {
            renderSnapshot("render.decode_failed")
            pause()
            stopRender()
            if let current { pendingStart = legacySelection?.savedStart(ref: current.ref, seconds: position) }
            message = ServiceErrorText.text(NSError(domain: NSCocoaErrorDomain, code: NSFileReadCorruptFileError))
            return
        }
        let seconds = deck.currentTime
        if let tail = renderTail {
            if tail.stream.unavailable { cancelPlain() }
            else if tail.voice.faded.load(ordering: .acquiring) || tail.ended {
                output.release(tail)
                renderTail = nil
            }
        }
        listened(at: seconds)
        position = seconds
        armTrackFade()
        if renderedRate != deck.actualRate || deck.fresh != renderAdvancing {
            renderedRate = deck.actualRate
            renderAdvancing = deck.fresh
            nowPlaying.update()
        }
        if startPushPending, seconds > 0.2 {
            startPushPending = false
            saveSnapshot(force: true)
        } else { saveSnapshot() }
        if keepLyricLoop(at: seconds, ended: deck.ended) { return }
        if deck.ended {
            if endPlaylistPass() { return }
            if sleep?.isEndOfTrack != true, blend.isActive || blend.phase == .prerolling,
               blend.finishNow(naturalEnd: true) { return }
            if sleep?.isEndOfTrack != true, startPlain(deck, atEnd: true) { return }
            finishPlay(skipped: false)
            switch QueueMath.naturalEnd(pos: pos, length: order.count, repeat: loopMode,
                                        sleepAtEnd: sleep?.isEndOfTrack == true) {
            case .pause(let target):
                sleep = nil
                pause()
                if let target, target != pos { pos = target; load(autoplay: false) }
                else { seek(to: 0); queueEnded = target == nil }
            case .replay: seek(to: 0)
            case .advance:
                if let target = QueueMath.nextPos(pos, length: order.count, repeat: loopMode, manual: false) {
                    pos = target
                    load(autoplay: true)
                } else { pause(); seek(to: 0); queueEnded = true }
            }
            return
        }
        topUpFixedTempo()
        if Autoplay.needsLastCall(left: order.count - pos - 1, remaining: duration - seconds), Date() >= topUpRetryAt {
            topUpRetryAt = Date().addingTimeInterval(Autoplay.retrySec)
            topUpAutoplay()
        }
        guard renderTail == nil, !considerBlend(seconds: seconds), sleep?.isEndOfTrack != true,
              loopMode != .one, duration - seconds < max(Self.preloadLead, overlapSec + 10) else { return }
        if plainNext != nil { _ = startPlain(deck, atEnd: false); return }
        guard renderPreload == nil, Date() >= preloadRetryAt, let next = upNext.first,
              Self.renderFile(next.ref) != nil else { return }
        _ = loadRenderPeer(next.ref, start: 0) { [weak self] peer in
            self?.plainNext = peer as? RenderDeck
            if peer == nil { self?.preloadRetryAt = Date().addingTimeInterval(5) }
        }
    }

    func loadRenderPeer(_ ref: String, start: Double, done: @escaping @MainActor ((any BlendDeckControl)?) -> Void)
        -> (@MainActor () -> Void)? {
        cancelPlain()
        guard let account = renderAccountID, renderAccess.permits(account: account),
              let graph = output, let owner = rendered, let file = Self.renderFile(ref),
              let target = QueueMath.nextPos(pos, length: order.count, repeat: loopMode, manual: false),
              preloadTargetMatches(target, ref: ref) else { done(nil); return nil }
        let nextIndex = order[target]
        let track = tracks[nextIndex]
        let edition = editionStamp(for: track.ref)
        let request = renderRequest, token = loadToken, revision = renderRevision, requestedQueue = queueId
        renderPreload = Task { [weak self, weak graph, weak owner] in
            guard self?.preloadTargetMatches(target, ref: ref) == true, self?.order[target] == nextIndex else {
                if self?.renderRequest == request { self?.renderPreload = nil; done(nil) }
                return
            }
            let playable = try? await Self.source(for: track, fresh: false, blend: self?.blendOn == true, allowWidget: self?.inRoom == false)
            guard let self, request == self.renderRequest else { return }
            guard self.editionCurrent(edition), let playable, case let .file(url, label) = playable.source, url == file.url,
                  let stream = try? await RenderStream.prepare(file, seconds: start) else {
                if request == self.renderRequest { self.renderPreload = nil; done(nil) }
                return
            }
            guard !Task.isCancelled, request == self.renderRequest else {
                stream.cancelled.store(true, ordering: .releasing); return
            }
            self.renderPreload = nil
            guard let owner, let graph, self.output === graph, self.rendered === owner, token == self.loadToken,
                  self.renderRevision == revision, self.renderAccess.permits(account: account),
                  !self.sessionActivation.interrupted, !self.playbackBlocked,
                  self.queueId == requestedQueue, self.preloadTargetMatches(target, ref: ref), self.editionCurrent(edition),
                  self.order[target] == nextIndex, self.sleep?.isEndOfTrack != true,
                  Self.renderAuthorizationCurrent(file) else { stream.cancelled.store(true, ordering: .releasing); done(nil); return }
            let deck = RenderDeck(output: graph, slot: 1 - owner.slot, file: file, stream: stream,
                                  quality: label, leveler: track.loudness == nil,
                                  isAuthorizationCurrent: { [weak self] in
                                      guard let self, Self.renderAuthorizationCurrent(file) else { return false }
                                      if !self.order.indices.contains(self.pos) || self.order[self.pos] != nextIndex {
                                          if !self.blend.isActive || self.blend.phase == .prerolling {
                                              guard self.editionCurrent(edition) else { return false }
                                          }
                                      }
                                      guard self.playlistQueue?.links[nextIndex] != nil else { return true }
                                      guard self.queueId == requestedQueue else { return false }
                                      if self.order.indices.contains(self.pos), self.order[self.pos] == nextIndex {
                                          return self.finishingPlaylistSlot == nextIndex || self.playlistAllows(nextIndex)
                                      }
                                      return self.preloadTargetMatches(target, ref: ref) && self.order[target] == nextIndex
                                  })
            deck.voice.gain.store(Float(Loudness.gain(lufs: track.loudness, enabled: self.normalize)), ordering: .releasing)
            graph.install(deck)
            done(deck)
        }
        return { [weak self] in
            if self?.renderRequest == request { self?.cancelPlain() }
        }
    }

    func cancelPlain() {
        renderRequest &+= 1
        renderPreload?.cancel()
        renderPreload = nil
        if let plainNext { output?.release(plainNext); self.plainNext = nil }
        if let renderTail {
            if let rendered { output?.cancelPlainTail(renderTail, keeping: rendered) }
            else { output?.release(renderTail) }
            self.renderTail = nil
        }
    }

    func startPlain(_ a: RenderDeck, atEnd: Bool) -> Bool {
        guard let account = renderAccountID, renderAccess.permits(account: account),
              let b = plainNext, let graph = output, graph.slots[b.slot] === b,
              let target = QueueMath.nextPos(pos, length: order.count, repeat: loopMode, manual: false),
              preloadTargetMatches(target, ref: b.file.ref), b.validateAuthorization(), !b.stream.failed.load(ordering: .acquiring)
        else { cancelPlain(); return false }
        // После отказа перехода или перед авторской паузой оставляем готовую B до конца A.
        if !atEnd && blend.needsSingleDeckFallback(a.file.ref, b.file.ref, on: a) { return false }
        let left = (a.duration - a.currentTime) / Double(max(a.actualRate, 0.5))
        let span = Fades.overlapSpan(seconds: overlapSec, outgoing: duration, incoming: b.duration)
        guard atEnd || (span > 0 && left <= span) else { return false }
        plainNext = nil
        let settings = sound(b.file.ref)
        b.preservesPitch = !settings.linked
        b.rate = settings.rate
        if !atEnd { b.voice.fadeIn(frames: Int(left * 48_000)) }
        b.play()
        guard !b.isPaused else { graph.release(b); return false }
        if !atEnd {
            renderTail = a
            a.voice.fadeOut(frames: Int(left * 48_000))
        } else { graph.release(a) }
        advanceRender(b, to: target, listened: 0)
        return true
    }

    func promoteRender(_ candidate: any BlendDeckControl, listened: Double, accepted: () -> Void) -> Bool {
        guard let b = candidate as? RenderDeck else { return false }
        guard let account = renderAccountID, renderAccess.permits(account: account),
              let graph = output, graph.slots[b.slot] === b, b.slot != active, b.outputConfirmed(),
              let target = QueueMath.nextPos(pos, length: order.count, repeat: loopMode, manual: false),
              preloadTargetMatches(target, ref: b.file.ref), loadIntent.autoplay, !sessionActivation.interrupted,
              !playbackBlocked, sleep?.isEndOfTrack != true else { return true }
        accepted()
        advanceRender(b, to: target, listened: listened)
        blendPromoted = true
        if visiblePlayback, let done = blend.done {
            BlendRatings.shared.open(done)
            TelemetryLive.shared.blendDone(done)
        }
        return true
    }

    func advanceRender(_ b: RenderDeck, to target: Int, listened: Double) {
        finishPlay(skipped: false)
        pos = target
        loadToken += 1
        active = b.slot
        rendered = b
        lastPlayingGeneration = loadToken
        naturalEndGate.clear()
        beginClockTrace(traceAttempt(.promoted, ref: b.file.ref))
        retried = false
        safeRetried = false
        brokenTried = false
        advancePrivacy()
        resetListening()
        listenedMs = listened
        intervals.promoted(seconds: listened / 1000, now: Date())
        position = b.currentTime
        duration = b.duration
        quality = b.quality
        playingPreview = false
        renderedRate = b.actualRate
        renderAdvancing = b.fresh
        applyTrackSound(for: b.file.ref)
        if let current { nowPlaying.update(artworkFor: current) }
        updateFades()
        saveSnapshot(force: true)
        topUpAutoplay()
        refreshWaveCache()
        renderSnapshot("render.handoff")
    }

    func releaseRender(_ deck: any BlendDeckControl) -> Bool {
        guard let deck = deck as? RenderDeck else { return false }
        if deck !== rendered { output?.release(deck) }
        return true
    }

    func settleRender() -> Bool {
        guard let rendered else { return false }
        rendered.rate = Double(effectiveRate)
        blendPromoted = false
        applyTempo()
        nowPlaying.update()
        return true
    }

    func pauseRender() {
        guard let rendered else { return }
        output?.pause()
        rendered.pause()
        isPlaying = false
        nowPlaying.update()
        saveSnapshot(force: true)
    }

    func resumeRender() {
        guard refreshPlaylistQueue(continuous: false) else { return }
        guard checkRenderAccess() else { return }
        guard let output, let rendered, loadIntent.autoplay, !playbackBlocked,
              !sessionActivation.interrupted, activateSession(), loadIntent.autoplay else { return }
        guard rendered.validateAuthorization() else {
            stopRender()
            if let current { pendingStart = legacySelection?.savedStart(ref: current.ref, seconds: position) }
            load(autoplay: true)
            return
        }
        pausedOutsideRoom = false
        rememberRoute()
        rendered.play()
        guard !rendered.isPaused else { pause(); return }
        do { try output.start() } catch { pause(); return }
        queueEnded = false
        lastPlayingGeneration = loadToken
        isPlaying = true
        blend.resume()
        nowPlaying.update()
        updateFades()
    }

    func rememberRoute() {
        privateRoute = currentRouteIsPrivate()
    }

    func currentRouteIsPrivate() -> Bool {
        AVAudioSession.sharedInstance().currentRoute.outputs.contains {
            [.headphones, .bluetoothA2DP, .bluetoothHFP, .bluetoothLE, .airPlay].contains($0.portType)
        }
    }

    @discardableResult
    func renderRouteChanged(_ reason: AVAudioSession.RouteChangeReason?) -> Bool {
        renderRevision &+= 1
        guard let output else { return false }
        blend.invalidateHandoff("смена_конфигурации")
        cancelPlain()
        let ports = AVAudioSession.sharedInstance().currentRoute.outputs
        let speaker = ports.isEmpty || ports.contains { $0.portType == .builtInSpeaker || $0.portType == .builtInReceiver }
        let action = RenderOutput.routeAction(removed: reason == .oldDeviceUnavailable, wasPrivate: privateRoute,
            speaker: speaker, interrupted: sessionActivation.interrupted, allowed: loadIntent.autoplay && !playbackBlocked,
            playing: isPlaying, running: output.engine.isRunning)
        switch action {
        case .pause:
            pause()
            return true
        case .suspend: pauseRender()
        case .restart: resumeRender()
        case .keep: rememberRoute()
        }
        return false
    }

    func checkRenderInventory() {
        WaveCache.shared.flushReleasedRenderPins()
        if let rendered, !rendered.validateAuthorization() { pause(); stopRender() }
    }

    func resetRenderSession() {
        renderRevision &+= 1
        guard let rendered else { return }
        let at = rendered.currentTime
        pause()
        blend.abort()
        stopRender()
        if let current { pendingStart = legacySelection?.savedStart(ref: current.ref, seconds: at) }
    }

    func stopRender() {
        cancelPlain()
        renderTick?.cancel()
        renderTick = nil
        output?.stop()
        output = nil
        rendered = nil
        renderAccountID = nil
        renderedRate = nil
        renderAdvancing = false
    }

    var renderMarkerCurrent: Bool {
        markedDeck != nil && markedDeck === rendered && markerAttempt?.generation == loadToken && markerAttempt?.id == currentTrace?.id
    }

    func markRender() -> Bool? {
        guard let rendered else { return nil }
        guard let trace = currentTrace, trace.generation == loadToken, output?.slots[rendered.slot] === rendered else { return false }
        markerSequence &+= 1
        markerAttempt = currentTrace
        markedItem = nil
        markedDeck = rendered
        soundMarker = markerSequence
        recordRoute("marker", [.init("marker", markerSequence)], priority: 4, pin: true)
        renderSnapshot("output.marker")
        renderMarkerFlight(.marker, marker: markerSequence)
        scheduleMarkerWindow()
        return true
    }

    func reportRender(_ heard: Bool?) -> Bool {
        guard renderMarkerCurrent else { return false }
        recordRoute("outcome", [.init("marker", markerSequence),
            .init("markRoute", markedRouteGeneration), .init("sameRoute", markedRouteGeneration == routeTrace.generation),
            .init("uninterrupted", markedOutputGeneration == diagnosticRoute),
            .init("heard", heard.map { $0 ? 1 : 0 } ?? -1)], priority: 3)
        renderSnapshot("output.outcome", heard: heard)
        markedDeck = nil
        markerAttempt = nil
        soundMarker = nil
        return true
    }

    // Timed PCM buckets are AVPlayer-only. On the local graph record actual, fresh
    // voice observations plus the separate post-mixer peaks; no fake PCM history.
    private func renderMarkerFlight(_ phase: PlaybackFlightPhase, marker: Int) {
        guard let output, let rendered, let trace = currentTrace, trace.generation == loadToken,
              output.slots[rendered.slot] === rendered else { return }
        let now = BlendClock.now(), session = AVAudioSession.sharedInstance()
        for deck in output.slots.compactMap({ $0 }) {
            let primary = deck === rendered
            guard primary || deck === renderTail || deck === plainNext ||
                (blend.diagnosticPeer(of: rendered) as? RenderDeck) === deck else { continue }
            let samplePhase: PlaybackFlightPhase = primary ? phase : (phase == .marker ? .peerMarker : .peerAfterMarker)
            let pcm = deck.voice.dsp.pcmObservation
            let age = pcm.block > 0 ? PlaybackFlight.ms(now - BlendClock.seconds(ticks: pcm.block)) : -1
            let captureMs = PlaybackFlight.ms(ProcessInfo.processInfo.systemUptime-trace.start)
            let bufferAheadMs = PlaybackFlight.ms(Double(deck.stream.buffered) / 48000)
            let gainMilli = PlaybackTrace.rateMilli(deck.voice.gain.load(ordering: .acquiring))
            let route = Self.traceRouteFamily(session.currentRoute.outputs.map(\.portType))
            var fields: [PlaybackTrace.Field] = []
            fields.append(.init("phase", samplePhase.rawValue))
            fields.append(.init("marker", marker))
            fields.append(.init("captureMs", captureMs))
            fields.append(.init("path", 5))
            fields.append(.init("slot", deck.slot))
            fields.append(.init("epoch", deck.epoch))
            fields.append(.init("sampleAgeMs", age))
            fields.append(.init("posMs", PlaybackFlight.ms(deck.currentTime)))
            fields.append(.init("bufferAheadMs", bufferAheadMs))
            fields.append(.init("voiceGainMilli", gainMilli))
            fields.append(.init("voicePlaying", deck.voice.playing.load(ordering: .acquiring)))
            fields.append(.init("seekPending", deck.seeking))
            fields.append(.init("underruns", deck.stream.underruns.load(ordering: .acquiring)))
            fields.append(.init("route", fixed: route))
            fields.append(.init("systemVolumeMilli", PlaybackTrace.rateMilli(session.outputVolume)))
            fields.append(.init("routeChannels", session.outputNumberOfChannels))
            // RenderStream changes on seek, the voice and its DSP do not. lastBlock is
            // published by THIS stream after successful rendering; never import old levels.
            let streamBlock = deck.stream.lastBlock.load(ordering: .acquiring)
            if !deck.seeking, streamBlock >= pcm.block, pcm.block > max(pcm.began, pcm.lastBad),
               age >= 0, PlaybackOutputWatch.isFresh(age) {
                if let db = PlaybackOutputWatch.db(pcm.inputPeak) { fields.append(.init("inDb", db)) }
                if let db = PlaybackOutputWatch.db(pcm.outputPeak) { fields.append(.init("outDb", db)) }
            }
            Journal.shared.flight(trace, phase: samplePhase.rawValue, marker: marker, rows: [fields])
        }
    }

    func renderSnapshot(_ stage: StaticString, heard: Bool? = nil, marker: Int? = nil, extra: [PlaybackTrace.Field] = []) {
        guard let output, let rendered, let trace = currentTrace else { return }
        let bus = output.bus
        let session = AVAudioSession.sharedInstance()
        let markerID = marker ?? soundMarker ?? 0
        let heardValue: Int = heard.map { $0 ? 1 : 0 } ?? -1
        let route = Self.traceRouteFamily(session.currentRoute.outputs.map(\.portType))
        var fields: [PlaybackTrace.Field] = []
        fields.append(.init("backend", fixed: "render"))
        fields.append(.init("mixerFrames", bus.frames.load(ordering: .acquiring)))
        fields.append(.init("peakLeftMilli", Int(bus.peakLeft.load(ordering: .relaxed) * 1000)))
        fields.append(.init("peakRightMilli", Int(bus.peakRight.load(ordering: .relaxed) * 1000)))
        fields.append(.init("slot", rendered.slot))
        fields.append(.init("epoch", rendered.epoch))
        fields.append(.init("seeking", rendered.seeking))
        fields.append(.init("underruns", rendered.stream.underruns.load(ordering: .relaxed)))
        fields.append(.init("marker", markerID))
        fields.append(.init("heard", heardValue))
        fields.append(.init("nowOp", trace.id))
        fields.append(.init("markOp", trace.id))
        fields.append(.init("sameItem", true))
        fields.append(.init("route", fixed: route))
        fields.append(.init("systemVolumeMilli", PlaybackTrace.rateMilli(session.outputVolume)))
        fields.append(contentsOf: extra)
        Journal.shared.trace(trace, stage, fields)
    }
}

// MARK: - Добровольная передача между своими устройствами

extension DeviceHandoff {
    static let shared = DeviceHandoff(makePlayer: { PlaybackEngine.Transfer() }) {
        try await AccountStore.shared.handoff($0)
    }
}

extension PlaybackEngine {
    @MainActor final class Transfer: HandoffPlayer {
        private let engine = PlaybackEngine.shared
        private let session = ListeningSession.current
        private let mark = PrivateSession.shared.mark
        private let account = AccountStore.shared
        private var generation = PlaybackEngine.shared.loadToken
        private var selection = PlaybackEngine.shared.legacySelection
        private var intent = PlaybackEngine.shared.intentGeneration
        private var pauseSequence = PlaybackEngine.shared.handoffPauseSequence
        private var prepared: (Track, SharedItem)?
        private var previous: PlaybackSnapshot?
        private var receiving = false
        private var pausedSource = false
        private var suspended = false

        var sameSession: Bool { session == .current && account.signedIn && session.owner.accountKey != nil }

        private var ownsSelection: Bool {
            sameSession && generation == engine.loadToken && selection == engine.legacySelection &&
                intent == engine.intentGeneration && pauseSequence == engine.handoffPauseSequence
        }

        var current: Bool {
            PrivateSession.shared.publicSince(mark) && ownsSelection && engine.refreshPlaylistQueue() && engine.finishingPlaylistSlot == nil &&
                !engine.playbackBlocked && !OfflineFlag.isOn &&
                !engine.sharedSessionProtected && !engine.sessionActivation.interrupted &&
                !engine.blendHold && engine.renderTail == nil && !engine.holdsOfflineStop &&
                SettingsStore.shared.string("privacy.now_playing") != "nobody"
        }

        private func card(_ track: Track) -> HandoffTrack {
            .init(ref: track.ref, title: track.title, artist: track.artist,
                  durationMs: track.durationMs, explicit: track.explicit)
        }

        var offer: (track: HandoffTrack, position: Int)? {
            guard current, engine.visiblePlayback, let track = engine.current, track.available, engine.servedBy == nil,
                  !engine.playingPreview, !engine.isLoading, engine.provisionalItem == nil,
                  engine.loadIntent.autoplay, !engine.queueEnded, engine.outputSeekPending == nil else { return nil }
            let observed = engine.playbackPresentation
            let value = card(track)
            guard observed.canAdvance, value.accepts(value, measured: engine.duration),
                  observed.elapsed >= 0, observed.elapsed * 1000 < Double(value.durationMs) else { return nil }
            return (value, Int(observed.elapsed * 1000))
        }

        func release() -> Int? {
            guard !pausedSource, let position = offer?.position else { return nil }
            engine.pause()
            pauseSequence = engine.handoffPauseSequence
            pausedSource = true
            return position
        }

        private var idleReceiver: Bool {
            current && !engine.isPlaying && !engine.isLoading && !engine.loadIntent.autoplay &&
                engine.provisionalItem == nil
        }

        /// Проверяем именно запрошенный поток, без поиска двойника, резервного
        /// сервиса, отрывка или файла на устройстве отправителя.
        func prepare(_ requested: HandoffTrack) async throws -> Int? {
            guard idleReceiver, requested.valid,
                  let track = await MusicCore.shared.track(ref: requested.ref), idleReceiver, track.available,
                  requested.accepts(card(track), measured: Double(track.durationMs) / 1000) else { return nil }
            let source = try await MusicCore.shared.stream(requested.ref, fresh: true)
            guard idleReceiver else { return nil }
            let item = engine.makeItem(source)
            let (playable, duration) = try await item.asset.load(.isPlayable, .duration)
            guard idleReceiver, playable, requested.accepts(card(track), measured: duration.seconds) else { return nil }
            prepared = (track, SharedItem(ref: track.ref, playable: .init(source: source, via: nil), item: item))
            return Int((duration.seconds * 1000).rounded())
        }

        func start(position: Int, deadline: ContinuousClock.Instant) async -> Bool {
            guard idleReceiver, let (track, item) = prepared, (0..<track.durationMs).contains(position),
                  ContinuousClock.now < deadline else { return false }
            previous = engine.currentSnapshot()
            engine.provisionalItem = item.item
            var exact = item
            exact.handoffTime = Double(position) / 1000
            engine.play([track], at: 0, context: t("Устройства"), tapped: true, prepared: exact)
            generation = engine.loadToken
            selection = engine.legacySelection
            intent = engine.intentGeneration
            pauseSequence = engine.handoffPauseSequence
            receiving = true
            while current, ContinuousClock.now < deadline, !Task.isCancelled {
                guard engine.current?.ref == track.ref, engine.lastFailedRef != track.ref else { return false }
                if engine.currentItem === item.item, engine.player.currentItem === item.item,
                   item.item.status == .readyToPlay, engine.outputSeekPending == nil {
                    let sample = engine.playbackPresentation
                    if sample.canAdvance, sample.elapsed >= Double(position) / 1000 - 0.25,
                       sample.elapsed < Double(position) / 1000 + 2 { return true }
                }
                try? await Task.sleep(for: .milliseconds(50))
            }
            suspendUnconfirmed()
            return false
        }

        func suspendUnconfirmed() {
            guard receiving, !suspended, ownsSelection else { return }
            engine.pause()
            pauseSequence = engine.handoffPauseSequence
            suspended = true
        }

        /// При потере ответа не включаем источник вслепую. Только отмена
        /// сервером возвращает звук, и лишь пока это наша автоматическая пауза.
        func finish(accepted: Bool?) {
            defer { prepared = nil; previous = nil }
            guard ownsSelection else {
                if receiving, engine.provisionalItem === prepared?.1.item { engine.provisionalItem = nil }
                return
            }
            if pausedSource, accepted == false, current, !engine.loadIntent.autoplay { engine.resume() }
            guard receiving, engine.provisionalItem === prepared?.1.item else { return }
            if accepted == true, current {
                engine.provisionalItem = nil
                if suspended { engine.resume() }
                engine.saveSnapshot(force: true)
                return
            }
            suspendUnconfirmed()
            engine.provisionalItem = nil
            engine.dropQueueInMemory()
            if let previous { engine.apply(previous, mode: .queue) }
        }
    }
}

extension PlaybackEngine {
    /// Смотрим только на уже выбранную дорожку активной деки. Не открываем второй поток ради меню.
    func audioSignalRows(for ref: String) async -> [PlaybackSignalRow] {
        guard let item = currentItem, player.currentItem === item, current?.ref == ref,
              item.status == .readyToPlay else { return [] }
        let epoch = outputEpoch
        var measured: Double?
        if let activeTrack = item.tracks.first(where: { $0.isEnabled && $0.assetTrack?.mediaType == .audio })?.assetTrack {
            measured = try? await Self.inputSampleRate(activeTrack)
        }
        guard !Task.isCancelled, epoch == outputEpoch, currentItem === item, player.currentItem === item,
              current?.ref == ref, item.status == .readyToPlay else { return [] }
        let missing = t("Нет данных")
        var result = [PlaybackSignalRow]()
        func append(_ label: String, _ value: String?) {
            result.append(.init(id: label, value: value ?? missing))
        }
        func hz(_ value: Double?) -> String? {
            PlayerPlaybackQualityLabel.frequency(value).map { t("{f} Гц", ["f": String($0)]) }
        }
        let session = AVAudioSession.sharedInstance()
        let location = (item.asset as? AVURLAsset)?.url
        let file = location?.isFileURL == true
        let own = ServiceRegistry.service(of: ref)
        let provider = servedBy ?? own
        let serviceName = provider.map { t(ServiceRegistry.info($0).name) }
        append("Источник звука", file ? t("Файл на устройстве") : serviceName)
        if let own, let servedBy, own != servedBy, let serviceName {
            append("Резервный сервис", t(ServiceRegistry.info(own).name) + " → " + serviceName)
        }
        var formats = [PlayerPlaybackQualityLabel.display(quality)].compactMap { $0 }
        if isHLS { formats.append("HLS") }
        if playingPreview { formats.append(t("Короткий фрагмент")) }
        append("Формат потока", formats.isEmpty ? nil : formats.joined(separator: " · "))
        append("Контейнер", PlayerPlaybackQualityLabel.container(location?.pathExtension))
        append("Частота источника", hz(measured))
        let speed = player.rate
        if speed.isFinite && speed > 0 {
            append("Скорость", String(format: "%.2f×", speed))
        }
        var effects = [String]()
        if item.audioMix != nil && !isHLS {
            let prefs = SettingsStore.shared
            let curve = equalizer.preview ?? eqGains
            if prefs.bool(Equalizer.enabledKey) && curve.contains(where: { abs($0) > 0.001 }) {
                effects.append(t("Эквалайзер"))
            }
            if !pitchLinked && pitch != 0 { effects.append(t("Тональность")) }
            if reverb > 0 { effects.append(t("Реверберация")) }
            if space > 0 { effects.append(t("Пространство")) }
        }
        if normalize && current?.loudness != nil { effects.append(t("Нормализация громкости")) }
        if blend.phase == .running { effects.append("Blend") }
        append("Обработка звука", effects.isEmpty ? t("Без эффектов") : effects.joined(separator: " · "))
        let output: String = switch session.currentRoute.outputs.first?.portType {
        case .bluetoothA2DP, .bluetoothHFP, .bluetoothLE: "Bluetooth"
        case .airPlay: "AirPlay"
        case .builtInSpeaker: t("Динамик")
        case .headphones: t("Наушники")
        case .usbAudio: "USB"
        case nil: missing
        default: t("Системный выход")
        }
        append("Устройство вывода", [output, hz(session.sampleRate)].compactMap { $0 }.joined(separator: " · "))
        return result
    }

    private nonisolated static func inputSampleRate(_ track: AVAssetTrack) async throws -> Double? {
        let formats = try await track.load(.formatDescriptions)
        guard formats.count == 1, let format = formats.first else { return nil }
        return CMAudioFormatDescriptionGetStreamBasicDescription(format)?.pointee.mSampleRate
    }
}

extension PlaybackEngine {
    var canPlanQueue: Bool {
        !inRoom && !playbackBlocked && !RemoteControl.shared.isActive && !BlendPartyStore.shared.isActive &&
            !isRecapQueue && current != nil
    }

    func plan(_ placement: QueuePlan.Placement, moving selection: QueueUpcomingSelection? = nil) -> Int? {
        guard canPlanQueue else { return nil }
        var remaining = order
        if let selection {
            guard let offset = upcomingOffset(for: selection), offset >= (holdsNextForEdit ? 1 : 0) else { return nil }
            remaining.remove(at: pos + 1 + offset)
        }
        return QueuePlan.slot(placement, tracks: tracks, order: remaining, pos: pos, hold: holdsNextForEdit,
                              origin: homeOrigin, manual: queueMarks.manual, automatic: autoIndices)
    }

    var repeatHint: String? {
        repeatMode == .one ? t("Повтор трека включён. Для перехода нажми «Далее».") : nil
    }

    func schedule(_ entry: QueueUpcomingSelection, at placement: QueuePlan.Placement) -> QueueBatchEdit? {
        guard refreshPlaylistQueue(), let at = plan(placement, moving: entry),
              let offset = upcomingOffset(for: entry), playlistAllows(entry.trackIndex) else { return nil }
        let row = tracks[entry.trackIndex]
        guard row.available, !RemovedTracks.shared.refs.contains(row.ref), !OfflineFlag.isOn || Self.isLocal(row.ref)
        else { return nil }
        var remaining = order
        remaining.remove(at: pos + 1 + offset)
        let action: QueueBatchEdit.Action = remaining.indices.contains(at) ? .before(remaining[at]) : .last
        guard let edit = editUpcoming([entry], action: action) else { return nil }
        if let repeatHint { message = repeatHint }
        return edit
    }

    func pinQueue(_ selected: Set<QueueUpcomingSelection>, on: Bool) {
        guard canPlanQueue, refreshPlaylistQueue(), !selected.isEmpty else { return }
        let start = pos + (holdsNextForEdit ? 2 : 1)
        let slots = Set(selected.map { $0.trackIndex })
        guard selected.allSatisfy({ $0.queue == queueId }), slots.isSubset(of: order.dropFirst(start)) else { return }
        if on {
            queueMarks.pinned.formUnion(slots)
            if let ordered = QueuePlan.arranged(order, pos: pos, hold: holdsNextForEdit, pins: queueMarks.pinned,
                                                refs: tracks.map { $0.ref }, shuffle: nil) {
                applyUpcoming(ordered)
            }
        } else {
            queueMarks.pinned.subtract(slots)
            touch()
            saveSnapshot(force: true)
        }
    }
}

extension PlaybackEngine {
    /// Оценка пути воспроизведения для расчёта длительности сета.
    func predictsRender(_ list: [Track]) -> Bool {
        let access = renderAccess
        guard list.count > 1, let account = access.accountID, access.permits(account: account) else { return false }
        // Прогноз опирается на индекс. Не открываем все файлы списка в главном потоке.
        return Self.renderIndexContains(Set(list.map(\.ref)))
    }


}

// MARK: - Согласованное сведение комнаты

extension PlaybackEngine: RoomBlendPlayer {
    private func acceptsRoomBlend(_ room: Room) -> Bool {
        guard let plan = room.blend, plan.stage == "preparing" || plan.stage == "armed",
              current?.ref == RoomPlan.currentRef(room), current?.available == true,
              contextTitle == RoomContext.of(room.id), !playingPreview, servedAlias == nil,
              !playbackBlocked, !holdsOfflineStop, !OfflineFlag.isOn, !blendRemotelyOff, sleep?.isEndOfTrack != true,
              rendered == nil, !blend.isActive, !blendHold, preloaded == nil, outgoing == nil,
              tracks.count == 1, order == [0], let item = currentItem, item.status != .failed else { return false }
        return plan.matches(room, lengths: (plan.aEnd, plan.bEnd))
    }

    private func roomEditionCurrent(_ pair: RoomBlendDeck) -> Bool {
        YandexEditions.allowsPreparedRoom(stampCurrent: editionCurrent(roomEditionStamp),
                                        alreadyRunning: pair.frame?.runB == true)
    }

    func prepareRoomBlend(_ room: Room, next: Track) async -> Bool {
        let edition = editionStamp(for: next.ref)
        let generation = loadToken, network = OfflineFlag.revision, session = AccountStore.shared.buildAccessSessionEpoch
        guard acceptsRoomBlend(room), next.ref == room.nextEntry?.ref, next.available,
              let playable = try? await Self.source(for: next, fresh: false, blend: true),
              generation == loadToken, network == OfflineFlag.revision, !Task.isCancelled,
              session == AccountStore.shared.buildAccessSessionEpoch, editionCurrent(edition) else { return false }
        return await installRoomBlend(room, next: next, playable: playable, edition: edition)
    }

    func installRoomBlend(_ room: Room, next: Track, playable: MusicCore.Playable,
                          edition: EditionStamp? = nil) async -> Bool {
        let stamp = edition ?? editionStamp(for: next.ref)
        guard editionCurrent(stamp), acceptsRoomBlend(room), let plan = room.blend, next.ref == room.nextEntry?.ref,
              next.available, !playable.preview, playable.via == nil, !Task.isCancelled,
              let first = currentItem, player.currentItem === first, roomDeck == nil else { return false }
        let item = makeItem(playable.source)
        let second = installBlendStandby(item, gain: 0)
        let pair = RoomBlendDeck(room: room, plan: plan, first: first, second: item,
                                 output: second, track: next, quality: Self.label(playable.source),
                                 hls: Self.streamsHLS(playable.source))
        roomEditionStamp = stamp
        roomDeck = pair
        guard await Self.blendReady(first), editionCurrent(stamp),
              await Self.blendReady(item), editionCurrent(stamp),
              roomDeck === pair, currentItem === first, player.currentItem === first, standby === second,
              await pair.position(room), editionCurrent(stamp), roomDeck === pair, pair.lengths != nil, acceptsRoomBlend(room) else {
            if roomDeck === pair { discardRoomBlend() }
            return false
        }
        if !pair.hls {
            let deck = blendDeck(for: item, on: second, hls: false)
            AudioTap.attach(to: item, leveler: next.loudness == nil, blend: deck.dsp)
        }
        return true
    }

    func applyRoomBlend(_ room: Room, now: Int, held: Bool, force: Bool) -> Bool {
        if let pair = roomDeck, !roomEditionCurrent(pair) { discardRoomBlend(); return false }
        guard let pair = roomDeck, let plan = room.blend, pair.planID == plan.id,
              pair.roomID == room.id, acceptsRoomBlend(room), pair.output === standby,
              pair.a === currentItem, pair.track.ref == room.nextEntry?.ref,
              let lengths = pair.lengths, plan.matches(room, lengths: lengths) else { return false }
        if plan.stage == "preparing" { return player.currentItem === pair.a && pair.frame == nil }
        if sessionActivation.interrupted { pair.output.pause(); return true }
        let paused = held || pausedOutsideRoom
        guard let frame = plan.frame(room, now: now, lengths: lengths, held: paused) else { return false }
        // До конца A комната ведёт его через привычную подстройку, затем обе деки идут на 1×.
        if frame.aMs >= plan.aOut - 500 {
            setRoomRate(1)
            if paused || !room.playing {
                if player.rate != 0 || loadIntent.autoplay {
                    if pausedOutsideRoom { pause() } else { pauseForRoom() }
                }
            } else if !frame.finished, player.currentItem === pair.a {
                let error = abs(currentSeconds() * 1000 - Double(frame.aMs))
                if outputSeekPending == nil, force || (error > 100 && (player.rate == 0 || pair.frame?.runB != true)) {
                    seek(toMs: frame.aMs)
                }
                if player.rate == 0 { resume() }
            } else if frame.finished, player.rate != 0 { player.pause() }
        }
        guard roomDeck === pair else { return false }
        if frame.runB && frame.finished && !loadIntent.autoplay {
            // Личную паузу могли снять между EOF и запоздавшим ответом ведущего.
            guard !paused, activateSession() else { return false }
            loadIntent = .play
        }
        if frame.runB, !loadIntent.autoplay || sessionActivation.interrupted { return false }
        pair.sync(frame, now: now, force: force)
        applyVolumes()
        return true
    }

    func discardRoomBlend() {
        guard let pair = roomDeck else { return }
        roomDeck = nil
        roomEditionStamp = nil
        pair.stop()
        blendDecks[ObjectIdentifier(pair.b)] = nil
        applyVolumes()
    }

    func promoteRoomBlend(_ room: Room, previous: Room, held: Bool) -> Bool {
        if let pair = roomDeck, !roomEditionCurrent(pair) { discardRoomBlend(); return false }
        guard let pair = roomDeck, pair.frame != nil, pair.lengths != nil, pair.planID == previous.blend?.id,
              pair.roomID == room.id, acceptsRoomBlend(previous), pair.output === standby,
              pair.a === currentItem, pair.track.ref == RoomPlan.currentRef(room),
              standby.currentItem === pair.b, pair.b.status == .readyToPlay else { return false }
        let pause = held || pausedOutsideRoom || sessionActivation.interrupted || !loadIntent.autoplay
        if pause { standby.pause() }
        roomDeck = nil
        roomEditionStamp = nil
        finishPlay(skipped: false)
        player.pause()
        player.removeAllItems()
        blendDecks[ObjectIdentifier(pair.a)] = nil
        active = 1 - active
        tracks = [pair.track]
        queueId += 1
        fadeIn = nil
        naturalEndGate.clear()
        advance(to: Preloaded(pos: 0, ref: pair.track.ref, item: pair.b, onStandby: true,
                              quality: pair.quality, hls: pair.hls, via: nil, slot: 0))
        if pause { loadIntent = .paused }
        isPlaying = player.rate != 0
        updateFades()
        return true
    }
}
