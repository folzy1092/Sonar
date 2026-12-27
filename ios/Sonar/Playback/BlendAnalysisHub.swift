import Foundation
import Observation

// Один на приложение: очередь анализа сведения (docs/BLEND.md §4) поверх файлов и расчёта `BlendAnalysisStore`.
// На ПК — `analyze.svelte.ts`. Экраны читают `tick` через `peek`/`state`/`stats`, чтобы обновиться, когда что-то
// досчиталось. Трек по ref даёт плеер (очередь, текущий, сет) — `trackOf`.

@MainActor
@Observable
final class BlendAnalysisHub {
    static let shared = BlendAnalysisHub()

    /// Растёт на каждое изменение очереди — повод перечитать.
    private(set) var tick = 0

    @ObservationIgnored var trackOf: @MainActor (String) -> Track? = { _ in nil }
    @ObservationIgnored private var candidates: [String: (track: Track, count: Int)] = [:]
    @ObservationIgnored private lazy var queue = BlendAnalyzeQueue(
        deps: BlendAnalysisStore.deps(track: { [weak self] ref in
            guard let self else { return nil }
            return self.trackOf(ref) ?? (self.canPrepareTempo ? self.candidates[ref]?.track : nil)
        }),
        onChange: { [weak self] in self?.tick += 1 }
    )

    func peek(_ ref: String) -> BlendAnalysis? {
        _ = tick
        return queue.peek(ref)
    }

    func state(_ ref: String) -> BlendAnalysisState {
        _ = tick
        return queue.state(ref)
    }

    func failure(_ ref: String) -> String? {
        _ = tick
        return queue.failure(ref)
    }

    func stats() -> BlendAnalyzeQueue.Stats {
        _ = tick
        return queue.stats()
    }

    var activeRefs: Set<String> { queue.activeRefs }

    func request(_ ref: String, done: (@MainActor (BlendAnalysis?) -> Void)? = nil) {
        queue.request(ref, from: .editor, done: done)
    }

    func follow(_ current: String?, next: String?, requestNew: Bool = true) {
        if let stitch, (stitch.ref != current && stitch.ref != next) || BlendAnalysisStore.limited {
            stitch.task.cancel()
            stitchTried.remove(stitch.ref)
        }
        queue.follow(current, next: next, requestNew: requestNew)
    }

    func stopFollowing() {
        follow(nil, next: nil, requestNew: false)
    }

    /// Сет-билдер: тот же низкий приоритет, что у сета, и ответ по каждому треку (прогресс «7 из 23»).
    func requestLow(_ ref: String, done: @escaping @MainActor (BlendAnalysis?) -> Void) {
        queue.request(ref, from: .builder, done: done)
    }

    var canPrepareTempo: Bool {
        !OfflineFlag.isOn && (!SettingsStore.shared.bool(DownloadStore.wifiOnlyKey) || NetworkStatus.shared.isUnmetered)
    }

    /// The recommendation is visible to the analyst only until its current request finishes.
    func prepareTempo(_ track: Track) async -> BlendAnalysis? {
        let hit = peek(track.ref)
        if hit?.version == blendAnalysisVersion || !canPrepareTempo || Task.isCancelled { return hit }
        let ref = track.ref
        candidates[ref] = (track, (candidates[ref]?.count ?? 0) + 1)
        let owner = BlendAnalysisOwner.tempo(UUID())
        return await withTaskCancellationHandler {
            await withCheckedContinuation { result in
                queue.request(ref, from: owner) { [weak self] analysis in
                    if let self, let entry = self.candidates[ref] {
                        self.candidates[ref] = entry.count > 1 ? (entry.track, entry.count - 1) : nil
                    }
                    result.resume(returning: analysis)
                }
            }
        } onCancel: {
            Task { @MainActor [weak self] in self?.queue.cancel([ref], from: owner) }
        }
    }

    /// Снять запросы закрытого редактора сета, сохранив активную очередь.
    func cancel(_ refs: [String]) {
        queue.cancel(Set(refs), from: .builder)
    }

    func party(_ refs: [String]) {
        for ref in refs { queue.request(ref, from: .party) }
    }

    func endParty(_ refs: Set<String>) {
        queue.cancel(refs, from: .party)
    }

    func suspendStitch() {
        if let stitch {
            stitch.task.cancel()
            stitchTried.remove(stitch.ref)
        }
    }

    /// Сеть вернулась — сбойные из-за офлайна можно пробовать снова.
    func forgetFailures() {
        queue.forgetFailures()
    }

    /// Уже решали, склеивать ли трек заранее, — в эту сессию не повторять (и не листать папку на каждом тике).
    @ObservationIgnored private var stitchTried: Set<String> = []
    @ObservationIgnored private var stitch: (ref: String, task: Task<Void, Never>)?

    /// Следующий трек со сведением: анализ есть, а склеенного файла нет — склеить заранее, чтобы дек сыграл
    /// файл (`BlendStitchCache`). Пока анализа нет, склейку сделает сам анализ.
    func prefetchStitch(_ track: Track) {
        let ref = track.ref
        // по сотовой с «Только по Wi‑Fi» или в офлайне — не отмечаем: попробуем снова, когда сеть сменится
        let mayDownload = !SettingsStore.shared.bool(DownloadStore.wifiOnlyKey) || NetworkStatus.shared.isUnmetered
        guard mayDownload, !OfflineFlag.isOn, stitch == nil, !stitchTried.contains(ref),
              queue.peek(ref) != nil, !queue.pending(ref), !BlendAnalysisStore.limited,
              queue.activeRefs.count < BlendAnalyzeQueue.concurrency else { return }
        stitchTried.insert(ref)
        let hasFile = DownloadStore.shared.localURL(ref) != nil || WaveCache.shared.localURL(ref) != nil
            || BlendStitchCache.shared.localURL(ref) != nil
        guard BlendStitchPlan.shouldPrefetch(ref: ref, durationMs: track.durationMs, offline: false,
                                             mayDownload: true, hasFile: hasFile, attempted: false) else { return }
        guard queue.beginPrefetch(ref) else {
            stitchTried.remove(ref)
            return
        }
        let task = Task.detached(priority: .utility) { await BlendAnalysisStore.prefetchStitch(track) }
        stitch = (ref, task)
        Task { [weak self] in
            await task.value
            self?.stitch = nil
            self?.queue.endPrefetch()
        }
    }

    /// Хранилище → «Сведение»: стереть анализы и склеенные файлы с диска и из памяти.
    func clear() {
        queue.reset()
        stitch?.task.cancel()
        stitchTried = []
        Task.detached(priority: .utility) {
            BlendAnalysisFiles.clear()
            BlendStitchCache.shared.clear()
        }
    }
}
