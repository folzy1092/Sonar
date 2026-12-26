import Foundation
import Observation

// Сет-билдер на iPhone (docs/PACK_2.md §1) — зеркало `windows/src/player/blend/set-builder.svelte.ts`: досчитать
// анализ сведения тем трекам, у кого его нет («Анализирую 7 из 23»), потом порядок `SetBuilder.build` под кривую.
// «Играть со сведением» — очередь в порядке сета и включённое Сведение, ⊕ «В мои плейлисты» — «Сет · <имя> (копия)».

@MainActor
@Observable
final class BlendSetStore {
    static let shared = BlendSetStore()

    private(set) var name = ""
    private(set) var tracks: [Track] = []
    var curve: SetCurve = .wave {
        didSet { if curve != oldValue { updateTiming() } }
    }
    var length: SetLength = .all {
        didSet { if length != oldValue { updateTiming() } }
    }
    private(set) var timed: TimedSet?
    @ObservationIgnored private var timingTask: Task<Void, Never>?
    private(set) var done = 0
    /// Сколько треков не вошло в сет (больше `SetBuilder.maxTracks`).
    private(set) var cut = 0
    /// Анализы по ref; значение nil — не вышло.
    private var found: [String: BlendAnalysis?] = [:]
    /// Порядок под текущую кривую: шторка читает `result` несколько раз за кадр — считаем один раз.
    @ObservationIgnored private var cached: (curve: SetCurve, result: SetResult)?
    @ObservationIgnored private var seq = 0

    private var hub: BlendAnalysisHub { .shared }

    /// Трек сета по ref — для загрузки файла анализа (`BlendAnalysisHub.trackOf`).
    func track(_ ref: String) -> Track? { tracks.first { $0.ref == ref } }

    var total: Int { tracks.count }
    var analyzing: Bool { !tracks.isEmpty && done < total }
    var calculating: Bool { length != .all && !tracks.isEmpty && !analyzing && timed == nil }

    var result: SetResult? {
        guard !tracks.isEmpty, !analyzing else { return nil }
        if length != .all { return timed?.result }
        if let cached, cached.curve == curve { return cached.result }
        let input = tracks.map { tr -> SetInput in
            guard let a = found[tr.ref] ?? nil else { return SetInput(ref: tr.ref, bpm: nil, key: nil, loudness: nil) }
            return SetInput(ref: tr.ref, bpm: a.bpm, key: a.key, loudness: a.loudness)
        }
        let built = SetBuilder.build(input, curve: curve)
        cached = (curve, built)
        return built
    }

    /// Строка сета с треком.
    struct Item: Identifiable {
        let track: Track
        let row: SetRow
        var id: String { track.ref }
    }

    /// Строки сета с треками, в порядке сета.
    func rows(_ result: SetResult) -> [Item] {
        let byRef = Dictionary(tracks.map { ($0.ref, $0) }, uniquingKeysWith: { a, _ in a })
        return result.rows.compactMap { row in byRef[row.ref].map { Item(track: $0, row: row) } }
    }

    func start(_ list: [Track], name: String) {
        var seen = Set<String>()
        let all = list.filter { seen.insert($0.ref).inserted }
        guard !all.isEmpty else { return }
        close()
        // анализ качает каждый трек — сет не больше `maxTracks` (Любимые на 2000 — часы трафика)
        let unique = Array(all.prefix(SetBuilder.maxTracks))
        cut = all.count - unique.count
        seq += 1
        let mine = seq
        self.name = name
        tracks = unique
        done = 0
        found = [:]
        for tr in unique {
            let ref = tr.ref
            hub.requestLow(ref) { [weak self] a in
                guard let self, mine == self.seq else { return }
                self.found[ref] = .some(a)
                self.cached = nil
                self.done += 1
                if self.done == self.total { self.updateTiming() }
            }
        }
    }

    /// Снимок настроек и уже известных строк берём на главном потоке. Планировщик пар
    /// не запрашивает сеть и не меняет настройки, очередь или активный переход.
    private func updateTiming() {
        timingTask?.cancel()
        timingTask = nil
        timed = nil
        guard length != .all, !tracks.isEmpty, !analyzing else { return }
        let engine = PlaybackEngine.shared
        let settings = engine.settings()
        let configured = Double(PlayerPrefs.crossfade(SettingsStore.shared))
        let crossfadeMs = 1000 * (configured > 0 ? configured : BlendPrefs.crossfadeDefaultSec)
        let input = tracks.compactMap { track -> (SetTimeTrack, (lyrics: Lyrics, offset: Double)?)? in
            guard track.available else { return nil }
            let map = found[track.ref] ?? nil
            let sound = engine.sound(track.ref)
            let source = settings.timing == .cutLimit || map == nil ? nil : LyricsStore.shared.loadedVocals(track.ref)
            let item = SetTimeTrack(ref: track.ref, durationMs: Double(track.durationMs), analysis: map,
                                    rate: sound.rate, linked: sound.linked)
            return (item, source)
        }
        let mine = seq, picked = length, shape = curve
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
                return SetBuilderTime.build(items, curve: shape, length: picked, settings: settings, crossfadeMs: crossfadeMs)
            }
            let result = await withTaskCancellationHandler {
                await worker.value
            } onCancel: {
                worker.cancel()
            }
            guard !Task.isCancelled, let self, self.seq == mine, self.length == picked, self.curve == shape else { return }
            self.timed = result
        }
    }

    func close() {
        seq += 1
        timingTask?.cancel()
        timingTask = nil
        timed = nil
        // Общие с плеером запросы доработают даже после закрытия сета.
        if !tracks.isEmpty { hub.cancel(tracks.map(\.ref)) }
        tracks = []
        length = .all
        found = [:]
        cached = nil
        done = 0
    }

    var title: String { t("Сет · {name}", ["name": name]) }

    /// Очередь в порядке сета со Сведением (Sonar Deep — как кнопка у плеера; выключить можно там же).
    func play(_ engine: PlaybackEngine) {
        // отключено дистанционно (`RemoteFlags`): настройку не пишем и сет не запускаем
        guard !RemoteFlags.shared.isOff(RemoteFlags.blend), let result else { return }
        // сет — сведение, Sonar Deep: без подписки (и в тесте Free) настройку не пишем, причина — тостом
        guard !SonarDeep.locked(SonarDeep.mine()) else { return DeepAccess.shared.refuse(SonarDeep.deepReason) }
        let list = rows(result).map(\.track)
        guard !list.isEmpty else { return }
        let context = title
        SettingsStore.shared.set("audio.blend", .bool(true))
        close()
        engine.play(list, at: 0, context: context)
    }

    /// Готовый сет для ⊕ «В мои плейлисты» (COMMUNITY Э10): название и треки по порядку; сборщик закрывается.
    func take() -> (name: String, tracks: [Track])? {
        guard let result else { return nil }
        let list = rows(result).map(\.track)
        guard !list.isEmpty else { return nil }
        let name = title
        close()
        return (name, list)
    }
}
