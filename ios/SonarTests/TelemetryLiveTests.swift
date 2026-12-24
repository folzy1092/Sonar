import Foundation
import XCTest
@testable import Sonar

// Когда сводка копится и шлётся (RELEASE_1.0 §Д) — порт правил `telemetry.svelte.ts`: копим только при включённой
// настройке и входе в аккаунт; выключили — стереть сразу (один раз на переход); офлайн — копим, не шлём;
// 2xx / 400 / 413 / 422 — день стереть, 401 / 429 / 5xx / сеть — оставить.

private final class Wire: @unchecked Sendable {
    private let lock = NSLock()
    private var all: [SummaryBody] = []
    private var failure: APIError?

    var bodies: [SummaryBody] {
        lock.lock()
        defer { lock.unlock() }
        return all
    }

    func fail(with error: APIError?) {
        lock.lock()
        failure = error
        lock.unlock()
    }

    func send(_ body: SummaryBody) throws {
        lock.lock()
        all.append(body)
        let error = failure
        lock.unlock()
        if let error { throw error }
    }
}

@MainActor
private final class Env {
    var enabled = true
    var signedIn = true
    var offline = false
    var now: Date
    var ended: [APIError] = []
    let wire = Wire()
    let file = tempDirectory().appendingPathComponent("daily.json")

    init() {
        now = Env.date(13)
    }

    static func date(_ day: Int) -> Date {
        Calendar.current.date(from: DateComponents(year: 2026, month: 12, day: day, hour: 12)) ?? Date()
    }

    func make() -> TelemetryLive {
        let wire = wire
        return TelemetryLive(
            file: file,
            enabled: { [unowned self] in self.enabled },
            signedIn: { [unowned self] in self.signedIn },
            offline: { [unowned self] in self.offline },
            now: { [unowned self] in self.now },
            version: "0.6.0",
            send: { body in try wire.send(body) },
            sessionEnded: { [unowned self] in self.ended.append($0) }
        )
    }
}

@MainActor
final class TelemetryLiveTests: XCTestCase {
    private func ended(_ listened: Int = 10_000) -> DailySummary.TrackInput {
        DailySummary.TrackInput(mode: "own", ref: "sc:1", listenedMs: listened, durationMs: 200_000, skipped: true, bpm: nil, key: nil, genre: nil)
    }

    private let stat = TransitionStat(kind: "bass", lenSec: 8, beatmatch: true, bpmA: 120, bpmB: 124, keyA: 21, keyB: 3, shift: 0)

    func testCollectsOnlyWhenEnabledAndSignedIn() {
        let env = Env()
        let live = env.make()
        env.enabled = false
        live.mixServed(mode: "own")
        XCTAssertNil(live.store, "настройка выключена — ничего не копим")
        env.enabled = true
        env.signedIn = false
        live.mixEnded(ended())
        live.blendFallback(stat)
        XCTAssertNil(live.store, "без аккаунта Sonar — ничего не копим")
        env.signedIn = true
        live.mixServed(mode: "own")
        XCTAssertEqual(live.store?["2026-12-13"]?.modes["own"]?.served, 1)
    }

    func testOfflineStillCollects() {
        let env = Env()
        env.offline = true
        let live = env.make()
        live.mixEnded(ended())
        XCTAssertEqual(live.store?["2026-12-13"]?.tracks.count, 1)
    }

    func testSaveWritesFileAndNewInstanceReadsIt() {
        let env = Env()
        let live = env.make()
        live.mixServed(mode: "own", n: 3)
        live.saveNow()
        XCTAssertTrue(FileManager.default.fileExists(atPath: env.file.path))
        let again = env.make()
        again.mixServed(mode: "own")
        XCTAssertEqual(again.store?["2026-12-13"]?.modes["own"]?.served, 4, "накопленное переживает перезапуск")
    }

    func testWipeErasesMemoryAndFile() {
        let env = Env()
        let live = env.make()
        live.mixServed(mode: "own")
        live.saveNow()
        live.wipe()
        XCTAssertEqual(live.store, [:])
        XCTAssertFalse(FileManager.default.fileExists(atPath: env.file.path))
    }

    func testTurningSettingOffWipesOnceOnTransition() {
        let env = Env()
        let live = env.make()
        live.checkEnabled() // включено: ничего не стираем
        live.mixServed(mode: "own")
        live.saveNow()
        XCTAssertNotNil(live.store?["2026-12-13"])
        env.enabled = false
        live.checkEnabled()
        XCTAssertEqual(live.store, [:], "выключили — стёрто сразу")
        XCTAssertFalse(FileManager.default.fileExists(atPath: env.file.path))
        // повторные проверки при выключенной настройке не стирают заново
        try? Data("{}".utf8).write(to: env.file)
        live.checkEnabled()
        XCTAssertTrue(FileManager.default.fileExists(atPath: env.file.path))
        // включили и снова выключили — опять стирается
        env.enabled = true
        live.checkEnabled()
        env.enabled = false
        live.checkEnabled()
        XCTAssertFalse(FileManager.default.fileExists(atPath: env.file.path))
    }

    func testSendTimerStartsOnlyOnTransitionToReady() {
        let env = Env()
        let live = env.make()
        live.checkReady()
        let first = live.startTask
        XCTAssertNotNil(first, "слать можно — проверка через ~30 с")
        live.checkReady()
        XCTAssertTrue(live.startTask == first, "другие смены настроек таймер не перезапускают")
        env.offline = true
        live.checkReady()
        XCTAssertNil(live.startTask, "офлайн — не шлём")
        env.offline = false
        live.checkReady()
        XCTAssertNotNil(live.startTask, "вышли из офлайна — снова через ~30 с")
        env.signedIn = false
        live.checkReady()
        XCTAssertNil(live.startTask)
        env.signedIn = true
        env.enabled = false
        live.checkReady()
        XCTAssertNil(live.startTask)
        env.enabled = true
        live.checkReady()
        XCTAssertNotNil(live.startTask, "вошли / включили — снова")
        live.startTask?.cancel()
    }

    func testRatingIsAddedToMatchingBlendRecord() {
        let env = Env()
        let live = env.make()
        let done = BlendDone(from: "sc:1", to: "ym:2", kind: .bass, stat: stat)
        live.blendDone(done)
        live.blendRated(BlendDone(from: "sc:1", to: "ym:9", kind: .bass), score: 1)
        XCTAssertNil(live.store?["2026-12-13"]?.blend.first?.rating, "чужой переход")
        live.blendRated(done, score: -1)
        XCTAssertEqual(live.store?["2026-12-13"]?.blend.first?.rating, -1)
        XCTAssertEqual(live.store?["2026-12-13"]?.blend.first?.fallback, false)
        live.blendFallback(stat)
        XCTAssertEqual(live.store?["2026-12-13"]?.blend.last?.fallback, true)
    }

    func testBlendClockDiagnosticUsesTheSameConsentAndNeverSerializesTheTrackReferences() throws {
        let env = Env()
        let live = env.make()
        var measured = stat
        measured.bClockStall = true
        let done = BlendDone(from: "sc:syntheticA", to: "ym:syntheticB", kind: .bass, stat: measured)

        env.enabled = false
        live.blendDone(done)
        env.enabled = true
        env.signedIn = false
        live.blendDone(done)
        XCTAssertNil(live.store)
        env.signedIn = true
        live.blendDone(done)
        live.blendFallback(measured)
        live.saveNow()  // обычная запись отложена, тест намеренно проверяет файл сразу
        let disk = try Data(contentsOf: env.file)
        XCTAssertFalse(String(decoding: disk, as: UTF8.self).contains("synthetic"))
        let roundTrip = try XCTUnwrap(DailySummary.parseStore(disk)["2026-12-13"]?.blend)
        XCTAssertEqual(roundTrip.map(\.bClockStall), [true, nil])
        XCTAssertEqual(roundTrip.map(\.fallback), [false, true])
    }

    func testBlendDiagnosticsOnNewAndOldServerKeepTheOriginalSummary() async throws {
        var measured = stat
        measured.bClockStall = false
        let entry = DailySummary.blendEntry(measured, fallback: false)
        let body = SummaryBody(appVersion: "1.1.0", day: "2026-12-12", blend: [entry])
        let diag = "POST /telemetry/daily/blend-diagnostics"
        let legacy = "POST /telemetry/daily"
        let base = URL(string: "https://sonar.example/api")!

        let new = FakeAPI()
        new.on(diag, 204, "")
        try await TelemetryLive.sendSummary(body, client: APIClient(base: base, fetch: new.fetch))
        XCTAssertEqual(new.count(diag), 1)
        XCTAssertEqual(new.count(legacy), 0)
        XCTAssertEqual(new.body(diag), try JSONValue(data: APIClient.encoder.encode(body)))

        let old = FakeAPI()  // неизвестный путь отдаёт именно JSON-ошибку Sonar `not_found`
        old.on(legacy, 204, "")
        try await TelemetryLive.sendSummary(body, client: APIClient(base: base, fetch: old.fetch))
        XCTAssertEqual(old.count(diag), 1)
        XCTAssertEqual(old.count(legacy), 1)
        XCTAssertEqual(old.body(legacy), try JSONValue(data: APIClient.encoder.encode(body.withoutBlendDiagnostics())))
        guard case let .object(legacyBody)? = old.body(legacy), case let .array(blends)? = legacyBody["blend"],
              case let .object(row)? = blends.first else { return XCTFail("нет строки сводки") }
        XCTAssertNil(row["b_clock_stall"])
        XCTAssertEqual(row["fallback"], .bool(false))

        let knownLegacy = FakeAPI()
        knownLegacy.on(legacy, 204, "")
        try await TelemetryLive.sendSummary(body.withoutBlendDiagnostics(), client: APIClient(base: base, fetch: knownLegacy.fetch))
        XCTAssertEqual(knownLegacy.count(diag), 0)
        XCTAssertEqual(knownLegacy.count(legacy), 1)
    }

    func testBlendDiagnosticsNeverRetriesAsLegacyAfterAnAmbiguousResponse() async {
        var measured = stat
        measured.bClockStall = true
        let entry = DailySummary.blendEntry(measured, fallback: false)
        let body = SummaryBody(appVersion: "1.1.0", day: "2026-12-12", blend: [entry])
        let diag = "POST /telemetry/daily/blend-diagnostics"
        let legacy = "POST /telemetry/daily"
        let base = URL(string: "https://sonar.example/api")!
        for status in [404, 502, 0] {
            let api = FakeAPI()
            api.on(diag, status == 0 ? 204 : status, "<html>Unknown</html>")
            let client = APIClient(base: base, fetch: { request in
                let response = try await api.fetch(request)
                if status == 0 { throw URLError(.timedOut) }  // мог потеряться ответ уже после записи
                return response
            })
            do {
                try await TelemetryLive.sendSummary(body, client: client)
                XCTFail("Сводка не должна считаться доставленной: \(status)")
            } catch {
                XCTAssertEqual(api.count(diag), 1)
                XCTAssertEqual(api.count(legacy), 0, "Нельзя посылать старый вариант при неопределённом исходе")
            }
        }
    }

    func testDeliveryRechecksConsentBeforeNextDay() async {
        @MainActor final class Session {
            weak var live: TelemetryLive?
            var days: [String] = []
            func revoke(_ day: String) {
                days.append(day)
                live?.wipe()
            }
        }
        let session = Session()
        let env = Env()
        let live = TelemetryLive(file: env.file, enabled: { true }, signedIn: { true },
                                 offline: { false }, now: { env.now }, version: "test",
                                 send: { body in await session.revoke(body.day) }, sessionEnded: { _ in })
        session.live = live
        for day in [10, 11] {
            env.now = Env.date(day)
            live.mixServed(mode: "own")
        }
        env.now = Env.date(12)
        await live.flush()
        XCTAssertEqual(session.days, ["2026-12-10"])
        XCTAssertTrue(live.store?.isEmpty == true)
        XCTAssertFalse(FileManager.default.fileExists(atPath: env.file.path))
    }

    func testFlushSendsFinishedDaysAndKeepsToday() async {
        let env = Env()
        let live = env.make()
        env.now = Env.date(12)
        live.mixServed(mode: "own")
        env.now = Env.date(13)
        live.mixServed(mode: "own")
        await live.flush()
        XCTAssertEqual(env.wire.bodies.map(\.day), ["2026-12-12"])
        XCTAssertEqual(env.wire.bodies.first?.appVersion, "0.6.0")
        XCTAssertNil(live.store?["2026-12-12"], "принят — стёрт")
        XCTAssertNotNil(live.store?["2026-12-13"], "сегодняшний — копится дальше")
        await live.flush()
        XCTAssertEqual(env.wire.bodies.count, 1, "второй раз то же не шлём")
    }

    func testOfflineKeepsDaysAndSendsNothing() async {
        let env = Env()
        let live = env.make()
        env.now = Env.date(12)
        live.mixServed(mode: "own")
        env.now = Env.date(13)
        env.offline = true
        await live.flush()
        XCTAssertTrue(env.wire.bodies.isEmpty)
        XCTAssertNotNil(live.store?["2026-12-12"])
        env.offline = false
        await live.flush()
        XCTAssertEqual(env.wire.bodies.count, 1)
    }

    func testDisabledOrSignedOutSendsNothing() async {
        let env = Env()
        let live = env.make()
        env.now = Env.date(12)
        live.mixServed(mode: "own")
        env.now = Env.date(13)
        env.signedIn = false
        await live.flush()
        env.signedIn = true
        env.enabled = false
        await live.flush()
        XCTAssertTrue(env.wire.bodies.isEmpty)
    }

    func testDroppedStatusesEraseTheDay() async {
        for status in [400, 413, 422] {
            let env = Env()
            let live = env.make()
            env.now = Env.date(12)
            live.mixServed(mode: "own")
            env.now = Env.date(13)
            env.wire.fail(with: APIError(status: status, code: "x", message: "x"))
            await live.flush()
            XCTAssertEqual(env.wire.bodies.count, 1, "\(status)")
            XCTAssertNil(live.store?["2026-12-12"], "\(status): сводку выбросили")
            XCTAssertTrue(env.ended.isEmpty)
        }
    }

    func testRetryableErrorsKeepTheDay() async {
        let errors = [
            APIError(status: 429, code: "too_many", message: "x"),
            APIError(status: 500, code: "http_500", message: "x"),
            APIError(status: 0, code: "network", message: "x"),
        ]
        for error in errors {
            let env = Env()
            let live = env.make()
            env.now = Env.date(12)
            live.mixServed(mode: "own")
            env.now = Env.date(13)
            env.wire.fail(with: error)
            await live.flush()
            XCTAssertNotNil(live.store?["2026-12-12"], "\(error.status): день остаётся на потом")
            XCTAssertTrue(env.ended.isEmpty)
        }
    }

    func testUnauthorizedKeepsDayAndEndsSession() async {
        let env = Env()
        let live = env.make()
        env.now = Env.date(12)
        live.mixServed(mode: "own")
        env.now = Env.date(13)
        env.wire.fail(with: APIError(status: 401, code: "unauthorized", message: "x"))
        await live.flush()
        XCTAssertNotNil(live.store?["2026-12-12"])
        XCTAssertEqual(env.ended.map(\.status), [401])
    }
}
