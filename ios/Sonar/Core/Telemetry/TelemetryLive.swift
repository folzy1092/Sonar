import Foundation
import Observation

// Суточная сводка Sonar Mix и сведения (RELEASE_1.0 §Д): копит исходы треков Mix и переходы по локальным дням,
// раз в сутки шлёт завершённые дни на сервер. Логика (накопитель, тело, выбор дней) — `DailySummary.swift`.
// Менять в обоих местах: ПК — windows/src/lib/telemetry.svelte.ts.
//
// Правила: настройка `privacy.improve_mix` выключена — ничего не копим и не шлём, накопленное стираем сразу (один раз на
// переход «вкл → выкл»); не вошли в аккаунт Sonar — не копим и не шлём; офлайн-режим — копим, но не шлём. Проверка
// отправки — через полминуты после каждого перехода «слать можно» (запуск, вход, выход из офлайна, включили настройку)
// и раз в час; смена других настроек таймер не перезапускает.
// Накопитель — JSON в Application Support (`Sonar/telemetry/daily.json`), только это устройство: в синк не уходит
// (не настройка). Хуки зовут из горячего пути плеера: они ничего не бросают и молча выходят, если копить нельзя.
//
// Изоляция: класс на `@MainActor` (хуки зовут `MyWave` / `PlaybackEngine` / `BlendRatings` — все на главном акторе);
// сетевой вызов — `async` через `APIClient`, в `Task` уходят только `Sendable`-значения.
@MainActor
final class TelemetryLive {
    static let shared = TelemetryLive()

    static let saveDelayNs: UInt64 = 3_000_000_000
    static let startDelayNs: UInt64 = 30_000_000_000
    static let hourNs: UInt64 = 3_600_000_000_000

    private let file: URL
    private let enabled: @MainActor () -> Bool
    private let signedIn: @MainActor () -> Bool
    private let offline: @MainActor () -> Bool
    private let now: @MainActor () -> Date
    private let version: String
    private let send: @Sendable (SummaryBody) async throws -> Void
    private let sessionEnded: @MainActor (APIError) -> Void

    /// Накопитель по дням; nil — ещё не читали с диска.
    private(set) var store: DailySummary.Store?
    /// Запись перехода, которую потом дополняет оценка 👍/👎.
    private var pending: (done: BlendDone, day: String, index: Int)?
    private var saveTask: Task<Void, Never>?
    private var loop: Task<Void, Never>?
    /// Проверка отправки через ~30 с после того, как слать стало можно (вошли, вышли из офлайна, включили настройку).
    private(set) var startTask: Task<Void, Never>?
    /// Слать было можно при последней проверке.
    private var wasReady = false
    private var sending = false
    private var collectionEpoch = 0
    private var started = false
    /// Настройка была включена при последней проверке (nil — ещё не проверяли): стираем только при переходе в «выкл».
    private var wasEnabled: Bool?

    init(file: URL? = nil,
         enabled: @escaping @MainActor () -> Bool = { SettingsStore.shared.bool(PrivacyKey.improveMix) },
         signedIn: @escaping @MainActor () -> Bool = { AccountStore.shared.signedIn },
         offline: @escaping @MainActor () -> Bool = { OfflineMode.shared.isOn },
         now: @escaping @MainActor () -> Date = { Date() },
         version: String = DeviceInfo.appVersion,
         send: @escaping @Sendable (SummaryBody) async throws -> Void = TelemetryLive.defaultSend,
         sessionEnded: @escaping @MainActor (APIError) -> Void = { AccountStore.shared.sessionEnded($0) }) {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        self.file = file ?? base.appendingPathComponent("Sonar/telemetry/daily.json")
        self.enabled = enabled
        self.signedIn = signedIn
        self.offline = offline
        self.now = now
        self.version = version
        self.send = send
        self.sessionEnded = sessionEnded
    }

    /// Запрос через общий `APIClient` (`Net.configuration`, офлайн-сторож): сессия и адрес — из `AccountStore`.
    static let defaultSend: @Sendable (SummaryBody) async throws -> Void = { body in
        let api = try await MainActor.run { try AccountStore.shared.api() }
        try await sendSummary(body, client: api.client)
    }

    nonisolated static func sendSummary(_ body: SummaryBody, client: APIClient) async throws {
        if body.hasBlendDiagnostics {
            do {
                try await client.call("POST", "telemetry/daily/blend-diagnostics", body: body)
                return
            } catch let error as APIError where error.status == 404 && error.code == "not_found" {
                // Старый API однозначно не знает этот путь. При таймауте или 5xx он мог уже записать день — не подменяем запрос.
                try await client.call("POST", "telemetry/daily", body: body.withoutBlendDiagnostics())
                return
            }
        }
        try await client.call("POST", "telemetry/daily", body: body)
    }

    /// Копить можно: настройка включена и вошли в аккаунт Sonar.
    var collecting: Bool { !PrivateSession.shared.active && enabled() && signedIn() }

    /// Запуск (`SonarApp`): первая проверка отправки через ~30 с, дальше раз в час; слежение за настройкой;
    /// оценка 👍/👎 дописывается в запись перехода.
    func start() {
        guard !started else { return }
        started = true
        BlendRatings.shared.onRated = { [weak self] done, score in self?.blendRated(done, score: score) }
        watch()
        loop = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: Self.hourNs)
                await self?.flush()
            }
        }
    }

    /// Выключили настройку — накопленное стирается сразу, один раз на переход «вкл → выкл».
    private func watch() {
        withObservationTracking {
            checkEnabled()
            checkReady()
        } onChange: { [weak self] in
            Task { @MainActor in self?.watch() }
        }
    }

    /// Проверка настройки (тесты зовут напрямую): стирает при переходе в «выкл» и при выключенной настройке на старте.
    func checkEnabled() {
        let on = enabled()
        defer { wasEnabled = on }
        if !on && wasEnabled != false { wipe() }
    }

    /// На каждом переходе «слать можно» (вошли, вышли из офлайна, включили настройку) — проверка отправки через ~30 с.
    /// Другие смены настроек таймер не трогают: он перезапускается только при переходе.
    func checkReady() {
        let ready = enabled() && signedIn() && !offline()
        guard ready != wasReady else { return }
        wasReady = ready
        startTask?.cancel()
        startTask = nil
        guard ready else { return }
        startTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: Self.startDelayNs)
            guard !Task.isCancelled else { return }
            await self?.flush()
        }
    }

    private func today() -> String {
        DailySummary.dayKey(now())
    }

    /// Изменить накопитель, если копить можно; иначе молча выйти. Ничего не бросает.
    private func record(_ change: (inout DailySummary.Store) -> Void) {
        guard collecting else { return }
        var current = store ?? DailySummary.parseStore(try? Data(contentsOf: file))
        change(&current)
        store = current
        save()
    }

    // MARK: хуки

    /// Трек выдан в Sonar Mix; `n` < 0 — выдача отменена.
    func mixServed(mode: String, n: Int = 1) {
        guard n != 0 else { return }
        let day = today()
        record { DailySummary.recordServed(&$0, day: day, mode: mode, n: n) }
    }

    /// Исход трека Sonar Mix.
    func mixEnded(_ input: DailySummary.TrackInput) {
        let day = today()
        record { DailySummary.recordTrackEnd(&$0, day: day, input) }
    }

    /// Сведение довело переход (`BlendController.done`).
    func blendDone(_ done: BlendDone) {
        let day = today()
        var index: Int?
        record { index = DailySummary.recordBlend(&$0, day: day, stat: done.stat, fallback: false) }
        pending = index.map { (done: done, day: day, index: $0) }
    }

    /// Сведение не состоялось — обычный кроссфейд.
    func blendFallback(_ stat: TransitionStat) {
        let day = today()
        record { DailySummary.recordBlend(&$0, day: day, stat: stat, fallback: true) }
    }

    /// Оценка 👍/👎 пришла в окне 60 с — дописать в запись перехода.
    func blendRated(_ done: BlendDone, score: Int) {
        guard let p = pending, p.done == done else { return }
        record { DailySummary.rateBlend(&$0, day: p.day, index: p.index, score: score) }
    }

    // MARK: диск

    /// Стереть всё накопленное (настройку выключили) и в памяти, и на диске.
    func wipe() {
        collectionEpoch &+= 1
        store = [:]
        pending = nil
        saveTask?.cancel()
        saveTask = nil
        try? FileManager.default.removeItem(at: file)
    }

    private func save() {
        guard saveTask == nil else { return }
        saveTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: Self.saveDelayNs)
            guard !Task.isCancelled else { return }
            self?.saveNow()
        }
    }

    /// Записать накопитель на диск сейчас (отложенная запись — через `saveDelayNs`).
    func saveNow() {
        saveTask?.cancel()
        saveTask = nil
        guard collecting, let store, let data = DailySummary.encodeStore(store) else { return }
        Self.writeFile(data, file)
    }

    nonisolated private static func writeFile(_ data: Data, _ file: URL) {
        do {
            try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
            try data.write(to: file, options: .atomic)
        } catch {
            // не записалось — накопитель останется в памяти, запишем при следующем изменении
        }
    }

    // MARK: отправка

    /// Отправить завершённые дни (`DailySummary.flush`). Любая ошибка — остановиться и повторить в следующий час.
    func flush() async {
        guard !sending, collecting, !offline() else { return }
        let snapshot = store ?? DailySummary.parseStore(try? Data(contentsOf: file))
        sending = true
        defer { sending = false }
        let epoch = collectionEpoch
        let result = await DailySummary.flush(snapshot, today: today(), appVersion: version) { [weak self] body in
            guard let self else { throw CancellationError() }
            try await self.post(body, epoch: epoch)
        }
        // за время запроса настройку могли выключить — стёртое не воскрешаем
        guard epoch == collectionEpoch, collecting, !result.erase.isEmpty else { return }
        var current = store ?? snapshot
        for day in result.erase { current[day] = nil }
        store = current
        saveNow()
    }

    /// Один день на сервер. 400 / 413 / 422 — сводку выбрасываем (не бросаем ошибку, день сотрётся); сессия кончилась
    /// (401, бан) — выходим из аккаунта и останавливаемся; остальное (429, 5xx, нет сети) — день остаётся на потом.
    private func post(_ body: SummaryBody, epoch: Int) async throws {
        guard epoch == collectionEpoch, collecting, !offline() else { throw CancellationError() }
        do {
            try await send(body)
        } catch let error as APIError {
            if DailySummary.isDropped(status: error.status) { return }
            if epoch == collectionEpoch, error.endsSession { sessionEnded(error) }
            throw error
        }
    }
}
