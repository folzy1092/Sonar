import Foundation
import Observation

// Сет-билдер на iPhone (docs/PACK_2.md §1) — зеркало `windows/src/player/blend/set-builder.svelte.ts`: досчитать
// анализ сведения тем трекам, у кого его нет («Анализирую 7 из 23»), потом порядок `SetBuilder.build` под кривую.
// «Играть со сведением» — очередь в порядке сета и включённое Сведение, ⊕ «В мои плейлисты» — «Сет · <имя> (копия)».

@MainActor
@Observable
final class BlendSetStore {
    static let shared = BlendSetStore()

    /// Два одинаковых списка в разных открытиях шторки не делят ответы и действия.
    struct Session: Identifiable, Equatable {
        let id = UUID()
        let owner: ListeningSession
        let service: RemoteLibraryScope?

        @MainActor var current: Bool {
            owner == .current && service?.isCurrent() != false
        }
    }

    private(set) var session: Session?
    private(set) var name = ""
    private(set) var tracks: [Track] = []
    private(set) var draft = SetDraft()
    private(set) var total = 0
    private(set) var done = 0
    private(set) var cut = 0
    @ObservationIgnored private var timingTask: Task<Void, Never>?
    /// Общий анализ для всех вхождений. Внутренний nil означает неудачную попытку.
    private var found: [String: BlendAnalysis?] = [:]
    private var hub: BlendAnalysisHub { .shared }

    func isCurrent(_ token: Session) -> Bool { session == token && token.current }

    /// Трек сета по ref для загрузки файла анализа.
    func track(_ ref: String) -> Track? {
        guard session?.current == true else { return nil }
        return tracks.first { $0.ref == ref }
    }

    var analyzing: Bool { !tracks.isEmpty && done < total }
    var curve: SetCurve { draft.curve }
    var length: SetLength { draft.length }
    var calculating: Bool { draft.calculating }
    var result: SetResult? { draft.result }
    var timed: TimedSet? { draft.timed }

    struct Item: Identifiable {
        let id: Int
        let track: Track
        let row: SetRow
    }

    func rows(_ result: SetResult) -> [Item] {
        result.rows.compactMap { row in
            guard let slot = row.slot, tracks.indices.contains(slot), tracks[slot].ref == row.ref else { return nil }
            return Item(id: slot, track: tracks[slot], row: row)
        }
    }

    func start(_ list: [Track], name: String, owner: ListeningSession, service: RemoteLibraryScope?) -> Session? {
        let token = Session(owner: owner, service: service)
        guard !list.isEmpty, token.current else { return nil }
        if let session { close(session) }
        session = token
        self.name = name
        tracks = Array(list.prefix(SetBuilder.maxTracks))
        cut = list.count - tracks.count
        // Лимит сборщика в строках. Файл анализируется один раз даже при повторах.
        var seen = Set<String>()
        let refs = tracks.map(\.ref).filter { seen.insert($0).inserted }
        total = refs.count
        for ref in refs {
            hub.requestLow(ref) { [weak self] a in
                guard let self, self.isCurrent(token), self.found[ref] == nil else { return }
                self.found[ref] = .some(a)
                self.done += 1
                if self.done == self.total { self.select(token) }
            }
        }
        return token
    }

    func toggle(_ slot: Int, in token: Session) {
        guard isCurrent(token) else { return }
        draft.toggle(slot)
    }

    /// Снимок настроек и уже известных строк берём на главном потоке. Планировщик пар
    /// не запрашивает сеть и не меняет настройки, очередь или активный переход.
    func select(_ token: Session, curve: SetCurve? = nil, length: SetLength? = nil, rebuild: Bool = false,
                energy: SetEnergy? = nil) {
        guard isCurrent(token), !rebuild || draft.canRebuild else { return }
        timingTask?.cancel()
        timingTask = nil
        let candidates = analyzing ? nil : tracks.map { track in
            let a = found[track.ref] ?? nil
            return SetInput(ref: track.ref, bpm: a?.bpm, key: a?.key, loudness: a?.loudness)
        }
        let shape = curve ?? self.curve, target = length ?? self.length
        let points = curve == nil ? (energy ?? draft.energy) : nil
        guard let forecast = draft.select(candidates, curve: shape, length: target, rebuild: rebuild, energy: points) else { return }
        let engine = PlaybackEngine.shared
        let settings = engine.settings()
        let configured = Double(PlayerPrefs.crossfade(SettingsStore.shared))
        let crossfadeMs = 1000 * (configured > 0 ? configured : BlendPrefs.crossfadeDefaultSec)
        let input = tracks.map { track -> (SetTimeTrack, (lyrics: Lyrics, offset: Double)?) in
            let map = found[track.ref] ?? nil
            let sound = engine.sound(track.ref)
            let source = settings.timing == .cutLimit || map == nil || !track.available ? nil : LyricsStore.shared.loadedVocals(track.ref)
            let item = SetTimeTrack(ref: track.ref, durationMs: Double(track.durationMs), analysis: map,
                                    rate: sound.rate, linked: sound.linked, available: track.available)
            return (item, source)
        }
        timingTask = Task { [weak self] in
            guard !Task.isCancelled else { return }
            let worker = Task.detached(priority: .userInitiated) { () -> TimedSet? in
                var items = [SetTimeTrack]()
                for (var item, source) in input {
                    guard !Task.isCancelled else { return nil }
                    if let source, let map = item.analysis {
                        item.vocals = BlendVocalCues.timing(source.lyrics, offsetSec: source.offset, durationMs: map.durationMs)
                    }
                    items.append(item)
                }
                return SetBuilderTime.build(items, curve: forecast.curve, length: forecast.length, settings: settings,
                                            crossfadeMs: crossfadeMs, order: forecast.order, preserveOccurrences: true,
                                            energy: forecast.energy, pins: forecast.pins, previous: forecast.baseline)
            }
            let result = await withTaskCancellationHandler {
                await worker.value
            } onCancel: {
                worker.cancel()
            }
            guard !Task.isCancelled, let self, self.isCurrent(token), let result else { return }
            self.draft.accept(result, for: forecast)
        }
    }

    func close(_ token: Session) {
        guard session == token else { return }
        session = nil
        timingTask?.cancel()
        timingTask = nil
        draft = SetDraft()
        // Общие с плеером запросы доработают даже после закрытия сета.
        if !tracks.isEmpty { hub.cancel(tracks.map(\.ref)) }
        tracks = []
        name = ""
        found = [:]
        cut = 0
        total = 0
        done = 0
    }

    var title: String { t("Сет · {name}", ["name": name]) }

    enum Issue {
        case order, shuffle, unavailable
    }

    /// Повторная проверка после фильтра офлайна или редактирования исходного списка.
    func issue(_ token: Session, current: [Track], shuffle: Bool) -> Issue? {
        guard isCurrent(token), let result else { return .order }
        for row in result.rows {
            guard let slot = row.slot, current.indices.contains(slot), tracks.indices.contains(slot),
                  row.ref == current[slot].ref, row.ref == tracks[slot].ref,
                  current[slot].title == tracks[slot].title, current[slot].artist == tracks[slot].artist,
                  current[slot].durationMs == tracks[slot].durationMs else { return .order }
        }
        if draft.pins.isEmpty { return nil }
        if shuffle { return .shuffle }
        for row in result.rows {
            guard let slot = row.slot, current[slot].available,
                  OfflineMode.shared.filter.isAvailable(row.ref) else { return .unavailable }
        }
        return nil
    }

    /// Очередь в порядке сета со Сведением (Sonar Deep — как кнопка у плеера).
    func play(_ engine: PlaybackEngine, session token: Session, current: [Track]) -> Bool {
        guard !engine.playbackBlocked, !RemoteFlags.shared.isOff(RemoteFlags.blend),
              issue(token, current: current, shuffle: engine.shuffle) == nil, let result else { return false }
        guard !SonarDeep.locked(SonarDeep.mine()) else {
            DeepAccess.shared.refuse(SonarDeep.deepReason)
            return false
        }
        let list = result.rows.compactMap { $0.slot.map { current[$0] } }
        guard !list.isEmpty else { return false }
        let context = title
        SettingsStore.shared.set("audio.blend", .bool(true))
        close(token)
        engine.play(list, at: 0, context: context)
        return true
    }

    /// Отказ в сохранении оставляет черновик. Перемешивание влияет только на запуск.
    func copy(_ token: Session, current: [Track]) -> (name: String, tracks: [Track])? {
        guard issue(token, current: current, shuffle: false) != .order, let result else { return nil }
        let list = result.rows.compactMap { $0.slot.map { current[$0] } }
        guard !list.isEmpty else { return nil }
        return (title, list)
    }
}
