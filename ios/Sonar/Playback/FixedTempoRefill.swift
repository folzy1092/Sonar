import Foundation

/// Буфер одного запущенного подбора. Не открывает аудио, не меняет очередь и не пишет настройки.
@MainActor
final class FixedTempoRefill {
    typealias IsCurrent = @MainActor @Sendable () -> Bool
    typealias NextPortion = @MainActor @Sendable (IsCurrent) async throws -> [Track]
    typealias Eligible = @MainActor @Sendable (Track) -> Bool
    typealias Prepare = @MainActor @Sendable (Track) async -> Bool

    private let nextPortion: NextPortion
    private let clock: @MainActor @Sendable () -> TimeInterval
    private let waitBudget: @MainActor @Sendable () async throws -> Void
    private var candidates: [Track]
    private var checked = Set<String>()
    private var ready: [Track] = []
    private var retryAt: TimeInterval = 0
    private var generation: UUID?
    private var cancelled = false
    private var work: Task<Void, Never>?
    private(set) var deadline: Task<Void, Never>?
    private(set) var isSearching = false

    init(
        firstRemaining: [Track],
        clock: @escaping @MainActor @Sendable () -> TimeInterval = { ProcessInfo.processInfo.systemUptime },
        waitBudget: @escaping @MainActor @Sendable () async throws -> Void = { try await Task.sleep(for: .seconds(25)) },
        nextPortion: @escaping NextPortion
    ) {
        self.candidates = firstRemaining
        self.clock = clock
        self.waitBudget = waitBudget
        self.nextPortion = nextPortion
    }

    private func missing(_ left: Int) -> Int { min(3, max(0, 3 - left)) }

    /// Один сетевой запрос порции, не более восьми проверок. Поздний ответ по истёкшему таймеру не попадает в буфер.
    @discardableResult
    func startSearch(left: Int, stillCurrent: @escaping IsCurrent, eligible: @escaping Eligible,
                     prepare: @escaping Prepare) -> Task<Void, Never>? {
        let slots = missing(left)
        guard !cancelled, slots > 0, ready.isEmpty, work == nil, clock() >= retryAt, stillCurrent() else { return nil }
        let id = UUID()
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

    /// Не ждём медленного ответа, чтобы отдать уже готовые результаты, но не запускаем второй запрос к тому же MyWave,
    /// пока старый не возвратился. Фоновый анализ может завершать общую работу для другой части приложения.
    private func expire(_ id: UUID) {
        guard generation == id else { return }
        isSearching = false
        work?.cancel()
    }

    private func complete(_ id: UUID) {
        guard generation == id else { return }
        if ready.isEmpty { retryAt = clock() + 20 }
        isSearching = false
        generation = nil
        work = nil
        deadline?.cancel()
        deadline = nil
    }

    func takeReady(left: Int, eligible: (Track) -> Bool) -> [Track] {
        guard !isSearching else { return [] }
        ready.removeAll { !eligible($0) }
        let count = min(missing(left), ready.count)
        let result = Array(ready.prefix(count))
        ready.removeFirst(count)
        return result
    }

    /// Завершение сессии, смена очереди или вход в комнату: этот экземпляр больше не получит право на вставку.
    func cancel() {
        cancelled = true
        generation = nil
        isSearching = false
        work?.cancel()
        work = nil
        deadline?.cancel()
        deadline = nil
        ready.removeAll()
    }
}
