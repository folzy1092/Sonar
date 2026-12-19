import Foundation
import XCTest
@testable import SonarProbe

final class ProbeCoreTests: XCTestCase {
    func testPlanUsesOnlyApprovedOriginsAndSmallParallelGroups() {
        let p = ProbePlan.groups
        XCTAssertTrue(p.allSatisfy { (1...2).contains($0.count) })
        let rows = p.flatMap { $0 }
        XCTAssertEqual(Set(rows.map { $0.target.host }), Set(["try-sonar.ru","p5k.try-sonar.ru","alone-shop.n5.host.rooni.dev","217.60.245.201"]))
        XCTAssertEqual(rows.compactMap { $0.target.expected }, [1,1,16,16,64,64,256,256,1024,1024].map { $0 * 1024 })
        XCTAssertEqual(rows.filter { $0.target.tcp }.map { $0.target.port }, [5007,5009])
        XCTAssertEqual(rows.filter { $0.target == .config }.count, 3)
        XCTAssertTrue(p[1].allSatisfy(\.fresh)); XCTAssertFalse(p[2].contains(where: \.fresh))
        XCTAssertEqual(p.first?.first?.target,.diag); XCTAssertEqual(p.last?.first?.target,.diag)
    }
    func testClassifyStatusAndExactDecodedLength() {
        let step = ProbeStep(target: .payload(1))
        var a = step.attempt(at: Date()); a.status = 200; a.receivedBytes = 1024
        XCTAssertEqual(ProbePlan.httpResult(a, target: step.target), "ok")
        a.receivedBytes -= 1
        XCTAssertEqual(ProbePlan.httpResult(a, target: step.target), "sizeMismatch")
        for (code,target,classification) in [(302,ProbeTarget.access,"accessResponse"), (403,.access,"accessResponse"),
            (302,.shop,"redirect"),(403,.shop,"httpError"),(429,.payload(1),"httpError"),(503,.config,"httpError")] {
            a.status = code; XCTAssertEqual(ProbePlan.httpResult(a,target: target), classification)
        }
    }
    func testProtocolLabelsKeepHTTP11WithoutAcceptingArbitraryText() {
        for s in ["http/1.1","h2","h3","h3-29"] { XCTAssertEqual(ProbePlan.protocolLabel(s),s) }
        XCTAssertNil(ProbePlan.protocolLabel(nil)); XCTAssertNil(ProbePlan.protocolLabel("X secret: token"))
    }
    func testBoundedBudgetCountsOnlyAcceptedData() {
        var b = ProbeByteBudget(limit: 100)
        XCTAssertEqual(b.take(32),32); XCTAssertEqual(b.take(90),68); XCTAssertTrue(b.exhausted)
        XCTAssertEqual(b.take(1),0); XCTAssertEqual(b.accepted,100)
    }
    func testOnlyAllowlistedDiagnosticFields() throws {
        let raw = Data(#"{"version":"123abcd","uptime_s":12,"loop_lag":{"p95_ms":1,"ignore":"PRIVATE"},"rss_mb":22,"requests_per_min":1,"secret":"token-DO-NOT-EXPORT"}"#.utf8)
        let result = try XCTUnwrap(ProbePlan.diagnostic(raw, receivedBytes: raw.count))
        let encoded = String(decoding: try JSONEncoder().encode(result), as: UTF8.self)
        XCTAssertFalse(encoded.contains("PRIVATE")); XCTAssertFalse(encoded.contains("DO-NOT")); XCTAssertEqual(result.loop_lag?.p95_ms,1)
        let unsafe = Data(#"{"version":"token-secret"}"#.utf8)
        XCTAssertNil(ProbePlan.diagnostic(unsafe, receivedBytes: unsafe.count)?.version)
        XCTAssertNil(ProbePlan.milliseconds(nil,Date()))
    }
    func testDiagnosticsRequireWholeBoundedBodyNotValidJSONPrefix() {
        let json = Data(#"{"version":"abcdef","uptime_s":12}"#.utf8)
        let limit = ProbePlan.maxDiagnosticBytes
        XCTAssertEqual(ProbePlan.diagnostic(json, receivedBytes: json.count)?.version, "abcdef")
        XCTAssertNil(ProbePlan.diagnostic(json, receivedBytes: json.count + limit))
        let exactLimit = json + Data(repeating: 32, count: limit - json.count)
        XCTAssertEqual(ProbePlan.diagnostic(exactLimit, receivedBytes: exactLimit.count)?.uptime_s, 12)
        let aboveLimit = exactLimit + Data([32])
        XCTAssertNil(ProbePlan.diagnostic(aboveLimit, receivedBytes: aboveLimit.count))
    }
}

private final class SimulatedTransport: ProbeRunning {
    var stopped: String?
    var calls: [ProbeStep] = []
    var closeCount = 0
    var fill: (ProbeStep, inout ProbeAttempt) -> Void = { _,a in a.outcome = "ok"; a.status = 200 }
    func perform(_ step: ProbeStep, done: @escaping (ProbeAttempt) -> Void) {
        calls.append(step); var a = step.attempt(at: Date(timeIntervalSince1970: 42)); fill(step,&a); done(a)
    }
    func stop(_ reason: String) { stopped = reason }
    func close() { closeCount += 1 }
}
final class ProbeEngineTests: XCTestCase {
    @MainActor private func setup(_ transport: SimulatedTransport) -> ProbeEngine {
        ProbeEngine(transport: transport, defaults: UserDefaults(suiteName: UUID().uuidString)!, now: {Date(timeIntervalSince1970: 400)})
    }
    @MainActor func test429StopsOnlyPayloadAndKeepsEvidence() async {
        let t = SimulatedTransport()
        t.fill = { s,a in
            a.outcome = "ok"; a.status = 200
            if s.target.expected != nil { a.status = 429; a.retryAfter = "60"; a.outcome = "httpError" }
        }
        let e = setup(t); var rows: [ProbeAttempt] = []
        let state = await e.run { rows.append($0) }
        XCTAssertEqual(state,"completed"); XCTAssertEqual(t.calls.filter { $0.target.expected != nil }.count,1)
        XCTAssertEqual(rows.filter { $0.outcome == "skipped" }.count,9)
        XCTAssertEqual(rows.filter { $0.target == "shop" }.count,4); XCTAssertEqual(rows.last?.target,"diag")
        XCTAssertEqual(Set(rows.map(\.id)).count,rows.count)
    }
    @MainActor func testSmallFailuresSkipLargeTransfers() async {
        let t = SimulatedTransport()
        t.fill = { s,a in a.outcome = s.target.expected != nil ? "transportError" : "ok" }
        let e = setup(t); var skips = 0
        _ = await e.run { if $0.reason == "twoSmallTransportFailures" { skips += 1 } }
        XCTAssertEqual(skips,6); XCTAssertFalse(t.calls.contains { ($0.target.expected ?? 0) >= 65536 })
    }
    @MainActor func testPathChangeStopsFutureWork() async {
        let t = SimulatedTransport(), e = setup(t)
        var rows: [ProbeAttempt] = []
        let state = await e.run { a in rows.append(a); e.stop("pathChanged") }
        XCTAssertEqual(state,"pathChanged"); XCTAssertEqual(rows.count,1); XCTAssertEqual(t.closeCount,1)
        XCTAssertTrue(e.progress.isEmpty)
    }
}
