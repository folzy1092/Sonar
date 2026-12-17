import Foundation
import Observation
#if canImport(UIKit)
import UIKit
#endif

// Статистика запусков и сбоев (API.md §5ж, контракт v2): жизненный цикл, файлы и отправка. Правила и модель — чистые
// функции в `LaunchTelemetry.swift`. Включается настройкой `system.reliability_consent` (локальная, по умолчанию выкл.,
// в синк не уходит — префикс `system.`); выключили — очередь и маркер стираются сразу.
//
// Наблюдение — один запуск процесса. На старте (`SonarApp.init`, сразу после `CrashLog.start()`): читаем маркер прошлого
// наблюдения (`launch.observation.json`) и очередь (`launch.queue.json`), кладём в очередь исход прошлого запуска и новый
// `start`, потом пишем новый маркер. Исход прошлого запуска: `crash.marker` (его разобрал `CrashLog`) → `crash`; маркер
// помечен «clean» (ушли в фон или `willTerminate`, возврат на экран снимает пометку) → `clean`; иначе исхода нет, старт
// остаётся «открытым» до 7 суток — поздний `MXCrashDiagnostic` (`CrashLog.attach`) закроет его только как `fatal` (сторож) или
// `other` (прочее без сигнала и исключения): сбои с сигналом и исключением ловит `crash.marker`, MetricKit их не берёт.
// Процесс, запущенный системой в фоне, `didEnterBackground` не получает — его наблюдение сразу помечено «clean»
// (возврат на экран снимает пометку). Ограничение: снятие системой в фоне считается штатным.
//
// Отправка — только при согласии, входе в аккаунт и вне офлайн-режима: через ~30 с после того, как слать стало можно, и не
// чаще раза в час. Запрос идёт через `APIClient` (`Net.configuration`, офлайн-сторож), `POST telemetry/launches`.
//
// Изоляция: класс на `@MainActor`, всё состояние — только на нём. Файлы маркера и очереди маленькие и пишутся синхронно
// (из обработчиков `didEnterBackground` / `willTerminate` иначе не успеть). Сетевой вызов — `await` из `Task` на главном
// акторе, наружу уходят только `Sendable`-значения. Сигнальный обработчик (`CrashSignals`) сюда не заходит.
@MainActor
final class LaunchTelemetryLive {
    static let shared = LaunchTelemetryLive()

    static let consentKey = "system.reliability_consent"
    static let startDelayNs: UInt64 = 30_000_000_000
    static let hourNs: UInt64 = 3_600_000_000_000
    static let hourMs: Int64 = 3_600_000
    /// За один проход отправки; лимит аккаунта на сервере — 60 запросов в час, очередь вмещает 100 событий.
    static let maxBatchesPerFlush = 5

    private let directory: URL
    private let consent: @MainActor () -> Bool
    private let signedIn: @MainActor () -> Bool
    private let offline: @MainActor () -> Bool
    private let now: @MainActor () -> Int64
    private let makeID: @Sendable () -> String
    private let metadata: @MainActor () -> LaunchTelemetry.Metadata?
    private let previousCrash: @MainActor () -> PreviousLaunchCrash?
    private let send: @Sendable (LaunchTelemetry.Batch) async throws -> Void
    private let sessionEnded: @MainActor (APIError) -> Void
    private let isBackground: @MainActor () -> Bool

    private(set) var queue = LaunchTelemetry.Queue()
    /// Старт текущего наблюдения; `nil` — не наблюдаем (нет согласия, нет номера сборки).
    private(set) var current: LaunchTelemetry.Event?
    private var marker: LaunchTelemetry.Marker?
    private var started = false
    private var firstBegin = true
    private var generation = 0
    private var sending = false
    private var lastFlush: Int64?
    private var wasReady = false
    private var startTask: Task<Void, Never>?
    private var loop: Task<Void, Never>?

    init(directory: URL? = nil,
         consent: @escaping @MainActor () -> Bool = { SettingsStore.shared.bool(LaunchTelemetryLive.consentKey) },
         signedIn: @escaping @MainActor () -> Bool = { AccountStore.shared.signedIn },
         offline: @escaping @MainActor () -> Bool = { OfflineMode.shared.isOn },
         now: @escaping @MainActor () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1_000) },
         makeID: @escaping @Sendable () -> String = { UUID().uuidString.lowercased() },
         metadata: @escaping @MainActor () -> LaunchTelemetry.Metadata? = LaunchTelemetryLive.bundleMetadata,
         previousCrash: @escaping @MainActor () -> PreviousLaunchCrash? = { CrashLog.previousLaunchCrash },
         send: @escaping @Sendable (LaunchTelemetry.Batch) async throws -> Void = LaunchTelemetryLive.defaultSend,
         sessionEnded: @escaping @MainActor (APIError) -> Void = { AccountStore.shared.sessionEnded($0) },
         isBackground: @escaping @MainActor () -> Bool = LaunchTelemetryLive.systemIsBackground) {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        self.directory = directory ?? base.appendingPathComponent("Sonar/telemetry", isDirectory: true)
        self.consent = consent
        self.signedIn = signedIn
        self.offline = offline
        self.now = now
        self.makeID = makeID
        self.metadata = metadata
        self.previousCrash = previousCrash
        self.send = send
        self.sessionEnded = sessionEnded
        self.isBackground = isBackground
    }

    /// Систему запустила в фоне (пуш, фоновая выборка): `didEnterBackground` не придёт — исход «clean» ставим сразу.
    static let systemIsBackground: @MainActor () -> Bool = {
        #if canImport(UIKit)
        return UIApplication.shared.applicationState == .background
        #else
        return false
        #endif
    }

    /// Сведения о сборке из Info.plist, версия ОС и канал обновлений.
    static let bundleMetadata: @MainActor () -> LaunchTelemetry.Metadata? = {
        LaunchTelemetry.metadata(
            shortVersion: Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String,
            bundleVersion: Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String,
            channel: UpdateChecker.currentChannel,
            osMajor: ProcessInfo.processInfo.operatingSystemVersion.majorVersion,
            machine: DeviceInfo.machine)
    }

    /// Запрос через общий `APIClient`: сессия и адрес — из `AccountStore`. Не `2xx` — `APIError` со статусом.
    static let defaultSend: @Sendable (LaunchTelemetry.Batch) async throws -> Void = { body in
        let api = try await MainActor.run { try AccountStore.shared.api() }
        _ = try await api.client.data("POST", "telemetry/launches", body: body)
    }

    // MARK: - Запуск

    /// Один вызов в `SonarApp.init`, сразу после `CrashLog.start()`: начинает наблюдение (если есть согласие), ставит
    /// слежение за уходом в фон. Отправка и слежение за входом / офлайном — позже, отдельной задачей.
    func start() {
        guard !started else { return }
        started = true
        installLifecycleObservers()
        syncConsent()
        Task { [weak self] in self?.startWatching() }
        loop = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: Self.hourNs)
                await self?.flushIfDue()
            }
        }
    }

    /// Переключатель в «Приватности» (и любой другой путь смены настройки — через слежение).
    func consentChanged() {
        guard started else { return }
        syncConsent()
        checkReady()
    }

    /// Согласие включено — наблюдаем; выключено — стираем всё (один раз: повторный вызов ничего не находит).
    private func syncConsent() {
        if consent() {
            guard current == nil else { return }
            beginObservation()
        } else {
            wipe()
        }
    }

    /// Стереть очередь, маркер и состояние; идущую отправку отметить устаревшей.
    func wipe() {
        generation += 1
        current = nil
        marker = nil
        queue = LaunchTelemetry.Queue()
        startTask?.cancel()
        startTask = nil
        wasReady = false
        let fm = FileManager.default
        for name in [Self.queueName, Self.markerName] { try? fm.removeItem(at: directory.appendingPathComponent(name)) }
    }

    private func startWatching() {
        checkReady()
        watch()
    }

    private func watch() {
        withObservationTracking {
            _ = consent()
            _ = signedIn()
            _ = offline()
        } onChange: { [weak self] in
            Task { @MainActor in
                self?.consentChanged()
                self?.watch()
            }
        }
    }

    // MARK: - Наблюдение

    /// Исход прошлого запуска и новый старт — в очередь; сохранить очередь, затем маркер (маркер без старта в очереди
    /// не появится; обратное — просто старт без исхода).
    private func beginObservation() {
        guard let meta = metadata() else { return }
        let time = now()
        let previous = LaunchTelemetry.decodeMarker(read(Self.markerName))
        var next = LaunchTelemetry.parseQueue(read(Self.queueName), consent: true, now: time)
        if let previous {
            let crash = firstBegin ? previousCrash() : nil
            if let outcome = LaunchTelemetry.previousOutcome(marker: previous, crash: crash, now: time),
               let done = LaunchTelemetry.finishPrevious(next, marker: previous, outcome: outcome, eventID: makeID(), now: time) {
                next = done
            }
        }
        firstBegin = false
        let observation = makeID()
        let start = LaunchTelemetry.startEvent(meta, eventID: makeID(), observationID: observation, startedAt: time)
        queue = next
        if let queued = LaunchTelemetry.enqueue(next, start, now: time) {
            queue = queued
            current = start
        }
        save(LaunchTelemetry.encodeQueue(queue), Self.queueName)
        guard current != nil else { return }
        let background = isBackground()
        marker = LaunchTelemetry.Marker(observation_id: observation, started_at: time,
                                        outcome: background ? "clean" : nil, outcome_at: background ? time : nil)
        writeMarker()
    }

    // MARK: - Жизненный цикл

    private func installLifecycleObservers() {
        #if canImport(UIKit)
        let center = NotificationCenter.default
        // `queue: .main` — обработчик идёт синхронно на главном потоке: до `willTerminate` другого шанса записать нет
        _ = center.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.markClean() }
        }
        _ = center.addObserver(forName: UIApplication.willTerminateNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.markClean() }
        }
        _ = center.addObserver(forName: UIApplication.willEnterForegroundNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.clearClean() }
        }
        #endif
    }

    /// Ушли в фон или процесс завершается без маркера сбоя: штатный исход. Вернёмся на экран — пометка снимется.
    func markClean() {
        guard var next = marker, next.outcome == nil else { return }
        next.outcome = "clean"
        next.outcome_at = now()
        marker = next
        writeMarker()
    }

    func clearClean() {
        guard var next = marker, next.outcome != nil else { return }
        next.outcome = nil
        next.outcome_at = nil
        marker = next
        writeMarker()
    }

    // MARK: - Поздний отчёт MetricKit

    /// Зовёт `CrashLog.attach` с потока MetricKit.
    nonisolated static func metricCrashes(_ crashes: [MetricCrash], from: Date, to: Date) {
        guard !crashes.isEmpty else { return }
        Task { @MainActor in shared.receive(crashes, from: from, to: to) }
    }

    /// Сбой из MetricKit закрывает незакрытое наблюдение как `crash`. Нет согласия или наблюдения — ничего не делаем.
    func receive(_ crashes: [MetricCrash], from: Date, to: Date) {
        guard consent(), let current else { return }
        let next = LaunchTelemetry.applyMetric(
            queue, crashes: crashes, fromMs: Self.millis(from), toMs: Self.millis(to),
            current: current.observation_id, now: now(), makeID: makeID)
        guard next != queue else { return }
        queue = next
        save(LaunchTelemetry.encodeQueue(queue), Self.queueName)
    }

    private static func millis(_ date: Date) -> Int64 { Int64(date.timeIntervalSince1970 * 1_000) }

    // MARK: - Отправка

    /// Слать можно: наблюдаем, согласие включено, вошли в аккаунт, нет офлайн-режима.
    var ready: Bool { current != nil && consent() && signedIn() && !offline() }

    /// На переходе «слать можно» — проверка отправки через ~30 с; дальше раз в час (`loop`).
    private func checkReady() {
        let isReady = ready
        guard isReady != wasReady else { return }
        wasReady = isReady
        startTask?.cancel()
        startTask = nil
        guard isReady else { return }
        startTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: Self.startDelayNs)
            guard !Task.isCancelled else { return }
            await self?.flushIfDue()
        }
    }

    /// Не чаще раза в час за процесс; первая отправка после старта — без ожидания часа.
    func flushIfDue() async {
        guard ready else { return }
        let time = now()
        if let lastFlush, time - lastFlush < Self.hourMs { return }
        lastFlush = time
        await flush()
    }

    /// Отправить очередь пачками. После `2xx`, `400`, `413`, `422` пачка снимается целиком; `429`, `5xx` и сеть — остаётся.
    func flush() async {
        guard !sending, ready else { return }
        sending = true
        defer { sending = false }
        let session = generation
        for _ in 0..<Self.maxBatchesPerFlush {
            guard ready, session == generation else { return }
            queue = LaunchTelemetry.normalized(queue, now: now())
            let batch = LaunchTelemetry.takeBatch(queue.events)
            guard !batch.isEmpty else { return }
            var status = 200
            do {
                try await send(LaunchTelemetry.Batch(events: batch))
            } catch let error as APIError {
                if error.endsSession { sessionEnded(error) }
                status = error.status
            } catch {
                return // отмена и прочее — очередь остаётся
            }
            // за время запроса согласие могли выключить — стёртое не воскрешаем
            guard session == generation, consent() else { return }
            let acknowledged = LaunchTelemetry.acknowledgedIDs(batch: batch, status: status)
            guard !acknowledged.isEmpty else { return }
            queue = LaunchTelemetry.acknowledge(queue, ids: acknowledged)
            save(LaunchTelemetry.encodeQueue(queue), Self.queueName)
        }
    }

    // MARK: - Файлы

    static let queueName = "launch.queue.json"
    static let markerName = "launch.observation.json"

    private func writeMarker() {
        guard let marker else { return }
        save(LaunchTelemetry.encodeMarker(marker), Self.markerName)
    }

    private func read(_ name: String) -> Data? {
        try? Data(contentsOf: directory.appendingPathComponent(name))
    }

    private func save(_ data: Data?, _ name: String) {
        guard let data else { return }
        do {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            try data.write(to: directory.appendingPathComponent(name), options: .atomic)
        } catch {
            CrashLog.warn("статистика запусков: файл \(name) не записан")
        }
    }
}
