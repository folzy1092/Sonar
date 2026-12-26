import Foundation

// Очередь анализа сведения (docs/BLEND.md §4.1, §4.5) — зеркало `analyze-queue.ts` на ПК: не больше двух треков
// одновременно, текущий и следующий — раньше пула сета, один трек не считается дважды. Сначала смотрим в
// хранилище (готовый анализ той же версии), нет — считаем и сохраняем. Не вышло — помним причину до
// `forgetFailures` (сеть вернулась), чтобы не долбить один и тот же трек на каждом тике.
// Чистая логика: загрузка, расчёт и сохранение приходят снаружи (`Playback/BlendAnalysisStore.swift`, тесты);
// ответы — колбэками на главном потоке, чтобы тесты шли без ожиданий.

enum BlendAnalysisOwner: Hashable, Sendable {
    case playback, editor, builder, party, tempo(UUID)

    var urgent: Bool { self == .playback || self == .editor }
}

/// Один слот остаётся занят до ответа задачи, даже если она ещё закрывает временный файл.
@MainActor
final class BlendAnalysisWork {
    var task: Task<Void, Never>?
    private(set) var cancelled = false

    func cancel() {
        cancelled = true
        task?.cancel()
    }
}

struct BlendAnalyzeDeps {
    /// Готовые анализы из хранилища — любой версии, отбор здесь.
    var load: @MainActor ([String], BlendAnalysisWork, _ done: @escaping @MainActor ([String: BlendAnalysis]) -> Void) -> Void
    /// Скачать, декодировать и посчитать.
    var compute: @MainActor (String, BlendAnalysisWork, _ done: @escaping @MainActor (Result<BlendAnalysis, Error>) -> Void) -> Void
    var save: @MainActor (BlendAnalysis, BlendAnalysisWork, _ done: @escaping @MainActor () -> Void) -> Void
    var limited: @MainActor () -> Bool = { false }
}

/// `ready` — есть, `pending` — считается, `failed` — не вышло (будет обычный кроссфейд), `none` — не просили.
enum BlendAnalysisState: Sendable {
    case ready, pending, failed, none
}

@MainActor
final class BlendAnalyzeQueue {
    static let concurrency = 2

    struct Stats: Equatable {
        var ready: Int
        var waiting: Int
        var running: Int
        var failed: Int
        var computed: Int
    }

    @MainActor
    private final class Job {
        let ref: String
        let work = BlendAnalysisWork()
        var owners: Set<BlendAnalysisOwner> = []
        var urgent: Bool { owners.contains { $0.urgent } }
        var waiters: [(owner: BlendAnalysisOwner, done: @MainActor (BlendAnalysis?) -> Void)] = []

        init(ref: String) { self.ref = ref }
    }

    private enum InvalidAnalysis: Error { case incomplete }

    private let deps: BlendAnalyzeDeps
    private let onChange: @MainActor () -> Void
    private let limit: Int
    private var ready: [String: BlendAnalysis] = [:]
    private var failed: [String: String] = [:]
    private var waiting: [Job] = []
    private var running: [String: Job] = [:]
    private var prefetch: String?
    private var playback: Set<String> = []
    var activeRefs: Set<String> {
        var refs = Set(running.keys)
        if let prefetch { refs.insert(prefetch) }
        return refs
    }
    /// Растёт на `reset`: задачи старого поколения результат не записывают.
    private var generation = 0
    private var computed = 0

    init(deps: BlendAnalyzeDeps, concurrency: Int = BlendAnalyzeQueue.concurrency, onChange: @escaping @MainActor () -> Void = {}) {
        self.deps = deps
        self.limit = min(Self.concurrency, max(1, concurrency))
        self.onChange = onChange
    }

    /// Готовый анализ из памяти, без ожидания.
    func peek(_ ref: String) -> BlendAnalysis? {
        ready[ref]
    }

    /// Почему анализа нет (nil — не падал).
    func failure(_ ref: String) -> String? {
        failed[ref]
    }

    func pending(_ ref: String) -> Bool {
        running[ref] != nil || waiting.contains { $0.ref == ref }
    }

    func state(_ ref: String) -> BlendAnalysisState {
        if ready[ref] != nil { return .ready }
        if pending(ref) { return .pending }
        return failed[ref] != nil ? .failed : .none
    }

    func stats() -> Stats {
        Stats(ready: ready.count, waiting: waiting.count, running: running.count, failed: failed.count, computed: computed)
    }

    /// На время обновления через peek доступен старый анализ. При ошибке вернём его и в done.
    func request(_ ref: String, from owner: BlendAnalysisOwner = .editor,
                 done: (@MainActor (BlendAnalysis?) -> Void)? = nil) {
        if let hit = ready[ref], hit.version == blendAnalysisVersion {
            done?(hit)
            return
        }
        if failed[ref] != nil {
            done?(ready[ref])
            return
        }
        let job: Job
        if let live = running[ref], !live.work.cancelled {
            job = live
        } else if let queued = waiting.first(where: { $0.ref == ref }) {
            job = queued
        } else {
            job = Job(ref: ref)
            waiting.append(job)
        }
        job.owners.insert(owner)
        if let done { job.waiters.append((owner, done)) }
        pump()
    }

    /// Новые запросы появляются только на тике воспроизведения. При изменении очереди
    /// или на паузе можно сразу отозвать лишние, не запуская загрузку в фоне.
    func follow(_ current: String?, next: String?, requestNew: Bool = true) {
        let refs = [current, next].compactMap { $0 }
        let dropped = playback.subtracting(refs)
        if !dropped.isEmpty {
            playback.subtract(dropped)
            cancel(dropped, from: .playback)
        }
        guard requestNew else { return }
        playback.formUnion(refs)
        for ref in refs { request(ref, from: .playback) }
    }

    /// Если карта уже была, склейка HLS нужна только для воспроизведения.
    /// Делит тот же бюджет, а при экономии энергии не запускается.
    func beginPrefetch(_ ref: String) -> Bool {
        guard prefetch == nil, running.count < limit, waiting.isEmpty, !deps.limited(),
              running[ref] == nil else { return false }
        prefetch = ref
        return true
    }

    func endPrefetch() {
        prefetch = nil
        pump()
    }

    /// Поднять в память всё, что уже есть в хранилище (сет: план без ожидания каждого трека).
    func warm(_ refs: [String], done: (@MainActor () -> Void)? = nil) {
        let missing = refs.filter { ready[$0] == nil }
        guard !missing.isEmpty else {
            done?()
            return
        }
        let gen = generation
        deps.load(missing, BlendAnalysisWork()) { [weak self] rows in
            guard let self, gen == self.generation else { return }
            var changed = false
            for ref in missing where self.ready[ref] == nil {
                guard let a = rows[ref], a.usable(for: ref) else { continue }
                self.ready[ref] = a
                changed = true
            }
            if changed { self.onChange() }
            done?()
        }
    }

    /// Сеть вернулась или файл появился — упавшие треки можно пробовать снова.
    func forgetFailures() {
        guard !failed.isEmpty else { return }
        failed = [:]
        onChange()
    }

    /// Закрытие сета не отзывает запрос плеера и наоборот.
    func cancel(_ refs: Set<String>, from owner: BlendAnalysisOwner) {
        var cancelled: [@MainActor (BlendAnalysis?) -> Void] = []
        for job in waiting + running.values where refs.contains(job.ref) && job.owners.remove(owner) != nil {
            cancelled.append(contentsOf: job.waiters.filter { $0.owner == owner }.map(\.done))
            job.waiters.removeAll { $0.owner == owner }
            if job.owners.isEmpty { job.work.cancel() }
        }
        waiting.removeAll { $0.work.cancelled }
        cancelled.forEach { $0(nil) }
    }

    /// Хранилище очищено. Отозванная задача больше не примет подписчиков той же записи.
    func reset() {
        generation += 1
        ready = [:]
        failed = [:]
        playback = []
        for job in running.values { job.work.cancel() }
        let dropped = waiting
        waiting = []
        for job in dropped { job.waiters.forEach { $0.done(nil) } }
        onChange()
    }

    private func pump() {
        guard !waiting.isEmpty, running.count < limit else { return }
        let capacity = (deps.limited() ? 1 : limit) - (prefetch == nil ? 0 : 1)
        while running.count < capacity, !waiting.isEmpty {
            // A → B → A. Новый A не наследует старый результат, но ждёт закрытия его файла.
            guard let at = waiting.firstIndex(where: { $0.urgent && running[$0.ref] == nil && $0.ref != prefetch }) ??
                           waiting.firstIndex(where: { running[$0.ref] == nil && $0.ref != prefetch }) else { return }
            let job = waiting.remove(at: at)
            running[job.ref] = job
            run(job)
        }
    }

    private func run(_ job: Job) {
        let gen = generation
        deps.load([job.ref], job.work) { [weak self] rows in
            guard let self, self.running[job.ref] === job else { return }
            guard gen == self.generation, !job.work.cancelled else {
                self.finish(job, gen: gen, .failure(CancellationError()))
                return
            }
            if let stored = rows[job.ref], stored.usable(for: job.ref) {
                if stored.version == blendAnalysisVersion {
                    self.finish(job, gen: gen, .success(stored))
                    return
                }
                if self.ready[job.ref] == nil {
                    self.ready[job.ref] = stored
                    self.onChange()
                }
            }
            if let fresh = self.ready[job.ref], fresh.version == blendAnalysisVersion {
                self.finish(job, gen: gen, .success(fresh))
                return
            }
            guard !job.work.cancelled else {
                self.finish(job, gen: gen, .failure(CancellationError()))
                return
            }
            self.deps.compute(job.ref, job.work) { [weak self] result in
                guard let self, self.running[job.ref] === job else { return }
                if case let .success(a) = result, gen == self.generation, !job.work.cancelled {
                    guard a.version == blendAnalysisVersion, a.usable(for: job.ref) else {
                        self.finish(job, gen: gen, .failure(InvalidAnalysis.incomplete))
                        return
                    }
                    self.deps.save(a, job.work) { [weak self] in
                        guard let self, self.running[job.ref] === job else { return }
                        if gen == self.generation, !job.work.cancelled { self.computed += 1 }
                        self.finish(job, gen: gen, result)
                    }
                    return
                }
                self.finish(job, gen: gen, result)
            }
        }
    }

    private func finish(_ job: Job, gen: Int, _ result: Result<BlendAnalysis, Error>) {
        running[job.ref] = nil
        job.work.task = nil
        let current = gen == generation && !job.work.cancelled
        var out: BlendAnalysis?
        switch result {
        case let .success(a) where current:
            ready[job.ref] = a
            out = a
        case let .failure(error) where current:
            failed[job.ref] = String(describing: error)
            out = ready[job.ref]
        default:
            break
        }
        job.waiters.forEach { $0.done(out) }
        onChange()
        pump()
    }
}
