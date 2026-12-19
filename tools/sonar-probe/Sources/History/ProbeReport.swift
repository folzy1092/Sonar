import Foundation

enum ProbeReport {
    private struct Entry: Encodable {
        let type = "attempt"
        let schema = 1
        let runID: UUID
        let probe: ProbeAttempt
    }
    private struct RunHeader: Encodable {
        let type = "run"
        let schema: Int
        let runID: UUID
        let startedUTC: String
        let offsetSeconds: Int
        let appVersion: String
        let osVersion: String
        let mode: ProbeMode
        let state: String
        let carrier: String?
        let region: String?
        let paths: [ProbeNetworkEvent]
        init(_ record: ProbeRecord) {
            schema = record.schema; runID = record.id; startedUTC = record.startedUTC
            offsetSeconds = record.offsetSeconds; appVersion = record.appVersion; osVersion = record.osVersion
            mode = record.mode; state = record.state; carrier = record.carrier.flatMap(ProbeRecord.cleanLabel)
            region = record.region.flatMap(ProbeRecord.cleanLabel); paths = record.paths
        }
    }

    static func stateTitle(_ value: String) -> String {
        switch value {
        case "running": return NSLocalizedString("Идёт проверка", comment: "")
        case "completed": return NSLocalizedString("Завершена", comment: "")
        case "cancelled": return NSLocalizedString("Остановлена", comment: "")
        case "pathChanged": return NSLocalizedString("Сеть изменилась. Можно повторить запуск", comment: "")
        case "background": return NSLocalizedString("Остановлена при уходе из приложения", comment: "")
        case "timeBudget": return NSLocalizedString("Истекло время проверки", comment: "")
        case "byteBudget": return NSLocalizedString("Достигнут лимит данных", comment: "")
        case "interrupted": return NSLocalizedString("Прервана до завершения", comment: "")
        case "storageError": return NSLocalizedString("Ошибка сохранения", comment: "")
        default: return value
        }
    }

    private static func good(_ a: ProbeAttempt) -> Bool {
        ["ok", "tcpOK", "accessResponse"].contains(a.outcome)
    }
    private enum Completion {
        case completed, skipped, interrupted
    }
    private static func completion(_ a: ProbeAttempt) -> Completion {
        switch a.outcome {
        case "skipped": return .skipped
        case "background", "timeBudget", "byteBudget", "pathChanged", "cancelled",
             "storageError", "interrupted", "pending":
            return .interrupted
        default: return .completed // e.g. a per-request timeout is a completed network observation
        }
    }

    private static func excludedReason(_ a: ProbeAttempt) -> String? {
        switch completion(a) {
        case .completed: return nil
        case .skipped:
            switch a.reason {
            case "serverRateLimit": return "Пропущена: лимит запросов сервера"
            case "localRateLimit": return "Пропущена: лимит запросов приложения"
            case "twoSmallTransportFailures": return "Пропущена: две неудачные пробы с малым размером ответа"
            default: return "Пропущена"
            }
        case .interrupted:
            return a.outcome == "pending" ? "Не завершена" : stateTitle(a.outcome)
        }
    }

    private static func groupKey(_ a: ProbeAttempt) -> String {
        let tcp = ["sonarTCP", "shopTCP"].contains(a.target)
        let scheme = tcp ? "TCP" : "HTTPS"
        return "\(scheme) \(a.host):\(a.port)\(a.path)" + (a.expectedBytes.map { " [\($0) Б]" } ?? "")
    }
    private static func ms(_ v: Double) -> String { String(format: "%.0f", locale: Locale(identifier: "en_US_POSIX"), v) }

    private static func stage(_ a: ProbeAttempt) -> String {
        if a.outcome == "sizeMismatch" { return "размер тела" }
        if ["httpError", "redirect", "accessResponse"].contains(a.outcome) { return "HTTP" }
        if let e = a.errors.first(where: { $0.domain == NSURLErrorDomain }) {
            switch e.code {
            case -1003, -1006: return "имя хоста / DNS"
            case -1206 ... -1200: return "TLS"
            case -1009: return "нет сети"
            default: break
            }
        }
        if a.firstByteMs != nil { return "после первой порции тела" }
        if a.headersMs != nil { return "после заголовков ответа" }
        return "этап не установлен"
    }

    private static func row(_ attempts: [ProbeAttempt]) -> String {
        let done = attempts.filter { completion($0) == .completed }
        let skipped = attempts.filter { completion($0) == .skipped }.count
        let interrupted = attempts.count - done.count - skipped
        let times = done.filter(good).map(\.durationMs).sorted()
        let n = times.count
        let median = n == 0 ? nil : (times[(n-1)/2] + times[n/2]) / 2
        let timing = median.flatMap { m in times.last.map { "\(ms(m))/\(ms($0))" } } ?? "нет"
        return "\(n)/\(done.count) | \(skipped) | \(interrupted) | \(timing)"
    }

    static func summary(_ records: [ProbeRecord]) -> String {
        var lines = ["Sonar Probe · схема 1",
                     "Колонки: цель | успешные/выполненные | пропуски | прерванные | медиана/максимум (мс).",
                     "TCP показывает доступность порта; ответ Access показывает только доступность входного узла.",
                     "Адреса для справки: 217.60.245.201:5007 и :5009. Фактический удалённый адрес приведён в метриках, когда он известен."]
        for mode in ProbeMode.allCases {
            let grouped = Dictionary(grouping: records.filter { $0.mode == mode }.flatMap(\.attempts), by: groupKey)
            guard !grouped.isEmpty else { continue }
            lines.append("\nРежим: \(mode.title)")
            for name in grouped.keys.sorted() { lines.append("\(name) | \(row(grouped[name]!))") }
        }
        for r in records {
            lines += ["", "\(r.startedUTC) · \(r.mode.title) (метка вручную) · \(stateTitle(r.state))",
                      "ID \(r.id.uuidString) · iOS \(r.osVersion) · Sonar Probe \(r.appVersion) · UTC offset \(r.offsetSeconds) с"]
            if let p = r.paths.last?.network {
                lines.append("Сеть: \(p.interfaces.joined(separator: ", ")); IPv4 \(p.ipv4), IPv6 \(p.ipv6), expensive \(p.expensive), constrained \(p.constrained).")
                if p.ipv6 && !p.ipv4 {
                    lines.append("Видна только IPv6. TCP-проба числового IPv4 может не отражать доступность HTTPS.")
                }
            }
            if !r.attempts.contains(where: { completion($0) == .completed }) { lines.append("Нет завершённых проб.") }
            let groups = Dictionary(grouping: r.attempts, by: groupKey)
            for name in groups.keys.sorted() {
                let attempts = groups[name]!
                lines.append("\(name) | \(row(attempts))")
                for a in attempts where !good(a) {
                    if let reason = excludedReason(a) {
                        lines.append("  \(a.startedUTC): \(reason), получено \(a.receivedBytes) Б.")
                    } else {
                        let status = a.status.map { " HTTP \($0)" } ?? ""
                        lines.append("  \(a.startedUTC): \(a.outcome)\(status) (\(stage(a))), получено \(a.receivedBytes) Б.")
                    }
                }
            }
            let paired = Dictionary(grouping: r.attempts.filter { $0.pair != nil }, by: { $0.pair! })
            for (p, items) in paired.sorted(by: { $0.key < $1.key }) {
                let done = items.filter { completion($0) == .completed }
                guard done.contains(where: good), done.contains(where: { !good($0) }) else { continue }
                lines.append("Расхождение пары \(p): " + done.map { "\($0.startedUTC) \($0.target)=\($0.outcome)" }.joined(separator: "; "))
            }
        }
        lines += ["", "Для сравнения сопоставьте UTC и идентификаторы запросов с логами хостера. При расхождении Sonar/магазин сравните DNS, SNI, vhost и время ответа upstream. Для короткого ответа сопоставьте число байт и ретрансляции. Эти пробы не проверяют авторизацию, синхронизацию или WebSocket и сами по себе не устанавливают причину."]
        return lines.joined(separator: "\n")
    }

    static func text(_ records: [ProbeRecord]) throws -> String {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        func line<T: Encodable>(_ value: T) throws -> String { String(decoding: try encoder.encode(value), as: UTF8.self) }
        // Synthesised Codable omits absent optional properties. Use explicit nulls in the
        // interchange format: a reused connection with no DNS timing is not a zero-ms lookup.
        func attemptLine(_ attempt: ProbeAttempt, id: UUID) throws -> String {
            let bytes = try encoder.encode(Entry(runID: id, probe: attempt))
            var entry = try JSONSerialization.jsonObject(with: bytes) as? [String: Any] ?? [:]
            var probe = entry["probe"] as? [String: Any] ?? [:]
            for key in ["pair","status","expectedBytes","reason","headersMs","firstByteMs","lastProgressMs",
                        "retryAfter","cfRay","requestID","diagnostic"] where probe[key] == nil { probe[key] = NSNull() }
            if var metrics = probe["metrics"] as? [[String: Any]] {
                for i in metrics.indices {
                    for key in ["dnsMs","connectMs","tlsMs","requestToResponseMs","ttfbMs","downloadMs",
                                "protocolName","remoteAddress","remotePort","family"] where metrics[i][key] == nil {
                        metrics[i][key] = NSNull()
                    }
                }
                probe["metrics"] = metrics
            }
            entry["probe"] = probe
            return String(decoding: try JSONSerialization.data(withJSONObject: entry, options: [.sortedKeys, .withoutEscapingSlashes]), as: UTF8.self)
        }
        var lines = [summary(records), "", "JSONL"]
        for r in records {
            lines.append(try line(RunHeader(r)))
            for a in r.attempts { lines.append(try attemptLine(a, id: r.id)) }
        }
        return lines.joined(separator: "\n") + "\n"
    }
}
