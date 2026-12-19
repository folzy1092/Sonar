import XCTest
@testable import SonarProbe

final class ProbeHistoryTests: XCTestCase {
    let path = ProbeNetwork(state: "satisfied", interfaces: ["Wi-Fi"], expensive: false,
                            constrained: false, ipv4: true, ipv6: true)
    func sampleRun(_ mode: ProbeMode = .wifi, _ seed: String = "") -> ProbeRecord {
        .begin(mode: mode, network: path, carrier: seed, region: "Латвия",
               appVersion: "1.0", osVersion: "18", now: Date(timeIntervalSince1970: 1735689600.125))
    }

    func testInterruptionIsKeptAndTaggedAndHistoryIsBounded() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let store = ProbeHistory(directory: dir)
        XCTAssertTrue(try store.read().isEmpty)
        var records = (0..<22).map { _ in sampleRun() }
        var a = ProbeStep(target: .payload(16)).attempt(at: Date())
        a.receivedBytes = 171; a.outcome = "transportError"
        records[0].attempts = [a]
        records[1].state = "completed"
        try store.write(records)
        let loaded = try store.loadInterrupted()
        XCTAssertEqual(loaded.count, 20)
        XCTAssertEqual(loaded[0].state, "interrupted")
        XCTAssertEqual(loaded[1].state, "completed")
        XCTAssertEqual(loaded[0].attempts.first?.receivedBytes, 171)
        XCTAssertEqual(try store.read()[0].state, "interrupted")
        try store.clear()
        XCTAssertTrue(try store.read().isEmpty)
    }

    func testCorruptHistoryIsNotReplacedByEmptyList() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let store = ProbeHistory(directory: dir)
        try store.write([sampleRun()])
        let f = dir.appendingPathComponent("runs-v1.json")
        let bytes = Data("truncated".utf8)
        try bytes.write(to: f)
        XCTAssertThrowsError(try store.loadInterrupted())
        XCTAssertEqual(try Data(contentsOf: f), bytes)
    }

    func testTwoNetworksAndPartialPayloadHaveDistinctEvidence() throws {
        var wifi = sampleRun(.wifi), cell = sampleRun(.cellular)
        let d = Date(timeIntervalSince1970: 1735689600.125)
        var a = ProbeStep(target: .config, pair: 1).attempt(at: d)
        a.outcome = "ok"; a.durationMs = 12; a.status = 200
        var metric = ProbeMetric(); metric.reused = true; a.metrics = [metric]
        var control = ProbeStep(target: .shop, pair: 1).attempt(at: d)
        control.outcome = "transportError"; control.errors = [.init(domain: NSURLErrorDomain, code: -1006)]
        var payload = ProbeStep(target: .payload(1)).attempt(at: d)
        payload.outcome = "sizeMismatch"; payload.receivedBytes = 183
        var skip = ProbeStep(target: .payload(16)).attempt(at: d)
        skip.outcome = "skipped"
        wifi.attempts = [a, control]; cell.attempts = [payload, skip]
        let txt = try ProbeReport.text([wifi, cell])
        for x in ["Режим: Wi-Fi", "Режим: Мобильная", "Расхождение пары 1", "183 Б", "имя хоста / DNS", "0/0 | 1 | 0 | нет", "2025-01-01T00:00:00.125Z"] {
            XCTAssertTrue(txt.contains(x), x)
        }
        let lines = txt.components(separatedBy: "\nJSONL\n")[1].split(separator: "\n")
        XCTAssertEqual(lines.count, 6)
        XCTAssertTrue(txt.contains(#""dnsMs":null"#))
        XCTAssertTrue(txt.contains(#""reused":true"#))
        for l in lines { XCTAssertNoThrow(try JSONSerialization.jsonObject(with: Data(l.utf8))) }
    }

    func testLegacyWiFiRemainsReadableAndNewManualModeRoundTrips() throws {
        let v1 = #"{"schema":1,"id":"00000000-0000-0000-0000-000000000001","appVersion":"1.0","osVersion":"18","startedUTC":"2025-01-01T00:00:00Z","offsetSeconds":0,"mode":"wifi","state":"completed","paths":[],"attempts":[]}"#
        let legacy = try JSONDecoder().decode(ProbeRecord.self, from: Data(v1.utf8))
        XCTAssertEqual(legacy.mode, .wifi)
        XCTAssertTrue(ProbeMode.allCases.contains(.wifiVPN)) // The manual picker reads allCases.
        var new = sampleRun(.wifiVPN)
        var a = ProbeStep(target: .diag).attempt(at: Date())
        a.outcome = "ok"
        new.attempts = [a]
        let roundTrip = try JSONDecoder().decode(ProbeRecord.self, from: JSONEncoder().encode(new))
        XCTAssertEqual(roundTrip.mode, .wifiVPN)
        let text = try ProbeReport.text([legacy, roundTrip])
        XCTAssertTrue(text.contains("Режим: Wi-Fi с VPN"))
        XCTAssertTrue(text.contains(#""mode":"wifiVPN""#))
        XCTAssertTrue(text.contains(#""mode":"wifi""#))
    }

    func testRunStopsDoNotCountAsCompletedOrDisagreeWithAControl() throws {
        var record = sampleRun(.wifiVPN)
        let d = Date(timeIntervalSince1970: 1735689600.125)
        record.state = "timeBudget"
        func attempt(_ target: ProbeTarget, _ outcome: String, pair: Int? = nil, bytes: Int = 0) -> ProbeAttempt {
            var a = ProbeStep(target: target, pair: pair).attempt(at: d)
            a.outcome = outcome; a.receivedBytes = bytes; a.durationMs = 10
            return a
        }
        var skip = attempt(.payload(64), "skipped")
        skip.reason = "twoSmallTransportFailures"
        record.attempts = [
            attempt(.config, "background", pair: 1), attempt(.shop, "ok", pair: 1),
            attempt(.config, "timeBudget", pair: 2, bytes: 42), attempt(.shop, "ok", pair: 2),
            attempt(.config, "timeout", pair: 3), attempt(.shop, "ok", pair: 3),
            attempt(.config, "ok"), skip,
        ]
        let text = try ProbeReport.text([record])
        XCTAssertTrue(text.contains("/api/config | 1/2 | 0 | 2 | 10/10"))
        XCTAssertTrue(text.contains("0/0 | 1 | 0 | нет"))
        XCTAssertTrue(text.contains("Остановлена при уходе из приложения, получено 0 Б"))
        XCTAssertTrue(text.contains("Истекло время проверки, получено 42 Б"))
        XCTAssertTrue(text.contains("Пропущена: две неудачные пробы с малым размером ответа"))
        XCTAssertTrue(text.contains("Расхождение пары 3"))
        XCTAssertFalse(text.contains("Расхождение пары 1"))
        XCTAssertFalse(text.contains("Расхождение пары 2"))
        XCTAssertTrue(text.contains(#""outcome":"background""#))
        XCTAssertTrue(text.contains(#""outcome":"timeBudget""#))
    }

    func testOnlyChosenMetadataCanReachTheReport() throws {
        let secret = "Authorization: Bearer should-never-leave"
        var record = sampleRun(.cellularVPN, secret)
        XCTAssertNil(record.carrier)
        XCTAssertEqual(record.region, "Латвия")
        // A service report may include other fields. Only allowlisted fields are decoded.
        let raw = Data(#"{"version":"f03ab1","Authorization":"secret-value","SSID":"private-ssid","local_ip":"10.0.0.1","uptime_s":12}"#.utf8)
        var a = ProbeStep(target: .diag).attempt(at: Date())
        a.diagnostic = ProbePlan.diagnostic(raw, receivedBytes: raw.count)
        record.attempts = [a]
        let t = try ProbeReport.text([record])
        for s in [secret, "secret-value", "SSID", "private-ssid", "local_ip", "10.0.0.1"] {
            XCTAssertFalse(t.contains(s), s)
        }
        XCTAssertTrue(t.contains("f03ab1"))
    }
}
