import Foundation
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto // тесты логики на Linux (swift-crypto, тот же API)
#endif

// Статистика запусков и сбоев — чистая логика (API.md §5ж, контракт v2). Без состояния и без UIKit: жизненный цикл,
// файлы и отправка — `LaunchTelemetryLive.swift`. Никакого идентификатора установки клиент не присылает, псевдоним
// считает сервер. Отдельно от журнала сбоев (`Core/Diagnostics`) и суточной сводки Sonar Mix (`TelemetryLive`).
// Правила очереди и вытеснения общие для ПК, iPhone и Android: менять в обоих местах
// (ПК — `windows/src/lib/reliability.ts`, Android — `core/telemetry/LaunchTelemetry.kt`).
// Всё здесь — значения `Sendable` и `nonisolated static`: можно звать с любого потока.
enum LaunchTelemetry {
    static let version = 2
    static let platform = "ios"
    static let maxEvents = 100
    static let maxAge: Int64 = 14 * 24 * 60 * 60 * 1_000
    /// Исход допускается не позже 7 суток после старта; столько же клиент держит незакрытое наблюдение.
    static let maxOutcomeDelay: Int64 = 7 * 24 * 60 * 60 * 1_000
    static let maxOpen: Int64 = maxOutcomeDelay
    /// Сервер принимает событие не позже текущего времени плюс 5 минут.
    static let maxFuture: Int64 = 5 * 60 * 1_000
    static let maxBatchEvents = 50
    static let maxBatchBytes = 32 * 1_024
    static let maxStoredBytes = 400_000
    /// Сколько незакрытых наблюдений помним для позднего отчёта MetricKit.
    static let maxOpenObservations = 20
    static let maxFrames = 5
    /// Имя исполняемого файла Sonar в кадрах стека (`CrashStack.describe` пишет `Sonar + 0x…`).
    static let ownModule = "Sonar"

    enum Kind: String, Codable, Sendable { case start, clean, crash }
    enum Category: String, Codable, Sendable { case native, managed, fatal, other }
    enum Channel: String, Codable, Sendable { case release, beta, dev }
    enum Family: String, Codable, Sendable { case iphone, ipad, other }

    /// Событие — ровно поля контракта; `category` и `fingerprint` только у `crash` (иначе не кодируются).
    struct Event: Codable, Equatable, Sendable {
        let event_id: String
        let observation_id: String
        let kind: Kind
        let occurred_at: Int64
        let observation_started_at: Int64
        let platform: String
        let app_version: String
        let build_id: String
        let channel: Channel
        let os_major: Int
        let device_family: Family
        let category: Category?
        let fingerprint: String?
    }

    /// Тело запроса.
    struct Batch: Encodable, Sendable {
        let v = LaunchTelemetry.version
        let events: [Event]
    }

    /// Очередь отправки и незакрытые наблюдения (старты без исхода, до 7 суток): поздний отчёт MetricKit находит свой старт
    /// и тогда, когда сам старт уже отправлен и снят из `events`.
    struct Queue: Equatable, Sendable {
        var events: [Event] = []
        var open: [Event] = []
    }

    /// Сведения о сборке для старта. `nil` — собирать нечего (нет номера сборки и т. п.).
    struct Metadata: Equatable, Sendable {
        let app_version: String
        let build_id: String
        let channel: Channel
        let os_major: Int
        let device_family: Family
    }

    /// Исход наблюдения для `outcomeEvent`.
    struct Outcome: Equatable, Sendable {
        let kind: Kind
        let occurredAt: Int64
        var category: Category?
        var fingerprint: String?
    }

    /// Тип и собственные кадры сбоя — всё, из чего считается отпечаток.
    struct CrashSignature: Equatable, Sendable {
        let category: Category
        let type: String
        let frames: [String]
    }

    /// Маркер наблюдения на диске: исход «clean» ставится при уходе в фон и снимается при возврате.
    struct Marker: Codable, Equatable, Sendable {
        let observation_id: String
        let started_at: Int64
        var outcome: String?
        var outcome_at: Int64?
    }

    // MARK: - Проверка события

    nonisolated static func valid(_ event: Event, now: Int64) -> Bool {
        guard uuid(event.event_id), uuid(event.observation_id), event.platform == platform,
              event.app_version.count <= 32, matches(event.app_version, #"^[0-9]{1,9}(\.[0-9]{1,9}){1,3}$"#),
              matches(event.build_id, #"^[0-9]{1,20}$"#), (0...999).contains(event.os_major) else { return false }
        let started = event.observation_started_at
        let (delay, overflow) = event.occurred_at.subtractingReportingOverflow(started)
        guard started >= 0, !overflow, delay >= 0, delay <= maxOutcomeDelay,
              now - started <= maxAge, event.occurred_at - maxFuture <= now,
              event.kind != .start || delay == 0 else { return false }
        if event.kind == .crash {
            guard event.category != nil, let fingerprint = event.fingerprint else { return false }
            return matches(fingerprint, #"^[0-9a-f]{64}$"#)
        }
        return event.category == nil && event.fingerprint == nil
    }

    /// Незакрытое наблюдение: старт без исхода, не старше 7 суток.
    nonisolated static func isOpen(_ event: Event, now: Int64) -> Bool {
        valid(event, now: now) && event.kind == .start && now - event.occurred_at <= maxOpen
    }

    // MARK: - Очередь

    /// Вытеснение при переполнении: целиком самое старое наблюдение, наблюдения со сбоем — в последнюю очередь.
    nonisolated static func evict(_ events: [Event]) -> [Event] {
        var rest = events
        while rest.count > maxEvents {
            let crashed = Set(rest.filter { $0.kind == .crash }.map(\.observation_id))
            var order: [String] = []
            var started: [String: Int64] = [:]
            for event in rest where started[event.observation_id] == nil {
                started[event.observation_id] = event.observation_started_at
                order.append(event.observation_id)
            }
            let fresh = order.filter { !crashed.contains($0) }
            let pool = fresh.isEmpty ? order : fresh
            // при равных временах — тот, кто раньше попал в очередь
            var victim = pool[0]
            for id in pool.dropFirst() where (started[id] ?? 0) < (started[victim] ?? 0) { victim = id }
            rest.removeAll { $0.observation_id == victim }
        }
        return rest
    }

    /// Оставить проверенные события без дублей (по порядку), затем уложить в лимит 100.
    nonisolated static func pruneEvents(_ events: [Event], now: Int64) -> [Event] {
        var ids = Set<String>()
        let validated = events.filter { valid($0, now: now) && ids.insert($0.event_id).inserted }
        return evict(validated)
    }

    /// Незакрытые наблюдения: проверенные старты без дублей и без исхода в очереди, не старше 7 суток, не больше 20.
    nonisolated static func pruneOpen(_ open: [Event], events: [Event], now: Int64) -> [Event] {
        let finished = Set(events.filter { $0.kind != .start }.map(\.observation_id))
        var ids = Set<String>()
        let kept = open.filter {
            isOpen($0, now: now) && !finished.contains($0.observation_id) && ids.insert($0.observation_id).inserted
        }
        return Array(kept.sorted { $0.observation_started_at < $1.observation_started_at }.suffix(maxOpenObservations))
    }

    nonisolated static func normalized(_ queue: Queue, now: Int64) -> Queue {
        let events = pruneEvents(queue.events, now: now)
        return Queue(events: events, open: pruneOpen(queue.open, events: events, now: now))
    }

    /// Новая очередь с событием; `nil` — событие неверно или уже есть. Старт попадает и в `open`, исход снимает его оттуда.
    nonisolated static func enqueue(_ queue: Queue, _ event: Event, now: Int64) -> Queue? {
        guard valid(event, now: now), !queue.events.contains(where: { $0.event_id == event.event_id }) else { return nil }
        let events = pruneEvents(queue.events + [event], now: now)
        var open = queue.open
        if event.kind == .start { open.append(event) } else { open.removeAll { $0.observation_id == event.observation_id } }
        return Queue(events: events, open: pruneOpen(open, events: events, now: now))
    }

    /// Убираем лишь отправленные события; добавленные во время запроса остаются.
    nonisolated static func acknowledge(_ queue: Queue, ids: Set<String>) -> Queue {
        Queue(events: queue.events.filter { !ids.contains($0.event_id) }, open: queue.open)
    }

    /// Размер тела запроса: так же считает сервер (по фактическому телу).
    nonisolated static func batchBytes(_ events: [Event]) -> Int {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        return (try? encoder.encode(Batch(events: events)))?.count ?? Int.max
    }

    /// Первая пачка очереди: не больше 50 событий и 32 КиБ JSON.
    nonisolated static func takeBatch(_ events: [Event]) -> [Event] {
        var batch: [Event] = []
        for event in events {
            if batch.count >= maxBatchEvents || batchBytes(batch + [event]) > maxBatchBytes { break }
            batch.append(event)
        }
        return batch
    }

    // MARK: - Файл очереди

    private struct StoredOut: Encodable {
        let v: Int
        let events: [Event]
        let open: [Event]
    }

    /// Элемент массива, который не разобрался, не ломает весь файл: он просто пропускается.
    private struct Lossy<Value: Decodable>: Decodable {
        let value: Value?
        init(from decoder: Decoder) { value = try? Value(from: decoder) }
    }

    private struct StoredIn: Decodable {
        let v: Int
        let events: [Lossy<Event>]?
        let open: [Lossy<Event>]?
    }

    /// Нет согласия, чужая версия (в том числе прежняя v1 с псевдонимом установки) или битый файл — пустая очередь.
    nonisolated static func parseQueue(_ data: Data?, consent: Bool, now: Int64) -> Queue {
        guard consent, let data, data.count <= maxStoredBytes,
              let stored = try? JSONDecoder().decode(StoredIn.self, from: data), stored.v == version else { return Queue() }
        let events = (stored.events ?? []).compactMap(\.value)
        let open = (stored.open ?? []).compactMap(\.value)
        return normalized(Queue(events: events, open: open), now: now)
    }

    nonisolated static func encodeQueue(_ queue: Queue) -> Data? {
        try? JSONEncoder().encode(StoredOut(v: version, events: queue.events, open: queue.open))
    }

    // MARK: - События

    /// Сведения о сборке. Нет номера сборки (`CFBundleVersion`), он не из цифр или ≤ 1 (локальная сборка, `CURRENT_PROJECT_VERSION`
    /// по умолчанию «1») — `nil`: ничего не собираем (как Android: `versionCode` ≤ 1).
    nonisolated static func metadata(shortVersion: String?, bundleVersion: String?, channel: String, osMajor: Int,
                                     machine: String) -> Metadata? {
        guard let shortVersion, shortVersion.count <= 32,
              matches(shortVersion, #"^[0-9]{1,9}(\.[0-9]{1,9}){1,3}$"#),
              let bundleVersion, matches(bundleVersion, #"^[0-9]{1,20}$"#), isReleaseBuild(bundleVersion),
              (0...999).contains(osMajor) else { return nil }
        return Metadata(app_version: shortVersion, build_id: bundleVersion, channel: Channel(rawValue: channel) ?? .release,
                        os_major: osMajor, device_family: family(machine: machine))
    }

    /// Номер сборки из цифр больше 1: сравнение по строке без ведущих нулей — число может не влезть в `Int`.
    nonisolated private static func isReleaseBuild(_ digits: String) -> Bool {
        let trimmed = digits.drop(while: { $0 == "0" })
        return !trimmed.isEmpty && trimmed != "1"
    }

    /// `iPhone16,1` → iphone, `iPad14,3` → ipad; iPod, Mac и прочее — other.
    nonisolated static func family(machine: String) -> Family {
        if machine.hasPrefix("iPhone") { return .iphone }
        if machine.hasPrefix("iPad") { return .ipad }
        return .other
    }

    nonisolated static func startEvent(_ meta: Metadata, eventID: String, observationID: String, startedAt: Int64) -> Event {
        Event(event_id: eventID, observation_id: observationID, kind: .start, occurred_at: startedAt,
              observation_started_at: startedAt, platform: platform, app_version: meta.app_version, build_id: meta.build_id,
              channel: meta.channel, os_major: meta.os_major, device_family: meta.device_family,
              category: nil, fingerprint: nil)
    }

    /// Исход открытого наблюдения: поля берутся из его старта. `nil` — исход вне окна (раньше старта, позже 7 суток после
    /// него, из будущего), наблюдение просрочено или у сбоя нет категории.
    nonisolated static func outcomeEvent(_ start: Event, _ outcome: Outcome, eventID: String, now: Int64) -> Event? {
        guard start.kind == .start else { return nil }
        let delay = outcome.occurredAt - start.observation_started_at
        guard delay >= 0, delay <= maxOutcomeDelay, outcome.occurredAt - maxFuture <= now,
              now - start.observation_started_at <= maxOpen else { return nil }
        switch outcome.kind {
        case .clean:
            return copy(start, eventID: eventID, kind: .clean, at: outcome.occurredAt, category: nil, fingerprint: nil)
        case .crash:
            guard let category = outcome.category, let fingerprint = outcome.fingerprint else { return nil }
            return copy(start, eventID: eventID, kind: .crash, at: outcome.occurredAt, category: category, fingerprint: fingerprint)
        case .start:
            return nil
        }
    }

    nonisolated private static func copy(_ start: Event, eventID: String, kind: Kind, at: Int64, category: Category?,
                                         fingerprint: String?) -> Event {
        Event(event_id: eventID, observation_id: start.observation_id, kind: kind, occurred_at: at,
              observation_started_at: start.observation_started_at, platform: start.platform, app_version: start.app_version,
              build_id: start.build_id, channel: start.channel, os_major: start.os_major, device_family: start.device_family,
              category: category, fingerprint: fingerprint)
    }

    // MARK: - Исход прошлого запуска

    nonisolated static func decodeMarker(_ data: Data?) -> Marker? {
        guard let data, data.count <= 4_096, let marker = try? JSONDecoder().decode(Marker.self, from: data),
              uuid(marker.observation_id), marker.started_at >= 0,
              marker.outcome == nil || marker.outcome == "clean" else { return nil }
        return marker
    }

    nonisolated static func encodeMarker(_ marker: Marker) -> Data? { try? JSONEncoder().encode(marker) }

    /// Исход прошлого запуска: сбой (маркер `crash.marker`) главнее; иначе «clean», если ушли в фон или завершились штатно;
    /// иначе исхода нет — наблюдение остаётся открытым для позднего отчёта MetricKit.
    nonisolated static func previousOutcome(marker: Marker, crash: PreviousLaunchCrash?, now: Int64) -> Outcome? {
        if let crash {
            let signature = signature(marker: crash.marker, stack: crash.stack)
            let reported = crash.marker.time.map { Int64($0.timeIntervalSince1970 * 1_000) } ?? now
            return Outcome(kind: .crash, occurredAt: min(max(reported, marker.started_at), now),
                           category: signature.category, fingerprint: fingerprint(signature))
        }
        guard marker.outcome == "clean" else { return nil }
        return Outcome(kind: .clean, occurredAt: min(max(marker.outcome_at ?? now, marker.started_at), now))
    }

    /// Очередь с исходом прошлого запуска. `nil` — у прошлого запуска нет старта в очереди или исход там уже есть.
    nonisolated static func finishPrevious(_ queue: Queue, marker: Marker, outcome: Outcome, eventID: String,
                                           now: Int64) -> Queue? {
        let start = (queue.open + queue.events).first {
            $0.kind == .start && $0.observation_id == marker.observation_id && $0.observation_started_at == marker.started_at
        }
        guard let start, !queue.events.contains(where: { $0.observation_id == start.observation_id && $0.kind != .start }),
              let event = outcomeEvent(start, outcome, eventID: eventID, now: now) else { return nil }
        return enqueue(queue, event, now: now)
    }

    // MARK: - Поздний отчёт MetricKit

    /// Из MetricKit берём только то, чего не видит `crash.marker`: сторож и прочее без сигнала и исключения. Сбой с сигналом
    /// или исключением маркер уже закрыл сам — MetricKit приписал бы его другому открытому наблюдению (дубль), поэтому
    /// такой сбой здесь не даёт ничего.
    /// Какому наблюдению принадлежит сбой из `MXCrashDiagnostic` за окно `fromMs...toMs`: последнему незакрытому старту
    /// не позже конца окна и той же сборки; сбой был внутри окна, значит следующий запуск начался не раньше его начала.
    nonisolated static func metricCandidate(_ queue: Queue, crash: MetricCrash, fromMs: Int64, toMs: Int64,
                                            current: String?) -> Event? {
        guard signature(metric: crash) != nil else { return nil }
        let candidates = queue.open.filter {
            $0.observation_id != current && $0.observation_started_at <= toMs
                && (crash.appBuild == nil || crash.appBuild == $0.build_id)
                && (crash.appVersion == nil || crash.appVersion == $0.app_version)
        }
        guard let start = candidates.max(by: { $0.observation_started_at < $1.observation_started_at }) else { return nil }
        let later = (queue.open + queue.events.filter { $0.kind == .start })
            .map(\.observation_started_at).filter { $0 > start.observation_started_at }.min()
        if let later, later < fromMs - metricSlack { return nil }
        return start
    }

    static let metricSlack: Int64 = 60 * 60 * 1_000

    nonisolated static func applyMetric(_ queue: Queue, crashes: [MetricCrash], fromMs: Int64, toMs: Int64, current: String?,
                                        now: Int64, makeID: () -> String) -> Queue {
        var result = queue
        for crash in crashes {
            guard let signature = signature(metric: crash),
                  let start = metricCandidate(result, crash: crash, fromMs: fromMs, toMs: toMs, current: current) else { continue }
            let outcome = Outcome(kind: .crash, occurredAt: min(max(toMs, start.observation_started_at), now),
                                  category: signature.category, fingerprint: fingerprint(signature))
            guard let event = outcomeEvent(start, outcome, eventID: makeID(), now: now),
                  let next = enqueue(result, event, now: now) else { continue }
            result = next
        }
        return result
    }

    // MARK: - Категория и отпечаток

    /// `sha256_hex("v1|ios|<category>|<type>|<frame1>|…|<frameN>")`; кадров нет — строка кончается на `|<type>|`.
    nonisolated static func fingerprint(_ signature: CrashSignature) -> String {
        let text = "v1|\(platform)|\(signature.category.rawValue)|\(signature.type)|"
            + signature.frames.prefix(maxFrames).joined(separator: "|")
        return SHA256.hash(data: Data(text.utf8)).map { String(format: "%02x", $0) }.joined()
    }

    /// Сбой по маркеру `crash.marker`: исключение Objective-C — `managed`, тип — имя исключения; сигнал — `native`.
    /// Кадры — только свои (`Sonar::функция`), без адресов, смещений и строк; нет имён — только тип.
    nonisolated static func signature(marker: CrashMarker, stack: [String]) -> CrashSignature {
        if let name = marker.exceptionName {
            let frames = marker.exceptionSymbols.compactMap { symbolFrame($0) }
            return CrashSignature(category: .managed, type: safeType(name) ?? "NSException", frames: ownFrames(frames))
        }
        return CrashSignature(category: .native, type: signalType(marker.signal ?? 0),
                              frames: ownFrames(stack.compactMap { stackFrame($0) }))
    }

    /// Сбой по `MXCrashDiagnostic`: сторож iOS (`8badf00d`) — `fatal`, прочее без сигнала и исключения — `other`. С сигналом
    /// или исключением Objective-C — `nil`: такой сбой ловит `crash.marker` (см. `metricCandidate`). Кадров нет: MetricKit
    /// отдаёт смещения без имён.
    nonisolated static func signature(metric: MetricCrash) -> CrashSignature? {
        let reason = (metric.terminationReason ?? "").lowercased()
        if reason.contains("8badf00d") || reason.contains("watchdog") {
            return CrashSignature(category: .fatal, type: "watchdog", frames: [])
        }
        if let text = metric.exceptionReason, !text.isEmpty { return nil }
        if let signal = metric.signal, signal != 0 { return nil }
        return CrashSignature(category: .other, type: metric.exceptionType.map { "EXC_\($0)" } ?? "unknown", frames: [])
    }

    nonisolated static func signalType(_ signal: Int32) -> String {
        switch signal {
        case 4: return "SIGILL"
        case 5: return "SIGTRAP"
        case 6: return "SIGABRT"
        case 8: return "SIGFPE"
        case 9: return "SIGKILL"
        case 10: return "SIGBUS"
        case 11: return "SIGSEGV"
        case 13: return "SIGPIPE"
        default: return "SIG\(signal)"
        }
    }

    /// Имя класса исключения: только буквы, цифры, `_` и `.`, не длиннее 80. Остальное — не имя, а текст.
    nonisolated static func safeType(_ name: String) -> String? {
        matches(name, #"^[A-Za-z_][A-Za-z0-9_.]{0,79}$"#) ? name : nil
    }

    /// Кадр `callStackSymbols`: `0   Sonar   0x00000001a1b2c3d4 имя + 164` → `Sonar::имя`.
    nonisolated static func symbolFrame(_ line: String) -> String? {
        let tokens = line.split(whereSeparator: { $0 == " " || $0 == "\t" }).map(String.init)
        guard tokens.count >= 4, tokens[1] == ownModule, tokens[2].hasPrefix("0x") else { return nil }
        return frame(stripOffset(Array(tokens[3...])))
    }

    /// Строка кадра из `CrashStack.describe`: `Sonar + 0x1a2b  Sonar имя + 44` → `Sonar::имя`; без имени кадра нет.
    nonisolated static func stackFrame(_ line: String) -> String? {
        guard line.hasPrefix("\(ownModule) + 0x"), let gap = line.range(of: "  ") else { return nil }
        var tokens = line[gap.upperBound...].split(separator: " ").map(String.init)
        guard tokens.first == ownModule else { return nil }
        tokens.removeFirst()
        return frame(stripOffset(tokens))
    }

    nonisolated private static func stripOffset(_ tokens: [String]) -> String {
        var rest = tokens
        if rest.count >= 2, rest[rest.count - 2] == "+", Int(rest[rest.count - 1]) != nil { rest.removeLast(2) }
        return rest.joined(separator: " ")
    }

    /// Имя функции без путей, адресов, разделителя и управляющих символов.
    nonisolated private static func frame(_ name: String) -> String? {
        guard !name.isEmpty, name.count <= 120, !name.hasPrefix("0x"),
              !name.contains("/"), !name.contains("\\"), !name.contains("|"),
              name.unicodeScalars.allSatisfy({ $0.value >= 0x20 && $0.value != 0x7f }),
              name.range(of: "0x[0-9a-fA-F]{4,}", options: .regularExpression) == nil else { return nil }
        return "\(ownModule)::\(name)"
    }

    /// Обработчики сбоев сами стоят наверху стека — отпечатку они не нужны. Берём не больше пяти кадров.
    nonisolated private static func ownFrames(_ frames: [String]) -> [String] {
        Array(frames.filter { !$0.contains("sonarSignalHandler") && !$0.contains("sonarExceptionHandler") }.prefix(maxFrames))
    }

    // MARK: - Ответ сервера

    /// `200 {"accepted": n, "rejected": [...]}` — принятые и отклонённые снимаются одинаково: повтор ничего бы не изменил.
    struct Response: Decodable, Equatable, Sendable {
        let accepted: Int
        let rejected: [String]
    }

    nonisolated static func parseResponse(_ data: Data) -> Response? {
        try? JSONDecoder().decode(Response.self, from: data)
    }

    /// После `2xx`, `400`, `413`, `422` пачку снимаем целиком; `429`, `5xx`, сеть (0) и прочее — держим до следующей попытки.
    nonisolated static func drops(status: Int) -> Bool {
        (200..<300).contains(status) || status == 400 || status == 413 || status == 422
    }

    nonisolated static func acknowledgedIDs(batch: [Event], status: Int) -> Set<String> {
        drops(status: status) ? Set(batch.map(\.event_id)) : []
    }

    // MARK: - Разбор строк

    nonisolated private static func matches(_ value: String, _ pattern: String) -> Bool {
        guard let range = value.range(of: pattern, options: .regularExpression) else { return false }
        return range.lowerBound == value.startIndex && range.upperBound == value.endIndex
    }

    nonisolated private static func uuid(_ value: String) -> Bool {
        matches(value, #"^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$"#)
    }
}

/// Сбой прошлого запуска: разобранный `crash.marker` и строки стека с именами (если символы своего кадра удалось найти).
struct PreviousLaunchCrash: Equatable, Sendable {
    let marker: CrashMarker
    let stack: [String]
}
