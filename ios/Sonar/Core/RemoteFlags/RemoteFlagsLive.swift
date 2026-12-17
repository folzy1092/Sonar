import Foundation
import Observation

// Дистанционное отключение функций: расписание, сеть и наблюдаемое состояние (логика и файл — `RemoteFlags.swift`).
// Запросы — при запуске и не чаще раза в 30 минут; в офлайн-режиме и без ключей решений не уходит ни одного. `GET /config` идёт через общий
// `APIClient` (`Net.configuration`, офлайн-сторож) без сессии: флаги общие для всех, вход не нужен.
// Нет ключей в сборке, нет поля `feature_flags` в ответе или сбой сети — ничего не выключено (или остаётся прежний
// проверенный документ до его срока).
//
// Изоляция: класс на `@MainActor`, всё состояние только на нём. Сеть — `Sendable`-замыкание `fetch`, наружу уходит
// только строка токена; проверка токена — `nonisolated` (`RemoteFlagsRules.parse`). Экраны читают `isOff` — он
// наблюдаемый и пересчитывается, когда наступает `until` или `expires_at` документа.
@MainActor
@Observable
final class RemoteFlags {
    static let shared = RemoteFlags()

    /// Функции, которые клиент умеет выключать. Остальные имена в документе валидны, но пропускаются.
    nonisolated static let known = [RemoteFlags.blend]
    /// «Сведение треков».
    nonisolated static let blend = "blend"
    /// Не чаще одного запроса за это время (кроме первого после запуска).
    nonisolated static let refreshEveryMs = 30 * 60_000
    /// Когда простаиваем (офлайн, ждём срок), будим цикл не чаще раза в минуту.
    nonisolated static let minWaitMs = 60_000
    /// Таймеры не больше суток: часы могут уйти, ждём кусками.
    nonisolated static let maxWaitMs = 24 * 60 * 60_000
    nonisolated static let maxConfigBytes = 256 * 1024

    /// Проверенный документ, который сейчас действует (если ключи есть и файл цел).
    private(set) var document: RemoteFlagsDocument?
    /// Тик часов: подписывает `isOff` на пересчёт, когда подходит срок.
    private var tick = 0

    @ObservationIgnored private var ledger = RemoteFlagsLedger()
    @ObservationIgnored private let file: RemoteFlagsFile
    @ObservationIgnored private let verifier: @MainActor () -> SignedUpdateVerifier?
    @ObservationIgnored private let offline: @MainActor () -> Bool
    @ObservationIgnored private let now: @MainActor () -> Int
    @ObservationIgnored private let fetch: @Sendable () async throws -> String?
    @ObservationIgnored private var lastAttempt: Int?
    @ObservationIgnored private var inFlight = false
    @ObservationIgnored private var started = false
    @ObservationIgnored private var loop: Task<Void, Never>?
    @ObservationIgnored private var timer: Task<Void, Never>?

    init(directory: URL? = nil,
         verifier: @escaping @MainActor () -> SignedUpdateVerifier? = RemoteFlags.bundleVerifier,
         offline: @escaping @MainActor () -> Bool = { OfflineMode.shared.isOn },
         now: @escaping @MainActor () -> Int = { SignedUpdateVerifier.nowMS() },
         fetch: @escaping @Sendable () async throws -> String? = RemoteFlags.defaultFetch) {
        file = RemoteFlagsFile(directory: directory ?? RemoteFlagsFile.defaultDirectory)
        self.verifier = verifier
        self.offline = offline
        self.now = now
        self.fetch = fetch
    }

    // MARK: - Ответ для экранов и плеера

    /// Функция `name` сейчас выключена дистанционно. Наблюдаемо: пересчитывается, когда наступает срок.
    func isOff(_ name: String, now nowMS: Int? = nil) -> Bool {
        _ = tick
        guard Self.known.contains(name), let document else { return false }
        return document.isOff(name, platform: RemoteFlagsRules.platform, nowMS: nowMS ?? now())
    }

    // MARK: - Запуск

    /// Один вызов в `SonarApp.init`: сохранённый документ (без сети), запрос и слежение за офлайн-режимом и сроками.
    /// Повторный вызов ничего не делает.
    func start() {
        guard !started else { return }
        started = true
        load()
        watchOffline()
        loop = Task { [weak self] in
            await self?.refresh()
            while !Task.isCancelled {
                guard let wait = self?.untilNextRefreshMs() else { return }
                try? await Task.sleep(for: .milliseconds(wait))
                await self?.refresh()
            }
        }
    }

    func stop() {
        started = false
        loop?.cancel()
        timer?.cancel()
        loop = nil
        timer = nil
    }

    /// Сохранённый документ из файла: подпись и формат перепроверяются, порча или нет ключей — документа нет.
    func load() {
        guard let verifier = verifier() else {
            document = nil
            arm()
            return
        }
        document = ledger.current(file: file, verifier: verifier)
        arm()
    }

    /// Вышли из офлайна: если пора — спросить сервер.
    func notifyOnline() async {
        if started { await refresh() }
    }

    /// Запрос не чаще раза в 30 минут, не параллельно и никогда в офлайне. Сбой оставляет состояние прежним.
    func refresh() async {
        guard !offline(), !inFlight else { return }
        let time = now()
        if let lastAttempt, time >= lastAttempt, time - lastAttempt < Self.refreshEveryMs { return }
        lastAttempt = time
        // нет ключей решений — флаги не действуют никогда, `GET /config` ради них не нужен
        guard verifier() != nil else { return }
        inFlight = true
        defer { inFlight = false }
        let token: String?
        do {
            token = try await fetch()
        } catch {
            CrashLog.warn("флаги функций: не обновились (\(error))")
            return
        }
        // пока шёл запрос, включили офлайн-режим: ответ не применяем
        guard !offline(), let token else { return }
        apply(token)
    }

    /// Принять токен по правилу ревизий. Отклонённый документ состояние не меняет; младшая ревизия — действует прежний.
    func apply(_ token: String) {
        guard let verifier = verifier() else { return }
        do {
            document = try ledger.accept(token, file: file, verifier: verifier) {
                CrashLog.warn("флаги функций: документ не сохранён (\($0))")
            }
        } catch RemoteFlagsError.stale {
            document = ledger.current(file: file, verifier: verifier)
        } catch {
            CrashLog.warn("флаги функций: документ отклонён (\(error))")
        }
        arm()
    }

    // MARK: - Расписание

    /// Через сколько мс пора спрашивать снова; не меньше `minWaitMs` (офлайн или сбой не крутят цикл).
    func untilNextRefreshMs() -> Int {
        guard let lastAttempt else { return Self.minWaitMs }
        return min(max(Self.refreshEveryMs - (now() - lastAttempt), Self.minWaitMs), Self.refreshEveryMs)
    }

    /// Один таймер на ближайший срок: сработал — экраны пересчитываются и ставится следующий.
    private func arm() {
        timer?.cancel()
        timer = nil
        tick += 1
        let time = now()
        guard let document, let at = document.nextChange(known: Self.known, platform: RemoteFlagsRules.platform, after: time) else { return }
        let wait = min(max(at - time, 1), Self.maxWaitMs)
        timer = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(wait))
            guard !Task.isCancelled else { return }
            self?.arm()
        }
    }

    private func watchOffline() {
        withObservationTracking {
            _ = offline()
        } onChange: { [weak self] in
            Task { @MainActor in
                guard let self, self.started else { return }
                await self.notifyOnline()
                self.watchOffline()
            }
        }
    }

    // MARK: - Сборка и сеть

    /// Ключи решений — из Info.plist (`SonarUpdateDecisionPublicKeys`), как у обновлений. Нет ключей или набор битый —
    /// `nil`: флаги не действуют.
    static let bundleVerifier: @MainActor () -> SignedUpdateVerifier? = {
        do {
            return try SignedUpdateVerifier.configuration()
        } catch {
            CrashLog.warn("флаги функций: ключи не разобраны (\(error))")
            return nil
        }
    }

    /// `GET /config` → поле `feature_flags`. Нет поля — `nil` (ничего не меняется). Ответ крупнее лимита или не JSON — ошибка.
    static let defaultFetch: @Sendable () async throws -> String? = {
        let api = try await MainActor.run { try AccountStore.shared.api() }
        let client = APIClient(base: api.client.base, fetch: api.client.fetch)
        let data = try await client.data("GET", "config")
        return try token(inConfig: data)
    }

    nonisolated static func token(inConfig data: Data) throws -> String? {
        guard data.count <= maxConfigBytes,
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw APIError(status: 200, code: "bad_response", message: "Сервер ответил непонятно")
        }
        return object["feature_flags"] as? String
    }
}
