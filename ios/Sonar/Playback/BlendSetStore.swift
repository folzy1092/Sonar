import Foundation
import Observation

// Сет-билдер на iPhone (docs/PACK_2.md §1) — зеркало `windows/src/player/blend/set-builder.svelte.ts`: досчитать
// анализ сведения тем трекам, у кого его нет («Анализирую 7 из 23»), потом порядок `SetBuilder.build` под кривую.
// «Играть со сведением» — очередь в порядке сета и включённое Сведение, «Сохранить как плейлист» — «Сет · <имя>».

@MainActor
@Observable
final class BlendSetStore {
    static let shared = BlendSetStore()

    private(set) var name = ""
    private(set) var tracks: [Track] = []
    var curve: SetCurve = .wave
    private(set) var done = 0
    /// Анализы по ref; значение nil — не вышло.
    private var found: [String: BlendAnalysis?] = [:]
    @ObservationIgnored private var seq = 0

    private var hub: BlendAnalysisHub { .shared }

    /// Трек сета по ref — для загрузки файла анализа (`BlendAnalysisHub.trackOf`).
    func track(_ ref: String) -> Track? { tracks.first { $0.ref == ref } }

    var total: Int { tracks.count }
    var analyzing: Bool { !tracks.isEmpty && done < total }

    var result: SetResult? {
        guard !tracks.isEmpty, !analyzing else { return nil }
        let input = tracks.map { tr -> SetInput in
            guard let a = found[tr.ref] ?? nil else { return SetInput(ref: tr.ref, bpm: nil, key: nil, loudness: nil) }
            return SetInput(ref: tr.ref, bpm: a.bpm, key: a.key, loudness: a.loudness)
        }
        return SetBuilder.build(input, curve: curve)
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
        let unique = list.filter { seen.insert($0.ref).inserted }
        guard !unique.isEmpty else { return }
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
                self.done += 1
            }
        }
    }

    func close() {
        seq += 1
        tracks = []
        found = [:]
        done = 0
    }

    var title: String { t("Сет · {name}", ["name": name]) }

    /// Очередь в порядке сета со Сведением (Sonar Deep — как кнопка у плеера; выключить можно там же).
    func play(_ engine: PlaybackEngine) {
        guard let result else { return }
        let list = rows(result).map(\.track)
        guard !list.isEmpty else { return }
        let context = title
        SettingsStore.shared.set("audio.blend", .bool(true))
        close()
        engine.play(list, at: 0, context: context)
    }

    /// Свой плейлист «Сет · <имя>»; nil — не вышло.
    func save() -> String? {
        guard let result else { return nil }
        let list = rows(result).map(\.track)
        let name = title
        close()
        return PlaylistStore.shared.create(name: name, tracks: list) == nil ? nil : name
    }
}
