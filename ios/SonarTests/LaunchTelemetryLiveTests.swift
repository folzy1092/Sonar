import Foundation
import XCTest
@testable import Sonar

/// Жизненный цикл статистики запусков (`LaunchTelemetryLive`): файлы, согласие, отправка — на настоящей папке во временном
/// каталоге; сеть, часы, согласие и вход подменяются через `init`. Правила очереди сами — в `LaunchTelemetryTests`.
@MainActor
final class LaunchTelemetryLiveTests: XCTestCase {
    private typealias LT = LaunchTelemetry

    private let start: Int64 = 2_000_000_000_000

    /// Стенд: общие подмены для одного или нескольких «запусков» на одной папке.
    @MainActor
    private final class Rig {
        let directory: URL
        var consent = true
        var signedIn = true
        var offline = false
        var background = false
        var time: Int64
        var build: String? = "1442"
        var crash: PreviousLaunchCrash?
        var sent: [[LT.Event]] = []
        var sendStatus = 200
        var onSend: (@MainActor () -> Void)?
        var endedSessions = 0
        private let ids = IDSource()

        init(directory: URL, time: Int64) {
            self.directory = directory
            self.time = time
        }

        func record(_ batch: LT.Batch) throws {
            sent.append(batch.events)
            onSend?()
            guard !(200..<300).contains(sendStatus) else { return }
            throw APIError(status: sendStatus, code: sendStatus == 0 ? "network" : "http", message: "тест")
        }

        func make() -> LaunchTelemetryLive {
            let ids = self.ids
            return LaunchTelemetryLive(
                directory: directory,
                consent: { [unowned self] in consent },
                signedIn: { [unowned self] in signedIn },
                offline: { [unowned self] in offline },
                now: { [unowned self] in time },
                makeID: { ids.next() },
                metadata: { [unowned self] in
                    build.flatMap {
                        LT.metadata(shortVersion: "1.0.1", bundleVersion: $0, channel: "release", osMajor: 18, machine: "iPhone16,1")
                    }
                },
                previousCrash: { [unowned self] in crash },
                send: { [unowned self] batch in try await self.record(batch) },
                sessionEnded: { [unowned self] _ in endedSessions += 1 },
                isBackground: { [unowned self] in background })
        }

        func queueFile() -> LT.Queue? {
            let data = try? Data(contentsOf: directory.appendingPathComponent(LaunchTelemetryLive.queueName))
            return data.map { LT.parseQueue($0, consent: true, now: time) }
        }

        func markerFile() -> LT.Marker? {
            LT.decodeMarker(try? Data(contentsOf: directory.appendingPathComponent(LaunchTelemetryLive.markerName)))
        }

        func exists(_ name: String) -> Bool {
            FileManager.default.fileExists(atPath: directory.appendingPathComponent(name).path)
        }
    }

    /// Идентификаторы UUID v4 по порядку; `makeID` у `LaunchTelemetryLive` — `@Sendable`, поэтому замок.
    private final class IDSource: @unchecked Sendable {
        private let lock = NSLock()
        private var counter = 0

        func next() -> String {
            lock.lock()
            defer { lock.unlock() }
            counter += 1
            return String(format: "00000000-0000-4000-8000-%012d", counter)
        }
    }

    private func makeRig() throws -> Rig {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("launch-telemetry-\(UUID().uuidString)", isDirectory: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: directory) }
        return Rig(directory: directory, time: start)
    }

    // MARK: - Запуск

    func testStartSavesQueueBeforeMarkerSoMarkerNeverPointsAtMissingStart() throws {
        let rig = try makeRig()
        let live = rig.make()
        live.start()
        let marker = try XCTUnwrap(rig.markerFile())
        let saved = try XCTUnwrap(rig.queueFile(), "очередь записана")
        XCTAssertTrue(saved.events.contains { $0.kind == .start && $0.observation_id == marker.observation_id },
                      "маркер указывает на старт, который уже лежит в сохранённой очереди")
        XCTAssertEqual(marker.started_at, start)
        XCTAssertNil(marker.outcome)
        XCTAssertEqual(live.current?.observation_id, marker.observation_id)
    }

    func testNoConsentOrLocalBuildCollectsNothing() throws {
        let rig = try makeRig()
        rig.consent = false
        let off = rig.make()
        off.start()
        XCTAssertNil(off.current)
        XCTAssertFalse(rig.exists(LaunchTelemetryLive.queueName))
        XCTAssertFalse(rig.exists(LaunchTelemetryLive.markerName))

        let local = try makeRig()
        local.build = "1"
        let live = local.make()
        live.start()
        XCTAssertNil(live.current)
        XCTAssertFalse(local.exists(LaunchTelemetryLive.queueName))
        XCTAssertFalse(local.exists(LaunchTelemetryLive.markerName))
    }

    func testRevokingConsentErasesQueueAndMarker() throws {
        let rig = try makeRig()
        let live = rig.make()
        live.start()
        XCTAssertTrue(rig.exists(LaunchTelemetryLive.queueName))
        XCTAssertTrue(rig.exists(LaunchTelemetryLive.markerName))
        rig.consent = false
        live.consentChanged()
        XCTAssertFalse(rig.exists(LaunchTelemetryLive.queueName))
        XCTAssertFalse(rig.exists(LaunchTelemetryLive.markerName))
        XCTAssertEqual(live.queue, LT.Queue())
        XCTAssertNil(live.current)
        live.markClean()
        XCTAssertFalse(rig.exists(LaunchTelemetryLive.markerName), "после отзыва маркер не воскресает")
        // включили снова — новое наблюдение с чистого листа
        rig.consent = true
        live.consentChanged()
        XCTAssertEqual(rig.queueFile()?.events.count, 1)
        XCTAssertNotNil(rig.markerFile())
    }

    // MARK: - Исход прошлого запуска

    func testCleanMarkIsWrittenAndClearedOnReturn() throws {
        let rig = try makeRig()
        let live = rig.make()
        live.start()
        rig.time += 5_000
        live.markClean()
        XCTAssertEqual(rig.markerFile()?.outcome, "clean")
        XCTAssertEqual(rig.markerFile()?.outcome_at, start + 5_000)
        rig.time += 1_000
        live.markClean()
        XCTAssertEqual(rig.markerFile()?.outcome_at, start + 5_000, "повторный уход в фон время не сдвигает")
        live.clearClean()
        XCTAssertNil(rig.markerFile()?.outcome)
        XCTAssertNil(rig.markerFile()?.outcome_at)
    }

    func testNextLaunchClosesPreviousAsCleanOnlyIfMarked() throws {
        let rig = try makeRig()
        let first = rig.make()
        first.start()
        let firstID = try XCTUnwrap(first.current?.observation_id)
        rig.time += 10_000
        first.markClean()

        rig.time += 60_000
        let second = rig.make()
        second.start()
        let events = try XCTUnwrap(rig.queueFile()).events
        XCTAssertEqual(events.filter { $0.observation_id == firstID }.map(\.kind), [.start, .clean])
        XCTAssertEqual(events.filter { $0.kind == .start }.count, 2)

        // второй запуск ушёл без пометки (убит системой) — исхода нет, наблюдение остаётся открытым
        let secondID = try XCTUnwrap(second.current?.observation_id)
        rig.time += 60_000
        let third = rig.make()
        third.start()
        let after = try XCTUnwrap(rig.queueFile())
        XCTAssertEqual(after.events.filter { $0.observation_id == secondID }.map(\.kind), [.start])
        XCTAssertTrue(after.open.contains { $0.observation_id == secondID })
    }

    func testCrashMarkerBeatsCleanMark() throws {
        let rig = try makeRig()
        let first = rig.make()
        first.start()
        let firstID = try XCTUnwrap(first.current?.observation_id)
        first.markClean()
        var marker = CrashMarker()
        marker.signal = 11
        rig.crash = PreviousLaunchCrash(marker: marker, stack: [])
        rig.time += 30_000
        rig.make().start()
        let outcome = try XCTUnwrap(rig.queueFile()).events.first { $0.observation_id == firstID && $0.kind != .start }
        XCTAssertEqual(outcome?.kind, .crash)
        XCTAssertEqual(outcome?.category, .native)
    }

    func testBackgroundLaunchIsMarkedCleanAtOnce() throws {
        let rig = try makeRig()
        rig.background = true
        let live = rig.make()
        live.start()
        XCTAssertEqual(rig.markerFile()?.outcome, "clean")
        XCTAssertEqual(rig.markerFile()?.outcome_at, start)
        // вернулись на экран — пометка снята, как у обычного запуска
        live.clearClean()
        XCTAssertNil(rig.markerFile()?.outcome)
    }

    func testBackgroundLaunchStillLosesToCrashMarker() throws {
        let rig = try makeRig()
        rig.background = true
        let first = rig.make()
        first.start()
        let firstID = try XCTUnwrap(first.current?.observation_id)
        var marker = CrashMarker()
        marker.exceptionName = "NSRangeException"
        rig.crash = PreviousLaunchCrash(marker: marker, stack: [])
        rig.time += 5_000
        rig.background = false
        rig.make().start()
        let outcome = try XCTUnwrap(rig.queueFile()).events.first { $0.observation_id == firstID && $0.kind != .start }
        XCTAssertEqual(outcome?.kind, .crash)
        XCTAssertEqual(outcome?.category, .managed)
    }

    // MARK: - Отправка

    private func flushed(status: Int, mutate: (Rig) -> Void = { _ in }) async throws -> (Rig, LaunchTelemetryLive) {
        let rig = try makeRig()
        let live = rig.make()
        live.start()
        rig.sendStatus = status
        mutate(rig)
        await live.flush()
        return (rig, live)
    }

    func testBatchIsDroppedAfterSuccessAndAfterPermanentRejection() async throws {
        for status in [200, 204, 400, 413, 422] {
            let (rig, live) = try await flushed(status: status)
            XCTAssertEqual(rig.sent.count, 1, "\(status)")
            XCTAssertTrue(live.queue.events.isEmpty, "\(status): пачка снята")
            XCTAssertEqual(rig.queueFile()?.events.count, 0, "\(status): и на диске")
        }
    }

    func testBatchIsKeptAfterServerOrNetworkFailure() async throws {
        for status in [0, 429, 500, 503] {
            let (rig, live) = try await flushed(status: status)
            XCTAssertEqual(rig.sent.count, 1, "\(status)")
            XCTAssertEqual(live.queue.events.count, 1, "\(status): пачка остаётся до следующей попытки")
        }
    }

    func testEndedSessionIsReportedAndBatchKept() async throws {
        let (rig, live) = try await flushed(status: 401)
        XCTAssertEqual(rig.endedSessions, 1)
        XCTAssertEqual(live.queue.events.count, 1)
    }

    func testNothingIsSentWithoutConsentLoginOrOnline() async throws {
        for variant in 0..<2 {
            let rig = try makeRig()
            let live = rig.make()
            live.start()
            if variant == 0 { rig.signedIn = false } else { rig.offline = true }
            await live.flush()
            XCTAssertTrue(rig.sent.isEmpty, "вариант \(variant)")
        }
    }

    func testConsentWithdrawnDuringSendDoesNotResurrectQueue() async throws {
        let rig = try makeRig()
        let live = rig.make()
        live.start()
        rig.onSend = { [unowned rig] in rig.consent = false; live.wipe() }
        await live.flush()
        XCTAssertEqual(rig.sent.count, 1)
        XCTAssertEqual(live.queue, LT.Queue())
        XCTAssertFalse(rig.exists(LaunchTelemetryLive.queueName))
    }

    // MARK: - Поздний отчёт MetricKit

    func testMetricKitWatchdogClosesOpenPreviousLaunchButSignalDoesNot() throws {
        let rig = try makeRig()
        let first = rig.make()
        first.start()
        let firstID = try XCTUnwrap(first.current?.observation_id)
        rig.time += 3_600_000
        let second = rig.make()
        second.start()
        let from = Date(timeIntervalSince1970: Double(start) / 1_000)
        let to = Date(timeIntervalSince1970: Double(start + 1_800_000) / 1_000)

        var signal = MetricCrash()
        signal.signal = 11
        second.receive([signal], from: from, to: to)
        XCTAssertEqual(second.queue.events.filter { $0.kind == .crash }.count, 0, "сигнал ловит crash.marker")

        var watchdog = MetricCrash()
        watchdog.terminationReason = "Code 0x8badf00d"
        second.receive([watchdog], from: from, to: to)
        let crash = try XCTUnwrap(second.queue.events.first { $0.kind == .crash })
        XCTAssertEqual(crash.observation_id, firstID)
        XCTAssertEqual(crash.category, .fatal)
        XCTAssertEqual(rig.queueFile()?.events.filter { $0.kind == .crash }.count, 1, "сохранено на диск")
    }
}
