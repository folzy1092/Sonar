import Foundation
import Observation

// Сет-билдер на iPhone (docs/PACK_2.md §1) — зеркало `windows/src/player/blend/set-builder.svelte.ts`: досчитать
// анализ сведения тем трекам, у кого его нет («Анализирую 7 из 23»), потом порядок `SetBuilder.build` под кривую.
// «Играть со сведением» — очередь в порядке сета и включённое Сведение, ⊕ «В мои плейлисты» — «Сет · <имя> (копия)».

@MainActor
@Observable
final class BlendSetStore {
    static let shared = BlendSetStore()

    // У каждого окна редактора один источник карт и снимков файлов. Сами
    // снимки читаем заново перед заменой и перед восстановлением версии.
    private let ownerRoot: URL
    private let mapsDirectory: URL
    private let files: @MainActor () -> [DownloadStore.FileSnapshot]
    private let request: @MainActor (String, @escaping @MainActor (BlendAnalysis?) -> Void) -> Void
    private let cancel: @MainActor ([String]) -> Void

    init(ownerRoot: URL = ListeningOwner.root, maps: URL = BlendAnalysisFiles.directory,
         files: @escaping @MainActor () -> [DownloadStore.FileSnapshot] = {
             [DownloadStore.shared.fileSnapshot, WaveCache.shared.fileSnapshot]
         },
         request: @escaping @MainActor (String, @escaping @MainActor (BlendAnalysis?) -> Void) -> Void = {
             BlendAnalysisHub.shared.requestLow($0, done: $1)
         },
         cancel: @escaping @MainActor ([String]) -> Void = { BlendAnalysisHub.shared.cancel($0) }) {
        self.ownerRoot = ownerRoot
        mapsDirectory = maps
        self.files = files
        self.request = request
        self.cancel = cancel
    }

    /// Два одинаковых списка в разных открытиях шторки не делят ответы и действия.
    struct Session: Identifiable, Equatable {
        let id = UUID()
        let owner: ListeningSession
        let service: RemoteLibraryScope?
        let source: SetVersion.Source
        let ownerRoot: URL

        var archive: SetVersionArchive? {
            owner.owner.directory(in: ownerRoot).map { SetVersionArchive(ownerDirectory: $0, sourceKey: source.key) }
        }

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
    @ObservationIgnored private var checkTask: Task<Void, Never>?
    @ObservationIgnored private var originalRefs = Set<String>()
    private(set) var report: SetOffline?
    private(set) var checking = false
    private(set) var replacing = false
    private(set) var replacement: SetOffline.Choice?
    enum CheckFailure { case changed, tooLong }
    private(set) var checkFailure: CheckFailure?
    /// Общий анализ для всех вхождений. Внутренний nil означает неудачную попытку.
    private var found: [String: BlendAnalysis?] = [:]

    func isCurrent(_ token: Session) -> Bool { session == token && token.current }

    /// Трек сета по ref для загрузки файла анализа.
    func track(_ ref: String) -> Track? {
        guard session?.current == true else { return nil }
        return tracks.first { $0.ref == ref }
    }

    var analyzing: Bool { !tracks.isEmpty && done < total }
    var curve: SetCurve { draft.curve }
    var length: SetLength { draft.length }
    var calculating: Bool { draft.calculating || replacing }
    var result: SetResult? { replacing ? nil : draft.result }
    var timed: TimedSet? { draft.timed }

    struct Item: Identifiable {
        let id: Int
        let track: Track
        let row: SetRow
    }

    func rows(_ result: SetResult) -> [Item] {
        let list = applying(replacement, to: tracks)
        return result.rows.compactMap { row in
            guard let slot = row.slot, list.indices.contains(slot), list[slot].ref == row.ref else { return nil }
            return Item(id: slot, track: list[slot], row: row)
        }
    }

    private func applying(_ choice: SetOffline.Choice?, to input: [Track]) -> [Track] {
        guard let choice, input.indices.contains(choice.slot) else { return input }
        var list = input
        list[choice.slot] = choice.track
        return list
    }

    func start(_ list: [Track], name: String, owner: ListeningSession, service: RemoteLibraryScope?,
               source: SetVersion.Source) -> Session? {
        let token = Session(owner: owner, service: service, source: source, ownerRoot: ownerRoot)
        guard !list.isEmpty, token.current else { return nil }
        if let session { close(session) }
        session = token
        self.name = name
        tracks = Array(list.prefix(SetBuilder.maxTracks))
        originalRefs = Set(list.map(\.ref))
        cut = list.count - tracks.count
        // Лимит сборщика в строках. Файл анализируется один раз даже при повторах.
        var seen = Set<String>()
        let refs = tracks.map(\.ref).filter { seen.insert($0).inserted }
        total = refs.count
        for ref in refs {
            request(ref) { [weak self] a in
                guard let self, self.isCurrent(token), self.found[ref] == nil else { return }
                self.found[ref] = .some(a)
                self.done += 1
                if self.done == self.total { self.select(token) }
            }
        }
        return token
    }

    func toggle(_ slot: Int, in token: Session) {
        guard isCurrent(token), !replacing else { return }
        draft.toggle(slot)
    }

    private func input(_ list: [Track], replacement: SetOffline.Choice?) -> [SetInput] {
        list.map { track in
            let a = replacement?.track.ref == track.ref ? replacement?.analysis : found[track.ref] ?? nil
            return SetInput(ref: track.ref, bpm: a?.bpm, key: a?.key, loudness: a?.loudness)
        }
    }

    /// Снимок настроек и уже известных строк берём на главном потоке. Планировщик пар
    /// не запрашивает сеть и не меняет настройки, очередь или активный переход.
    func select(_ token: Session, curve: SetCurve? = nil, length: SetLength? = nil, rebuild: Bool = false,
                energy: SetEnergy? = nil) {
        guard isCurrent(token), !rebuild || draft.canRebuild else { return }
        timingTask?.cancel()
        timingTask = nil
        replacing = false
        clearCheck()
        let list = applying(replacement, to: tracks)
        let candidates = analyzing ? nil : input(list, replacement: replacement)
        let shape = curve ?? self.curve, target = length ?? self.length
        let points = curve == nil ? (energy ?? draft.energy) : nil
        guard let forecast = draft.select(candidates, curve: shape, length: target, rebuild: rebuild, energy: points) else { return }
        measure(token, list: list, replacement: replacement, order: forecast.order, energy: forecast.energy,
                baseline: forecast.baseline) { store, result in
            if let result { store.draft.accept(result, for: forecast) }
        }
    }

    private struct Timing: Sendable {
        let input: [(SetTimeTrack, (lyrics: Lyrics, offset: Double)?)]
        let settings: BlendSettings
        let crossfadeMs: Double

        func items() -> [SetTimeTrack]? {
            var items = [SetTimeTrack]()
            for (var item, source) in input {
                guard !Task.isCancelled else { return nil }
                if let source, let map = item.analysis {
                    item.vocals = BlendVocalCues.timing(source.lyrics, offsetSec: source.offset, durationMs: map.durationMs)
                }
                items.append(item)
            }
            return items
        }
    }

    private func timing(_ list: [Track], replacement: SetOffline.Choice?) -> Timing {
        let engine = PlaybackEngine.shared
        let settings = engine.settings()
        let configured = Double(PlayerPrefs.crossfade(SettingsStore.shared))
        let crossfadeMs = 1000 * (configured > 0 ? configured : BlendPrefs.crossfadeDefaultSec)
        let direct = engine.predictsRender(list)
        let input = list.map { track -> (SetTimeTrack, (lyrics: Lyrics, offset: Double)?) in
            let map = replacement?.track.ref == track.ref ? replacement?.analysis : found[track.ref] ?? nil
            let sound = engine.sound(track.ref)
            let source = settings.timing == .cutLimit || map == nil || !track.available ? nil : LyricsStore.shared.loadedVocals(track.ref)
            let item = SetTimeTrack(ref: track.ref, durationMs: Double(track.durationMs), analysis: map,
                                    rate: sound.rate, linked: sound.linked, available: track.available, directReturn: direct)
            return (item, source)
        }
        return Timing(input: input, settings: settings, crossfadeMs: crossfadeMs)
    }

    private func measure(_ token: Session, list: [Track], replacement: SetOffline.Choice?, order: [Int]?,
                         energy: SetEnergy?, baseline: TimedSet.Baseline?,
                         finish: @escaping @MainActor (BlendSetStore, TimedSet?) -> Void) {
        let curve = draft.curve, length = draft.length, pins = draft.pins
        let snapshot = timing(list, replacement: replacement)
        timingTask = Task { [weak self] in
            guard !Task.isCancelled else { return }
            let worker = Task.detached(priority: .userInitiated) { () -> TimedSet? in
                guard let items = snapshot.items() else { return nil }
                return SetBuilderTime.build(items, curve: curve, length: length, settings: snapshot.settings,
                                            crossfadeMs: snapshot.crossfadeMs, order: order, preserveOccurrences: true,
                                            energy: energy, pins: pins, previous: baseline)
            }
            let result = await withTaskCancellationHandler {
                await worker.value
            } onCancel: {
                worker.cancel()
            }
            guard !Task.isCancelled, let self, self.isCurrent(token) else { return }
            finish(self, result)
        }
    }

    private func clearCheck() {
        checkTask?.cancel()
        checkTask = nil
        checking = false
        checkFailure = nil
        report = nil
    }

    private var localFiles: [DownloadStore.FileSnapshot] { files() }

    func checkOffline(_ token: Session) {
        guard isCurrent(token), let result, !result.rows.isEmpty else { return }
        clearCheck()
        checking = true
        let list = applying(replacement, to: tracks)
        let slots = result.rows.compactMap(\.slot)
        let files = localFiles, maps = mapsDirectory
        let excluded = originalRefs, suggest = replacement == nil
        checkTask = Task { [weak self] in
            guard !Task.isCancelled else { return }
            let task = Task.detached(priority: .utility) {
                SetOffline.check(slots, tracks: list, excluding: excluded, suggest: suggest, files: files, maps: maps)
            }
            let checked = await withTaskCancellationHandler {
                await task.value
            } onCancel: {
                task.cancel()
            }
            guard !Task.isCancelled, let self, self.isCurrent(token) else { return }
            self.checking = false
            self.report = checked
            self.checkTask = nil
        }
    }

    /// Проверка не разрешает автообмен. Подтверждение и отмена относятся к тому же
    /// месту черновика, изменения исходного плейлиста и очереди здесь нет.
    func changeOffline(_ token: Session, undo: Bool, current: @escaping @MainActor () -> [Track]) {
        guard isCurrent(token), let result, !checking, undo == (replacement != nil),
              let choice = undo ? replacement : report?.choice, !draft.pins.contains(choice.slot) else { return }
        clearCheck()
        let next = undo ? nil : choice
        let list = applying(next, to: tracks)
        let slots = result.rows.compactMap(\.slot)
        if !undo, !SetOffline.sourceMatches(slots: slots, original: tracks, current: current()) {
            checkFailure = .changed
            return
        }
        replacing = true
        let finish: @MainActor (BlendSetStore, TimedSet?) -> Void = { store, timed in
            let files = store.localFiles, original = store.tracks, excluded = store.originalRefs
            store.checkTask = Task { [weak store] in
                guard !Task.isCancelled else { return }
                let worker = Task.detached(priority: .userInitiated) {
                    next?.fits(slots, tracks: original, excluding: excluded, files: files) ?? true
                }
                let matches = await withTaskCancellationHandler {
                    await worker.value
                } onCancel: {
                    worker.cancel()
                }
                guard !Task.isCancelled, let store, store.isCurrent(token) else { return }
                store.checkTask = nil
                store.replacing = false
                if let next {
                    guard matches, next.isCurrent(in: store.localFiles),
                          SetOffline.sourceMatches(slots: slots, original: original, current: current()) else {
                        store.checkFailure = .changed
                        return
                    }
                }
                let candidates = store.input(list, replacement: next)
                guard store.draft.replace(choice.slot, input: candidates, timed: timed) else {
                    store.checkFailure = .tooLong
                    return
                }
                store.replacement = next
                store.checkOffline(token)
            }
        }
        if length == .all {
            finish(self, nil)
        } else {
            // Ровно видимые позиции. Ручная кривая уже учтена в их порядке.
            measure(token, list: list, replacement: next, order: slots, energy: nil, baseline: nil, finish: finish)
        }
    }

    enum VersionFailure: Error { case changed, unavailable }

    /// Единственная запись на диске перед восстановлением — резервная версия текущего
    /// черновика. До успешной записи и проверки все действия остаются обратимыми.
    func saveVersion(_ token: Session, restoring target: SetVersion?,
                     current: @MainActor () -> SetVersion.Source) async throws -> SetVersion {
        guard isCurrent(token), let archive = token.archive, let result, !result.rows.isEmpty,
              !checking, current() == token.source, target?.matches(token.source) != false,
              replacement?.isCurrent(in: localFiles) != false else { throw VersionFailure.changed }
        let before = draft, previous = replacement
        let order = result.rows.compactMap(\.slot)
        let points = before.restoredTransitions ?? before.timed?.transitions
        let snapshot = points == nil ? timing(applying(previous, to: tracks), replacement: previous) : nil
        let files = localFiles, maps = mapsDirectory
        let worker = Task.detached(priority: .userInitiated) { () throws -> (SetVersion, SetOffline.Choice?) in
            if let target {
                guard try archive.read(target.id) == target else { throw VersionFailure.changed }
            }
            let next = try target?.replacement.map { saved in
                guard let choice = SetOffline.restore(saved, files: files, maps: maps) else { throw VersionFailure.changed }
                return choice
            }
            let cues: [SetTransitionPoint]
            if let points { cues = points }
            else if let snapshot, let items = snapshot.items(),
                    let predicted = SetBuilderTime.points(items, order: order, settings: snapshot.settings,
                                                          crossfadeMs: snapshot.crossfadeMs) {
                cues = predicted
            } else { throw VersionFailure.unavailable }
            let swap = previous.map { SetVersion.Replacement(slot: $0.slot, track: $0.track, stamp: $0.stamp) }
            return (SetVersion(source: token.source, draft: before, replacement: swap,
                               transitions: cues, beforeRestore: target != nil), next)
        }
        let (saved, next) = try await withTaskCancellationHandler {
            try await worker.value
        } onCancel: {
            worker.cancel()
        }
        try Task.checkCancellation()
        guard isCurrent(token), current() == token.source, draft.revision == before.revision,
              !checking, !calculating, previous?.isCurrent(in: localFiles) != false,
              next?.isCurrent(in: localFiles) != false else { throw VersionFailure.changed }
        let restored = try target.map { version in
            let candidates = input(applying(next, to: tracks), replacement: next)
            guard let restored = version.restored(in: token.source, input: candidates, revision: before.revision + 1)
            else { throw VersionFailure.changed }
            return restored
        }
        try archive.append(saved)
        if let restored {
            timingTask?.cancel()
            timingTask = nil
            clearCheck()
            draft = restored
            replacement = next
            if next != nil || OfflineMode.shared.isOn { checkOffline(token) }
        }
        return saved
    }

    func close(_ token: Session) {
        guard session == token else { return }
        session = nil
        timingTask?.cancel()
        timingTask = nil
        clearCheck()
        replacing = false
        replacement = nil
        originalRefs = []
        draft = SetDraft()
        // Общие с плеером запросы доработают даже после закрытия сета.
        if !tracks.isEmpty { cancel(tracks.map(\.ref)) }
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
        let list = applying(replacement, to: current)
        let slots = result.rows.compactMap(\.slot)
        guard slots.count == result.rows.count, SetOffline.sourceMatches(slots: slots, original: tracks, current: current),
              zip(result.rows, slots).allSatisfy({ $0.ref == list[$1].ref }) else { return .order }
        if let replacement, slots.contains(replacement.slot), report?.missing.contains(replacement.slot) == true {
            return .unavailable
        }
        if !draft.pins.isEmpty && shuffle { return .shuffle }
        if draft.pins.isEmpty && !OfflineMode.shared.isOn { return nil }
        for row in result.rows {
            guard let slot = row.slot, list[slot].available,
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
        // Даже при включённой сети локальная замена должна остаться тем же файлом.
        // Не делать запросы к диску при каждой перерисовке кнопки запуска.
        if let replacement, result.rows.contains(where: { $0.slot == replacement.slot }),
           !replacement.isCurrent(in: localFiles) {
            checkFailure = .changed
            report = nil
            return false
        }
        let source = applying(replacement, to: current)
        let list = result.rows.compactMap { $0.slot.map { source[$0] } }
        guard !list.isEmpty else { return false }
        let slots = result.rows.compactMap { row -> SetTransition.Slot? in
            guard let index = row.slot, token.source.rows.indices.contains(index) else { return nil }
            let item = token.source.rows[index]
            return .init(source[index], index: index, sourceRef: item.ref, itemID: item.itemId)
        }
        let key = token.source.key.hasPrefix("sonar:") ? token.source.key : nil
        let context = title
        let previous = engine.roomQueueGeneration
        SettingsStore.shared.set("audio.blend", .bool(true))
        close(token)
        engine.play(list, at: 0, context: context)
        if previous != engine.roomQueueGeneration, slots.count == list.count {
            engine.bindPlayedSet(.init(source: key, slots: slots), owner: token.owner, service: token.service)
        }
        return true
    }

    /// Отказ в сохранении оставляет черновик. Перемешивание влияет только на запуск.
    func copy(_ token: Session, current: [Track]) -> (name: String, tracks: [Track])? {
        guard issue(token, current: current, shuffle: false) != .order, let result else { return nil }
        let source = applying(replacement, to: current)
        let list = result.rows.compactMap { $0.slot.map { source[$0] } }
        guard !list.isEmpty else { return nil }
        return (title, list)
    }
}
