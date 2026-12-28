import Foundation
import os

/// Флаг офлайн-режима (`general.offline`, `docs/OFFLINE.md` §4) — для кода вне главного актора: сторож сети
/// (`OfflineGuard`) зовётся с потоков `URLSession`. Пишет его только `OfflineMode`.
enum OfflineFlag {
    static let key = "general.offline"

    private struct State {
        var isOn = false
        var blocked = 0
        var revision: UInt64 = 0
        var jobs = [UUID: @Sendable () -> Void]()
    }

    private static let state = OSAllocatedUnfairLock(initialState: State())

    static var isOn: Bool { state.withLock { $0.isOn } }

    /// Сколько запросов сторож не пустил в сеть с последнего включения (Система → Общее → Сеть).
    static var blocked: Int { state.withLock { $0.blocked } }

    /// Смена режима делает предыдущие сетевые запросы устаревшими даже при быстром возврате в сеть.
    static var revision: UInt64 { state.withLock { $0.revision } }

    static func set(_ on: Bool) {
        let cancel = state.withLock { value -> [@Sendable () -> Void] in
            if !on { value.blocked = 0 }
            guard value.isOn != on else { return [] }
            value.isOn = on
            value.revision &+= 1
            let jobs = Array(value.jobs.values)
            value.jobs.removeAll()
            return jobs
        }
        // Отмена транспорта может синхронно обратиться к флагу.
        for stop in cancel { stop() }
    }

    static func check(_ revision: UInt64) throws {
        try Task.checkCancellation()
        guard state.withLock({ !$0.isOn && $0.revision == revision }) else { throw CancellationError() }
    }

    /// Отмена адресная: старый запрос не может отменить новый после возврата в сеть.
    static func online<Value: Sendable>(at revision: UInt64, _ operation: @escaping @Sendable () async throws -> Value) async throws -> Value {
        try check(revision)
        let id = UUID()
        let work = Task {
            try check(revision)
            return try await operation()
        }
        let accepted = state.withLock { value in
            guard !value.isOn, value.revision == revision else { return false }
            value.jobs[id] = { work.cancel() }
            return true
        }
        // Если режим изменился до регистрации, всё равно дождаться очистки временных файлов.
        if !accepted { work.cancel() }
        defer { state.withLock { $0.jobs[id] = nil } }
        return try await withTaskCancellationHandler {
            let result = await work.result
            try check(revision)
            return try result.get()
        } onCancel: { work.cancel() }
    }

    /// Чтение ссылки в плеере не владеет файлами. Если провайдер не реагирует на отмену,
    /// возвращаем управление сразу, чтобы открыть уже скачанную запись. Для операций с
    /// временными файлами остаётся online(at:), который дожидается их очистки.
    static func resolve<Value: Sendable>(at revision: UInt64, _ operation: @escaping @Sendable () async throws -> Value) async throws -> Value {
        try await online(at: revision) {
            let (responses, sender) = AsyncStream<Result<Value, Error>>.makeStream()
            let request = Task {
                defer { sender.finish() }
                do {
                    try check(revision)
                    sender.yield(.success(try await operation()))
                } catch {
                    sender.yield(.failure(error))
                }
            }
            defer { request.cancel() }
            // При отмене next() завершается независимо от старого запроса.
            var replies = responses.makeAsyncIterator()
            guard let reply = await replies.next() else { throw CancellationError() }
            try check(revision)
            return try reply.get()
        }
    }

    static func noteBlocked() {
        state.withLock { $0.blocked += 1 }
    }

    /// Прочитать флаг прямо из сохранённых настроек (`SettingsStore`, ключ `sonar.settings`) — до всего
    /// остального при запуске (§4.1). Настроек нет (первый запуск) — выключен; сохранены, но не читаются —
    /// включён: лучше не пустить в сеть, чем пустить в роуминге.
    static func read(from storage: UserDefaults, storageKey: String = "sonar.settings") -> Bool {
        guard let data = storage.data(forKey: storageKey) else { return false }
        guard let saved = try? JSONDecoder().decode([String: SettingValue].self, from: data) else { return true }
        if case let .bool(on)? = saved[key] { return on }
        return false
    }
}
