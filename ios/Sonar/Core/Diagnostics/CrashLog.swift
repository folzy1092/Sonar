import Foundation

// Журнал сбоев на iPhone (решение владельца 2026-11-17, как на ПК — `crashlog.rs`):
// • `CrashLog.note("…")` / `.warn` / `.error` — строка в кольцевой журнал (последние 500), с любого
//   потока; запись на диск — фоновой очередью, главный поток не ждёт;
// • сбой (исключение Objective-C, сигнал) — маркер `crash.marker` (`CrashSignals.swift`), iOS сама
//   пишет `MXCrashDiagnostic` (`MetricCrash.swift`);
// • следующий запуск: маркер + хвост журнала + сведения о сборке → `report.json`, окно
//   «Sonar закрылся с ошибкой» (`Features/Crash/CrashReportSheet.swift`). Отправили или закрыли —
//   отчёт снимается.
//
// Папка — `Application Support/Diagnostics`: `session.log` (журнал этого запуска), `session.json`
// (сборка и адрес образа), `crash.marker`, `report.json` (ждущий отчёт), `handled.json` (когда были
// уже разобранные сбои — чтобы MetricKit не показал тот же сбой второй раз).

enum CrashLog {
    /// Запустить журнал: разобрать прошлый запуск и поставить обработчики. Вызывать первым делом
    /// при старте приложения (`init()` у `App`), один раз.
    static func start() {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        var device = CrashDevice.current()
        let image = CrashSignals.imageRange()
        device.imageStart = image?.start
        device.imageEnd = image?.end
        let dir = base.appendingPathComponent("Diagnostics", isDirectory: true)
        Journal.shared.start(directory: dir, device: device, symbol: CrashSignals.symbol)
        Journal.shared.action(.start)
        CrashSignals.install(markerPath: dir.appendingPathComponent(Journal.markerName).path)
        #if canImport(MetricKit) && os(iOS)
        MetricKitReceiver.shared.start()
        #endif
    }

    /// Событие: запуск, смена экрана или трека — коротко, по-русски или идентификатором.
    static func note(_ text: String) { Journal.shared.append(.info, text) }

    /// Что-то пошло не так, но работаем дальше (повтор запроса, запасной источник).
    static func warn(_ text: String) { Journal.shared.append(.warn, text) }

    /// Ошибка (сеть, плеер, разбор ответа) — попадает и в «Последние ошибки» отчёта.
    static func error(_ text: String) { Journal.shared.append(.error, text) }

    /// Ошибка с местом: `CrashLog.error(error, "плеер: ссылка потока")`.
    static func error(_ error: any Error, _ context: String) {
        Journal.shared.append(.error, "\(context): \(String(describing: error))")
    }

    /// Отчёт о сбое прошлого запуска, если он ждёт решения.
    static var pendingReport: CrashReport? { Journal.shared.pending }

    /// Журнал этого запуска целиком (последние 500 строк) со строкой устройства сверху — «Отправить журнал сведения».
    @MainActor static var capturePlaybackOnExport: (() -> Void)?
    @MainActor static func sessionText() -> String {
        capturePlaybackOnExport?() // same code path for Files and either send action; never initialise the player here
        return Journal.shared.sessionText()
    }

    /// Отчёт отправлен или закрыт — снять его.
    static func dismiss() { Journal.shared.dismiss() }

    /// Файл отчёта во временной папке — для «Поделиться».
    static func exportFile(_ report: CrashReport) throws -> URL {
        let url = URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent(report.fileName)
        try Data(report.text.utf8).write(to: url, options: .atomic)
        return url
    }

    /// Сбои от MetricKit — к ждущему отчёту или отдельным отчётом.
    static func attach(metric: [MetricCrash], from: Date, to: Date) {
        Journal.shared.attach(metric: metric, from: min(from, to), to: max(from, to))
        // и к статистике запусков (только при согласии): поздний отчёт о сбое незакрытого наблюдения
        LaunchTelemetryLive.metricCrashes(metric, from: min(from, to), to: max(from, to))
    }

    /// Сбой прошлого запуска по `crash.marker` — статистика запусков читает его после `start()` (сам маркер к этому
    /// времени уже удалён). `nil` — прошлый запуск не оставил маркера.
    static var previousLaunchCrash: PreviousLaunchCrash? { Journal.shared.previousLaunchCrash }

    /// Пост на главном потоке, когда ждущий отчёт появился, изменился или снят.
    static let didChange = Notification.Name("SonarCrashReportDidChange")
}

/// Журнал и файлы отчёта. Всё дисковое — на своей последовательной очереди.
final class Journal: @unchecked Sendable {
    static let shared = Journal()

    static let sessionName = "session.log"
    static let metaName = "session.json"
    static let markerName = "crash.marker"
    static let reportName = "report.json"
    static let handledName = "handled.json"
    /// Файл журнала больше — переписываем его из кольца (на диске тоже не больше ~500 строк с запасом).
    static let maxFileBytes = 256 * 1024

    private let queue = DispatchQueue(label: "com.folzy.sonar.crashlog", qos: .utility)
    private let lock = NSLock()
    // поля ниже — только на `queue`
    private var ring: LogRing
    private var playback = PlaybackTrace.Ring()
    private var flights = PlaybackTrace.Flights()
    private var compactFlights = PlaybackTrace.CompactFlights()
    private var ignoreAttemptsThrough = 0
    func trace(_ attempt: PlaybackTrace.Attempt, _ stage: StaticString, _ fields: [PlaybackTrace.Field] = []) {
        let line = attempt.line(stage, fields: fields)
        queue.async {
            guard attempt.id > self.ignoreAttemptsThrough else { return }
            self.playback.add(line)
        }
    }
    /// Отдельно от аналитики и журнала аварий. Только численные поля и фиксированные имена.
    func route(_ stage: StaticString, _ fields: [PlaybackTrace.Field], priority: Int, pin: Bool) {
        let uptime = ProcessInfo.processInfo.systemUptime, date = Date()
        queue.async {
            let line = "\(LogLine.stamp(date)) ROUTE \(stage) " + fields.map(\.text).joined(separator: " ")
            self.playback.route(line, uptime: uptime, priority: priority, pin: pin)
        }
    }
    func flight(_ attempt: PlaybackTrace.Attempt, phase: Int, marker: Int, rows header: [[PlaybackTrace.Field]],
                compact: (@Sendable () -> String?)? = nil, details: (@Sendable () -> [[PlaybackTrace.Field]])? = nil) {
        let now = ProcessInfo.processInfo.systemUptime, date = Date()
        queue.async {
            guard attempt.id > self.ignoreAttemptsThrough else { return }
            let rows = header + (details?() ?? [])
            var kept: [String] = [], bytes = 0
            for fields in rows {
                let line = attempt.line("output.flight", fields: fields, now: now, date: date)
                guard bytes + line.utf8.count + 1 <= 5900 else { break }
                kept.append(line); bytes += line.utf8.count + 1
            }
            if kept.count < rows.count {
                kept.append(attempt.line("output.flight", fields: [.init("phase", phase), .init("marker", marker),
                    .init("omitted", rows.count-kept.count)], now: now, date: date))
            }
            self.compactFlights.save(phase: phase, marker: marker, text: compact?())
            self.flights.save(op: attempt.id, phase: phase, marker: marker, text: kept.joined(separator: "\n"))
        }
    }
    func clearPlaybackTrace(through last: Int) {
        queue.async {
            self.ignoreAttemptsThrough = max(self.ignoreAttemptsThrough, last)
            self.playback = PlaybackTrace.Ring()
            self.flights = PlaybackTrace.Flights()
            self.compactFlights = PlaybackTrace.CompactFlights()
        }
    }
    // At most one waiting write, even if the disk stalls.
    private var actions = ActionHistory()
    private var writePending = false

    @discardableResult
    func action(_ event: DiagnosticAction, _ target: DiagnosticAction? = nil, op: Int? = nil) -> Int {
        lock.lock()
        defer { lock.unlock() }
        let number = actions.add(event, target, op: op)
        scheduleActions()
        return number
    }

    func clearActions() {
        lock.lock()
        actions = ActionHistory()
        scheduleActions()
        lock.unlock()
    }

    private func scheduleActions() {
        guard !writePending else { return }
        writePending = true
        queue.async {
            self.lock.lock()
            self.writePending = false
            let snapshot = self.actions.text
            self.lock.unlock()
            guard let file = self.url("actions.log") else { return }
            if snapshot.isEmpty {
                try? FileManager.default.removeItem(at: file)
            } else {
                try? Data(snapshot.utf8).write(to: file, options: .atomic)
            }
        }
    }
    private var directory: URL?
    private var device: CrashDevice?
    private var handle: FileHandle?
    private var written = 0
    // под `lock`
    private var pendingReport: CrashReport?
    private var launchCrash: PreviousLaunchCrash?
    /// Вызывается на главном потоке при смене ждущего отчёта (по умолчанию — уведомление).
    var onChange: @Sendable () -> Void = {
        NotificationCenter.default.post(name: CrashLog.didChange, object: nil)
    }

    init(capacity: Int = LogRing.defaultCapacity) {
        ring = LogRing(capacity: capacity)
    }

    var pending: CrashReport? {
        lock.lock()
        defer { lock.unlock() }
        return pendingReport
    }

    /// Сбой прошлого запуска для статистики запусков (не зависит от того, отправили ли отчёт и закрыли ли окно).
    var previousLaunchCrash: PreviousLaunchCrash? {
        lock.lock()
        defer { lock.unlock() }
        return launchCrash
    }

    private func setPending(_ report: CrashReport?) {
        lock.lock()
        pendingReport = report
        lock.unlock()
        let notify = onChange
        DispatchQueue.main.async { notify() }
    }

    private func url(_ name: String) -> URL? { directory?.appendingPathComponent(name) }

    /// Разобрать прошлый запуск и начать новый журнал. Синхронно: к возврату `pending` уже известен.
    func start(directory: URL, device: CrashDevice, symbol: @escaping (UInt64) -> String? = { _ in nil }) {
        queue.sync {
            let fm = FileManager.default
            try? fm.createDirectory(at: directory, withIntermediateDirectories: true)
            self.directory = directory
            self.device = device
            let decoder = JSONDecoder()

            var report = (try? Data(contentsOf: directory.appendingPathComponent(Self.reportName)))
                .flatMap { try? decoder.decode(CrashReport.self, from: $0) }
            let markerText = (try? String(contentsOf: directory.appendingPathComponent(Self.markerName), encoding: .utf8)) ?? ""
            let actionFile = directory.appendingPathComponent("actions.log")
            if let marker = CrashMarker.parse(markerText) {
                let previous = (try? Data(contentsOf: directory.appendingPathComponent(Self.metaName)))
                    .flatMap { try? decoder.decode(CrashDevice.self, from: $0) } ?? device
                let journal = (try? String(contentsOf: directory.appendingPathComponent(Self.sessionName), encoding: .utf8)) ?? ""
                let stack = marker.frames.map { CrashStack.describe($0, crashed: previous, current: device, symbol: symbol) }
                report = CrashReport.make(marker: marker, device: previous, journal: journal, stack: stack)
                lock.lock()
                launchCrash = PreviousLaunchCrash(marker: marker, stack: stack)
                lock.unlock()
                if let text = try? String(contentsOf: actionFile, encoding: .utf8) {
                    report?.actions = ActionHistory.recover(text)
                }
                save(report)
            }
            try? fm.removeItem(at: actionFile)
            try? fm.removeItem(at: directory.appendingPathComponent(Self.markerName))
            if let meta = try? JSONEncoder().encode(device) {
                try? meta.write(to: directory.appendingPathComponent(Self.metaName), options: .atomic)
            }
            // новый журнал: то, что записали до start(), и строка запуска
            ring.append(LogLine(at: Date(), level: .info, text: device.line))
            let session = directory.appendingPathComponent(Self.sessionName)
            let text = ring.text
            try? Data(text.utf8).write(to: session, options: .atomic)
            written = text.utf8.count
            handle = try? FileHandle(forWritingTo: session)
            _ = try? handle?.seekToEnd()
            if let report { setPending(report) }
        }
    }

    func append(_ level: LogLevel, _ text: String) {
        // секреты закрываются до кольца и до файла сессии — отчёт после сбоя читает файл (`LogMask`, как ПК `crashlog::mask`)
        let line = LogLine(at: Date(), level: level, text: LogMask.mask(text))
        queue.async { self.write(line) }
    }

    private func write(_ line: LogLine) {
        ring.append(line)
        guard let handle else { return }
        let data = Data((line.formatted + "\n").utf8)
        if written + data.count > Self.maxFileBytes, let session = url(Self.sessionName) {
            try? handle.close()
            let text = ring.text
            try? Data(text.utf8).write(to: session, options: .atomic)
            written = text.utf8.count
            self.handle = try? FileHandle(forWritingTo: session)
            _ = try? self.handle?.seekToEnd()
            return
        }
        try? handle.write(contentsOf: data)
        written += data.count
    }

    /// Дождаться записи (тесты).
    func flush() { queue.sync {} }

    /// Строки журнала в памяти (тесты, отладка).
    var lines: [LogLine] { queue.sync { ring.lines } }

    /// Журнал запуска для ручной отправки: строка устройства (сборка, iOS) и кольцо строк.
    func sessionText() -> String {
        queue.sync {
            lock.lock()
            let snapshot = actions.text
            lock.unlock()
            let header = device?.line ?? "Sonar"
            let trace = playback.text
            let flight = flights.text
            let exact = compactFlights.text
            let sections = [trace.isEmpty ? nil : "PLAYBACK (UTC)\n" + trace, flight.isEmpty ? nil : "PLAYBACK FLIGHTS (UTC)\n" + flight, exact.isEmpty ? nil : "PCM100 (relative ms; no acoustic output)\n" + exact, snapshot.isEmpty ? nil : "ACTIONS\n" + snapshot].compactMap { $0 }
            let trailer = sections.isEmpty ? "" : "\n" + sections.joined(separator: "\n")
            let budget = max(0, PlaybackTrace.exportBytes - header.utf8.count - trailer.utf8.count - 1)
            let legacy = ReportServer.tail(LogMask.forExport(ring.text), max: budget)
            return header + "\n" + legacy + trailer
        }
    }

    private func save(_ report: CrashReport?) {
        guard let file = url(Self.reportName) else { return }
        if let report, let data = try? JSONEncoder().encode(report) {
            try? data.write(to: file, options: .atomic)
        } else {
            try? FileManager.default.removeItem(at: file)
        }
    }

    private func handled() -> [Date] {
        guard let file = url(Self.handledName), let data = try? Data(contentsOf: file) else { return [] }
        return (try? JSONDecoder().decode([Date].self, from: data)) ?? []
    }

    func dismiss() {
        guard let report = pending else { return }
        setPending(nil)
        queue.async {
            self.save(nil)
            let dates = (self.handled() + [report.crashedAt]).suffix(30)
            if let file = self.url(Self.handledName), let data = try? JSONEncoder().encode(Array(dates)) {
                try? data.write(to: file, options: .atomic)
            }
        }
    }

    /// MetricKit отдал сбои за окно `from...to`. Есть ждущий отчёт — дополняем его; нет — новый отчёт,
    /// если в этом окне (± час) не было уже разобранного сбоя.
    func attach(metric: [MetricCrash], from: Date, to: Date) {
        guard !metric.isEmpty else { return }
        queue.async {
            guard let device = self.device else { return }
            if var report = self.pending {
                guard (from...to).contains(report.crashedAt) else { return }
                let fresh = metric.filter {
                    ($0.appBuild == nil || $0.appBuild == report.device.build) &&
                    ($0.appVersion == nil || $0.appVersion == report.device.version) &&
                    !report.metric.contains($0)
                }
                guard !fresh.isEmpty else { return }
                report.metric += fresh
                self.save(report)
                self.setPending(report)
                return
            }
            let window = from.addingTimeInterval(-3600)...to.addingTimeInterval(3600)
            guard !self.handled().contains(where: { window.contains($0) }) else { return }
            let report = CrashReport.make(metric: metric, device: device, at: to)
            self.save(report)
            self.setPending(report)
        }
    }
}
