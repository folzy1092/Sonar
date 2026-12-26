import Foundation

/// Последовательная запись снимков очереди (docs/RELIABILITY_7.md п.7). Запросы схлопываются: пока запись идёт, новые
/// не копятся, а снимок собирается заново в момент записи (самое свежее состояние). Тело кодируется и пишется на
/// фоновой задаче; главный актор не ждёт диск. Смена аккаунта (`stop`) отбрасывает ожидающее, а запись, которая уже
/// ушла, после ответа стирает снимок старого аккаунта — иначе она воскресила бы его после выхода.
/// Зеркало Windows: `SnapshotWriter` в `windows/src/player/snapshot.ts`.
@MainActor
final class SnapshotWriter {
    struct Deps {
        typealias Save = @Sendable (PlaybackSnapshotStore, String, Int64, String) async throws -> Bool
        var store: PlaybackSnapshotStore
        /// Аккаунт, которому сейчас принадлежит очередь в памяти.
        var account: @MainActor () -> String
        /// Что писать сейчас; nil — писать нечего (очередь пуста).
        var build: @MainActor () -> PlaybackSnapshot?
        var now: @MainActor () -> Date = { Date() }
        var warn: @MainActor (String) -> Void = { CrashLog.warn($0) }
        var save: Save = { store, account, seq, body in
            try store.save(account: account, seq: seq, body: body)
        }
    }

    private enum Outcome: Sendable {
        case saved, late, failed, tooLarge, skipped
    }

    /// Что стереть при смене аккаунта.
    enum Erase: Sendable, Equatable {
        case all
        case account(String)
    }

    private let deps: Deps
    private var inFlight: Task<Void, Never>?
    private var switching: Task<Void, Never>?
    private var writing = false
    private var dirty = false
    private var blocked = true
    private var epoch = 0
    private var seq: Int64 = 0
    private var failing = false
    /// Хранилище отвечало «запоздалая запись» — без шума в журнале.
    private(set) var lateRejected = false

    init(_ deps: Deps) {
        self.deps = deps
    }

    /// Номер записи: растёт всегда, даже если часы откатились, — хранилище отбрасывает запоздалые записи по нему.
    nonisolated static func nextSeq(last: Int64, now: Date) -> Int64 {
        max(last + 1, Int64(now.timeIntervalSince1970 * 1000))
    }

    /// Разрешить запись: `lastSeq` — `curSeq` из `load` этого аккаунта.
    func start(lastSeq: Int64?) {
        failing = false
        lateRejected = false
        seq = lastSeq ?? 0
        blocked = false
    }

    /// Первое чтение делит очередь со сменой аккаунта. Замыкание возвращает true, если до
    /// конца чтения уже начали слушать и вместо старого снимка нужно записать текущую очередь.
    func restore(mode: RestoreMode, apply: @escaping @MainActor (PlaybackSnapshot?) -> Bool) {
        guard switching == nil, blocked else { return }
        let generation = epoch
        let account = deps.account()
        let store = deps.store
        switching = Task { [weak self] in
            let read = await Task.detached(priority: .userInitiated) {
                store.startup(account: account, mode: mode)
            }.value
            // При быстром выходе и повторном входе имя совпадёт, сессия — уже другая.
            guard let self, self.epoch == generation, self.deps.account() == account else { return }
            let startedEarly = apply(read.snapshot)
            self.start(lastSeq: read.lastSeq)
            if startedEarly { self.schedule() }
            if read.loaded {
                await Task.detached(priority: .utility) { store.restored(account: account) }.value
            }
        }
    }

    /// Попросить записать снимок (смена трека, правка очереди, перемотка, таймер, уход в фон).
    func schedule() {
        guard !blocked else { return }
        if writing {
            dirty = true
            return
        }
        begin()
    }

    /// Аккаунт сменился или вышел: ожидающее отброшено, уже идущая запись после ответа сотрёт свой аккаунт.
    /// Запись закрыта до следующего `start`.
    func stop() {
        epoch += 1
        blocked = true
        dirty = false
    }

    /// Смена аккаунта (`PlaybackEngine`): сначала `stop()` (поколение выросло — запоздалые записи отсечены), потом стирание
    /// и чтение номера нового аккаунта — на фоне, главный не ждёт замка хранилища; затем `start` и запись текущей очереди.
    /// Номер берётся из хранилища: при часах, ушедших назад, новые записи иначе отвергались бы как запоздалые.
    /// Следующая смена до конца этой её отменяет (стирание всё равно доходит — оно про прежний аккаунт).
    func switchAccount(erase: Erase?) {
        stop()
        let generation = epoch
        let account = deps.account()
        let store = deps.store
        // При A → B → A удаление первого A не должно догнать запись нового A.
        // Заодно ждём идущую запись вместе с очисткой, которую она выполняет после stop.
        let previous = switching
        let write = inFlight
        switching = Task { [weak self] in
            await previous?.value
            await write?.value
            let last = await Task.detached(priority: .utility) { () -> Int64? in
                switch erase {
                case .all: store.clearAll()
                case .account(let old): store.clear(account: old)
                case nil: break
                }
                return store.curSeq(account: account)
            }.value
            guard let self, self.epoch == generation, self.deps.account() == account else { return }
            self.start(lastSeq: last)
            self.schedule()
        }
    }

    /// Дождаться записей, поставленных в очередь (тесты, выгрузка).
    func idle() async {
        while true {
            let generation = epoch
            await switching?.value
            while writing, let task = inFlight { await task.value }
            if generation == epoch { return }
        }
    }

    private func begin() {
        let account = deps.account()
        guard let snapshot = deps.build() else { return }
        let now = deps.now()
        let number = Self.nextSeq(last: seq, now: now)
        seq = number
        writing = true
        let epoch = epoch
        let store = deps.store
        let save = deps.save
        inFlight = Task { [weak self] in
            guard self?.epoch == epoch else {
                self?.finish()
                return
            }
            let outcome = await Task.detached(priority: .utility) { () -> Outcome in
                do {
                    guard let body = try SnapshotCodec.encodeFitting(snapshot, account: account, seq: number, savedAt: now)
                    else { return .skipped }
                    return try await save(store, account, number, body) ? .saved : .late
                } catch SnapshotCodec.EncodingError.tooLarge {
                    return .tooLarge
                } catch {
                    return .failed
                }
            }.value
            guard let self else { return }
            // Стираем только ту запись, что ушла до выхода. Даже пока ждали замок,
            // в этом аккаунте мог появиться более свежий снимок.
            if self.record(outcome, epoch: epoch) {
                await Task.detached(priority: .utility) { store.clear(account: account, ifSeq: number) }.value
            }
            self.finish()
        }
    }

    /// Ошибки прошлой сессии не относятся к новой. До повторного входа стираем
    /// только успешно записанный старый снимок. Очистку при смене выполняет switchAccount.
    private func record(_ outcome: Outcome, epoch: Int) -> Bool {
        guard epoch == self.epoch else { return blocked && outcome == .saved }
        switch outcome {
        case .saved: failing = false
        case .late: lateRejected = true
        case .skipped: break
        case .failed, .tooLarge:
            if !failing {
                deps.warn(outcome == .tooLarge ? "снимок очереди не помещается в лимит даже с одним треком" : "снимок очереди не записан")
            }
            failing = true
        }
        return false
    }

    private func finish() {
        writing = false
        if dirty, !blocked {
            dirty = false
            begin()
        }
    }
}
