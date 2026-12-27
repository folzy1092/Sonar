import Foundation

/// Буфер одного запущенного подбора. Не открывает аудио, не меняет очередь и не пишет настройки.
@MainActor
final class FixedTempoRefill {
    typealias IsCurrent = @MainActor @Sendable () -> Bool
    typealias NextPortion = @MainActor @Sendable (IsCurrent) async throws -> [Track]
    typealias Eligible = @MainActor @Sendable (Track) -> Bool
    typealias Prepare = @MainActor @Sendable (Track) async -> Bool

    typealias Cached = @MainActor @Sendable (String) -> BlendAnalysis?
    typealias Analyze = @MainActor @Sendable (Track) async -> BlendAnalysis?

    private let selection: FixedTempoSelection?
    private let cached: Cached
    private let analyze: Analyze
    private var tail: FixedTempoSelection?
    private var profiles: [String: FixedTempoSelection] = [:]
    private var initialReply: CheckedContinuation<Bool, Never>?
    private var partialDeadline: Task<Void, Never>?
    private let nextPortion: NextPortion
    private let clock: @MainActor @Sendable () -> TimeInterval
    private let waitBudget: @MainActor @Sendable () async throws -> Void
    private var candidates: [Track]
    private var checked = Set<String>()
    private var ready: [Track] = []
    private var owner: IsCurrent?
    private var retryAt: TimeInterval = 0
    private var generation: UUID?
    private var cancelled = false
    private var work: Task<Void, Never>?
    private(set) var deadline: Task<Void, Never>?
    private(set) var isSearching = false

    init(
        firstRemaining: [Track],
        selection: FixedTempoSelection? = nil,
        cached: @escaping Cached = { _ in nil },
        analyze: @escaping Analyze = { _ in nil },
        clock: @escaping @MainActor @Sendable () -> TimeInterval = { ProcessInfo.processInfo.systemUptime },
        waitBudget: @escaping @MainActor @Sendable () async throws -> Void = { try await Task.sleep(for: .seconds(25)) },
        nextPortion: @escaping NextPortion
    ) {
        self.selection = selection
        self.cached = cached
        self.analyze = analyze
        self.candidates = firstRemaining
        self.clock = clock
        self.waitBudget = waitBudget
        self.nextPortion = nextPortion
    }

    private func missing(_ left: Int) -> Int { min(3, max(0, 3 - left)) }

    /// В отличие от фоновой порции, старту достаточно одного готового кандидата.
    /// Отмена или таймер разблокируют меню даже при неотменяемом ответе каталога.
    func initial(stillCurrent: @escaping IsCurrent, eligible: @escaping Eligible, prepare: @escaping Prepare) async -> [Track]? {
        guard !Task.isCancelled, stillCurrent(), !cancelled, work == nil, initialReply == nil else { return nil }
        guard !candidates.isEmpty else { return [] }
        let finished = await withTaskCancellationHandler {
            await withCheckedContinuation { reply in
                initialReply = reply
                if startSearch(left: 1, stillCurrent: stillCurrent, eligible: eligible, prepare: prepare) == nil {
                    finishInitial(false)
                }
            }
        } onCancel: {
            Task { @MainActor [weak self] in self?.cancel() }
        }
        guard finished, !Task.isCancelled, stillCurrent(), !cancelled else { cancel(); return nil }
        return takeReady(left: 1, eligible: eligible)
    }

    private func finishInitial(_ success: Bool) {
        partialDeadline?.cancel()
        partialDeadline = nil
        let reply = initialReply
        initialReply = nil
        reply?.resume(returning: success)
    }

    /// Один сетевой запрос порции, до 12 проверок на старте и 8 в фоне. Поздний ответ по истёкшему таймеру не попадает в буфер.
    @discardableResult
    func startSearch(left: Int, stillCurrent: @escaping IsCurrent, eligible: @escaping Eligible,
                     prepare: @escaping Prepare) -> Task<Void, Never>? {
        let slots = missing(left)
        guard !cancelled, slots > 0, ready.isEmpty, work == nil, clock() >= retryAt, stillCurrent() else { return nil }
        let id = UUID()
        owner = stillCurrent
        generation = id
        isSearching = true
        let current: IsCurrent = { [weak self] in
            guard let self else { return false }
            return self.generation == id && self.isSearching && !Task.isCancelled && stillCurrent()
        }
        let task = Task { @MainActor [weak self] in
            guard let self else { return }
            defer { self.complete(id) }
            guard current() else { return }
            if self.candidates.isEmpty {
                guard let list = try? await self.nextPortion(current), current() else { return }
                self.candidates = list
            }
            if let selection = self.selection {
                await self.select(selection, slots: slots, id: id, current: current, eligible: eligible, prepare: prepare)
                return
            }
            for _ in 0 ..< 8 {
                guard current(), self.ready.count < slots, !self.candidates.isEmpty else { return }
                let candidate = self.candidates.removeFirst()
                guard self.checked.insert(candidate.ref).inserted, eligible(candidate) else { continue }
                if await prepare(candidate), current() { self.ready.append(candidate) }
            }
        }
        work = task
        let wait = waitBudget
        deadline = Task { @MainActor [weak self] in
            do { try await wait() } catch { return }
            guard !Task.isCancelled else { return }
            self?.expire(id)
        }
        return task
    }

    /// Анализ из кеша важнее позиции в рекомендациях. Холодные запросы идут по одному,
    /// при готовом результате новый анализ откладывается до фонового пополнения.
    private func select(_ seed: FixedTempoSelection, slots: Int, id: UUID, current: IsCurrent,
                        eligible: Eligible, prepare: Prepare) async {
        var unique: Set<String> = [seed.seedRef]
        let pool = candidates.filter { $0.available && !checked.contains($0.ref) && eligible($0) && unique.insert($0.ref).inserted }
        var budget = initialReply == nil ? 8 : 12
        var inspected = Set<String>()
        var matches: [(track: Track, profile: FixedTempoSelection, index: Int)] = []
        var cold: [Track] = []
        for (index, track) in pool.enumerated() {
            guard budget > 0, let hit = cached(track.ref) else {
                cold.append(track)
                continue
            }
            budget -= 1
            inspected.insert(track.ref)
            if let profile = FixedTempoSelection(seed: hit, expectedRef: track.ref) {
                matches.append((track, profile, index))
            }
        }
        var previous = tail
        while current(), ready.count < slots {
            if matches.isEmpty {
                guard ready.isEmpty, budget > 0, !cold.isEmpty else { break }
                let track = cold.removeFirst()
                budget -= 1
                guard eligible(track) else { continue }
                let probe = await analyze(track)
                guard current() else { return }
                inspected.insert(track.ref)
                guard let probe, let profile = FixedTempoSelection(seed: probe, expectedRef: track.ref) else { continue }
                matches.append((track, profile, 0))
            }
            let scores = matches.indices.compactMap { i -> (Int, Double)? in
                let value = matches[i]
                return seed.score(value.profile, after: previous, index: value.index).map { (i, $0) }
            }
            guard let best = scores.min(by: { $0.1 < $1.1 }) else {
                matches.removeAll()
                continue
            }
            let value = matches.remove(at: best.0)
            guard eligible(value.track), await prepare(value.track), current(), eligible(value.track) else { continue }
            ready.append(value.track)
            profiles[value.track.ref] = value.profile
            previous = value.profile
            if initialReply != nil, ready.count == 1 {
                partialDeadline = Task { @MainActor [weak self] in
                    do { try await Task.sleep(for: .milliseconds(350)) } catch { return }
                    self?.expire(id)
                }
            }
        }
        // У подходящих, но не проверенных на доступность треков остаётся шанс в следующей порции.
        guard current() else { return }
        for value in matches { inspected.remove(value.track.ref) }
        checked.formUnion(inspected)
        candidates = pool.filter { !checked.contains($0.ref) }
    }

    /// Не ждём медленного ответа, чтобы отдать уже готовые результаты, но не запускаем второй запрос к тому же MyWave,
    /// пока старый не возвратился. Фоновый анализ может завершать общую работу для другой части приложения.
    private func expire(_ id: UUID) {
        guard generation == id else { return }
        isSearching = false
        work?.cancel()
        finishInitial(!ready.isEmpty)
    }

    private func complete(_ id: UUID) {
        guard generation == id else { return }
        if ready.isEmpty {
            if isSearching, owner?() == true { retryAt = clock() + 20 }
            owner = nil
        }
        isSearching = false
        generation = nil
        work = nil
        deadline?.cancel()
        deadline = nil
        finishInitial(true)
    }

    func takeReady(left: Int, eligible: (Track) -> Bool) -> [Track] {
        guard !isSearching else { return [] }
        defer { if ready.isEmpty { owner = nil } }
        guard owner?() == true else {
            ready.removeAll()
            profiles.removeAll()
            return []
        }
        var result: [Track] = []
        while result.count < missing(left), !ready.isEmpty {
            let track = ready.removeFirst()
            let profile = profiles.removeValue(forKey: track.ref)
            guard eligible(track) else { continue }
            if let selection {
                guard let profile, selection.score(profile, after: tail, index: 0) != nil else { continue }
                checked.insert(track.ref)
                tail = profile
            }
            result.append(track)
        }
        return result
    }

    /// Завершение сессии, смена очереди или вход в комнату: этот экземпляр больше не получит право на вставку.
    func cancel() {
        cancelled = true
        owner = nil
        generation = nil
        isSearching = false
        work?.cancel()
        work = nil
        deadline?.cancel()
        deadline = nil
        ready.removeAll()
        profiles.removeAll()
        finishInitial(false)
    }
}
