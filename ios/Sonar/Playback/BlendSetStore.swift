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
    var curve: SetCurve = .wave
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

    var result: SetResult? {
        guard !tracks.isEmpty, !analyzing else { return nil }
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
            }
        }
    }

    func close() {
        seq += 1
        // ещё не начатые анализы этого сета больше не нужны (идущие доработают)
        if !tracks.isEmpty { hub.cancel(tracks.map(\.ref)) }
        tracks = []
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
        let name = title
        close()
        return (name, list)
    }
}
